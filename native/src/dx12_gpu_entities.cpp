// GPU-driven, instanced, bindless D3D12 entity & shadow engine implementation
// for DirectXmod (MC 26.2).

#include "dx12_gpu_entities.h"

#include "dx12_device.h"
#include "dx12_pending_ranges.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <d3dcompiler.h>
#include <wrl/client.h>

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace dx12mc::gpu_entities {

using Microsoft::WRL::ComPtr;

namespace {

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------
static constexpr UINT kFrameSlots = 4;
static constexpr UINT kStagingSlotBytes = 8 * 1024 * 1024;  // 8 MB per upload ring slot
static constexpr uint64_t kOverflowPoolMaxBytes = 32ull * 1024 * 1024;  // 32 MB pooled overflow cap
static constexpr UINT kBindlessSkinCount = kMaxBindlessSkins;  // 4096 [0..4095]
static constexpr UINT kMaxFramePasses = 16;  // disjoint descriptor blocks per frame slot
static constexpr UINT kMaxFrameCbvSlots = 32;  // disjoint 256B FrameCB blocks per frame slot (Root CBV, not drawHeap)
static constexpr UINT kFrameDescStride = 8;  // per pass block: t0..t5 + headroom
static constexpr UINT kFrameDescCount = kFrameSlots * kMaxFramePasses * kFrameDescStride;  // 512
static constexpr UINT kTotalDescCount = kBindlessSkinCount + kFrameDescCount;  // 4608
static_assert(kBindlessSkinCount <= scene::kBindlessEntitiesCount, "gpu_entities skins exceed scene bindless reservation");
static_assert(kFrameDescCount <= scene::kBindlessEntitiesFrameCount, "gpu_entities frame descs exceed scene reservation");

// Offsets inside each frame pass's descriptor block:
static constexpr UINT kDescPartInstances = 0;  // t0, space0 (VS)
static constexpr UINT kDescLightmap      = 1;  // t1, space0 (PS)
static constexpr UINT kDescShadowInsts   = 2;  // t2, space0 (VS)
static constexpr UINT kDescShadowTex     = 3;  // t3, space0 (PS)
static constexpr UINT kDescVertexArena   = 4;  // t4, space0 (VS vertex-pulling SRV)
static constexpr UINT kDescIndexArena    = 5;  // t5, space0 (VS vertex-pulling SRV)

// Combined read states so vertex-pulling (SRV) and ExecuteIndirect (IA) share zero barriers.
static constexpr D3D12_RESOURCE_STATES kVertexArenaReadState =
    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
    D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER;
static constexpr D3D12_RESOURCE_STATES kIndexArenaReadState =
    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
    D3D12_RESOURCE_STATE_INDEX_BUFFER;

static constexpr int kPassCount = 5;
static constexpr uint32_t kShadowQuadIndexCount = 6;
static constexpr uint32_t kPullCubeIndices      = 36;
static constexpr uint32_t kPullMed0Indices      = 64;
static constexpr uint32_t kPullMed1Indices      = 128;
static constexpr uint32_t kPullMaxIndices       = 256;

// ---------------------------------------------------------------------------
// HLSL Shaders (vs_5_1 / ps_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

static const char* kEntityShaderSrc = R"(
struct GpuEntityPartInstance {
    float4 m0;
    float4 m1;
    float4 m2;
    uint tintColor;
    uint lightOverlay;
    uint skinIndex;
    uint flags;
    uint baseIndex;
    uint indexCount;
    int baseVertex;
    float uvU0;
    float uvV0;
    float uvU1;
    float uvV1;
    uint _pad;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 lightDir0;
    float4 lightDir1;
    float4 fogColor;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    float flagsRaw;
    float4 entityGlintRow0; // (m00, m01, tx, glintAlpha) for entity_glint
    float4 entityGlintRow1; // (m10, m11, ty, 0)
    float4 armorGlintRow0;  // (m00, m01, tx, glintAlpha) for armor_entity_glint
    float4 armorGlintRow1;  // (m10, m11, ty, 0)
};

cbuffer DrawConst : register(b1) {
    uint instanceIdx;
};

struct GpuEntityVertexPull {
    float px;
    float py;
    float pz;
    float u;
    float v;
    uint packedNormal;
    uint _r0;
    uint _r1;
};

StructuredBuffer<GpuEntityPartInstance> gPartInstances : register(t0, space0);
Texture2D gLightmap : register(t1, space0);
StructuredBuffer<GpuEntityVertexPull> gVertexArena : register(t4, space0);
StructuredBuffer<uint> gIndexArena : register(t5, space0);
Texture2D gSkinTex[4096] : register(t0, space1);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);
SamplerState gWrapSampler   : register(s2);

static const uint kFrameFlipY     = 1u;
static const uint kFrameEnableFog = 4u;

static const uint kInstCutout   = 1u;
static const uint kInstEmissive = 4u;
static const uint kInstSpriteUv   = 16u;
static const uint kInstArmorGlint = 128u;

struct VSIn {
    float3 pos    : POSITION;
    float2 uv     : TEXCOORD0;
    float4 normal : NORMAL;
};

struct VSOut {
    float4 pos       : SV_POSITION;
    float4 tint      : COLOR0;
    float2 uv        : TEXCOORD0;
    float2 lmUv      : TEXCOORD1;
    float  fogFactor : TEXCOORD2;
    float  entityLit : TEXCOORD3;
    nointerpolation uint skinIndex : TEXCOORD4;
    nointerpolation uint flags     : TEXCOORD5;
    nointerpolation float4 ovOverlay : TEXCOORD6;
};

// MC 26.2 submit.tintedColor() is ARGB8 (0xAARRGGBB).
float4 unpackTintArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

float3 unpackSnorm8Normal(uint p) {
    int nx = (int)(p << 24) >> 24;
    int ny = (int)(p << 16) >> 24;
    int nz = (int)(p <<  8) >> 24;
    return float3(
        max(-1.0, (float)nx * (1.0 / 127.0)),
        max(-1.0, (float)ny * (1.0 / 127.0)),
        max(-1.0, (float)nz * (1.0 / 127.0))
    );
}

VSOut evalEntityVertex(GpuEntityPartInstance inst, float3 lp, float2 uv, float3 ln) {
    VSOut o;
    float3 relPos = float3(
        dot(inst.m0.xyz, lp) + inst.m0.w,
        dot(inst.m1.xyz, lp) + inst.m1.w,
        dot(inst.m2.xyz, lp) + inst.m2.w
    );

    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if ((asuint(flagsRaw) & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float3 wn = float3(
        dot(inst.m0.xyz, ln),
        dot(inst.m1.xyz, ln),
        dot(inst.m2.xyz, ln)
    );
    float wnLenSq = dot(wn, wn);
    wn = (wnLenSq > 1e-8) ? (wn * rsqrt(wnLenSq)) : float3(0.0, 1.0, 0.0);

    float entityLight = 1.0;
    if ((inst.flags & kInstEmissive) == 0u) {
        // lightDir0/1 are pre-normalized on CPU in setFrameUniforms.
        float l0 = max(0.0, dot(wn, lightDir0.xyz));
        float l1 = max(0.0, dot(wn, lightDir1.xyz));
        entityLight = min(1.0, (l0 + l1) * 0.6 + 0.4);
    }

    uint lmU = inst.lightOverlay & 0xFFu;
    uint lmV = (inst.lightOverlay >> 8) & 0xFFu;
    float2 lm = float2(lmU, lmV);

    uint ovPack = (inst.lightOverlay >> 16) & 0xFFFFu;
    uint ovU = ovPack & 0xFFu;
    uint ovV = (ovPack >> 8) & 0xFFu;
    float4 ovOverlay = float4(0.0, 0.0, 0.0, 0.0);
    if (ovV < 8u && ovV > 0u) {
        ovOverlay = float4(1.0, 0.0, 0.0, 0.5);
    } else if (ovU > 0u) {
        ovOverlay = float4(1.0, 1.0, 1.0, saturate((float)ovU / 15.0));
    }

    float viewDist = length(relPos);
    uint fFlags = asuint(flagsRaw);
    float fogFactor = 0.0;
    if ((fFlags & kFrameEnableFog) != 0u && fogEnd > fogStart && fogColor.a > 0.0) {
        fogFactor = saturate((viewDist - fogStart) / (fogEnd - fogStart)) * fogColor.a;
    }

    o.pos = clipPos;
    o.tint = unpackTintArgb8(inst.tintColor);
    o.uv = ((inst.flags & kInstSpriteUv) != 0u)
        ? lerp(float2(inst.uvU0, inst.uvV0), float2(inst.uvU1, inst.uvV1), uv)
        : uv;
    o.lmUv = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.fogFactor = fogFactor;
    o.entityLit = entityLight;
    o.skinIndex = min(inst.skinIndex, 4095u);
    o.flags = inst.flags;
    o.ovOverlay = ovOverlay;
    return o;
}

VSOut VSMain(VSIn input) {
    GpuEntityPartInstance inst = gPartInstances[instanceIdx];
    return evalEntityVertex(inst, input.pos, input.uv, input.normal.xyz);
}

VSOut VSMainPull(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    GpuEntityPartInstance inst = gPartInstances[instanceIdx + iid];
    if (vid >= inst.indexCount) {
        // Emit quiet NaN position so any padded triangle is cleanly discarded with no w=0 clip artifacts.
        float nanVal = asfloat(0x7fc00000u);
        VSOut o;
        o.pos = float4(nanVal, nanVal, nanVal, 1.0);
        o.tint = float4(0.0, 0.0, 0.0, 0.0);
        o.uv = float2(0.0, 0.0);
        o.lmUv = float2(0.0, 0.0);
        o.fogFactor = 0.0;
        o.entityLit = 0.0;
        o.skinIndex = 0u;
        o.flags = 0u;
        o.ovOverlay = float4(0.0, 0.0, 0.0, 0.0);
        return o;
    }

    uint localIdx = gIndexArena[inst.baseIndex + vid];
    uint vIdx = (uint)(inst.baseVertex + (int)localIdx);
    GpuEntityVertexPull v = gVertexArena[vIdx];
    return evalEntityVertex(inst, float3(v.px, v.py, v.pz), float2(v.u, v.v),
        unpackSnorm8Normal(v.packedNormal));
}

float4 shadeEntityColor(float4 col, VSOut i) {
    // Hurt / flash overlay (precomputed per-instance in VS)
    col.rgb = lerp(col.rgb, i.ovOverlay.rgb, i.ovOverlay.a);

    if ((i.flags & kInstEmissive) == 0u) {
        float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
        col.rgb *= lm * i.entityLit;
    }

    col.rgb = lerp(col.rgb, fogColor.rgb, i.fogFactor);
    return col;
}

float4 sampleEntityPoint(uint skinIdx, float2 uv) {
    uint texW = 0, texH = 0;
    gSkinTex[NonUniformResourceIndex(skinIdx)].GetDimensions(texW, texH);
    if (texW == 0u || texH == 0u) return float4(1, 0, 1, 1);
    int2 coord = int2(floor(uv * float2(texW, texH)));
    coord = clamp(coord, int2(0, 0), int2(int(texW) - 1, int(texH) - 1));
    return gSkinTex[NonUniformResourceIndex(skinIdx)].Load(int3(coord, 0));
}

float4 PSMainOpaque(VSOut i) : SV_TARGET {
    float4 tex = sampleEntityPoint(i.skinIndex, i.uv);
    return shadeEntityColor(tex * i.tint, i);
}

float4 PSMainCutout(VSOut i) : SV_TARGET {
    float4 tex = sampleEntityPoint(i.skinIndex, i.uv);
    float4 col = tex * i.tint;

    if ((i.flags & kInstCutout) != 0u && col.a < alphaCutoff) {
        discard;
    }

    return shadeEntityColor(col, i);
}

float4 PSGlintMain(VSOut i) : SV_TARGET {
    bool isArmor = (i.flags & kInstArmorGlint) != 0u;
    float4 r0 = isArmor ? armorGlintRow0 : entityGlintRow0;
    float4 r1 = isArmor ? armorGlintRow1 : entityGlintRow1;
    float2 gUv;
    float gAlpha = 1.0;
    if (r0.x != 0.0 || r0.y != 0.0 || r1.x != 0.0 || r1.y != 0.0) {
        gUv = float2(
            dot(r0.xyz, float3(i.uv, 1.0)),
            dot(r1.xyz, float3(i.uv, 1.0))
        );
        gAlpha = (r0.w > 0.0) ? r0.w : 0.0;
    } else {
        gUv = i.uv;
    }
    float4 tex = gSkinTex[NonUniformResourceIndex(i.skinIndex)].Sample(gWrapSampler, gUv);
    float4 col = tex * i.tint;
    if (col.a < 0.1) {
        discard;
    }
    float fade = (1.0 - i.fogFactor) * gAlpha;
    return float4(col.rgb * fade, col.a);
}
)";

static const char* kShadowShaderSrc = R"(
struct GpuShadowInstance {
    float4 m0;
    float4 m1;
    float4 m2;
    float minX;
    float maxX;
    float y;
    float minZ;
    float maxZ;
    float radius;
    float alpha;
    float _pad;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 lightDir0;
    float4 lightDir1;
    float4 fogColor;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    float flagsRaw;
};

cbuffer DrawConst : register(b1) {
    uint instanceIdx;
};

StructuredBuffer<GpuShadowInstance> gShadows : register(t2, space0);
Texture2D gShadowTex : register(t3, space0);
SamplerState gLinearSampler : register(s1);

static const uint kFrameFlipY = 1u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float  alpha : TEXCOORD1;
};

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    VSOut o;
    GpuShadowInstance s = gShadows[instanceIdx + iid];

    float px = ((vid == 2u) || (vid == 3u)) ? s.maxX : s.minX;
    float pz = ((vid == 1u) || (vid == 2u)) ? s.maxZ : s.minZ;
    float3 lp = float3(px, s.y, pz);

    float3 relPos = float3(
        dot(s.m0.xyz, lp) + s.m0.w,
        dot(s.m1.xyz, lp) + s.m1.w,
        dot(s.m2.xyz, lp) + s.m2.w
    );

    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if ((asuint(flagsRaw) & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float invDiam = (s.radius > 1e-5) ? (0.5 / s.radius) : 0.0;
    o.pos = clipPos;
    o.uv = float2(-lp.x * invDiam + 0.5, -lp.z * invDiam + 0.5);
    o.alpha = s.alpha;
    return o;
}

float4 PSMain(VSOut i) : SV_TARGET {
    float4 tex = gShadowTex.Sample(gLinearSampler, i.uv);
    float a = tex.a * i.alpha;
    if (a <= 0.001) discard;
    return float4(tex.rgb, a);
}
)";

// ---------------------------------------------------------------------------
// Internal Types & State
// ---------------------------------------------------------------------------

struct FreeBlock {
    int offset = 0;
    int count = 0;
};

struct DeferredRangeFree {
    int offset = 0;
    int count = 0;
    uint64_t fenceValue = 0;
};

struct PendingCopy {
    ID3D12Resource* src = nullptr;
    uint64_t srcOffset = 0;
    ID3D12Resource* dst = nullptr;
    uint64_t dstOffset = 0;
    uint64_t size = 0;
};

struct OverflowBuf {
    ComPtr<ID3D12Resource> res;
    uint64_t size = 0;
    void* mapped = nullptr;
};

struct SkinSlot {
    bool inUse = false;
    int refCount = 0;
    Dx12Object* view = nullptr;
    Dx12Object* sourceTex = nullptr;
    ComPtr<ID3D12Resource> retainedResource;
};

struct DeferredSkinFree {
    int slot = -1;
    uint64_t fenceValue = 0;
};

struct State {
    std::mutex mutex;
    bool ready = false;
    std::string lastError;

    int maxArenaVertices = kDefaultMaxArenaVertices;
    int maxArenaIndices  = kDefaultMaxArenaIndices;
    int maxInstances     = kDefaultMaxInstances;
    int maxShadows       = kDefaultMaxShadows;

    // Geometry arena allocators
    std::vector<FreeBlock> vertFreeList;
    std::vector<DeferredRangeFree> vertDeferredFrees;
    int usedVertices = 0;

    std::vector<FreeBlock> idxFreeList;
    std::vector<DeferredRangeFree> idxDeferredFrees;
    int usedIndices = 0;

    // Persistent GPU geometry arena
    ComPtr<ID3D12Resource> vertexArena;
    ComPtr<ID3D12Resource> indexArena;

    // Static bootstrap assets (uploaded once on first command list)
    ComPtr<ID3D12Resource> whiteTex;
    ComPtr<ID3D12Resource> whiteTexStaging;
    UINT whiteTexRowPitch = 256;
    bool whiteTexInitPending = true;

    ComPtr<ID3D12Resource> shadowIndexBuf;
    ComPtr<ID3D12Resource> shadowIndexStaging;
    bool shadowIndexInitPending = true;

    // 3-slot mapped UPLOAD staging ring for mesh uploads
    ComPtr<ID3D12Resource> stagingRing[kFrameSlots];
    uint8_t* stagingPtr[kFrameSlots] = {};
    uint64_t stagingCursor[kFrameSlots] = {};
    uint64_t slotPendingFence[kFrameSlots] = {};
    std::vector<OverflowBuf> overflow[kFrameSlots];
    std::vector<OverflowBuf> overflowPool;
    uint64_t overflowPoolBytes = 0;
    UINT activeUploadSlot = 0;
    std::vector<PendingCopy> pendingCopies;

    // 3-slot mapped UPLOAD rings for instances, shadows, indirect args, frame CBV
    // Per-slot bump cursors prevent multi-pass draws within the same command list from
    // overwriting earlier in-flight passes.
    ComPtr<ID3D12Resource> partInstanceRing[kFrameSlots];
    GpuEntityPartInstance* partInstancePtr[kFrameSlots] = {};
    int partInstanceCursor[kFrameSlots] = {};

    ComPtr<ID3D12Resource> shadowInstanceRing[kFrameSlots];
    GpuShadowInstance* shadowInstancePtr[kFrameSlots] = {};
    int shadowInstanceCursor[kFrameSlots] = {};

    ComPtr<ID3D12Resource> indirectArgRing[kFrameSlots];
    GpuEntityDrawCmd* indirectArgPtr[kFrameSlots] = {};
    int indirectArgCursor[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    UINT frameUniformCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    uint32_t lastFrameFlags = 0;

    // Reusable CPU scratch buffer for partitioning mixed batches outside write-combined UPLOAD memory
    std::vector<GpuEntityPartInstance> scratchInstances;

    // Tracked internal resource states (reset on new command list generation)
    CommandContext* lastCmdCtx = nullptr;
    uint64_t lastCmdFence = UINT64_MAX;
    UINT lastCmdSlot = UINT_MAX;
    UINT frameDescCursor[kFrameSlots] = {};
    D3D12_RESOURCE_STATES vertexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES indexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES whiteTexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES shadowIdxState = D3D12_RESOURCE_STATE_COMMON;

    // Shared drawHeap slice (4096 bindless skins + per-slot/pass frame blocks)
    D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrvDesc{};
    // 0 = uninitialized, 1 = white fallback SRV, otherwise source cpuHandle.ptr.
    uint64_t cachedLightmapCpu[kFrameSlots][kMaxFramePasses] = {};
    uint64_t cachedShadowTexCpu[kFrameSlots][kMaxFramePasses] = {};
    PendingRanges pendingUploadRanges[kFrameSlots];

    // Bindless skin table tracking
    std::vector<SkinSlot> skins;
    std::vector<int> skinFreeList;
    std::vector<DeferredSkinFree> deferredSkinFrees;
    std::unordered_map<Dx12Object*, int> viewToSkinSlot;
    std::vector<int> pendingSkinTransitions;
    int activeSkinCount = 0;

    // Root signature, CommandSignature & PSOs
    bool useUnivRootSig = false;
    bool useBindlessHeap = false;
    bool useSharedWhiteTex = false;
    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12CommandSignature> cmdSig;
    // [pass: 0=opaque, 1=noCull, 2=translucent, 3=glintAdditive, 4=decal][hasDepth: 0/1][reverseZ: 0/1]
    ComPtr<ID3D12PipelineState> entityPso[kPassCount][2][2];
    ComPtr<ID3D12PipelineState> entityPullPso[kPassCount][2][2];
    // [hasDepth: 0/1][reverseZ: 0/1]
    ComPtr<ID3D12PipelineState> shadowPso[2][2];
};

static State gState;

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

void setErr(const std::string& msg) {
    gState.lastError = msg;
    dbgLog("[gpu_entities] %s", msg.c_str());
}

uint64_t alignUp(uint64_t v, uint64_t a) {
    return (v + (a - 1)) & ~(a - 1);
}

ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = sizeBytes;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = flags;
    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            initState, nullptr, IID_PPV_ARGS(&res)))) {
        setErr(std::string("CreateCommittedResource failed: ") + name);
        return nullptr;
    }
    return res;
}

ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label) {
    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    UINT flags = D3DCOMPILE_OPTIMIZATION_LEVEL3;
    HRESULT hr = psocache::compileShaderCached(src, std::strlen(src), label, nullptr, nullptr,
        entry, target, flags, 0, &blob, &errBlob);
    if (FAILED(hr)) {
        std::string msg = std::string("D3DCompile failed (") + label + "): ";
        if (errBlob && errBlob->GetBufferPointer()) {
            msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        setErr(msg);
        return nullptr;
    }
    return blob;
}

void syncCommandListGeneration(CommandContext* ctx) {
    if (!ctx) return;
    if (gState.lastCmdCtx != ctx ||
        gState.lastCmdFence != ctx->fenceValue ||
        gState.lastCmdSlot != ctx->currentListSlot) {
        gState.lastCmdCtx = ctx;
        gState.lastCmdFence = ctx->fenceValue;
        gState.lastCmdSlot = ctx->currentListSlot;
        gState.vertexState = D3D12_RESOURCE_STATE_COMMON;
        gState.indexState = D3D12_RESOURCE_STATE_COMMON;
        gState.whiteTexState = D3D12_RESOURCE_STATE_COMMON;
        gState.shadowIdxState = D3D12_RESOURCE_STATE_COMMON;

        UINT slot = ctx->currentListSlot % kFrameSlots;
        gState.partInstanceCursor[slot] = 0;
        gState.shadowInstanceCursor[slot] = 0;
        gState.indirectArgCursor[slot] = 0;
        gState.frameUniformCursor[slot] = 0;
        gState.activeFrameCbvSlot[slot] = 0;
        gState.frameDescCursor[slot] = 0;
    }
}

void transitionRes(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
    D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
    if (!res || cur == dst) return;
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = cur;
    b.Transition.StateAfter = dst;
    list->ResourceBarrier(1, &b);
    cur = dst;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
        const UINT slot = (index < kBindlessSkinCount)
            ? (scene::kBindlessEntitiesBase + index)
            : (scene::kBindlessEntitiesFrameBase + (index - kBindlessSkinCount));
        h.ptr += static_cast<SIZE_T>(slot) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-entities] descCpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
        const UINT slot = (index < kBindlessSkinCount)
            ? (scene::kBindlessEntitiesBase + index)
            : (scene::kBindlessEntitiesFrameBase + (index - kBindlessSkinCount));
        h.ptr += static_cast<UINT64>(slot) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-entities] descGpu called without scene bindlessHeap\n");
    }
    return {};
}

