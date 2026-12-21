// GPU-instanced, vertex-pulling D3D12 dropped-item engine implementation
// for DirectXmod (MC 26.2).

#include "dx12_gpu_items.h"

#include "dx12_device.h"
#include "dx12_pending_ranges.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <d3dcompiler.h>
#include <wrl/client.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace dx12mc::gpu_items {

using Microsoft::WRL::ComPtr;

namespace {

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------

static constexpr UINT kFrameSlots = 4;
static constexpr UINT kStagingSlotBytes = 4 * 1024 * 1024;  // 4 MB per staging slot
static constexpr uint64_t kOverflowPoolMaxBytes = 32ull * 1024 * 1024;  // 32 MB pooled overflow cap
static constexpr UINT kMaxBatchesPerFrame = 32;
static constexpr UINT kDescStride = 8;  // t0=instances, t1=verts, t2=indices, t3=atlas/glint, t4=lightmap
static constexpr UINT kTotalDescCount = kFrameSlots * kMaxBatchesPerFrame * kDescStride;  // 1024
static_assert(kTotalDescCount <= scene::kBindlessItemsCount, "gpu_items exceeds scene bindlessHeap partition");
static constexpr UINT kMaxFrameCbvSlots = 32;

static constexpr UINT kDescInstances = 0;  // t0
static constexpr UINT kDescVertices  = 1;  // t1
static constexpr UINT kDescIndices   = 2;  // t2
static constexpr UINT kDescAtlas     = 3;  // t3
static constexpr UINT kDescLightmap  = 4;  // t4

static constexpr int kPassCount = 4;

// Vertex-pulling bucket limits (indices per item instance)
static constexpr uint32_t kPullBucket36  = 36;
static constexpr uint32_t kPullBucket96  = 96;
static constexpr uint32_t kPullBucket256 = 256;

// Combined read states so vertex-pulling (SRV) and mega-item fallback (IA) share zero barriers.
static constexpr D3D12_RESOURCE_STATES kVertexArenaReadState =
    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
    D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER;
static constexpr D3D12_RESOURCE_STATES kIndexArenaReadState =
    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
    D3D12_RESOURCE_STATE_INDEX_BUFFER;

// ---------------------------------------------------------------------------
// HLSL Shaders (vs_5_1 / ps_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

static const char* kItemShaderSrc = R"(
struct GpuItemVertex {
    float px;
    float py;
    float pz;
    float u;
    float v;
    uint packedNormal;
    uint color;
    uint _reserved;
};

struct GpuItemInstance {
    float4 m0;
    float4 m1;
    float4 m2;
    uint tintColor;
    uint lightOverlay;
    uint flags;
    uint baseIndex;
    uint indexCount;
    int baseVertex;
    uint _pad0;
    uint _pad1;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 lightDir0;
    float4 lightDir1;
    float4 glintTransform;  // xy = offset, zw = scale
    float alphaCutoff;
    uint frameFlags;
    uint2 _padFrame;
};

cbuffer DrawConst : register(b1) {
    uint baseInstance;
};

StructuredBuffer<GpuItemInstance> gInstances : register(t0, space0);
StructuredBuffer<GpuItemVertex> gVertices    : register(t1, space0);
StructuredBuffer<uint> gIndices              : register(t2, space0);
Texture2D gAtlas                             : register(t3, space0);
Texture2D gLightmap                          : register(t4, space0);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);
SamplerState gWrapSampler   : register(s2);

static const uint kFrameFlipY = 1u;

struct VSIn {
    float3 pos    : POSITION;
    float2 uv     : TEXCOORD0;
    float4 normal : NORMAL;
    float4 color  : COLOR0;
};

struct VSOut {
    float4 pos     : SV_POSITION;
    float2 uv      : TEXCOORD0;
    float2 lmUv    : TEXCOORD1;
    float4 color   : COLOR0;
    float  itemLit : TEXCOORD2;
    nointerpolation float4 ovOverlay : TEXCOORD3;
};

// ARGB8 (0xAARRGGBB)
float4 unpackArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

