// Stateless GPU-driven D3D12 weather (rain & snow columns) implementation for DirectXmod (MC 26.2).

#include "dx12_gpu_weather.h"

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

namespace dx12mc::gpu_weather {

using Microsoft::WRL::ComPtr;

namespace {

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------

static constexpr UINT kFrameSlots = 4;
static constexpr UINT kMaxBatchesPerFrame = 16;
static constexpr UINT kDescStride = 4;  // t0=columns, t1=weatherTex, t2=lightmap, slot3=spare
static constexpr UINT kTotalDescCount = kFrameSlots * kMaxBatchesPerFrame * kDescStride;  // 192
static constexpr UINT kMaxFrameCbvSlots = 64;

static constexpr UINT kDescColumns    = 0;  // t0
static constexpr UINT kDescWeatherTex = 1;  // t1
static constexpr UINT kDescLightmap   = 2;  // t2

// ---------------------------------------------------------------------------
// HLSL Shaders (vs_5_1 / ps_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

static const char* kWeatherShaderSrc = R"(
struct GpuWeatherColumn {
    float x, z;
    float yMin, yMax;
    float uOffset, vOffset;
    uint color;
    uint flags;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float time;
    float rainLevel;
    float alphaScale;
    uint flags;
    float camPosX;
    float camPosY;
    float camPosZ;
    float _pad;
};

StructuredBuffer<GpuWeatherColumn> gColumns : register(t0);
Texture2D gWeatherTex : register(t1);
Texture2D gLightmap : register(t2);

SamplerState gWeatherSampler  : register(s2);  // linear + wrap (universal RS s2)
SamplerState gLightmapSampler : register(s1);  // linear + clamp (universal RS s1)

static const uint kFrameFlipY = 1u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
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

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    // 2 triangles forming a vertical quad ribbon:
    //   x in [-0.5, +0.5] across column width, y in [0, 1] bottom->top
    static const float2 kCorners[6] = {
        float2(-0.5, 0.0),
        float2( 0.5, 0.0),
        float2( 0.5, 1.0),
        float2(-0.5, 0.0),
        float2( 0.5, 1.0),
        float2(-0.5, 1.0)
    };

    GpuWeatherColumn col = gColumns[iid];
    float2 corner = kCorners[vid];

    // Camera-facing horizontal billboard axis perpendicular to (col.x, col.z)
    float2 toCol = float2(col.x, col.z);
    float distSq = dot(toCol, toCol);
    float2 rightXZ = (distSq > 1e-6)
        ? (float2(-toCol.y, toCol.x) * rsqrt(distSq))
        : float2(1.0, 0.0);

    float relX = col.x + rightXZ.x * corner.x;
    float relZ = col.z + rightXZ.y * corner.x;
    float relY = lerp(col.yMin, col.yMax, corner.y);

    float4 clipPos = mul(float4(relX, relY, relZ, 1.0), viewProj);
    if ((flags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float u = (corner.x + 0.5) + col.uOffset;
    float v = (col.yMax - relY) * 0.25 + col.vOffset;

    VSOut o;
    o.pos = clipPos;
    o.uv = float2(u, v);
    o.color = unpackArgb8(col.color);
    return o;
}

float4 PSMain(VSOut i) : SV_TARGET {
    float4 col = gWeatherTex.Sample(gWeatherSampler, i.uv) * i.color;
    col.a *= alphaScale;
    // Skip ROP read-modify-write blending AND lightmap fetch on empty ribbon texels.
    if (col.a <= (1.0 / 255.0)) {
        discard;
    }
    // Sample sky light column (block=0, sky=15) so rain/snow tracks day/night cycle.
    // Falls back to 1x1 white texture (1,1,1) when lightmap is unbound.
    float3 lm = gLightmap.Sample(gLightmapSampler, float2(0.5 / 16.0, 15.5 / 16.0)).rgb;
    col.rgb *= lm;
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

    uint32_t maxColumns = kDefaultMaxColumns;
    UINT frameSlot = 0;

    UINT batchCursor[kFrameSlots] = {};
    uint32_t columnCursor[kFrameSlots] = {};
    UINT frameCbvCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    uint32_t lastFrameFlags = 0;

    // 0 = uninitialized, 1 = white fallback SRV, otherwise source cpuHandle.ptr.
    uint64_t cachedWeatherCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint64_t cachedLightmapCpu[kFrameSlots][kMaxBatchesPerFrame] = {};

    ComPtr<ID3D12RootSignature> rootSig;
    bool useUnivRootSig = false;
    bool useBindlessHeap = false;
    bool useSharedWhiteTex = false;
    // [hasDepth: 0,1][revZ: 0,1]
    ComPtr<ID3D12PipelineState> psos[2][2];

    ComPtr<ID3D12Resource> columnBuf[kFrameSlots];
    GpuWeatherColumn* columnPtr[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};

    // 1x1 white fallback Texture2D for null weather/lightmap handles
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
        h.ptr += static_cast<SIZE_T>(scene::kBindlessWeatherBase + index) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-weather] descCpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
        h.ptr += static_cast<UINT64>(scene::kBindlessWeatherBase + index) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-weather] descGpu called without scene bindlessHeap\n");
    }
    return {};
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
            setErr("dx12_scene universal root signature unavailable for gpu_weather");
            return false;
        }
        gState.rootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
        return true;
    }
    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = 3;  // t0=columns, t1=weatherTex, t2=lightmap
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
    // s0: point + wrap (crisp pixel-art rain/snow matching vanilla MC)
    samplers[0].Filter = D3D12_FILTER_MIN_MAG_MIP_POINT;
    samplers[0].AddressU = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[0].AddressV = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[0].AddressW = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[0].MipLODBias = 0.0f;
    samplers[0].MaxAnisotropy = 1;
    samplers[0].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[0].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[0].MinLOD = 0.0f;
    samplers[0].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[0].ShaderRegister = 0;
    samplers[0].RegisterSpace = 0;
    samplers[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    // s1: linear + clamp (lightmap)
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
        setErr("CreateRootSignature failed for gpu_weather");
        return false;
    }
    return true;
}

