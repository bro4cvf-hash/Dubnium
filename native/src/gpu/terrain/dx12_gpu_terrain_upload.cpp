// Vertex/section upload staging, index buffer init, flushUploads, and frame CBV updates.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain {

using namespace detail;

namespace detail {

bool initSectionIdBufferLocked(ID3D12Device* dev) {
    uint64_t idBytes = static_cast<uint64_t>(gState.maxSections) * sizeof(uint32_t);
    gState.sectionIdBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, idBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_terrain_section_ids");
    gState.sectionIdInitStaging = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, idBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_section_id_staging");
    if (!gState.sectionIdBuffer || !gState.sectionIdInitStaging) return false;
    uint32_t* dst = nullptr;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(gState.sectionIdInitStaging->Map(0, &noRead, reinterpret_cast<void**>(&dst))) || !dst) {
        setErr("Map sectionId staging failed");
        return false;
    }
    for (int i = 0; i < gState.maxSections; ++i) dst[i] = static_cast<uint32_t>(i);
    gState.sectionIdInitStaging->Unmap(0, nullptr);
    gState.sectionIdBufReady = false;
    return true;
}

void ensureIndexBufferReadyLocked(CommandContext* ctx) {
    if ((gState.indexBufReady && gState.sectionIdBufReady) || !ctx || !ctx->commandList) return;
    ID3D12GraphicsCommandList* list = ctx->commandList;
    auto uploadOne = [&](ComPtr<ID3D12Resource>& dst, ComPtr<ID3D12Resource>& staging,
                         D3D12_RESOURCE_STATES& state, D3D12_RESOURCE_STATES finalState,
                         uint64_t sizeBytes, bool& readyFlag) {
        if (readyFlag || !staging || !dst) return;
        bool copiedViaCopyQueue = false;
        if (isCopyQueueEnabled() && state == D3D12_RESOURCE_STATE_COMMON) {
            CopyBufferRegionOp op{ staging.Get(), 0, dst.Get(), 0, sizeBytes };
            UINT64 copyFv = submitCopyQueueBatch(&op, 1);
            if (copyFv > 0) {
                directQueueWaitForCopy(copyFv);
                UINT slot = ctx->currentListSlot % kFrameSlots;
                std::lock_guard<std::mutex> ulock(gState.uploadMutex);
                gState.overflow[slot].push_back({ std::move(staging), 0, nullptr });
                markSlotUsed(slot);
                gState.slotCopyFence[slot] = std::max(gState.slotCopyFence[slot], copyFv);
                copiedViaCopyQueue = true;
            }
        }
        if (!copiedViaCopyQueue) {
            transitionBuf(list, dst.Get(), state, D3D12_RESOURCE_STATE_COPY_DEST);
            list->CopyBufferRegion(dst.Get(), 0, staging.Get(), 0, sizeBytes);
            transitionBuf(list, dst.Get(), state, finalState);
            UINT slot = ctx->currentListSlot % kFrameSlots;
            std::lock_guard<std::mutex> ulock(gState.uploadMutex);
            gState.overflow[slot].push_back({ std::move(staging), 0, nullptr });
            markSlotUsed(slot);
        }
        readyFlag = true;
    };
    uploadOne(gState.indexBuffer, gState.indexInitStaging, gState.indexState,
        D3D12_RESOURCE_STATE_INDEX_BUFFER,
        static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t), gState.indexBufReady);
    uploadOne(gState.sectionIdBuffer, gState.sectionIdInitStaging, gState.sectionIdState,
        D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER,
        static_cast<uint64_t>(gState.maxSections) * sizeof(uint32_t), gState.sectionIdBufReady);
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
    ++gState.stagingPendingCount[gState.activeUploadSlot];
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
    ++gState.stagingPendingCount[gState.activeUploadSlot];

    uint8_t wasValid = gState.sectionValid[sectionIdx];
    uint8_t nowValid = (desc.flags & kSectionFlagValid) ? 1u : 0u;
    if (wasValid != nowValid) {
        gState.sectionValid[sectionIdx] = nowValid;
        gState.activeSections.fetch_add(nowValid ? 1 : -1, std::memory_order_release);
        updateValidHighWaterLocked(static_cast<uint32_t>(sectionIdx), nowValid != 0u);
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
        std::memset(gState.stagingPendingCount, 0, sizeof(gState.stagingPendingCount));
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
    gState.lastFrameFogEnd = uniforms.fogEnd;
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

bool setGraphVisBits(CommandContext* ctx, const uint32_t* words, uint32_t wordCount) {
    if (!ctx || !words || wordCount == 0u) return false;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire) || gState.graphVisWordCount == 0u) return false;

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    uint32_t* dst = gState.graphVisPtr[slot];
    if (!dst) return false;

    const uint32_t copyWords = std::min(wordCount, gState.graphVisWordCount);
    uint64_t hash = 14695981039346656037ull;
    for (uint32_t i = 0u; i < copyWords; ++i) {
        hash ^= words[i];
        hash *= 1099511628211ull;
    }
    hash ^= copyWords;
    if (gState.graphVisRevision == 0u || hash != gState.graphVisHash) {
        gState.graphVisHash = hash;
        ++gState.graphVisRevision;
    }
    if (gState.graphVisSlotRev[slot] == gState.graphVisRevision) {
        return true;
    }
    std::memcpy(dst, words, static_cast<size_t>(copyWords) * sizeof(uint32_t));
    if (copyWords < gState.graphVisWordCount) {
        // Leave slots past the supplied high-water range unculled (fail-open).
        std::memset(dst + copyWords, 0xFF,
            static_cast<size_t>(gState.graphVisWordCount - copyWords) * sizeof(uint32_t));
    }
    gState.graphVisSlotRev[slot] = gState.graphVisRevision;
    return true;
}

}  // namespace dx12mc::gpu_terrain
