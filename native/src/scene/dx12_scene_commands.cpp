// Scene command stream dispatch (opcode execution) for dx12_scene::executeFrameGraph.

#include "dx12_scene_internal.h"

#include "dx12_device.h"
#include "dx12_gpu_anim_tex.h"
#include "dx12_gpu_entities.h"
#include "dx12_gpu_items.h"
#include "dx12_gpu_particles.h"
#include "dx12_gpu_terrain.h"
#include "dx12_gpu_ui_text.h"
#include "dx12_gpu_weather.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::scene {

bool dispatchSceneCommand(CommandContext* ctx,
                          ID3D12GraphicsCommandList* list,
                          const uint8_t* slotPtr,
                          const SceneCmd& cmd,
                          Dx12Object* colorTarget,
                          Dx12Object* depthTarget,
                          int width,
                          int height,
                          bool& passOpen,
                          std::string& passErr) {
    auto ensurePassOpen = [&]() -> bool {
        if (passOpen) return true;
        if (!colorTarget && !depthTarget) return true; // headless/test mode
        if (width <= 0 || height <= 0) return true;
        Dx12Object* colors[1] = { colorTarget };
        int clearFlags[1] = { 0 };
        float clearColors[4] = { 0.0f, 0.0f, 0.0f, 1.0f };
        int colorCount = colorTarget ? 1 : 0;
        if (!beginRenderPass(ctx, colors, colorCount, nullptr, clearFlags, clearColors,
                             depthTarget, 0, 0, 0.0, 0, 0, width, height, passErr)) {
            setError("beginRenderPass failed: " + passErr);
            return false;
        }
        passOpen = true;
        return true;
    };

    auto ensurePassClosed = [&]() {
        if (!passOpen) return;
        flushBatchedBarriers(list, gScene.barrierBatch);
        endRenderPass(ctx, passErr);
        passOpen = false;
    };

    switch (cmd.opcode) {
    case kCmdClear: {
        ensurePassClosed();
        if (colorTarget) {
            float r = 0.0f, g = 0.0f, b = 0.0f, a = 1.0f;
            std::memcpy(&r, &cmd.arg0, sizeof(float));
            std::memcpy(&g, &cmd.arg1, sizeof(float));
            std::memcpy(&b, &cmd.arg2, sizeof(float));
            std::memcpy(&a, &cmd.arg3, sizeof(float));
            clearColorTexture(ctx, colorTarget, r, g, b, a, passErr);
        }
        if (depthTarget && (cmd.flags & 1u) != 0) {
            clearDepthTexture(ctx, depthTarget, 0.0, passErr);
        }
        break;
    }
    case kCmdTerrainOpaque: {
        flushPendingStaticCopies(ctx);
        const bool hasDepth = (cmd.flags & 1u) != 0 || (depthTarget != nullptr);
        const bool flipY = (cmd.flags & 2u) != 0;
        const bool doHiZ = (cmd.flags & 4u) != 0;
        const bool doCull = (cmd.flags & 8u) != 0;
        if ((doHiZ || doCull) && gpu_terrain::isReady()) {
            ensurePassClosed();
            if (doHiZ && depthTarget) {
                gpu_terrain::buildHiZ(ctx, depthTarget, width, height);
            }
            if (doCull) {
                const int maxSec = (cmd.arg0 > 0u)
                    ? static_cast<int>(cmd.arg0)
                    : static_cast<int>(gScene.maxSections);
                gpu_terrain::dispatchCull(ctx, maxSec);
            }
            list->SetGraphicsRootSignature(gScene.rootSignature.Get());
            list->SetComputeRootSignature(gScene.rootSignature.Get());
        }
        if (!ensurePassOpen()) return false;
        uint32_t rc[8] = {
            cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
            cmd.arg2, cmd.arg3,
            static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
            static_cast<uint32_t>(cmd.payloadOffset >> 32)
        };
        list->SetGraphicsRoot32BitConstants(0, 8, rc, 0);
        const uint64_t atlasPtr = (static_cast<uint64_t>(cmd.arg3) << 32) | cmd.arg2;
        const uint64_t lightmapPtr = cmd.payloadOffset;
        if (atlasPtr != 0 && lightmapPtr != 0 && gpu_terrain::isReady()) {
            gpu_terrain::renderOpaqueInScene(
                ctx,
                reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(atlasPtr)),
                reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(lightmapPtr)),
                hasDepth, flipY, width, height);
        }
        break;
    }
    case kCmdTerrainTranslucent: {
        if (!ensurePassOpen()) return false;
        uint32_t rc[8] = {
            cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
            cmd.arg2, cmd.arg3,
            static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
            static_cast<uint32_t>(cmd.payloadOffset >> 32)
        };
        list->SetGraphicsRoot32BitConstants(0, 8, rc, 0);
        const bool hasDepth = (cmd.flags & 1u) != 0 || (depthTarget != nullptr);
        const bool flipY = (cmd.flags & 2u) != 0;
        const uint64_t atlasPtr = (static_cast<uint64_t>(cmd.arg3) << 32) | cmd.arg2;
        const uint64_t lightmapPtr = cmd.payloadOffset;
        if (atlasPtr != 0 && lightmapPtr != 0 && gpu_terrain::isReady()) {
            gpu_terrain::renderTranslucentInScene(
                ctx,
                reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(atlasPtr)),
                reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(lightmapPtr)),
                hasDepth, flipY, width, height);
        }
        break;
    }
    case kCmdInstancesSolid:
    case kCmdInstancesTranslucent: {
        if (!ensurePassOpen()) return false;
        uint32_t rc[8] = {
            cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
            cmd.arg2, cmd.arg3,
            static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
            static_cast<uint32_t>(cmd.payloadOffset >> 32)
        };
        list->SetGraphicsRoot32BitConstants(0, 8, rc, 0);
        if (cmd.arg0 > 0u && cmd.payloadOffset < kSceneFrameRingSlotBytes) {
            const bool hasDepth = (cmd.flags & 1u) != 0 || (depthTarget != nullptr);
            const bool flipY = (cmd.flags & 2u) != 0;
            const bool targetItems = (cmd.flags & 4u) != 0;
            const uint64_t lmPtrRaw = (static_cast<uint64_t>(cmd.arg3) << 32) | cmd.arg2;
            Dx12Object* lightmapPtr = (lmPtrRaw != 0)
                ? reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(lmPtrRaw))
                : nullptr;
            const uint64_t avail = kSceneFrameRingSlotBytes - cmd.payloadOffset;
            if (targetItems) {
                const uint64_t need = static_cast<uint64_t>(cmd.arg0) * sizeof(gpu_items::GpuItemInstance);
                if (need <= avail && gpu_items::isReady()) {
                    gpu_items::renderPass(
                        ctx, static_cast<int>(cmd.arg1),
                        reinterpret_cast<const gpu_items::GpuItemInstance*>(slotPtr + cmd.payloadOffset),
                        cmd.arg0, nullptr, lightmapPtr, hasDepth, flipY,
                        static_cast<uint32_t>(std::max(0, width)),
                        static_cast<uint32_t>(std::max(0, height)));
                }
            } else {
                const uint64_t need = static_cast<uint64_t>(cmd.arg0) * sizeof(gpu_entities::GpuEntityPartInstance);
                if (need <= avail && gpu_entities::isReady()) {
                    gpu_entities::renderParts(
                        ctx, static_cast<int>(cmd.arg1),
                        reinterpret_cast<const gpu_entities::GpuEntityPartInstance*>(slotPtr + cmd.payloadOffset),
                        static_cast<int>(cmd.arg0), lightmapPtr, hasDepth, flipY,
                        width, height);
                }
            }
        }
        break;
    }
    case kCmdUiQuadBatch: {
        if (!ensurePassOpen()) return false;
        uint32_t rc[8] = {
            cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
            cmd.arg2, cmd.arg3,
            static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
            static_cast<uint32_t>(cmd.payloadOffset >> 32)
        };
        list->SetGraphicsRoot32BitConstants(0, 8, rc, 0);
        if (cmd.arg0 > 0u && cmd.payloadOffset < kSceneFrameRingSlotBytes && gpu_ui_text::isReady()) {
            const uint64_t avail = kSceneFrameRingSlotBytes - cmd.payloadOffset;
            const uint64_t need = static_cast<uint64_t>(cmd.arg0) * sizeof(gpu_ui_text::GpuUiQuadInstance);
            if (need <= avail) {
                const bool hasDepth = (cmd.flags & 1u) != 0 || (depthTarget != nullptr);
                gpu_ui_text::renderUiQuads(
                    ctx,
                    reinterpret_cast<const gpu_ui_text::GpuUiQuadInstance*>(slotPtr + cmd.payloadOffset),
                    cmd.arg0,
                    static_cast<uint32_t>(std::max(0, width)),
                    static_cast<uint32_t>(std::max(0, height)),
                    hasDepth);
            }
        }
        break;
    }
    case kCmdParticlesCompute: {
        uint32_t rc[8] = {
            cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
            cmd.arg2, cmd.arg3,
            static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
            static_cast<uint32_t>(cmd.payloadOffset >> 32)
        };
        if (cmd.arg0 > 0u && cmd.payloadOffset < kSceneFrameRingSlotBytes && gpu_particles::isReady()) {
            const uint64_t avail = kSceneFrameRingSlotBytes - cmd.payloadOffset;
            const uint64_t need = static_cast<uint64_t>(cmd.arg0) * sizeof(gpu_particles::GpuParticleInstance);
            if (need <= avail) {
                if (!ensurePassOpen()) return false;
                list->SetComputeRoot32BitConstants(0, 8, rc, 0);
                list->SetGraphicsRoot32BitConstants(0, 8, rc, 0);
                const bool hasDepth = (cmd.flags & 1u) != 0 || (depthTarget != nullptr);
                const bool flipY = (cmd.flags & 2u) != 0;
                const bool translucent = (cmd.flags & 4u) != 0;
                const uint64_t atlasPtrRaw = (static_cast<uint64_t>(cmd.arg3) << 32) | cmd.arg2;
                Dx12Object* atlasPtr = (atlasPtrRaw != 0)
                    ? reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(atlasPtrRaw))
                    : nullptr;
                gpu_particles::renderBatch(
                    ctx,
                    reinterpret_cast<const gpu_particles::GpuParticleInstance*>(slotPtr + cmd.payloadOffset),
                    cmd.arg0,
                    atlasPtr,
                    nullptr,
                    translucent,
                    hasDepth,
                    flipY,
                    static_cast<uint32_t>(std::max(0, width)),
                    static_cast<uint32_t>(std::max(0, height)));
                list->SetGraphicsRootSignature(gScene.rootSignature.Get());
                list->SetComputeRootSignature(gScene.rootSignature.Get());
                break;
            }
        }
        ensurePassClosed();
        list->SetComputeRoot32BitConstants(0, 8, rc, 0);
        break;
    }
    case kCmdWeatherBatch: {
        if (!ensurePassOpen()) return false;
        uint32_t rc[8] = {
            cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
            cmd.arg2, cmd.arg3,
            static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
            static_cast<uint32_t>(cmd.payloadOffset >> 32)
        };
        list->SetGraphicsRoot32BitConstants(0, 8, rc, 0);
        if (cmd.arg0 > 0u && cmd.payloadOffset < kSceneFrameRingSlotBytes && gpu_weather::isReady()) {
            const uint64_t avail = kSceneFrameRingSlotBytes - cmd.payloadOffset;
            const uint64_t need = static_cast<uint64_t>(cmd.arg0) * sizeof(gpu_weather::GpuWeatherColumn);
            if (need <= avail) {
                const bool hasDepth = (cmd.flags & 1u) != 0 || (depthTarget != nullptr);
                const bool flipY = (cmd.flags & 2u) != 0;
                const uint64_t weatherPtrRaw = (static_cast<uint64_t>(cmd.arg3) << 32) | cmd.arg2;
                Dx12Object* weatherPtr = (weatherPtrRaw != 0)
                    ? reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(weatherPtrRaw))
                    : nullptr;
                gpu_weather::renderColumns(
                    ctx,
                    reinterpret_cast<const gpu_weather::GpuWeatherColumn*>(slotPtr + cmd.payloadOffset),
                    cmd.arg0,
                    weatherPtr,
                    nullptr,
                    hasDepth,
                    flipY,
                    static_cast<uint32_t>(std::max(0, width)),
                    static_cast<uint32_t>(std::max(0, height)));
                list->SetGraphicsRootSignature(gScene.rootSignature.Get());
                list->SetComputeRootSignature(gScene.rootSignature.Get());
            }
        }
        break;
    }
    case kCmdAnimTexCompute: {
        ensurePassClosed();
        uint32_t rc[8] = {
            cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
            cmd.arg2, cmd.arg3,
            static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
            static_cast<uint32_t>(cmd.payloadOffset >> 32)
        };
        list->SetComputeRoot32BitConstants(0, 8, rc, 0);
        if (cmd.arg0 > 0u && cmd.payloadOffset < kSceneFrameRingSlotBytes && gpu_anim_tex::isReady()) {
            const uint64_t atlasPtr = (static_cast<uint64_t>(cmd.arg3) << 32) | cmd.arg2;
            const uint64_t avail = kSceneFrameRingSlotBytes - cmd.payloadOffset;
            const uint64_t need = static_cast<uint64_t>(cmd.arg0) * sizeof(gpu_anim_tex::AnimSpriteUpdate);
            if (atlasPtr != 0 && need <= avail) {
                gpu_anim_tex::dispatchAtlasUpdatesEx(
                    ctx,
                    reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(atlasPtr)),
                    cmd.arg1,
                    reinterpret_cast<const gpu_anim_tex::AnimSpriteUpdate*>(slotPtr + cmd.payloadOffset),
                    cmd.arg0,
                    (cmd.flags & 1u) != 0);
                list->SetGraphicsRootSignature(gScene.rootSignature.Get());
                list->SetComputeRootSignature(gScene.rootSignature.Get());
            }
        }
        break;
    }
    case kCmdBarrierFlush: {
        flushBatchedBarriers(list, gScene.barrierBatch);
        break;
    }
    default:
        // Unknown opcode: ignore gracefully to preserve forward compatibility.
        break;
    }
    return true;
}

}  // namespace dx12mc::scene
