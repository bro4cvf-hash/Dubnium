#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

namespace {

bool ensureIndirectRing(CommandContext* ctx, UINT slot, std::string& err) {
    if (!ctx || slot >= kCommandRingSize) {
        err = "ensureIndirectRing: invalid context/slot";
        return false;
    }
    if (ctx->indirectRing[slot] && ctx->indirectRingPtr[slot]) {
        return true;
    }
    if (!gCtx.device) {
        err = "ensureIndirectRing: device not initialized";
        return false;
    }
    D3D12_HEAP_PROPERTIES heapProps{};
    heapProps.Type = D3D12_HEAP_TYPE_UPLOAD;
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    desc.Width = static_cast<UINT64>(CommandContext::kIndirectRingCapacity)
        * sizeof(D3D12_DRAW_INDEXED_ARGUMENTS);
    desc.Height = 1;
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.Format = DXGI_FORMAT_UNKNOWN;
    desc.SampleDesc.Count = 1;
    desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    HRESULT hr = gCtx.device->CreateCommittedResource(
        &heapProps, D3D12_HEAP_FLAG_NONE, &desc,
        D3D12_RESOURCE_STATE_GENERIC_READ, nullptr,
        IID_PPV_ARGS(&ctx->indirectRing[slot]));
    if (FAILED(hr)) {
        err = "ensureIndirectRing: CreateCommittedResource " + hrText(hr);
        return false;
    }
    D3D12_RANGE readRange{ 0, 0 };
    void* mapped = nullptr;
    hr = ctx->indirectRing[slot]->Map(0, &readRange, &mapped);
    if (FAILED(hr) || !mapped) {
        ctx->indirectRing[slot].Reset();
        err = "ensureIndirectRing: Map " + hrText(hr);
        return false;
    }
    ctx->indirectRingPtr[slot] = static_cast<D3D12_DRAW_INDEXED_ARGUMENTS*>(mapped);
    return true;
}

ID3D12CommandSignature* getOrCreateIndexedCbvCmdSig(
    Dx12Pipeline* pipe, UINT cbvRootIdx, std::string& err) {
    if (!pipe || !pipe->rootSignature || cbvRootIdx >= Dx12Pipeline::kMaxCbvIndirectRoots) {
        err = "getOrCreateIndexedCbvCmdSig: invalid pipeline or cbvRootIdx";
        return nullptr;
    }
    if (pipe->cmdSigIndexedCbv[cbvRootIdx]) {
        return pipe->cmdSigIndexedCbv[cbvRootIdx].Get();
    }
    if (!gCtx.device) {
        err = "getOrCreateIndexedCbvCmdSig: device not initialized";
        return nullptr;
    }
    D3D12_INDIRECT_ARGUMENT_DESC args[2]{};
    args[0].Type = D3D12_INDIRECT_ARGUMENT_TYPE_CONSTANT_BUFFER_VIEW;
    args[0].ConstantBufferView.RootParameterIndex = cbvRootIdx;
    args[1].Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW_INDEXED;

    D3D12_COMMAND_SIGNATURE_DESC desc{};
    desc.ByteStride = sizeof(CommandContext::IndirectCbvDrawArgs); // 32 bytes (8-byte aligned CBV VA)
    desc.NumArgumentDescs = 2;
    desc.pArgumentDescs = args;
    desc.NodeMask = 0;

    HRESULT hr = gCtx.device->CreateCommandSignature(
        &desc, pipe->rootSignature.Get(),
        IID_PPV_ARGS(&pipe->cmdSigIndexedCbv[cbvRootIdx]));
    if (FAILED(hr)) {
        err = "getOrCreateIndexedCbvCmdSig: CreateCommandSignature " + hrText(hr);
        return nullptr;
    }
    return pipe->cmdSigIndexedCbv[cbvRootIdx].Get();
}

bool ensureIndirectCbvRing(CommandContext* ctx, UINT slot, std::string& err) {
    if (!ctx || slot >= kCommandRingSize) {
        err = "ensureIndirectCbvRing: invalid context/slot";
        return false;
    }
    if (ctx->indirectCbvRing[slot] && ctx->indirectCbvRingPtr[slot]) {
        return true;
    }
    if (!gCtx.device) {
        err = "ensureIndirectCbvRing: device not initialized";
        return false;
    }
    D3D12_HEAP_PROPERTIES heapProps{};
    heapProps.Type = D3D12_HEAP_TYPE_UPLOAD;
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    desc.Width = static_cast<UINT64>(CommandContext::kIndirectCbvRingCapacity)
        * sizeof(CommandContext::IndirectCbvDrawArgs);
    desc.Height = 1;
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.Format = DXGI_FORMAT_UNKNOWN;
    desc.SampleDesc.Count = 1;
    desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    HRESULT hr = gCtx.device->CreateCommittedResource(
        &heapProps, D3D12_HEAP_FLAG_NONE, &desc,
        D3D12_RESOURCE_STATE_GENERIC_READ, nullptr,
        IID_PPV_ARGS(&ctx->indirectCbvRing[slot]));
    if (FAILED(hr)) {
        err = "ensureIndirectCbvRing: CreateCommittedResource " + hrText(hr);
        return false;
    }
    D3D12_RANGE readRange{ 0, 0 };
    void* mapped = nullptr;
    hr = ctx->indirectCbvRing[slot]->Map(0, &readRange, &mapped);
    if (FAILED(hr) || !mapped) {
        ctx->indirectCbvRing[slot].Reset();
        err = "ensureIndirectCbvRing: Map " + hrText(hr);
        return false;
    }
    ctx->indirectCbvRingPtr[slot] =
        static_cast<CommandContext::IndirectCbvDrawArgs*>(mapped);
    return true;
}

}  // namespace

