// GPU-instanced D3D12 UI & Text rendering engine implementation for DirectXmod (MC 26.2).

#include "dx12_gpu_ui_text.h"

#include "dx12_device.h"
#include "dx12_pending_ranges.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <d3dcompiler.h>
#include <wrl/client.h>

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>

namespace dx12mc::gpu_ui_text {

using Microsoft::WRL::ComPtr;

namespace {

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------

static constexpr UINT kFrameSlots = 4;
static constexpr UINT kMaxFrameCbvSlots = 64;

static constexpr UINT kMaxGlyphBatchesPerFrame = 26;
static constexpr UINT kGlyphDescStride = 3;  // t0=glyphs, t1=fontTex, t2=lightmap
static constexpr UINT kGlyphDescBase = 0;
static constexpr UINT kGlyphDescCount = kFrameSlots * kMaxGlyphBatchesPerFrame * kGlyphDescStride;  // 234

// UI quads use one persistent full-range SRV per frame slot indexed via b1 root constant.
static constexpr UINT kMaxUiBatchesPerFrame = 1;
static constexpr UINT kUiDescStride = 1;  // t0=uiQuads
static constexpr UINT kUiDescBase = kGlyphDescBase + kGlyphDescCount;  // 234
static constexpr UINT kUiDescCount = kFrameSlots * kMaxUiBatchesPerFrame * kUiDescStride;  // 3

static constexpr UINT kUiBindlessBase = kUiDescBase + kUiDescCount;  // 237
static constexpr UINT kUiBindlessCount = kMaxUiTextures;             // 512

static constexpr UINT kTotalDescCount = kUiBindlessBase + kUiBindlessCount;  // 749

static constexpr UINT kDescGlyphs   = 0;  // t0
static constexpr UINT kDescFont     = 1;  // t1
static constexpr UINT kDescLightmap = 2;  // t2

// ---------------------------------------------------------------------------
// HLSL Shaders (vs_5_1 / ps_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

static const char* kGlyphShaderSrc = R"(
struct GpuGlyphInstance {
    float ox, oy, oz;
    uint light;
    float rx, ry, rz;
    uint flags;
    float ux, uy, uz;
    uint color;
    float u0, v0, u1, v1;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float screenW, screenH, invScreenW, invScreenH;
    uint frameFlags;
    uint3 _pad;
};

StructuredBuffer<GpuGlyphInstance> gGlyphs : register(t0);
Texture2D gFont : register(t1);
Texture2D gLightmap : register(t2);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);

static const uint kFrameFlipY            = 1u;
static const uint kGlyphSeeThrough       = 1u;
static const uint kGlyphSolidBgQuadNoTex = 2u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float2 lmUv  : TEXCOORD1;
    float4 color : COLOR0;
    nointerpolation uint flags : TEXCOORD2;
};

float4 unpackArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    static const float2 kCorners[6] = {
        float2(0.0, 0.0),
        float2(1.0, 0.0),
        float2(1.0, 1.0),
        float2(0.0, 0.0),
        float2(1.0, 1.0),
        float2(0.0, 1.0)
    };

    GpuGlyphInstance g = gGlyphs[iid];
    float2 c = kCorners[vid];
    float3 origin = float3(g.ox, g.oy, g.oz);
    float3 right  = float3(g.rx, g.ry, g.rz);
    float3 up     = float3(g.ux, g.uy, g.uz);
    float3 pos3   = origin + right * c.x + up * c.y;

    float4 clipPos = mul(float4(pos3, 1.0), viewProj);
    if ((frameFlags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float2 lm = float2((float)(g.light & 0xFFu), (float)((g.light >> 8) & 0xFFu));

    VSOut o;
    o.pos   = clipPos;
    o.uv    = lerp(float2(g.u0, g.v0), float2(g.u1, g.v1), c);
    o.lmUv  = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.color = unpackArgb8(g.color);
    o.flags = g.flags;
    return o;
}

float4 PSMain(VSOut i) : SV_TARGET {
    float4 col = i.color;
    if ((i.flags & kGlyphSolidBgQuadNoTex) == 0u) {
        col *= gFont.Sample(gPointSampler, i.uv);
    }
    if ((i.flags & kGlyphSeeThrough) == 0u) {
        float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
        col.rgb *= lm;
    }
    return col;
}
)";

static const char* kUiQuadShaderSrc = R"(
struct GpuUiQuadInstance {
    float x0, y0, x1, y1;
    float u0, v0, u1, v1;
    int scMinX, scMinY, scMaxX, scMaxY;
    uint color, texSlot, flags, colorBottom;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float screenW, screenH, invScreenW, invScreenH;
    uint frameFlags;
    uint3 _pad;
};

cbuffer UiBatchCB : register(b1) {
    uint gBaseInstance;
};

