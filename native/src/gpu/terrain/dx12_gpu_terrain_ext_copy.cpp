// Public vertex allocation API and external batched copy flushing for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain {

using namespace detail;

int allocVertices(int vertexCount) {
    if (vertexCount <= 0) return -1;
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_acquire)) return -1;

    reclaimDeferredFreesLocked();

    int nodeIdx = tlsfFindSuitableLocked(vertexCount);
    if (nodeIdx < 0) {
        setErr("Vertex mega-arena OOM");
        return -1;
    }

    int offset = gState.tlsfNodes[nodeIdx].offset;
    int blockCount = gState.tlsfNodes[nodeIdx].count;
    tlsfRemoveFreeBlockLocked(nodeIdx);
    int rem = blockCount - vertexCount;
    if (rem > 0) {
        tlsfInsertFreeBlockLocked(offset + vertexCount, rem);
    }
    gState.usedVertices += vertexCount;
    return offset;
}

void freeVertices(int vertexOffset, int vertexCount) {
    if (vertexOffset < 0 || vertexCount <= 0) return;
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    DeviceContext& dc = deviceContextForJni();
    uint64_t fenceVal = dc.queueFence ? (dc.queueFenceValue + 1) : 0;
    gState.deferredFrees.push_back({ vertexOffset, vertexCount, fenceVal });
}

void flushExternalCopies(CommandContext* ctx,
    const CopyBufferRegionOp* copyOps, size_t copyCount,
    bool touchVerts, bool touchSecs,
    const ExternalSectionMeta* sectionMeta, size_t sectionMetaCount) {
    if (!ctx || !ctx->commandList) return;
    { std::string flushErr; flushPendingEndRenderPass(ctx, flushErr); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    syncCommandListGeneration(ctx);
    ensureIndexBufferReadyLocked(ctx);

    if (copyCount > 0 && copyOps) {
        ID3D12GraphicsCommandList* list = ctx->commandList;
        D3D12_RESOURCE_BARRIER barriers[2];
        UINT bCount = 0;
        auto pushTransition = [&](ID3D12Resource* res, D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
            if (!res || cur == dst) return;
            D3D12_RESOURCE_BARRIER& b = barriers[bCount++];
            b = {};
            b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b.Transition.pResource = res;
            b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b.Transition.StateBefore = cur;
            b.Transition.StateAfter = dst;
            cur = dst;
        };

        if (touchVerts) pushTransition(gState.vertexArena.Get(), gState.vertexState, D3D12_RESOURCE_STATE_COPY_DEST);
        if (touchSecs) pushTransition(gState.sectionBuffer.Get(), gState.sectionState, D3D12_RESOURCE_STATE_COPY_DEST);
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
            bCount = 0;
        }

        for (size_t i = 0; i < copyCount; ++i) {
            const CopyBufferRegionOp& c = copyOps[i];
            if (!c.dst || !c.src || c.size == 0) continue;
            list->CopyBufferRegion(c.dst, c.dstOffset, c.src, c.srcOffset, c.size);
        }

        if (touchVerts) {
            D3D12_RESOURCE_STATES dstVertState = isMeshShaderActiveLocked()
                ? D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                : D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER;
            pushTransition(gState.vertexArena.Get(), gState.vertexState, dstVertState);
        }
        if (touchSecs) {
            pushTransition(gState.sectionBuffer.Get(), gState.sectionState,
                D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        }
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
        }
    }

    if (sectionMetaCount > 0 && sectionMeta) {
        int activeTransSnapshot = 0;
        {
            std::lock_guard<std::mutex> ulock(gState.uploadMutex);
            for (size_t i = 0; i < sectionMetaCount; ++i) {
                const ExternalSectionMeta& m = sectionMeta[i];
                if (m.sectionSlot >= static_cast<uint32_t>(gState.maxSections)) continue;
                uint8_t wasValid = gState.sectionValid[m.sectionSlot];
                uint8_t nowValid = m.valid ? 1u : 0u;
                if (wasValid != nowValid) {
                    gState.sectionValid[m.sectionSlot] = nowValid;
                    gState.activeSections.fetch_add(nowValid ? 1 : -1, std::memory_order_release);
                    updateValidHighWaterLocked(m.sectionSlot, nowValid != 0u);
                }
                uint8_t wasTrans = gState.sectionHasTranslucent[m.sectionSlot];
                uint8_t nowTrans = (nowValid && m.hasTranslucent) ? 1u : 0u;
                if (wasTrans != nowTrans) {
                    gState.sectionHasTranslucent[m.sectionSlot] = nowTrans;
                    gState.activeTranslucentSections.fetch_add(nowTrans ? 1 : -1, std::memory_order_release);
                }
                if (wasTrans || nowTrans) {
                    gState.translucentRevision.fetch_add(1, std::memory_order_release);
                }
            }
            activeTransSnapshot = gState.activeTranslucentSections.load(std::memory_order_relaxed);
        }
        if (touchSecs) {
            gState.flushedTranslucentSections = activeTransSnapshot;
        }
    }

    if (touchVerts || touchSecs) {
        ++gState.geometryRevision;
        gState.hizValid = false;
    }
}

}  // namespace dx12mc::gpu_terrain