// RGBA8 (R | G<<8 | B<<16 | A<<24)
float4 unpackRgba8(uint c) {
    return float4(
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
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

VSOut evalItemVertex(GpuItemInstance inst, float3 lp, float2 uv, float3 ln, float4 vtxColor) {
    VSOut o;
    float3 relPos = float3(
        dot(inst.m0.xyz, lp) + inst.m0.w,
        dot(inst.m1.xyz, lp) + inst.m1.w,
        dot(inst.m2.xyz, lp) + inst.m2.w
    );

    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if ((frameFlags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float3 wn = float3(
        dot(inst.m0.xyz, ln),
        dot(inst.m1.xyz, ln),
        dot(inst.m2.xyz, ln)
    );
    float wnLenSq = dot(wn, wn);
    wn = (wnLenSq > 1e-8) ? (wn * rsqrt(wnLenSq)) : float3(0.0, 1.0, 0.0);

    float l0 = max(0.0, dot(wn, lightDir0.xyz));
    float l1 = max(0.0, dot(wn, lightDir1.xyz));
    float itemLit = min(1.0, (l0 + l1) * 0.6 + 0.4);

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

    o.pos = clipPos;
    o.uv = uv;
    o.lmUv = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.color = vtxColor * unpackArgb8(inst.tintColor);
    o.itemLit = itemLit;
    o.ovOverlay = ovOverlay;
    return o;
}

VSOut VSMainPull(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    GpuItemInstance inst = gInstances[baseInstance + iid];
    if (vid >= inst.indexCount) {
        // Quiet NaN discards padded bucket vertices without clip artifacts.
        float nanVal = asfloat(0x7fc00000u);
        VSOut o;
        o.pos = float4(nanVal, nanVal, nanVal, 1.0);
        o.uv = float2(0.0, 0.0);
        o.lmUv = float2(0.0, 0.0);
        o.color = float4(0.0, 0.0, 0.0, 0.0);
        o.itemLit = 0.0;
        o.ovOverlay = float4(0.0, 0.0, 0.0, 0.0);
        return o;
    }

    uint localIdx = gIndices[inst.baseIndex + vid];
    uint vIdx = (uint)(inst.baseVertex + (int)localIdx);
    GpuItemVertex v = gVertices[vIdx];
    return evalItemVertex(
        inst,
        float3(v.px, v.py, v.pz),
        float2(v.u, v.v),
        unpackSnorm8Normal(v.packedNormal),
        unpackRgba8(v.color)
    );
}

VSOut VSMainMega(VSIn input) {
    GpuItemInstance inst = gInstances[baseInstance];
    return evalItemVertex(inst, input.pos, input.uv, input.normal.xyz, input.color);
}

float4 applyOverlayAndLight(float4 col, VSOut i) {
    col.rgb = lerp(col.rgb, i.ovOverlay.rgb, i.ovOverlay.a);
    float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
    col.rgb *= lm * i.itemLit;
    return col;
}

float4 PSMainOpaque(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    return applyOverlayAndLight(col, i);
}

float4 PSMainCutout(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    if (col.a < alphaCutoff) {
        discard;
    }
    return applyOverlayAndLight(col, i);
}

float4 PSMainTranslucent(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    return applyOverlayAndLight(col, i);
}

float4 PSMainGlint(VSOut i) : SV_TARGET {
    float2 gScale = (glintTransform.z != 0.0 || glintTransform.w != 0.0)
        ? glintTransform.zw
        : float2(1.0, 1.0);
    float2 gUv = i.uv * gScale + glintTransform.xy;
    float4 tex = gAtlas.Sample(gWrapSampler, gUv);
    return tex * i.color;
}
)";

// ---------------------------------------------------------------------------
// Internal Types & State
// ---------------------------------------------------------------------------

struct FreeBlock {
    uint32_t offset = 0;
    uint32_t count = 0;
};

struct DeferredRangeFree {
    uint64_t fenceValue = 0;
    uint32_t offset = 0;
    uint32_t count = 0;
};

struct PendingCopy {
    ID3D12Resource* src = nullptr;
    uint64_t srcOffset = 0;
    ID3D12Resource* dst = nullptr;
    uint64_t dstOffset = 0;
    uint64_t byteCount = 0;
};

struct OverflowBuffer {
    ComPtr<ID3D12Resource> res;
    void* mapped = nullptr;
    uint64_t size = 0;
};

struct State {
    std::mutex mutex;
    bool ready = false;
    std::string lastError;

    uint32_t maxVerts = kDefaultMaxVerts;
    uint32_t maxIndices = kDefaultMaxIndices;
    uint32_t maxInstances = kDefaultMaxInstances;

    UINT frameSlot = 0;
    uint64_t slotPendingFence[kFrameSlots] = {};

    // Persistent geometry arena (DEFAULT heap)
    ComPtr<ID3D12Resource> vertexArena;
    ComPtr<ID3D12Resource> indexArena;
    D3D12_RESOURCE_STATES vertexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES indexState = D3D12_RESOURCE_STATE_COMMON;
    std::vector<FreeBlock> vertFreeList;
    std::vector<FreeBlock> idxFreeList;
    std::vector<DeferredRangeFree> vertDeferredFrees;
    std::vector<DeferredRangeFree> idxDeferredFrees;
    uint32_t usedVerts = 0;
    uint32_t usedIndices = 0;

    // 3-slot upload staging ring for mesh uploads
    ComPtr<ID3D12Resource> stagingRing[kFrameSlots];
    uint8_t* stagingPtr[kFrameSlots] = {};
    uint64_t stagingCursor[kFrameSlots] = {};
    std::vector<OverflowBuffer> overflow[kFrameSlots];
    std::vector<OverflowBuffer> overflowPool;
    uint64_t overflowPoolBytes = 0;
    std::vector<PendingCopy> pendingCopies;

    // Per-frame instance & CBV rings
    ComPtr<ID3D12Resource> instanceBuf[kFrameSlots];
    GpuItemInstance* instancePtr[kFrameSlots] = {};
    uint32_t instanceCursor[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    UINT frameCbvCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    uint32_t lastFrameFlags = 0;

    // Batch descriptor cursor
    UINT batchCursor[kFrameSlots] = {};
    // 0 = uninitialized, 1 = white fallback SRV, otherwise source cpuHandle.ptr.
    uint64_t cachedAtlasCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint64_t cachedLightmapCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    PendingRanges pendingUploadRanges[kFrameSlots];

    // Reusable CPU scratch vectors for bucketing outside write-combined UPLOAD memory
    std::vector<GpuItemInstance> bucket36;
    std::vector<GpuItemInstance> bucket96;
    std::vector<GpuItemInstance> bucket256;
    std::vector<GpuItemInstance> bucketMega;

    // Root signature & PSO matrix
    bool useUnivRootSig = false;
    bool useBindlessHeap = false;
    bool useSharedWhiteTex = false;
    ComPtr<ID3D12RootSignature> rootSig;
    // [pass: 0=opaque,1=cutout,2=translucent,3=glint][hasDepth: 0,1][revZ: 0,1][mode: 0=pull,1=mega]
    ComPtr<ID3D12PipelineState> psos[kPassCount][2][2][2];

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

uint64_t alignUp(uint64_t v, uint64_t a) {
    return (v + (a - 1)) & ~(a - 1);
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

ComPtr<ID3D12Resource> createBuffer(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
                                    UINT64 byteSize, D3D12_RESOURCE_STATES initState) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;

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
            initState, nullptr, IID_PPV_ARGS(&res)))) {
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
        h.ptr += static_cast<SIZE_T>(scene::kBindlessItemsBase + index) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-items] descCpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
        h.ptr += static_cast<UINT64>(scene::kBindlessItemsBase + index) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-items] descGpu called without scene bindlessHeap\n");
    }
    return {};
}

