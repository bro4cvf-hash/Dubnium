#pragma once

// Compatibility shim: frame graph prologue/phase logic has been folded into dx12_scene.

#include "dx12_scene.h"

namespace dx12mc::frame_graph {

using FramePrologueParams = scene::FramePrologueParams;

inline bool runPrologue(CommandContext* ctx, const FramePrologueParams& params) {
    return scene::runPrologue(ctx, params);
}

inline bool renderTerrainOpaquePhase(CommandContext* ctx, Dx12Object* atlasView,
                                     Dx12Object* lightmapView, Dx12Object* samplerObj,
                                     bool hasDepth, bool flipY, int width, int height) {
    return scene::renderTerrainOpaquePhase(ctx, atlasView, lightmapView, samplerObj,
                                           hasDepth, flipY, width, height);
}

inline bool renderTerrainTranslucentPhase(CommandContext* ctx, Dx12Object* atlasView,
                                          Dx12Object* lightmapView, Dx12Object* samplerObj,
                                          bool hasDepth, bool flipY, int width, int height) {
    return scene::renderTerrainTranslucentPhase(ctx, atlasView, lightmapView, samplerObj,
                                                hasDepth, flipY, width, height);
}

inline void getStats(uint64_t* outPrologueCalls, uint64_t* outOpaqueCalls,
                     uint64_t* outTranslucentCalls) {
    scene::getFrameGraphStats(outPrologueCalls, outOpaqueCalls, outTranslucentCalls);
}

}  // namespace dx12mc::frame_graph
