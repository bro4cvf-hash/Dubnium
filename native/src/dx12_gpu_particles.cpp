// GPU-instanced D3D12 particle engine implementation for DirectXmod (MC 26.2).

#include "dx12_gpu_particles.h"

#include "dx12_device.h"
#include "dx12_gpu_terrain.h"
#include "dx12_pending_ranges.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <d3dcompiler.h>
#include <wrl/client.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>

namespace dx12mc::gpu_particles {

using Microsoft::WRL::ComPtr;

namespace {

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------

static constexpr UINT kFrameSlots = 4;
static constexpr UINT kMaxBatchesPerFrame = 16;
static constexpr UINT kDescStride = 4;  // t0=instances, t1=atlas, t2=lightmap, slot3=spare
static constexpr UINT kTotalDescCount = kFrameSlots * kMaxBatchesPerFrame * kDescStride;  // 192
static constexpr UINT kMaxFrameCbvSlots = 64;

static constexpr UINT kDescInstances = 0;  // t0
static constexpr UINT kDescAtlas     = 1;  // t1
static constexpr UINT kDescLightmap  = 2;  // t2
static constexpr UINT kDescHiZ       = 3;  // spare slot reused for cs_5_1 Hi-Z SRV (t1)

static constexpr uint32_t kMinParticlesForGpuCull = 4096;
static constexpr UINT64 kIndirectArgsStride = 256;  // 256B-aligned D3D12_DRAW_ARGUMENTS slot per batch

// ---------------------------------------------------------------------------
// HLSL Shaders (vs_5_1 / ps_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

static const char* kParticleShaderSrc = R"(
struct GpuParticleInstance {
    float x, y, z, size;
    float u0, v0, u1, v1;
    uint qxy;
    uint qzw;
    uint color;
    uint light;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float alphaCutoff;
    uint flags;
    uint2 _pad;
};

StructuredBuffer<GpuParticleInstance> gParticles : register(t0);
Texture2D gAtlas : register(t1);
Texture2D gLightmap : register(t2);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);

static const uint kFrameFlipY  = 1u;
static const uint kFrameCutout = 4u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float2 lmUv  : TEXCOORD1;
    float4 color : COLOR0;
};

float4 unpackArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

float4 unpackSnorm16Quat(uint qxy, uint qzw) {
    int qx = (int)(qxy << 16) >> 16;
    int qy = (int)qxy >> 16;
    int qz = (int)(qzw << 16) >> 16;
    int qw = (int)qzw >> 16;
    float4 q = float4(
        max(-1.0, (float)qx * (1.0 / 32767.0)),
        max(-1.0, (float)qy * (1.0 / 32767.0)),
        max(-1.0, (float)qz * (1.0 / 32767.0)),
        max(-1.0, (float)qw * (1.0 / 32767.0))
    );
    float lenSq = dot(q, q);
    if (lenSq < 1e-6) {
        return float4(0.0, 0.0, 0.0, 1.0);
    }
    return q * rsqrt(lenSq);
}

float3 rotateByQuat(float3 v, float4 q) {
    float3 t = 2.0 * cross(q.xyz, v);
    return v + q.w * t + cross(q.xyz, t);
}

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    static const float2 kCorners[6] = {
        float2(-1.0, -1.0),
        float2( 1.0, -1.0),
        float2( 1.0,  1.0),
        float2(-1.0, -1.0),
        float2( 1.0,  1.0),
        float2(-1.0,  1.0)
    };
    static const float2 kUvLerp[6] = {
        float2(0.0, 1.0),
        float2(1.0, 1.0),
        float2(1.0, 0.0),
        float2(0.0, 1.0),
        float2(1.0, 0.0),
        float2(0.0, 0.0)
    };

    GpuParticleInstance p = gParticles[iid];
    float2 corner = kCorners[vid] * p.size;
    float4 q = unpackSnorm16Quat(p.qxy, p.qzw);
    float3 localPos = rotateByQuat(float3(corner, 0.0), q);
    float3 relPos = localPos + float3(p.x, p.y, p.z);

    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if ((flags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float2 lm = float2((float)(p.light & 0xFFu), (float)((p.light >> 8) & 0xFFu));

    VSOut o;
    o.pos = clipPos;
    o.uv = lerp(float2(p.u0, p.v0), float2(p.u1, p.v1), kUvLerp[vid]);
    o.lmUv = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.color = unpackArgb8(p.color);
    return o;
}

float4 PSMainOpaque(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    if (col.a < alphaCutoff) {
        discard;
    }
    float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
    col.rgb *= lm;
    return col;
}

float4 PSMainTranslucent(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
    col.rgb *= lm;
    return col;
}
)";

// ---------------------------------------------------------------------------
// HLSL Compute Shader: Conservative Hi-Z Occlusion Cull (cs_5_1)
// ---------------------------------------------------------------------------

static const char* kParticleCullCsSrc = R"(
struct GpuParticleInstance {
    float x, y, z, size;
    float u0, v0, u1, v1;
    uint qxy;
    uint qzw;
    uint color;
    uint light;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float alphaCutoff;
    uint flags;
    uint2 _pad;
};

cbuffer CullParams : register(b1) {
    uint particleCount;
    uint hizWidth;
    uint hizHeight;
    uint hizMipCount;
    uint hizReverseZ;
    uint3 _cullPad;
};

StructuredBuffer<GpuParticleInstance> gInParticles : register(t0);
Texture2D<float> gHiZ : register(t1);
RWStructuredBuffer<GpuParticleInstance> gOutParticles : register(u0);
RWByteAddressBuffer gDrawArgs : register(u1);  // D3D12_DRAW_ARGUMENTS: {6, aliveCount, 0, 0}

static const uint kFrameFlipY = 1u;

