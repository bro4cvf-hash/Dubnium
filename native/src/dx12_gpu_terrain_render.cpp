// Render pass dispatch and two-phase Hi-Z entry points for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain {

using namespace detail;

namespace detail {

void recordRenderPassesLocked(CommandContext* ctx, const int* passes, int passCount,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, int width, int height, bool allowMesh,
    const int* meshPhases, const bool* meshRecordVis,
    bool uavBarrierCurVis) {
    static uint32_t sDiagCount = 0;
    static uint64_t sLastDiagMs = 0;
    static uint32_t sEarlyRetMask = 0;
    const uint64_t nowMs = GetTickCount64();
    const bool diagPeriodic = (sDiagCount < 5) || (nowMs - sLastDiagMs >= 2000ull);
    auto logEarlyRet = [&](uint32_t bit, const char* reason) {
        if (diagPeriodic || !(sEarlyRetMask & bit)) {
            sEarlyRetMask |= bit;
            sLastDiagMs = nowMs;
            ++sDiagCount;
            dbgLogInfo("[gpu_terrain][diag] early-return=%s listOpen=%d inRP=%d allowMesh=%d ready=%d idxReady=%d cmdList6=%d hizTex=%d atlas=%d lightmap=%d active=%d lastSec=%u hizValid=%d",
                reason,
                (ctx && ctx->listOpen) ? 1 : 0,
                (ctx && ctx->inRenderPass) ? 1 : 0,
                allowMesh ? 1 : 0,
                gState.ready.load(std::memory_order_acquire) ? 1 : 0,
                gState.indexBufReady ? 1 : 0,
                (ctx && ctx->commandList6) ? 1 : 0,
                gState.hizTex ? 1 : 0,
                atlasView ? 1 : 0,
                lightmapView ? 1 : 0,
                gState.activeSections.load(std::memory_order_acquire),
                gState.lastSectionCount,
                gState.hizValid ? 1 : 0);
        }
    };

    if (passCount <= 0) return;
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass) {
        logEarlyRet(1u << 0, "ctx_or_rp");
        return;
    }
    if (!atlasView || !lightmapView) {
        logEarlyRet(1u << 1, "null_atlas_or_lm");
        return;
    }
    if (!gState.ready.load(std::memory_order_acquire)) {
        logEarlyRet(1u << 2, "not_ready");
        return;
    }

    const bool useMesh = allowMesh && isMeshShaderActiveLocked();
    if (!useMesh && !gState.indexBufReady) {
        logEarlyRet(1u << 3, "index_not_ready");
        return;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        logEarlyRet(1u << 4, "no_device");
        return;
    }

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    if (slot >= kFrameSlots) {
        logEarlyRet(1u << 5, "bad_slot");
        return;
    }
    if (!gState.frameUniformBuf[slot] || !gState.sectionBuffer || !gState.vertexArena) {
        logEarlyRet(1u << 6, "null_core_bufs");
        return;
    }
    if (gState.maxSections <= 0 || gState.maxVertices <= 0) {
        logEarlyRet(1u << 7, "zero_capacity");
        return;
    }
    markSlotUsed(slot);

    auto isActiveTarget = [&](Dx12Object* tex) -> bool {
        if (!tex) return false;
        for (Dx12Object* rt : ctx->activeColorTargets) {
            if (rt == tex || (rt && rt->sourceTexture == tex)) return true;
        }
        return ctx->activeDepthTarget == tex ||
               (ctx->activeDepthTarget && ctx->activeDepthTarget->sourceTexture == tex);
    };

    constexpr D3D12_RESOURCE_STATES kTerrainTexSrvState =
        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    if (atlasView->sourceTexture && atlasView->sourceTexture->resource &&
        !isActiveTarget(atlasView->sourceTexture)) {
        transitionTextureTo(ctx, atlasView->sourceTexture, kTerrainTexSrvState);
    }
    if (lightmapView->sourceTexture && lightmapView->sourceTexture->resource &&
        !isActiveTarget(lightmapView->sourceTexture)) {
        transitionTextureTo(ctx, lightmapView->sourceTexture, kTerrainTexSrvState);
    }

    int revZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;
    int flipYIdx = (gState.lastFrameFlags & kFrameFlagFlipY) ? 1 : 0;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr =
        gState.frameUniformBuf[slot]->GetGPUVirtualAddress() + gState.frameUniformActiveOffset[slot];

    // Allocate a unique transient 5-descriptor table for this batch in this command list
    // so multiple calls never overwrite earlier passes' atlas/lightmap views in-flight.
    bool tableWrapped = false;
    UINT tableIdx = gState.transientTableCursor[slot];
    if (tableIdx >= kMaxTransientPassTables) {
        tableIdx = kMaxTransientPassTables - 1;
        tableWrapped = true;
    } else {
        gState.transientTableCursor[slot] = tableIdx + 1;
    }
    UINT baseOff = kDescBaseTransient + tableIdx * kTransientTableStride;
    ID3D12Resource* atlasRes = (atlasView->sourceTexture && atlasView->sourceTexture->resource)
        ? atlasView->sourceTexture->resource.Get()
        : atlasView->resource.Get();
    ID3D12Resource* lightmapRes = (lightmapView->sourceTexture && lightmapView->sourceTexture->resource)
        ? lightmapView->sourceTexture->resource.Get()
        : lightmapView->resource.Get();
    const uint64_t atlasCpuPtr = atlasRes ? atlasView->cpuHandle.ptr : 0;
    const uint64_t lightmapCpuPtr = lightmapRes ? lightmapView->cpuHandle.ptr : 0;

