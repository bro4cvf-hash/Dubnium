#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

// ---------------------------------------------------------------------------
// P33 async：把瞬时描述符写到 drawHeap 的绝对槽位（worker 分区区域内）。
// 不做 transition（bundle 内禁止 ResourceBarrier），调用方须先在主列表上过渡。
// ---------------------------------------------------------------------------
namespace {

// 绝对槽位 -> drawHeap 的 CPU 句柄。
D3D12_CPU_DESCRIPTOR_HANDLE drawHeapCpuSlot(UINT slot) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = gCtx.drawHeapCpuStart;
    h.ptr += (SIZE_T)slot * gCtx.drawInc;
    return h;
}

bool drawHeapSlotInRange(UINT slot, const char* what, std::string& err) {
    if (!gCtx.drawHeap || !gCtx.device) {
        err = std::string(what) + ": drawHeap/device not ready";
        return false;
    }
    if (slot >= gCtx.drawHeapCapacity) {
        err = std::string(what) + ": slot out of range";
        return false;
    }
    return true;
}

}  // namespace

bool writeCBVToDrawHeap(UINT slot, Dx12Object* buf, long long offset, long long size,
    std::string& err) {
    if (!drawHeapSlotInRange(slot, "writeCBVToDrawHeap", err)) return false;
    if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
        err = "writeCBVToDrawHeap: invalid buffer";
        return false;
    }
    D3D12_CONSTANT_BUFFER_VIEW_DESC cbv{};
    D3D12_GPU_VIRTUAL_ADDRESS baseVa = buf->gpuVA ? buf->gpuVA : buf->resource->GetGPUVirtualAddress();
    cbv.BufferLocation = baseVa + (UINT64)offset;
    UINT64 cbvSize = (UINT64)size;
    cbvSize = (cbvSize + 255) & ~255ULL;
    if (cbvSize == 0) cbvSize = 256;
    cbv.SizeInBytes = (UINT)cbvSize;
    gCtx.device->CreateConstantBufferView(&cbv, drawHeapCpuSlot(slot));
    return true;
}

bool writeTextureSRVToDrawHeap(UINT slot, Dx12Object* view, std::string& err) {
    if (!drawHeapSlotInRange(slot, "writeTextureSRVToDrawHeap", err)) return false;
    if (!view || view->cpuHandle.ptr == 0) {
        err = "writeTextureSRVToDrawHeap: invalid texture view";
        return false;
    }
    gCtx.device->CopyDescriptorsSimple(1, drawHeapCpuSlot(slot), view->cpuHandle,
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    return true;
}

bool writeBufferSRVToDrawHeap(UINT slot, Dx12Object* buf, long long offset,
    long long length, int texelFormat, std::string& err) {
    if (!drawHeapSlotInRange(slot, "writeBufferSRVToDrawHeap", err)) return false;
    if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
        err = "writeBufferSRVToDrawHeap: invalid buffer";
        return false;
    }
    D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
    srv.Format = toDxgiFormat(texelFormat);
    if (srv.Format == DXGI_FORMAT_UNKNOWN) {
        err = "writeBufferSRVToDrawHeap: unsupported texel buffer format "
            + std::to_string(texelFormat);
        return false;
    }
    srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    UINT elementBytes = std::max<UINT>(1u, blockSizeFor(srv.Format));
    srv.Buffer.FirstElement = (UINT)((UINT64)offset / elementBytes);
    srv.Buffer.NumElements = (UINT)((UINT64)length / elementBytes);
    gCtx.device->CreateShaderResourceView(buf->resource.Get(), &srv, drawHeapCpuSlot(slot));
    return true;
}

bool drawIndexedInstanced(CommandContext* ctx, UINT indexCount, UINT instanceCount,
    INT startIndexLocation, INT baseVertexLocation, UINT startInstanceLocation, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "drawIndexed: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "drawIndexed: no open render pass"; return false; }
#ifdef DX12_DEBUG_VERBOSE
    static UINT64 lastFence = 0;
    static int passCount = 0;
    if (ctx->fenceValue != lastFence) {
        lastFence = ctx->fenceValue;
        passCount = 0;
    }
    passCount++;
    if (indexCount == 0) {
        DBG_LOG_DEBUG("drawIndexed[%llu] PASS#%d: ZERO-COUNT (skip) topo=%d",
            (unsigned long long)ctx->fenceValue, passCount,
            (int)(ctx->currentPipeline ? ctx->currentPipeline->topology : -1));
    } else {
        DBG_LOG_DEBUG("drawIndexed[%llu] PASS#%d: count=%u inst=%u first=%d base=%d topo=%d",
            (unsigned long long)ctx->fenceValue, passCount, indexCount, instanceCount,
            startIndexLocation, baseVertexLocation,
            (int)(ctx->currentPipeline ? ctx->currentPipeline->topology : -1));
    }
#endif
    ctx->colorTargetsWritten = true;
    traceCmd(ctx, "drawIdx", (uint64_t)ctx->currentPipeline, indexCount, instanceCount);
    ctx->commandList->DrawIndexedInstanced(indexCount, instanceCount,
        startIndexLocation, baseVertexLocation, startInstanceLocation);
#ifdef DIAG_READBACK_COLOR_TEX
    // P20 诊断：drawIndexed 后立即读回 color target，确认绘制是否写入像素。
    // 只执行一次（static 标志），避免每帧 deviceWaitIdle 的开销。
    {
        static bool dr_done = false;
        if (!dr_done && !ctx->activeColorTargets.empty()) {
            dr_done = true;
            Dx12Object* ct = ctx->activeColorTargets[0];
            dbgLog("drawIdx[diag]: reading back activeColorTarget[0] after draw");
            dbgReadbackTexturePixels(ct, "color_after_draw");
        }
    }
#endif
    return true;
}