bool ensureEntitiesHeapBound(CommandContext* ctx) {
    if (gState.useBindlessHeap) {
        ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
        if (!bh) return false;
        ID3D12DescriptorHeap* heaps[] = { bh };
        ctx->commandList->SetDescriptorHeaps(1, heaps);
        ctx->drawHeapBound = false;
        return true;
    }
    return ensureDrawHeapBound(ctx);
}

UINT frameDescBase(UINT slot, UINT passIdx) {
    return kBindlessSkinCount +
        ((slot % kFrameSlots) * kMaxFramePasses + (passIdx % kMaxFramePasses)) * kFrameDescStride;
}

void normalizeVec3(float v[3]) {
    float lenSq = v[0] * v[0] + v[1] * v[1] + v[2] * v[2];
    if (lenSq > 1e-8f) {
        float invLen = 1.0f / std::sqrt(lenSq);
        v[0] *= invLen;
        v[1] *= invLen;
        v[2] *= invLen;
    } else {
        v[0] = 0.0f;
        v[1] = 1.0f;
        v[2] = 0.0f;
    }
}

void markSlotUsed(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (slot < kFrameSlots) {
        gState.slotPendingFence[slot] = dc.queueFenceValue + 1;
    }
}

void coalesceFreeList(std::vector<FreeBlock>& list) {
    if (list.size() <= 1) return;
    std::sort(list.begin(), list.end(),
        [](const FreeBlock& a, const FreeBlock& b) { return a.offset < b.offset; });
    size_t out = 0;
    for (size_t i = 0; i < list.size(); ++i) {
        if (out > 0 && list[out - 1].offset + list[out - 1].count == list[i].offset) {
            list[out - 1].count += list[i].count;
        } else {
            list[out++] = list[i];
        }
    }
    list.resize(out);
}