StructuredBuffer<GpuUiQuadInstance> gQuads : register(t0, space0);
Texture2D gUiTextures[512] : register(t0, space1);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);

static const uint kUiSolidNoTex       = 1u;
static const uint kUiAlphaCutout      = 2u;
static const uint kUiVerticalGradient = 4u;
static const uint kUiLinearSample     = 8u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float4 color : COLOR0;
    nointerpolation int4 scissor : TEXCOORD1;
    nointerpolation uint texSlot : TEXCOORD2;
    nointerpolation uint flags   : TEXCOORD3;
};

float4 unpackArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    static const float2 kCorners[6] = {
        float2(0.0, 0.0),
        float2(1.0, 0.0),
        float2(1.0, 1.0),
        float2(0.0, 0.0),
        float2(1.0, 1.0),
        float2(0.0, 1.0)
    };

    GpuUiQuadInstance q = gQuads[gBaseInstance + iid];
    float2 c = kCorners[vid];
    float px = lerp(q.x0, q.x1, c.x);
    float py = lerp(q.y0, q.y1, c.y);

    float ndcX = px * invScreenW * 2.0 - 1.0;
    float ndcY = 1.0 - py * invScreenH * 2.0;

    float4 colTop = unpackArgb8(q.color);

    VSOut o;
    o.pos     = float4(ndcX, ndcY, 0.0, 1.0);
    o.uv      = lerp(float2(q.u0, q.v0), float2(q.u1, q.v1), c);
    o.color   = ((q.flags & kUiVerticalGradient) != 0u)
        ? lerp(colTop, unpackArgb8(q.colorBottom), c.y)
        : colTop;
    o.scissor = int4(q.scMinX, q.scMinY, q.scMaxX, q.scMaxY);
    o.texSlot = q.texSlot;
    o.flags   = q.flags;
    return o;
}

float4 PSMain(VSOut i) : SV_TARGET {
    float2 p = i.pos.xy;
    clip(float4(
        p.x - (float)i.scissor.x,
        (float)i.scissor.z - p.x,
        p.y - (float)i.scissor.y,
        (float)i.scissor.w - p.y
    ));

    float4 col = i.color;
    if ((i.flags & kUiSolidNoTex) == 0u) {
        uint slot = min(i.texSlot, 511u);
        col *= gUiTextures[NonUniformResourceIndex(slot)].Sample(gPointSampler, i.uv);
    }
    if ((i.flags & kUiAlphaCutout) != 0u && col.a < 0.5) {
        discard;
    }
    return col;
}
)";

// ---------------------------------------------------------------------------
// Internal State
// ---------------------------------------------------------------------------

struct State {
    std::mutex mutex;
    bool ready = false;
    std::string lastError;

    uint32_t maxGlyphs = kDefaultMaxGlyphs;
    uint32_t maxUiQuads = kDefaultMaxUiQuads;
    UINT frameSlot = 0;

    UINT glyphBatchCursor[kFrameSlots] = {};
    uint32_t glyphInstCursor[kFrameSlots] = {};
    UINT uiBatchCursor[kFrameSlots] = {};
    uint32_t uiInstCursor[kFrameSlots] = {};
    UINT frameCbvCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    uint32_t lastFrameFlags = 0;

    // 0 = uninitialized, 1 = white fallback SRV, otherwise source cpuHandle.ptr.
    uint64_t cachedFontCpu[kFrameSlots][kMaxGlyphBatchesPerFrame] = {};
    uint64_t cachedLightmapCpu[kFrameSlots][kMaxGlyphBatchesPerFrame] = {};

    ComPtr<ID3D12RootSignature> glyphRootSig;
    bool useUnivRootSig = false;
    bool useBindlessHeap = false;
    bool useSharedWhiteTex = false;
    // [seeThrough: 0,1][hasDepth: 0,1][revZ: 0,1]
    ComPtr<ID3D12PipelineState> glyphPsos[2][2][2];

    ComPtr<ID3D12RootSignature> uiRootSig;
    // [hasDepth: 0,1]
    ComPtr<ID3D12PipelineState> uiPsos[2];

    ComPtr<ID3D12Resource> glyphBuf[kFrameSlots];
    GpuGlyphInstance* glyphPtr[kFrameSlots] = {};

    ComPtr<ID3D12Resource> uiBuf[kFrameSlots];
    GpuUiQuadInstance* uiPtr[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};

    // Bindless UI texture cache (slots [0..511])
    std::unordered_map<ID3D12Resource*, uint32_t> uiTexToSlot;
    ComPtr<ID3D12Resource> uiTexRetained[kMaxUiTextures];
    uint32_t nextUiTexSlot = 0;
    bool uiTexTableFullLogged = false;
    bool pendingClear = false;
    uint64_t lastDispatchFence = 0;