bool setDrawBuffersAndDrawIndexed(CommandContext* ctx,
    Dx12Object* vb, long long vbOffset, int vbStride,
    Dx12Object* ib, long long ibOffset, int indexType,
    UINT indexCount, INT firstIndex, INT baseVertex,
    UINT instanceCount, UINT firstInstance, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setDrawBuffersAndDrawIndexed: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "setDrawBuffersAndDrawIndexed: no open render pass"; return false; }
    if (vb) {
        if (!setVertexBuffer(ctx, 0, vb, vbOffset, vbStride, err)) return false;
    }
    if (ib) {
        if (ib->kind != Dx12Object::Kind::Buffer || ibOffset < 0 || ibOffset >= ib->size) {
            err = "setDrawBuffersAndDrawIndexed: invalid index buffer"; return false;
        }
        transitionBufferTo(ctx, ib, D3D12_RESOURCE_STATE_INDEX_BUFFER);
        D3D12_GPU_VIRTUAL_ADDRESS baseVa = ib->gpuVA ? ib->gpuVA : ib->resource->GetGPUVirtualAddress();
        D3D12_INDEX_BUFFER_VIEW ibv{};
        ibv.BufferLocation = baseVa + (UINT64)ibOffset;
        ibv.SizeInBytes = (UINT)(ib->size - ibOffset);
        ibv.Format = indexType == 1 ? DXGI_FORMAT_R32_UINT : DXGI_FORMAT_R16_UINT;
        if (!ctx->ibCacheValid ||
            ctx->ibCache.BufferLocation != ibv.BufferLocation ||
            ctx->ibCache.SizeInBytes != ibv.SizeInBytes ||
            ctx->ibCache.Format != ibv.Format) {
            ctx->ibCache = ibv;
            ctx->ibCacheValid = true;
            ctx->commandList->IASetIndexBuffer(&ibv);
        }
    }
    ctx->colorTargetsWritten = true;
    ctx->commandList->DrawIndexedInstanced(indexCount, instanceCount,
        firstIndex, baseVertex, firstInstance);
    return true;
}

bool drawInstanced(CommandContext* ctx, UINT vertexCount, UINT instanceCount,
    UINT firstVertex, UINT startInstanceLocation, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "draw: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "draw: no open render pass"; return false; }
    DBG_LOG_DEBUG("draw: vertexCount=%u instance=%u firstVertex=%u",
        vertexCount, instanceCount, firstVertex);
    ctx->colorTargetsWritten = true;
    ctx->commandList->DrawInstanced(vertexCount, instanceCount, firstVertex, startInstanceLocation);
    return true;
}

bool drawIndexedIndirect(CommandContext* ctx, Dx12Object* commands, long long offset,
    UINT drawCount, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "drawIndexedIndirect: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "drawIndexedIndirect: no open render pass"; return false; }
    if (!commands || commands->kind != Dx12Object::Kind::Buffer) {
        err = "drawIndexedIndirect: invalid buffer handle"; return false;
    }
    if (!gCtx.cmdSigIndexed) { err = "drawIndexedIndirect: no indexed command signature"; return false; }
    // ExecuteIndirect 要求参数缓冲处于 INDIRECT_ARGUMENT 状态；compute 生成参数时
    // 它上一刻是 UNORDERED_ACCESS，这里按跟踪状态切过去（endCommandList 会回切 COMMON）。
    transitionBufferTo(ctx, commands, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    ctx->commandList->ExecuteIndirect(gCtx.cmdSigIndexed.Get(), drawCount,
        commands->resource.Get(), (UINT64)offset, nullptr, 0);
    return true;
}

bool drawIndexedIndirectCount(CommandContext* ctx, Dx12Object* commands, long long offset,
    Dx12Object* countBuffer, long long countOffset, UINT maxCommandCount,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "drawIndexedIndirectCount: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "drawIndexedIndirectCount: no open render pass"; return false; }
    if (!commands || commands->kind != Dx12Object::Kind::Buffer) {
        err = "drawIndexedIndirectCount: invalid commands buffer"; return false;
    }
    if (!countBuffer || countBuffer->kind != Dx12Object::Kind::Buffer) {
        err = "drawIndexedIndirectCount: invalid count buffer"; return false;
    }
    if (!gCtx.cmdSigIndexed) {
        err = "drawIndexedIndirectCount: no indexed command signature"; return false;
    }
    // 参数缓冲和计数缓冲都必须是 INDIRECT_ARGUMENT。计数缓冲通常刚被 compute
    // 以 UAV 写完，这里按跟踪状态切过去（endCommandList 会回切 COMMON）。
    transitionBufferTo(ctx, commands, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    transitionBufferTo(ctx, countBuffer, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    ctx->commandList->ExecuteIndirect(gCtx.cmdSigIndexed.Get(), maxCommandCount,
        commands->resource.Get(), (UINT64)offset,
        countBuffer->resource.Get(), (UINT64)countOffset);
    return true;
}

bool drawIndirect(CommandContext* ctx, Dx12Object* commands, long long offset,
    UINT drawCount, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "drawIndirect: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "drawIndirect: no open render pass"; return false; }
    if (!commands || commands->kind != Dx12Object::Kind::Buffer) {
        err = "drawIndirect: invalid buffer handle"; return false;
    }
    if (!gCtx.cmdSigNonIndexed) { err = "drawIndirect: no non-indexed command signature"; return false; }
    transitionBufferTo(ctx, commands, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    ctx->commandList->ExecuteIndirect(gCtx.cmdSigNonIndexed.Get(), drawCount,
        commands->resource.Get(), (UINT64)offset, nullptr, 0);
    return true;
}

}  // namespace dx12mc
