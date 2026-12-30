// Shared structs, cbuffers, bindings, and culling helpers for gpu_terrain_mesh.hlsl.
// SM 6.5 Amplification + Mesh + Pixel Shaders for GPU-driven D3D12 terrain.
// Compiled offline with Windows SDK dxc.exe into gpu_terrain_mesh_dxil.h so
// there is zero runtime dxcompiler.dll dependency.
//
// Binary layout matches dx12_gpu_terrain.h 100% verbatim:
//   - GpuPackedVertex16 (16 bytes, loaded as uint4 from StructuredBuffer<uint4>)
//   - GpuSectionDesc    (176 bytes)
//   - GpuFrameUniforms  (256 bytes)

#define MAX_QUADS_PER_MESHLET 32u

struct GpuSectionDesc {
    int secX;
    int secY;
    int secZ;
    uint flags;
    float localMinX;
    float localMinY;
    float localMinZ;
    uint solidBucketMask;
    float localMaxX;
    float localMaxY;
    float localMaxZ;
    uint cutoutBucketMask;
    uint solidBucketVertexStart[7];
    uint solidBucketQuadCount[7];
    uint cutoutBucketVertexStart[7];
    uint cutoutBucketQuadCount[7];
    uint translucentVertexStart;
    uint translucentQuadCount;
    uint _tPad0;
    uint _tPad1;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 frustumPlanes[6];
    int camSecX;
    int camSecY;
    int camSecZ;
    float camFracX;
    float camFracY;
    float camFracZ;
    float nearPlane;
    float farPlane;
    float hizWidth;
    float hizHeight;
    float invHizWidth;
    float invHizHeight;
    uint hizMipCount;
    uint sectionCount;
    uint maxSolidArgs;
    uint maxCutoutArgs;
    float4 fogColor;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    float flagsRaw;
};

cbuffer PassCB : register(b1) {
    uint passRaw;  // bits 0..1 = passFlag (0=solid, 1=cutout), bits 2..3 = phase (0/1/2), bit 4 = recordVis
};

StructuredBuffer<GpuSectionDesc> gSections : register(t0);
StructuredBuffer<uint4> gVertexArena : register(t1);
Texture2D<float> gHiZ : register(t2);
Texture2D gAtlas : register(t3);
Texture2D gLightmap : register(t4);
StructuredBuffer<uint> gPrevVis : register(t5);
StructuredBuffer<uint> gGraphVis : register(t6);
RWStructuredBuffer<uint> gCurVis : register(u0);

SamplerState gAtlasSampler : register(s3);
SamplerState gLightmapSampler : register(s1);

static const uint kSecValid = 1u;
static const uint kSecHasSolid = 2u;
static const uint kSecHasCutout = 4u;

static const uint kFlagHizValid = 1u;
static const uint kFlagFlipY = 2u;
static const uint kFlagBucketCull = 4u;
static const uint kFlagEnableHiZ = 8u;
static const uint kFlagReverseZ = 16u;
static const uint kFlagRGSS = 32u;
static const uint kFlagChunkFadeIn = 64u;
static const uint kFlagGraphCull = 128u;
static const uint kFlagEnableFogCull = 1u << 8;

// ---------------------------------------------------------------------------
// AS -> MS payload: 392 bytes (32 sections per AS warp, zero silent truncation!)
//   Each lane tests 1 section and compacts survivors via wave intrinsics.
//   Every surviving section dispatches its exact meshlet count (up to 65,535 * 32
//   = 2,097,120 quads per 32-section group) with zero cross-section overflow.
// ---------------------------------------------------------------------------
struct MeshPayload {
    uint secIdx[32];
    uint survivingMask[32];
    uint meshletEnd[32];  // cumulative inclusive meshlet count per surviving section
    uint survivingCount;
    uint passFlag;
};

// ---------------------------------------------------------------------------
// MS -> PS vertex output
// ---------------------------------------------------------------------------
struct MSOut {
    float4 pos : SV_POSITION;
    float4 color : COLOR0;
    float2 uv0 : TEXCOORD0;
    float2 uv2 : TEXCOORD1;
    float viewDist : TEXCOORD2;
    nointerpolation float fadeFactor : TEXCOORD3;
};

bool isOccludedFog(float3 bMin, float3 bMax, uint flags) {
    if ((flags & kFlagEnableFogCull) == 0u || fogEnd <= 0.0) return false;
    float3 closest = clamp(float3(0.0, 0.0, 0.0), bMin, bMax);
    float safeEnd = fogEnd + 16.0;
    float cylDistSq = max(dot(closest.xz, closest.xz), closest.y * closest.y);
    return cylDistSq > safeEnd * safeEnd;
}