void reclaimRangeFreesLocked(std::vector<FreeBlock>& freeList,
                             std::vector<DeferredRangeFree>& deferred,
                             int& usedCount,
                             uint64_t completed) {
    if (deferred.empty()) return;
    size_t write = 0;
    bool reclaimedAny = false;
    for (size_t i = 0; i < deferred.size(); ++i) {
        const DeferredRangeFree& df = deferred[i];
        if (completed >= df.fenceValue) {
            freeList.push_back({ df.offset, df.count });
            usedCount -= df.count;
            if (usedCount < 0) usedCount = 0;
            reclaimedAny = true;
        } else {
            deferred[write++] = df;
        }
    }
    deferred.resize(write);
    if (reclaimedAny) {
        coalesceFreeList(freeList);
    }
}

void reclaimDeferredFreesLocked() {
    if (gState.vertDeferredFrees.empty() && gState.idxDeferredFrees.empty() &&
        gState.deferredSkinFrees.empty()) {
        return;
    }
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence || !dc.device) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();

    reclaimRangeFreesLocked(gState.vertFreeList, gState.vertDeferredFrees, gState.usedVertices, completed);
    reclaimRangeFreesLocked(gState.idxFreeList, gState.idxDeferredFrees, gState.usedIndices, completed);

    if (!gState.deferredSkinFrees.empty()) {
        size_t write = 0;
        for (size_t i = 0; i < gState.deferredSkinFrees.size(); ++i) {
            const DeferredSkinFree& ds = gState.deferredSkinFrees[i];
            if (completed >= ds.fenceValue) {
                int slot = ds.slot;
                if (slot >= 0 && static_cast<size_t>(slot) < gState.skins.size()) {
                    // Restore valid 1x1 white fallback SRV so slot is never dangling/null.
                    dc.device->CreateShaderResourceView(gState.whiteTex.Get(),
                        &gState.whiteSrvDesc, descCpu(static_cast<UINT>(slot)));
                    gState.skins[slot] = SkinSlot{};
                    gState.skinFreeList.push_back(slot);
                }
            } else {
                gState.deferredSkinFrees[write++] = ds;
            }
        }
        gState.deferredSkinFrees.resize(write);
    }
}

int allocFromFreeList(std::vector<FreeBlock>& list, int count, int& usedCount) {
    if (count <= 0) return -1;
    for (size_t i = 0; i < list.size(); ++i) {
        if (list[i].count >= count) {
            int offset = list[i].offset;
            list[i].offset += count;
            list[i].count -= count;
            if (list[i].count == 0) {
                list.erase(list.begin() + static_cast<ptrdiff_t>(i));
            }
            usedCount += count;
            return offset;
        }
    }
    return -1;
}

void recycleStagingSlotIfDone(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence || slot >= kFrameSlots) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    if (completed < gState.slotPendingFence[slot]) return;
    ID3D12Resource* ringRes = gState.stagingRing[slot].Get();
    for (const auto& c : gState.pendingCopies) {
        if (c.src == ringRes) return;
        for (const auto& ob : gState.overflow[slot]) {
            if (c.src == ob.res.Get()) return;
        }
    }
    gState.stagingCursor[slot] = 0;
    for (auto& ob : gState.overflow[slot]) {
        if (ob.res && ob.mapped && ob.size > 0 &&
            gState.overflowPoolBytes + ob.size <= kOverflowPoolMaxBytes) {
            gState.overflowPoolBytes += ob.size;
            gState.overflowPool.push_back(std::move(ob));
        } else if (ob.res && ob.mapped) {
            ob.res->Unmap(0, nullptr);
        }
    }
    gState.overflow[slot].clear();
}

