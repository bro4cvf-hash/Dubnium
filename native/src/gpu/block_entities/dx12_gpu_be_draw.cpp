// Draw-only ExecuteIndirect submission for dx12_gpu_block_entities (safe inside an active RenderPass).

#include "dx12_gpu_be_internal.h"

#include "dx12_device.h"

namespace dx12mc::gpu_be {

void drawPrepared(CommandContext* ctx, bool hasDepth, int width, int height) {
    if (!ctx || !ctx->commandList || !gState.readyAtomic.load(std::memory_order_acquire)) return;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = scene::getUniversalRootSignature();
    ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
    if (!rootSig || !bh) return;

    UINT slot = 0;
    uint32_t passCaps[kBePassCount] = {};
    uint32_t maxRanges = 0;
    D3D12_GPU_VIRTUAL_ADDRESS cbvAddr = 0;
    ID3D12PipelineState* psos[kBePassCount] = {};
    ID3D12CommandSignature* cmdSig = nullptr;
    ID3D12Resource* argsBuf = nullptr;
    ID3D12Resource* cntBuf = nullptr;
    bool anyPass = false;

    {
        TimedLockGuard lock(gState.mutex, kMtxBlockEntities);
        if (!gState.ready || !gState.preparedValid ||
            gState.preparedCtx != ctx ||
            gState.preparedFence != ctx->fenceValue ||
            gState.preparedListSlot != ctx->currentListSlot) {
            return;
        }
        gState.preparedValid = false;
        slot = gState.preparedDescSlot;
        maxRanges = gState.preparedMaxRanges;
        cbvAddr = gState.preparedCbvAddr;
        cmdSig = gState.cmdSig.Get();
        argsBuf = gState.indirectArgsBuf.Get();
        cntBuf = gState.countsBuf.Get();
        const int depthIdx = hasDepth ? 1 : 0;
        const int revZ = gState.preparedRevZ ? 1 : 0;
        for (int p = 0; p < kBePassCount; ++p) {
            passCaps[p] = gState.preparedPassCaps[p];
            psos[p] = gState.bePso[p][depthIdx][revZ].Get();
            if (passCaps[p] > 0u) anyPass = true;
        }
    }

    if (!anyPass || !cmdSig || !argsBuf || !cntBuf) return;

    bindSingleDescHeap(ctx, bh, false);
    bindGraphicsRootSig(ctx, rootSig);
    bindTopology(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    bindViewportAndScissor(ctx, static_cast<UINT>(width), static_cast<UINT>(height));
    list->SetGraphicsRootConstantBufferView(1, cbvAddr);
    list->SetGraphicsRootDescriptorTable(2, descGpu(slot, kDescGfxInstances));
    D3D12_GPU_DESCRIPTOR_HANDLE skinTable = scene::getBindlessHeapStartGpu();
    skinTable.ptr += static_cast<UINT64>(scene::kBindlessEntitiesBase) * scene::getSrvDescSize();
    list->SetGraphicsRootDescriptorTable(4, skinTable);

    for (int p = 0; p < kBePassCount; ++p) {
        if (passCaps[p] == 0u) continue;
        list->SetPipelineState(psos[p]);
        const UINT64 argOff = static_cast<UINT64>(p) * maxRanges * sizeof(GpuBeDrawCmd);
        const UINT64 cntOff = static_cast<UINT64>(p) * 4u;
        list->ExecuteIndirect(cmdSig, passCaps[p], argsBuf, argOff, cntBuf, cntOff);
    }

    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->topologyCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    ctx->rootCbvCacheValid[1] = false;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    if (width > 0 && height > 0) {
        ctx->viewportCacheValid = false;
        ctx->scissorCacheValid = false;
    }
}

void cullAndRender(CommandContext* ctx,
                   double camX, double camY, double camZ,
                   Dx12Object* lightmapView,
                   bool hasDepth, bool flipY, bool enableHiZ,
                   float maxDistBlocks,
                   int width, int height) {
    if (prepareAndCull(ctx, camX, camY, camZ, lightmapView,
                       hasDepth, flipY, enableHiZ, maxDistBlocks)) {
        drawPrepared(ctx, hasDepth, width, height);
    }
}

}  // namespace dx12mc::gpu_be
