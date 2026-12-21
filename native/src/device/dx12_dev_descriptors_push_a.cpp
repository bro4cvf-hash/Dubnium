#include "dx12_device_internal.h"

namespace dx12mc::dev {
bool writePushDescriptorEntry(CommandContext* ctx, const std::vector<DrawBinding>& bindings,
    UINT i, bool verboseLog, bool canCacheSrvs, bool srvTableHit, bool batchCopySrvs,
    UINT srvCount, SIZE_T drawInc, D3D12_CPU_DESCRIPTOR_HANDLE cpu,
    D3D12_CPU_DESCRIPTOR_HANDLE* srcSrvHandles, UINT* srcSrvSizes,
    UINT& cbvIdx, UINT& srvIdx, UINT& uavIdx, std::string& err);
void finalizePushDescriptorTables(CommandContext* ctx, const std::vector<DrawBinding>& bindings,
    bool verboseLog, bool canCacheSrvs, bool srvTableHit, bool batchCopySrvs,
    UINT cbvCount, UINT srvCount, UINT uavCount, UINT slotsNeeded,
    SIZE_T base, D3D12_CPU_DESCRIPTOR_HANDLE cpu,
    const D3D12_CPU_DESCRIPTOR_HANDLE* srcSrvHandles, const UINT* srcSrvSizes);
}  // namespace dx12mc::dev