bool ensureStagingSlotAllocatedLocked(UINT slot) {
    if (slot >= kFrameSlots) return false;
    if (gState.stagingRing[slot] && gState.stagingPtr[slot]) return true;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    gState.stagingRing[slot] = createBufferRes(dc.device.Get(), D3D12_HEAP_TYPE_UPLOAD,
        kStagingSlotBytes, D3D12_RESOURCE_FLAG_NONE,
        D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_staging_ring");
    if (!gState.stagingRing[slot]) return false;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(gState.stagingRing[slot]->Map(0, &noRead,
            reinterpret_cast<void**>(&gState.stagingPtr[slot]))) || !gState.stagingPtr[slot]) {
        gState.stagingRing[slot].Reset();
        gState.stagingPtr[slot] = nullptr;
        setErr("Map UPLOAD staging ring failed");
        return false;
    }
    gState.stagingCursor[slot] = 0;
    return true;
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset) {
    if (size == 0) return false;
    UINT slot = gState.activeUploadSlot;
    if (size <= kStagingSlotBytes && !gState.stagingPtr[slot]) {
        ensureStagingSlotAllocatedLocked(slot);
    }
    uint64_t cur = alignUp(gState.stagingCursor[slot], align);
    if (cur + size <= kStagingSlotBytes && gState.stagingPtr[slot]) {
        std::memcpy(gState.stagingPtr[slot] + cur, data, size);
        gState.stagingCursor[slot] = cur + size;
        outRes = gState.stagingRing[slot].Get();
        outOffset = cur;
        return true;
    }

    uint64_t allocSize = alignUp(static_cast<uint64_t>(size), 65536);
    size_t bestIdx = SIZE_MAX;
    uint64_t bestSize = UINT64_MAX;
    for (size_t i = 0; i < gState.overflowPool.size(); ++i) {
        const auto& cand = gState.overflowPool[i];
        if (cand.res && cand.mapped && cand.size >= allocSize && cand.size < bestSize) {
            bestIdx = i;
            bestSize = cand.size;
        }
    }
    if (bestIdx != SIZE_MAX) {
        OverflowBuf reused = std::move(gState.overflowPool[bestIdx]);
        if (bestIdx + 1 < gState.overflowPool.size()) {
            gState.overflowPool[bestIdx] = std::move(gState.overflowPool.back());
        }
        gState.overflowPool.pop_back();
        gState.overflowPoolBytes -= reused.size;
        std::memcpy(reused.mapped, data, size);
        outRes = reused.res.Get();
        outOffset = 0;
        gState.overflow[slot].push_back(std::move(reused));
        return true;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    ComPtr<ID3D12Resource> ov = createBufferRes(dc.device.Get(),
        D3D12_HEAP_TYPE_UPLOAD, allocSize, D3D12_RESOURCE_FLAG_NONE,
        D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_overflow_staging");
    if (!ov) return false;
    void* mapped = nullptr;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(ov->Map(0, &noRead, &mapped)) || !mapped) return false;
    std::memcpy(mapped, data, size);
    outRes = ov.Get();
    outOffset = 0;
    gState.overflow[slot].push_back({ std::move(ov), allocSize, mapped });
    return true;
}

void ensureBootstrapUploadsLocked(CommandContext* ctx) {
    ID3D12GraphicsCommandList* list = ctx->commandList;

    if (gState.useSharedWhiteTex) {
        scene::ensureWhiteTexUploaded(list);
        gState.whiteTexInitPending = false;
    } else if (gState.whiteTexInitPending && gState.whiteTex && gState.whiteTexStaging) {
        transitionRes(list, gState.whiteTex.Get(), gState.whiteTexState, D3D12_RESOURCE_STATE_COPY_DEST);

        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = gState.whiteTex.Get();
        dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
        dst.SubresourceIndex = 0;

        D3D12_TEXTURE_COPY_LOCATION src{};
        src.pResource = gState.whiteTexStaging.Get();
        src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        src.PlacedFootprint.Offset = 0;
        src.PlacedFootprint.Footprint.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        src.PlacedFootprint.Footprint.Width = 1;
        src.PlacedFootprint.Footprint.Height = 1;
        src.PlacedFootprint.Footprint.Depth = 1;
        src.PlacedFootprint.Footprint.RowPitch = gState.whiteTexRowPitch;

        list->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);
        transitionRes(list, gState.whiteTex.Get(), gState.whiteTexState,
            D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        gState.whiteTexInitPending = false;
    }

    if (gState.shadowIndexInitPending && gState.shadowIndexBuf && gState.shadowIndexStaging) {
        transitionRes(list, gState.shadowIndexBuf.Get(), gState.shadowIdxState, D3D12_RESOURCE_STATE_COPY_DEST);
        list->CopyBufferRegion(gState.shadowIndexBuf.Get(), 0,
            gState.shadowIndexStaging.Get(), 0,
            static_cast<UINT64>(kShadowQuadIndexCount) * sizeof(uint32_t));
        transitionRes(list, gState.shadowIndexBuf.Get(), gState.shadowIdxState,
            D3D12_RESOURCE_STATE_INDEX_BUFFER);
        gState.shadowIndexInitPending = false;
    }
}

void writeFrameBufferSrvsLocked(ID3D12Device* dev, UINT slot, UINT passIdx) {
    UINT base = frameDescBase(slot, passIdx);

    D3D12_SHADER_RESOURCE_VIEW_DESC partSrv{};
    partSrv.Format = DXGI_FORMAT_UNKNOWN;
    partSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    partSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    partSrv.Buffer.NumElements = static_cast<UINT>(gState.maxInstances);
    partSrv.Buffer.StructureByteStride = sizeof(GpuEntityPartInstance);
    dev->CreateShaderResourceView(gState.partInstanceRing[slot].Get(), &partSrv,
        descCpu(base + kDescPartInstances));

    D3D12_SHADER_RESOURCE_VIEW_DESC shSrv{};
    shSrv.Format = DXGI_FORMAT_UNKNOWN;
    shSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    shSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    shSrv.Buffer.NumElements = static_cast<UINT>(gState.maxShadows);
    shSrv.Buffer.StructureByteStride = sizeof(GpuShadowInstance);
    dev->CreateShaderResourceView(gState.shadowInstanceRing[slot].Get(), &shSrv,
        descCpu(base + kDescShadowInsts));

    D3D12_SHADER_RESOURCE_VIEW_DESC vertSrv{};
    vertSrv.Format = DXGI_FORMAT_UNKNOWN;
    vertSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    vertSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    vertSrv.Buffer.NumElements = static_cast<UINT>(gState.maxArenaVertices);
    vertSrv.Buffer.StructureByteStride = sizeof(GpuEntityVertex);
    dev->CreateShaderResourceView(gState.vertexArena.Get(), &vertSrv,
        descCpu(base + kDescVertexArena));

    D3D12_SHADER_RESOURCE_VIEW_DESC idxSrv{};
    idxSrv.Format = DXGI_FORMAT_UNKNOWN;
    idxSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    idxSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    idxSrv.Buffer.NumElements = static_cast<UINT>(gState.maxArenaIndices);
    idxSrv.Buffer.StructureByteStride = sizeof(uint32_t);
    dev->CreateShaderResourceView(gState.indexArena.Get(), &idxSrv,
        descCpu(base + kDescIndexArena));
}

bool createRootSigAndPipelines(ID3D12Device* dev) {
    if (gState.useUnivRootSig) {
        ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
        if (!sRootSig) {
            setErr("dx12_scene universal root signature unavailable for gpu_entities");
            return false;
        }
        gState.rootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
    } else {
    // Root Signature v1.0 with exact per-stage shader visibility:
    //   [0] Root CBV b0 (GpuEntityFrameUniforms) - ALL (VS + PS)
    //   [1] Root 32-bit constant b1 (instanceIdx) - VERTEX
    //   [2] VS SRV table t0, t2, t4, t5, space0 (partInstances, shadowInstances, vertexArena, indexArena) - VERTEX
    //   [3] PS SRV table t1, t3, space0 (lightmap, shadowTex) - PIXEL
    //   [4] Bindless SRV table t0..t4095, space1 (gSkinTex[4096], TEXTURE2D-only) - PIXEL
    // Static samplers:
    //   s0: point clamp (crisp MC entity skins)
    //   s1: linear clamp (MC lightmap + shadow texture)
    D3D12_DESCRIPTOR_RANGE vsFrameRanges[3] = {};
    vsFrameRanges[0].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    vsFrameRanges[0].NumDescriptors = 1;
    vsFrameRanges[0].BaseShaderRegister = 0;  // t0: partInstances
    vsFrameRanges[0].RegisterSpace = 0;
    vsFrameRanges[0].OffsetInDescriptorsFromTableStart = kDescPartInstances;

    vsFrameRanges[1].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    vsFrameRanges[1].NumDescriptors = 1;
    vsFrameRanges[1].BaseShaderRegister = 2;  // t2: shadowInstances
    vsFrameRanges[1].RegisterSpace = 0;
    vsFrameRanges[1].OffsetInDescriptorsFromTableStart = kDescShadowInsts;

    vsFrameRanges[2].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    vsFrameRanges[2].NumDescriptors = 2;
    vsFrameRanges[2].BaseShaderRegister = 4;  // t4..t5: vertexArena, indexArena
    vsFrameRanges[2].RegisterSpace = 0;
    vsFrameRanges[2].OffsetInDescriptorsFromTableStart = kDescVertexArena;

    D3D12_DESCRIPTOR_RANGE psFrameRanges[2] = {};
    psFrameRanges[0].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    psFrameRanges[0].NumDescriptors = 1;
    psFrameRanges[0].BaseShaderRegister = 1;  // t1: lightmap
    psFrameRanges[0].RegisterSpace = 0;
    psFrameRanges[0].OffsetInDescriptorsFromTableStart = kDescLightmap;

    psFrameRanges[1].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    psFrameRanges[1].NumDescriptors = 1;
    psFrameRanges[1].BaseShaderRegister = 3;  // t3: shadowTex
    psFrameRanges[1].RegisterSpace = 0;
    psFrameRanges[1].OffsetInDescriptorsFromTableStart = kDescShadowTex;

    D3D12_DESCRIPTOR_RANGE bindlessRange{};
    bindlessRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    bindlessRange.NumDescriptors = kBindlessSkinCount;
    bindlessRange.BaseShaderRegister = 0;
    bindlessRange.RegisterSpace = 1;
    bindlessRange.OffsetInDescriptorsFromTableStart = 0;

    D3D12_ROOT_PARAMETER params[5] = {};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params[0].Descriptor.ShaderRegister = 0;
    params[0].Descriptor.RegisterSpace = 0;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[1].Constants.ShaderRegister = 1;
    params[1].Constants.RegisterSpace = 0;
    params[1].Constants.Num32BitValues = 1;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_VERTEX;

    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[2].DescriptorTable.NumDescriptorRanges = _countof(vsFrameRanges);
    params[2].DescriptorTable.pDescriptorRanges = vsFrameRanges;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_VERTEX;

    params[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[3].DescriptorTable.NumDescriptorRanges = _countof(psFrameRanges);
    params[3].DescriptorTable.pDescriptorRanges = psFrameRanges;
    params[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    params[4].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[4].DescriptorTable.NumDescriptorRanges = 1;
    params[4].DescriptorTable.pDescriptorRanges = &bindlessRange;
    params[4].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_STATIC_SAMPLER_DESC samplers[3] = {};
    samplers[0].Filter = D3D12_FILTER_MIN_MAG_MIP_POINT;
    samplers[0].AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].MipLODBias = 0.0f;
    samplers[0].MaxAnisotropy = 1;
    samplers[0].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[0].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[0].MinLOD = 0.0f;
    samplers[0].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[0].ShaderRegister = 0;
    samplers[0].RegisterSpace = 0;
    samplers[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    samplers[1].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[1].AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].MipLODBias = 0.0f;
    samplers[1].MaxAnisotropy = 1;
    samplers[1].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[1].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[1].MinLOD = 0.0f;
    samplers[1].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[1].ShaderRegister = 1;
    samplers[1].RegisterSpace = 0;
    samplers[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    samplers[2].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[2].AddressU = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].AddressV = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].AddressW = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].MipLODBias = 0.0f;
    samplers[2].MaxAnisotropy = 1;
    samplers[2].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[2].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[2].MinLOD = 0.0f;
    samplers[2].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[2].ShaderRegister = 2;
    samplers[2].RegisterSpace = 0;
    samplers[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_ROOT_SIGNATURE_DESC rsd{};
    rsd.NumParameters = _countof(params);
    rsd.pParameters = params;
    rsd.NumStaticSamplers = _countof(samplers);
    rsd.pStaticSamplers = samplers;
    rsd.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

    ComPtr<ID3DBlob> sig, err;
    if (FAILED(D3D12SerializeRootSignature(&rsd, D3D_ROOT_SIGNATURE_VERSION_1, &sig, &err))) {
        std::string msg = "Serialize entity root signature failed";
        if (err && err->GetBufferPointer()) {
            msg += ": ";
            msg.append(static_cast<const char*>(err->GetBufferPointer()), err->GetBufferSize());
        }
        setErr(msg);
        return false;
    }
    if (FAILED(dev->CreateRootSignature(0, sig->GetBufferPointer(), sig->GetBufferSize(),
            IID_PPV_ARGS(&gState.rootSig)))) {
        setErr("Create entity root signature failed");
        return false;
    }
    }

    // Command signature: 24-byte stride (1 root constant instanceIdx + DrawIndexed)
    D3D12_INDIRECT_ARGUMENT_DESC args[2] = {};
    args[0].Type = D3D12_INDIRECT_ARGUMENT_TYPE_CONSTANT;
    args[0].Constant.RootParameterIndex = gState.useUnivRootSig ? 0u : 1u;
    args[0].Constant.DestOffsetIn32BitValues = 0;
    args[0].Constant.Num32BitValuesToSet = 1;

    args[1].Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW_INDEXED;

    D3D12_COMMAND_SIGNATURE_DESC csd{};
    csd.ByteStride = sizeof(GpuEntityDrawCmd);
    csd.NumArgumentDescs = 2;
    csd.pArgumentDescs = args;
    if (FAILED(dev->CreateCommandSignature(&csd, gState.rootSig.Get(),
            IID_PPV_ARGS(&gState.cmdSig)))) {
        setErr("Create entity CommandSignature failed");
        return false;
    }

    // Compile SM 5.1 entity (IA + vertex-pulling) & shadow shaders
    auto entVs = compileShader(kEntityShaderSrc, "VSMain", "vs_5_1", "gpu_entities_vs");
    auto entPullVs = compileShader(kEntityShaderSrc, "VSMainPull", "vs_5_1", "gpu_entities_pull_vs");
    auto entOpaquePs = compileShader(kEntityShaderSrc, "PSMainOpaque", "ps_5_1", "gpu_entities_opaque_ps");
    auto entCutoutPs = compileShader(kEntityShaderSrc, "PSMainCutout", "ps_5_1", "gpu_entities_cutout_ps");
    auto entGlintPs = compileShader(kEntityShaderSrc, "PSGlintMain", "ps_5_1", "gpu_entities_glint_ps");
    auto shdVs = compileShader(kShadowShaderSrc, "VSMain", "vs_5_1", "gpu_shadows_vs");
    auto shdPs = compileShader(kShadowShaderSrc, "PSMain", "ps_5_1", "gpu_shadows_ps");
    if (!entVs || !entPullVs || !entOpaquePs || !entCutoutPs || !entGlintPs || !shdVs || !shdPs) return false;

    D3D12_INPUT_ELEMENT_DESC entLayout[] = {
        { "POSITION", 0, DXGI_FORMAT_R32G32B32_FLOAT, 0,  0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "TEXCOORD", 0, DXGI_FORMAT_R32G32_FLOAT,    0, 12, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "NORMAL",   0, DXGI_FORMAT_R8G8B8A8_SNORM,  0, 20, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
    };

    for (int pass = 0; pass < kPassCount; ++pass) {
        for (int hasDepth = 0; hasDepth < 2; ++hasDepth) {
            for (int revZ = 0; revZ < 2; ++revZ) {
                D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                gpsd.pRootSignature = gState.rootSig.Get();
                gpsd.VS = { entVs->GetBufferPointer(), entVs->GetBufferSize() };
                ID3DBlob* psBlob = (pass == kPassGlintAdditive) ? entGlintPs.Get()
                    : (pass == kPassOpaque) ? entOpaquePs.Get()
                    : entCutoutPs.Get();
                gpsd.PS = { psBlob->GetBufferPointer(), psBlob->GetBufferSize() };
                gpsd.InputLayout = { entLayout, _countof(entLayout) };
                gpsd.SampleMask = UINT_MAX;
                gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
                gpsd.RasterizerState.CullMode = (pass == kPassOpaque || pass == kPassDecal)
                    ? D3D12_CULL_MODE_BACK
                    : D3D12_CULL_MODE_NONE;
                if (pass == kPassDecal) {
                    // Positive bias pulls closer in reverse-Z (GREATER_EQUAL); negative pulls closer in forward-Z (LESS_EQUAL).
                    gpsd.RasterizerState.DepthBias = revZ ? 2 : -2;
                    gpsd.RasterizerState.DepthBiasClamp = 0.0f;
                    gpsd.RasterizerState.SlopeScaledDepthBias = revZ ? 2.0f : -2.0f;
                }
                gpsd.RasterizerState.FrontCounterClockwise = TRUE;
                gpsd.RasterizerState.DepthClipEnable = TRUE;
                gpsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
                gpsd.NumRenderTargets = 1;
                gpsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
                gpsd.SampleDesc.Count = 1;

                auto& rt0 = gpsd.BlendState.RenderTarget[0];
                rt0.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
                if (pass == kPassTranslucent || pass == kPassDecal) {
                    rt0.BlendEnable = TRUE;
                    rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                    rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOp = D3D12_BLEND_OP_ADD;
                    rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
                    rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                } else if (pass == kPassGlintAdditive) {
                    rt0.BlendEnable = TRUE;
                    rt0.SrcBlend = D3D12_BLEND_SRC_COLOR;
                    rt0.DestBlend = D3D12_BLEND_ONE;
                    rt0.BlendOp = D3D12_BLEND_OP_ADD;
                    rt0.SrcBlendAlpha = D3D12_BLEND_ZERO;
                    rt0.DestBlendAlpha = D3D12_BLEND_ONE;
                    rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                }

                if (hasDepth) {
                    gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                    gpsd.DepthStencilState.DepthEnable = TRUE;
                    gpsd.DepthStencilState.DepthWriteMask =
                        (pass == kPassTranslucent || pass == kPassGlintAdditive || pass == kPassDecal)
                            ? D3D12_DEPTH_WRITE_MASK_ZERO
                            : D3D12_DEPTH_WRITE_MASK_ALL;
                    if (pass == kPassGlintAdditive) {
                        gpsd.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_EQUAL;
                    } else {
                        gpsd.DepthStencilState.DepthFunc = revZ
                            ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                            : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                    }
                } else {
                    gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                    gpsd.DepthStencilState.DepthEnable = FALSE;
                }

                static const char kEntRsId[] = "gpu_entities_v4";
                const uint32_t entVariant = static_cast<uint32_t>((pass << 2) | (hasDepth << 1) | revZ);
                const psocache::Key128 entKey = psocache::computeGraphicsPsoKey(
                    gpsd, kEntRsId, sizeof(kEntRsId) - 1, entVariant);
                if (FAILED(psocache::getOrCreateGraphicsPso(dev, entKey, gpsd,
                        IID_PPV_ARGS(&gState.entityPso[pass][hasDepth][revZ])))) {
                    setErr("CreateGraphicsPipelineState (entity) failed");
                    return false;
                }

                // Single-draw vertex-pulling PSO (zero input-assembler VB/IB fetch)
                gpsd.VS = { entPullVs->GetBufferPointer(), entPullVs->GetBufferSize() };
                gpsd.InputLayout = { nullptr, 0 };
                const psocache::Key128 entPullKey = psocache::computeGraphicsPsoKey(
                    gpsd, kEntRsId, sizeof(kEntRsId) - 1, 0x100u | entVariant);
                if (FAILED(psocache::getOrCreateGraphicsPso(dev, entPullKey, gpsd,
                        IID_PPV_ARGS(&gState.entityPullPso[pass][hasDepth][revZ])))) {
                    setErr("CreateGraphicsPipelineState (entityPull) failed");
                    return false;
                }
            }
        }
    }

    for (int hasDepth = 0; hasDepth < 2; ++hasDepth) {
        for (int revZ = 0; revZ < 2; ++revZ) {
            D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
            gpsd.pRootSignature = gState.rootSig.Get();
            gpsd.VS = { shdVs->GetBufferPointer(), shdVs->GetBufferSize() };
            gpsd.PS = { shdPs->GetBufferPointer(), shdPs->GetBufferSize() };
            gpsd.InputLayout = { nullptr, 0 };
            gpsd.SampleMask = UINT_MAX;
            gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
            gpsd.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
            gpsd.RasterizerState.DepthClipEnable = TRUE;
            gpsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
            gpsd.NumRenderTargets = 1;
            gpsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
            gpsd.SampleDesc.Count = 1;

            auto& rt0 = gpsd.BlendState.RenderTarget[0];
            rt0.BlendEnable = TRUE;
            rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
            rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
            rt0.BlendOp = D3D12_BLEND_OP_ADD;
            rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
            rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
            rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
            rt0.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;

            if (hasDepth) {
                gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                gpsd.DepthStencilState.DepthEnable = TRUE;
                gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                gpsd.DepthStencilState.DepthFunc = revZ
                    ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                    : D3D12_COMPARISON_FUNC_LESS_EQUAL;
            } else {
                gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                gpsd.DepthStencilState.DepthEnable = FALSE;
            }

            static const char kShdRsId[] = "gpu_entities_shadow_v3";
            const uint32_t shdVariant = static_cast<uint32_t>((hasDepth << 1) | revZ);
            const psocache::Key128 shdKey = psocache::computeGraphicsPsoKey(
                gpsd, kShdRsId, sizeof(kShdRsId) - 1, shdVariant);
            if (FAILED(psocache::getOrCreateGraphicsPso(dev, shdKey, gpsd,
                    IID_PPV_ARGS(&gState.shadowPso[hasDepth][revZ])))) {
                setErr("CreateGraphicsPipelineState (shadow) failed");
                return false;
            }
        }
    }

    return true;
}

}  // namespace

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(int maxArenaVertices, int maxArenaIndices, int maxInstances, int maxShadows) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();
    if (dc.resourceBindingTier == D3D12_RESOURCE_BINDING_TIER_1) {
        setErr("GPU entities bindless descriptor array requires D3D12 Resource Binding Tier 2+");
        return false;
    }

    gState.maxArenaVertices = (maxArenaVertices > 0) ? maxArenaVertices : kDefaultMaxArenaVertices;
    gState.maxArenaIndices  = (maxArenaIndices  > 0) ? maxArenaIndices  : kDefaultMaxArenaIndices;
    gState.maxInstances     = (maxInstances     > 0) ? maxInstances     : kDefaultMaxInstances;
    gState.maxShadows       = (maxShadows       > 0) ? maxShadows       : kDefaultMaxShadows;
    gState.lastError.clear();

    // 0. Lazily initialize dx12_scene shared core (root sig, bindlessHeap, whiteTex).
    scene::ensureSharedCore();
    gState.useUnivRootSig = scene::isSharedCoreReady() && (scene::getUniversalRootSignature() != nullptr);
    gState.useBindlessHeap = scene::isSharedCoreReady() && (scene::getBindlessHeap() != nullptr);
    gState.useSharedWhiteTex = scene::isSharedCoreReady() && (scene::getWhiteTex() != nullptr);
    if (!gState.useBindlessHeap) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-entities] dx12_scene bindlessHeap unavailable\n");
        }
        setErr("dx12_scene bindlessHeap unavailable for gpu_entities");
        return false;
    }

    // 1. Persistent ModelPart geometry arena (DEFAULT heap VB + R32_UINT IB)
    uint64_t vbBytes = static_cast<uint64_t>(gState.maxArenaVertices) * sizeof(GpuEntityVertex);
    uint64_t ibBytes = static_cast<uint64_t>(gState.maxArenaIndices) * sizeof(uint32_t);
    gState.vertexArena = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, vbBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_vertex_arena");
    gState.indexArena = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, ibBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_index_arena");
    if (!gState.vertexArena || !gState.indexArena) return false;

    // 2. 1x1 white fallback TEXTURE2D + staging upload buffer (shared from dx12_scene when ready)
    if (gState.useSharedWhiteTex) {
        gState.whiteTex = scene::getWhiteTex();  // AddRef alias; dx12_scene retains ownership
        gState.whiteTexStaging.Reset();
        gState.whiteTexInitPending = false;
    } else {
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_DEFAULT;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        rd.Width = 1;
        rd.Height = 1;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        rd.SampleDesc.Count = 1;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
                D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&gState.whiteTex)))) {
            setErr("Create white fallback texture failed");
            return false;
        }
        gState.whiteTexRowPitch = D3D12_TEXTURE_DATA_PITCH_ALIGNMENT;
        gState.whiteTexStaging = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD,
            gState.whiteTexRowPitch, D3D12_RESOURCE_FLAG_NONE,
            D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_white_staging");
        if (!gState.whiteTexStaging) return false;
        uint8_t* ptr = nullptr;
        D3D12_RANGE noRead{ 0, 0 };
        if (FAILED(gState.whiteTexStaging->Map(0, &noRead, reinterpret_cast<void**>(&ptr))) || !ptr) {
            setErr("Map white fallback staging failed");
            return false;
        }
        const uint32_t whitePixel = 0xFFFFFFFFu;
        std::memcpy(ptr, &whitePixel, sizeof(whitePixel));
        gState.whiteTexStaging->Unmap(0, nullptr);
        gState.whiteTexInitPending = true;
    }

    // 3. Static shadow quad index buffer (0, 1, 2, 0, 2, 3)
    {
        uint64_t shIbBytes = static_cast<uint64_t>(kShadowQuadIndexCount) * sizeof(uint32_t);
        gState.shadowIndexBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, shIbBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_shadow_ib");
        gState.shadowIndexStaging = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, shIbBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_shadow_ib_staging");
        if (!gState.shadowIndexBuf || !gState.shadowIndexStaging) return false;
        uint32_t* dst = nullptr;
        D3D12_RANGE noRead{ 0, 0 };
        if (FAILED(gState.shadowIndexStaging->Map(0, &noRead, reinterpret_cast<void**>(&dst))) || !dst) {
            setErr("Map shadow index staging failed");
            return false;
        }
        const uint32_t quadIdx[kShadowQuadIndexCount] = { 0, 1, 2, 0, 2, 3 };
        std::memcpy(dst, quadIdx, sizeof(quadIdx));
        gState.shadowIndexStaging->Unmap(0, nullptr);
        gState.shadowIndexInitPending = true;
    }

    // 4. 4-slot mapped UPLOAD rings (stagingRing[s] is lazily allocated on first uploadMesh())
    uint64_t partRingBytes = static_cast<uint64_t>(gState.maxInstances) * sizeof(GpuEntityPartInstance);
    uint64_t shadowRingBytes = static_cast<uint64_t>(gState.maxShadows) * sizeof(GpuShadowInstance);
    uint64_t indirectBytes = static_cast<uint64_t>(gState.maxInstances) * sizeof(GpuEntityDrawCmd);
    D3D12_RANGE noRead{ 0, 0 };

    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.stagingRing[s].Reset();
        gState.stagingPtr[s] = nullptr;
        gState.partInstanceRing[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, partRingBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_part_ring");
        gState.shadowInstanceRing[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, shadowRingBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_shadow_ring");
        gState.indirectArgRing[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, indirectBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_indirect_ring");
        gState.frameUniformBuf[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD,
            static_cast<uint64_t>(kMaxFrameCbvSlots) * sizeof(GpuEntityFrameUniforms),
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_frame_cb");

        if (!gState.partInstanceRing[s] || !gState.shadowInstanceRing[s] ||
            !gState.indirectArgRing[s] || !gState.frameUniformBuf[s]) {
            return false;
        }

        if (FAILED(gState.partInstanceRing[s]->Map(0, &noRead, reinterpret_cast<void**>(&gState.partInstancePtr[s]))) ||
            FAILED(gState.shadowInstanceRing[s]->Map(0, &noRead, reinterpret_cast<void**>(&gState.shadowInstancePtr[s]))) ||
            FAILED(gState.indirectArgRing[s]->Map(0, &noRead, reinterpret_cast<void**>(&gState.indirectArgPtr[s]))) ||
            FAILED(gState.frameUniformBuf[s]->Map(0, &noRead, reinterpret_cast<void**>(&gState.frameUniformPtr[s])))) {
            setErr("Map UPLOAD ring failed");
            return false;
        }
        gState.stagingCursor[s] = 0;
        gState.slotPendingFence[s] = 0;
        gState.partInstanceCursor[s] = 0;
        gState.shadowInstanceCursor[s] = 0;
        gState.indirectArgCursor[s] = 0;
        gState.frameUniformCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0;
        gState.frameDescCursor[s] = 0;
    }

    // 5. Verify SHADER_VISIBLE descriptor heap (scene bindlessHeap or fallback drawHeap)
    if (gState.useBindlessHeap) {
        if (!scene::getBindlessHeap()) {
            setErr("dx12_scene bindlessHeap not initialized");
            return false;
        }
    } else if (!dc.drawHeap) {
        setErr("Shared drawHeap not initialized");
        return false;
    }

    // Pre-fill ALL 4096 skin slots + frame fallback texture slots with valid 1x1 white TEXTURE2D SRV
    gState.whiteSrvDesc = {};
    gState.whiteSrvDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    gState.whiteSrvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    gState.whiteSrvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    gState.whiteSrvDesc.Texture2D.MipLevels = 1;

    for (UINT i = 0; i < kBindlessSkinCount; ++i) {
        dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc, descCpu(i));
    }
    for (UINT s = 0; s < kFrameSlots; ++s) {
        for (UINT p = 0; p < kMaxFramePasses; ++p) {
            writeFrameBufferSrvsLocked(dev, s, p);
            UINT base = frameDescBase(s, p);
            dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc, descCpu(base + kDescLightmap));
            dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc, descCpu(base + kDescShadowTex));
        }
    }

    // 6. Initialize free lists
    gState.vertFreeList.clear();
    gState.vertFreeList.push_back({ 0, gState.maxArenaVertices });
    gState.vertDeferredFrees.clear();
    gState.usedVertices = 0;

    gState.idxFreeList.clear();
    gState.idxFreeList.push_back({ 0, gState.maxArenaIndices });
    gState.idxDeferredFrees.clear();
    gState.usedIndices = 0;

    gState.skins.assign(kBindlessSkinCount, SkinSlot{});
    gState.skinFreeList.clear();
    gState.skinFreeList.reserve(kBindlessSkinCount);
    for (int i = static_cast<int>(kBindlessSkinCount) - 1; i >= 0; --i) {
        gState.skinFreeList.push_back(i);
    }
    gState.deferredSkinFrees.clear();
    gState.viewToSkinSlot.clear();
    gState.pendingSkinTransitions.clear();
    gState.scratchInstances.clear();
    gState.activeSkinCount = 0;

    // 7. Root signature, CommandSignature & PSOs
    if (!createRootSigAndPipelines(dev)) return false;

    gState.ready = true;
    std::fprintf(stderr,
        "[dx12-entities] initialized: maxVerts=%d maxIndices=%d maxInstances=%d maxShadows=%d bindlessSkins=%u univRootSig=%s bindlessHeap=%s sharedWhiteTex=%s\n",
        gState.maxArenaVertices, gState.maxArenaIndices, gState.maxInstances, gState.maxShadows,
        kBindlessSkinCount,
        gState.useUnivRootSig ? "true" : "false",
        gState.useBindlessHeap ? "true" : "false",
        gState.useSharedWhiteTex ? "true" : "false");
    dbgLogInfo("[gpu_entities] initialized: maxVerts=%d maxIndices=%d maxInstances=%d maxShadows=%d bindlessSkins=%u univRootSig=%d bindlessHeap=%d sharedWhiteTex=%d",
        gState.maxArenaVertices, gState.maxArenaIndices, gState.maxInstances, gState.maxShadows,
        kBindlessSkinCount, gState.useUnivRootSig ? 1 : 0, gState.useBindlessHeap ? 1 : 0, gState.useSharedWhiteTex ? 1 : 0);
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.ready = false;

    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.stagingRing[s] && gState.stagingPtr[s]) {
            gState.stagingRing[s]->Unmap(0, nullptr);
            gState.stagingPtr[s] = nullptr;
        }
        if (gState.partInstanceRing[s] && gState.partInstancePtr[s]) {
            gState.partInstanceRing[s]->Unmap(0, nullptr);
            gState.partInstancePtr[s] = nullptr;
        }
        if (gState.shadowInstanceRing[s] && gState.shadowInstancePtr[s]) {
            gState.shadowInstanceRing[s]->Unmap(0, nullptr);
            gState.shadowInstancePtr[s] = nullptr;
        }
        if (gState.indirectArgRing[s] && gState.indirectArgPtr[s]) {
            gState.indirectArgRing[s]->Unmap(0, nullptr);
            gState.indirectArgPtr[s] = nullptr;
        }
        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) {
            gState.frameUniformBuf[s]->Unmap(0, nullptr);
            gState.frameUniformPtr[s] = nullptr;
        }
        for (auto& ob : gState.overflow[s]) {
            if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
        }
        gState.overflow[s].clear();
        gState.stagingRing[s].Reset();
        gState.partInstanceRing[s].Reset();
        gState.shadowInstanceRing[s].Reset();
        gState.indirectArgRing[s].Reset();
        gState.frameUniformBuf[s].Reset();
    }
    for (auto& ob : gState.overflowPool) {
        if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
    }
    gState.overflowPool.clear();
    gState.overflowPoolBytes = 0;

    gState.pendingCopies.clear();
    gState.skins.clear();
    gState.skinFreeList.clear();
    gState.deferredSkinFrees.clear();
    gState.viewToSkinSlot.clear();
    gState.pendingSkinTransitions.clear();
    gState.scratchInstances.clear();
    gState.activeSkinCount = 0;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.partInstanceCursor[s] = 0;
        gState.shadowInstanceCursor[s] = 0;
        gState.indirectArgCursor[s] = 0;
        gState.frameUniformCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0;
        gState.frameDescCursor[s] = 0;
        gState.pendingUploadRanges[s].clear();
        for (UINT p = 0; p < kMaxFramePasses; ++p) {
            gState.cachedLightmapCpu[s][p] = 0;
            gState.cachedShadowTexCpu[s][p] = 0;
        }
    }

    gState.vertFreeList.clear();
    gState.vertDeferredFrees.clear();
    gState.idxFreeList.clear();
    gState.idxDeferredFrees.clear();
    gState.usedVertices = 0;
    gState.usedIndices = 0;

    for (int p = 0; p < kPassCount; ++p) {
        for (int d = 0; d < 2; ++d) {
            for (int r = 0; r < 2; ++r) {
                gState.entityPso[p][d][r].Reset();
                gState.entityPullPso[p][d][r].Reset();
            }
        }
    }
    for (int d = 0; d < 2; ++d) {
        for (int r = 0; r < 2; ++r) {
            gState.shadowPso[d][r].Reset();
        }
    }
    gState.cmdSig.Reset();
    gState.rootSig.Reset();
    gState.useUnivRootSig = false;
    gState.useBindlessHeap = false;
    gState.useSharedWhiteTex = false;
    gState.shadowIndexStaging.Reset();
    gState.shadowIndexBuf.Reset();
    gState.whiteTexStaging.Reset();
    gState.whiteTex.Reset();
    gState.indexArena.Reset();
    gState.vertexArena.Reset();
    gState.lastCmdCtx = nullptr;
    gState.lastCmdFence = UINT64_MAX;
    gState.lastCmdSlot = UINT_MAX;
}

