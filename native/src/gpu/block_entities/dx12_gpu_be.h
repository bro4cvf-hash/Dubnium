#pragma once

// Dedicated GPU-driven static block-entity renderer (chests, shulkers, signs, beds, etc.).
// Reuses dx12_scene's universal root sig, bindlessHeap, whiteTex, psocache, and
// dx12_gpu_entities's vertexArena, indexArena, and bindless skin table.

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstddef>
#include <cstdint>
#include <string>

namespace dx12mc {
struct CommandContext;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::gpu_be {

// ---------------------------------------------------------------------------
// Exact binary contracts (MUST match Java Dx12GpuBlockEntitiesNative 100%)
// ---------------------------------------------------------------------------

// Bit flags packed into GpuBeInstance::lightSkinFlags bits [28..31].
static constexpr uint32_t kBeFlagCutoutDiscard  = 1u << 28;
static constexpr uint32_t kBeFlagEmissive       = 1u << 29;
static constexpr uint32_t kBeFlagSpriteUv       = 1u << 30;
static constexpr uint32_t kBeFlagShulkerLidBias = 1u << 31;

// GpuBeFrameUniforms::flags bits.
static constexpr uint32_t kBeFrameFlipY         = 1u << 0;
static constexpr uint32_t kBeFrameReverseZ      = 1u << 1;
static constexpr uint32_t kBeFrameEnableFog     = 1u << 2;
static constexpr uint32_t kBeFrameEnableHiZ     = 1u << 3;
static constexpr uint32_t kBeFrameEnableDistCull = 1u << 4;

// Sentinel for mixed skin indices inside a sub-draw range.
static constexpr uint32_t kBeMixedSkin          = 0xFFFFFFFFu;

// Pass modes match dx12_gpu_entities 1:1.
static constexpr int kBePassOpaque              = 0;
static constexpr int kBePassNoCull              = 1;
static constexpr int kBePassTranslucent         = 2;
static constexpr int kBePassGlintAdditive       = 3;
static constexpr int kBePassDecal               = 4;
static constexpr int kBePassCutoutCull          = 5;
static constexpr int kBePassCount               = 6;

// 32-byte compact static block-entity instance (3x smaller than GpuEntityPartInstance).
struct GpuBeInstance {
    float tx, ty, tz;          // offsets 0, 4, 8 (section-local translation)
    uint32_t tintColor;        // offset 12 (ARGB8: 0xAARRGGBB)
    uint32_t lightSkinFlags;   // offset 16: lmU[0..7] | lmV[8..15] | skinIndex[16..27] | flags[28..31]
    uint32_t basisAndMesh;     // offset 20: basisId[0..15] | meshId[16..31]
    uint32_t spriteAndIdx;     // offset 24: spriteId[0..15] | indexCount[16..31]
    uint32_t biasBucket;       // offset 28: 0..127 (if kBeFlagShulkerLidBias set & 0, treated as 16)
};
static_assert(sizeof(GpuBeInstance) == 32, "GpuBeInstance must be 32 bytes");
static_assert(offsetof(GpuBeInstance, tx) == 0, "tx offset");
static_assert(offsetof(GpuBeInstance, ty) == 4, "ty offset");
static_assert(offsetof(GpuBeInstance, tz) == 8, "tz offset");
static_assert(offsetof(GpuBeInstance, tintColor) == 12, "tintColor offset");
static_assert(offsetof(GpuBeInstance, lightSkinFlags) == 16, "lightSkinFlags offset");
static_assert(offsetof(GpuBeInstance, basisAndMesh) == 20, "basisAndMesh offset");
static_assert(offsetof(GpuBeInstance, spriteAndIdx) == 24, "spriteAndIdx offset");
static_assert(offsetof(GpuBeInstance, biasBucket) == 28, "biasBucket offset");

// 48-byte orthonormal / affine 3x3 basis palette entry.
struct GpuBeBasis {
    float r0[4];  // m00, m01, m02, 0
    float r1[4];  // m10, m11, m12, 0
    float r2[4];  // m20, m21, m22, 0
};
static_assert(sizeof(GpuBeBasis) == 48, "GpuBeBasis must be 48 bytes");

// 16-byte mesh descriptor palette entry.
struct GpuBeMeshDesc {
    uint32_t baseIndex;
    uint32_t indexCount;
    int32_t baseVertex;
    uint32_t flags;
};
static_assert(sizeof(GpuBeMeshDesc) == 16, "GpuBeMeshDesc must be 16 bytes");

// 16-byte sprite UV rectangle palette entry.
struct GpuBeSprite {
    float u0, v0, u1, v1;
};
static_assert(sizeof(GpuBeSprite) == 16, "GpuBeSprite must be 16 bytes");

// 256-byte per-frame CBV (camera-relative viewProj, frustum planes, lighting, fog, cull settings).
struct GpuBeFrameUniforms {
    float viewProj[16];       // 0..63 (JOML column-major -> HLSL row_major float4x4)
    float frustumPlanes[24];  // 64..159 (6 inward-facing normalized float4 planes, cam-rel)
    float lightDir0[4];       // 160..175 (normalized on CPU)
    float lightDir1[4];       // 176..191 (normalized on CPU)
    float fogColor[4];        // 192..207
    float fogStart;           // 208
    float fogEnd;             // 212
    float alphaCutoff;        // 216
    uint32_t flags;           // 220
    int32_t camBlockX;        // 224
    int32_t camBlockY;        // 228
    int32_t camBlockZ;        // 232
    float camFracX;           // 236
    float camFracY;           // 240
    float camFracZ;           // 244
    float maxDistSq;          // 248
    uint32_t sectionCount;    // 252
};
static_assert(sizeof(GpuBeFrameUniforms) == 256, "GpuBeFrameUniforms must be 256 bytes");
static_assert(offsetof(GpuBeFrameUniforms, lightDir0) == 160, "lightDir0 offset");
static_assert(offsetof(GpuBeFrameUniforms, flags) == 220, "flags offset");
static_assert(offsetof(GpuBeFrameUniforms, camBlockX) == 224, "camBlockX offset");
static_assert(offsetof(GpuBeFrameUniforms, camFracX) == 236, "camFracX offset");
static_assert(offsetof(GpuBeFrameUniforms, maxDistSq) == 248, "maxDistSq offset");
static_assert(offsetof(GpuBeFrameUniforms, sectionCount) == 252, "sectionCount offset");

// 36-byte ExecuteIndirect command stride (5 DWORD root constants + DrawArguments).
struct GpuBeDrawCmd {
    uint32_t instOffset;
    uint32_t secDxBits;
    uint32_t secDyBits;
    uint32_t secDzBits;
    uint32_t uniformSkin;
    D3D12_DRAW_ARGUMENTS draw;
};
static_assert(sizeof(GpuBeDrawCmd) == 36, "GpuBeDrawCmd must be 36 bytes");

// 64-byte GPU section sub-draw descriptor for compute culling.
struct GpuBeSectionDesc {
    int32_t ox, oy, oz;
    uint32_t passMode;
    float minX, minY, minZ;
    uint32_t instOffset;
    float maxX, maxY, maxZ;
    uint32_t instCount;
    uint32_t drawVertCount;
    uint32_t uniformSkin;
    uint32_t _pad0;
    uint32_t _pad1;
};
static_assert(sizeof(GpuBeSectionDesc) == 64, "GpuBeSectionDesc must be 64 bytes");

// Defaults
static constexpr int kDefaultMaxInstances = 262144;  // 262K * 32B = 8 MB VRAM
static constexpr int kMaxBases            = 4096;    // 4K * 48B = 192 KB
static constexpr int kMaxMeshes           = 4096;    // 4K * 16B = 64 KB
static constexpr int kMaxSprites          = 4096;    // 4K * 16B = 64 KB
static constexpr int kMaxDrawRanges       = 16384;   // 16K * 64B = 1 MB sections

// ---------------------------------------------------------------------------
// Public C++ API
// ---------------------------------------------------------------------------

bool init(int maxInstances = kDefaultMaxInstances);
void shutdown();
bool isReady();

bool syncBasesRange(const GpuBeBasis* bases, int dstStart, int count);
bool syncMeshesRange(const GpuBeMeshDesc* meshes, int dstStart, int count);
bool syncSpritesRange(const GpuBeSprite* sprites, int dstStart, int count);

bool uploadSection(uint64_t sectionKey, int ox, int oy, int oz, int passMode,
                   float minX, float minY, float minZ,
                   float maxX, float maxY, float maxZ,
                   const GpuBeInstance* instances, int instanceCount);
void removeSection(uint64_t sectionKey);
void clearSections();

void flushUploads(CommandContext* ctx);
bool hasPendingUploads();

bool setFrameUniforms(CommandContext* ctx, const GpuBeFrameUniforms& uniforms);

bool prepareAndCull(CommandContext* ctx,
                    double camX, double camY, double camZ,
                    Dx12Object* lightmapView,
                    bool hasDepth, bool flipY, bool enableHiZ,
                    float maxDistBlocks);

void drawPrepared(CommandContext* ctx, bool hasDepth, int width, int height);

void cullAndRender(CommandContext* ctx,
                   double camX, double camY, double camZ,
                   Dx12Object* lightmapView,
                   bool hasDepth, bool flipY, bool enableHiZ,
                   float maxDistBlocks,
                   int width, int height);

int getSectionCount();
int getDrawRangeCount();
int getInstanceCount();
int getBasisCount();
int getMeshCount();
int getSpriteCount();
const std::string& getLastError();

}  // namespace dx12mc::gpu_be
