// Staging ring, bootstrap uploads, and frame SRV setup for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"

#include <cstring>

namespace dx12mc::gpu_entities {

void recycleStagingSlotIfDone(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence || slot >= kFrameSlots) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    if (completed < gState.slotPendingFence[slot]) return;
    ID3D12Resource* ringRes = gState.stagingRing[slot].Get();
    for (const auto& c : gState.pendingCopies) {
        if (c.src == ringRes) return;
        for (const auto& ob : gState.overflow[slot]) {
            if (c.src == ob.res.Get()) return;
        }
    }
    gState.stagingCursor[slot] = 0;
    for (auto& ob : gState.overflow[slot]) {
        if (ob.res && ob.mapped && ob.size > 0 &&
            gState.overflowPoolBytes + ob.size <= kOverflowPoolMaxBytes) {
            gState.overflowPoolBytes += ob.size;
            gState.overflowPool.push_back(std::move(ob));
        } else if (ob.res && ob.mapped) {
            ob.res->Unmap(0, nullptr);
        }
    }
    gState.overflow[slot].clear();
}

bool ensureStagingSlotAllocatedLocked(UINT slot) {
    if (slot >= kFrameSlots) return false;
    if (gState.stagingRing[slot] && gState.stagingPtr[slot]) return true;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    gState.stagingRing[slot] = createBufferRes(dc.device.Get(), D3D12_HEAP_TYPE_UPLOAD,
        kStagingSlotBytes, D3D12_RESOURCE_FLAG_NONE,
        D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_staging_ring");
    if (!gState.stagingRing[slot]) return false;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(gState.stagingRing[slot]->Map(0, &noRead,
            reinterpret_cast<void**>(&gState.stagingPtr[slot]))) || !gState.stagingPtr[slot]) {
        gState.stagingRing[slot].Reset();
        gState.stagingPtr[slot] = nullptr;
        setErr("Map UPLOAD staging ring failed");
        return false;
    }
    gState.stagingCursor[slot] = 0;
    return true;
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset) {
    if (size == 0) return false;
    UINT slot = gState.activeUploadSlot;
    if (size <= kStagingSlotBytes && !gState.stagingPtr[slot]) {
        ensureStagingSlotAllocatedLocked(slot);
    }
    uint64_t cur = alignUp(gState.stagingCursor[slot], align);
    if (cur + size <= kStagingSlotBytes && gState.stagingPtr[slot]) {
        std::memcpy(gState.stagingPtr[slot] + cur, data, size);
        gState.stagingCursor[slot] = cur + size;
        outRes = gState.stagingRing[slot].Get();
        outOffset = cur;
        return true;
    }

    uint64_t allocSize = alignUp(static_cast<uint64_t>(size), 65536);
    size_t bestIdx = SIZE_MAX;
    uint64_t bestSize = UINT64_MAX;
    for (size_t i = 0; i < gState.overflowPool.size(); ++i) {
        const auto& cand = gState.overflowPool[i];
        if (cand.res && cand.mapped && cand.size >= allocSize && cand.size < bestSize) {
            bestIdx = i;
            bestSize = cand.size;
        }
    }
    if (bestIdx != SIZE_MAX) {
        OverflowBuf reused = std::move(gState.overflowPool[bestIdx]);
        if (bestIdx + 1 < gState.overflowPool.size()) {
            gState.overflowPool[bestIdx] = std::move(gState.overflowPool.back());
        }
        gState.overflowPool.pop_back();
        gState.overflowPoolBytes -= reused.size;
        std::memcpy(reused.mapped, data, size);
        outRes = reused.res.Get();
        outOffset = 0;
        gState.overflow[slot].push_back(std::move(reused));
        return true;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    ComPtr<ID3D12Resource> ov = createBufferRes(dc.device.Get(),
        D3D12_HEAP_TYPE_UPLOAD, allocSize, D3D12_RESOURCE_FLAG_NONE,
        D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_overflow_staging");
    if (!ov) return false;
    void* mapped = nullptr;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(ov->Map(0, &noRead, &mapped)) || !mapped) return false;
    std::memcpy(mapped, data, size);
    outRes = ov.Get();
    outOffset = 0;
    gState.overflow[slot].push_back({ std::move(ov), allocSize, mapped });
    return true;
}

void ensureBootstrapUploadsLocked(CommandContext* ctx) {
    ID3D12GraphicsCommandList* list = ctx->commandList;

    if (gState.useSharedWhiteTex) {
        scene::ensureWhiteTexUploaded(list);
        gState.whiteTexInitPending = false;
    } else if (gState.whiteTexInitPending && gState.whiteTex && gState.whiteTexStaging) {
        transitionRes(list, gState.whiteTex.Get(), gState.whiteTexState, D3D12_RESOURCE_STATE_COPY_DEST);

        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = gState.whiteTex.Get();
        dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
        dst.SubresourceIndex = 0;

        D3D12_TEXTURE_COPY_LOCATION src{};
        src.pResource = gState.whiteTexStaging.Get();
        src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        src.PlacedFootprint.Offset = 0;
        src.PlacedFootprint.Footprint.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        src.PlacedFootprint.Footprint.Width = 1;
        src.PlacedFootprint.Footprint.Height = 1;
        src.PlacedFootprint.Footprint.Depth = 1;
        src.PlacedFootprint.Footprint.RowPitch = gState.whiteTexRowPitch;

        list->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);
        transitionRes(list, gState.whiteTex.Get(), gState.whiteTexState,
            D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        gState.whiteTexInitPending = false;
    }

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

    D3D12_SHADER_RESOURCE_VIEW_DESC partSrv{};
    partSrv.Format = DXGI_FORMAT_UNKNOWN;
    partSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    partSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    partSrv.Buffer.NumElements = static_cast<UINT>(gState.maxInstances);
    partSrv.Buffer.StructureByteStride = sizeof(GpuEntityPartInstance);
    dev->CreateShaderResourceView(gState.partInstanceRing[slot].Get(), &partSrv,
        descCpu(base + kDescPartInstances));

    D3D12_SHADER_RESOURCE_VIEW_DESC shSrv{};
    shSrv.Format = DXGI_FORMAT_UNKNOWN;
    shSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    shSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    shSrv.Buffer.NumElements = static_cast<UINT>(gState.maxShadows);
    shSrv.Buffer.StructureByteStride = sizeof(GpuShadowInstance);
    dev->CreateShaderResourceView(gState.shadowInstanceRing[slot].Get(), &shSrv,
        descCpu(base + kDescShadowInsts));

    D3D12_SHADER_RESOURCE_VIEW_DESC vertSrv{};
    vertSrv.Format = DXGI_FORMAT_UNKNOWN;
    vertSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    vertSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    vertSrv.Buffer.NumElements = static_cast<UINT>(gState.maxArenaVertices);
    vertSrv.Buffer.StructureByteStride = sizeof(GpuEntityVertex);
    dev->CreateShaderResourceView(gState.vertexArena.Get(), &vertSrv,
        descCpu(base + kDescVertexArena));

    D3D12_SHADER_RESOURCE_VIEW_DESC idxSrv{};
    idxSrv.Format = DXGI_FORMAT_UNKNOWN;
    idxSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    idxSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    idxSrv.Buffer.NumElements = static_cast<UINT>(gState.maxArenaIndices);
    idxSrv.Buffer.StructureByteStride = sizeof(uint32_t);
    dev->CreateShaderResourceView(gState.indexArena.Get(), &idxSrv,
        descCpu(base + kDescIndexArena));

    D3D12_SHADER_RESOURCE_VIEW_DESC meshSrv{};
    meshSrv.Format = DXGI_FORMAT_UNKNOWN;
    meshSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    meshSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    meshSrv.Buffer.NumElements = static_cast<UINT>(kMaxMeshes);
    meshSrv.Buffer.StructureByteStride = sizeof(GpuEntityMeshDesc);
    dev->CreateShaderResourceView(gState.meshBuf.Get(), &meshSrv,
        descCpu(base + kDescMeshes));

    D3D12_SHADER_RESOURCE_VIEW_DESC spSrv{};
    spSrv.Format = DXGI_FORMAT_UNKNOWN;
    spSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    spSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    spSrv.Buffer.NumElements = static_cast<UINT>(kMaxSprites);
    spSrv.Buffer.StructureByteStride = sizeof(GpuEntitySprite);
    dev->CreateShaderResourceView(gState.spriteBuf.Get(), &spSrv,
        descCpu(base + kDescSprites));
}

SharedArenaInfo getSharedArenaInfo() {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    SharedArenaInfo info{};
    info.vertexArena = gState.vertexArena.Get();
    info.indexArena = gState.indexArena.Get();
    info.meshBuf = gState.meshBuf.Get();
    info.spriteBuf = gState.spriteBuf.Get();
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
    auto pushRead = [&](ID3D12Resource* res, D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
        if (!res || cur == dst) return;
        ab[nb].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        ab[nb].Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
        ab[nb].Transition.pResource = res;
        ab[nb].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        ab[nb].Transition.StateBefore = cur;
        ab[nb].Transition.StateAfter = dst;
        cur = dst;
        ++nb;
    };
    pushRead(gState.vertexArena.Get(), gState.vertexState, kVertexArenaReadState);
    pushRead(gState.indexArena.Get(), gState.indexState, kIndexArenaReadState);
    pushRead(gState.meshBuf.Get(), gState.meshState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    pushRead(gState.spriteBuf.Get(), gState.spriteState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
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
    auto push = [&](ID3D12Resource* res, D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
        if (!res || cur == dst) return;
        ab[nb].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        ab[nb].Transition.pResource = res;
        ab[nb].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        ab[nb].Transition.StateBefore = cur;
        ab[nb].Transition.StateAfter = dst;
        cur = dst;
        ++nb;
    };
    push(gState.vertexArena.Get(), gState.vertexState, kVertexArenaReadState);
    push(gState.indexArena.Get(), gState.indexState, kIndexArenaReadState);
    push(gState.meshBuf.Get(), gState.meshState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    push(gState.spriteBuf.Get(), gState.spriteState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    push(gState.shadowIndexBuf.Get(), gState.shadowIdxState, D3D12_RESOURCE_STATE_INDEX_BUFFER);
    if (nb > 0) ctx->commandList->ResourceBarrier(nb, ab);
}

}  // namespace dx12mc::gpu_entities