bool ensureItemsHeapBound(CommandContext* ctx) {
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

UINT batchDescBase(UINT slot, UINT batchIdx) {
    return ((slot % kFrameSlots) * kMaxBatchesPerFrame + (batchIdx % kMaxBatchesPerFrame)) * kDescStride;
}

void ensureWhiteTexUploadedLocked(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return;
    if (gState.useSharedWhiteTex) {
        scene::ensureWhiteTexUploaded(ctx->commandList);
        gState.whiteTexUploaded = true;
        return;
    }
    if (gState.whiteTexUploaded || !gState.whiteTex || !gState.whiteUploadBuf) {
        return;
    }
    ID3D12GraphicsCommandList* list = ctx->commandList;

    transitionRes(list, gState.whiteTex.Get(), gState.whiteTexState, D3D12_RESOURCE_STATE_COPY_DEST);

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

    transitionRes(list, gState.whiteTex.Get(), gState.whiteTexState, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    gState.whiteTexUploaded = true;
}

// ---------------------------------------------------------------------------
// Free-list Arena Allocator Helpers (matches dx12_gpu_entities pattern)
// ---------------------------------------------------------------------------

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
                             uint32_t& usedCount,
                             uint64_t completed) {
    if (deferred.empty()) return;
    size_t write = 0;
    bool reclaimedAny = false;
    for (size_t i = 0; i < deferred.size(); ++i) {
        const DeferredRangeFree& df = deferred[i];
        if (completed >= df.fenceValue) {
            freeList.push_back({ df.offset, df.count });
            usedCount = (usedCount >= df.count) ? (usedCount - df.count) : 0u;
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
    if (gState.vertDeferredFrees.empty() && gState.idxDeferredFrees.empty()) return;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    reclaimRangeFreesLocked(gState.vertFreeList, gState.vertDeferredFrees, gState.usedVerts, completed);
    reclaimRangeFreesLocked(gState.idxFreeList, gState.idxDeferredFrees, gState.usedIndices, completed);
}

bool allocFromFreeList(std::vector<FreeBlock>& list, uint32_t count,
                       uint32_t& usedCount, uint32_t* outOffset) {
    if (count == 0) {
        *outOffset = 0;
        return true;
    }
    for (size_t i = 0; i < list.size(); ++i) {
        if (list[i].count >= count) {
            *outOffset = list[i].offset;
            list[i].offset += count;
            list[i].count -= count;
            if (list[i].count == 0) {
                list.erase(list.begin() + static_cast<ptrdiff_t>(i));
            }
            usedCount += count;
            return true;
        }
    }
    return false;
}

bool ensureStagingSlotAllocatedLocked(UINT slot) {
    if (slot >= kFrameSlots) return false;
    if (gState.stagingRing[slot] && gState.stagingPtr[slot]) return true;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    gState.stagingRing[slot] = createBuffer(dc.device.Get(), D3D12_HEAP_TYPE_UPLOAD,
        kStagingSlotBytes, D3D12_RESOURCE_STATE_GENERIC_READ);
    if (!gState.stagingRing[slot]) return false;
    void* stgMapped = nullptr;
    D3D12_RANGE zeroRange{ 0, 0 };
    if (FAILED(gState.stagingRing[slot]->Map(0, &zeroRange, &stgMapped)) || !stgMapped) {
        gState.stagingRing[slot].Reset();
        gState.stagingPtr[slot] = nullptr;
        setErr("Failed to map gpu_items staging upload buffer");
        return false;
    }
    gState.stagingPtr[slot] = static_cast<uint8_t*>(stgMapped);
    gState.stagingCursor[slot] = 0;
    return true;
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
                      ID3D12Resource*& outRes, uint64_t& outOffset) {
    if (!data || size == 0) return false;
    UINT slot = gState.frameSlot % kFrameSlots;
    if (size <= kStagingSlotBytes && !gState.stagingPtr[slot]) {
        ensureStagingSlotAllocatedLocked(slot);
    }
    uint64_t aligned = alignUp(gState.stagingCursor[slot], align);

    if (aligned + size <= kStagingSlotBytes && gState.stagingPtr[slot]) {
        std::memcpy(gState.stagingPtr[slot] + aligned, data, size);
        gState.stagingCursor[slot] = aligned + size;
        outRes = gState.stagingRing[slot].Get();
        outOffset = aligned;
        return true;
    }

    // Overflow upload buffer: reuse best-fit pooled buffer before allocating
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
        OverflowBuffer reused = std::move(gState.overflowPool[bestIdx]);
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
    ComPtr<ID3D12Resource> ob = createBuffer(dc.device.Get(), D3D12_HEAP_TYPE_UPLOAD,
        allocSize, D3D12_RESOURCE_STATE_GENERIC_READ);
    if (!ob) return false;
    void* mapped = nullptr;
    D3D12_RANGE zero{ 0, 0 };
    if (FAILED(ob->Map(0, &zero, &mapped)) || !mapped) return false;
    std::memcpy(mapped, data, size);
    outRes = ob.Get();
    outOffset = 0;
    gState.overflow[slot].push_back({ std::move(ob), mapped, allocSize });
    return true;
}

// ---------------------------------------------------------------------------
// Root Signature & PSO Creation
// ---------------------------------------------------------------------------

bool createRootSignatureLocked(ID3D12Device* dev) {
    if (gState.useUnivRootSig) {
        ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
        if (!sRootSig) {
            setErr("dx12_scene universal root signature unavailable for gpu_items");
            return false;
        }
        gState.rootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
        return true;
    }
    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = 5;  // t0=instances, t1=verts, t2=indices, t3=atlas/glint, t4=lightmap
    srvRange.BaseShaderRegister = 0;
    srvRange.RegisterSpace = 0;
    srvRange.OffsetInDescriptorsFromTableStart = 0;

    D3D12_ROOT_PARAMETER params[3] = {};
    // param 0: b0 FrameCB
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params[0].Descriptor.ShaderRegister = 0;
    params[0].Descriptor.RegisterSpace = 0;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // param 1: b1 DrawConst (1 DWORD: baseInstance)
    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[1].Constants.ShaderRegister = 1;
    params[1].Constants.RegisterSpace = 0;
    params[1].Constants.Num32BitValues = 1;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_VERTEX;

    // param 2: SRV table t0..t4
    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[2].DescriptorTable.NumDescriptorRanges = 1;
    params[2].DescriptorTable.pDescriptorRanges = &srvRange;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    D3D12_STATIC_SAMPLER_DESC samplers[3] = {};
    // s0: point + clamp (atlas)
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

    // s2: linear + wrap (glint)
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
    rsd.NumParameters = 3;
    rsd.pParameters = params;
    rsd.NumStaticSamplers = 3;
    rsd.pStaticSamplers = samplers;
    rsd.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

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
        setErr("CreateRootSignature failed for gpu_items");
        return false;
    }
    return true;
}

bool createPsosLocked(ID3D12Device* dev) {
    ComPtr<ID3DBlob> vsPull = compileShader(kItemShaderSrc, "VSMainPull", "vs_5_1", "gpu_items_vs_pull");
    if (!vsPull) return false;
    ComPtr<ID3DBlob> vsMega = compileShader(kItemShaderSrc, "VSMainMega", "vs_5_1", "gpu_items_vs_mega");
    if (!vsMega) return false;

    ComPtr<ID3DBlob> psBlobs[kPassCount];
    psBlobs[kPassOpaque]      = compileShader(kItemShaderSrc, "PSMainOpaque",      "ps_5_1", "gpu_items_ps_opaque");
    psBlobs[kPassCutout]      = compileShader(kItemShaderSrc, "PSMainCutout",      "ps_5_1", "gpu_items_ps_cutout");
    psBlobs[kPassTranslucent] = compileShader(kItemShaderSrc, "PSMainTranslucent", "ps_5_1", "gpu_items_ps_translucent");
    psBlobs[kPassGlint]       = compileShader(kItemShaderSrc, "PSMainGlint",       "ps_5_1", "gpu_items_ps_glint");
    for (int p = 0; p < kPassCount; ++p) {
        if (!psBlobs[p]) return false;
    }

    static const D3D12_INPUT_ELEMENT_DESC kMegaInputLayout[] = {
        { "POSITION", 0, DXGI_FORMAT_R32G32B32_FLOAT, 0, 0,  D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "TEXCOORD", 0, DXGI_FORMAT_R32G32_FLOAT,    0, 12, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "NORMAL",   0, DXGI_FORMAT_R8G8B8A8_SNORM,  0, 20, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "COLOR",    0, DXGI_FORMAT_R8G8B8A8_UNORM,  0, 24, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
    };

    for (int p = 0; p < kPassCount; ++p) {
        const bool isTranslucent = (p == kPassTranslucent);
        const bool isGlint = (p == kPassGlint);

        for (int hd = 0; hd < 2; ++hd) {
            const bool hasDepth = (hd == 1);
            for (int rz = 0; rz < 2; ++rz) {
                const bool revZ = (rz == 1);
                for (int mode = 0; mode < 2; ++mode) {
                    const bool isMega = (mode == 1);

                    D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                    gpsd.pRootSignature = gState.rootSig.Get();
                    gpsd.VS = isMega
                        ? D3D12_SHADER_BYTECODE{ vsMega->GetBufferPointer(), vsMega->GetBufferSize() }
                        : D3D12_SHADER_BYTECODE{ vsPull->GetBufferPointer(), vsPull->GetBufferSize() };
                    gpsd.PS = { psBlobs[p]->GetBufferPointer(), psBlobs[p]->GetBufferSize() };
                    if (isMega) {
                        gpsd.InputLayout = { kMegaInputLayout, _countof(kMegaInputLayout) };
                    }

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
                    if (isTranslucent) {
                        rt0.BlendEnable = TRUE;
                        rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                        rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                        rt0.BlendOp = D3D12_BLEND_OP_ADD;
                        rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
                        rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                        rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                    } else if (isGlint) {
                        rt0.BlendEnable = TRUE;
                        rt0.SrcBlend = D3D12_BLEND_SRC_COLOR;
                        rt0.DestBlend = D3D12_BLEND_ONE;
                        rt0.BlendOp = D3D12_BLEND_OP_ADD;
                        rt0.SrcBlendAlpha = D3D12_BLEND_ZERO;
                        rt0.DestBlendAlpha = D3D12_BLEND_ONE;
                        rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                    } else {
                        rt0.BlendEnable = FALSE;
                    }

                    if (hasDepth) {
                        gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                        gpsd.DepthStencilState.DepthEnable = TRUE;
                        if (isGlint) {
                            gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                            gpsd.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_EQUAL;
                        } else if (isTranslucent) {
                            gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                            gpsd.DepthStencilState.DepthFunc = revZ
                                ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                                : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                        } else {
                            gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ALL;
                            gpsd.DepthStencilState.DepthFunc = revZ
                                ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                                : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                        }
                    } else {
                        gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                        gpsd.DepthStencilState.DepthEnable = FALSE;
                        gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                    }

                    static const char kItemsRsId[] = "gpu_items_v3";
                    const uint32_t itemVariant = static_cast<uint32_t>((p << 3) | (hd << 2) | (rz << 1) | mode);
                    const psocache::Key128 itemKey = psocache::computeGraphicsPsoKey(
                        gpsd, kItemsRsId, sizeof(kItemsRsId) - 1, itemVariant);
                    HRESULT hr = psocache::getOrCreateGraphicsPso(
                        dev, itemKey, gpsd, IID_PPV_ARGS(&gState.psos[p][hd][rz][mode]));
                    if (FAILED(hr)) {
                        setErr("CreateGraphicsPipelineState failed for gpu_items");
                        return false;
                    }
                }
            }
        }
    }
    return true;
}

void shutdownLocked() {
    gState.ready = false;

    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.stagingRing[s] && gState.stagingPtr[s]) {
            gState.stagingRing[s]->Unmap(0, nullptr);
        }
        gState.stagingPtr[s] = nullptr;
        gState.stagingRing[s].Reset();
        gState.stagingCursor[s] = 0;

        for (auto& ob : gState.overflow[s]) {
            if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
        }
        gState.overflow[s].clear();

        if (gState.instanceBuf[s] && gState.instancePtr[s]) {
            gState.instanceBuf[s]->Unmap(0, nullptr);
        }
        gState.instancePtr[s] = nullptr;
        gState.instanceBuf[s].Reset();
        gState.instanceCursor[s] = 0;

        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) {
            gState.frameUniformBuf[s]->Unmap(0, nullptr);
        }
        gState.frameUniformPtr[s] = nullptr;
        gState.frameUniformBuf[s].Reset();
        gState.frameCbvCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0;

        gState.batchCursor[s] = 0;
        gState.slotPendingFence[s] = 0;
        gState.pendingUploadRanges[s].clear();
        for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
            gState.cachedAtlasCpu[s][b] = 0;
            gState.cachedLightmapCpu[s][b] = 0;
        }
    }
    for (auto& ob : gState.overflowPool) {
        if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
    }
    gState.overflowPool.clear();
    gState.overflowPoolBytes = 0;

    gState.pendingCopies.clear();
    gState.vertFreeList.clear();
    gState.idxFreeList.clear();
    gState.vertDeferredFrees.clear();
    gState.idxDeferredFrees.clear();
    gState.usedVerts = 0;
    gState.usedIndices = 0;

    gState.vertexArena.Reset();
    gState.indexArena.Reset();
    gState.vertexState = D3D12_RESOURCE_STATE_COMMON;
    gState.indexState = D3D12_RESOURCE_STATE_COMMON;

    for (int p = 0; p < kPassCount; ++p) {
        for (int hd = 0; hd < 2; ++hd) {
            for (int rz = 0; rz < 2; ++rz) {
                for (int mode = 0; mode < 2; ++mode) {
                    gState.psos[p][hd][rz][mode].Reset();
                }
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
}

void writeBatchDescriptorsLocked(ID3D12Device* dev, UINT slot, UINT batchIdx, UINT base,
                                 ID3D12Resource* instBuf, uint32_t instOffset, uint32_t instCount,
                                 Dx12Object* atlasTex, Dx12Object* lightmapTex) {
    // t0: StructuredBuffer<GpuItemInstance>
    D3D12_SHADER_RESOURCE_VIEW_DESC instSrv{};
    instSrv.Format = DXGI_FORMAT_UNKNOWN;
    instSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    instSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    instSrv.Buffer.FirstElement = instOffset;
    instSrv.Buffer.NumElements = instCount;
    instSrv.Buffer.StructureByteStride = sizeof(GpuItemInstance);
    dev->CreateShaderResourceView(instBuf, &instSrv, descCpu(base + kDescInstances));

    // t1 (vertexArena) and t2 (indexArena) SRVs are cached statically in init().

    // t3: atlas or glint Texture2D, cached per slot/batch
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

    // t4: lightmap Texture2D, cached per slot/batch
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
}

}  // namespace

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxVerts, uint32_t maxIndices, uint32_t maxInstances) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device is not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    gState.maxVerts = (maxVerts > 0) ? maxVerts : kDefaultMaxVerts;
    gState.maxIndices = (maxIndices > 0) ? maxIndices : kDefaultMaxIndices;
    gState.maxInstances = (maxInstances > 0) ? maxInstances : kDefaultMaxInstances;
    gState.lastError.clear();

    // 0. Lazily initialize dx12_scene shared core (root sig, bindlessHeap, whiteTex).
    scene::ensureSharedCore();
    gState.useUnivRootSig = scene::isSharedCoreReady() && (scene::getUniversalRootSignature() != nullptr);
    gState.useBindlessHeap = scene::isSharedCoreReady() && (scene::getBindlessHeap() != nullptr);
    gState.useSharedWhiteTex = scene::isSharedCoreReady() && (scene::getWhiteTex() != nullptr);

    // 1. Verify SHADER_VISIBLE scene bindlessHeap
    if (!gState.useBindlessHeap || !scene::getBindlessHeap()) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-items] dx12_scene bindlessHeap unavailable\n");
        }
        setErr("dx12_scene bindlessHeap not initialized");
        shutdownLocked();
        return false;
    }

    // 2. Root signature & PSO matrix
    if (!createRootSignatureLocked(dev) || !createPsosLocked(dev)) {
        shutdownLocked();
        return false;
    }

    // 3. Persistent geometry arena (DEFAULT heap)
    const UINT64 vtxArenaBytes = static_cast<UINT64>(gState.maxVerts) * sizeof(GpuItemVertex);
    const UINT64 idxArenaBytes = static_cast<UINT64>(gState.maxIndices) * sizeof(uint32_t);
    gState.vertexArena = createBuffer(dev, D3D12_HEAP_TYPE_DEFAULT, vtxArenaBytes, D3D12_RESOURCE_STATE_COMMON);
    gState.indexArena = createBuffer(dev, D3D12_HEAP_TYPE_DEFAULT, idxArenaBytes, D3D12_RESOURCE_STATE_COMMON);
    if (!gState.vertexArena || !gState.indexArena) {
        setErr("Failed to create gpu_items persistent geometry arena");
        shutdownLocked();
        return false;
    }
    gState.vertexState = D3D12_RESOURCE_STATE_COMMON;
    gState.indexState = D3D12_RESOURCE_STATE_COMMON;
    gState.vertFreeList = { { 0, gState.maxVerts } };
    gState.idxFreeList = { { 0, gState.maxIndices } };
    gState.usedVerts = 0;
    gState.usedIndices = 0;

    // Cache static vertexArena (t1) and indexArena (t2) SRVs across all frame/batch descriptor blocks.
    {
        D3D12_SHADER_RESOURCE_VIEW_DESC vtxSrv{};
        vtxSrv.Format = DXGI_FORMAT_UNKNOWN;
        vtxSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        vtxSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        vtxSrv.Buffer.FirstElement = 0;
        vtxSrv.Buffer.NumElements = gState.maxVerts;
        vtxSrv.Buffer.StructureByteStride = sizeof(GpuItemVertex);

        D3D12_SHADER_RESOURCE_VIEW_DESC idxSrv{};
        idxSrv.Format = DXGI_FORMAT_UNKNOWN;
        idxSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        idxSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        idxSrv.Buffer.FirstElement = 0;
        idxSrv.Buffer.NumElements = gState.maxIndices;
        idxSrv.Buffer.StructureByteStride = sizeof(uint32_t);

        for (UINT s = 0; s < kFrameSlots; ++s) {
            for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
                UINT base = batchDescBase(s, b);
                dev->CreateShaderResourceView(gState.vertexArena.Get(), &vtxSrv, descCpu(base + kDescVertices));
                dev->CreateShaderResourceView(gState.indexArena.Get(), &idxSrv, descCpu(base + kDescIndices));
            }
        }
    }

    // 4. Per-frame UPLOAD buffers (staging ring, instance ring, frame CBV ring)
    const UINT64 instBytes = static_cast<UINT64>(gState.maxInstances) * sizeof(GpuItemInstance);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuItemFrameUniforms);
    D3D12_RANGE zeroRange{ 0, 0 };

    for (UINT s = 0; s < kFrameSlots; ++s) {
        // stagingRing[s] is lazily allocated on first uploadMesh()
        gState.stagingRing[s].Reset();
        gState.stagingPtr[s] = nullptr;

        gState.instanceBuf[s] = createBuffer(dev, D3D12_HEAP_TYPE_UPLOAD,
            instBytes, D3D12_RESOURCE_STATE_GENERIC_READ);
        if (!gState.instanceBuf[s]) {
            setErr("Failed to create gpu_items instance upload buffer");
            shutdownLocked();
            return false;
        }
        void* instMapped = nullptr;
        if (FAILED(gState.instanceBuf[s]->Map(0, &zeroRange, &instMapped)) || !instMapped) {
            setErr("Failed to map gpu_items instance upload buffer");
            shutdownLocked();
            return false;
        }
        gState.instancePtr[s] = static_cast<GpuItemInstance*>(instMapped);

        gState.frameUniformBuf[s] = createBuffer(dev, D3D12_HEAP_TYPE_UPLOAD,
            cbvBytes, D3D12_RESOURCE_STATE_GENERIC_READ);
        if (!gState.frameUniformBuf[s]) {
            setErr("Failed to create gpu_items frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        void* cbvMapped = nullptr;
        if (FAILED(gState.frameUniformBuf[s]->Map(0, &zeroRange, &cbvMapped)) || !cbvMapped) {
            setErr("Failed to map gpu_items frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        gState.frameUniformPtr[s] = static_cast<uint8_t*>(cbvMapped);
        std::memset(gState.frameUniformPtr[s], 0, static_cast<size_t>(cbvBytes));
    }

    // 5. 1x1 white fallback Texture2D + upload staging buffer (shared from dx12_scene when ready)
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
            setErr("Failed to create gpu_items white fallback texture");
            shutdownLocked();
            return false;
        }

        gState.whiteUploadBuf = createBuffer(dev, D3D12_HEAP_TYPE_UPLOAD,
            D3D12_TEXTURE_DATA_PITCH_ALIGNMENT, D3D12_RESOURCE_STATE_GENERIC_READ);
        if (!gState.whiteUploadBuf) {
            setErr("Failed to create gpu_items white upload buffer");
            shutdownLocked();
            return false;
        }
        void* whiteMapped = nullptr;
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
    std::fprintf(stderr,
        "[dx12-items] initialized: maxVerts=%u maxIndices=%u maxInstances=%u univRootSig=%s bindlessHeap=%s sharedWhiteTex=%s\n",
        gState.maxVerts, gState.maxIndices, gState.maxInstances,
        gState.useUnivRootSig ? "true" : "false",
        gState.useBindlessHeap ? "true" : "false",
        gState.useSharedWhiteTex ? "true" : "false");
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

    if (gState.stagingCursor[s] > 0 || !gState.overflow[s].empty()) {
        DeviceContext& dc = deviceContextForJni();
        if (dc.queueFence) {
            uint64_t completed = dc.queueFence->GetCompletedValue();
            if (completed >= gState.slotPendingFence[s]) {
                bool slotHasPendingCopy = false;
                ID3D12Resource* ringRes = gState.stagingRing[s].Get();
                for (const PendingCopy& pc : gState.pendingCopies) {
                    if (pc.src == ringRes) {
                        slotHasPendingCopy = true;
                        break;
                    }
                    for (const auto& ob : gState.overflow[s]) {
                        if (pc.src == ob.res.Get()) {
                            slotHasPendingCopy = true;
                            break;
                        }
                    }
                    if (slotHasPendingCopy) break;
                }
                if (!slotHasPendingCopy) {
                    gState.stagingCursor[s] = 0;
                    for (auto& ob : gState.overflow[s]) {
                        if (ob.res && ob.mapped && ob.size > 0 &&
                            gState.overflowPoolBytes + ob.size <= kOverflowPoolMaxBytes) {
                            gState.overflowPoolBytes += ob.size;
                            gState.overflowPool.push_back(std::move(ob));
                        } else if (ob.res && ob.mapped) {
                            ob.res->Unmap(0, nullptr);
                        }
                    }
                    gState.overflow[s].clear();
                }
            }
        }
    }
    reclaimDeferredFreesLocked();
}

int allocMesh(uint32_t vertCount, uint32_t idxCount,
              uint32_t* outBaseVertex, uint32_t* outBaseIndex) {
    if (!outBaseVertex || !outBaseIndex || vertCount == 0 || idxCount == 0) {
        return -1;
    }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return -1;

    reclaimDeferredFreesLocked();

    uint32_t vOff = 0;
    if (!allocFromFreeList(gState.vertFreeList, vertCount, gState.usedVerts, &vOff)) {
        setErr("gpu_items vertex arena OOM");
        return -2;
    }
    uint32_t iOff = 0;
    if (!allocFromFreeList(gState.idxFreeList, idxCount, gState.usedIndices, &iOff)) {
        // Roll back vertex allocation
        gState.vertFreeList.push_back({ vOff, vertCount });
        gState.usedVerts = (gState.usedVerts >= vertCount) ? (gState.usedVerts - vertCount) : 0u;
        coalesceFreeList(gState.vertFreeList);
        setErr("gpu_items index arena OOM");
        return -3;
    }

    *outBaseVertex = vOff;
    *outBaseIndex = iOff;
    return 0;
}

bool uploadMesh(const GpuItemVertex* verts, uint32_t baseVertex, uint32_t vertCount,
                const uint32_t* indices, uint32_t baseIndex, uint32_t idxCount) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    if (vertCount > 0) {
        if (!verts || baseVertex > gState.maxVerts || vertCount > gState.maxVerts - baseVertex) {
            setErr("gpu_items uploadMesh vertex range out of bounds");
            return false;
        }
        uint64_t bytes = static_cast<uint64_t>(vertCount) * sizeof(GpuItemVertex);
        ID3D12Resource* srcRes = nullptr;
        uint64_t srcOff = 0;
        if (!stageBytesLocked(verts, static_cast<size_t>(bytes), sizeof(GpuItemVertex), srcRes, srcOff)) {
            setErr("gpu_items uploadMesh failed to stage vertices");
            return false;
        }
        const uint64_t vDstOff = static_cast<uint64_t>(baseVertex) * sizeof(GpuItemVertex);
        gState.pendingUploadRanges[gState.frameSlot % kFrameSlots].add(
            reinterpret_cast<uintptr_t>(gState.vertexArena.Get()), vDstOff, vDstOff + bytes);
        gState.pendingCopies.push_back({
            srcRes, srcOff,
            gState.vertexArena.Get(),
            vDstOff,
            bytes
        });
    }

    if (idxCount > 0) {
        if (!indices || baseIndex > gState.maxIndices || idxCount > gState.maxIndices - baseIndex) {
            setErr("gpu_items uploadMesh index range out of bounds");
            return false;
        }
        uint64_t bytes = static_cast<uint64_t>(idxCount) * sizeof(uint32_t);
        ID3D12Resource* srcRes = nullptr;
        uint64_t srcOff = 0;
        if (!stageBytesLocked(indices, static_cast<size_t>(bytes), sizeof(uint32_t), srcRes, srcOff)) {
            setErr("gpu_items uploadMesh failed to stage indices");
            return false;
        }
        const uint64_t iDstOff = static_cast<uint64_t>(baseIndex) * sizeof(uint32_t);
        gState.pendingUploadRanges[gState.frameSlot % kFrameSlots].add(
            reinterpret_cast<uintptr_t>(gState.indexArena.Get()), iDstOff, iDstOff + bytes);
        gState.pendingCopies.push_back({
            srcRes, srcOff,
            gState.indexArena.Get(),
            iDstOff,
            bytes
        });
    }

    return true;
}

void freeMesh(uint32_t baseVertex, uint32_t vertCount,
              uint32_t baseIndex, uint32_t idxCount) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return;

    DeviceContext& dc = deviceContextForJni();
    uint64_t retireFence = dc.queueFenceValue + 1;
    if (vertCount > 0) {
        gState.vertDeferredFrees.push_back({ retireFence, baseVertex, vertCount });
    }
    if (idxCount > 0) {
        gState.idxDeferredFrees.push_back({ retireFence, baseIndex, idxCount });
    }
}