bool drawIndexedIndirectBatch(CommandContext* ctx,
    const int* indexCounts, const int* firstIndices, const int* baseVertices,
    int drawCount, int instanceCount, int firstInstance, std::string& err) {
    if (!ctx || !ctx->commandList || !ctx->listOpen) {
        err = "drawIndexedIndirectBatch: no open command list";
        return false;
    }
    if (!ctx->inRenderPass) {
        err = "drawIndexedIndirectBatch: no open render pass";
        return false;
    }
    if (!gCtx.cmdSigIndexed) {
        err = "drawIndexedIndirectBatch: no indexed command signature";
        return false;
    }
    if (!indexCounts || !firstIndices || !baseVertices || drawCount <= 0) {
        err = "drawIndexedIndirectBatch: invalid arguments";
        return false;
    }
    const UINT slot = ctx->currentListSlot;
    if (!ensureIndirectRing(ctx, slot, err)) {
        return false;
    }
    const UINT count = static_cast<UINT>(drawCount);
    const UINT startCursor = ctx->indirectRingCursor;
    if (startCursor >= CommandContext::kIndirectRingCapacity
        || count > CommandContext::kIndirectRingCapacity - startCursor) {
        return false;
    }
    D3D12_DRAW_INDEXED_ARGUMENTS* args = ctx->indirectRingPtr[slot] + startCursor;
    const UINT instCount = static_cast<UINT>(instanceCount);
    const UINT startInst = static_cast<UINT>(firstInstance);
    for (UINT i = 0; i < count; ++i) {
        args[i].IndexCountPerInstance = static_cast<UINT>(indexCounts[i]);
        args[i].InstanceCount = instCount;
        args[i].StartIndexLocation = static_cast<UINT>(firstIndices[i]);
        args[i].BaseVertexLocation = static_cast<INT>(baseVertices[i]);
        args[i].StartInstanceLocation = startInst;
    }
    traceCmd(ctx, "indBatch", (uint64_t)ctx->currentPipeline, count, instCount);
    ctx->commandList->ExecuteIndirect(
        gCtx.cmdSigIndexed.Get(),
        count,
        ctx->indirectRing[slot].Get(),
        static_cast<UINT64>(startCursor) * sizeof(D3D12_DRAW_INDEXED_ARGUMENTS),
        nullptr, 0);
    ctx->indirectRingCursor = startCursor + count;
    ctx->colorTargetsWritten = true;
    return true;
}

bool drawMultiIndexedDirect(CommandContext* ctx,
    const int* params3, int drawCount, int instanceCount, int firstInstance, std::string& err) {
    if (!ctx || !ctx->commandList || !ctx->listOpen) {
        err = "drawMultiIndexedDirect: no open command list";
        return false;
    }
    if (!ctx->inRenderPass) {
        err = "drawMultiIndexedDirect: no open render pass";
        return false;
    }
    if (!gCtx.cmdSigIndexed) {
        err = "drawMultiIndexedDirect: no indexed command signature";
        return false;
    }
    if (!params3 || drawCount <= 0) {
        err = "drawMultiIndexedDirect: invalid arguments";
        return false;
    }
    const UINT slot = ctx->currentListSlot;
    if (!ensureIndirectRing(ctx, slot, err)) {
        return false;
    }
    const UINT count = static_cast<UINT>(drawCount);
    const UINT startCursor = ctx->indirectRingCursor;
    if (startCursor >= CommandContext::kIndirectRingCapacity
        || count > CommandContext::kIndirectRingCapacity - startCursor) {
        return false;
    }
    D3D12_DRAW_INDEXED_ARGUMENTS* args = ctx->indirectRingPtr[slot] + startCursor;
    const UINT instCount = static_cast<UINT>(instanceCount);
    const UINT startInst = static_cast<UINT>(firstInstance);
    for (UINT i = 0; i < count; ++i) {
        const int* p = params3 + i * 3;
        const UINT startIdx = static_cast<UINT>(p[0]);
        const UINT idxCount = static_cast<UINT>(p[1]);
        const INT baseVtx = static_cast<INT>(p[2]);
        // Strictly ascending stores (+0, +4, +8, +12, +16) for write-combined UPLOAD memory.
        args[i].IndexCountPerInstance = idxCount;
        args[i].InstanceCount = instCount;
        args[i].StartIndexLocation = startIdx;
        args[i].BaseVertexLocation = baseVtx;
        args[i].StartInstanceLocation = startInst;
    }
    ctx->commandList->ExecuteIndirect(
        gCtx.cmdSigIndexed.Get(),
        count,
        ctx->indirectRing[slot].Get(),
        static_cast<UINT64>(startCursor) * sizeof(D3D12_DRAW_INDEXED_ARGUMENTS),
        nullptr, 0);
    ctx->indirectRingCursor = startCursor + count;
    ctx->colorTargetsWritten = true;
    return true;
}

