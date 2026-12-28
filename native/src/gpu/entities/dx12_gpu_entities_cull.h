#pragma once

// Pure native C++ batched entity AABB + distance + frustum cull kernel (Wave 3).
// Zero D3D12 / JNI dependencies; compiles standalone with MSVC /W3 /std:c++17 /MD.
// Matches EntityRenderDistCache.java and EntityCullBoxMemoMixin / FrustumAccessor#dx12$cubeInFrustum.

#include <cstddef>
#include <cstdint>

namespace dx12mc::gpu_entities {

// 32-byte per-entity world-space culling input.
struct EntityCullInput {
    float minX, minY, minZ;
    float maxX, maxY, maxZ;
    float viewDistScale;  // vanilla Entity.getViewScale() (typically 1.0f); <= 0 skips vanilla dist check
    float pad;
};
static_assert(sizeof(EntityCullInput) == 32, "EntityCullInput must be 32 bytes");
static_assert(offsetof(EntityCullInput, minX) == 0, "minX offset");
static_assert(offsetof(EntityCullInput, maxX) == 12, "maxX offset");
static_assert(offsetof(EntityCullInput, viewDistScale) == 24, "viewDistScale offset");
static_assert(offsetof(EntityCullInput, pad) == 28, "pad offset");

// 96-byte camera-relative frustum planes (6 planes, inward-pointing normals).
// Inside test: maxCornerDot(plane.n, boxRelToCam) + plane.d >= 0 for all 6 planes.
struct CullFrustumPlanes {
    struct Plane {
        float nx, ny, nz, d;
    };
    Plane planes[6];
};
static_assert(sizeof(CullFrustumPlanes) == 96, "CullFrustumPlanes must be 96 bytes");
static_assert(offsetof(CullFrustumPlanes, planes) == 0, "planes offset");

// Batch-cull entities by:
//   1. NaN or zero-size AABB -> fail open (visible = 1), matching EntityCullBoxMemoMixin
//   2. Optional hard renderDistBlocks cap (when renderDistBlocks > 0.0f)
//   3. Vanilla EntityRenderDistCache distance check (when viewDistScale > 0.0f):
//      size = ((maxX - minX) + (maxY - minY) + (maxZ - minZ)) * (1/3)
//      limit = size * 64.0 * viewDistScale * 1.001
//      distSq < limit * limit
//   4. Inflated AABB p-vertex test against all 6 camera-relative frustum planes.
//
// Writes 1 (visible) or 0 (culled) to outVisible[i].
// Returns count of visible entities, or -1 on invalid args.
int cullEntitiesBatch(const EntityCullInput* entities, int count,
                      double camX, double camY, double camZ,
                      const CullFrustumPlanes& frustum,
                      float inflate, float renderDistBlocks,
                      uint8_t* outVisible);

}  // namespace dx12mc::gpu_entities