bool flushUploads(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return false;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;

    auto flushBarriers = [&](D3D12_RESOURCE_STATES dstVert, D3D12_RESOURCE_STATES dstIdx) {
        D3D12_RESOURCE_BARRIER b[2] = {};
        UINT n = 0;
        if (gState.vertexArena && gState.vertexState != dstVert) {
            b[n].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[n].Transition.pResource = gState.vertexArena.Get();
            b[n].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[n].Transition.StateBefore = gState.vertexState;
            b[n].Transition.StateAfter = dstVert;
            gState.vertexState = dstVert;
            ++n;
        }
        if (gState.indexArena && gState.indexState != dstIdx) {
            b[n].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[n].Transition.pResource = gState.indexArena.Get();
            b[n].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[n].Transition.StateBefore = gState.indexState;
            b[n].Transition.StateAfter = dstIdx;
            gState.indexState = dstIdx;
            ++n;
        }
        if (n > 0) list->ResourceBarrier(n, b);
    };

    if (!gState.pendingCopies.empty()) {
        flushBarriers(D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_COPY_DEST);

        for (const PendingCopy& pc : gState.pendingCopies) {
            list->CopyBufferRegion(pc.dst, pc.dstOffset, pc.src, pc.srcOffset, pc.byteCount);
        }
        gState.pendingCopies.clear();

        DeviceContext& dc = deviceContextForJni();
        UINT slot = gState.frameSlot % kFrameSlots;
        gState.pendingUploadRanges[slot].clear();
        gState.slotPendingFence[slot] = dc.queueFenceValue + 1;
    }

    flushBarriers(kVertexArenaReadState, kIndexArenaReadState);
    return true;
}

