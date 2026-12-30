#include "dx12_device_internal.h"

namespace dx12mc::dev {

bool writePushDescriptorEntry(CommandContext* ctx, const std::vector<DrawBinding>& bindings,
    UINT i, bool verboseLog, bool canCacheSrvs, bool srvTableHit, bool batchCopySrvs,
    UINT srvCount, SIZE_T drawInc, D3D12_CPU_DESCRIPTOR_HANDLE cpu,
    D3D12_CPU_DESCRIPTOR_HANDLE* srcSrvHandles, UINT* srcSrvSizes,
    UINT& cbvIdx, UINT& srvIdx, UINT& uavIdx, std::string& err) {
    const UINT count = (UINT)bindings.size();
    const DrawBinding& b = bindings[i];
    if (verboseLog) {
        DBG_LOG_DEBUG("pushDesc[%u] type=%d buf=%p view=%p off=%lld len=%lld texel=%d",
            (unsigned)i, (int)b.type, (void*)b.buffer, (void*)b.view,
            (long long)b.offset, (long long)b.length, b.texelFormat);
    }
    switch (b.type) {
        case 0: {  // CBV -> root descriptor（地址烘焙进命令列表，不写描述符堆）
            if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                dbgLog("pushDesc[%u] INVALID CBV buffer", (unsigned)i);
                err = "pushDescriptors: invalid buffer for CBV entry " + std::to_string(i);
                return false;
            }
            transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
            D3D12_GPU_VIRTUAL_ADDRESS baseVa =
                b.buffer->gpuVA ? b.buffer->gpuVA : b.buffer->resource->GetGPUVirtualAddress();
            D3D12_GPU_VIRTUAL_ADDRESS va = baseVa + (UINT64)b.offset;
            if (verboseLog) {
                static UINT64 lastPdFrame = 0;
                if ((UINT64)ctx->fenceValue != lastPdFrame) {
                    lastPdFrame = (UINT64)ctx->fenceValue;
                    dbgLogDebug("pushDesc CBV[%u]: bufGVA=%llx off=%lld rootVA=%llx heap=%d",
                        (unsigned)i,
                        (unsigned long long)baseVa,
                        (long long)b.offset,
                        (unsigned long long)va,
                        (int)b.buffer->heapType);
                    if (i == 0 && count > 1) {
                        const DrawBinding& b1 = bindings[1];
                        D3D12_GPU_VIRTUAL_ADDRESS b1Va = (b1.buffer && b1.buffer->resource)
                            ? (b1.buffer->gpuVA ? b1.buffer->gpuVA : b1.buffer->resource->GetGPUVirtualAddress())
                            : 0ULL;
                        dbgLogDebug("pushDesc UBO_BIND[1]: bufGVA=%llx off=%lld len=%lld heap=%d",
                            (unsigned long long)b1Va,
                            (long long)b1.offset, (long long)b1.length,
                            (int)(b1.buffer ? b1.buffer->heapType : -1));
                    }
                }
            }
            if (cbvIdx >= 16 || !ctx->rootCbvCacheValid[cbvIdx] || ctx->rootCbvCache[cbvIdx] != va) {
                ctx->commandList->SetGraphicsRootConstantBufferView(cbvIdx, va);
                if (cbvIdx < 16) {
                    ctx->rootCbvCache[cbvIdx] = va;
                    ctx->rootCbvCacheValid[cbvIdx] = true;
                }
            }
            ++cbvIdx;
            return true;
        }
        case 10:  // type=10：SRV + 最近邻/CLAMP 静态采样器（depth/GBuffer 精确读取）
        case 9:   // type=9：SRV + 最近邻比较/BORDER_WHITE 静态采样器（shadowtex 点采样）
        case 8:   // type=8：SRV + 线性比较/BORDER_WHITE 静态采样器（shadowtex PCF）
        case 7:   // type=7：SRV + 线性/WRAP 静态采样器（3D 噪声卷）
        case 3:   // type=3：SRV + 线性/CLAMP 静态采样器（光影包路径）
        case 1: {  // SRV：复制 texture view 的现有描述符
            if (!b.view || b.view->cpuHandle.ptr == 0) {
                dbgLog("pushDesc[%u] INVALID view", (unsigned)i);
                err = "pushDescriptors: missing view for SRV entry " + std::to_string(i);
                return false;
            }
            if (b.view->sourceTexture) {
                if (verboseLog && (b.view->sourceTexture->usage & 16)) {
                    dbgLogDebug("pushDesc SRV: CUBE view=%p srcTex=%p -> SHADER_RESOURCE",
                        (void*)b.view, (void*)b.view->sourceTexture);
                }
                transitionTextureTo(ctx, b.view->sourceTexture,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                        | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                if (verboseLog) {
                    static bool srk_done = false;
                    if (!srk_done) {
                        srk_done = true;
                        dbgLog("pushDesc SRV[0]: reading back sourceTexture pixels (may block)");
                        dbgReadbackTexturePixels(b.view->sourceTexture, "srv_tex_readback");
                    }
                    static Dx12Object* fontTex = nullptr;
                    static int fontPdFrame = -1;
                    ID3D12Resource* rsrc = b.view->sourceTexture->resource.Get();
                    if (rsrc) {
                        D3D12_RESOURCE_DESC td = rsrc->GetDesc();
                        if (td.Width == 256 && td.Height == 256 &&
                            (b.view->sourceTexture->dxgiFormat == DXGI_FORMAT_R8G8B8A8_UNORM ||
                             b.view->sourceTexture->dxgiFormat == DXGI_FORMAT_R8_UNORM)) {
                            if (fontTex != b.view->sourceTexture) {
                                fontTex = b.view->sourceTexture;
                                dbgLog("pushDesc SRV[diag]: font tex detected fmt=%d",
                                    (int)b.view->sourceTexture->dxgiFormat);
                            }
                        }
                    }
                    if (fontTex && ((int)ctx->fenceValue - fontPdFrame) >= 30) {
                        fontPdFrame = (int)ctx->fenceValue;
                        dbgLog("pushDesc SRV[diag]: periodic font tex readback (fence=%llu)",
                            (unsigned long long)ctx->fenceValue);
                        dbgReadbackTexturePixels(fontTex, "font_tex_readback");
                    }
                }
            }
            if (!srvTableHit) {
                if (batchCopySrvs) {
                    srcSrvHandles[srvIdx] = b.view->cpuHandle;
                    srcSrvSizes[srvIdx] = 1;
                } else {
                    D3D12_CPU_DESCRIPTOR_HANDLE dst{ cpu.ptr + (SIZE_T)srvIdx * drawInc };
                    gCtx.device->CopyDescriptorsSimple(1, dst, b.view->cpuHandle,
                        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
                }
                if (canCacheSrvs) {
                    ctx->srvCacheCpuPtrs[srvIdx] = b.view->cpuHandle.ptr;
                }
            }
            ++srvIdx;
            return true;
        }
        case 2: {  // SRV：texel buffer
            D3D12_CPU_DESCRIPTOR_HANDLE dst{ cpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
            if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                dbgLog("pushDesc[%u] INVALID texel buffer", (unsigned)i);
                err = "pushDescriptors: invalid texel buffer handle";
                return false;
            }
            transitionBufferTo(ctx, b.buffer,
                D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                    | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
            D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
            srv.Format = toDxgiFormat(b.texelFormat);
            if (srv.Format == DXGI_FORMAT_UNKNOWN) {
                err = "pushDescriptors: unsupported texel buffer format " + std::to_string(b.texelFormat);
                return false;
            }
            srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
            srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            UINT elementBytes = std::max<UINT>(1u, blockSizeFor(srv.Format));
            srv.Buffer.FirstElement = (UINT)(b.offset / elementBytes);
            srv.Buffer.NumElements = (UINT)(b.length / elementBytes);
            gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(), &srv, dst);
            ++srvIdx;
            return true;
        }
        default:
            if (b.type == 5) {  // UAV：结构化缓冲（SSBO）
                D3D12_CPU_DESCRIPTOR_HANDLE dst{
                    cpu.ptr + (SIZE_T)(srvCount + uavIdx) * gCtx.drawInc };
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer
                    || !b.buffer->resource) {
                    err = "pushDescriptors: invalid buffer for UAV entry " + std::to_string(i);
                    return false;
                }
                if (!(b.buffer->usage & kBufferUsageUav)) {
                    err = "pushDescriptors: UAV buffer was not created with kBufferUsageUav (1024)";
                    return false;
                }
                transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
                const UINT stride = (UINT)std::max(1, b.texelFormat);
                D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
                uav.Format = DXGI_FORMAT_UNKNOWN;
                uav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                uav.Buffer.FirstElement = (UINT)(b.offset / stride);
                uav.Buffer.NumElements = (UINT)(b.length / stride);
                uav.Buffer.StructureByteStride = stride;
                uav.Buffer.CounterOffsetInBytes = 0;
                uav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_NONE;
                gCtx.device->CreateUnorderedAccessView(b.buffer->resource.Get(),
                    nullptr, &uav, dst);
                ++uavIdx;
                return true;
            }
            if (b.type == 6) {  // SRV：结构化缓冲（SSBO 只读）
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ cpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer
                    || !b.buffer->resource) {
                    err = "pushDescriptors: invalid buffer for structured SRV entry "
                        + std::to_string(i);
                    return false;
                }
                transitionBufferTo(ctx, b.buffer,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                        | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                const UINT stride = (UINT)std::max(1, b.texelFormat);
                D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
                srv.Format = DXGI_FORMAT_UNKNOWN;
                srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
                srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                srv.Buffer.FirstElement = (UINT)(b.offset / stride);
                srv.Buffer.NumElements = (UINT)(b.length / stride);
                srv.Buffer.StructureByteStride = stride;
                srv.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_NONE;
                gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(),
                    &srv, dst);
                ++srvIdx;
                return true;
            }
            err = "pushDescriptors: unknown binding type " + std::to_string(b.type);
            return false;
    }
}

