// Mesh arena allocation, skin table registration, upload flush, and frame CBV for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"

#include <cstring>

namespace dx12mc::gpu_entities {

int allocMesh(int vertexCount, int indexCount, int64_t* outVertexOffset, int64_t* outIndexOffset) {
    if (outVertexOffset) *outVertexOffset = -1;
    if (outIndexOffset) *outIndexOffset = -1;
    if (vertexCount <= 0 || indexCount <= 0) return -1;

    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return -1;

    reclaimDeferredFreesLocked();

    int vOff = allocFromFreeList(gState.vertFreeList, vertexCount, gState.usedVertices);
    if (vOff < 0) return -1;

    int iOff = allocFromFreeList(gState.idxFreeList, indexCount, gState.usedIndices);
    if (iOff < 0) {
        // Roll back vertex allocation immediately
        gState.vertFreeList.push_back({ vOff, vertexCount });
        coalesceFreeList(gState.vertFreeList);
        gState.usedVertices -= vertexCount;
        return -1;
    }

    if (outVertexOffset) *outVertexOffset = static_cast<int64_t>(vOff);
    if (outIndexOffset) *outIndexOffset = static_cast<int64_t>(iOff);
    return 0;
}

void freeMesh(int vertexOffset, int vertexCount, int indexOffset, int indexCount) {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return;

    DeviceContext& dc = deviceContextForJni();
    uint64_t targetFence = dc.queueFenceValue + 1;

    if (vertexOffset >= 0 && vertexCount > 0) {
        gState.vertDeferredFrees.push_back({ vertexOffset, vertexCount, targetFence });
    }
    if (indexOffset >= 0 && indexCount > 0) {
        gState.idxDeferredFrees.push_back({ indexOffset, indexCount, targetFence });
    }
}

bool uploadMesh(const void* vertData, size_t vertByteAvail, int dstVertexOffset, int vertexCount,
                const void* idxData, size_t idxByteAvail, int dstIndexOffset, int indexCount) {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return false;

    if (vertexCount > 0) {
        if (!vertData || dstVertexOffset < 0 ||
            static_cast<int64_t>(dstVertexOffset) + static_cast<int64_t>(vertexCount) >
                static_cast<int64_t>(gState.maxArenaVertices)) {
            return false;
        }
        size_t need = static_cast<size_t>(vertexCount) * sizeof(GpuEntityVertex);
        if (vertByteAvail < need) return false;

        ID3D12Resource* src = nullptr;
        uint64_t srcOff = 0;
        if (!stageBytesLocked(vertData, need, 16, src, srcOff)) return false;

        const uint64_t vDstOff = static_cast<uint64_t>(dstVertexOffset) * sizeof(GpuEntityVertex);
        gState.pendingUploadRanges[gState.activeUploadSlot % kFrameSlots].add(
            reinterpret_cast<uintptr_t>(gState.vertexArena.Get()), vDstOff, vDstOff + need);
        gState.pendingCopies.push_back({
            src,
            srcOff,
            gState.vertexArena.Get(),
            vDstOff,
            static_cast<uint64_t>(need)
        });
    }

    if (indexCount > 0) {
        if (!idxData || dstIndexOffset < 0 ||
            static_cast<int64_t>(dstIndexOffset) + static_cast<int64_t>(indexCount) >
                static_cast<int64_t>(gState.maxArenaIndices)) {
            return false;
        }
        size_t need = static_cast<size_t>(indexCount) * sizeof(uint32_t);
        if (idxByteAvail < need) return false;

        ID3D12Resource* src = nullptr;
        uint64_t srcOff = 0;
        if (!stageBytesLocked(idxData, need, 16, src, srcOff)) return false;

        const uint64_t iDstOff = static_cast<uint64_t>(dstIndexOffset) * sizeof(uint32_t);
        gState.pendingUploadRanges[gState.activeUploadSlot % kFrameSlots].add(
            reinterpret_cast<uintptr_t>(gState.indexArena.Get()), iDstOff, iDstOff + need);
        gState.pendingCopies.push_back({
            src,
            srcOff,
            gState.indexArena.Get(),
            iDstOff,
            static_cast<uint64_t>(need)
        });
    }

    return true;
}

void appendPendingSkinTransitionsLocked(CommandContext* ctx,
    D3D12_RESOURCE_BARRIER* barriers, UINT& bCount, UINT maxBarriers) {
    if (gState.pendingSkinTransitions.empty()) return;
    for (int skinSlot : gState.pendingSkinTransitions) {
        if (skinSlot >= 0 && static_cast<size_t>(skinSlot) < gState.skins.size()) {
            SkinSlot& ss = gState.skins[skinSlot];
            if (ss.inUse && ss.sourceTex && ss.sourceTex->resource) {
                if (bCount == maxBarriers) {
                    ctx->commandList->ResourceBarrier(bCount, barriers);
                    bCount = 0;
                }
                appendTransition(ctx, ss.sourceTex->resource.Get(),
                    D3D12_RESOURCE_STATE_COMMON,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                    barriers, bCount, maxBarriers);
            }
        }
    }
    gState.pendingSkinTransitions.clear();
}

bool syncMeshesRange(const GpuEntityMeshDesc* meshes, int dstStart, int count) {
    if (!meshes || dstStart < 0 || count <= 0 || dstStart + count > kMaxMeshes) return false;
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready || !gState.meshBuf) return false;
    if (gState.meshDescs.size() < static_cast<size_t>(kMaxMeshes)) {
        gState.meshDescs.resize(static_cast<size_t>(kMaxMeshes), GpuEntityMeshDesc{});
    }
    std::memcpy(gState.meshDescs.data() + dstStart, meshes, static_cast<size_t>(count) * sizeof(GpuEntityMeshDesc));
    ID3D12Resource* src = nullptr;
    uint64_t srcOff = 0;
    const size_t bytes = static_cast<size_t>(count) * sizeof(GpuEntityMeshDesc);
    if (!stageBytesLocked(meshes, bytes, 16, src, srcOff)) return false;
    gState.pendingCopies.push_back({ src, srcOff, gState.meshBuf.Get(),
        static_cast<uint64_t>(dstStart) * sizeof(GpuEntityMeshDesc), static_cast<uint64_t>(bytes) });
    return true;
}