bool isReady() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.ready;
}

int allocMesh(int vertexCount, int indexCount, int64_t* outVertexOffset, int64_t* outIndexOffset) {
    if (outVertexOffset) *outVertexOffset = -1;
    if (outIndexOffset) *outIndexOffset = -1;
    if (vertexCount <= 0 || indexCount <= 0) return -1;

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return -1;

    reclaimDeferredFreesLocked();

    int vOff = allocFromFreeList(gState.vertFreeList, vertexCount, gState.usedVertices);
    if (vOff < 0) return -1;

    int iOff = allocFromFreeList(gState.idxFreeList, indexCount, gState.usedIndices);
    if (iOff < 0) {
        // Roll back vertex allocation immediately
        gState.vertFreeList.push_back({ vOff, vertexCount });
        coalesceFreeList(gState.vertFreeList);
        gState.usedVertices -= vertexCount;
        return -1;
    }

    if (outVertexOffset) *outVertexOffset = static_cast<int64_t>(vOff);
    if (outIndexOffset) *outIndexOffset = static_cast<int64_t>(iOff);
    return 0;
}

void freeMesh(int vertexOffset, int vertexCount, int indexOffset, int indexCount) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return;

    DeviceContext& dc = deviceContextForJni();
    uint64_t targetFence = dc.queueFenceValue + 1;

    if (vertexOffset >= 0 && vertexCount > 0) {
        gState.vertDeferredFrees.push_back({ vertexOffset, vertexCount, targetFence });
    }
    if (indexOffset >= 0 && indexCount > 0) {
        gState.idxDeferredFrees.push_back({ indexOffset, indexCount, targetFence });
    }
}

