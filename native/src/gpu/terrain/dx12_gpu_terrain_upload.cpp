// Vertex/section upload staging, index buffer init, flushUploads, and frame CBV updates.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain {

using namespace detail;

namespace detail {

void ensureIndexBufferReadyLocked(CommandContext* ctx) {
    if (gState.indexBufReady || !gState.indexInitStaging || !ctx || !ctx->commandList) return;
    ID3D12GraphicsCommandList* list = ctx->commandList;
    bool copiedViaCopyQueue = false;
    if (isCopyQueueEnabled() && gState.indexState == D3D12_RESOURCE_STATE_COMMON) {
        CopyBufferRegionOp op{};
        op.src = gState.indexInitStaging.Get();
        op.srcOffset = 0;
        op.dst = gState.indexBuffer.Get();
        op.dstOffset = 0;
        op.size = static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t);
        UINT64 copyFv = submitCopyQueueBatch(&op, 1);
        if (copyFv > 0) {
            directQueueWaitForCopy(copyFv);
            UINT slot = ctx->currentListSlot % kFrameSlots;
            std::lock_guard<std::mutex> ulock(gState.uploadMutex);
            gState.overflow[slot].push_back({ std::move(gState.indexInitStaging), 0, nullptr });
            markSlotUsed(slot);
            gState.slotCopyFence[slot] = std::max(gState.slotCopyFence[slot], copyFv);
            copiedViaCopyQueue = true;
        }
    }
    if (!copiedViaCopyQueue) {
        transitionBuf(list, gState.indexBuffer.Get(), gState.indexState, D3D12_RESOURCE_STATE_COPY_DEST);
        list->CopyBufferRegion(gState.indexBuffer.Get(), 0, gState.indexInitStaging.Get(), 0,
            static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t));
        transitionBuf(list, gState.indexBuffer.Get(), gState.indexState, D3D12_RESOURCE_STATE_INDEX_BUFFER);
        // Release staging once GPU completes via overflow list on current slot
        UINT slot = ctx->currentListSlot % kFrameSlots;
        std::lock_guard<std::mutex> ulock(gState.uploadMutex);
        gState.overflow[slot].push_back({ std::move(gState.indexInitStaging), 0, nullptr });
        markSlotUsed(slot);
    }
    gState.indexBufReady = true;
}

}  // namespace detail

bool uploadVertices(const void* data, size_t byteSize, int dstVertexOffset, int vertexCount) {
    if (!data || dstVertexOffset < 0 || vertexCount < 0) return false;
    if (vertexCount == 0) return true;
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_acquire)) return false;

    uint64_t needed = static_cast<uint64_t>(vertexCount) * gState.vertexStride;
    uint64_t endVert = static_cast<uint64_t>(dstVertexOffset) + static_cast<uint64_t>(vertexCount);
    if (byteSize < needed || endVert > static_cast<uint64_t>(gState.maxVertices)) {
        setErr("uploadVertices out of bounds");
        return false;
    }

    ID3D12Resource* srcRes = nullptr;
    uint64_t srcOff = 0;
    if (!stageBytesLocked(data, static_cast<size_t>(needed), 16, srcRes, srcOff)) return false;

    gState.pendingCopies.push_back({
        srcRes, srcOff,
        gState.vertexArena.Get(),
        static_cast<uint64_t>(dstVertexOffset) * gState.vertexStride,
        needed
    });
    return true;
}

bool updateSection(int sectionIdx, const GpuSectionDesc& desc) {
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_acquire)) return false;
    if (sectionIdx < 0 || sectionIdx >= gState.maxSections) {
        setErr("updateSection index out of range");
        return false;
    }

    ID3D12Resource* srcRes = nullptr;
    uint64_t srcOff = 0;
    if (!stageBytesLocked(&desc, sizeof(GpuSectionDesc), 16, srcRes, srcOff)) return false;

    gState.pendingCopies.push_back({
        srcRes, srcOff,
        gState.sectionBuffer.Get(),
        static_cast<uint64_t>(sectionIdx) * sizeof(GpuSectionDesc),
        sizeof(GpuSectionDesc)
    });

    uint8_t wasValid = gState.sectionValid[sectionIdx];
    uint8_t nowValid = (desc.flags & kSectionFlagValid) ? 1u : 0u;
    if (wasValid != nowValid) {
        gState.sectionValid[sectionIdx] = nowValid;
        gState.activeSections.fetch_add(nowValid ? 1 : -1, std::memory_order_release);
    }
    uint8_t wasTrans = gState.sectionHasTranslucent[sectionIdx];
    uint8_t nowTrans = (nowValid && (desc.flags & kSectionFlagHasTranslucent) && desc.translucentQuadCount > 0u) ? 1u : 0u;
    if (wasTrans != nowTrans) {
        gState.sectionHasTranslucent[sectionIdx] = nowTrans;
        gState.activeTranslucentSections.fetch_add(nowTrans ? 1 : -1, std::memory_order_release);
    }
    if (wasTrans || nowTrans) {
        gState.translucentRevision.fetch_add(1, std::memory_order_release);
    }
    return true;
}

