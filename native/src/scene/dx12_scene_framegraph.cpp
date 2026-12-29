// Frame graph execution, prologue orchestration, and phase helpers for dx12_scene.

#include "dx12_scene_internal.h"

#include "dx12_device.h"
#include "dx12_gpu_entities.h"
#include "dx12_gpu_items.h"
#include "dx12_gpu_terrain.h"

#include <atomic>
#include <chrono>

namespace dx12mc::scene {

bool executeFrameGraph(CommandContext* ctx,
                       int frameSlot,
                       uint64_t cmdOffset,
                       uint64_t cmdCount,
                       Dx12Object* colorTarget,
                       Dx12Object* depthTarget,
                       int width,
                       int height) {
    if (!gScene.initialized) {
        setError("executeFrameGraph: scene engine not initialized");
        return false;
    }
    if (!ctx || !ctx->commandList || !ctx->listOpen) {
        setError("executeFrameGraph: invalid or closed CommandContext");
        return false;
    }
    if (frameSlot < 0 || frameSlot >= static_cast<int>(kSceneFrameSlots)) {
        setError("executeFrameGraph: frameSlot out of range");
        return false;
    }

    const uint64_t cmdBytes = cmdCount * sizeof(SceneCmd);
    if (cmdCount > 0 &&
        (cmdOffset > kSceneFrameRingSlotBytes ||
         cmdBytes > kSceneFrameRingSlotBytes - cmdOffset)) {
        setError("executeFrameGraph: command stream out of dynamicRing slot bounds");
        return false;
    }

    ID3D12GraphicsCommandList* list = ctx->commandList;
    gScene.barrierBatch.clear();
    ensureWhiteTexUploaded(list);

    // Flush any queued inline copies (when COPY queue is disabled) & dirty section updates.
    if (gScene.hasPendingFrameWork.load(std::memory_order_acquire) ||
        gScene.pendingSectionCount.load(std::memory_order_acquire) > 0) {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        flushPendingInlineCopiesLocked(list);
        pollCompletedStaticCopiesLocked();
        flushDirtySectionCopiesLocked(list);
        gScene.hasPendingFrameWork.store(
            !gScene.pendingInlineCopies.empty() || !gScene.dirtySectionSlots.empty(),
            std::memory_order_release);
    }
    flushBatchedBarriers(list, gScene.barrierBatch);

    // Bind the single global bindless descriptor heap + universal root signature ONCE (cached on ctx).
    bindSingleDescHeap(ctx, gScene.bindlessHeap.Get(), false);
    bindGraphicsRootSig(ctx, gScene.rootSignature.Get());
    bindComputeRootSig(ctx, gScene.rootSignature.Get());

    const uint8_t* slotPtr = gScene.dynamicRingPtr
        + static_cast<size_t>(frameSlot) * kSceneFrameRingSlotBytes;
    const SceneCmd* cmds = (cmdCount > 0)
        ? reinterpret_cast<const SceneCmd*>(slotPtr + cmdOffset)
        : nullptr;

    bool passOpen = (ctx->inRenderPass != 0);
    std::string passErr;

    for (uint64_t i = 0; i < cmdCount; ++i) {
        if (!dispatchSceneCommand(ctx, list, slotPtr, cmds[i], colorTarget, depthTarget,
                                  width, height, passOpen, passErr)) {
            return false;
        }
    }

    flushBatchedBarriers(list, gScene.barrierBatch);
    invalidateCommandStateCaches(ctx);
    return true;
}

namespace {

std::atomic<uint64_t> gPrologueCalls{0};
std::atomic<uint64_t> gOpaqueCalls{0};
std::atomic<uint64_t> gTranslucentCalls{0};
std::atomic<uint64_t> gLastPrologueUs{0};

}  // namespace

bool runPrologue(CommandContext* ctx, const FramePrologueParams& params) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || ctx->inRenderPass) {
        return false;
    }

    const bool terrainReady = (params.flushTerrainUploads ||
                               (params.depthTex && params.depthW > 0 && params.depthH > 0) ||
                               params.maxSectionCount > 0)
        ? gpu_terrain::isReady()
        : false;
    const bool doTerrain = params.flushTerrainUploads && terrainReady;
    const bool doEntities = params.flushEntityUploads && gpu_entities::isReady();
    const bool doItems = params.flushItemUploads && gpu_items::isReady();
    const bool doHiZ = (params.depthTex != nullptr) && params.depthW > 0 && params.depthH > 0 && terrainReady;
    const bool doCull = (params.maxSectionCount > 0) && terrainReady;
    if (!doTerrain && !doEntities && !doItems && !doHiZ && !doCull) {
        return false;
    }

    const auto start = std::chrono::steady_clock::now();

    // Bind the shared draw heap once; never swap heaps between engines.
    // Each engine owns its conservative per-slot PendingRanges upload tracker flushed here.
    ensureDrawHeapBound(ctx);

    if (doTerrain) {
        gpu_terrain::flushUploads(ctx);
    }
    if (doEntities) {
        gpu_entities::flushMeshUploads(ctx);
    }
    if (doItems && !gpu_items::isUsingSharedArena()) {
        gpu_items::flushUploads(ctx);
    }

    if (doHiZ) {
        gpu_terrain::buildHiZ(ctx, params.depthTex, params.depthW, params.depthH);
    }
    if (doCull) {
        gpu_terrain::dispatchCull(ctx, params.maxSectionCount);
    }

    const auto end = std::chrono::steady_clock::now();
    const uint64_t us = static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::microseconds>(end - start).count());
    gLastPrologueUs.store(us, std::memory_order_relaxed);
    gPrologueCalls.fetch_add(1, std::memory_order_relaxed);
    return true;
}

bool renderTerrainOpaquePhase(CommandContext* ctx, Dx12Object* atlasView,
                              Dx12Object* lightmapView, Dx12Object* samplerObj,
                              bool hasDepth, bool flipY, int width, int height) {
    if (!ctx || !ctx->commandList || !gpu_terrain::isReady()) {
        return false;
    }

    ensureDrawHeapBound(ctx);
    gpu_terrain::renderSolidAndCutout(ctx, atlasView, lightmapView, samplerObj,
                                      hasDepth, flipY, width, height);
    gOpaqueCalls.fetch_add(1, std::memory_order_relaxed);
    return true;
}

bool renderTerrainTranslucentPhase(CommandContext* ctx, Dx12Object* atlasView,
                                   Dx12Object* lightmapView, Dx12Object* samplerObj,
                                   bool hasDepth, bool flipY, int width, int height) {
    if (!ctx || !ctx->commandList || !gpu_terrain::isReady()) {
        return false;
    }

    ensureDrawHeapBound(ctx);
    gpu_terrain::renderTranslucent(ctx, atlasView, lightmapView, samplerObj,
                                   hasDepth, flipY, width, height);
    gTranslucentCalls.fetch_add(1, std::memory_order_relaxed);
    return true;
}

void getFrameGraphStats(uint64_t* outPrologueCalls, uint64_t* outOpaqueCalls,
                        uint64_t* outTranslucentCalls) {
    if (outPrologueCalls) {
        *outPrologueCalls = gPrologueCalls.load(std::memory_order_relaxed);
    }
    if (outOpaqueCalls) {
        *outOpaqueCalls = gOpaqueCalls.load(std::memory_order_relaxed);
    }
    if (outTranslucentCalls) {
        *outTranslucentCalls = gTranslucentCalls.load(std::memory_order_relaxed);
    }
}

}  // namespace dx12mc::scene