bool isParticleOccludedHiZ(float3 center, float size) {
    if (hizMipCount == 0u || hizWidth <= 1u || hizHeight <= 1u) {
        return false;
    }

    // Conservative bounding cube radius around camera-relative center to cover rotated quads.
    float radius = max(abs(size), 0.25) * 1.5;
    float3 bMin = center - radius;
    float3 bMax = center + radius;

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
    float minZ = 1.0;  // forward-Z: nearest corner has smallest Z
    float maxZ = 0.0;  // reverse-Z: nearest corner has largest Z

    [unroll]
    for (uint i = 0; i < 8; ++i) {
        float4 clip = mul(float4(corners[i], 1.0), viewProj);
        if (clip.w <= 0.01) {
            return false;  // crosses near plane -> conservatively visible
        }
        float invW = 1.0 / clip.w;
        float ndcX = clip.x * invW;
        float ndcY = clip.y * invW;
        float ndcZ = clip.z * invW;
        if (ndcZ < 0.0 || ndcZ > 1.0) {
            return false;  // outside depth range -> stay conservative
        }
        minX = min(minX, ndcX);
        maxX = max(maxX, ndcX);
        minY = min(minY, ndcY);
        maxY = max(maxY, ndcY);
        minZ = min(minZ, ndcZ);
        maxZ = max(maxZ, ndcZ);
    }

    // Keep particles crossing the screen edge conservatively visible.
    if (minX < -1.0 || maxX > 1.0 || minY < -1.0 || maxY > 1.0) {
        return false;
    }

    float u0 = minX * 0.5 + 0.5;
    float u1 = maxX * 0.5 + 0.5;
    float v0, v1;
    if ((flags & kFrameFlipY) != 0u) {
        v0 = minY * 0.5 + 0.5;
        v1 = maxY * 0.5 + 0.5;
    } else {
        v0 = 0.5 - maxY * 0.5;
        v1 = 0.5 - minY * 0.5;
    }

    float fW = (float)hizWidth;
    float fH = (float)hizHeight;
    float pxW = max((u1 - u0) * fW, 1.0);
    float pxH = max((v1 - v0) * fH, 1.0);
    int mip = clamp((int)ceil(log2(max(pxW, pxH))), 0, (int)hizMipCount - 1);

    int mw = max(1, (int)hizWidth >> mip);
    int mh = max(1, (int)hizHeight >> mip);
    int x0 = clamp((int)floor(u0 * (float)mw), 0, mw - 1);
    int x1 = clamp((int)floor(u1 * (float)mw), 0, mw - 1);
    int y0 = clamp((int)floor(v0 * (float)mh), 0, mh - 1);
    int y1 = clamp((int)floor(v1 * (float)mh), 0, mh - 1);

    float d00 = gHiZ.Load(int3(x0, y0, mip));
    float d10 = gHiZ.Load(int3(x1, y0, mip));
    float d01 = gHiZ.Load(int3(x0, y1, mip));
    float d11 = gHiZ.Load(int3(x1, y1, mip));

    if (hizReverseZ != 0u) {
        float hizMin = min(min(d00, d10), min(d01, d11));
        return maxZ < (hizMin - 1e-4);
    }
    float hizMax = max(max(d00, d10), max(d01, d11));
    return minZ > (hizMax + 1e-4);
}

[numthreads(64, 1, 1)]
void CSMain(uint3 dtid : SV_DispatchThreadID) {
    uint idx = dtid.x;
    if (idx >= particleCount) {
        return;
    }

    GpuParticleInstance p = gInParticles[idx];
    if (isParticleOccludedHiZ(float3(p.x, p.y, p.z), p.size)) {
        return;
    }

    uint dstIdx = 0;
    gDrawArgs.InterlockedAdd(4, 1, dstIdx);  // offset 4 = D3D12_DRAW_ARGUMENTS::InstanceCount
    gOutParticles[dstIdx] = p;
}
)";

// ---------------------------------------------------------------------------
// Internal State
// ---------------------------------------------------------------------------

struct State {
    std::mutex mutex;
    bool ready = false;
    std::string lastError;

    uint32_t maxParticlesPerFrame = kDefaultMaxParticlesPerFrame;
    UINT frameSlot = 0;

    UINT batchCursor[kFrameSlots] = {};
    uint32_t instanceCursor[kFrameSlots] = {};
    UINT frameCbvCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    uint32_t lastFrameFlags = 0;
    bool hasFrameUniforms = false;

    ComPtr<ID3D12RootSignature> rootSig;
    bool useUnivRootSig = false;
    bool useBindlessHeap = false;
    bool useSharedWhiteTex = false;
    // [translucent: 0=opaqueCutout, 1=translucent][hasDepth: 0,1][revZ: 0,1]
    ComPtr<ID3D12PipelineState> psos[2][2][2];

    // Optional GPU Hi-Z occlusion culling pipeline (cs_5_1) & indirect draw resources
    bool cullEnvDisabled = false;
    uint32_t gpuCullMinParticles = kMinParticlesForGpuCull;
    bool cullReady = false;
    ID3D12Resource* cachedHiZTex[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedHiZMipCount[kFrameSlots][kMaxBatchesPerFrame] = {};
    // 0 = uninitialized, 1 = white fallback SRV, otherwise source cpuHandle.ptr.
    uint64_t cachedAtlasCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint64_t cachedLightmapCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    PendingRanges pendingIndirectRanges[kFrameSlots];
    ComPtr<ID3D12RootSignature> cullRootSig;
    ComPtr<ID3D12PipelineState> cullPso;
    ComPtr<ID3D12CommandSignature> cullCmdSig;
    ComPtr<ID3D12Resource> zeroArgsBuf;  // 16B UPLOAD: {6, 0, 0, 0}
    ComPtr<ID3D12Resource> culledInstanceBuf[kFrameSlots];
    D3D12_RESOURCE_STATES culledBufState[kFrameSlots] = {};
    ComPtr<ID3D12Resource> indirectArgsBuf[kFrameSlots];
    D3D12_RESOURCE_STATES indirectArgsState[kFrameSlots] = {};
    std::atomic<uint64_t> lastCullDispatchCount{ 0 };

    ComPtr<ID3D12Resource> instanceBuf[kFrameSlots];
    GpuParticleInstance* instancePtr[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};

    // 1x1 white fallback Texture2D for null atlas/lightmap handles
    ComPtr<ID3D12Resource> whiteTex;
    ComPtr<ID3D12Resource> whiteUploadBuf;
    D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrvDesc{};
    bool whiteTexUploaded = false;
    D3D12_RESOURCE_STATES whiteTexState = D3D12_RESOURCE_STATE_COMMON;
};

State gState;

void setErr(const std::string& msg) {
    gState.lastError = msg;
}

ComPtr<ID3D12Resource> createUploadBuffer(ID3D12Device* dev, UINT64 byteSize) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = D3D12_HEAP_TYPE_UPLOAD;

    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = byteSize;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;

    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_GENERIC_READ, nullptr, IID_PPV_ARGS(&res)))) {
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

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
        h.ptr += static_cast<SIZE_T>(scene::kBindlessParticlesBase + index) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-particles] descCpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
        h.ptr += static_cast<UINT64>(scene::kBindlessParticlesBase + index) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-particles] descGpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_CPU_DESCRIPTOR_HANDLE cullDescCpu(UINT index) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
    h.ptr += static_cast<SIZE_T>(scene::kBindlessParticlesCullBase + index) * scene::getSrvDescSize();
    return h;
}

