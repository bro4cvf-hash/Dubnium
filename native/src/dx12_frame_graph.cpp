#include "dx12_frame_graph.h"

#include <atomic>
#include <chrono>
#include <cstdint>
#include <string>

#include "dx12_device.h"
#include "dx12_gpu_entities.h"
#include "dx12_gpu_items.h"
#include "dx12_gpu_terrain.h"
#include "dx12_pending_ranges.h"

namespace dx12mc::frame_graph {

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
    if (doItems) {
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

bool beginFramePass(CommandContext* ctx, Dx12Object* colorTex, Dx12Object* depthTex,
                    int width, int height) {
    if (!ctx || !ctx->commandList || width <= 0 || height <= 0) {
        return false;
    }
    if (!colorTex && !depthTex) {
        return false;
    }

    if (ctx->inRenderPass) {
        const bool sameColor = (colorTex == nullptr)
            ? ctx->activeColorTargets.empty()
            : (ctx->activeColorTargets.size() == 1 && ctx->activeColorTargets[0] == colorTex);
        const bool sameDepth = (ctx->activeDepthTarget == depthTex);
        if (sameColor && sameDepth) {
            return true;
        }
        std::string endErr;
        if (!endRenderPass(ctx, endErr)) {
            return false;
        }
    }

    Dx12Object* colorViews[1] = {colorTex};
    const int colorMips[1] = {0};
    const int colorClearFlags[1] = {0};  // LOAD
    const float clearColors[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    const int colorCount = colorTex ? 1 : 0;

    std::string err;
    return beginRenderPass(ctx, colorCount > 0 ? colorViews : nullptr, colorCount,
                           colorMips, colorClearFlags, clearColors,
                           depthTex, 0, 0, 0.0, 0, 0, width, height, err);
}

void endFramePass(CommandContext* ctx) {
    if (!ctx || !ctx->inRenderPass) {
        return;
    }
    std::string err;
    endRenderPass(ctx, err);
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

void getStats(uint64_t* outPrologueCalls, uint64_t* outOpaqueCalls,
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

}  // namespace dx12mc::frame_graph
