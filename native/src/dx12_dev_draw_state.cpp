#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

// ---------------------------------------------------------------------------
// P6: draw 命令录制（渲染 pass 内）
// ---------------------------------------------------------------------------

bool setPipeline(CommandContext* ctx, Dx12Pipeline* pipeline, bool hasDepth, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setPipeline: no open command list"; return false; }
    if (!pipeline) { err = "setPipeline: null pipeline"; return false; }
    ID3D12PipelineState* pso = hasDepth ? pipeline->withDepth.Get() : pipeline->withoutDepth.Get();
    if (!pso) pso = pipeline->withDepth.Get();  // 无深度渲染但管线未建 withoutDepth 时回退
    if (!pipeline->rootSignature) { err = "setPipeline: null root signature"; return false; }
    // P64：快速路径——同一命令列表内重复设置同一 PSO 时，root signature / PSO /
    // topology 三者均未变，跳过 3 次驱动调用（GUI/串行路径同一管线连续 draw 常见）。
    // 比较 PSO 裸指针：管线被销毁重建会得到新的 ID3D12PipelineState，不会误命中。
    if (pso == ctx->cachedPso) {
        ctx->currentPipeline = pipeline;  // 保持 setVertexBuffer 的 stride 修正
        return true;
    }
    // Wave 2B / 1F: root signature change invalidates cached root CBV/SRV bindings (IA survives).
    // Only re-bind SetGraphicsRootSignature when the root signature pointer actually changes;
    // when it matches, preserve rootCbvCacheValid[0..15] and srvTableCacheValid across PSO switches.
    ID3D12RootSignature* prevRootSig =
        (ctx->cachedPso && ctx->currentPipeline) ? ctx->currentPipeline->rootSignature.Get() : nullptr;
    if (prevRootSig != pipeline->rootSignature.Get()) {
        for (int i = 0; i < 16; ++i) ctx->rootCbvCacheValid[i] = false;
        ctx->srvTableCacheValid = false;
        ctx->srvTableRootIndex = UINT_MAX;
        ctx->srvCacheCount = 0;
        // P6 崩溃修复（第 5 轮）：D3D12 规定使用任何 root 参数（SetGraphicsRootDescriptorTable
        // 等）前必须先 SetGraphicsRootSignature。此前缺失 → UMD 首次真实 draw 时对 NULL root
        // signature 解引用崩溃（hs_err：NVIDIA UMD 内读 NULL+0x2b88，AV，PC 0x7ffcd70e8fa3）。
        ctx->commandList->SetGraphicsRootSignature(pipeline->rootSignature.Get());
    }
    ctx->commandList->SetPipelineState(pso);
    traceCmd(ctx, "setPipe", (uint64_t)pipeline, (uint32_t)hasDepth, (uint32_t)pipeline->topology);
    ctx->currentPipeline = pipeline;
    ctx->cachedPso = pso;
    // P6 纯色黑屏修复：D3D12 命令列表初始 topology 是 UNDEFINED，必须显式
    // IASetPrimitiveTopology，否则 GPU 丢弃全部图元（只有 clear 色可见）。
    D3D12_PRIMITIVE_TOPOLOGY topo = dev::toPrimitiveTopology(pipeline->topology);
    if (!ctx->topologyCacheValid || ctx->topologyCache != topo) {
        ctx->commandList->IASetPrimitiveTopology(topo);
        ctx->topologyCache = topo;
        ctx->topologyCacheValid = true;
    }
    // P27：setPipeline 每 draw 调用一次（可上万次/帧），降级为 DEBUG 日志。
    DBG_LOG_DEBUG("setPipeline rootSig=%p pso=%p hasDepth=%d topoOrdinal=%d topo=%d",
        (void*)pipeline->rootSignature.Get(), (void*)pso, (int)hasDepth,
        (int)pipeline->topology, (int)topo);
    return true;
}

bool setScissor(CommandContext* ctx, int x, int y, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setScissor: no open command list"; return false; }
    D3D12_RECT rect{ (LONG)x, (LONG)y, (LONG)x + w, (LONG)y + h };
    if (ctx->scissorCacheValid &&
        ctx->scissorCache.left == rect.left &&
        ctx->scissorCache.top == rect.top &&
        ctx->scissorCache.right == rect.right &&
        ctx->scissorCache.bottom == rect.bottom) {
        return true;
    }
    ctx->scissorCache = rect;
    ctx->scissorCacheValid = true;
    ctx->commandList->RSSetScissorRects(1, &rect);
    return true;
}

