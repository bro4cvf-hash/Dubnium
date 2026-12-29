// Lifecycle, palette sync, staging ring, and shared helpers for dx12_gpu_block_entities.

#include "dx12_gpu_be_internal.h"

#include "dx12_device.h"
#include "dx12_gpu_entities.h"
#include "dx12_pso_cache.h"

#include <d3dcompiler.h>

#include <cmath>
#include <cstdio>
#include <cstring>

namespace dx12mc::gpu_be {

State gState;

void setErr(const std::string& msg) { gState.lastError = msg; dbgLog("[gpu_be] %s", msg.c_str()); }

ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name) {
    std::string err;
    ComPtr<ID3D12Resource> res = gpu_d3d::createBufferRes(dev, heapType, sizeBytes, flags, initState, name, &err);
    if (!res && !err.empty()) setErr(err);
    return res;
}

ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label, const D3D_SHADER_MACRO* defines) {
    std::string err;
    ComPtr<ID3DBlob> blob = gpu_d3d::compileShader(src, entry, target, label, defines, &err);
    if (!blob && !err.empty()) setErr(err);
    return blob;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT slot, UINT offset) {
    return gpu_d3d::bindlessCpu(scene::kBindlessBlockEntitiesBase + (slot % kFrameSlots) * kDescStridePerSlot + offset);
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT slot, UINT offset) {
    return gpu_d3d::bindlessGpu(scene::kBindlessBlockEntitiesBase + (slot % kFrameSlots) * kDescStridePerSlot + offset);
}

void syncCommandListGeneration(CommandContext* ctx) {
    if (!ctx) return;
    if (gState.lastCmdCtx != ctx ||
        gState.lastCmdFence != ctx->fenceValue ||
        gState.lastCmdSlot != ctx->currentListSlot) {
        gState.lastCmdCtx = ctx;
        gState.lastCmdFence = ctx->fenceValue;
        gState.lastCmdSlot = ctx->currentListSlot;
        gState.instanceState = D3D12_RESOURCE_STATE_COMMON;
        gState.basisState = D3D12_RESOURCE_STATE_COMMON;
        gState.sectionState = D3D12_RESOURCE_STATE_COMMON;
        gState.indirectArgsState = D3D12_RESOURCE_STATE_COMMON;
        gState.countsState = D3D12_RESOURCE_STATE_COMMON;

        UINT slot = ctx->currentListSlot % kFrameSlots;
        gState.frameUniformCursor[slot] = 0;
        gState.activeFrameCbvSlot[slot] = 0;
    }
}

void markSlotUsed(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (slot < kFrameSlots) {
        gState.staging.slotFence[slot] = dc.queueFenceValue + 1;
    }
}

void queueBarrier(D3D12_RESOURCE_BARRIER* arr, UINT& count, ID3D12Resource* res,
    D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
    if (!res || cur == dst) return;
    D3D12_RESOURCE_BARRIER& b = arr[count++];
    b = {};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = cur;
    b.Transition.StateAfter = dst;
    cur = dst;
}

void recycleStagingSlotIfDoneLocked(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence) return;
    gState.staging.recycleSlot(slot, dc.queueFence->GetCompletedValue(), kOverflowPoolMaxBytes,
        [](ID3D12Resource* res) {
            for (const auto& c : gState.pendingCopies) {
                if (c.src == res) return true;
            }
            return false;
        });
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset) {
    DeviceContext& dc = deviceContextForJni();
    std::string err;
    const bool ok = gState.staging.stage(
        dc.device.Get(), gState.activeUploadSlot % kFrameSlots, kStagingSlotBytes,
        data, size, align, "gpu_be_staging", "gpu_be_ov", outRes, outOffset, &err);
    if (!ok && !err.empty()) setErr(err);
    return ok;
}

