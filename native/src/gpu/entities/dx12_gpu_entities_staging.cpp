// Staging ring, bootstrap uploads, and frame SRV setup for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"

#include <cstring>

namespace dx12mc::gpu_entities {

namespace {
void pushTransition(D3D12_RESOURCE_BARRIER* ab, UINT& nb,
                    ID3D12Resource* res, D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
    if (!res || cur == dst) return;
    ab[nb].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    ab[nb].Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
    ab[nb].Transition.pResource = res;
    ab[nb].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    ab[nb].Transition.StateBefore = cur;
    ab[nb].Transition.StateAfter = dst;
    cur = dst;
    ++nb;
}
}  // namespace

void recycleStagingSlotIfDone(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence || slot >= kFrameSlots) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    gState.staging.recycleSlot(slot, completed, kOverflowPoolMaxBytes, [](ID3D12Resource* res) {
        for (const auto& c : gState.pendingCopies) {
            if (c.src == res) return true;
        }
        return false;
    });
}

bool ensureStagingSlotAllocatedLocked(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    std::string err;
    bool ok = gState.staging.ensureSlot(dc.device.Get(), slot, kStagingSlotBytes,
        "gpu_entities_staging_ring", &err);
    if (!ok && !err.empty()) setErr(err);
    return ok;
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    std::string err;
    bool ok = gState.staging.stage(dc.device.Get(), gState.activeUploadSlot, kStagingSlotBytes,
        data, size, align, "gpu_entities_staging_ring", "gpu_entities_overflow_staging",
        outRes, outOffset, &err);
    if (!ok && !err.empty()) setErr(err);
    return ok;
}

void ensureBootstrapUploadsLocked(CommandContext* ctx) {
    ID3D12GraphicsCommandList* list = ctx->commandList;

    scene::ensureWhiteTexUploaded(list);

    if (gState.shadowIndexInitPending && gState.shadowIndexBuf && gState.shadowIndexStaging) {
        transitionRes(list, gState.shadowIndexBuf.Get(), gState.shadowIdxState, D3D12_RESOURCE_STATE_COPY_DEST);
        list->CopyBufferRegion(gState.shadowIndexBuf.Get(), 0,
            gState.shadowIndexStaging.Get(), 0,
            static_cast<UINT64>(kShadowQuadIndexCount) * sizeof(uint32_t));
        transitionRes(list, gState.shadowIndexBuf.Get(), gState.shadowIdxState,
            D3D12_RESOURCE_STATE_INDEX_BUFFER);
        gState.shadowIndexInitPending = false;
    }
}

void writeFrameBufferSrvsLocked(ID3D12Device* dev, UINT slot, UINT passIdx) {
    UINT base = frameDescBase(slot, passIdx);
    gpu_d3d::writeStructuredBufSrv(dev, gState.partInstanceRing[slot].Get(),
        static_cast<UINT>(gState.maxInstances), sizeof(GpuEntityPartInstance),
        descCpu(base + kDescPartInstances));
    gpu_d3d::writeStructuredBufSrv(dev, gState.shadowInstanceRing[slot].Get(),
        static_cast<UINT>(gState.maxShadows), sizeof(GpuShadowInstance),
        descCpu(base + kDescShadowInsts));
    gpu_d3d::writeStructuredBufSrv(dev, gState.vertexArena.Get(),
        static_cast<UINT>(gState.maxArenaVertices), sizeof(GpuEntityVertex),
        descCpu(base + kDescVertexArena));
    gpu_d3d::writeStructuredBufSrv(dev, gState.indexArena.Get(),
        static_cast<UINT>(gState.maxArenaIndices), sizeof(uint32_t),
        descCpu(base + kDescIndexArena));
    gpu_d3d::writeStructuredBufSrv(dev, gState.meshBuf.Get(),
        static_cast<UINT>(kMaxMeshes), sizeof(GpuEntityMeshDesc),
        descCpu(base + kDescMeshes));
    gpu_d3d::writeStructuredBufSrv(dev, gState.spriteBuf.Get(),
        static_cast<UINT>(kMaxSprites), sizeof(GpuEntitySprite),
        descCpu(base + kDescSprites));
}