    // 1x1 white fallback Texture2D for null font/lightmap/UI handles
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
        const uint32_t slot = (index < kUiBindlessBase)
            ? (scene::kBindlessUiFrameBase + index)
            : (scene::kBindlessUiTexBase + (index - kUiBindlessBase));
        h.ptr += static_cast<SIZE_T>(slot) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-ui-text] descCpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
        const uint32_t slot = (index < kUiBindlessBase)
            ? (scene::kBindlessUiFrameBase + index)
            : (scene::kBindlessUiTexBase + (index - kUiBindlessBase));
        h.ptr += static_cast<UINT64>(slot) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-ui-text] descGpu called without scene bindlessHeap\n");
    }
    return {};
}

UINT glyphBatchDescBase(UINT slot, UINT batchIdx) {
    return kGlyphDescBase +
        ((slot % kFrameSlots) * kMaxGlyphBatchesPerFrame + (batchIdx % kMaxGlyphBatchesPerFrame)) * kGlyphDescStride;
}

UINT uiBatchDescBase(UINT slot, UINT batchIdx) {
    return kUiDescBase +
        ((slot % kFrameSlots) * kMaxUiBatchesPerFrame + (batchIdx % kMaxUiBatchesPerFrame)) * kUiDescStride;
}

void fillUiBindlessWhiteLocked(ID3D12Device* dev) {
    if (!gState.whiteTex) return;
    if (!(gState.useBindlessHeap ? (scene::getBindlessHeap() != nullptr) : (deviceContextForJni().drawHeap != nullptr))) {
        return;
    }
    for (UINT i = 0; i < kUiBindlessCount; ++i) {
        dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
            descCpu(kUiBindlessBase + i));
    }
}

void maybeExecutePendingClearLocked() {
    if (!gState.pendingClear) {
        return;
    }
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        return;
    }
    if (openListCount() > 0) {
        return;
    }
    uint64_t completed = dc.queueFence ? dc.queueFence->GetCompletedValue() : UINT64_MAX;
    if (completed < gState.lastDispatchFence) {
        return;
    }

    gState.uiTexToSlot.clear();
    for (uint32_t i = 0; i < kMaxUiTextures; ++i) {
        gState.uiTexRetained[i].Reset();
    }
    gState.nextUiTexSlot = 0;
    gState.uiTexTableFullLogged = false;
    gState.pendingClear = false;

    if (gState.useBindlessHeap ? (scene::getBindlessHeap() != nullptr) : (dc.drawHeap != nullptr)) {
        fillUiBindlessWhiteLocked(dc.device.Get());
    }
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

bool createGlyphRootSignatureLocked(ID3D12Device* dev) {
    if (gState.useUnivRootSig) {
        ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
        if (!sRootSig) {
            setErr("dx12_scene universal root signature unavailable for gpu_ui_text glyph");
            return false;
        }
        gState.glyphRootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
        return true;
    }
    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = 3;  // t0=glyphs, t1=font, t2=lightmap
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
        std::string msg = "D3D12SerializeRootSignature (glyph) failed: ";
        if (errBlob && errBlob->GetBufferPointer()) {
            msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        setErr(msg);
        return false;
    }

    hr = dev->CreateRootSignature(0, sigBlob->GetBufferPointer(), sigBlob->GetBufferSize(),
        IID_PPV_ARGS(&gState.glyphRootSig));
    if (FAILED(hr)) {
        setErr("CreateRootSignature (glyph) failed");
        return false;
    }
    return true;
}