bool syncSpritesRange(const GpuEntitySprite* sprites, int dstStart, int count) {
    if (!sprites || dstStart < 0 || count <= 0 || dstStart + count > kMaxSprites) return false;
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready || !gState.spriteBuf) return false;
    ID3D12Resource* src = nullptr;
    uint64_t srcOff = 0;
    const size_t bytes = static_cast<size_t>(count) * sizeof(GpuEntitySprite);
    if (!stageBytesLocked(sprites, bytes, 16, src, srcOff)) return false;
    gState.pendingCopies.push_back({ src, srcOff, gState.spriteBuf.Get(),
        static_cast<uint64_t>(dstStart) * sizeof(GpuEntitySprite), static_cast<uint64_t>(bytes) });
    return true;
}

void flushMeshUploads(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return;
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return;
    syncCommandListGeneration(ctx);
    ensureBootstrapUploadsLocked(ctx);
    ID3D12GraphicsCommandList* list = ctx->commandList;
    if (gState.pendingCopies.empty()) {
        if (!gState.pendingSkinTransitions.empty()) {
            D3D12_RESOURCE_BARRIER barriers[64] = {};
            UINT bCount = 0;
            appendPendingSkinTransitionsLocked(ctx, barriers, bCount, 64);
            if (bCount > 0) list->ResourceBarrier(bCount, barriers);
        }
        return;
    }
    bool touchVerts = false, touchIdx = false, touchMesh = false, touchSprite = false;
    for (const auto& c : gState.pendingCopies) {
        if (c.dst == gState.vertexArena.Get()) touchVerts = true;
        else if (c.dst == gState.indexArena.Get()) touchIdx = true;
        else if (c.dst == gState.meshBuf.Get()) touchMesh = true;
        else if (c.dst == gState.spriteBuf.Get()) touchSprite = true;
    }
    auto flushBarriers = [&](D3D12_RESOURCE_STATES dstVert, D3D12_RESOURCE_STATES dstIdx,
                             D3D12_RESOURCE_STATES dstTbl, bool drainSkins) {
        D3D12_RESOURCE_BARRIER b[64] = {};
        UINT n = 0;
        auto pushB = [&](ID3D12Resource* r, D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
            if (!r || cur == dst) return;
            b[n].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[n].Transition.pResource = r;
            b[n].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[n].Transition.StateBefore = cur; b[n].Transition.StateAfter = dst;
            cur = dst; ++n;
        };
        if (touchVerts) pushB(gState.vertexArena.Get(), gState.vertexState, dstVert);
        if (touchIdx) pushB(gState.indexArena.Get(), gState.indexState, dstIdx);
        if (touchMesh) pushB(gState.meshBuf.Get(), gState.meshState, dstTbl);
        if (touchSprite) pushB(gState.spriteBuf.Get(), gState.spriteState, dstTbl);
        if (drainSkins && !gState.pendingSkinTransitions.empty()) appendPendingSkinTransitionsLocked(ctx, b, n, 64);
        if (n > 0) list->ResourceBarrier(n, b);
    };
    flushBarriers(D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_COPY_DEST, false);
    for (const auto& c : gState.pendingCopies) list->CopyBufferRegion(c.dst, c.dstOffset, c.src, c.srcOffset, c.size);
    gState.pendingCopies.clear();
    gState.pendingUploadRanges[gState.activeUploadSlot % kFrameSlots].clear();
    flushBarriers(kVertexArenaReadState, kIndexArenaReadState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE, true);
    markSlotUsed(gState.activeUploadSlot);
    UINT nextSlot = (ctx->currentListSlot + 1) % kFrameSlots;
    gState.activeUploadSlot = nextSlot;
    recycleStagingSlotIfDone(nextSlot);
}