bool setFrameUniforms(CommandContext* /*ctx*/, const GpuItemFrameUniforms& u) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    UINT slot = gState.frameSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameCbvCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_items frameCbvCursor exhausted for frame slot");
        return false;
    }
    gState.frameCbvCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    GpuItemFrameUniforms copy = u;
    normalizeVec3(copy.lightDir0);
    normalizeVec3(copy.lightDir1);

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuItemFrameUniforms);
    std::memcpy(dst, &copy, sizeof(GpuItemFrameUniforms));
    gState.lastFrameFlags = copy.flags;
    return true;
}

bool renderPass(CommandContext* ctx, int pass,
                const GpuItemInstance* instances, uint32_t count,
                Dx12Object* atlasTex, Dx12Object* lightmapTex,
                bool hasDepth, bool /*flipY*/,
                uint32_t width, uint32_t height) {
    if (!ctx || !ctx->commandList || !instances || count == 0) return false;
    if (pass < 0 || pass >= kPassCount) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    bool useUnivRootSig = false;
    ID3D12PipelineState* pullPso = nullptr;
    ID3D12PipelineState* megaPso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE batchDescGpu{};
    D3D12_VERTEX_BUFFER_VIEW vbView{};
    D3D12_INDEX_BUFFER_VIEW ibView{};

    uint32_t c36 = 0, c96 = 0, c256 = 0, cMega = 0;
    uint32_t max36 = 0, max96 = 0, max256 = 0;
    uint32_t off36 = 0, off96 = 0, off256 = 0, offMega = 0;
    uint32_t baseInstOffset = 0;
    thread_local std::vector<GpuItemInstance> localMega;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return false;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;
        ID3D12Device* dev = dc.device.Get();

        ensureWhiteTexUploadedLocked(ctx);

        // Ensure arena buffers are in combined read state (batched; zero-cost if already transitioned).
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

        UINT slot = gState.frameSlot % kFrameSlots;
        UINT batchIdx = gState.batchCursor[slot];
        if (batchIdx >= kMaxBatchesPerFrame) {
            setErr("gpu_items batch descriptor pool exhausted for frame slot");
            return false;
        }
        uint32_t remaining = gState.maxInstances - gState.instanceCursor[slot];
        if (remaining == 0) {
            setErr("gpu_items instance ring exhausted for frame slot");
            return false;
        }

        uint32_t clampedCount = std::min(count, remaining);
        if (clampedCount < count) {
            setErr("gpu_items instance ring partially clamped");
        }

        // Count buckets and track max index count per vertex-pulling tier.
        uint32_t nZero = 0;
        for (uint32_t i = 0; i < clampedCount; ++i) {
            uint32_t ic = instances[i].indexCount;
            if (ic == 0) {
                ++nZero;
            } else if (ic <= kPullBucket36) {
                ++c36;
                if (ic > max36) max36 = ic;
            } else if (ic <= kPullBucket96) {
                ++c96;
                if (ic > max96) max96 = ic;
            } else if (ic <= kPullBucket256) {
                ++c256;
                if (ic > max256) max256 = ic;
            } else {
                ++cMega;
            }
        }

        uint32_t totalValid = c36 + c96 + c256 + cMega;
        if (totalValid == 0) return true;

        baseInstOffset = gState.instanceCursor[slot];
        gState.instanceCursor[slot] += totalValid;
        gState.batchCursor[slot] = batchIdx + 1;

        GpuItemInstance* dst = gState.instancePtr[slot] + baseInstOffset;
        const bool isHomogeneous = (nZero == 0) && (
            c36 == totalValid || c96 == totalValid || c256 == totalValid || cMega == totalValid);

        if (isHomogeneous) {
            std::memcpy(dst, instances, static_cast<size_t>(totalValid) * sizeof(GpuItemInstance));
            if (cMega > 0) {
                localMega.assign(instances, instances + cMega);
            }
        } else {
            // Partition in CPU scratch vectors first to avoid write-combined thrashing.
            gState.bucket36.clear();
            gState.bucket96.clear();
            gState.bucket256.clear();
            gState.bucketMega.clear();

            for (uint32_t i = 0; i < clampedCount; ++i) {
                const GpuItemInstance& inst = instances[i];
                if (inst.indexCount == 0) continue;
                if (inst.indexCount <= kPullBucket36) {
                    gState.bucket36.push_back(inst);
                } else if (inst.indexCount <= kPullBucket96) {
                    gState.bucket96.push_back(inst);
                } else if (inst.indexCount <= kPullBucket256) {
                    gState.bucket256.push_back(inst);
                } else {
                    gState.bucketMega.push_back(inst);
                }
            }

            uint32_t cursor = 0;
            if (c36 > 0) {
                off36 = cursor;
                std::memcpy(dst + cursor, gState.bucket36.data(), c36 * sizeof(GpuItemInstance));
                cursor += c36;
            }
            if (c96 > 0) {
                off96 = cursor;
                std::memcpy(dst + cursor, gState.bucket96.data(), c96 * sizeof(GpuItemInstance));
                cursor += c96;
            }
            if (c256 > 0) {
                off256 = cursor;
                std::memcpy(dst + cursor, gState.bucket256.data(), c256 * sizeof(GpuItemInstance));
                cursor += c256;
            }
            if (cMega > 0) {
                offMega = cursor;
                std::memcpy(dst + cursor, gState.bucketMega.data(), cMega * sizeof(GpuItemInstance));
                localMega = gState.bucketMega;
                cursor += cMega;
            }
        }

        if (atlasTex && atlasTex->sourceTexture) {
            transitionTextureTo(ctx, atlasTex->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }
        if (lightmapTex && lightmapTex->sourceTexture) {
            transitionTextureTo(ctx, lightmapTex->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }

        UINT base = batchDescBase(slot, batchIdx);
        writeBatchDescriptorsLocked(dev, slot, batchIdx, base, gState.instanceBuf[slot].Get(),
            baseInstOffset, totalValid, atlasTex, lightmapTex);

        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;

        rootSig = gState.rootSig.Get();
        useUnivRootSig = gState.useUnivRootSig;
        pullPso = gState.psos[pass][hdIdx][rzIdx][0].Get();
        megaPso = gState.psos[pass][hdIdx][rzIdx][1].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuItemFrameUniforms);
        batchDescGpu = descGpu(base);

        vbView.BufferLocation = gState.vertexArena->GetGPUVirtualAddress();
        vbView.SizeInBytes = static_cast<UINT>(static_cast<UINT64>(gState.maxVerts) * sizeof(GpuItemVertex));
        vbView.StrideInBytes = sizeof(GpuItemVertex);

        ibView.BufferLocation = gState.indexArena->GetGPUVirtualAddress();
        ibView.SizeInBytes = static_cast<UINT>(static_cast<UINT64>(gState.maxIndices) * sizeof(uint32_t));
        ibView.Format = DXGI_FORMAT_R32_UINT;
    }

    // Lock-free command recording
    if (!ensureItemsHeapBound(ctx)) return false;

    list->SetGraphicsRootSignature(rootSig);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, static_cast<LONG>(width), static_cast<LONG>(height) };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    const UINT constRootIdx = useUnivRootSig ? 0u : 1u;
    list->SetGraphicsRootConstantBufferView(useUnivRootSig ? 1u : 0u, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(2, batchDescGpu);

    // 1. Vertex-pulling buckets (<=36, <=96, <=256 indices)
    if (c36 > 0 || c96 > 0 || c256 > 0) {
        list->SetPipelineState(pullPso);
        if (c36 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, off36, 0);
            list->DrawInstanced(max36, c36, 0, 0);
        }
        if (c96 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, off96, 0);
            list->DrawInstanced(max96, c96, 0, 0);
        }
        if (c256 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, off256, 0);
            list->DrawInstanced(max256, c256, 0, 0);
        }
    }

    // 2. Mega-item fallback (>256 indices) via IA DrawIndexedInstanced
    if (cMega > 0) {
        list->SetPipelineState(megaPso);
        list->IASetVertexBuffers(0, 1, &vbView);
        list->IASetIndexBuffer(&ibView);
        for (uint32_t i = 0; i < cMega; ++i) {
            const GpuItemInstance& inst = localMega[i];
            list->SetGraphicsRoot32BitConstant(constRootIdx, offMega + i, 0);
            list->DrawIndexedInstanced(inst.indexCount, 1, inst.baseIndex, inst.baseVertex, 0);
        }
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
    if (cMega > 0) {
        ctx->vbCacheValid[0] = false;
        ctx->ibCacheValid = false;
    }
    return true;
}

}  // namespace dx12mc::gpu_items