bool createUiRootSignatureLocked(ID3D12Device* dev) {
    if (gState.useUnivRootSig) {
        ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
        if (!sRootSig) {
            setErr("dx12_scene universal root signature unavailable for gpu_ui_text ui");
            return false;
        }
        gState.uiRootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
        return true;
    }
    D3D12_DESCRIPTOR_RANGE quadRange{};
    quadRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    quadRange.NumDescriptors = 1;  // t0, space0 = uiQuads
    quadRange.BaseShaderRegister = 0;
    quadRange.RegisterSpace = 0;
    quadRange.OffsetInDescriptorsFromTableStart = 0;

    D3D12_DESCRIPTOR_RANGE bindlessRange{};
    bindlessRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    bindlessRange.NumDescriptors = kMaxUiTextures;  // t0..t511, space1
    bindlessRange.BaseShaderRegister = 0;
    bindlessRange.RegisterSpace = 1;
    bindlessRange.OffsetInDescriptorsFromTableStart = 0;

    D3D12_ROOT_PARAMETER params[4] = {};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params[0].Descriptor.ShaderRegister = 0;
    params[0].Descriptor.RegisterSpace = 0;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[1].DescriptorTable.NumDescriptorRanges = 1;
    params[1].DescriptorTable.pDescriptorRanges = &quadRange;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_VERTEX;

    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[2].DescriptorTable.NumDescriptorRanges = 1;
    params[2].DescriptorTable.pDescriptorRanges = &bindlessRange;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    params[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[3].Constants.ShaderRegister = 1;
    params[3].Constants.RegisterSpace = 0;
    params[3].Constants.Num32BitValues = 1;
    params[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_VERTEX;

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
    rsd.NumParameters = 4;
    rsd.pParameters = params;
    rsd.NumStaticSamplers = 2;
    rsd.pStaticSamplers = samplers;
    rsd.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;

    ComPtr<ID3DBlob> sigBlob;
    ComPtr<ID3DBlob> errBlob;
    HRESULT hr = D3D12SerializeRootSignature(&rsd, D3D_ROOT_SIGNATURE_VERSION_1, &sigBlob, &errBlob);
    if (FAILED(hr)) {
        std::string msg = "D3D12SerializeRootSignature (ui) failed: ";
        if (errBlob && errBlob->GetBufferPointer()) {
            msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        setErr(msg);
        return false;
    }

    hr = dev->CreateRootSignature(0, sigBlob->GetBufferPointer(), sigBlob->GetBufferSize(),
        IID_PPV_ARGS(&gState.uiRootSig));
    if (FAILED(hr)) {
        setErr("CreateRootSignature (ui) failed");
        return false;
    }
    return true;
}

bool createPsosLocked(ID3D12Device* dev) {
    // Glyph PSOs
    ComPtr<ID3DBlob> gVs = compileShader(kGlyphShaderSrc, "VSMain", "vs_5_1", "gpu_ui_text_glyph_vs");
    if (!gVs) return false;
    ComPtr<ID3DBlob> gPs = compileShader(kGlyphShaderSrc, "PSMain", "ps_5_1", "gpu_ui_text_glyph_ps");
    if (!gPs) return false;

    for (int st = 0; st < 2; ++st) {
        const bool seeThrough = (st == 1);
        for (int hd = 0; hd < 2; ++hd) {
            const bool hasDepth = (hd == 1);
            for (int rz = 0; rz < 2; ++rz) {
                const bool revZ = (rz == 1);

                D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                gpsd.pRootSignature = gState.glyphRootSig.Get();
                gpsd.VS = { gVs->GetBufferPointer(), gVs->GetBufferSize() };
                gpsd.PS = { gPs->GetBufferPointer(), gPs->GetBufferSize() };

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
                rt0.BlendEnable = TRUE;
                rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                rt0.BlendOp = D3D12_BLEND_OP_ADD;
                rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
                rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;

                if (hasDepth) {
                    gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                    gpsd.DepthStencilState.DepthEnable = seeThrough ? FALSE : TRUE;
                    gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                    gpsd.DepthStencilState.DepthFunc = revZ
                        ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                        : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                } else {
                    gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                    gpsd.DepthStencilState.DepthEnable = FALSE;
                    gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                }

                static const char kGlyphRsId[] = "gpu_ui_glyph_v3";
                const uint32_t glyphVariant = static_cast<uint32_t>((st << 2) | (hd << 1) | rz);
                const psocache::Key128 glyphKey = psocache::computeGraphicsPsoKey(
                    gpsd, kGlyphRsId, sizeof(kGlyphRsId) - 1, glyphVariant);
                HRESULT hr = psocache::getOrCreateGraphicsPso(dev, glyphKey, gpsd,
                    IID_PPV_ARGS(&gState.glyphPsos[st][hd][rz]));
                if (FAILED(hr)) {
                    setErr("CreateGraphicsPipelineState failed for gpu_ui_text glyph PSO");
                    return false;
                }
            }
        }
    }

    // UI Quad PSOs: [0] DSVFormat = UNKNOWN, [1] DSVFormat = D32_FLOAT
    ComPtr<ID3DBlob> uVs = compileShader(kUiQuadShaderSrc, "VSMain", "vs_5_1", "gpu_ui_text_ui_vs");
    if (!uVs) return false;
    ComPtr<ID3DBlob> uPs = compileShader(kUiQuadShaderSrc, "PSMain", "ps_5_1", "gpu_ui_text_ui_ps");
    if (!uPs) return false;

    for (int hd = 0; hd < 2; ++hd) {
        const bool hasDepth = (hd == 1);
        D3D12_GRAPHICS_PIPELINE_STATE_DESC upsd{};
        upsd.pRootSignature = gState.uiRootSig.Get();
        upsd.VS = { uVs->GetBufferPointer(), uVs->GetBufferSize() };
        upsd.PS = { uPs->GetBufferPointer(), uPs->GetBufferSize() };

        upsd.SampleMask = UINT_MAX;
        upsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
        upsd.NumRenderTargets = 1;
        upsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
        upsd.DSVFormat = hasDepth ? DXGI_FORMAT_D32_FLOAT : DXGI_FORMAT_UNKNOWN;
        upsd.SampleDesc.Count = 1;

        upsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
        upsd.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
        upsd.RasterizerState.DepthClipEnable = FALSE;

        D3D12_RENDER_TARGET_BLEND_DESC& urt0 = upsd.BlendState.RenderTarget[0];
        urt0.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
        urt0.BlendEnable = TRUE;
        urt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
        urt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
        urt0.BlendOp = D3D12_BLEND_OP_ADD;
        urt0.SrcBlendAlpha = D3D12_BLEND_ONE;
        urt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
        urt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;

        upsd.DepthStencilState.DepthEnable = FALSE;
        upsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;

        static const char kUiRsId[] = "gpu_ui_quad_v3";
        const psocache::Key128 uiKey = psocache::computeGraphicsPsoKey(
            upsd, kUiRsId, sizeof(kUiRsId) - 1, static_cast<uint32_t>(hd));
        if (FAILED(psocache::getOrCreateGraphicsPso(dev, uiKey, upsd, IID_PPV_ARGS(&gState.uiPsos[hd])))) {
            setErr("CreateGraphicsPipelineState failed for gpu_ui_text UI PSO");
            return false;
        }
    }

    return true;
}

void shutdownLocked() {
    gState.ready = false;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.glyphBuf[s] && gState.glyphPtr[s]) {
            gState.glyphBuf[s]->Unmap(0, nullptr);
        }
        gState.glyphPtr[s] = nullptr;
        gState.glyphBuf[s].Reset();

        if (gState.uiBuf[s] && gState.uiPtr[s]) {
            gState.uiBuf[s]->Unmap(0, nullptr);
        }
        gState.uiPtr[s] = nullptr;
        gState.uiBuf[s].Reset();

        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) {
            gState.frameUniformBuf[s]->Unmap(0, nullptr);
        }
        gState.frameUniformPtr[s] = nullptr;
        gState.frameUniformBuf[s].Reset();

        gState.glyphBatchCursor[s] = 0;
        gState.glyphInstCursor[s] = 0;
        gState.uiBatchCursor[s] = 0;
        gState.uiInstCursor[s] = 0;
        gState.frameCbvCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0;
        for (UINT b = 0; b < kMaxGlyphBatchesPerFrame; ++b) {
            gState.cachedFontCpu[s][b] = 0;
            gState.cachedLightmapCpu[s][b] = 0;
        }
    }

    gState.uiTexToSlot.clear();
    for (uint32_t i = 0; i < kMaxUiTextures; ++i) {
        gState.uiTexRetained[i].Reset();
    }
    gState.nextUiTexSlot = 0;
    gState.uiTexTableFullLogged = false;
    gState.pendingClear = false;
    gState.lastDispatchFence = 0;

    for (int st = 0; st < 2; ++st) {
        for (int hd = 0; hd < 2; ++hd) {
            for (int rz = 0; rz < 2; ++rz) {
                gState.glyphPsos[st][hd][rz].Reset();
            }
        }
    }
    gState.uiPsos[0].Reset();
    gState.uiPsos[1].Reset();

    gState.whiteUploadBuf.Reset();
    gState.whiteTex.Reset();
    gState.whiteTexUploaded = false;
    gState.whiteTexState = D3D12_RESOURCE_STATE_COMMON;

    gState.glyphRootSig.Reset();
    gState.uiRootSig.Reset();
    gState.useUnivRootSig = false;
    gState.useBindlessHeap = false;
    gState.useSharedWhiteTex = false;
    gState.frameSlot = 0;
    gState.lastFrameFlags = 0;
}

}  // namespace

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxGlyphs, uint32_t maxUiQuads) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device is not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    gState.maxGlyphs = (maxGlyphs > 0) ? maxGlyphs : kDefaultMaxGlyphs;
    gState.maxUiQuads = (maxUiQuads > 0) ? maxUiQuads : kDefaultMaxUiQuads;
    gState.lastError.clear();

    // 1. Prefer dx12_scene universal root signature, bindlessHeap, and shared whiteTex.
    // Lazily initialize ONLY the shared core so title-screen UI shares v1.1 root sig & heap.
    scene::ensureSharedCore();
    gState.useUnivRootSig = scene::isSharedCoreReady() && (scene::getUniversalRootSignature() != nullptr);
    gState.useBindlessHeap = scene::isSharedCoreReady() && (scene::getBindlessHeap() != nullptr);
    gState.useSharedWhiteTex = scene::isSharedCoreReady() && (scene::getWhiteTex() != nullptr);
    if (!gState.useBindlessHeap) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-ui-text] dx12_scene bindlessHeap unavailable\n");
        }
        setErr("dx12_scene bindlessHeap unavailable for gpu_ui_text");
        return false;
    }

    // 2. Root signatures & PSOs
    if (!createGlyphRootSignatureLocked(dev) ||
        !createUiRootSignatureLocked(dev) ||
        !createPsosLocked(dev)) {
        shutdownLocked();
        return false;
    }

    // 3. Per-frame UPLOAD buffers
    const UINT64 glyphBytes = static_cast<UINT64>(gState.maxGlyphs) * sizeof(GpuGlyphInstance);
    const UINT64 uiBytes = static_cast<UINT64>(gState.maxUiQuads) * sizeof(GpuUiQuadInstance);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuUiTextFrameUniforms);
    D3D12_RANGE readRange{ 0, 0 };

    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.glyphBuf[s] = createUploadBuffer(dev, glyphBytes);
        if (!gState.glyphBuf[s]) {
            setErr("Failed to create gpu_ui_text glyph upload buffer");
            shutdownLocked();
            return false;
        }
        void* gMapped = nullptr;
        if (FAILED(gState.glyphBuf[s]->Map(0, &readRange, &gMapped)) || !gMapped) {
            setErr("Failed to map gpu_ui_text glyph upload buffer");
            shutdownLocked();
            return false;
        }
        gState.glyphPtr[s] = static_cast<GpuGlyphInstance*>(gMapped);

        gState.uiBuf[s] = createUploadBuffer(dev, uiBytes);
        if (!gState.uiBuf[s]) {
            setErr("Failed to create gpu_ui_text UI quad upload buffer");
            shutdownLocked();
            return false;
        }
        void* uMapped = nullptr;
        if (FAILED(gState.uiBuf[s]->Map(0, &readRange, &uMapped)) || !uMapped) {
            setErr("Failed to map gpu_ui_text UI quad upload buffer");
            shutdownLocked();
            return false;
        }
        gState.uiPtr[s] = static_cast<GpuUiQuadInstance*>(uMapped);

        // Persistent full-range SRV per frame slot; batches index via b1 root constant (no 16-batch cap).
        D3D12_SHADER_RESOURCE_VIEW_DESC uiSrv{};
        uiSrv.Format = DXGI_FORMAT_UNKNOWN;
        uiSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        uiSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        uiSrv.Buffer.FirstElement = 0;
        uiSrv.Buffer.NumElements = gState.maxUiQuads;
        uiSrv.Buffer.StructureByteStride = sizeof(GpuUiQuadInstance);
        dev->CreateShaderResourceView(gState.uiBuf[s].Get(), &uiSrv, descCpu(uiBatchDescBase(s, 0)));

        gState.frameUniformBuf[s] = createUploadBuffer(dev, cbvBytes);
        if (!gState.frameUniformBuf[s]) {
            setErr("Failed to create gpu_ui_text frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        void* cbvMapped = nullptr;
        if (FAILED(gState.frameUniformBuf[s]->Map(0, &readRange, &cbvMapped)) || !cbvMapped) {
            setErr("Failed to map gpu_ui_text frame uniform upload buffer");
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
            setErr("Failed to create gpu_ui_text white fallback texture");
            shutdownLocked();
            return false;
        }

        gState.whiteUploadBuf = createUploadBuffer(dev, D3D12_TEXTURE_DATA_PITCH_ALIGNMENT);
        if (!gState.whiteUploadBuf) {
            setErr("Failed to create gpu_ui_text white upload buffer");
            shutdownLocked();
            return false;
        }
        void* whiteMapped = nullptr;
        if (SUCCEEDED(gState.whiteUploadBuf->Map(0, &readRange, &whiteMapped)) && whiteMapped) {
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

    fillUiBindlessWhiteLocked(dev);

    gState.ready = true;
    static bool sLoggedInit = false;
    if (!sLoggedInit) {
        sLoggedInit = true;
        std::fprintf(stderr,
            "[dx12-ui-text] initialized: univRootSig=%d bindlessHeap=%d sharedWhiteTex=%d texBase=%u frameBase=%u\n",
            gState.useUnivRootSig ? 1 : 0,
            gState.useBindlessHeap ? 1 : 0,
            gState.useSharedWhiteTex ? 1 : 0,
            scene::kBindlessUiTexBase,
            scene::kBindlessUiFrameBase);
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
    maybeExecutePendingClearLocked();
    gState.frameSlot = (gState.frameSlot + 1) % kFrameSlots;
    UINT s = gState.frameSlot;
    gState.glyphBatchCursor[s] = 0;
    gState.glyphInstCursor[s] = 0;
    gState.uiBatchCursor[s] = 0;
    gState.uiInstCursor[s] = 0;
    gState.frameCbvCursor[s] = 0;
    gState.activeFrameCbvSlot[s] = 0;
}

uint32_t registerUiTex(Dx12Object* texView) {
    if (!texView || texView->cpuHandle.ptr == 0) {
        return UINT32_MAX;
    }

    ID3D12Resource* res = nullptr;
    if (texView->sourceTexture && texView->sourceTexture->resource) {
        res = texView->sourceTexture->resource.Get();
    } else if (texView->resource) {
        res = texView->resource.Get();
    }
    if (!res) {
        return UINT32_MAX;
    }

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) {
        return UINT32_MAX;
    }
    maybeExecutePendingClearLocked();

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        return UINT32_MAX;
    }

    auto it = gState.uiTexToSlot.find(res);
    if (it != gState.uiTexToSlot.end()) {
        return it->second;
    }

    if (gState.nextUiTexSlot >= kMaxUiTextures) {
        if (!gState.uiTexTableFullLogged) {
            gState.uiTexTableFullLogged = true;
            setErr("gpu_ui_text bindless UI texture table full (512 slots)");
        }
        return UINT32_MAX;
    }

    uint32_t slot = gState.nextUiTexSlot++;
    dc.device->CopyDescriptorsSimple(
        1,
        descCpu(kUiBindlessBase + slot),
        texView->cpuHandle,
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    gState.uiTexRetained[slot] = res;
    gState.uiTexToSlot.emplace(res, slot);
    return slot;
}

void clearUiTexCache() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) {
        gState.uiTexToSlot.clear();
        for (uint32_t i = 0; i < kMaxUiTextures; ++i) {
            gState.uiTexRetained[i].Reset();
        }
        gState.nextUiTexSlot = 0;
        gState.uiTexTableFullLogged = false;
        gState.pendingClear = false;
        gState.lastDispatchFence = 0;
        return;
    }

    // Defer clearing bindless UI texture slots until no command list is open
    // and all prior GPU draws referencing these slots have completed.
    gState.pendingClear = true;
    maybeExecutePendingClearLocked();
}