D3D12_GPU_DESCRIPTOR_HANDLE cullDescGpu(UINT index) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
    h.ptr += static_cast<UINT64>(scene::kBindlessParticlesCullBase + index) * scene::getSrvDescSize();
    return h;
}

UINT batchDescBase(UINT slot, UINT batchIdx) {
    return ((slot % kFrameSlots) * kMaxBatchesPerFrame + (batchIdx % kMaxBatchesPerFrame)) * kDescStride;
}

void ensureWhiteTexUploadedLocked(CommandContext* ctx) {
    if (gState.whiteTexUploaded || !ctx || !ctx->commandList) {
        return;
    }
    if (gState.useSharedWhiteTex) {
        scene::ensureWhiteTexUploaded(ctx->commandList);
        gState.whiteTexUploaded = true;
        return;
    }
    if (!gState.whiteTex || !gState.whiteUploadBuf) {
        return;
    }
    ID3D12GraphicsCommandList* list = ctx->commandList;

    if (gState.whiteTexState != D3D12_RESOURCE_STATE_COPY_DEST) {
        D3D12_RESOURCE_BARRIER b{};
        b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        b.Transition.pResource = gState.whiteTex.Get();
        b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        b.Transition.StateBefore = gState.whiteTexState;
        b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_DEST;
        list->ResourceBarrier(1, &b);
        gState.whiteTexState = D3D12_RESOURCE_STATE_COPY_DEST;
    }

    D3D12_TEXTURE_COPY_LOCATION dst{};
    dst.pResource = gState.whiteTex.Get();
    dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    dst.SubresourceIndex = 0;

    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = gState.whiteUploadBuf.Get();
    src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
    src.PlacedFootprint.Offset = 0;
    src.PlacedFootprint.Footprint.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    src.PlacedFootprint.Footprint.Width = 1;
    src.PlacedFootprint.Footprint.Height = 1;
    src.PlacedFootprint.Footprint.Depth = 1;
    src.PlacedFootprint.Footprint.RowPitch = D3D12_TEXTURE_DATA_PITCH_ALIGNMENT;

    list->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);

    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = gState.whiteTex.Get();
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_DEST;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    list->ResourceBarrier(1, &b);
    gState.whiteTexState = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    gState.whiteTexUploaded = true;
}

bool createRootSignatureLocked(ID3D12Device* dev) {
    if (gState.useUnivRootSig) {
        ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
        if (!sRootSig) {
            setErr("dx12_scene universal root signature unavailable for gpu_particles");
            return false;
        }
        gState.rootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
        return true;
    }
    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = 3;  // t0=instances, t1=atlas, t2=lightmap
    srvRange.BaseShaderRegister = 0;
    srvRange.RegisterSpace = 0;
    srvRange.OffsetInDescriptorsFromTableStart = 0;

    D3D12_ROOT_PARAMETER params[2] = {};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params[0].Descriptor.ShaderRegister = 0;
    params[0].Descriptor.RegisterSpace = 0;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[1].DescriptorTable.NumDescriptorRanges = 1;
    params[1].DescriptorTable.pDescriptorRanges = &srvRange;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    D3D12_STATIC_SAMPLER_DESC samplers[2] = {};
    // s0: point + clamp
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

    // s1: linear + clamp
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

    D3D12_ROOT_SIGNATURE_DESC rsd{};
    rsd.NumParameters = 2;
    rsd.pParameters = params;
    rsd.NumStaticSamplers = 2;
    rsd.pStaticSamplers = samplers;
    rsd.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;

    ComPtr<ID3DBlob> sigBlob;
    ComPtr<ID3DBlob> errBlob;
    HRESULT hr = D3D12SerializeRootSignature(&rsd, D3D_ROOT_SIGNATURE_VERSION_1, &sigBlob, &errBlob);
    if (FAILED(hr)) {
        std::string msg = "D3D12SerializeRootSignature failed: ";
        if (errBlob && errBlob->GetBufferPointer()) {
            msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        setErr(msg);
        return false;
    }

    hr = dev->CreateRootSignature(0, sigBlob->GetBufferPointer(), sigBlob->GetBufferSize(),
        IID_PPV_ARGS(&gState.rootSig));
    if (FAILED(hr)) {
        setErr("CreateRootSignature failed");
        return false;
    }
    return true;
}

bool createPsosLocked(ID3D12Device* dev) {
    ComPtr<ID3DBlob> vs = compileShader(kParticleShaderSrc, "VSMain", "vs_5_1", "gpu_particles_vs");
    if (!vs) return false;
    ComPtr<ID3DBlob> psOpaque = compileShader(kParticleShaderSrc, "PSMainOpaque", "ps_5_1", "gpu_particles_ps_opaque");
    if (!psOpaque) return false;
    ComPtr<ID3DBlob> psTrans = compileShader(kParticleShaderSrc, "PSMainTranslucent", "ps_5_1", "gpu_particles_ps_trans");
    if (!psTrans) return false;

    for (int t = 0; t < 2; ++t) {
        const bool translucent = (t == 1);
        ID3DBlob* ps = translucent ? psTrans.Get() : psOpaque.Get();

        for (int hd = 0; hd < 2; ++hd) {
            const bool hasDepth = (hd == 1);
            for (int rz = 0; rz < 2; ++rz) {
                const bool revZ = (rz == 1);

                D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                gpsd.pRootSignature = gState.rootSig.Get();
                gpsd.VS = { vs->GetBufferPointer(), vs->GetBufferSize() };
                gpsd.PS = { ps->GetBufferPointer(), ps->GetBufferSize() };

                gpsd.SampleMask = UINT_MAX;
                gpsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
                gpsd.NumRenderTargets = 1;
                gpsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
                gpsd.SampleDesc.Count = 1;

                gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
                gpsd.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
                gpsd.RasterizerState.DepthClipEnable = TRUE;

                D3D12_RENDER_TARGET_BLEND_DESC& rt0 = gpsd.BlendState.RenderTarget[0];
                rt0.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
                if (translucent) {
                    rt0.BlendEnable = TRUE;
                    rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                    rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOp = D3D12_BLEND_OP_ADD;
                    rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
                    rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                } else {
                    rt0.BlendEnable = FALSE;
                }

                if (hasDepth) {
                    gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                    gpsd.DepthStencilState.DepthEnable = TRUE;
                    gpsd.DepthStencilState.DepthWriteMask = translucent
                        ? D3D12_DEPTH_WRITE_MASK_ZERO
                        : D3D12_DEPTH_WRITE_MASK_ALL;
                    gpsd.DepthStencilState.DepthFunc = revZ
                        ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                        : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                } else {
                    gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                    gpsd.DepthStencilState.DepthEnable = FALSE;
                    gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                }

                static const char kPartRsId[] = "gpu_particles_v3";
                const uint32_t partVariant = static_cast<uint32_t>((t << 2) | (hd << 1) | rz);
                const psocache::Key128 partKey = psocache::computeGraphicsPsoKey(
                    gpsd, kPartRsId, sizeof(kPartRsId) - 1, partVariant);
                HRESULT hr = psocache::getOrCreateGraphicsPso(
                    dev, partKey, gpsd, IID_PPV_ARGS(&gState.psos[t][hd][rz]));
                if (FAILED(hr)) {
                    setErr("CreateGraphicsPipelineState failed for gpu_particles");
                    return false;
                }
            }
        }
    }
    return true;
}

ComPtr<ID3D12Resource> createDefaultUavBuffer(ID3D12Device* dev, UINT64 byteSize) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = D3D12_HEAP_TYPE_DEFAULT;

    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = byteSize;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;

    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&res)))) {
        return nullptr;
    }
    return res;
}