SharedArenaInfo getSharedArenaInfo() {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    SharedArenaInfo info{};
    info.vertexArena = gState.vertexArena.Get();
    info.indexArena = gState.indexArena.Get();
    info.meshBuf = gState.meshBuf.Get();
    info.spriteBuf = gState.spriteBuf.Get();
    info.vertexArenaGpuVa = gState.vertexArenaGpuVa;
    info.indexArenaGpuVa = gState.indexArenaGpuVa;
    info.maxVertices = gState.maxArenaVertices;
    info.maxIndices = gState.maxArenaIndices;
    info.maxMeshes = kMaxMeshes;
    info.maxSprites = kMaxSprites;
    info.maxSkinSlots = gState.maxSkinSlots;
    info.tier1Mode = gState.tier1Mode.load(std::memory_order_relaxed);
    info.ready = gState.ready;
    return info;
}

void prepareExternalRead(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return;
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return;
    syncCommandListGeneration(ctx);
    ensureBootstrapUploadsLocked(ctx);
    if (!gState.pendingSkinTransitions.empty()) {
        D3D12_RESOURCE_BARRIER barriers[64] = {};
        UINT bCount = 0;
        appendPendingSkinTransitionsLocked(ctx, barriers, bCount, 64);
        if (bCount > 0) ctx->commandList->ResourceBarrier(bCount, barriers);
    }
    D3D12_RESOURCE_BARRIER ab[4] = {};
    UINT nb = 0;
    pushTransition(ab, nb, gState.vertexArena.Get(), gState.vertexState, kVertexArenaReadState);
    pushTransition(ab, nb, gState.indexArena.Get(), gState.indexState, kIndexArenaReadState);
    pushTransition(ab, nb, gState.meshBuf.Get(), gState.meshState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    pushTransition(ab, nb, gState.spriteBuf.Get(), gState.spriteState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    if (nb > 0) ctx->commandList->ResourceBarrier(nb, ab);
}

void prepareFrame(CommandContext* ctx, Dx12Object* lightmapView, Dx12Object* shadowTexView) {
    if (!ctx || !ctx->commandList || ctx->inRenderPass) return;
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return;
    syncCommandListGeneration(ctx);
    ensureBootstrapUploadsLocked(ctx);
    if (!gState.pendingSkinTransitions.empty()) {
        D3D12_RESOURCE_BARRIER barriers[64] = {};
        UINT bCount = 0;
        appendPendingSkinTransitionsLocked(ctx, barriers, bCount, 64);
        if (bCount > 0) ctx->commandList->ResourceBarrier(bCount, barriers);
    }
    if (lightmapView && lightmapView->sourceTexture) {
        transitionTextureTo(ctx, lightmapView->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    }
    if (shadowTexView && shadowTexView->sourceTexture) {
        transitionTextureTo(ctx, shadowTexView->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    }
    D3D12_RESOURCE_BARRIER ab[5] = {};
    UINT nb = 0;
    pushTransition(ab, nb, gState.vertexArena.Get(), gState.vertexState, kVertexArenaReadState);
    pushTransition(ab, nb, gState.indexArena.Get(), gState.indexState, kIndexArenaReadState);
    pushTransition(ab, nb, gState.meshBuf.Get(), gState.meshState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    pushTransition(ab, nb, gState.spriteBuf.Get(), gState.spriteState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    pushTransition(ab, nb, gState.shadowIndexBuf.Get(), gState.shadowIdxState, D3D12_RESOURCE_STATE_INDEX_BUFFER);
    if (nb > 0) ctx->commandList->ResourceBarrier(nb, ab);
}

}  // namespace dx12mc::gpu_entities