bool setFrameUniforms(CommandContext* /*ctx*/, const GpuUiTextFrameUniforms& u) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    UINT slot = gState.frameSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameCbvCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_ui_text frame CBV ring exhausted");
        return false;
    }
    gState.frameCbvCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuUiTextFrameUniforms);
    std::memcpy(dst, &u, sizeof(GpuUiTextFrameUniforms));
    gState.lastFrameFlags = u.flags;
    return true;
}

bool renderGlyphs(CommandContext* ctx,
                  const GpuGlyphInstance* glyphs,
                  uint32_t count,
                  Dx12Object* fontTex,
                  Dx12Object* lightmapTex,
                  bool seeThrough,
                  bool hasDepth,
                  bool /*flipY*/,
                  uint32_t width,
                  uint32_t height) {
    if (!ctx || !ctx->commandList || !glyphs || count == 0) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    ID3D12PipelineState* pso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE batchDescGpu{};
    uint32_t drawCount = 0;
    bool useBindless = false;
    bool useUnivRs = false;
    ID3D12DescriptorHeap* bindlessHeap = nullptr;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return false;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;
        ID3D12Device* dev = dc.device.Get();

        ensureWhiteTexUploadedLocked(ctx);

        UINT slot = gState.frameSlot % kFrameSlots;
        UINT batchIdx = gState.glyphBatchCursor[slot];
        if (batchIdx >= kMaxGlyphBatchesPerFrame) {
            setErr("gpu_ui_text glyph batch descriptor pool exhausted");
            return false;
        }
        uint32_t remaining = gState.maxGlyphs - gState.glyphInstCursor[slot];
        if (remaining == 0) {
            setErr("gpu_ui_text glyph instance ring exhausted");
            return false;
        }

        drawCount = std::min(count, remaining);
        uint32_t instOffset = gState.glyphInstCursor[slot];
        gState.glyphInstCursor[slot] += drawCount;
        gState.glyphBatchCursor[slot] = batchIdx + 1;

        std::memcpy(gState.glyphPtr[slot] + instOffset, glyphs,
            static_cast<size_t>(drawCount) * sizeof(GpuGlyphInstance));

        D3D12_RESOURCE_BARRIER barriers[2];
        UINT bCount = 0;
        if (fontTex && fontTex->sourceTexture && fontTex->sourceTexture->resource) {
            appendTransition(ctx, fontTex->sourceTexture->resource.Get(),
                D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                barriers, bCount, 2);
        }
        if (lightmapTex && lightmapTex->sourceTexture && lightmapTex->sourceTexture->resource) {
            appendTransition(ctx, lightmapTex->sourceTexture->resource.Get(),
                D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                barriers, bCount, 2);
        }
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
        }

        UINT base = glyphBatchDescBase(slot, batchIdx);

        // t0: StructuredBuffer<GpuGlyphInstance>
        D3D12_SHADER_RESOURCE_VIEW_DESC instSrv{};
        instSrv.Format = DXGI_FORMAT_UNKNOWN;
        instSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        instSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        instSrv.Buffer.FirstElement = instOffset;
        instSrv.Buffer.NumElements = drawCount;
        instSrv.Buffer.StructureByteStride = sizeof(GpuGlyphInstance);
        dev->CreateShaderResourceView(gState.glyphBuf[slot].Get(), &instSrv,
            descCpu(base + kDescGlyphs));

        // t1: font Texture2D, cached per slot/batch
        const uint64_t fontKey = (fontTex && fontTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(fontTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedFontCpu[slot][batchIdx] != fontKey) {
            if (fontKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescFont), fontTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescFont));
            }
            gState.cachedFontCpu[slot][batchIdx] = fontKey;
        }

        // t2: lightmap Texture2D, cached per slot/batch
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

        int stIdx = seeThrough ? 1 : 0;
        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;

        rootSig = gState.glyphRootSig.Get();
        useBindless = gState.useBindlessHeap;
        useUnivRs = gState.useUnivRootSig;
        bindlessHeap = useBindless ? scene::getBindlessHeap() : nullptr;
        pso = gState.glyphPsos[stIdx][hdIdx][rzIdx].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuUiTextFrameUniforms);
        batchDescGpu = descGpu(base);
    }

    if (useBindless && bindlessHeap) {
        ID3D12DescriptorHeap* heaps[] = { bindlessHeap };
        list->SetDescriptorHeaps(1, heaps);
        ctx->drawHeapBound = false;
    } else {
        ensureDrawHeapBound(ctx);
    }
    // Targeted invalidation: IA VB/IB and OM targets stay intact.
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
    list->DrawInstanced(6, drawCount, 0, 0);

    return true;
}