namespace dx12mc {

using namespace dev;

namespace {

bool pushDescriptorsFastSrvHit(CommandContext* ctx, const std::vector<DrawBinding>& bindings,
    std::string& err) {
    const UINT count = (UINT)bindings.size();
    UINT cbvIdx = 0;
    UINT fSrvIdx = 0;
    for (UINT i = 0; i < count; ++i) {
        const DrawBinding& b = bindings[i];
        if (b.type == 0) {
            if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                err = "pushDescriptors: invalid buffer for CBV entry " + std::to_string(i);
                return false;
            }
            transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
            const D3D12_GPU_VIRTUAL_ADDRESS baseVa =
                b.buffer->gpuVA ? b.buffer->gpuVA : b.buffer->resource->GetGPUVirtualAddress();
            const D3D12_GPU_VIRTUAL_ADDRESS va = baseVa + (UINT64)b.offset;
            if (cbvIdx >= 16 || !ctx->rootCbvCacheValid[cbvIdx] || ctx->rootCbvCache[cbvIdx] != va) {
                ctx->commandList->SetGraphicsRootConstantBufferView(cbvIdx, va);
                if (cbvIdx < 16) {
                    ctx->rootCbvCache[cbvIdx] = va;
                    ctx->rootCbvCacheValid[cbvIdx] = true;
                }
            }
            ++cbvIdx;
        } else if (b.view && b.view->sourceTexture) {
            transitionTextureTo(ctx, b.view->sourceTexture,
                D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                    | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
            ++fSrvIdx;
        }
    }
    return true;
}

void logPushDescriptorsFrameHeader(CommandContext* ctx, const std::vector<DrawBinding>& bindings) {
    const UINT count = (UINT)bindings.size();
    // P16 诊断：每帧首 pushDescriptors 打印 binding 数量（确认 uniform/texture 被推送）
    static int pdFrameCount = 0;
    if ((int)ctx->fenceValue != pdFrameCount) {
        pdFrameCount = (int)ctx->fenceValue;
        dbgLogDebug("pushDescriptors[%llu]: count=%u firstBuf=%p firstView=%p",
            (unsigned long long)ctx->fenceValue, count,
            (void*)(count > 0 ? (void*)bindings[0].buffer : nullptr),
            (void*)(count > 0 ? (void*)bindings[0].view : nullptr));
        for (UINT j = 0; j < count && j < 8; ++j) {
            const DrawBinding& bj = bindings[j];
            const char* tname = bj.type == 0 ? "CBV" : bj.type == 1 ? "SRV" : bj.type == 2 ? "BUF" : "?";
            dbgLogDebug("pushDesc BIND[%u]: type=%s buf=%p off=%lld len=%lld view=%p heap=%d",
                (unsigned)j, tname,
                (void*)(bj.buffer ? bj.buffer : nullptr),
                (long long)bj.offset, (long long)bj.length,
                (void*)(bj.view ? bj.view : nullptr),
                (int)(bj.buffer ? bj.buffer->heapType : -1));
        }
    }
}

}  // namespace

bool pushDescriptors(CommandContext* ctx, const std::vector<DrawBinding>& bindings, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "pushDescriptors: no open command list"; return false; }
    UINT count = (UINT)bindings.size();
    if (count == 0) return true;
    // Wave 16C: single-pass binding classification + speculative SRV table cache check.
    UINT cbvCount = 0;
    UINT srvCount = 0;
    UINT uavCount = 0;
    bool hasBufferSrv = false;
    bool srvHit = (ctx->currentPipeline != nullptr && ctx->srvTableCacheValid);
    const UINT cachedSrvCount = ctx->srvCacheCount;
    for (UINT i = 0; i < count; ++i) {
        const DrawBinding& b = bindings[i];
        if (b.type == 0) {
            ++cbvCount;
        } else if (b.type == 5) {
            ++uavCount;
            srvHit = false;
        } else {
            if (b.type == 2 || b.type == 6) {
                hasBufferSrv = true;
                srvHit = false;
            } else if (srvHit) {
                if (srvCount >= cachedSrvCount || !b.view || b.view->cpuHandle.ptr == 0 ||
                    b.view->cpuHandle.ptr != ctx->srvCacheCpuPtrs[srvCount]) {
                    srvHit = false;
                }
            }
            ++srvCount;
        }
    }
    const bool canCacheSrvs = (ctx->currentPipeline != nullptr && srvCount > 0 && srvCount <= 16
        && uavCount == 0 && !hasBufferSrv);
    const bool srvTableHit = canCacheSrvs && srvHit
        && ctx->srvTableRootIndex == cbvCount && cachedSrvCount == srvCount;
    const bool verboseLog = (getLogLevel() >= 3);
    // Ultra-tight fast-path for the common MC case: SRV table cache hit, no UAVs, no verbose log.
    // Skips descriptor slot checks, base pointer math, CopyDescriptors*, and root table updates.
    if (srvTableHit && uavCount == 0 && !verboseLog) {
        return pushDescriptorsFastSrvHit(ctx, bindings, err);
    }
    const UINT slotsNeeded = (srvTableHit ? 0u : srvCount) + uavCount;
    if (slotsNeeded > 0 && ctx->nextDrawSlot + slotsNeeded > syncRingCapacity()) {
        // 诊断：带上槽位画像，便于定位是哪条路径的 burst 超限（图集上传等）。
        err = "pushDescriptors: draw descriptor heap exhausted for this frame (next="
            + std::to_string((long long)ctx->nextDrawSlot)
            + " need=" + std::to_string((long long)slotsNeeded)
            + " cap=" + std::to_string((long long)syncRingCapacity())
            + " section=" + std::to_string((long long)kDrawHeapPerFrame)
            + " fence=" + std::to_string((long long)ctx->fenceValue) + ")";
        return false;
    }
    if (verboseLog) {
        logPushDescriptorsFrameHeader(ctx, bindings);
    }
    const SIZE_T drawInc = gCtx.drawInc;
    SIZE_T base = (SIZE_T)(ctx->drawHeapSlotBase + ctx->nextDrawSlot) * drawInc;
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.drawHeapCpuStart;
    cpu.ptr += base;
    // When caching >1 texture SRVs on a miss, coalesce into one CopyDescriptors call.
    const bool batchCopySrvs = (canCacheSrvs && !srvTableHit && srvCount > 1);
    D3D12_CPU_DESCRIPTOR_HANDLE srcSrvHandles[16];
    UINT srcSrvSizes[16];
    // 稠密编号：cbvIdx -> root 参数索引；srvIdx -> SRV 堆槽 / SRV 表内序号；
    // uavIdx -> UAV 堆槽（紧跟在 SRV 槽之后）/ UAV 表内序号。
    UINT cbvIdx = 0;
    UINT srvIdx = 0;
    UINT uavIdx = 0;
    for (UINT i = 0; i < count; ++i) {
        if (!dev::writePushDescriptorEntry(ctx, bindings, i, verboseLog, canCacheSrvs,
                srvTableHit, batchCopySrvs, srvCount, drawInc, cpu,
                srcSrvHandles, srcSrvSizes, cbvIdx, srvIdx, uavIdx, err)) {
            return false;
        }
    }
    dev::finalizePushDescriptorTables(ctx, bindings, verboseLog, canCacheSrvs,
        srvTableHit, batchCopySrvs, cbvCount, srvCount, uavCount, slotsNeeded,
        base, cpu, srcSrvHandles, srcSrvSizes);
    return true;
}

}  // namespace dx12mc
