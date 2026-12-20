#pragma once

// Native frame graph coordinator for DirectXmod (Wave 3).
// Orchestrates single-heap frame prologue (staging upload flushes, Hi-Z pyramid
// build, compute culling), thin render-pass helpers, and terrain opaque/translucent
// render phases with lightweight atomic diagnostics.

#include <cstdint>

namespace dx12mc {
struct CommandContext;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::frame_graph {

struct FramePrologueParams {
    Dx12Object* depthTex = nullptr;   // nullable; non-null + depthW/H > 0 runs buildHiZ
    int depthW = 0;
    int depthH = 0;
    int maxSectionCount = 0;          // > 0 runs gpu_terrain::dispatchCull
    bool flushTerrainUploads = false;
    bool flushEntityUploads = false;
    bool flushItemUploads = false;
};

// Must be called OUTSIDE any render pass.
// Binds gCtx.drawHeap once, flushes requested staging uploads, optionally builds
// Hi-Z pyramid and dispatches terrain compute culling.
bool runPrologue(CommandContext* ctx, const FramePrologueParams& params);

// Thin native helper calling beginRenderPass (LOAD flags, clear=0) if not already
// in a render pass on the same attachments.
bool beginFramePass(CommandContext* ctx, Dx12Object* colorTex, Dx12Object* depthTex,
                    int width, int height);

// Calls endRenderPass if ctx->inRenderPass.
void endFramePass(CommandContext* ctx);

// Calls ensureDrawHeapBound(ctx) + gpu_terrain::renderSolidAndCutout(...).
bool renderTerrainOpaquePhase(CommandContext* ctx, Dx12Object* atlasView,
                              Dx12Object* lightmapView, Dx12Object* samplerObj,
                              bool hasDepth, bool flipY, int width, int height);

// Calls ensureDrawHeapBound(ctx) + gpu_terrain::renderTranslucent(...).
bool renderTerrainTranslucentPhase(CommandContext* ctx, Dx12Object* atlasView,
                                   Dx12Object* lightmapView, Dx12Object* samplerObj,
                                   bool hasDepth, bool flipY, int width, int height);

// Read diagnostic counters. Any output pointer may be null.
void getStats(uint64_t* outPrologueCalls, uint64_t* outOpaqueCalls,
              uint64_t* outTranslucentCalls);

}  // namespace dx12mc::frame_graph