    if (useMesh) {
        recordMeshPassesLocked(ctx, passes, passCount, atlasView, lightmapView, atlasRes, lightmapRes,
            atlasCpuPtr, lightmapCpuPtr, slot, tableIdx, baseOff, tableWrapped, hasDepth, revZ, flipYIdx,
            width, height, frameCbvAddr, allowMesh, meshPhases, meshRecordVis, uavBarrierCurVis,
            nowMs, diagPeriodic, sDiagCount, sLastDiagMs, sEarlyRetMask);
        return;
    }

    recordIndirectPassesLocked(ctx, passes, passCount, atlasView, lightmapView, atlasRes, lightmapRes,
        atlasCpuPtr, lightmapCpuPtr, slot, tableIdx, baseOff, tableWrapped, hasDepth, revZ, flipYIdx,
        width, height, frameCbvAddr);
}

}  // namespace detail

void renderPass(CommandContext* ctx, int pass,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* /*samplerObj*/,
    bool hasDepth, bool /*flipY*/, int width, int height) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass || !atlasView || !lightmapView) return;
    if (pass != kPassSolid && pass != kPassCutout && pass != kPassTranslucent) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    const int passes[1] = { pass };
    const bool allowMesh = (pass != kPassTranslucent);
    recordRenderPassesLocked(ctx, passes, 1, atlasView, lightmapView, hasDepth, width, height, allowMesh);
}

void renderSolidAndCutout(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* /*samplerObj*/,
    bool hasDepth, bool /*flipY*/, int width, int height) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass || !atlasView || !lightmapView) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    static constexpr int kPasses[2] = { kPassSolid, kPassCutout };
    recordRenderPassesLocked(ctx, kPasses, 2, atlasView, lightmapView, hasDepth, width, height, true);
}

bool isTwoPhaseHiZSupported() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return isMeshShaderActiveLocked() && gState.visBitsBuf[0] && gState.visBitsBuf[1];
}

void renderPhase1Solid(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* /*samplerObj*/,
    bool hasDepth, bool /*flipY*/, int width, int height) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass || !atlasView || !lightmapView) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!isMeshShaderActiveLocked() || !gState.visBitsBuf[0] || !gState.visBitsBuf[1]) return;
    static constexpr int kPasses[1] = { kPassSolid };
    const int phases[1] = { gState.hasValidPrevVis ? 1 : 0 };
    const bool recVis[1] = { true };
    recordRenderPassesLocked(ctx, kPasses, 1, atlasView, lightmapView, hasDepth, width, height,
        true, phases, recVis, false);
    // Force subsequent buildHiZ() to rebuild from the fresh Phase 1 depth buffer.
    gState.hizValid = false;
}

void renderPhase2SolidAndCutout(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* /*samplerObj*/,
    bool hasDepth, bool /*flipY*/, int width, int height) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass || !atlasView || !lightmapView) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!isMeshShaderActiveLocked() || !gState.visBitsBuf[0] || !gState.visBitsBuf[1]) return;
    if (!gState.hasValidPrevVis) {
        // Frame 0: all solid sections were already drawn in Phase 1 (phase=0, recordVis=true).
        static constexpr int kPasses[1] = { kPassCutout };
        static constexpr int kPhases[1] = { 0 };
        static constexpr bool kRecVis[1] = { false };
        recordRenderPassesLocked(ctx, kPasses, 1, atlasView, lightmapView, hasDepth, width, height,
            true, kPhases, kRecVis, false);
        gState.hasValidPrevVis = true;
        gState.visParity ^= 1u;
    } else {
        static constexpr int kPasses[2] = { kPassSolid, kPassCutout };
        static constexpr int kPhases[2] = { 2, 0 };
        static constexpr bool kRecVis[2] = { true, false };
        recordRenderPassesLocked(ctx, kPasses, 2, atlasView, lightmapView, hasDepth, width, height,
            true, kPhases, kRecVis, true);
        gState.visParity ^= 1u;
    }
}

void renderTranslucent(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* /*samplerObj*/,
    bool hasDepth, bool /*flipY*/, int width, int height) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass || !atlasView || !lightmapView) return;
    if (gState.activeTranslucentSections.load(std::memory_order_acquire) <= 0) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    static constexpr int kPasses[1] = { kPassTranslucent };
    recordRenderPassesLocked(ctx, kPasses, 1, atlasView, lightmapView, hasDepth, width, height, false);
}

void renderOpaqueInScene(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, bool flipY, int width, int height) {
    renderSolidAndCutout(ctx, atlasView, lightmapView, nullptr, hasDepth, flipY, width, height);
}

void renderTranslucentInScene(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, bool flipY, int width, int height) {
    renderTranslucent(ctx, atlasView, lightmapView, nullptr, hasDepth, flipY, width, height);
}

}  // namespace dx12mc::gpu_terrain
