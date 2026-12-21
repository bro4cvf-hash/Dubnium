// GPU compute animated-texture atlas updater dispatch implementation.

#include "dx12_gpu_anim_tex_internal.h"

#include "dx12_device.h"
#include "dx12_scene.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::gpu_anim_tex {

bool dispatchAtlasUpdates(CommandContext* ctx,
                          Dx12Object* atlasTex,
                          uint32_t mipLevel,
                          const AnimSpriteUpdate* updates,
                          uint32_t count) {
    return dispatchAtlasUpdatesEx(ctx, atlasTex, mipLevel, updates, count, false);
}

static bool dispatchAtlasUpdatesLocked(CommandContext* ctx,
                                       Dx12Object* atlasTex,
                                       uint32_t mipLevel,
                                       const AnimSpriteUpdate* updates,
                                       uint32_t count,
                                       bool keepAtlasInUav) {
    ID3D12Resource* atlasRes = atlasTex->resource.Get();
    if (!gState.ready) {
        return false;
    }

    bool isContinuation =
        gState.batchActive &&
        gState.batchCmdCtx == ctx &&
        gState.batchCmdFence == ctx->fenceValue &&
        gState.batchCmdSlot == ctx->currentListSlot &&
        gState.batchAtlasRes == atlasRes;

    D3D12_RESOURCE_DESC atlasDesc{};
    if (gState.cachedAtlasRes == atlasRes) {
        atlasDesc = gState.cachedAtlasDesc;
    } else {
        atlasDesc = atlasRes->GetDesc();
        gState.cachedAtlasRes = atlasRes;
        gState.cachedAtlasDesc = atlasDesc;
    }
    if ((atlasDesc.Flags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) == 0) {
        // Safe fallback: caller must fall back to vanilla upload without risking device removal.
        return false;
    }
    if (mipLevel >= atlasDesc.MipLevels) {
        return false;
    }

    DXGI_FORMAT rawFmt = (atlasTex->dxgiFormat != DXGI_FORMAT_UNKNOWN)
        ? atlasTex->dxgiFormat
        : atlasDesc.Format;
    DXGI_FORMAT uavFmt = uavFormatFor(rawFmt);
    if (isSrgbFormat(uavFmt) || uavFmt == DXGI_FORMAT_UNKNOWN) {
        return false;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        return false;
    }

    reclaimDeferredFreesLocked();
    maybeExecutePendingClearLocked();

    // Flush any pending render pass before emitting compute transitions.
    std::string flushErr;
    if (!flushPendingEndRenderPass(ctx, flushErr)) {
        setErr(flushErr);
        return false;
    }

    syncCommandListGenerationLocked(ctx);

    UINT slot = ctx->currentListSlot % kFrameSlots;
    if (gState.dispatchCursor[slot] >= kMaxDispatchesPerFrame) {
        return false;
    }
    if (count > gState.maxUpdatesPerDispatch) {
        return false;
    }
    if (gState.updateCursor[slot] + count > gState.maxUpdatesPerFrame) {
        return false;
    }

    // 1. Inspect tile sizes & interp/step distribution in one pass, then upload.
    const UploadBatchStats st = inspectAndUploadUpdatesLocked(slot, updates, count);
    UINT dispatchIdx = gState.dispatchCursor[slot]++;

    // 2. Reuse cached SRV (gUpdates) and UAV (gAtlasMip) descriptors per (slot, dispatchIdx).
    UINT srvIdx = dynDescIndex(slot, dispatchIdx, 0);
    UINT uavIdx = dynDescIndex(slot, dispatchIdx, 1);

    ID3D12Resource* updateBufRes = gState.updateBuf[slot].Get();
    CachedSrvDesc& srvCache = gState.srvDescCache[slot][dispatchIdx];
    if (!srvCache.valid ||
        srvCache.buffer != updateBufRes ||
        srvCache.firstElement != st.baseUpdate ||
        srvCache.numElements != count) {
        D3D12_SHADER_RESOURCE_VIEW_DESC srvDesc{};
        srvDesc.Format = DXGI_FORMAT_UNKNOWN;
        srvDesc.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        srvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srvDesc.Buffer.FirstElement = st.baseUpdate;
        srvDesc.Buffer.NumElements = count;
        srvDesc.Buffer.StructureByteStride = sizeof(AnimSpriteUpdate);
        srvDesc.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_NONE;
        dc.device->CreateShaderResourceView(updateBufRes, &srvDesc, descCpu(srvIdx));
        srvCache = { updateBufRes, st.baseUpdate, count, true };
    }

    CachedUavDesc& uavCache = gState.uavDescCache[slot][dispatchIdx];
    if (!uavCache.valid ||
        uavCache.resource != atlasRes ||
        uavCache.mipLevel != mipLevel ||
        uavCache.format != uavFmt) {
        D3D12_UNORDERED_ACCESS_VIEW_DESC uavDesc{};
        uavDesc.Format = uavFmt;
        uavDesc.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
        uavDesc.Texture2D.MipSlice = mipLevel;
        uavDesc.Texture2D.PlaneSlice = 0;
        dc.device->CreateUnorderedAccessView(atlasRes, nullptr, &uavDesc, descCpu(uavIdx));
        uavCache = { atlasRes, mipLevel, uavFmt, true };
    }

    // 3. Transition deduplicated source frame textures to NON_PIXEL_SHADER_RESOURCE and atlas to UAV.
    //    (When continuing a multi-mip batch, source textures are already in
    //    NON_PIXEL_SHADER_RESOURCE from mip 0 and are not transitioned back between mips.)
    D3D12_RESOURCE_BARRIER barriers[64];
    UINT bCount = 0;
    if (!isContinuation) {
        uint32_t gen = ++gState.curBarrierGen;
        if (gen == 0) {
            std::memset(gState.seenSlotGen, 0, sizeof(gState.seenSlotGen));
            gen = ++gState.curBarrierGen;
        }
        const size_t frameCount = gState.frames.size();
        const uint32_t maxSlot = gState.bindlessCapacity;
        for (uint32_t i = 0; i < count; ++i) {
            const AnimSpriteUpdate& u = updates[i];
            if (u.srcASlot < frameCount && u.srcASlot < maxSlot &&
                gState.seenSlotGen[u.srcASlot] != gen) {
                gState.seenSlotGen[u.srcASlot] = gen;
                if (gState.frames[u.srcASlot].inUse) {
                    ID3D12Resource* srcRes = gState.frames[u.srcASlot].resource;
                    if (srcRes && srcRes != atlasRes) {
                        appendTransition(ctx, srcRes,
                            D3D12_RESOURCE_STATE_COMMON,
                            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE,
                            barriers, bCount, 64);
                    }
                }
            }
            if ((u.flags & kFlagInterpolate) != 0u &&
                u.srcBSlot < frameCount && u.srcBSlot < maxSlot &&
                gState.seenSlotGen[u.srcBSlot] != gen) {
                gState.seenSlotGen[u.srcBSlot] = gen;
                if (gState.frames[u.srcBSlot].inUse) {
                    ID3D12Resource* srcRes = gState.frames[u.srcBSlot].resource;
                    if (srcRes && srcRes != atlasRes) {
                        appendTransition(ctx, srcRes,
                            D3D12_RESOURCE_STATE_COMMON,
                            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE,
                            barriers, bCount, 64);
                    }
                }
            }
        }
    }
    appendTransition(ctx, atlasRes,
        D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_UNORDERED_ACCESS,
        barriers, bCount, 64);
    if (bCount > 0) {
        ctx->commandList->ResourceBarrier(bCount, barriers);
    }

    // 4. Bind compute state (only on first mip of a batch) and dispatch.
    ID3D12GraphicsCommandList* list = ctx->commandList;
    const bool allStep = (st.interpCount == 0 && gState.psoStep != nullptr);
    const bool splitInterpStep = (!st.splitTileSizes && st.interpCount > 0 && st.interpCount < count &&
        st.interpPrefixContiguous && gState.psoStep != nullptr);
    ID3D12PipelineState* initialPso = allStep ? gState.psoStep.Get() : gState.pso.Get();
    if (!isContinuation) {
        bindSingleDescHeap(ctx, scene::getBindlessHeap(), false);
        bindComputeRootSig(ctx, gState.rootSig.Get());
        list->SetPipelineState(initialPso);
        list->SetComputeRootDescriptorTable(4, descGpu(kBindlessBase));
    } else {
        // Always restore initialPso on continuation mips because a prior splitInterpStep
        // dispatch leaves psoStep (CSMainStep) bound.
        list->SetPipelineState(initialPso);
    }

    list->SetComputeRootDescriptorTable(2, descGpu(srvIdx));
    list->SetComputeRootDescriptorTable(3, descGpu(uavIdx));

    if (st.splitTileSizes) {
        uint32_t constsSmall[4] = { st.smallCount, 0u, std::max(st.smallMaxW, st.smallMaxH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, constsSmall, 0);
        list->Dispatch((st.smallMaxW + 7u) / 8u, (st.smallMaxH + 7u) / 8u, st.smallCount);

        uint32_t constsLarge[4] = { st.largeCount, st.smallCount, std::max(st.largeMaxW, st.largeMaxH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, constsLarge, 0);
        list->Dispatch((st.largeMaxW + 7u) / 8u, (st.largeMaxH + 7u) / 8u, st.largeCount);
    } else if (splitInterpStep) {
        UINT groupsX = (st.maxTileW + 7u) / 8u;
        UINT groupsY = (st.maxTileH + 7u) / 8u;
        uint32_t constsInterp[4] = { st.interpCount, 0u, std::max(st.maxTileW, st.maxTileH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, constsInterp, 0);
        list->Dispatch(groupsX, groupsY, st.interpCount);

        list->SetPipelineState(gState.psoStep.Get());
        uint32_t constsStep[4] = { count - st.interpCount, st.interpCount, std::max(st.maxTileW, st.maxTileH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, constsStep, 0);
        list->Dispatch(groupsX, groupsY, count - st.interpCount);
    } else {
        uint32_t consts[4] = { count, 0u, std::max(st.maxTileW, st.maxTileH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, consts, 0);
        UINT groupsX = (st.maxTileW + 7u) / 8u;
        UINT groupsY = (st.maxTileH + 7u) / 8u;
        list->Dispatch(groupsX, groupsY, count);
    }
    gState.lastDispatchFence = std::max(gState.lastDispatchFence, dc.queueFenceValue.load(std::memory_order_acquire) + 1);

    // 6. Collapse barriers across multi-mip dispatches: only emit the single UAV barrier,
    //    UAV -> COMMON transition, and state cache invalidation on the final mip.
    if (keepAtlasInUav) {
        gState.batchActive = true;
        gState.batchCmdCtx = ctx;
        gState.batchCmdFence = ctx->fenceValue;
        gState.batchCmdSlot = ctx->currentListSlot;
        gState.batchAtlasRes = atlasRes;
    } else {
        gState.batchActive = false;
        gState.batchCmdCtx = nullptr;
        gState.batchCmdFence = UINT64_MAX;
        gState.batchCmdSlot = UINT_MAX;
        gState.batchAtlasRes = nullptr;
        emitAtlasFinalizeBarrierLocked(ctx, atlasRes);
    }
    return true;
}

void finalizeAtlas(CommandContext* ctx, Dx12Object* atlasTex) {
    if (!ctx || !ctx->commandList || !atlasTex || !atlasTex->resource) {
        return;
    }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.batchActive || gState.batchAtlasRes != atlasTex->resource.Get()) {
        return;
    }
    gState.batchActive = false;
    gState.batchCmdCtx = nullptr;
    gState.batchCmdFence = UINT64_MAX;
    gState.batchCmdSlot = UINT_MAX;
    gState.batchAtlasRes = nullptr;

    emitAtlasFinalizeBarrierLocked(ctx, atlasTex->resource.Get());
}

bool dispatchAtlasUpdatesEx(CommandContext* ctx,
                            Dx12Object* atlasTex,
                            uint32_t mipLevel,
                            const AnimSpriteUpdate* updates,
                            uint32_t count,
                            bool keepAtlasInUav) {
    if (!ctx || !ctx->commandList || !atlasTex || !atlasTex->resource || !updates || count == 0) {
        return false;
    }
    std::lock_guard<std::mutex> lock(gState.mutex);
    return dispatchAtlasUpdatesLocked(ctx, atlasTex, mipLevel, updates, count, keepAtlasInUav);
}

bool dispatchAtlasMips(CommandContext* ctx,
                       Dx12Object* atlasTex,
                       const uint32_t* mipLevels,
                       const uint32_t* counts,
                       uint32_t mipCount,
                       const AnimSpriteUpdate* updates,
                       uint32_t totalUpdates) {
    if (!ctx || !ctx->commandList || !atlasTex || !atlasTex->resource ||
        !mipLevels || !counts || mipCount == 0 || !updates || totalUpdates == 0) {
        return false;
    }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;
    uint32_t offset = 0;
    bool dispatchedAny = false;
    for (uint32_t m = 0; m < mipCount; ++m) {
        const uint32_t cnt = counts[m];
        if (cnt == 0 || offset + cnt > totalUpdates) {
            if (dispatchedAny && gState.batchActive && gState.batchAtlasRes == atlasTex->resource.Get()) {
                gState.batchActive = false;
                gState.batchCmdCtx = nullptr;
                gState.batchCmdFence = UINT64_MAX;
                gState.batchCmdSlot = UINT_MAX;
                gState.batchAtlasRes = nullptr;
                emitAtlasFinalizeBarrierLocked(ctx, atlasTex->resource.Get());
            }
            return false;
        }
        const bool keepOpen = (m + 1u < mipCount);
        if (!dispatchAtlasUpdatesLocked(ctx, atlasTex, mipLevels[m], updates + offset, cnt, keepOpen)) {
            if (dispatchedAny && gState.batchActive && gState.batchAtlasRes == atlasTex->resource.Get()) {
                gState.batchActive = false;
                gState.batchCmdCtx = nullptr;
                gState.batchCmdFence = UINT64_MAX;
                gState.batchCmdSlot = UINT_MAX;
                gState.batchAtlasRes = nullptr;
                emitAtlasFinalizeBarrierLocked(ctx, atlasTex->resource.Get());
            }
            return false;
        }
        dispatchedAny = true;
        offset += cnt;
    }
    return dispatchedAny;
}

}  // namespace dx12mc::gpu_anim_tex