bool createPsosLocked(ID3D12Device* dev) {
    ComPtr<ID3DBlob> vs = compileShader(kWeatherShaderSrc, "VSMain", "vs_5_1", "gpu_weather_vs_v3");
    if (!vs) return false;
    ComPtr<ID3DBlob> ps = compileShader(kWeatherShaderSrc, "PSMain", "ps_5_1", "gpu_weather_ps_v3");
    if (!ps) return false;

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
            rt0.BlendEnable = TRUE;
            rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
            rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
            rt0.BlendOp = D3D12_BLEND_OP_ADD;
            rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
            rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
            rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;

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
                gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
            }

            static const char kWeatherRsId[] = "gpu_weather_v3";
            const uint32_t weatherVariant = static_cast<uint32_t>((hd << 1) | rz);
            const psocache::Key128 weatherKey = psocache::computeGraphicsPsoKey(
                gpsd, kWeatherRsId, sizeof(kWeatherRsId) - 1, weatherVariant);
            HRESULT hr = psocache::getOrCreateGraphicsPso(
                dev, weatherKey, gpsd, IID_PPV_ARGS(&gState.psos[hd][rz]));
            if (FAILED(hr)) {
                setErr("CreateGraphicsPipelineState failed for gpu_weather");
                return false;
            }
        }
    }
    return true;
}

void shutdownLocked() {
    gState.ready = false;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.columnBuf[s] && gState.columnPtr[s]) {
            gState.columnBuf[s]->Unmap(0, nullptr);
        }
        gState.columnPtr[s] = nullptr;
        gState.columnBuf[s].Reset();

        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) {
            gState.frameUniformBuf[s]->Unmap(0, nullptr);
        }
        gState.frameUniformPtr[s] = nullptr;
        gState.frameUniformBuf[s].Reset();

        gState.batchCursor[s] = 0;
        gState.columnCursor[s] = 0;
        gState.frameCbvCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0;
        for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
            gState.cachedWeatherCpu[s][b] = 0;
            gState.cachedLightmapCpu[s][b] = 0;
        }
    }

    for (int hd = 0; hd < 2; ++hd) {
        for (int rz = 0; rz < 2; ++rz) {
            gState.psos[hd][rz].Reset();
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
}

}  // namespace

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxColumns) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device is not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    gState.maxColumns = (maxColumns > 0) ? maxColumns : kDefaultMaxColumns;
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
            fprintf(stderr, "[dx12-weather] dx12_scene bindlessHeap unavailable\n");
        }
        setErr("dx12_scene bindlessHeap unavailable for gpu_weather");
        return false;
    }

    // 2. Root signature & PSO matrix
    if (!createRootSignatureLocked(dev) || !createPsosLocked(dev)) {
        shutdownLocked();
        return false;
    }

    // 3. Per-frame UPLOAD buffers (column ring + frame CBV ring)
    const UINT64 colBytes = static_cast<UINT64>(gState.maxColumns) * sizeof(GpuWeatherColumn);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuWeatherFrameUniforms);

    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.columnBuf[s] = createUploadBuffer(dev, colBytes);
        if (!gState.columnBuf[s]) {
            setErr("Failed to create gpu_weather column upload buffer");
            shutdownLocked();
            return false;
        }
        void* mapped = nullptr;
        D3D12_RANGE readRange{ 0, 0 };
        if (FAILED(gState.columnBuf[s]->Map(0, &readRange, &mapped)) || !mapped) {
            setErr("Failed to map gpu_weather column upload buffer");
            shutdownLocked();
            return false;
        }
        gState.columnPtr[s] = static_cast<GpuWeatherColumn*>(mapped);

        gState.frameUniformBuf[s] = createUploadBuffer(dev, cbvBytes);
        if (!gState.frameUniformBuf[s]) {
            setErr("Failed to create gpu_weather frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        void* cbvMapped = nullptr;
        if (FAILED(gState.frameUniformBuf[s]->Map(0, &readRange, &cbvMapped)) || !cbvMapped) {
            setErr("Failed to map gpu_weather frame uniform upload buffer");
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
            setErr("Failed to create gpu_weather white fallback texture");
            shutdownLocked();
            return false;
        }

        gState.whiteUploadBuf = createUploadBuffer(dev, D3D12_TEXTURE_DATA_PITCH_ALIGNMENT);
        if (!gState.whiteUploadBuf) {
            setErr("Failed to create gpu_weather white upload buffer");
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

    gState.ready = true;
    static bool sLoggedInit = false;
    if (!sLoggedInit) {
        sLoggedInit = true;
        std::fprintf(stderr,
            "[dx12-weather] initialized: univRootSig=%d bindlessHeap=%d sharedWhiteTex=%d base=%u\n",
            gState.useUnivRootSig ? 1 : 0,
            gState.useBindlessHeap ? 1 : 0,
            gState.useSharedWhiteTex ? 1 : 0,
            scene::kBindlessWeatherBase);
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
    gState.columnCursor[s] = 0;
    gState.frameCbvCursor[s] = 0;
    gState.activeFrameCbvSlot[s] = 0;
}

bool setFrameUniforms(CommandContext* /*ctx*/, const GpuWeatherFrameUniforms& u) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    UINT slot = gState.frameSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameCbvCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_weather frame CBV ring exhausted");
        return false;
    }
    gState.frameCbvCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuWeatherFrameUniforms);
    std::memcpy(dst, &u, sizeof(GpuWeatherFrameUniforms));
    gState.lastFrameFlags = u.flags;
    return true;
}