bool drawIndexedIndirectCbvBatch(CommandContext* ctx, UINT cbvRootIdx,
    Dx12Object* const* cbvBuffers, const long long* cbvOffsets,
    const int* indexCounts, const int* firstIndices, const int* baseVertices,
    int drawCount, int instanceCount, int firstInstance, std::string& err) {
    if (!ctx || !ctx->commandList || !ctx->listOpen) {
        err = "drawIndexedIndirectCbvBatch: no open command list";
        return false;
    }
    if (!ctx->inRenderPass) {
        err = "drawIndexedIndirectCbvBatch: no open render pass";
        return false;
    }
    if (!ctx->currentPipeline) {
        err = "drawIndexedIndirectCbvBatch: no bound pipeline";
        return false;
    }
    if (cbvRootIdx >= Dx12Pipeline::kMaxCbvIndirectRoots) {
        return false;
    }
    if (!cbvBuffers || !cbvOffsets || !indexCounts || !firstIndices || !baseVertices || drawCount <= 0) {
        err = "drawIndexedIndirectCbvBatch: invalid arguments";
        return false;
    }
    const UINT slot = ctx->currentListSlot;
    if (!ensureIndirectCbvRing(ctx, slot, err)) {
        return false;
    }
    const UINT count = static_cast<UINT>(drawCount);
    const UINT startCursor = ctx->indirectCbvRingCursor;
    if (startCursor >= CommandContext::kIndirectCbvRingCapacity
        || count > CommandContext::kIndirectCbvRingCapacity - startCursor) {
        return false;
    }
    ID3D12CommandSignature* cmdSig =
        getOrCreateIndexedCbvCmdSig(ctx->currentPipeline, cbvRootIdx, err);
    if (!cmdSig) {
        return false;
    }

    CommandContext::IndirectCbvDrawArgs* args = ctx->indirectCbvRingPtr[slot] + startCursor;
    const UINT instCount = static_cast<UINT>(instanceCount);
    const UINT startInst = static_cast<UINT>(firstInstance);
    Dx12Object* lastBuf = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS lastBaseVA = 0;
    for (UINT i = 0; i < count; ++i) {
        Dx12Object* buf = cbvBuffers[i];
        const long long off = cbvOffsets[i];
        if (!buf || !buf->resource || off < 0 || ((off & 255LL) != 0)) {
            return false;
        }
        if (buf != lastBuf) {
            transitionBufferTo(ctx, buf, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
            lastBaseVA = buf->gpuVA ? buf->gpuVA : buf->resource->GetGPUVirtualAddress();
            lastBuf = buf;
        }
        args[i].cbv = lastBaseVA + static_cast<UINT64>(off);
        args[i].draw.IndexCountPerInstance = static_cast<UINT>(indexCounts[i]);
        args[i].draw.InstanceCount = instCount;
        args[i].draw.StartIndexLocation = static_cast<UINT>(firstIndices[i]);
        args[i].draw.BaseVertexLocation = static_cast<INT>(baseVertices[i]);
        args[i].draw.StartInstanceLocation = startInst;
        args[i]._pad = 0;
    }
    ctx->commandList->ExecuteIndirect(
        cmdSig,
        count,
        ctx->indirectCbvRing[slot].Get(),
        static_cast<UINT64>(startCursor) * sizeof(CommandContext::IndirectCbvDrawArgs),
        nullptr, 0);
    if (cbvRootIdx < 16) {
        ctx->rootCbvCacheValid[cbvRootIdx] = false;
    }
    ctx->indirectCbvRingCursor = startCursor + count;
    ctx->colorTargetsWritten = true;
    return true;
}

}  // namespace dx12mc
