#pragma once

// GPU compute animated-texture atlas updater for DirectXmod (MC 26.2).
// Replaces per-sprite CPU/CopyTextureRegion animation uploads with a single
// cs_5_1 compute dispatch per mip level reading from a bindless Texture2D[1024]
// frame table and writing directly into the target atlas mip UAV.

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstdint>

namespace dx12mc {
struct CommandContext;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::gpu_anim_tex {

static constexpr uint32_t kMaxBindlessFrames = 1024;
static constexpr uint32_t kDefaultMaxUpdatesPerDispatch = 1024;

// Flag bits for AnimSpriteUpdate::flags
static constexpr uint32_t kFlagInterpolate = 1u << 0;
// Optional hint set by batcher (informational; sizeof remains 48 bytes)
static constexpr uint32_t kFlagSmallTile   = 1u << 1;

// Exact 48-byte per-sprite update record.
struct AnimSpriteUpdate {
    uint32_t srcASlot;    // bindless SRV index
    uint32_t srcBSlot;    // bindless SRV index; ignored when (flags & 1) == 0
    uint32_t dstX;
    uint32_t dstY;
    uint32_t width;
    uint32_t height;
    uint32_t mipLevel;
    uint32_t flags;       // bit0 = interpolate
    float blendFactor;    // 0..1 lerp between srcA and srcB
    uint32_t padding;     // border px per side at this mip
    uint32_t pad1;
    uint32_t pad2;
};
static_assert(sizeof(AnimSpriteUpdate) == 48, "AnimSpriteUpdate must be 48 bytes");

bool init(uint32_t maxUpdatesPerDispatch = kDefaultMaxUpdatesPerDispatch);
void shutdown();
bool isReady();

// Registers a frame TextureView/Texture SRV in the bindless TEXTURE2D[1024] heap.
// Caches by underlying ID3D12Resource*. Returns UINT32_MAX on failure.
uint32_t registerFrameTex(Dx12Object* texView);

// Clears cached frame slots (call on resource reload / shutdown).
void clearFrameCache();

// Monotonic generation bumped whenever cached bindless frame slots are cleared.
// Callers caching slot indices across atlases must invalidate when this changes.
uint64_t getCacheGeneration();

// Dispatches a single compute pass updating all dirty sprites in atlasTex's mipLevel.
// Returns false safely if unavailable or atlasTex lacks ALLOW_UNORDERED_ACCESS.
bool dispatchAtlasUpdates(CommandContext* ctx,
                          Dx12Object* atlasTex,
                          uint32_t mipLevel,
                          const AnimSpriteUpdate* updates,
                          uint32_t count);

// Extended dispatch allowing multi-mip callers to keep atlasTex in UNORDERED_ACCESS
// across consecutive mips (collapsing per-mip UAV/COMMON barriers into 1 enter + 1 exit)
// and skipping redundant root-sig/PSO/bindless-table rebinds.
// Pass keepAtlasInUav=true for mips 0..N-2 and keepAtlasInUav=false for the final mip.
bool dispatchAtlasUpdatesEx(CommandContext* ctx,
                            Dx12Object* atlasTex,
                            uint32_t mipLevel,
                            const AnimSpriteUpdate* updates,
                            uint32_t count,
                            bool keepAtlasInUav);

// Emits the closing UAV barrier + UAV -> COMMON transition and invalidates command
// state caches if a multi-mip batch kept atlasTex in UNORDERED_ACCESS (e.g. early abort).
void finalizeAtlas(CommandContext* ctx, Dx12Object* atlasTex);

// Dispatches consecutive mip levels in a single mutex lock acquisition, collapsing
// source/atlas barriers to one enter + one finalize transition across all mips.
bool dispatchAtlasMips(CommandContext* ctx,
                       Dx12Object* atlasTex,
                       const uint32_t* mipLevels,
                       const uint32_t* counts,
                       uint32_t mipCount,
                       const AnimSpriteUpdate* updates,
                       uint32_t totalUpdates);

}  // namespace dx12mc::gpu_anim_tex

namespace dx12mc {
namespace gat = gpu_anim_tex;
}  // namespace dx12mc
