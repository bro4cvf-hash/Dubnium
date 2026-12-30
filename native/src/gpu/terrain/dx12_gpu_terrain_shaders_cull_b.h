#pragma once

// Terrain compute cull shader (Part 2 of 2: entry point main()).

namespace dx12mc::gpu_terrain::detail {

static const char* kCullCsPart2 = R"(groupshared uint sSolidCount;
groupshared uint sSolidBase;
groupshared uint sCutoutCount;
groupshared uint sCutoutBase;
groupshared uint sTranslucentCount;
groupshared uint sTranslucentBase;

[numthreads(64, 1, 1)]
void main(uint3 dtid : SV_DispatchThreadID, uint gtid : SV_GroupIndex) {
    if (gtid == 0u) {
        sSolidCount = 0u;
        sCutoutCount = 0u;
        sTranslucentCount = 0u;
    }
    GroupMemoryBarrierWithGroupSync();

    uint idx = dtid.x;
    uint solidRunStart[7] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    uint solidRunQuads[7] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    uint solidRunCount = 0u;
    uint cutoutRunStart[7] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    uint cutoutRunQuads[7] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    uint cutoutRunCount = 0u;
    bool emitTranslucent = false;
    uint translucentStart = 0u;
    uint translucentQuads = 0u;
    uint translucentKey = 0u;

    if (idx < sectionCount) {
        uint flags = asuint(flagsRaw);
        bool visible = true;
        if ((flags & kFlagGraphCull) != 0u) {
            uint gw = gGraphVis[idx >> 5u];
            visible = (gw & (1u << (idx & 31u))) != 0u;
        }
        GpuSectionDesc sec = (GpuSectionDesc)0;
        if (visible) {
            sec = gSections[idx];
            visible = (sec.flags & kSecValid) != 0u;
        }
        float3 bMin = float3(0.0, 0.0, 0.0);
        float3 bMax = float3(0.0, 0.0, 0.0);

        if (visible) {
            float3 base = float3(sec.secX - camSecX, sec.secY - camSecY, sec.secZ - camSecZ) * 16.0
                - float3(camFracX, camFracY, camFracZ);
            bMin = base + float3(sec.localMinX, sec.localMinY, sec.localMinZ);
            bMax = base + float3(sec.localMaxX, sec.localMaxY, sec.localMaxZ);

            // 6-plane inward-facing frustum test
            [unroll]
            for (uint i = 0; i < 6; ++i) {
                float4 pl = frustumPlanes[i];
                float3 pv = float3(
                    pl.x >= 0.0 ? bMax.x : bMin.x,
                    pl.y >= 0.0 ? bMax.y : bMin.y,
                    pl.z >= 0.0 ? bMax.z : bMin.z
                );
                if (dot(pl.xyz, pv) + pl.w < 0.0) {
                    visible = false;
                }
            }
        }

        if (visible && isOccludedFog(bMin, bMax, flags)) {
            visible = false;
        }

#ifndef TRANSLUCENT_ONLY
        if (visible && isOccludedHiZ(bMin, bMax, flags)) {
            visible = false;
        }
#endif

        if (visible) {
#ifndef TRANSLUCENT_ONLY
            bool doBucketCull = (flags & kFlagBucketCull) != 0u;

            if ((sec.flags & kSecHasSolid) != 0u && sec.solidBucketMask != 0u) {
                bool hasRun = false;
                uint runStartVert = 0u;
                uint runQuads = 0u;
                [unroll]
                for (uint b = 0; b < 7; ++b) {
                    if ((sec.solidBucketMask & (1u << b)) == 0u) continue;
                    uint qCount = sec.solidBucketQuadCount[b];
                    if (qCount == 0u) continue;
                    if (!bucketVisible(b, bMin, bMax, doBucketCull)) continue;

                    uint vStart = sec.solidBucketVertexStart[b];
                    if (hasRun && (runStartVert + runQuads * 4u) == vStart) {
                        runQuads += qCount;
                    } else {
                        if (hasRun && solidRunCount < 7u) {
                            solidRunStart[solidRunCount] = runStartVert;
                            solidRunQuads[solidRunCount] = runQuads;
                            ++solidRunCount;
                        }
                        hasRun = true;
                        runStartVert = vStart;
                        runQuads = qCount;
                    }
                }
                if (hasRun && solidRunCount < 7u) {
                    solidRunStart[solidRunCount] = runStartVert;
                    solidRunQuads[solidRunCount] = runQuads;
                    ++solidRunCount;
                }
            }

            if ((sec.flags & kSecHasCutout) != 0u && sec.cutoutBucketMask != 0u) {
                bool hasRun = false;
                uint runStartVert = 0u;
                uint runQuads = 0u;
                [unroll]
                for (uint b = 0; b < 7; ++b) {
                    if ((sec.cutoutBucketMask & (1u << b)) == 0u) continue;
                    uint qCount = sec.cutoutBucketQuadCount[b];
                    if (qCount == 0u) continue;
                    if (!bucketVisible(b, bMin, bMax, doBucketCull)) continue;

                    uint vStart = sec.cutoutBucketVertexStart[b];
                    if (hasRun && (runStartVert + runQuads * 4u) == vStart) {
                        runQuads += qCount;
                    } else {
                        if (hasRun && cutoutRunCount < 7u) {
                            cutoutRunStart[cutoutRunCount] = runStartVert;
                            cutoutRunQuads[cutoutRunCount] = runQuads;
                            ++cutoutRunCount;
                        }
                        hasRun = true;
                        runStartVert = vStart;
                        runQuads = qCount;
                    }
                }
                if (hasRun && cutoutRunCount < 7u) {
                    cutoutRunStart[cutoutRunCount] = runStartVert;
                    cutoutRunQuads[cutoutRunCount] = runQuads;
                    ++cutoutRunCount;
                }
            }
#endif
            if ((sec.flags & kSecHasTranslucent) != 0u && sec.translucentQuadCount > 0u) {
                emitTranslucent = true;
                translucentStart = sec.translucentVertexStart;
                translucentQuads = sec.translucentQuadCount;
                float3 center = 0.5 * (bMin + bMax);
                float distSq = dot(center, center);
                // Invert ordered uint so ascending bitonic sort yields back-to-front order.
                translucentKey = ~floatToOrderedUint(distSq);
            }
        }
    }

    uint localSolidBase = 0u;
    uint localCutoutBase = 0u;
#ifndef TRANSLUCENT_ONLY
    if (solidRunCount > 0u) {
        InterlockedAdd(sSolidCount, solidRunCount, localSolidBase);
    }
    if (cutoutRunCount > 0u) {
        InterlockedAdd(sCutoutCount, cutoutRunCount, localCutoutBase);
    }
#endif
    uint localTranslucentBase = 0u;
    if (emitTranslucent) {
        InterlockedAdd(sTranslucentCount, 1u, localTranslucentBase);
    }
    GroupMemoryBarrierWithGroupSync();

    if (gtid == 0u) {
        sSolidBase = maxSolidArgs;
        sCutoutBase = maxCutoutArgs;
        sTranslucentBase = maxTranslucentArgs;
#ifndef TRANSLUCENT_ONLY
        if (sSolidCount > 0u && gCounts.Load(0) < maxSolidArgs) {
            gCounts.InterlockedAdd(0, sSolidCount, sSolidBase);
        }
        if (sCutoutCount > 0u && gCounts.Load(4) < maxCutoutArgs) {
            gCounts.InterlockedAdd(4, sCutoutCount, sCutoutBase);
        }
#endif
        if (sTranslucentCount > 0u && gCounts.Load(8) < maxTranslucentArgs) {
            gCounts.InterlockedAdd(8, sTranslucentCount, sTranslucentBase);
        }
    }
    GroupMemoryBarrierWithGroupSync();

#ifndef TRANSLUCENT_ONLY
    for (uint s = 0u; s < solidRunCount; ++s) {
        uint dst = sSolidBase + localSolidBase + s;
        if (dst < maxSolidArgs) {
            GpuTerrainDrawCmd cmd;
            cmd.indexCountPerInstance = solidRunQuads[s] * 6u;
            cmd.instanceCount = 1u;
            cmd.startIndexLocation = 0u;
            cmd.baseVertexLocation = (int)solidRunStart[s];
            cmd.startInstanceLocation = idx;
            gSolidArgs[dst] = cmd;
        }
    }
    for (uint c = 0u; c < cutoutRunCount; ++c) {
        uint dst = sCutoutBase + localCutoutBase + c;
        if (dst < maxCutoutArgs) {
            GpuTerrainDrawCmd cmd;
            cmd.indexCountPerInstance = cutoutRunQuads[c] * 6u;
            cmd.instanceCount = 1u;
            cmd.startIndexLocation = 0u;
            cmd.baseVertexLocation = (int)cutoutRunStart[c];
            cmd.startInstanceLocation = idx;
            gCutoutArgs[dst] = cmd;
        }
    }
#endif
    if (emitTranslucent) {
        uint dst = sTranslucentBase + localTranslucentBase;
        if (dst < maxTranslucentArgs) {
            GpuTerrainDrawCmd cmd;
            cmd.indexCountPerInstance = translucentQuads * 6u;
            cmd.instanceCount = 1u;
            cmd.startIndexLocation = 0u;
            cmd.baseVertexLocation = (int)translucentStart;
            cmd.startInstanceLocation = idx;
            gTranslucentArgs[dst] = cmd;
            gTranslucentSortKeys[dst] = uint2(translucentKey, dst);
        }
    }
}
)";

}  // namespace dx12mc::gpu_terrain::detail