void removeSection(int sectionIdx) {
    GpuSectionDesc zero{};
    updateSection(sectionIdx, zero);
}

void flushUploads(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return;
    { std::string flushErr; flushPendingEndRenderPass(ctx, flushErr); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    syncCommandListGeneration(ctx);
    ID3D12GraphicsCommandList* list = ctx->commandList;

    ensureIndexBufferReadyLocked(ctx);

    std::vector<PendingCopy> copies;
    UINT flushedSlot = 0;
    int activeTransSnapshot = 0;
    {
        std::lock_guard<std::mutex> ulock(gState.uploadMutex);
        if (gState.pendingCopies.empty()) return;
        copies.swap(gState.pendingCopies);
        activeTransSnapshot = gState.activeTranslucentSections.load(std::memory_order_relaxed);
        flushedSlot = gState.activeUploadSlot;
        markSlotUsed(flushedSlot);
        UINT nextSlot = (ctx->currentListSlot + 1) % kFrameSlots;
        gState.activeUploadSlot = nextSlot;
        recycleStagingSlotIfDoneLocked(nextSlot);
    }

    bool touchVerts = false;
    bool touchSecs = false;
    for (const auto& c : copies) {
        if (c.dst == gState.vertexArena.Get()) touchVerts = true;
        if (c.dst == gState.sectionBuffer.Get()) touchSecs = true;
    }

    // Fast path: offload staging -> DEFAULT buffer copies to dedicated D3D12 COPY queue
    // when destination buffers are in COMMON state on this command list (zero barriers on DIRECT).
    bool usedCopyQueue = false;
    if (isCopyQueueEnabled() &&
        (!touchVerts || gState.vertexState == D3D12_RESOURCE_STATE_COMMON) &&
        (!touchSecs || gState.sectionState == D3D12_RESOURCE_STATE_COMMON)) {
        std::vector<CopyBufferRegionOp> ops;
        ops.reserve(copies.size());
        for (const auto& c : copies) {
            ops.push_back({ c.src, c.srcOffset, c.dst, c.dstOffset, c.size });
        }
        UINT64 copyFv = submitCopyQueueBatch(ops.data(), ops.size());
        if (copyFv > 0) {
            directQueueWaitForCopy(copyFv);
            {
                std::lock_guard<std::mutex> ulock(gState.uploadMutex);
                gState.slotCopyFence[flushedSlot] = std::max(gState.slotCopyFence[flushedSlot], copyFv);
            }
            usedCopyQueue = true;
        }
    }

    if (!usedCopyQueue) {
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

        for (const auto& c : copies) {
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
    if (touchSecs) {
        gState.flushedTranslucentSections = activeTransSnapshot;
    }
    if (touchVerts || touchSecs) {
        ++gState.geometryRevision;
        gState.hizValid = false;
    }
}

bool setFrameUniforms(CommandContext* ctx, const GpuFrameUniforms& uniforms) {
    if (!ctx) return false;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return false;

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;
    UINT slice = gState.frameUniformCursor[slot];
    if (slice >= kMaxFrameUniformsPerSlot) {
        static bool sWarnedFrameCbvOverflow = false;
        if (!sWarnedFrameCbvOverflow) {
            sWarnedFrameCbvOverflow = true;
            dbgLogInfo("[gpu_terrain] frameUniformCursor hit cap (%u) in slot %u; clamping to last slice",
                kMaxFrameUniformsPerSlot, slot);
        }
        slice = kMaxFrameUniformsPerSlot - 1;
    } else {
        gState.frameUniformCursor[slot] = slice + 1;
    }
    UINT byteOff = slice * 256u;
    gState.frameUniformActiveOffset[slot] = byteOff;
    std::memcpy(gState.frameUniformPtr[slot] + byteOff, &uniforms, sizeof(GpuFrameUniforms));
    std::memcpy(&gState.lastFrameFlags, &uniforms.flags, sizeof(uint32_t));
    std::memcpy(gState.lastFrameViewProj, uniforms.viewProj, sizeof(gState.lastFrameViewProj));
    gState.lastFrameCamSecX = uniforms.camSecX;
    gState.lastFrameCamSecY = uniforms.camSecY;
    gState.lastFrameCamSecZ = uniforms.camSecZ;
    gState.lastFrameCamFracX = uniforms.camFracX;
    gState.lastFrameCamFracY = uniforms.camFracY;
    gState.lastFrameCamFracZ = uniforms.camFracZ;
    gState.hasLastFrameCamera = true;
    return true;
}

}  // namespace dx12mc::gpu_terrain