void finalizePushDescriptorTables(CommandContext* ctx, const std::vector<DrawBinding>& bindings,
    bool verboseLog, bool canCacheSrvs, bool srvTableHit, bool batchCopySrvs,
    UINT cbvCount, UINT srvCount, UINT uavCount, UINT slotsNeeded,
    SIZE_T base, D3D12_CPU_DESCRIPTOR_HANDLE cpu,
    const D3D12_CPU_DESCRIPTOR_HANDLE* srcSrvHandles, const UINT* srcSrvSizes) {
    if (batchCopySrvs) {
        const UINT dstRangeSize = srvCount;
        gCtx.device->CopyDescriptors(
            1, &cpu, &dstRangeSize,
            srvCount, srcSrvHandles, srcSrvSizes,
            D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    }
    ctx->nextDrawSlot += slotsNeeded;
    if (srvCount > 0 && !srvTableHit) {
        D3D12_GPU_DESCRIPTOR_HANDLE gpuRoot = gCtx.drawHeapGpuStart;
        gpuRoot.ptr += base;
        if (verboseLog) {
            static UINT64 lastGpuFrame = 0;
            if ((UINT64)ctx->fenceValue != lastGpuFrame) {
                lastGpuFrame = (UINT64)ctx->fenceValue;
                dbgLogDebug("pushDesc SET_ROOT_TABLE[%u]: heapBase=%llx writeBase=%llx slotCount=%u",
                    cbvCount,
                    (unsigned long long)gCtx.drawHeapGpuStart.ptr,
                    (unsigned long long)base, (unsigned)srvCount);
            }
        }
        ctx->commandList->SetGraphicsRootDescriptorTable(cbvCount, gpuRoot);
        if (canCacheSrvs) {
            ctx->srvTableCacheValid = true;
            ctx->srvTableRootIndex = cbvCount;
            ctx->srvTableGpuHandle = gpuRoot;
            ctx->srvCacheCount = srvCount;
        } else {
            ctx->srvTableCacheValid = false;
            ctx->srvCacheCount = 0;
        }
    }
    if (uavCount > 0) {
        D3D12_GPU_DESCRIPTOR_HANDLE gpuRoot = gCtx.drawHeapGpuStart;
        gpuRoot.ptr += base + (SIZE_T)(srvTableHit ? 0u : srvCount) * gCtx.drawInc;
        ctx->commandList->SetGraphicsRootDescriptorTable(
            cbvCount + (srvCount > 0 ? 1u : 0u), gpuRoot);
        // Wave 2B: batch all UAV barriers into one ResourceBarrier call.
        const UINT count = (UINT)bindings.size();
        D3D12_RESOURCE_BARRIER uavBarriers[64];
        UINT uavBarrierCount = 0;
        for (UINT i = 0; i < count; ++i) {
            const DrawBinding& b = bindings[i];
            if (b.type != 5 || !b.buffer || !b.buffer->resource) continue;
            if (uavBarrierCount == 64) {
                ctx->commandList->ResourceBarrier(uavBarrierCount, uavBarriers);
                uavBarrierCount = 0;
            }
            D3D12_RESOURCE_BARRIER& barrier = uavBarriers[uavBarrierCount++];
            barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
            barrier.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
            barrier.UAV.pResource = b.buffer->resource.Get();
        }
        if (uavBarrierCount > 0) {
            ctx->commandList->ResourceBarrier(uavBarrierCount, uavBarriers);
        }
    }
}

}  // namespace dx12mc::dev
