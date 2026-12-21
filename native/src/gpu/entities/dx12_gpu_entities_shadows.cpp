// Entity drop shadow rendering for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::gpu_entities {

void renderShadows(CommandContext* ctx,
                   const GpuShadowInstance* shadows, int shadowCount,
                   Dx12Object* shadowTexView, bool hasDepth, bool /*flipY*/,
                   int width, int height) {
    if (!ctx || !ctx->commandList || !shadows || shadowCount <= 0) return;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    bool useUnivRootSig = false;
    ID3D12PipelineState* shadowPso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS shadowIbAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE frameDescGpu{};
    int shadowBase = 0;
    int count = 0;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return;
        ID3D12Device* dev = dc.device.Get();

        syncCommandListGeneration(ctx);
        ensureBootstrapUploadsLocked(ctx);

        UINT slot = ctx->currentListSlot % kFrameSlots;
        markSlotUsed(slot);

        UINT passIdx = gState.frameDescCursor[slot];
        if (passIdx >= kMaxFramePasses) {
            setErr("gpu_entities frame descriptor passes exhausted for frame slot (shadows)");
            return;
        }
        gState.frameDescCursor[slot] = passIdx + 1;

        int remaining = gState.maxShadows - gState.shadowInstanceCursor[slot];
        if (remaining <= 0) {
            setErr("shadowInstanceRing exhausted for frame slot");
            return;
        }
        count = std::min(shadowCount, remaining);
        shadowBase = gState.shadowInstanceCursor[slot];
        gState.shadowInstanceCursor[slot] += count;

        // 1. Single sequential memcpy into active mapped UPLOAD shadow ring slot
        std::memcpy(gState.shadowInstancePtr[slot] + shadowBase, shadows,
            static_cast<size_t>(count) * sizeof(GpuShadowInstance));

        if (shadowTexView && shadowTexView->sourceTexture) {
            transitionTextureTo(ctx, shadowTexView->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }

        transitionRes(list, gState.shadowIndexBuf.Get(), gState.shadowIdxState,
            D3D12_RESOURCE_STATE_INDEX_BUFFER);

        UINT base = frameDescBase(slot, passIdx);
        const uint64_t shadowTexKey = (shadowTexView && shadowTexView->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(shadowTexView->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedShadowTexCpu[slot][passIdx] != shadowTexKey) {
            if (shadowTexKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescShadowTex), shadowTexView->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescShadowTex));
            }
            gState.cachedShadowTexCpu[slot][passIdx] = shadowTexKey;
        }

        int revZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;
        rootSig = gState.rootSig.Get();
        useUnivRootSig = gState.useUnivRootSig;
        shadowPso = gState.shadowPso[hasDepth ? 1 : 0][revZ].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuEntityFrameUniforms);
        shadowIbAddr = gState.shadowIndexBuf->GetGPUVirtualAddress();
        frameDescGpu = descGpu(base);
    }

    // 2. Lock-free command recording.
    if (!ensureEntitiesHeapBound(ctx)) return;

    list->SetGraphicsRootSignature(rootSig);
    list->SetPipelineState(shadowPso);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, width, height };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    D3D12_INDEX_BUFFER_VIEW ibv{};
    ibv.BufferLocation = shadowIbAddr;
    ibv.SizeInBytes = static_cast<UINT>(kShadowQuadIndexCount * sizeof(uint32_t));
    ibv.Format = DXGI_FORMAT_R32_UINT;
    list->IASetIndexBuffer(&ibv);

    if (useUnivRootSig) {
        list->SetGraphicsRoot32BitConstant(0, static_cast<UINT>(shadowBase), 0);
        list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
    } else {
        list->SetGraphicsRootConstantBufferView(0, frameCbvAddr);
        list->SetGraphicsRoot32BitConstant(1, static_cast<UINT>(shadowBase), 0);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(3, frameDescGpu);
    }

    list->DrawIndexedInstanced(kShadowQuadIndexCount, static_cast<UINT>(count), 0, 0, 0);

    // Targeted invalidation: shared drawHeap, OM targets, and VB slots stay intact.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->topologyCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    ctx->ibCacheValid = false;
    for (int i = 0; i < 16; ++i) {
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    if (width > 0 && height > 0) {
        ctx->viewportCacheValid = false;
        ctx->scissorCacheValid = false;
    }
}

}  // namespace dx12mc::gpu_entities