bool uploadMesh(const void* vertData, size_t vertByteAvail, int dstVertexOffset, int vertexCount,
                const void* idxData, size_t idxByteAvail, int dstIndexOffset, int indexCount) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    if (vertexCount > 0) {
        if (!vertData || dstVertexOffset < 0 ||
            static_cast<int64_t>(dstVertexOffset) + static_cast<int64_t>(vertexCount) >
                static_cast<int64_t>(gState.maxArenaVertices)) {
            return false;
        }
        size_t need = static_cast<size_t>(vertexCount) * sizeof(GpuEntityVertex);
        if (vertByteAvail < need) return false;

        ID3D12Resource* src = nullptr;
        uint64_t srcOff = 0;
        if (!stageBytesLocked(vertData, need, 16, src, srcOff)) return false;

        const uint64_t vDstOff = static_cast<uint64_t>(dstVertexOffset) * sizeof(GpuEntityVertex);
        gState.pendingUploadRanges[gState.activeUploadSlot % kFrameSlots].add(
            reinterpret_cast<uintptr_t>(gState.vertexArena.Get()), vDstOff, vDstOff + need);
        gState.pendingCopies.push_back({
            src,
            srcOff,
            gState.vertexArena.Get(),
            vDstOff,
            static_cast<uint64_t>(need)
        });
    }

    if (indexCount > 0) {
        if (!idxData || dstIndexOffset < 0 ||
            static_cast<int64_t>(dstIndexOffset) + static_cast<int64_t>(indexCount) >
                static_cast<int64_t>(gState.maxArenaIndices)) {
            return false;
        }
        size_t need = static_cast<size_t>(indexCount) * sizeof(uint32_t);
        if (idxByteAvail < need) return false;

        ID3D12Resource* src = nullptr;
        uint64_t srcOff = 0;
        if (!stageBytesLocked(idxData, need, 16, src, srcOff)) return false;

        const uint64_t iDstOff = static_cast<uint64_t>(dstIndexOffset) * sizeof(uint32_t);
        gState.pendingUploadRanges[gState.activeUploadSlot % kFrameSlots].add(
            reinterpret_cast<uintptr_t>(gState.indexArena.Get()), iDstOff, iDstOff + need);
        gState.pendingCopies.push_back({
            src,
            srcOff,
            gState.indexArena.Get(),
            iDstOff,
            static_cast<uint64_t>(need)
        });
    }

    return true;
}

void appendPendingSkinTransitionsLocked(CommandContext* ctx,
    D3D12_RESOURCE_BARRIER* barriers, UINT& bCount, UINT maxBarriers) {
    if (gState.pendingSkinTransitions.empty()) return;
    for (int skinSlot : gState.pendingSkinTransitions) {
        if (skinSlot >= 0 && static_cast<size_t>(skinSlot) < gState.skins.size()) {
            SkinSlot& ss = gState.skins[skinSlot];
            if (ss.inUse && ss.sourceTex && ss.sourceTex->resource) {
                if (bCount == maxBarriers) {
                    ctx->commandList->ResourceBarrier(bCount, barriers);
                    bCount = 0;
                }
                appendTransition(ctx, ss.sourceTex->resource.Get(),
                    D3D12_RESOURCE_STATE_COMMON,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                    barriers, bCount, maxBarriers);
            }
        }
    }
    gState.pendingSkinTransitions.clear();
}

void flushMeshUploads(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return;

    syncCommandListGeneration(ctx);
    ensureBootstrapUploadsLocked(ctx);

    ID3D12GraphicsCommandList* list = ctx->commandList;

    if (gState.pendingCopies.empty()) {
        if (!gState.pendingSkinTransitions.empty()) {
            D3D12_RESOURCE_BARRIER barriers[64];
            UINT bCount = 0;
            appendPendingSkinTransitionsLocked(ctx, barriers, bCount, 64);
            if (bCount > 0) {
                list->ResourceBarrier(bCount, barriers);
            }
        }
        return;
    }

    bool touchVerts = false;
    bool touchIdx = false;
    for (const auto& c : gState.pendingCopies) {
        if (c.dst == gState.vertexArena.Get()) touchVerts = true;
        else if (c.dst == gState.indexArena.Get()) touchIdx = true;
    }

    auto flushBarriers = [&](D3D12_RESOURCE_STATES dstVert, D3D12_RESOURCE_STATES dstIdx,
                             bool drainSkins) {
        D3D12_RESOURCE_BARRIER b[64];
        UINT n = 0;
        if (touchVerts && gState.vertexArena && gState.vertexState != dstVert) {
            b[n].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[n].Transition.pResource = gState.vertexArena.Get();
            b[n].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[n].Transition.StateBefore = gState.vertexState;
            b[n].Transition.StateAfter = dstVert;
            gState.vertexState = dstVert;
            ++n;
        }
        if (touchIdx && gState.indexArena && gState.indexState != dstIdx) {
            b[n].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[n].Transition.pResource = gState.indexArena.Get();
            b[n].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[n].Transition.StateBefore = gState.indexState;
            b[n].Transition.StateAfter = dstIdx;
            gState.indexState = dstIdx;
            ++n;
        }
        if (drainSkins && !gState.pendingSkinTransitions.empty()) {
            appendPendingSkinTransitionsLocked(ctx, b, n, 64);
        }
        if (n > 0) list->ResourceBarrier(n, b);
    };

    flushBarriers(D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_COPY_DEST, false);

    for (const auto& c : gState.pendingCopies) {
        list->CopyBufferRegion(c.dst, c.dstOffset, c.src, c.srcOffset, c.size);
    }
    gState.pendingCopies.clear();
    gState.pendingUploadRanges[gState.activeUploadSlot % kFrameSlots].clear();

    flushBarriers(kVertexArenaReadState, kIndexArenaReadState, true);

    markSlotUsed(gState.activeUploadSlot);
    UINT nextSlot = (ctx->currentListSlot + 1) % kFrameSlots;
    gState.activeUploadSlot = nextSlot;
    recycleStagingSlotIfDone(nextSlot);
}