bool isOccludedHiZ(float3 bMin, float3 bMax, uint flags) {
    if ((flags & (kFlagHizValid | kFlagEnableHiZ))
        != (kFlagHizValid | kFlagEnableHiZ)) {
        return false;
    }
    if (hizMipCount == 0u || hizWidth <= 1.0 || hizHeight <= 1.0) {
        return false;
    }

    float3 corners[8];
    corners[0] = float3(bMin.x, bMin.y, bMin.z);
    corners[1] = float3(bMax.x, bMin.y, bMin.z);
    corners[2] = float3(bMin.x, bMax.y, bMin.z);
    corners[3] = float3(bMax.x, bMax.y, bMin.z);
    corners[4] = float3(bMin.x, bMin.y, bMax.z);
    corners[5] = float3(bMax.x, bMin.y, bMax.z);
    corners[6] = float3(bMin.x, bMax.y, bMax.z);
    corners[7] = float3(bMax.x, bMax.y, bMax.z);

    float minX = 1.0, maxX = -1.0;
    float minY = 1.0, maxY = -1.0;
    float minZ = 1.0;  // forward-Z: closest corner has smallest Z
    float maxZ = 0.0;  // reverse-Z: closest corner has largest Z
    float nearGuard = max(nearPlane, 0.05);

    [unroll]
    for (uint i = 0; i < 8; ++i) {
        float4 clip = mul(float4(corners[i], 1.0), viewProj);
        if (clip.w <= nearGuard) {
            return false;  // crosses near plane -> conservatively visible
        }
        float invW = 1.0 / clip.w;
        float ndcX = clip.x * invW;
        float ndcY = clip.y * invW;
        float ndcZ = clip.z * invW;
        minX = min(minX, ndcX);
        maxX = max(maxX, ndcX);
        minY = min(minY, ndcY);
        maxY = max(maxY, ndcY);
        minZ = min(minZ, ndcZ);
        maxZ = max(maxZ, ndcZ);
    }

    minX = clamp(minX, -1.0, 1.0);
    maxX = clamp(maxX, -1.0, 1.0);
    minY = clamp(minY, -1.0, 1.0);
    maxY = clamp(maxY, -1.0, 1.0);
    minZ = clamp(minZ, 0.0, 1.0);
    maxZ = clamp(maxZ, 0.0, 1.0);

    float u0 = minX * 0.5 + 0.5;
    float u1 = maxX * 0.5 + 0.5;
    float v0, v1;
    if ((flags & kFlagFlipY) != 0u) {
        v0 = minY * 0.5 + 0.5;
        v1 = maxY * 0.5 + 0.5;
    } else {
        v0 = 0.5 - maxY * 0.5;
        v1 = 0.5 - minY * 0.5;
    }

    float pxW = max((u1 - u0) * hizWidth, 1.0);
    float pxH = max((v1 - v0) * hizHeight, 1.0);
    int mip = clamp((int)ceil(log2(max(pxW, pxH))), 0, (int)hizMipCount - 1);

    int mw = max(1, (int)hizWidth >> mip);
    int mh = max(1, (int)hizHeight >> mip);
    int pw = max(1, (int)hizWidth);
    int ph = max(1, (int)hizHeight);
    int x0 = min((int)((uint)clamp((int)floor(u0 * hizWidth), 0, pw - 1) >> (uint)mip), mw - 1);
    int x1 = min((int)((uint)clamp((int)floor(u1 * hizWidth), 0, pw - 1) >> (uint)mip), mw - 1);
    int y0 = min((int)((uint)clamp((int)floor(v0 * hizHeight), 0, ph - 1) >> (uint)mip), mh - 1);
    int y1 = min((int)((uint)clamp((int)floor(v1 * hizHeight), 0, ph - 1) >> (uint)mip), mh - 1);

    float d00 = gHiZ.Load(int3(x0, y0, mip));
    float d10 = gHiZ.Load(int3(x1, y0, mip));
    float d01 = gHiZ.Load(int3(x0, y1, mip));
    float d11 = gHiZ.Load(int3(x1, y1, mip));

    if ((flags & kFlagReverseZ) != 0u) {
        float hizMin = min(min(d00, d10), min(d01, d11));
        return maxZ < (hizMin - 1e-5);
    }
    float hizMax = max(max(d00, d10), max(d01, d11));
    return minZ > (hizMax + 1e-5);
}

bool bucketVisible(uint b, float3 bMin, float3 bMax, bool enableCull) {
    if (!enableCull || b == 6u) return true;
    if (b == 0u) return bMin.x <= 0.01;
    if (b == 1u) return bMax.x >= -0.01;
    if (b == 2u) return bMin.y <= 0.01;
    if (b == 3u) return bMax.y >= -0.01;
    if (b == 4u) return bMin.z <= 0.01;
    if (b == 5u) return bMax.z >= -0.01;
    return true;
}