bool createCullPipelineLocked(ID3D12Device* dev) {
    gState.cullReady = false;
    if (gState.cullEnvDisabled) {
        return false;
    }

    if (gState.useUnivRootSig) {
        ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
        if (!sRootSig) {
            return false;
        }
        gState.cullRootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
    } else {
        // Root signature:
        //   [0] Root CBV (b0)       : FrameCB (viewProj, flags)
        //   [1] Root 32-bit (b1)    : CullParams (8 DWORDs)
        //   [2] Root SRV (t0)       : input GpuParticleInstance buffer slice
        //   [3] Root UAV (u0)       : compacted output GpuParticleInstance buffer slice
        //   [4] Root UAV (u1)       : D3D12_DRAW_ARGUMENTS ({6, aliveCount, 0, 0})
        //   [5] Desc Table SRV (t1) : gHiZ Texture2D<float>
        D3D12_DESCRIPTOR_RANGE hizRange{};
        hizRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        hizRange.NumDescriptors = 1;
        hizRange.BaseShaderRegister = 1;
        hizRange.RegisterSpace = 0;
        hizRange.OffsetInDescriptorsFromTableStart = 0;

        D3D12_ROOT_PARAMETER params[6] = {};
        params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
        params[0].Descriptor.ShaderRegister = 0;
        params[0].Descriptor.RegisterSpace = 0;
        params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        params[1].Constants.ShaderRegister = 1;
        params[1].Constants.RegisterSpace = 0;
        params[1].Constants.Num32BitValues = 8;
        params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_SRV;
        params[2].Descriptor.ShaderRegister = 0;
        params[2].Descriptor.RegisterSpace = 0;
        params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_UAV;
        params[3].Descriptor.ShaderRegister = 0;
        params[3].Descriptor.RegisterSpace = 0;
        params[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[4].ParameterType = D3D12_ROOT_PARAMETER_TYPE_UAV;
        params[4].Descriptor.ShaderRegister = 1;
        params[4].Descriptor.RegisterSpace = 0;
        params[4].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[5].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[5].DescriptorTable.NumDescriptorRanges = 1;
        params[5].DescriptorTable.pDescriptorRanges = &hizRange;
        params[5].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        D3D12_ROOT_SIGNATURE_DESC rsd{};
        rsd.NumParameters = 6;
        rsd.pParameters = params;
        rsd.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;

        ComPtr<ID3DBlob> sigBlob;
        ComPtr<ID3DBlob> errBlob;
        HRESULT hr = D3D12SerializeRootSignature(&rsd, D3D_ROOT_SIGNATURE_VERSION_1, &sigBlob, &errBlob);
        if (FAILED(hr)) {
            return false;
        }
        hr = dev->CreateRootSignature(0, sigBlob->GetBufferPointer(), sigBlob->GetBufferSize(),
            IID_PPV_ARGS(&gState.cullRootSig));
        if (FAILED(hr)) {
            return false;
        }
    }

    ComPtr<ID3DBlob> cs = compileShader(kParticleCullCsSrc, "CSMain", "cs_5_1", "gpu_particles_cull_cs");
    if (!cs) {
        gState.cullRootSig.Reset();
        return false;
    }

    D3D12_COMPUTE_PIPELINE_STATE_DESC cpsd{};
    cpsd.pRootSignature = gState.cullRootSig.Get();
    cpsd.CS = { cs->GetBufferPointer(), cs->GetBufferSize() };

    static const char kCullRsId[] = "gpu_particles_cull_v2";
    const psocache::Key128 cullKey = psocache::computeComputePsoKey(
        cpsd, kCullRsId, sizeof(kCullRsId) - 1, 0);
    HRESULT hr = psocache::getOrCreateComputePso(dev, cullKey, cpsd, IID_PPV_ARGS(&gState.cullPso));
    if (FAILED(hr)) {
        gState.cullRootSig.Reset();
        return false;
    }

    D3D12_INDIRECT_ARGUMENT_DESC argDesc{};
    argDesc.Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW;
    D3D12_COMMAND_SIGNATURE_DESC csd{};
    csd.ByteStride = sizeof(D3D12_DRAW_ARGUMENTS);
    csd.NumArgumentDescs = 1;
    csd.pArgumentDescs = &argDesc;
    hr = dev->CreateCommandSignature(&csd, nullptr, IID_PPV_ARGS(&gState.cullCmdSig));
    if (FAILED(hr)) {
        gState.cullPso.Reset();
        gState.cullRootSig.Reset();
        return false;
    }

    gState.zeroArgsBuf = createUploadBuffer(dev, sizeof(D3D12_DRAW_ARGUMENTS));
    if (!gState.zeroArgsBuf) {
        gState.cullCmdSig.Reset();
        gState.cullPso.Reset();
        gState.cullRootSig.Reset();
        return false;
    }
    void* mapped = nullptr;
    D3D12_RANGE zeroRange{ 0, 0 };
    if (SUCCEEDED(gState.zeroArgsBuf->Map(0, &zeroRange, &mapped)) && mapped) {
        D3D12_DRAW_ARGUMENTS initArgs{};
        initArgs.VertexCountPerInstance = 6;
        initArgs.InstanceCount = 0;
        initArgs.StartVertexLocation = 0;
        initArgs.StartInstanceLocation = 0;
        std::memcpy(mapped, &initArgs, sizeof(initArgs));
        gState.zeroArgsBuf->Unmap(0, nullptr);
    } else {
        gState.zeroArgsBuf.Reset();
        gState.cullCmdSig.Reset();
        gState.cullPso.Reset();
        gState.cullRootSig.Reset();
        return false;
    }

    const UINT64 instBytes = static_cast<UINT64>(gState.maxParticlesPerFrame) * sizeof(GpuParticleInstance);
    const UINT64 argsBytes = static_cast<UINT64>(kMaxBatchesPerFrame) * kIndirectArgsStride;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.culledInstanceBuf[s] = createDefaultUavBuffer(dev, instBytes);
        gState.indirectArgsBuf[s] = createDefaultUavBuffer(dev, argsBytes);
        gState.culledBufState[s] = D3D12_RESOURCE_STATE_COMMON;
        gState.indirectArgsState[s] = D3D12_RESOURCE_STATE_COMMON;
        if (!gState.culledInstanceBuf[s] || !gState.indirectArgsBuf[s]) {
            for (UINT j = 0; j < kFrameSlots; ++j) {
                gState.culledInstanceBuf[j].Reset();
                gState.indirectArgsBuf[j].Reset();
                gState.culledBufState[j] = D3D12_RESOURCE_STATE_COMMON;
                gState.indirectArgsState[j] = D3D12_RESOURCE_STATE_COMMON;
            }
            gState.zeroArgsBuf.Reset();
            gState.cullCmdSig.Reset();
            gState.cullPso.Reset();
            gState.cullRootSig.Reset();
            return false;
        }
    }

    gState.cullReady = true;
    return true;
}