int registerSkin(Dx12Object* texView) {
    if (!texView || texView->cpuHandle.ptr == 0) return -1;

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return -1;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return -1;

    reclaimDeferredFreesLocked();

    auto it = gState.viewToSkinSlot.find(texView);
    if (it != gState.viewToSkinSlot.end()) {
        int slot = it->second;
        gState.skins[slot].refCount++;
        return slot;
    }

    if (gState.skinFreeList.empty()) {
        setErr("Bindless skin table full (4096 slots)");
        return -1;
    }

    int slot = gState.skinFreeList.back();
    gState.skinFreeList.pop_back();

    // Copy SRV from CPU-only srvCpuHeap into our SHADER_VISIBLE bindless slot.
    dc.device->CopyDescriptorsSimple(1, descCpu(static_cast<UINT>(slot)),
        texView->cpuHandle, D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    SkinSlot& ss = gState.skins[slot];
    ss.inUse = true;
    ss.refCount = 1;
    ss.view = texView;
    ss.sourceTex = texView->sourceTexture;
    ss.retainedResource = (texView->sourceTexture && texView->sourceTexture->resource)
        ? texView->sourceTexture->resource
        : nullptr;

    gState.viewToSkinSlot.emplace(texView, slot);
    if (ss.sourceTex) {
        gState.pendingSkinTransitions.push_back(slot);
    }
    gState.activeSkinCount++;
    return slot;
}

void unregisterSkin(int skinIndex) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return;
    if (skinIndex < 0 || static_cast<size_t>(skinIndex) >= gState.skins.size()) return;

    SkinSlot& ss = gState.skins[skinIndex];
    if (!ss.inUse) return;

    ss.refCount--;
    if (ss.refCount <= 0) {
        if (ss.view) {
            gState.viewToSkinSlot.erase(ss.view);
        }
        ss.inUse = false;
        ss.refCount = 0;
        ss.view = nullptr;
        ss.sourceTex = nullptr;
        gState.activeSkinCount--;
        if (gState.activeSkinCount < 0) gState.activeSkinCount = 0;

        DeviceContext& dc = deviceContextForJni();
        uint64_t targetFence = dc.queueFenceValue + 1;
        gState.deferredSkinFrees.push_back({ skinIndex, targetFence });
    }
}

bool setFrameUniforms(CommandContext* ctx, const GpuEntityFrameUniforms& uniforms) {
    if (!ctx) return false;
    GpuEntityFrameUniforms normalized = uniforms;
    normalizeVec3(normalized.lightDir0);
    normalizeVec3(normalized.lightDir1);

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameUniformCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_entities frameUniformCursor exhausted for frame slot");
        return false;
    }
    gState.frameUniformCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuEntityFrameUniforms);
    std::memcpy(dst, &normalized, sizeof(GpuEntityFrameUniforms));
    std::memcpy(&gState.lastFrameFlags, &normalized.flags, sizeof(uint32_t));
    return true;
}

void renderParts(CommandContext* ctx, int passMode,
                 const GpuEntityPartInstance* instances, int instanceCount,
                 Dx12Object* lightmapView, bool hasDepth, bool /*flipY*/,
                 int width, int height) {
    if (!ctx || !ctx->commandList || !instances || instanceCount <= 0) return;
    if (passMode < kPassOpaque || passMode > kPassDecal) passMode = kPassOpaque;

    // Snapshots captured under gState.mutex so command recording executes lock-free.
    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    bool useUnivRootSig = false;
    ID3D12CommandSignature* cmdSig = nullptr;
    ID3D12PipelineState* pullPso = nullptr;
    ID3D12PipelineState* iaPso = nullptr;
    ID3D12Resource* vertexArena = nullptr;
    ID3D12Resource* indexArena = nullptr;
    ID3D12Resource* indirectRing = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS vbAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS ibAddr = 0;
    UINT vbSize = 0;
    UINT ibSize = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE frameDescGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE bindlessDescGpu{};

    int instBase = 0;
    int nSmall = 0, nMed0 = 0, nMed1 = 0, nMed2 = 0, nLarge = 0;
    uint32_t maxSmallIdx = 0, maxMed0Idx = 0, maxMed1Idx = 0, maxMed2Idx = 0;
    uint64_t indirectByteOffset = 0;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return;
        ID3D12Device* dev = dc.device.Get();

        syncCommandListGeneration(ctx);
        ensureBootstrapUploadsLocked(ctx);

        UINT slot = ctx->currentListSlot % kFrameSlots;
        markSlotUsed(slot);

        // Safe fallback if a skin was registered after flushMeshUploads(ctx).
        if (!gState.pendingSkinTransitions.empty()) {
            D3D12_RESOURCE_BARRIER barriers[64];
            UINT bCount = 0;
            appendPendingSkinTransitionsLocked(ctx, barriers, bCount, 64);
            if (bCount > 0) {
                ctx->commandList->ResourceBarrier(bCount, barriers);
            }
        }

        if (lightmapView && lightmapView->sourceTexture) {
            transitionTextureTo(ctx, lightmapView->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }

        UINT passIdx = gState.frameDescCursor[slot];
        if (passIdx >= kMaxFramePasses) {
            setErr("gpu_entities frame descriptor passes exhausted for frame slot");
            return;
        }
        gState.frameDescCursor[slot] = passIdx + 1;

        int remaining = gState.maxInstances - gState.partInstanceCursor[slot];
        if (remaining <= 0) {
            setErr("partInstanceRing exhausted for frame slot");
            return;
        }
        int count = std::min(instanceCount, remaining);

        // 1. Classify into 5 buckets: small (<=36), med0 (<=64), med1 (<=128), med2 (<=256), large (>256).
        int nZero = 0;
        for (int i = 0; i < count; ++i) {
            uint32_t ic = instances[i].indexCount;
            if (ic == 0) {
                ++nZero;
            } else if (ic <= kPullCubeIndices) {
                ++nSmall;
                if (ic > maxSmallIdx) maxSmallIdx = ic;
            } else if (ic <= kPullMed0Indices) {
                ++nMed0;
                if (ic > maxMed0Idx) maxMed0Idx = ic;
            } else if (ic <= kPullMed1Indices) {
                ++nMed1;
                if (ic > maxMed1Idx) maxMed1Idx = ic;
            } else if (ic <= kPullMaxIndices) {
                ++nMed2;
                if (ic > maxMed2Idx) maxMed2Idx = ic;
            } else {
                ++nLarge;
            }
        }

        const int nPull = nSmall + nMed0 + nMed1 + nMed2;
        const int nTotal = nPull + nLarge;
        if (nTotal == 0) return;

        instBase = gState.partInstanceCursor[slot];
        gState.partInstanceCursor[slot] += nTotal;
        GpuEntityPartInstance* instDst = gState.partInstancePtr[slot] + instBase;

        // 2. Upload instances sequentially to write-combined UPLOAD memory.
        const bool isHomogeneous = (nZero == 0) && (
            nSmall == nTotal || nMed0 == nTotal || nMed1 == nTotal ||
            nMed2 == nTotal || nLarge == nTotal);

        if (isHomogeneous) {
            std::memcpy(instDst, instances, static_cast<size_t>(nTotal) * sizeof(GpuEntityPartInstance));
        } else {
            // Partition in cached CPU scratch memory first to avoid write-combined thrashing.
            gState.scratchInstances.resize(static_cast<size_t>(nTotal));
            GpuEntityPartInstance* scratch = gState.scratchInstances.data();

            int wSmall = 0;
            int wMed0  = nSmall;
            int wMed1  = wMed0 + nMed0;
            int wMed2  = wMed1 + nMed1;
            int wLarge = wMed2 + nMed2;

            for (int i = 0; i < count; ++i) {
                uint32_t ic = instances[i].indexCount;
                if (ic == 0) continue;
                if (ic <= kPullCubeIndices) {
                    scratch[wSmall++] = instances[i];
                } else if (ic <= kPullMed0Indices) {
                    scratch[wMed0++] = instances[i];
                } else if (ic <= kPullMed1Indices) {
                    scratch[wMed1++] = instances[i];
                } else if (ic <= kPullMaxIndices) {
                    scratch[wMed2++] = instances[i];
                } else {
                    scratch[wLarge++] = instances[i];
                }
            }
            std::memcpy(instDst, scratch, static_cast<size_t>(nTotal) * sizeof(GpuEntityPartInstance));
        }

        // 3. Populate a disjoint per-pass descriptor block so earlier passes keep their lightmap SRV.
        // Cache CPU handle per (slot, passIdx) to skip redundant CopyDescriptorsSimple.
        UINT base = frameDescBase(slot, passIdx);
        const uint64_t lightmapKey = (lightmapView && lightmapView->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(lightmapView->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedLightmapCpu[slot][passIdx] != lightmapKey) {
            if (lightmapKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescLightmap), lightmapView->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescLightmap));
            }
            gState.cachedLightmapCpu[slot][passIdx] = lightmapKey;
        }

        // 4. Transition arenas once to combined read states (batched; zero barriers between nPull and nLarge).
        {
            D3D12_RESOURCE_BARRIER arenaBarriers[2] = {};
            UINT abCount = 0;
            if (gState.vertexArena && gState.vertexState != kVertexArenaReadState) {
                arenaBarriers[abCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                arenaBarriers[abCount].Transition.pResource = gState.vertexArena.Get();
                arenaBarriers[abCount].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
                arenaBarriers[abCount].Transition.StateBefore = gState.vertexState;
                arenaBarriers[abCount].Transition.StateAfter = kVertexArenaReadState;
                gState.vertexState = kVertexArenaReadState;
                ++abCount;
            }
            if (gState.indexArena && gState.indexState != kIndexArenaReadState) {
                arenaBarriers[abCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                arenaBarriers[abCount].Transition.pResource = gState.indexArena.Get();
                arenaBarriers[abCount].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
                arenaBarriers[abCount].Transition.StateBefore = gState.indexState;
                arenaBarriers[abCount].Transition.StateAfter = kIndexArenaReadState;
                gState.indexState = kIndexArenaReadState;
                ++abCount;
            }
            if (abCount > 0) {
                list->ResourceBarrier(abCount, arenaBarriers);
            }
        }

        // 5. Build ExecuteIndirect args sequentially if any large parts exist.
        if (nLarge > 0) {
            int cmdRemaining = gState.maxInstances - gState.indirectArgCursor[slot];
            if (cmdRemaining < nLarge) {
                nLarge = std::max(0, cmdRemaining);
            }
            if (nLarge > 0) {
                int cmdBase = gState.indirectArgCursor[slot];
                gState.indirectArgCursor[slot] += nLarge;
                indirectByteOffset = static_cast<uint64_t>(cmdBase) * sizeof(GpuEntityDrawCmd);

                GpuEntityDrawCmd* cmdDst = gState.indirectArgPtr[slot] + cmdBase;
                int largeLocalStart = nSmall + nMed0 + nMed1 + nMed2;
                const GpuEntityPartInstance* srcLarge = isHomogeneous
                    ? instances + largeLocalStart
                    : gState.scratchInstances.data() + largeLocalStart;
                for (int i = 0; i < nLarge; ++i) {
                    const GpuEntityPartInstance& inst = srcLarge[i];
                    GpuEntityDrawCmd& cmd = cmdDst[i];
                    cmd.instanceIdx = static_cast<uint32_t>(instBase + largeLocalStart + i);
                    cmd.draw.IndexCountPerInstance = inst.indexCount;
                    cmd.draw.InstanceCount = 1u;
                    cmd.draw.StartIndexLocation = inst.baseIndex;
                    cmd.draw.BaseVertexLocation = inst.baseVertex;
                    cmd.draw.StartInstanceLocation = 0u;
                }
            }
        }

        // Snapshot COM pointers & GPU handles before releasing mutex.
        int revZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;
        int depthIdx = hasDepth ? 1 : 0;
        rootSig = gState.rootSig.Get();
        useUnivRootSig = gState.useUnivRootSig;
        cmdSig = gState.cmdSig.Get();
        pullPso = gState.entityPullPso[passMode][depthIdx][revZ].Get();
        iaPso = gState.entityPso[passMode][depthIdx][revZ].Get();
        vertexArena = gState.vertexArena.Get();
        indexArena = gState.indexArena.Get();
        indirectRing = gState.indirectArgRing[slot].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuEntityFrameUniforms);
        vbAddr = vertexArena->GetGPUVirtualAddress();
        ibAddr = indexArena->GetGPUVirtualAddress();
        vbSize = static_cast<UINT>(static_cast<uint64_t>(gState.maxArenaVertices) * sizeof(GpuEntityVertex));
        ibSize = static_cast<UINT>(static_cast<uint64_t>(gState.maxArenaIndices) * sizeof(uint32_t));
        frameDescGpu = descGpu(base);
        bindlessDescGpu = descGpu(0);
    }

    // 6. Lock-free command recording.
    if (!ensureEntitiesHeapBound(ctx)) return;

    list->SetGraphicsRootSignature(rootSig);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, width, height };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    const UINT constRootIdx = useUnivRootSig ? 0u : 1u;
    if (useUnivRootSig) {
        list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(4, bindlessDescGpu);
    } else {
        list->SetGraphicsRootConstantBufferView(0, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(3, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(4, bindlessDescGpu);
    }

    // Fast path: 1 DrawInstanced vertex-pulling call per sub-bucket (zero ExecuteIndirect!)
    if (nSmall > 0 || nMed0 > 0 || nMed1 > 0 || nMed2 > 0) {
        list->SetPipelineState(pullPso);
        UINT curBase = static_cast<UINT>(instBase);

        if (nSmall > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, curBase, 0);
            list->DrawInstanced(maxSmallIdx, static_cast<UINT>(nSmall), 0, 0);
            curBase += static_cast<UINT>(nSmall);
        }
        if (nMed0 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, curBase, 0);
            list->DrawInstanced(maxMed0Idx, static_cast<UINT>(nMed0), 0, 0);
            curBase += static_cast<UINT>(nMed0);
        }
        if (nMed1 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, curBase, 0);
            list->DrawInstanced(maxMed1Idx, static_cast<UINT>(nMed1), 0, 0);
            curBase += static_cast<UINT>(nMed1);
        }
        if (nMed2 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, curBase, 0);
            list->DrawInstanced(maxMed2Idx, static_cast<UINT>(nMed2), 0, 0);
        }
    }

    // Fallback path: ExecuteIndirect ONLY for rare multi-cube parts (indexCount > kPullMaxIndices)
    if (nLarge > 0) {
        list->SetPipelineState(iaPso);

        D3D12_VERTEX_BUFFER_VIEW vbv{};
        vbv.BufferLocation = vbAddr;
        vbv.SizeInBytes = vbSize;
        vbv.StrideInBytes = sizeof(GpuEntityVertex);
        list->IASetVertexBuffers(0, 1, &vbv);

        D3D12_INDEX_BUFFER_VIEW ibv{};
        ibv.BufferLocation = ibAddr;
        ibv.SizeInBytes = ibSize;
        ibv.Format = DXGI_FORMAT_R32_UINT;
        list->IASetIndexBuffer(&ibv);

        list->ExecuteIndirect(cmdSig, static_cast<UINT>(nLarge),
            indirectRing, indirectByteOffset, nullptr, 0);
    }

    // Targeted invalidation: shared drawHeap, OM targets, and unused VB slots stay intact.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->topologyCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    for (int i = 0; i < 16; ++i) {
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    if (width > 0 && height > 0) {
        ctx->viewportCacheValid = false;
        ctx->scissorCacheValid = false;
    }
    if (nLarge > 0) {
        ctx->vbCacheValid[0] = false;
        ctx->ibCacheValid = false;
    }
}