int registerSkin(Dx12Object* texView) {
    if (!texView || texView->cpuHandle.ptr == 0) return -1;

    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return -1;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return -1;

    reclaimDeferredFreesLocked();

    auto it = gState.viewToSkinSlot.find(texView);
    if (it != gState.viewToSkinSlot.end()) {
        int slot = it->second;
        gState.skins[slot].refCount++;
        return slot;
    }

    if (gState.skinFreeList.empty()) {
        setErr(gState.tier1Mode.load(std::memory_order_relaxed)
            ? "Bindless skin table full (128 slots, Tier 1)"
            : "Bindless skin table full (4096 slots)");
        return -1;
    }

    int slot = gState.skinFreeList.back();
    gState.skinFreeList.pop_back();

    // Copy SRV from CPU-only srvCpuHeap into our SHADER_VISIBLE bindless slot.
    dc.device->CopyDescriptorsSimple(1, descCpu(static_cast<UINT>(slot)),
        texView->cpuHandle, D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    SkinSlot& ss = gState.skins[slot];
    ss.inUse = true;
    ss.refCount = 1;
    ss.view = texView;
    ss.sourceTex = texView->sourceTexture;
    ss.retainedResource = (texView->sourceTexture && texView->sourceTexture->resource)
        ? texView->sourceTexture->resource
        : nullptr;

    gState.viewToSkinSlot.emplace(texView, slot);
    if (ss.sourceTex) {
        gState.pendingSkinTransitions.push_back(slot);
    }
    gState.activeSkinCount++;
    return slot;
}

void unregisterSkin(int skinIndex) {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return;
    if (skinIndex < 0 || static_cast<size_t>(skinIndex) >= gState.skins.size()) return;

    SkinSlot& ss = gState.skins[skinIndex];
    if (!ss.inUse) return;

    ss.refCount--;
    if (ss.refCount <= 0) {
        if (ss.view) {
            gState.viewToSkinSlot.erase(ss.view);
        }
        ss.inUse = false;
        ss.refCount = 0;
        ss.view = nullptr;
        ss.sourceTex = nullptr;
        gState.activeSkinCount--;
        if (gState.activeSkinCount < 0) gState.activeSkinCount = 0;

        DeviceContext& dc = deviceContextForJni();
        uint64_t targetFence = dc.queueFenceValue + 1;
        gState.deferredSkinFrees.push_back({ skinIndex, targetFence });
    }
}

bool setFrameUniforms(CommandContext* ctx, const GpuEntityFrameUniforms& uniforms) {
    if (!ctx) return false;
    GpuEntityFrameUniforms normalized = uniforms;
    normalizeVec3(normalized.lightDir0);
    normalizeVec3(normalized.lightDir1);

    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return false;

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameUniformCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_entities frameUniformCursor exhausted for frame slot");
        return false;
    }
    gState.frameUniformCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuEntityFrameUniforms);
    std::memcpy(dst, &normalized, sizeof(GpuEntityFrameUniforms));
    std::memcpy(&gState.lastFrameFlags, &normalized.flags, sizeof(uint32_t));
    return true;
}

}  // namespace dx12mc::gpu_entities
