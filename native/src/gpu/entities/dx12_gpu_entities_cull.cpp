#include "dx12_gpu_entities_cull.h"

#include <cmath>

namespace dx12mc::gpu_entities {

namespace {

constexpr double kBaseRenderDistMult = 64.0;
constexpr double kThird              = 1.0 / 3.0;
constexpr double kSafetyScale        = 1.001;

inline bool testPlanePVertex(const CullFrustumPlanes::Plane& p,
                             float minX, float minY, float minZ,
                             float maxX, float maxY, float maxZ) {
    const float px = (p.nx >= 0.0f) ? maxX : minX;
    const float py = (p.ny >= 0.0f) ? maxY : minY;
    const float pz = (p.nz >= 0.0f) ? maxZ : minZ;
    return (p.nx * px + p.ny * py + p.nz * pz + p.d) >= 0.0f;
}

}  // namespace

int cullEntitiesBatch(const EntityCullInput* entities, int count,
                      double camX, double camY, double camZ,
                      const CullFrustumPlanes& frustum,
                      float inflate, float renderDistBlocks,
                      uint8_t* outVisible) {
    if (count < 0) {
        return -1;
    }
    if (count == 0) {
        return 0;
    }
    if (entities == nullptr || outVisible == nullptr) {
        return -1;
    }

    const bool hasHardCap = (renderDistBlocks > 0.0f) && !std::isnan(renderDistBlocks);
    const double hardCapSq = hasHardCap
        ? static_cast<double>(renderDistBlocks) * static_cast<double>(renderDistBlocks)
        : 0.0;
    const double infD = static_cast<double>(inflate);
    const CullFrustumPlanes::Plane* planes = frustum.planes;

    int visibleCount = 0;

    for (int i = 0; i < count; ++i) {
        const EntityCullInput& e = entities[i];

        const double minX = static_cast<double>(e.minX) - infD;
        const double minY = static_cast<double>(e.minY) - infD;
        const double minZ = static_cast<double>(e.minZ) - infD;
        const double maxX = static_cast<double>(e.maxX) + infD;
        const double maxY = static_cast<double>(e.maxY) + infD;
        const double maxZ = static_cast<double>(e.maxZ) + infD;

        // Fail open on NaN or degenerate zero-size box (matches EntityCullBoxMemoMixin).
        if (std::isnan(minX) || std::isnan(minY) || std::isnan(minZ) ||
            std::isnan(maxX) || std::isnan(maxY) || std::isnan(maxZ)) {
            outVisible[i] = 1;
            ++visibleCount;
            continue;
        }

        const double extX = static_cast<double>(e.maxX) - static_cast<double>(e.minX);
        const double extY = static_cast<double>(e.maxY) - static_cast<double>(e.minY);
        const double extZ = static_cast<double>(e.maxZ) - static_cast<double>(e.minZ);
        const double boxSize = (extX + extY + extZ) * kThird;
        if (boxSize == 0.0 || std::isnan(boxSize)) {
            outVisible[i] = 1;
            ++visibleCount;
            continue;
        }

        const double cx = (static_cast<double>(e.minX) + static_cast<double>(e.maxX)) * 0.5;
        const double cy = (static_cast<double>(e.minY) + static_cast<double>(e.maxY)) * 0.5;
        const double cz = (static_cast<double>(e.minZ) + static_cast<double>(e.maxZ)) * 0.5;
        const double dx = cx - camX;
        const double dy = cy - camY;
        const double dz = cz - camZ;
        const double distSq = dx * dx + dy * dy + dz * dz;

        if (hasHardCap && distSq >= hardCapSq) {
            outVisible[i] = 0;
            continue;
        }

        // Exact EntityRenderDistCache#isWithinRenderDistance formula when viewDistScale > 0.
        if (e.viewDistScale > 0.0f) {
            const double limit = boxSize * kBaseRenderDistMult *
                                 static_cast<double>(e.viewDistScale) * kSafetyScale;
            if (!(distSq < limit * limit)) {
                outVisible[i] = 0;
                continue;
            }
        }

        // Camera-relative p-vertex AABB frustum test across all 6 planes.
        const float rMinX = static_cast<float>(minX - camX);
        const float rMinY = static_cast<float>(minY - camY);
        const float rMinZ = static_cast<float>(minZ - camZ);
        const float rMaxX = static_cast<float>(maxX - camX);
        const float rMaxY = static_cast<float>(maxY - camY);
        const float rMaxZ = static_cast<float>(maxZ - camZ);

        bool inside = true;
        for (int p = 0; p < 6; ++p) {
            if (!testPlanePVertex(planes[p], rMinX, rMinY, rMinZ, rMaxX, rMaxY, rMaxZ)) {
                inside = false;
                break;
            }
        }

        const uint8_t vis = inside ? 1u : 0u;
        outVisible[i] = vis;
        visibleCount += vis;
    }

    return visibleCount;
}

}  // namespace dx12mc::gpu_entities