void renderShadows(CommandContext* ctx,
                   const GpuShadowInstance* shadows, int shadowCount,
                   Dx12Object* shadowTexView, bool hasDepth, bool /*flipY*/,
                   int width, int height) {
    if (!ctx || !ctx->commandList || !shadows || shadowCount <= 0) return;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    bool useUnivRootSig = false;
    ID3D12PipelineState* shadowPso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS shadowIbAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE frameDescGpu{};
    int shadowBase = 0;
    int count = 0;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return;
        ID3D12Device* dev = dc.device.Get();

        syncCommandListGeneration(ctx);
        ensureBootstrapUploadsLocked(ctx);

        UINT slot = ctx->currentListSlot % kFrameSlots;
        markSlotUsed(slot);

        UINT passIdx = gState.frameDescCursor[slot];
        if (passIdx >= kMaxFramePasses) {
            setErr("gpu_entities frame descriptor passes exhausted for frame slot (shadows)");
            return;
        }
        gState.frameDescCursor[slot] = passIdx + 1;

        int remaining = gState.maxShadows - gState.shadowInstanceCursor[slot];
        if (remaining <= 0) {
            setErr("shadowInstanceRing exhausted for frame slot");
            return;
        }
        count = std::min(shadowCount, remaining);
        shadowBase = gState.shadowInstanceCursor[slot];
        gState.shadowInstanceCursor[slot] += count;

        // 1. Single sequential memcpy into active mapped UPLOAD shadow ring slot
        std::memcpy(gState.shadowInstancePtr[slot] + shadowBase, shadows,
            static_cast<size_t>(count) * sizeof(GpuShadowInstance));

        if (shadowTexView && shadowTexView->sourceTexture) {
            transitionTextureTo(ctx, shadowTexView->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }

        transitionRes(list, gState.shadowIndexBuf.Get(), gState.shadowIdxState,
            D3D12_RESOURCE_STATE_INDEX_BUFFER);

        UINT base = frameDescBase(slot, passIdx);
        const uint64_t shadowTexKey = (shadowTexView && shadowTexView->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(shadowTexView->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedShadowTexCpu[slot][passIdx] != shadowTexKey) {
            if (shadowTexKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescShadowTex), shadowTexView->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescShadowTex));
            }
            gState.cachedShadowTexCpu[slot][passIdx] = shadowTexKey;
        }

        int revZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;
        rootSig = gState.rootSig.Get();
        useUnivRootSig = gState.useUnivRootSig;
        shadowPso = gState.shadowPso[hasDepth ? 1 : 0][revZ].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuEntityFrameUniforms);
        shadowIbAddr = gState.shadowIndexBuf->GetGPUVirtualAddress();
        frameDescGpu = descGpu(base);
    }

    // 2. Lock-free command recording.
    if (!ensureEntitiesHeapBound(ctx)) return;

    list->SetGraphicsRootSignature(rootSig);
    list->SetPipelineState(shadowPso);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, width, height };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    D3D12_INDEX_BUFFER_VIEW ibv{};
    ibv.BufferLocation = shadowIbAddr;
    ibv.SizeInBytes = static_cast<UINT>(kShadowQuadIndexCount * sizeof(uint32_t));
    ibv.Format = DXGI_FORMAT_R32_UINT;
    list->IASetIndexBuffer(&ibv);

    if (useUnivRootSig) {
        list->SetGraphicsRoot32BitConstant(0, static_cast<UINT>(shadowBase), 0);
        list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
    } else {
        list->SetGraphicsRootConstantBufferView(0, frameCbvAddr);
        list->SetGraphicsRoot32BitConstant(1, static_cast<UINT>(shadowBase), 0);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(3, frameDescGpu);
    }

    list->DrawIndexedInstanced(kShadowQuadIndexCount, static_cast<UINT>(count), 0, 0, 0);

    // Targeted invalidation: shared drawHeap, OM targets, and VB slots stay intact.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->topologyCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    ctx->ibCacheValid = false;
    for (int i = 0; i < 16; ++i) {
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    if (width > 0 && height > 0) {
        ctx->viewportCacheValid = false;
        ctx->scissorCacheValid = false;
    }
}

int getActiveSkinCount() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.activeSkinCount;
}

int getArenaUsedVertices() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.usedVertices;
}

const std::string& getLastError() {
    return gState.lastError;
}

namespace {
struct TranslucentSortKey {
    float distSq;
    int idx;
};
}  // namespace

bool sortTranslucentBackToFront(const uint8_t* src, size_t srcByteCap,
                                uint8_t* dst, size_t dstByteCap,
                                int count,
                                bool* outAlreadySorted) {
    if (outAlreadySorted) *outAlreadySorted = false;
    if (count < 0 || !src || !dst) return false;

    constexpr size_t kRecordBytes = sizeof(GpuEntityPartInstance);
    static_assert(kRecordBytes == 96, "GpuEntityPartInstance must be 96 bytes");
    static_assert(offsetof(GpuEntityPartInstance, m03) == 12, "m03 offset must be 12");
    static_assert(offsetof(GpuEntityPartInstance, m13) == 28, "m13 offset must be 28");
    static_assert(offsetof(GpuEntityPartInstance, m23) == 44, "m23 offset must be 44");

    if (static_cast<size_t>(count) > std::numeric_limits<size_t>::max() / kRecordBytes) {
        return false;
    }
    const size_t totalBytes = static_cast<size_t>(count) * kRecordBytes;
    if (srcByteCap < totalBytes || dstByteCap < totalBytes) return false;

    if (count <= 1) {
        if (outAlreadySorted) {
            *outAlreadySorted = true;
        } else if (count == 1 && src != dst) {
            std::memcpy(dst, src, kRecordBytes);
        }
        return true;
    }

    thread_local std::vector<TranslucentSortKey> tlsKeys;
    thread_local std::vector<uint8_t> tlsScratch;

    tlsKeys.resize(static_cast<size_t>(count));
    bool alreadySorted = true;
    float prev = std::numeric_limits<float>::infinity();
    for (int i = 0; i < count; ++i) {
        const uint8_t* rec = src + static_cast<size_t>(i) * kRecordBytes;
        float m03 = 0.0f, m13 = 0.0f, m23 = 0.0f;
        std::memcpy(&m03, rec + 12, sizeof(float));
        std::memcpy(&m13, rec + 28, sizeof(float));
        std::memcpy(&m23, rec + 44, sizeof(float));
        float d = m03 * m03 + m13 * m13 + m23 * m23;
        if (d != d) d = 0.0f;
        tlsKeys[static_cast<size_t>(i)] = { d, i };
        if (d > prev) {
            alreadySorted = false;
        }
        prev = d;
    }

    if (alreadySorted) {
        if (outAlreadySorted) {
            *outAlreadySorted = true;
        } else if (src != dst) {
            std::memmove(dst, src, totalBytes);
        }
        return true;
    }

    std::stable_sort(tlsKeys.begin(), tlsKeys.end(),
        [](const TranslucentSortKey& a, const TranslucentSortKey& b) {
            return a.distSq > b.distSq;
        });

    const bool overlaps = (src < dst + totalBytes) && (dst < src + totalBytes);
    uint8_t* writeBase = dst;
    if (overlaps) {
        tlsScratch.resize(totalBytes);
        writeBase = tlsScratch.data();
    }

    for (int outIdx = 0; outIdx < count; ++outIdx) {
        const int srcIdx = tlsKeys[static_cast<size_t>(outIdx)].idx;
        std::memcpy(writeBase + static_cast<size_t>(outIdx) * kRecordBytes,
                    src + static_cast<size_t>(srcIdx) * kRecordBytes,
                    kRecordBytes);
    }

    if (overlaps) {
        std::memcpy(dst, tlsScratch.data(), totalBytes);
    }
    return true;
}

}  // namespace dx12mc::gpu_entities