bool renderUiQuads(CommandContext* ctx,
                   const GpuUiQuadInstance* quads,
                   uint32_t count,
                   uint32_t width,
                   uint32_t height,
                   bool hasDepth) {
    if (!ctx || !ctx->commandList || !quads || count == 0) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    ID3D12PipelineState* pso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE batchDescGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE bindlessGpu{};
    uint32_t drawCount = 0;
    uint32_t instOffset = 0;
    bool useBindless = false;
    bool useUnivRs = false;
    ID3D12DescriptorHeap* bindlessHeap = nullptr;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return false;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;

        ensureWhiteTexUploadedLocked(ctx);

        UINT slot = gState.frameSlot % kFrameSlots;
        uint32_t remaining = gState.maxUiQuads - gState.uiInstCursor[slot];
        if (remaining == 0) {
            setErr("gpu_ui_text UI quad instance ring exhausted");
            return false;
        }

        drawCount = std::min(count, remaining);
        instOffset = gState.uiInstCursor[slot];
        gState.uiInstCursor[slot] += drawCount;
        gState.uiBatchCursor[slot] += 1;

        std::memcpy(gState.uiPtr[slot] + instOffset, quads,
            static_cast<size_t>(drawCount) * sizeof(GpuUiQuadInstance));

        rootSig = gState.uiRootSig.Get();
        useBindless = gState.useBindlessHeap;
        useUnivRs = gState.useUnivRootSig;
        bindlessHeap = useBindless ? scene::getBindlessHeap() : nullptr;
        pso = gState.uiPsos[hasDepth ? 1 : 0].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuUiTextFrameUniforms);
        batchDescGpu = descGpu(uiBatchDescBase(slot, 0));
        bindlessGpu = descGpu(kUiBindlessBase);
        gState.lastDispatchFence = std::max(
            gState.lastDispatchFence,
            dc.queueFenceValue.load(std::memory_order_acquire) + 1);
    }

    if (useBindless && bindlessHeap) {
        ID3D12DescriptorHeap* heaps[] = { bindlessHeap };
        list->SetDescriptorHeaps(1, heaps);
        ctx->drawHeapBound = false;
    } else {
        ensureDrawHeapBound(ctx);
    }
    // Targeted invalidation: IA VB/IB and OM targets stay intact.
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

    list->SetGraphicsRootSignature(rootSig);
    list->SetPipelineState(pso);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, static_cast<LONG>(width), static_cast<LONG>(height) };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    if (useUnivRs) {
        list->SetGraphicsRoot32BitConstant(0, instOffset, 0);
        list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, batchDescGpu);
        list->SetGraphicsRootDescriptorTable(4, bindlessGpu);
    } else {
        list->SetGraphicsRootConstantBufferView(0, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(1, batchDescGpu);
        list->SetGraphicsRootDescriptorTable(2, bindlessGpu);
        list->SetGraphicsRoot32BitConstant(3, instOffset, 0);
    }
    list->DrawInstanced(6, drawCount, 0, 0);

    return true;
}

}  // namespace dx12mc::gpu_ui_text