bool init(int maxInstances) {
    TimedLockGuard lock(gState.mutex, kMtxBlockEntities);
    if (gState.ready) return true;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) { setErr("Device not initialized"); return false; }
    if (!scene::ensureSharedCore()) { setErr("scene::ensureSharedCore failed"); return false; }

    ID3D12Device* dev = dc.device.Get();
    gState.maxInstances = (maxInstances > 0) ? maxInstances : kDefaultMaxInstances;
    gState.maxDrawRanges = kMaxDrawRanges;
    gState.tier1Mode = gpu_entities::getSharedArenaInfo().tier1Mode;

    gState.instanceBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(gState.maxInstances) * sizeof(GpuBeInstance),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_be_instances");
    gState.basisBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(kMaxBases) * sizeof(GpuBeBasis),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_be_bases");
    gState.sectionBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(gState.maxDrawRanges) * sizeof(GpuBeSectionDesc),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_be_sections");
    gState.indirectArgsBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(kBePassCount) * gState.maxDrawRanges * sizeof(GpuBeDrawCmd),
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON, "gpu_be_args");
    gState.countsBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        kCountBufferBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON, "gpu_be_counts");

    if (!gState.instanceBuf || !gState.basisBuf
        || !gState.sectionBuf || !gState.indirectArgsBuf || !gState.countsBuf) {
        return false;
    }

    D3D12_DESCRIPTOR_HEAP_DESC uavHd{};
    uavHd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    uavHd.NumDescriptors = 1;
    uavHd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_NONE;
    if (FAILED(dev->CreateDescriptorHeap(&uavHd, IID_PPV_ARGS(&gState.cpuUavHeap)))) {
        setErr("CreateDescriptorHeap(cpuUavHeap) failed");
        return false;
    }
    D3D12_UNORDERED_ACCESS_VIEW_DESC cntUav{};
    cntUav.Format = DXGI_FORMAT_R32_TYPELESS;
    cntUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
    cntUav.Buffer.NumElements = kCountBufferBytes / 4u;
    cntUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
    dev->CreateUnorderedAccessView(gState.countsBuf.Get(), nullptr, &cntUav,
        gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart());

    D3D12_RANGE noRead{ 0, 0 };
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.frameUniformBuf[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD,
            kMaxFrameCbvSlots * sizeof(GpuBeFrameUniforms),
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_be_frame_cb");
        if (!gState.frameUniformBuf[s] ||
            FAILED(gState.frameUniformBuf[s]->Map(0, &noRead,
                reinterpret_cast<void**>(&gState.frameUniformPtr[s])))) {
            setErr("Map frameUniformBuf failed");
            return false;
        }
        gState.frameUniformGpuVa[s] = gState.frameUniformBuf[s]->GetGPUVirtualAddress();
        gState.staticDescsWritten[s] = false;
        gState.cachedVertArena[s] = nullptr;
        gState.cachedIdxArena[s] = nullptr;
        gState.cachedMeshBuf[s] = nullptr;
        gState.cachedSpriteBuf[s] = nullptr;
        gState.cachedLightmapCpu[s] = 0;
        gState.cachedHizRes[s] = nullptr;
    }

    if (!createPipelines(dev)) return false;

    gState.instFreeList.clear(); gState.instFreeList.push_back({ 0, gState.maxInstances });
    gState.instDeferredFrees.clear(); gState.usedInstances = 0;
    gState.sections.clear(); gState.flatSections.clear();
    std::memset(gState.passDrawCap, 0, sizeof(gState.passDrawCap));
    gState.sectionsDirty = false;
    gState.basisHighWater = 0; gState.meshHighWater = 0; gState.spriteHighWater = 0;
    gState.ready = true; gState.readyAtomic.store(true, std::memory_order_release);
    return true;
}

void shutdown() {
    TimedLockGuard lock(gState.mutex, kMtxBlockEntities);
    gState.ready = false; gState.readyAtomic.store(false, std::memory_order_release);
    gState.pendingCopies.clear();
    gState.hasPendingCopyFlag.store(false, std::memory_order_release);
    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) gState.frameUniformBuf[s]->Unmap(0, nullptr);
        gState.frameUniformBuf[s].Reset();
        gState.frameUniformPtr[s] = nullptr;
    }
    gState.staging.reset();
    gState.instanceBuf.Reset(); gState.basisBuf.Reset();
    gState.sectionBuf.Reset(); gState.indirectArgsBuf.Reset();
    gState.countsBuf.Reset(); gState.cpuUavHeap.Reset(); gState.cmdSig.Reset(); gState.cullPso.Reset();
    for (int p = 0; p < kBePassCount; ++p)
        for (int d = 0; d < 2; ++d)
            for (int r = 0; r < 2; ++r) gState.bePso[p][d][r].Reset();
    gState.sections.clear(); gState.flatSections.clear();
    gState.instFreeList.clear(); gState.instDeferredFrees.clear();
    gState.usedInstances = 0; gState.lastCmdCtx = nullptr; gState.hasUniforms = false;
}

bool isReady() { return gState.readyAtomic.load(std::memory_order_acquire); }
bool hasPendingUploads() { return gState.hasPendingCopyFlag.load(std::memory_order_acquire); }
const std::string& getLastError() { return gState.lastError; }
int getBasisCount() { TimedLockGuard lock(gState.mutex, kMtxBlockEntities); return gState.basisHighWater; }
int getMeshCount() { TimedLockGuard lock(gState.mutex, kMtxBlockEntities); return gState.meshHighWater; }
int getSpriteCount() { TimedLockGuard lock(gState.mutex, kMtxBlockEntities); return gState.spriteHighWater; }

}  // namespace dx12mc::gpu_be
