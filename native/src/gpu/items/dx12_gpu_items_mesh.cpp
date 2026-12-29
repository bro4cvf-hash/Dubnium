// Mesh arena allocation, staging upload, deferred free, and flush for dx12_gpu_items.

#include "dx12_gpu_items_internal.h"

#include "dx12_device.h"

namespace dx12mc::gpu_items {

int allocMesh(uint32_t vertCount, uint32_t idxCount,
              uint32_t* outBaseVertex, uint32_t* outBaseIndex) {
    if (!outBaseVertex || !outBaseIndex || vertCount == 0 || idxCount == 0) {
        return -1;
    }
    if (isUsingSharedArena()) {
        int64_t vOff = -1;
        int64_t iOff = -1;
        if (gpu_entities::allocMesh(static_cast<int>(vertCount), static_cast<int>(idxCount),
                &vOff, &iOff) != 0 || vOff < 0 || iOff < 0) {
            return -2;
        }
        *outBaseVertex = static_cast<uint32_t>(vOff);
        *outBaseIndex = static_cast<uint32_t>(iOff);
        return 0;
    }

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return -1;

    reclaimDeferredFreesLocked();

    int vOff = gpu_common::allocFromFreeList(gState.vertFreeList, vertCount, gState.usedVerts);
    if (vOff < 0) {
        setErr("gpu_items vertex arena OOM");
        return -2;
    }
    int iOff = gpu_common::allocFromFreeList(gState.idxFreeList, idxCount, gState.usedIndices);
    if (iOff < 0) {
        // Roll back vertex allocation
        gState.vertFreeList.push_back({ static_cast<uint32_t>(vOff), vertCount });
        gState.usedVerts = (gState.usedVerts >= vertCount) ? (gState.usedVerts - vertCount) : 0u;
        gpu_common::coalesceFreeList(gState.vertFreeList);
        setErr("gpu_items index arena OOM");
        return -3;
    }

    *outBaseVertex = static_cast<uint32_t>(vOff);
    *outBaseIndex = static_cast<uint32_t>(iOff);
    return 0;
}

bool uploadMesh(const GpuItemVertex* verts, uint32_t baseVertex, uint32_t vertCount,
                const uint32_t* indices, uint32_t baseIndex, uint32_t idxCount) {
    if (isUsingSharedArena()) {
        return gpu_entities::uploadMesh(
            verts, static_cast<size_t>(vertCount) * sizeof(GpuItemVertex),
            static_cast<int>(baseVertex), static_cast<int>(vertCount),
            indices, static_cast<size_t>(idxCount) * sizeof(uint32_t),
            static_cast<int>(baseIndex), static_cast<int>(idxCount));
    }

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    if (vertCount > 0) {
        if (!verts || baseVertex > gState.maxVerts || vertCount > gState.maxVerts - baseVertex) {
            setErr("gpu_items uploadMesh vertex range out of bounds");
            return false;
        }
        uint64_t bytes = static_cast<uint64_t>(vertCount) * sizeof(GpuItemVertex);
        ID3D12Resource* srcRes = nullptr;
        uint64_t srcOff = 0;
        if (!stageBytesLocked(verts, static_cast<size_t>(bytes), sizeof(GpuItemVertex), srcRes, srcOff)) {
            setErr("gpu_items uploadMesh failed to stage vertices");
            return false;
        }
        const uint64_t vDstOff = static_cast<uint64_t>(baseVertex) * sizeof(GpuItemVertex);
        gState.pendingUploadRanges[gState.frameSlot % kFrameSlots].add(
            reinterpret_cast<uintptr_t>(gState.vertexArena.Get()), vDstOff, vDstOff + bytes);
        gState.pendingCopies.push_back({
            srcRes, srcOff,
            gState.vertexArena.Get(),
            vDstOff,
            bytes
        });
    }

    if (idxCount > 0) {
        if (!indices || baseIndex > gState.maxIndices || idxCount > gState.maxIndices - baseIndex) {
            setErr("gpu_items uploadMesh index range out of bounds");
            return false;
        }
        uint64_t bytes = static_cast<uint64_t>(idxCount) * sizeof(uint32_t);
        ID3D12Resource* srcRes = nullptr;
        uint64_t srcOff = 0;
        if (!stageBytesLocked(indices, static_cast<size_t>(bytes), sizeof(uint32_t), srcRes, srcOff)) {
            setErr("gpu_items uploadMesh failed to stage indices");
            return false;
        }
        const uint64_t iDstOff = static_cast<uint64_t>(baseIndex) * sizeof(uint32_t);
        gState.pendingUploadRanges[gState.frameSlot % kFrameSlots].add(
            reinterpret_cast<uintptr_t>(gState.indexArena.Get()), iDstOff, iDstOff + bytes);
        gState.pendingCopies.push_back({
            srcRes, srcOff,
            gState.indexArena.Get(),
            iDstOff,
            bytes
        });
    }

    return true;
}

void freeMesh(uint32_t baseVertex, uint32_t vertCount,
              uint32_t baseIndex, uint32_t idxCount) {
    if (isUsingSharedArena()) {
        gpu_entities::freeMesh(static_cast<int>(baseVertex), static_cast<int>(vertCount),
            static_cast<int>(baseIndex), static_cast<int>(idxCount));
        return;
    }

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return;

    DeviceContext& dc = deviceContextForJni();
    uint64_t retireFence = dc.queueFenceValue + 1;
    if (vertCount > 0) {
        gState.vertDeferredFrees.push_back({ retireFence, baseVertex, vertCount });
    }
    if (idxCount > 0) {
        gState.idxDeferredFrees.push_back({ retireFence, baseIndex, idxCount });
    }
}

bool flushUploads(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return false;
    if (isUsingSharedArena()) return true;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;

    auto flushBarriers = [&](D3D12_RESOURCE_STATES dstVert, D3D12_RESOURCE_STATES dstIdx) {
        D3D12_RESOURCE_BARRIER b[2] = {};
        UINT n = 0;
        if (gState.vertexArena && gState.vertexState != dstVert) {
            b[n].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[n].Transition.pResource = gState.vertexArena.Get();
            b[n].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[n].Transition.StateBefore = gState.vertexState;
            b[n].Transition.StateAfter = dstVert;
            gState.vertexState = dstVert;
            ++n;
        }
        if (gState.indexArena && gState.indexState != dstIdx) {
            b[n].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[n].Transition.pResource = gState.indexArena.Get();
            b[n].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[n].Transition.StateBefore = gState.indexState;
            b[n].Transition.StateAfter = dstIdx;
            gState.indexState = dstIdx;
            ++n;
        }
        if (n > 0) list->ResourceBarrier(n, b);
    };

    if (!gState.pendingCopies.empty()) {
        flushBarriers(D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_COPY_DEST);

        for (const PendingCopy& pc : gState.pendingCopies) {
            list->CopyBufferRegion(pc.dst, pc.dstOffset, pc.src, pc.srcOffset, pc.byteCount);
        }
        gState.pendingCopies.clear();

        DeviceContext& dc = deviceContextForJni();
        UINT slot = gState.frameSlot % kFrameSlots;
        gState.pendingUploadRanges[slot].clear();
        gState.staging.slotFence[slot] = dc.queueFenceValue + 1;
    }

    flushBarriers(kVertexArenaReadState, kIndexArenaReadState);
    return true;
}

}  // namespace dx12mc::gpu_items