bool setVertexBuffer(CommandContext* ctx, int slot, Dx12Object* buffer, long long offset, int stride, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setVertexBuffer: no open command list"; return false; }
    if (slot < 0 || slot >= 16) { err = "setVertexBuffer: slot out of range"; return false; }
    if (!buffer || buffer->kind != Dx12Object::Kind::Buffer) {
        err = "setVertexBuffer: invalid buffer handle"; return false;
    }
    if (offset < 0 || offset >= buffer->size) { err = "setVertexBuffer: offset out of bounds"; return false; }
    transitionBufferTo(ctx, buffer, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    // P6：使用管线中记录的修正 stride（覆盖 Java 传入的错误值）
    UINT effectiveStride = (UINT)stride;
    if (ctx->currentPipeline && ctx->currentPipeline->hasVertexStride[slot])
        effectiveStride = ctx->currentPipeline->vertexStrideFlat[slot];
    D3D12_GPU_VIRTUAL_ADDRESS baseVa = buffer->gpuVA ? buffer->gpuVA : buffer->resource->GetGPUVirtualAddress();
    D3D12_VERTEX_BUFFER_VIEW vb{};
    vb.BufferLocation = baseVa + (UINT64)offset;
    vb.SizeInBytes = (UINT)(buffer->size - offset);
    vb.StrideInBytes = effectiveStride;
    if (ctx->vbCacheValid[slot] &&
        ctx->vbCache[slot].BufferLocation == vb.BufferLocation &&
        ctx->vbCache[slot].SizeInBytes == vb.SizeInBytes &&
        ctx->vbCache[slot].StrideInBytes == vb.StrideInBytes) {
        return true;
    }
    ctx->vbCache[slot] = vb;
    ctx->vbCacheValid[slot] = true;
    ctx->commandList->IASetVertexBuffers((UINT)slot, 1, &vb);
    // P6 诊断：确认每帧 draw 前确实绑定了顶点缓冲（内容尺寸/stride）。
    DBG_LOG_DEBUG("setVertexBuffer: slot=%d buf=%p size=%lld off=%lld javaStride=%d effStride=%d heap=%d",
        slot, (void*)buffer, (long long)buffer->size, (long long)offset,
        (int)stride, (int)effectiveStride, (int)buffer->heapType);
#ifdef DIAG_READBACK_COLOR_TEX
    // P20 诊断：每次 drawIndexed 立即读回顶点前 16 floats，不依赖频率计数。
    // 与 beginRenderPass color target 日志配合，确认顶点数据非零。
    {
        static bool vb_done = false;
        if (!vb_done) {
            vb_done = true;
            dbgLog("setVB[diag]: reading vertex buffer first 16 floats (%lld bytes)",
                (long long)std::min<long long>(buffer->size - offset, 128));
            dbgReadbackBufferBytes(buffer, offset < 0 ? 0 : offset, 128, "vb_once");
        }
    }
#endif
    return true;
}

bool setIndexBuffer(CommandContext* ctx, Dx12Object* buffer, int indexType, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setIndexBuffer: no open command list"; return false; }
    if (!buffer || buffer->kind != Dx12Object::Kind::Buffer) {
        err = "setIndexBuffer: invalid buffer handle"; return false;
    }
    transitionBufferTo(ctx, buffer, D3D12_RESOURCE_STATE_INDEX_BUFFER);
    D3D12_GPU_VIRTUAL_ADDRESS baseVa = buffer->gpuVA ? buffer->gpuVA : buffer->resource->GetGPUVirtualAddress();
    D3D12_INDEX_BUFFER_VIEW ib{};
    ib.BufferLocation = baseVa;
    ib.SizeInBytes = (UINT)buffer->size;
    ib.Format = indexType == 1 ? DXGI_FORMAT_R32_UINT : DXGI_FORMAT_R16_UINT;
    if (ctx->ibCacheValid &&
        ctx->ibCache.BufferLocation == ib.BufferLocation &&
        ctx->ibCache.SizeInBytes == ib.SizeInBytes &&
        ctx->ibCache.Format == ib.Format) {
        return true;
    }
    ctx->ibCache = ib;
    ctx->ibCacheValid = true;
    ctx->commandList->IASetIndexBuffer(&ib);
    // P6 诊断：确认每帧 draw 前确实绑定了索引缓冲（内容尺寸/索引宽度）。
    DBG_LOG_DEBUG("setIndexBuffer: buf=%p size=%lld idxWidth=%d heap=%d",
        (void*)buffer, (long long)buffer->size, indexType == 1 ? 4 : 2,
        (int)buffer->heapType);
    return true;
}

}  // namespace dx12mc