bool renderColumns(CommandContext* ctx,
                   const GpuWeatherColumn* cols,
                   uint32_t count,
                   Dx12Object* weatherTex,
                   Dx12Object* lightmapTex,
                   bool hasDepth,
                   bool /*flipY*/,
                   uint32_t width,
                   uint32_t height) {
    if (!ctx || !ctx->commandList || !cols || count == 0) return false;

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
        UINT batchIdx = gState.batchCursor[slot];
        if (batchIdx >= kMaxBatchesPerFrame) {
            setErr("gpu_weather batch descriptor pool exhausted for frame slot");
            return false;
        }
        uint32_t remaining = gState.maxColumns - gState.columnCursor[slot];
        if (remaining == 0) {
            setErr("gpu_weather column ring exhausted for frame slot");
            return false;
        }

        drawCount = std::min(count, remaining);
        uint32_t colOffset = gState.columnCursor[slot];
        gState.columnCursor[slot] += drawCount;
        gState.batchCursor[slot] = batchIdx + 1;

        std::memcpy(gState.columnPtr[slot] + colOffset, cols,
            static_cast<size_t>(drawCount) * sizeof(GpuWeatherColumn));

        D3D12_RESOURCE_BARRIER barriers[2];
        UINT bCount = 0;
        if (weatherTex && weatherTex->sourceTexture && weatherTex->sourceTexture->resource) {
            appendTransition(ctx, weatherTex->sourceTexture->resource.Get(),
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

        UINT base = batchDescBase(slot, batchIdx);

        // t0: StructuredBuffer<GpuWeatherColumn> slice for this batch
        D3D12_SHADER_RESOURCE_VIEW_DESC colSrv{};
        colSrv.Format = DXGI_FORMAT_UNKNOWN;
        colSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        colSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        colSrv.Buffer.FirstElement = colOffset;
        colSrv.Buffer.NumElements = drawCount;
        colSrv.Buffer.StructureByteStride = sizeof(GpuWeatherColumn);
        dev->CreateShaderResourceView(gState.columnBuf[slot].Get(), &colSrv,
            descCpu(base + kDescColumns));

        // t1: weather Texture2D (rain.png / snow.png), cached per slot/batch
        const uint64_t weatherKey = (weatherTex && weatherTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(weatherTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedWeatherCpu[slot][batchIdx] != weatherKey) {
            if (weatherKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescWeatherTex), weatherTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescWeatherTex));
            }
            gState.cachedWeatherCpu[slot][batchIdx] = weatherKey;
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

        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;

        rootSig = gState.rootSig.Get();
        useBindless = gState.useBindlessHeap;
        useUnivRs = gState.useUnivRootSig;
        bindlessHeap = useBindless ? scene::getBindlessHeap() : nullptr;
        pso = gState.psos[hdIdx][rzIdx].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuWeatherFrameUniforms);
        batchDescGpu = descGpu(base);
    }

    // Lock-free command recording: targeted invalidation.
    if (useBindless && bindlessHeap) {
        ID3D12DescriptorHeap* heaps[] = { bindlessHeap };
        list->SetDescriptorHeaps(1, heaps);
        ctx->drawHeapBound = false;
    } else {
        ensureDrawHeapBound(ctx);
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

}  // namespace dx12mc::gpu_weather