void shutdownLocked() {
    gState.ready = false;
    gState.cullReady = false;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.instanceBuf[s] && gState.instancePtr[s]) {
            gState.instanceBuf[s]->Unmap(0, nullptr);
        }
        gState.instancePtr[s] = nullptr;
        gState.instanceBuf[s].Reset();

        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) {
            gState.frameUniformBuf[s]->Unmap(0, nullptr);
        }
        gState.frameUniformPtr[s] = nullptr;
        gState.frameUniformBuf[s].Reset();

        gState.culledInstanceBuf[s].Reset();
        gState.culledBufState[s] = D3D12_RESOURCE_STATE_COMMON;
        gState.indirectArgsBuf[s].Reset();
        gState.indirectArgsState[s] = D3D12_RESOURCE_STATE_COMMON;

        gState.batchCursor[s] = 0;
        gState.instanceCursor[s] = 0;
        gState.frameCbvCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0;
        gState.pendingIndirectRanges[s].clear();
        for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
            gState.cachedHiZTex[s][b] = nullptr;
            gState.cachedHiZMipCount[s][b] = 0;
            gState.cachedAtlasCpu[s][b] = 0;
            gState.cachedLightmapCpu[s][b] = 0;
        }
    }

    gState.gpuCullMinParticles = kMinParticlesForGpuCull;

    gState.zeroArgsBuf.Reset();
    gState.cullCmdSig.Reset();
    gState.cullPso.Reset();
    gState.cullRootSig.Reset();
    gState.lastCullDispatchCount.store(0, std::memory_order_relaxed);

    for (int t = 0; t < 2; ++t) {
        for (int hd = 0; hd < 2; ++hd) {
            for (int rz = 0; rz < 2; ++rz) {
                gState.psos[t][hd][rz].Reset();
            }
        }
    }

    gState.whiteUploadBuf.Reset();
    gState.whiteTex.Reset();
    gState.whiteTexUploaded = false;
    gState.whiteTexState = D3D12_RESOURCE_STATE_COMMON;

    gState.rootSig.Reset();
    gState.useUnivRootSig = false;
    gState.useBindlessHeap = false;
    gState.useSharedWhiteTex = false;
    gState.frameSlot = 0;
    gState.lastFrameFlags = 0;
    gState.hasFrameUniforms = false;
}

}  // namespace

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxParticlesPerFrame) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device is not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    gState.maxParticlesPerFrame = (maxParticlesPerFrame > 0)
        ? maxParticlesPerFrame
        : kDefaultMaxParticlesPerFrame;
    gState.lastError.clear();

    // 1. Prefer dx12_scene universal root signature, bindlessHeap, and shared whiteTex.
    scene::ensureSharedCore();
    gState.useUnivRootSig = scene::isSharedCoreReady() && (scene::getUniversalRootSignature() != nullptr);
    gState.useBindlessHeap = scene::isSharedCoreReady() && (scene::getBindlessHeap() != nullptr);
    gState.useSharedWhiteTex = scene::isSharedCoreReady() && (scene::getWhiteTex() != nullptr);
    if (!gState.useBindlessHeap) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-particles] dx12_scene bindlessHeap unavailable\n");
        }
        setErr("dx12_scene bindlessHeap unavailable for gpu_particles");
        return false;
    }

    // 2. Root signature & PSO matrix
    if (!createRootSignatureLocked(dev) || !createPsosLocked(dev)) {
        shutdownLocked();
        return false;
    }

    // 3. Per-frame UPLOAD buffers (instance ring + frame CBV ring)
    const UINT64 instBytes = static_cast<UINT64>(gState.maxParticlesPerFrame) * sizeof(GpuParticleInstance);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuParticleFrameUniforms);

    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.instanceBuf[s] = createUploadBuffer(dev, instBytes);
        if (!gState.instanceBuf[s]) {
            setErr("Failed to create gpu_particles instance upload buffer");
            shutdownLocked();
            return false;
        }
        void* mapped = nullptr;
        D3D12_RANGE readRange{ 0, 0 };
        if (FAILED(gState.instanceBuf[s]->Map(0, &readRange, &mapped)) || !mapped) {
            setErr("Failed to map gpu_particles instance upload buffer");
            shutdownLocked();
            return false;
        }
        gState.instancePtr[s] = static_cast<GpuParticleInstance*>(mapped);

        gState.frameUniformBuf[s] = createUploadBuffer(dev, cbvBytes);
        if (!gState.frameUniformBuf[s]) {
            setErr("Failed to create gpu_particles frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        void* cbvMapped = nullptr;
        if (FAILED(gState.frameUniformBuf[s]->Map(0, &readRange, &cbvMapped)) || !cbvMapped) {
            setErr("Failed to map gpu_particles frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        gState.frameUniformPtr[s] = static_cast<uint8_t*>(cbvMapped);
        std::memset(gState.frameUniformPtr[s], 0, static_cast<size_t>(cbvBytes));
    }

    // 4. 1x1 white fallback Texture2D (alias dx12_scene shared whiteTex when ready)
    if (gState.useSharedWhiteTex) {
        gState.whiteTex = scene::getWhiteTex();  // AddRef alias; dx12_scene retains ownership
        gState.whiteUploadBuf.Reset();
        gState.whiteTexUploaded = false;
    } else {
        D3D12_HEAP_PROPERTIES defaultHeap{};
        defaultHeap.Type = D3D12_HEAP_TYPE_DEFAULT;

        D3D12_RESOURCE_DESC texDesc{};
        texDesc.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        texDesc.Width = 1;
        texDesc.Height = 1;
        texDesc.DepthOrArraySize = 1;
        texDesc.MipLevels = 1;
        texDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        texDesc.SampleDesc.Count = 1;
        texDesc.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN;

        if (FAILED(dev->CreateCommittedResource(&defaultHeap, D3D12_HEAP_FLAG_NONE, &texDesc,
                D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&gState.whiteTex)))) {
            setErr("Failed to create gpu_particles white fallback texture");
            shutdownLocked();
            return false;
        }

        gState.whiteUploadBuf = createUploadBuffer(dev, D3D12_TEXTURE_DATA_PITCH_ALIGNMENT);
        if (!gState.whiteUploadBuf) {
            setErr("Failed to create gpu_particles white upload buffer");
            shutdownLocked();
            return false;
        }
        void* whiteMapped = nullptr;
        D3D12_RANGE zeroRange{ 0, 0 };
        if (SUCCEEDED(gState.whiteUploadBuf->Map(0, &zeroRange, &whiteMapped)) && whiteMapped) {
            uint32_t whitePixel = 0xFFFFFFFFu;
            std::memcpy(whiteMapped, &whitePixel, sizeof(whitePixel));
            gState.whiteUploadBuf->Unmap(0, nullptr);
        }
    }

    gState.whiteSrvDesc = {};
    gState.whiteSrvDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    gState.whiteSrvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    gState.whiteSrvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    gState.whiteSrvDesc.Texture2D.MipLevels = 1;

    // 5. Optional GPU Hi-Z occlusion culling pipeline (non-fatal if unavailable)
    const char* cullEnv = std::getenv("DX12_PARTICLE_GPU_CULL");
    gState.cullEnvDisabled = (cullEnv && cullEnv[0] == '0');
    gState.gpuCullMinParticles = kMinParticlesForGpuCull;
    if (const char* minEnv = std::getenv("DX12_PARTICLE_GPU_CULL_MIN")) {
        long parsed = std::strtol(minEnv, nullptr, 10);
        if (parsed > 0) {
            gState.gpuCullMinParticles = static_cast<uint32_t>(parsed);
        }
    }
    createCullPipelineLocked(dev);

    gState.ready = true;
    static bool sLoggedInit = false;
    if (!sLoggedInit) {
        sLoggedInit = true;
        std::fprintf(stderr,
            "[dx12-particles] initialized: univRootSig=%d bindlessHeap=%d sharedWhiteTex=%d base=%u cullBase=%u\n",
            gState.useUnivRootSig ? 1 : 0,
            gState.useBindlessHeap ? 1 : 0,
            gState.useSharedWhiteTex ? 1 : 0,
            scene::kBindlessParticlesBase,
            scene::kBindlessParticlesCullBase);
    }
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    shutdownLocked();
}

bool isReady() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.ready;
}

void beginFrame() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.frameSlot = (gState.frameSlot + 1) % kFrameSlots;
    UINT s = gState.frameSlot;
    gState.batchCursor[s] = 0;
    gState.instanceCursor[s] = 0;
    gState.frameCbvCursor[s] = 0;
    gState.activeFrameCbvSlot[s] = 0;
    gState.hasFrameUniforms = false;
    gState.pendingIndirectRanges[s].clear();
    gState.lastCullDispatchCount.store(0, std::memory_order_relaxed);
}

bool setFrameUniforms(CommandContext* /*ctx*/, const GpuParticleFrameUniforms& u) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    UINT slot = gState.frameSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameCbvCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_particles frame CBV ring exhausted");
        return false;
    }
    gState.frameCbvCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuParticleFrameUniforms);
    std::memcpy(dst, &u, sizeof(GpuParticleFrameUniforms));
    gState.lastFrameFlags = u.flags;
    gState.hasFrameUniforms = true;
    return true;
}

bool renderBatch(CommandContext* ctx,
                 const GpuParticleInstance* instances,
                 uint32_t count,
                 Dx12Object* atlasTex,
                 Dx12Object* lightmapTex,
                 bool translucent,
                 bool hasDepth,
                 bool /*flipY*/,
                 uint32_t width,
                 uint32_t height) {
    if (!ctx || !ctx->commandList || !instances || count == 0) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    ID3D12PipelineState* pso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE batchDescGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE cullSrvGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE cullUavGpu{};
    bool useBindless = false;
    bool useUnivRs = false;
    ID3D12DescriptorHeap* bindlessHeap = nullptr;
    uint32_t drawCount = 0;

    bool doGpuCull = false;
    ID3D12RootSignature* cullRootSig = nullptr;
    ID3D12PipelineState* cullPso = nullptr;
    ID3D12CommandSignature* cullCmdSig = nullptr;
    ID3D12Resource* zeroArgsBuf = nullptr;
    ID3D12Resource* culledBuf = nullptr;
    D3D12_RESOURCE_STATES culledPrevState = D3D12_RESOURCE_STATE_COMMON;
    ID3D12Resource* indirectArgsBuf = nullptr;
    D3D12_RESOURCE_STATES indirectPrevState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_GPU_VIRTUAL_ADDRESS inInstGpuAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS outInstGpuAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS argsGpuAddr = 0;
    UINT64 argsByteOffset = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE hizDescGpu{};
    uint32_t cullConsts[8] = {};

    const gpu_terrain::HiZPyramidInfo hizInfo = gpu_terrain::getHiZPyramidInfo();

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return false;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;
        ID3D12Device* dev = dc.device.Get();

        ensureWhiteTexUploadedLocked(ctx);

        UINT slot = gState.frameSlot % kFrameSlots;
        UINT batchIdx = gState.batchCursor[slot];
        if (batchIdx >= kMaxBatchesPerFrame) {
            setErr("gpu_particles batch descriptor pool exhausted for frame slot");
            return false;
        }
        uint32_t remaining = gState.maxParticlesPerFrame - gState.instanceCursor[slot];
        if (remaining == 0) {
            setErr("gpu_particles instance ring exhausted for frame slot");
            return false;
        }

        drawCount = std::min(count, remaining);
        if (drawCount < count) {
            setErr("gpu_particles instance ring partially clamped");
        }
        uint32_t instOffset = gState.instanceCursor[slot];
        gState.instanceCursor[slot] += drawCount;
        gState.batchCursor[slot] = batchIdx + 1;

        std::memcpy(gState.instancePtr[slot] + instOffset, instances,
            static_cast<size_t>(drawCount) * sizeof(GpuParticleInstance));

        if (atlasTex && atlasTex->sourceTexture) {
            transitionTextureTo(ctx, atlasTex->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }
        if (lightmapTex && lightmapTex->sourceTexture) {
            transitionTextureTo(ctx, lightmapTex->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }

        UINT base = batchDescBase(slot, batchIdx);

        const bool frameRevZ = (gState.lastFrameFlags & kFrameFlagReverseZ) != 0u;
        doGpuCull = !gState.cullEnvDisabled
            && gState.cullReady
            && gState.hasFrameUniforms
            && drawCount >= gState.gpuCullMinParticles
            && hizInfo.valid
            && hizInfo.texture != nullptr
            && hizInfo.width > 1
            && hizInfo.height > 1
            && hizInfo.mipCount > 0
            && (hizInfo.reverseZ == frameRevZ);

        // t0: StructuredBuffer<GpuParticleInstance> slice (culled output if Hi-Z active, raw upload otherwise)
        D3D12_SHADER_RESOURCE_VIEW_DESC instSrv{};
        instSrv.Format = DXGI_FORMAT_UNKNOWN;
        instSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        instSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        instSrv.Buffer.FirstElement = instOffset;
        instSrv.Buffer.NumElements = drawCount;
        instSrv.Buffer.StructureByteStride = sizeof(GpuParticleInstance);
        ID3D12Resource* drawInstRes = doGpuCull
            ? gState.culledInstanceBuf[slot].Get()
            : gState.instanceBuf[slot].Get();
        dev->CreateShaderResourceView(drawInstRes, &instSrv, descCpu(base + kDescInstances));

        // t1: atlas Texture2D (cached per slot/batch to skip redundant CopyDescriptorsSimple)
        const uint64_t atlasKey = (atlasTex && atlasTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(atlasTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedAtlasCpu[slot][batchIdx] != atlasKey) {
            if (atlasKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescAtlas), atlasTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescAtlas));
            }
            gState.cachedAtlasCpu[slot][batchIdx] = atlasKey;
        }

        // t2: lightmap Texture2D (cached per slot/batch to skip redundant CopyDescriptorsSimple)
        const uint64_t lightmapKey = (lightmapTex && lightmapTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(lightmapTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedLightmapCpu[slot][batchIdx] != lightmapKey) {
            if (lightmapKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescLightmap), lightmapTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescLightmap));
            }
            gState.cachedLightmapCpu[slot][batchIdx] = lightmapKey;
        }

        if (doGpuCull) {
            if (gState.useUnivRootSig && gState.useBindlessHeap) {
                // Dedicated cull descriptor block: +0=t0 inInst, +1=t1 gHiZ, +2=u0 outInst, +3=u1 drawArgs
                D3D12_SHADER_RESOURCE_VIEW_DESC inSrv{};
                inSrv.Format = DXGI_FORMAT_UNKNOWN;
                inSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
                inSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                inSrv.Buffer.FirstElement = instOffset;
                inSrv.Buffer.NumElements = drawCount;
                inSrv.Buffer.StructureByteStride = sizeof(GpuParticleInstance);
                dev->CreateShaderResourceView(gState.instanceBuf[slot].Get(), &inSrv, cullDescCpu(base + 0));

                D3D12_SHADER_RESOURCE_VIEW_DESC hizSrv{};
                hizSrv.Format = DXGI_FORMAT_R32_FLOAT;
                hizSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
                hizSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                hizSrv.Texture2D.MostDetailedMip = 0;
                hizSrv.Texture2D.MipLevels = hizInfo.mipCount;
                dev->CreateShaderResourceView(hizInfo.texture, &hizSrv, cullDescCpu(base + 1));
                gState.cachedHiZTex[slot][batchIdx] = hizInfo.texture;
                gState.cachedHiZMipCount[slot][batchIdx] = hizInfo.mipCount;

                D3D12_UNORDERED_ACCESS_VIEW_DESC outUav{};
                outUav.Format = DXGI_FORMAT_UNKNOWN;
                outUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                outUav.Buffer.FirstElement = instOffset;
                outUav.Buffer.NumElements = drawCount;
                outUav.Buffer.StructureByteStride = sizeof(GpuParticleInstance);
                dev->CreateUnorderedAccessView(gState.culledInstanceBuf[slot].Get(), nullptr, &outUav, cullDescCpu(base + 2));

                D3D12_UNORDERED_ACCESS_VIEW_DESC argsUav{};
                argsUav.Format = DXGI_FORMAT_R32_TYPELESS;
                argsUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                argsUav.Buffer.FirstElement = (static_cast<UINT64>(batchIdx) * kIndirectArgsStride) / 4u;
                argsUav.Buffer.NumElements = 4;
                argsUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
                dev->CreateUnorderedAccessView(gState.indirectArgsBuf[slot].Get(), nullptr, &argsUav, cullDescCpu(base + 3));

                cullSrvGpu = cullDescGpu(base + 0);
                cullUavGpu = cullDescGpu(base + 2);
            } else {
                // Reuse spare descriptor slot 3 for gHiZ (t1 in cs_5_1); cache per (slot, batchIdx).
                if (gState.cachedHiZTex[slot][batchIdx] != hizInfo.texture
                    || gState.cachedHiZMipCount[slot][batchIdx] != hizInfo.mipCount) {
                    D3D12_SHADER_RESOURCE_VIEW_DESC hizSrv{};
                    hizSrv.Format = DXGI_FORMAT_R32_FLOAT;
                    hizSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
                    hizSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                    hizSrv.Texture2D.MostDetailedMip = 0;
                    hizSrv.Texture2D.MipLevels = hizInfo.mipCount;
                    dev->CreateShaderResourceView(hizInfo.texture, &hizSrv, descCpu(base + kDescHiZ));
                    gState.cachedHiZTex[slot][batchIdx] = hizInfo.texture;
                    gState.cachedHiZMipCount[slot][batchIdx] = hizInfo.mipCount;
                }
                hizDescGpu = descGpu(base + kDescHiZ);
            }

            cullRootSig = gState.cullRootSig.Get();
            cullPso = gState.cullPso.Get();
            cullCmdSig = gState.cullCmdSig.Get();
            zeroArgsBuf = gState.zeroArgsBuf.Get();
            culledBuf = gState.culledInstanceBuf[slot].Get();
            culledPrevState = gState.culledBufState[slot];
            indirectArgsBuf = gState.indirectArgsBuf[slot].Get();
            indirectPrevState = gState.indirectArgsState[slot];
            const UINT64 instByteOff = static_cast<UINT64>(instOffset) * sizeof(GpuParticleInstance);
            inInstGpuAddr = gState.instanceBuf[slot]->GetGPUVirtualAddress() + instByteOff;
            outInstGpuAddr = culledBuf->GetGPUVirtualAddress() + instByteOff;
            argsByteOffset = static_cast<UINT64>(batchIdx) * kIndirectArgsStride;
            argsGpuAddr = indirectArgsBuf->GetGPUVirtualAddress() + argsByteOffset;

            cullConsts[0] = drawCount;
            cullConsts[1] = static_cast<uint32_t>(hizInfo.width);
            cullConsts[2] = static_cast<uint32_t>(hizInfo.height);
            cullConsts[3] = hizInfo.mipCount;
            cullConsts[4] = hizInfo.reverseZ ? 1u : 0u;
            cullConsts[5] = 0u;
            cullConsts[6] = 0u;
            cullConsts[7] = 0u;

            // Track indirect-args copy range per slot (cleared after post-dispatch transition).
            gState.pendingIndirectRanges[slot].add(
                reinterpret_cast<uintptr_t>(indirectArgsBuf),
                argsByteOffset,
                argsByteOffset + sizeof(D3D12_DRAW_ARGUMENTS));

            // After this batch records, buffers end in NON_PIXEL_SHADER_RESOURCE / INDIRECT_ARGUMENT.
            gState.culledBufState[slot] = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
            gState.indirectArgsState[slot] = D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT;
            gState.lastCullDispatchCount.fetch_add(1, std::memory_order_relaxed);
        }

        int tIdx = translucent ? 1 : 0;
        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = frameRevZ ? 1 : 0;

        rootSig = gState.rootSig.Get();
        useBindless = gState.useBindlessHeap;
        useUnivRs = gState.useUnivRootSig;
        bindlessHeap = useBindless ? scene::getBindlessHeap() : nullptr;
        pso = gState.psos[tIdx][hdIdx][rzIdx].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuParticleFrameUniforms);
        batchDescGpu = descGpu(base);
    }

    // Lock-free command recording: targeted invalidation.
    if (useBindless && bindlessHeap) {
        ID3D12DescriptorHeap* heaps[] = { bindlessHeap };
        list->SetDescriptorHeaps(1, heaps);
        ctx->drawHeapBound = false;
    } else {
        if (!ensureDrawHeapBound(ctx)) return false;
    }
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

    if (doGpuCull) {
        // Prepare indirect args ({6, 0, 0, 0}) and compacted instance buffer UAV.
        // hizInfo.texture is already in NON_PIXEL_SHADER_RESOURCE outside buildHiZ() -> zero barrier!
        D3D12_RESOURCE_BARRIER preBarriers[2] = {};
        UINT preCount = 0;
        if (culledPrevState != D3D12_RESOURCE_STATE_UNORDERED_ACCESS) {
            preBarriers[preCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            preBarriers[preCount].Transition.pResource = culledBuf;
            preBarriers[preCount].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            preBarriers[preCount].Transition.StateBefore = culledPrevState;
            preBarriers[preCount].Transition.StateAfter = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
            ++preCount;
        }
        if (indirectPrevState != D3D12_RESOURCE_STATE_COPY_DEST) {
            preBarriers[preCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            preBarriers[preCount].Transition.pResource = indirectArgsBuf;
            preBarriers[preCount].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            preBarriers[preCount].Transition.StateBefore = indirectPrevState;
            preBarriers[preCount].Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_DEST;
            ++preCount;
        }
        if (preCount > 0) {
            list->ResourceBarrier(preCount, preBarriers);
        }

        list->CopyBufferRegion(indirectArgsBuf, argsByteOffset, zeroArgsBuf, 0, sizeof(D3D12_DRAW_ARGUMENTS));

        D3D12_RESOURCE_BARRIER argsToUav{};
        argsToUav.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        argsToUav.Transition.pResource = indirectArgsBuf;
        argsToUav.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        argsToUav.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_DEST;
        argsToUav.Transition.StateAfter = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        list->ResourceBarrier(1, &argsToUav);

        list->SetComputeRootSignature(cullRootSig);
        list->SetPipelineState(cullPso);
        if (useUnivRs) {
            list->SetComputeRoot32BitConstants(0, 8, cullConsts, 0);
            list->SetComputeRootConstantBufferView(1, frameCbvAddr);
            list->SetComputeRootDescriptorTable(2, cullSrvGpu);
            list->SetComputeRootDescriptorTable(3, cullUavGpu);
        } else {
            list->SetComputeRootConstantBufferView(0, frameCbvAddr);
            list->SetComputeRoot32BitConstants(1, 8, cullConsts, 0);
            list->SetComputeRootShaderResourceView(2, inInstGpuAddr);
            list->SetComputeRootUnorderedAccessView(3, outInstGpuAddr);
            list->SetComputeRootUnorderedAccessView(4, argsGpuAddr);
            list->SetComputeRootDescriptorTable(5, hizDescGpu);
        }
        list->Dispatch((drawCount + 63u) / 64u, 1u, 1u);

        D3D12_RESOURCE_BARRIER postBarriers[2] = {};
        postBarriers[0].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        postBarriers[0].Transition.pResource = culledBuf;
        postBarriers[0].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        postBarriers[0].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        postBarriers[0].Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
        postBarriers[1].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        postBarriers[1].Transition.pResource = indirectArgsBuf;
        postBarriers[1].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        postBarriers[1].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        postBarriers[1].Transition.StateAfter = D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT;
        list->ResourceBarrier(2, postBarriers);
    }

    list->SetGraphicsRootSignature(rootSig);
    list->SetPipelineState(pso);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, static_cast<LONG>(width), static_cast<LONG>(height) };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    list->SetGraphicsRootConstantBufferView(useUnivRs ? 1 : 0, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(useUnivRs ? 2 : 1, batchDescGpu);
    if (doGpuCull) {
        list->ExecuteIndirect(cullCmdSig, 1, indirectArgsBuf, argsByteOffset, nullptr, 0);
    } else {
        list->DrawInstanced(6, drawCount, 0, 0);
    }

    return true;
}

uint64_t getLastCullDispatchCount() {
    return gState.lastCullDispatchCount.load(std::memory_order_relaxed);
}

}  // namespace dx12mc::gpu_particles
