// GPU compute animated-texture atlas updater implementation for DirectXmod (MC 26.2).

#include "dx12_gpu_anim_tex.h"

#include "dx12_device.h"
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
#include <vector>

namespace dx12mc::gpu_anim_tex {

using Microsoft::WRL::ComPtr;

namespace {

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------

static constexpr UINT kFrameSlots = 4;
static constexpr UINT kMaxDispatchesPerFrame = 16;
static constexpr UINT kBindlessBase = 0;
static constexpr UINT kBindlessCount = kMaxBindlessFrames;  // 1024 [0..1023]
static constexpr UINT kDynDescBase = kBindlessBase + kBindlessCount;
static constexpr UINT kDynDescStride = 2;  // +0 = gUpdates SRV (t0), +1 = gAtlasMip UAV (u0)
static constexpr UINT kTotalDescCount =
    kDynDescBase + kFrameSlots * kMaxDispatchesPerFrame * kDynDescStride;  // 1120

// ---------------------------------------------------------------------------
// HLSL Compute Shader (cs_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

static const char* kAnimTexShaderSrc = R"(
struct AnimSpriteUpdate {
    uint srcASlot;
    uint srcBSlot;
    uint dstX;
    uint dstY;
    uint width;
    uint height;
    uint mipLevel;
    uint flags;
    float blendFactor;
    uint padding;
    uint pad1;
    uint pad2;
};

cbuffer AnimParams : register(b1) {
    uint updateCount;
    uint baseOffset;
    uint maxTileDim;
    uint pad0;
};

StructuredBuffer<AnimSpriteUpdate> gUpdates : register(t0, space0);
Texture2D<float4> gFrames[1024] : register(t0, space1);
RWTexture2D<float4> gAtlasMip : register(u0, space0);

[numthreads(8, 8, 1)]
void CSMain(uint3 dtid : SV_DispatchThreadID) {
    if (dtid.z >= updateCount) {
        return;
    }

    AnimSpriteUpdate u = gUpdates[baseOffset + dtid.z];
    uint paddedW = u.width + 2u * u.padding;
    uint paddedH = u.height + 2u * u.padding;
    if (dtid.x >= paddedW || dtid.y >= paddedH) {
        return;
    }
    if (u.srcASlot >= 1024u) {
        return;
    }

    int2 srcXY = clamp(
        int2(dtid.xy) - int(u.padding),
        int2(0, 0),
        int2(int(max(1u, u.width) - 1u), int(max(1u, u.height) - 1u)));

    float4 colA = gFrames[NonUniformResourceIndex(u.srcASlot)].Load(int3(srcXY, int(u.mipLevel)));
    float4 outCol = colA;

    if ((u.flags & 1u) != 0u && u.srcBSlot < 1024u) {
        float4 colB = gFrames[NonUniformResourceIndex(u.srcBSlot)].Load(int3(srcXY, int(u.mipLevel)));
        outCol = lerp(colA, colB, u.blendFactor);
    }

    gAtlasMip[uint2(u.dstX + dtid.x, u.dstY + dtid.y)] = outCol;
}

[numthreads(8, 8, 1)]
void CSMainStep(uint3 dtid : SV_DispatchThreadID) {
    if (dtid.z >= updateCount) {
        return;
    }

    AnimSpriteUpdate u = gUpdates[baseOffset + dtid.z];
    uint paddedW = u.width + 2u * u.padding;
    uint paddedH = u.height + 2u * u.padding;
    if (dtid.x >= paddedW || dtid.y >= paddedH) {
        return;
    }
    if (u.srcASlot >= 1024u) {
        return;
    }

    int2 srcXY = clamp(
        int2(dtid.xy) - int(u.padding),
        int2(0, 0),
        int2(int(max(1u, u.width) - 1u), int(max(1u, u.height) - 1u)));

    gAtlasMip[uint2(u.dstX + dtid.x, u.dstY + dtid.y)] =
        gFrames[NonUniformResourceIndex(u.srcASlot)].Load(int3(srcXY, int(u.mipLevel)));
}
)";

// ---------------------------------------------------------------------------
// Internal State
// ---------------------------------------------------------------------------

struct FrameSlotEntry {
    ComPtr<ID3D12Resource> retainedResource;
    ID3D12Resource* resource = nullptr;
    bool inUse = false;
};

struct DeferredFree {
    uint64_t fenceValue = 0;
    ComPtr<ID3D12Resource> resource;
};

struct CachedSrvDesc {
    ID3D12Resource* buffer = nullptr;
    uint32_t firstElement = 0;
    uint32_t numElements = 0;
    bool valid = false;
};

struct CachedUavDesc {
    ID3D12Resource* resource = nullptr;
    uint32_t mipLevel = 0;
    DXGI_FORMAT format = DXGI_FORMAT_UNKNOWN;
    bool valid = false;
};

struct State {
    std::mutex mutex;
    bool ready = false;
    std::string lastError;

    uint32_t maxUpdatesPerDispatch = kDefaultMaxUpdatesPerDispatch;
    uint32_t maxUpdatesPerFrame = kDefaultMaxUpdatesPerDispatch * kMaxDispatchesPerFrame;

    CommandContext* lastCmdCtx = nullptr;
    uint64_t lastCmdFence = UINT64_MAX;
    UINT lastCmdSlot = UINT_MAX;

    UINT dispatchCursor[kFrameSlots] = {};
    uint32_t updateCursor[kFrameSlots] = {};

    // Per-(slot, dispatchIdx) persistent descriptor metadata caches (fence-safe).
    CachedSrvDesc srvDescCache[kFrameSlots][kMaxDispatchesPerFrame] = {};
    CachedUavDesc uavDescCache[kFrameSlots][kMaxDispatchesPerFrame] = {};

    // Generation-stamped source barrier dedup array (zero allocations).
    uint32_t seenSlotGen[kMaxBindlessFrames] = {};
    uint32_t curBarrierGen = 0;

    // Reusable scratch buffer for mixed-tile-size partitioning.
    std::vector<AnimSpriteUpdate> scratchUpdates;

    ComPtr<ID3D12RootSignature> rootSig;
    bool useUnivRootSig = false;
    bool useBindlessHeap = false;
    ComPtr<ID3D12PipelineState> pso;
    ComPtr<ID3D12PipelineState> psoStep;

    ComPtr<ID3D12Resource> updateBuf[kFrameSlots];
    AnimSpriteUpdate* updatePtr[kFrameSlots] = {};

    // Bindless frame cache keyed by ID3D12Resource*.
    std::vector<FrameSlotEntry> frames;
    std::unordered_map<ID3D12Resource*, uint32_t> resToSlot;
    uint32_t nextFreeSlot = 0;
    std::vector<DeferredFree> deferredFrees;
    bool pendingClear = false;
    uint64_t cacheGen = 1;
    uint64_t lastDispatchFence = 0;

    // Multi-mip batch tracking for collapsing atlas barriers & state binds.
    bool batchActive = false;
    CommandContext* batchCmdCtx = nullptr;
    uint64_t batchCmdFence = UINT64_MAX;
    UINT batchCmdSlot = UINT_MAX;
    ID3D12Resource* batchAtlasRes = nullptr;
    ID3D12Resource* cachedAtlasRes = nullptr;
    D3D12_RESOURCE_DESC cachedAtlasDesc{};
};

State gState;

void setErr(const std::string& msg) {
    if (gState.lastError != msg) {
        dbgLog("[dx12-gpu-anim-tex] %s", msg.c_str());
    }
    gState.lastError = msg;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
        const uint32_t slot = (index < kBindlessCount)
            ? (scene::kBindlessAnimTexBase + index)
            : (scene::kBindlessAnimTexFrameBase + (index - kDynDescBase));
        h.ptr += static_cast<SIZE_T>(slot) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-anim-tex] descCpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
        const uint32_t slot = (index < kBindlessCount)
            ? (scene::kBindlessAnimTexBase + index)
            : (scene::kBindlessAnimTexFrameBase + (index - kDynDescBase));
        h.ptr += static_cast<UINT64>(slot) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-anim-tex] descGpu called without scene bindlessHeap\n");
    }
    return {};
}

UINT dynDescIndex(UINT slot, UINT dispatchIdx, UINT offset) {
    return kDynDescBase + ((slot % kFrameSlots) * kMaxDispatchesPerFrame + dispatchIdx) * kDynDescStride + offset;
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

DXGI_FORMAT uavFormatFor(DXGI_FORMAT fmt) {
    switch (fmt) {
        case DXGI_FORMAT_R8G8B8A8_UNORM_SRGB:
        case DXGI_FORMAT_R8G8B8A8_TYPELESS:
            return DXGI_FORMAT_R8G8B8A8_UNORM;
        case DXGI_FORMAT_B8G8R8A8_UNORM_SRGB:
        case DXGI_FORMAT_B8G8R8A8_TYPELESS:
            return DXGI_FORMAT_B8G8R8A8_UNORM;
        case DXGI_FORMAT_R16G16B16A16_TYPELESS:
            return DXGI_FORMAT_R16G16B16A16_FLOAT;
        case DXGI_FORMAT_R32G32B32A32_TYPELESS:
            return DXGI_FORMAT_R32G32B32A32_FLOAT;
        default:
            return fmt;
    }
}

bool isSrgbFormat(DXGI_FORMAT fmt) {
    switch (fmt) {
        case DXGI_FORMAT_R8G8B8A8_UNORM_SRGB:
        case DXGI_FORMAT_B8G8R8A8_UNORM_SRGB:
        case DXGI_FORMAT_B8G8R8X8_UNORM_SRGB:
        case DXGI_FORMAT_BC1_UNORM_SRGB:
        case DXGI_FORMAT_BC2_UNORM_SRGB:
        case DXGI_FORMAT_BC3_UNORM_SRGB:
        case DXGI_FORMAT_BC7_UNORM_SRGB:
            return true;
        default:
            return false;
    }
}

void writeNullBindlessDescriptorsLocked(ID3D12Device* dev) {
    D3D12_SHADER_RESOURCE_VIEW_DESC nullSrv{};
    nullSrv.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    nullSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    nullSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    nullSrv.Texture2D.MipLevels = 1;
    for (UINT i = 0; i < kBindlessCount; ++i) {
        dev->CreateShaderResourceView(nullptr, &nullSrv, descCpu(kBindlessBase + i));
    }
}

void reclaimDeferredFreesLocked() {
    if (gState.deferredFrees.empty()) return;
    DeviceContext& dc = deviceContextForJni();
    uint64_t completed = dc.queueFence ? dc.queueFence->GetCompletedValue() : UINT64_MAX;
    size_t write = 0;
    for (size_t i = 0; i < gState.deferredFrees.size(); ++i) {
        if (gState.deferredFrees[i].fenceValue <= completed) {
            gState.deferredFrees[i].resource.Reset();
        } else {
            if (write != i) {
                gState.deferredFrees[write] = std::move(gState.deferredFrees[i]);
            }
            ++write;
        }
    }
    gState.deferredFrees.resize(write);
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

    uint64_t targetFence = dc.queueFenceValue + 1;
    for (auto& entry : gState.frames) {
        if (entry.retainedResource) {
            DeferredFree df{};
            df.fenceValue = targetFence;
            df.resource = std::move(entry.retainedResource);
            gState.deferredFrees.push_back(std::move(df));
        }
        entry.resource = nullptr;
        entry.inUse = false;
    }
    gState.resToSlot.clear();
    gState.nextFreeSlot = 0;
    gState.pendingClear = false;
    gState.cacheGen++;
    std::memset(gState.uavDescCache, 0, sizeof(gState.uavDescCache));

    if (gState.useBindlessHeap ? (scene::getBindlessHeap() != nullptr) : (dc.drawHeap != nullptr)) {
        writeNullBindlessDescriptorsLocked(dc.device.Get());
    }
    reclaimDeferredFreesLocked();
}

void syncCommandListGenerationLocked(CommandContext* ctx) {
    if (!ctx) return;
    if (gState.lastCmdCtx != ctx ||
        gState.lastCmdFence != ctx->fenceValue ||
        gState.lastCmdSlot != ctx->currentListSlot) {
        gState.lastCmdCtx = ctx;
        gState.lastCmdFence = ctx->fenceValue;
        gState.lastCmdSlot = ctx->currentListSlot;

        UINT slot = ctx->currentListSlot % kFrameSlots;
        gState.dispatchCursor[slot] = 0;
        gState.updateCursor[slot] = 0;
    }
}

}  // namespace

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxUpdatesPerDispatch) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) {
        return true;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    gState.maxUpdatesPerDispatch = (maxUpdatesPerDispatch > 0)
        ? maxUpdatesPerDispatch
        : kDefaultMaxUpdatesPerDispatch;
    gState.maxUpdatesPerFrame = gState.maxUpdatesPerDispatch * kMaxDispatchesPerFrame;

    // 1. Bindless descriptor heap: prefer dx12_scene's single global bindlessHeap.
    // Lazily initialize ONLY the shared core so title-screen anim-tex shares v1.1 root sig & heap.
    scene::ensureSharedCore();
    gState.useUnivRootSig = scene::isSharedCoreReady() && (scene::getUniversalRootSignature() != nullptr);
    gState.useBindlessHeap = scene::isSharedCoreReady() && (scene::getBindlessHeap() != nullptr);
    if (!gState.useBindlessHeap) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-anim-tex] dx12_scene bindlessHeap unavailable\n");
        }
        setErr("dx12_scene bindlessHeap unavailable for GPU anim tex");
        return false;
    }
    writeNullBindlessDescriptorsLocked(dev);

    // 2. Root signature: alias universal RS v1.1 (DESCRIPTORS_VOLATILE on Root 4 t0.., space1)
    //    to eliminate static null-SRV caching that turned lava black.
    //    Fallback standalone RS is also upgraded to v1.1 DESCRIPTORS_VOLATILE.
    if (gState.useUnivRootSig) {
        gState.rootSig = scene::getUniversalRootSignature();  // AddRef alias; dx12_scene retains ownership
    } else {
        D3D12_DESCRIPTOR_RANGE1 srvRange1{};
        srvRange1.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        srvRange1.NumDescriptors = 1;
        srvRange1.BaseShaderRegister = 0;
        srvRange1.RegisterSpace = 0;
        srvRange1.Flags = D3D12_DESCRIPTOR_RANGE_FLAG_DESCRIPTORS_VOLATILE;
        srvRange1.OffsetInDescriptorsFromTableStart = 0;

        D3D12_DESCRIPTOR_RANGE1 uavRange1{};
        uavRange1.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
        uavRange1.NumDescriptors = 1;
        uavRange1.BaseShaderRegister = 0;
        uavRange1.RegisterSpace = 0;
        uavRange1.Flags = D3D12_DESCRIPTOR_RANGE_FLAG_DESCRIPTORS_VOLATILE
                        | D3D12_DESCRIPTOR_RANGE_FLAG_DATA_VOLATILE;
        uavRange1.OffsetInDescriptorsFromTableStart = 0;

        D3D12_DESCRIPTOR_RANGE1 bindlessRange1{};
        bindlessRange1.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        bindlessRange1.NumDescriptors = kBindlessCount;
        bindlessRange1.BaseShaderRegister = 0;
        bindlessRange1.RegisterSpace = 1;
        bindlessRange1.Flags = D3D12_DESCRIPTOR_RANGE_FLAG_DESCRIPTORS_VOLATILE;
        bindlessRange1.OffsetInDescriptorsFromTableStart = 0;

        D3D12_ROOT_PARAMETER1 params1[4]{};
        params1[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        params1[0].Constants.ShaderRegister = 1;
        params1[0].Constants.RegisterSpace = 0;
        params1[0].Constants.Num32BitValues = 4;
        params1[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params1[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params1[1].DescriptorTable.NumDescriptorRanges = 1;
        params1[1].DescriptorTable.pDescriptorRanges = &srvRange1;
        params1[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params1[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params1[2].DescriptorTable.NumDescriptorRanges = 1;
        params1[2].DescriptorTable.pDescriptorRanges = &uavRange1;
        params1[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params1[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params1[3].DescriptorTable.NumDescriptorRanges = 1;
        params1[3].DescriptorTable.pDescriptorRanges = &bindlessRange1;
        params1[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        D3D12_VERSIONED_ROOT_SIGNATURE_DESC vrsd{};
        vrsd.Version = D3D_ROOT_SIGNATURE_VERSION_1_1;
        vrsd.Desc_1_1.NumParameters = 4;
        vrsd.Desc_1_1.pParameters = params1;
        vrsd.Desc_1_1.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;

        ComPtr<ID3DBlob> sigBlob;
        ComPtr<ID3DBlob> errBlob;
        HRESULT sHr = D3D12SerializeVersionedRootSignature(&vrsd, &sigBlob, &errBlob);
        if (FAILED(sHr)) {
            D3D12_DESCRIPTOR_RANGE srvRange{};
            srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
            srvRange.NumDescriptors = 1;
            srvRange.BaseShaderRegister = 0;
            srvRange.RegisterSpace = 0;

            D3D12_DESCRIPTOR_RANGE uavRange{};
            uavRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
            uavRange.NumDescriptors = 1;
            uavRange.BaseShaderRegister = 0;
            uavRange.RegisterSpace = 0;

            D3D12_DESCRIPTOR_RANGE bindlessRange{};
            bindlessRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
            bindlessRange.NumDescriptors = kBindlessCount;
            bindlessRange.BaseShaderRegister = 0;
            bindlessRange.RegisterSpace = 1;

            D3D12_ROOT_PARAMETER params[4]{};
            params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
            params[0].Constants.ShaderRegister = 1;
            params[0].Constants.RegisterSpace = 0;
            params[0].Constants.Num32BitValues = 4;
            params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

            params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
            params[1].DescriptorTable.NumDescriptorRanges = 1;
            params[1].DescriptorTable.pDescriptorRanges = &srvRange;
            params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

            params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
            params[2].DescriptorTable.NumDescriptorRanges = 1;
            params[2].DescriptorTable.pDescriptorRanges = &uavRange;
            params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

            params[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
            params[3].DescriptorTable.NumDescriptorRanges = 1;
            params[3].DescriptorTable.pDescriptorRanges = &bindlessRange;
            params[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

            D3D12_ROOT_SIGNATURE_DESC rsd{};
            rsd.NumParameters = 4;
            rsd.pParameters = params;
            rsd.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;
            errBlob.Reset();
            if (FAILED(D3D12SerializeRootSignature(&rsd, D3D_ROOT_SIGNATURE_VERSION_1, &sigBlob, &errBlob))) {
                std::string msg = "Failed to serialize GPU anim tex root signature: ";
                if (errBlob && errBlob->GetBufferPointer()) {
                    msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                        errBlob->GetBufferSize());
                }
                setErr(msg);
                return false;
            }
        }
        if (FAILED(dev->CreateRootSignature(0, sigBlob->GetBufferPointer(), sigBlob->GetBufferSize(),
                IID_PPV_ARGS(&gState.rootSig)))) {
            setErr("Failed to create GPU anim tex root signature");
            return false;
        }
    }

    // 3. Compile compute shaders (cs_5_1) and create interpolated + step PSOs
    ComPtr<ID3DBlob> csBlob = compileShader(kAnimTexShaderSrc, "CSMain", "cs_5_1", "gpu_anim_tex_v3.hlsl");
    if (!csBlob) {
        return false;
    }

    D3D12_COMPUTE_PIPELINE_STATE_DESC psd{};
    psd.pRootSignature = gState.rootSig.Get();
    psd.CS = { csBlob->GetBufferPointer(), csBlob->GetBufferSize() };
    static const char kRsId[] = "gpu_anim_tex_v3";
    const psocache::Key128 psoKey = psocache::computeComputePsoKey(
        psd, kRsId, sizeof(kRsId) - 1, 0u);
    if (FAILED(psocache::getOrCreateComputePso(dev, psoKey, psd, IID_PPV_ARGS(&gState.pso)))) {
        setErr("Failed to create GPU anim tex compute PSO");
        return false;
    }

    ComPtr<ID3DBlob> csStepBlob = compileShader(kAnimTexShaderSrc, "CSMainStep", "cs_5_1", "gpu_anim_tex_step_v3.hlsl");
    if (csStepBlob) {
        D3D12_COMPUTE_PIPELINE_STATE_DESC psdStep{};
        psdStep.pRootSignature = gState.rootSig.Get();
        psdStep.CS = { csStepBlob->GetBufferPointer(), csStepBlob->GetBufferSize() };
        static const char kRsStepId[] = "gpu_anim_tex_step_v3";
        const psocache::Key128 psoStepKey = psocache::computeComputePsoKey(
            psdStep, kRsStepId, sizeof(kRsStepId) - 1, 0u);
        if (FAILED(psocache::getOrCreateComputePso(dev, psoStepKey, psdStep, IID_PPV_ARGS(&gState.psoStep)))) {
            gState.psoStep.Reset();
        }
    }

    // 4. Create 3-slot mapped UPLOAD ring buffers for AnimSpriteUpdate records
    UINT64 bufBytes = static_cast<UINT64>(gState.maxUpdatesPerFrame) * sizeof(AnimSpriteUpdate);
    for (UINT i = 0; i < kFrameSlots; ++i) {
        gState.updateBuf[i] = createUploadBuffer(dev, bufBytes);
        if (!gState.updateBuf[i]) {
            setErr("Failed to create GPU anim tex upload buffer");
            return false;
        }
        void* mapped = nullptr;
        D3D12_RANGE readRange{ 0, 0 };
        if (FAILED(gState.updateBuf[i]->Map(0, &readRange, &mapped)) || !mapped) {
            setErr("Failed to map GPU anim tex upload buffer");
            return false;
        }
        gState.updatePtr[i] = static_cast<AnimSpriteUpdate*>(mapped);
    }

    gState.frames.resize(kBindlessCount);
    gState.resToSlot.clear();
    gState.nextFreeSlot = 0;
    gState.lastCmdCtx = nullptr;
    gState.lastCmdFence = UINT64_MAX;
    gState.lastCmdSlot = UINT_MAX;
    for (UINT i = 0; i < kFrameSlots; ++i) {
        gState.dispatchCursor[i] = 0;
        gState.updateCursor[i] = 0;
    }
    std::memset(gState.srvDescCache, 0, sizeof(gState.srvDescCache));
    std::memset(gState.uavDescCache, 0, sizeof(gState.uavDescCache));
    std::memset(gState.seenSlotGen, 0, sizeof(gState.seenSlotGen));
    gState.curBarrierGen = 0;
    gState.scratchUpdates.clear();

    gState.ready = true;
    static bool sLoggedInit = false;
    if (!sLoggedInit) {
        sLoggedInit = true;
        std::fprintf(stderr,
            "[dx12-anim-tex] initialized: univRootSig=%d bindlessHeap=%d sharedWhiteTex=n/a framesBase=%u frameBase=%u\n",
            gState.useUnivRootSig ? 1 : 0,
            gState.useBindlessHeap ? 1 : 0,
            scene::kBindlessAnimTexBase,
            scene::kBindlessAnimTexFrameBase);
    }
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.ready = false;

    for (UINT i = 0; i < kFrameSlots; ++i) {
        if (gState.updateBuf[i] && gState.updatePtr[i]) {
            gState.updateBuf[i]->Unmap(0, nullptr);
        }
        gState.updatePtr[i] = nullptr;
        gState.updateBuf[i].Reset();
        gState.dispatchCursor[i] = 0;
        gState.updateCursor[i] = 0;
    }

    gState.frames.clear();
    gState.resToSlot.clear();
    gState.deferredFrees.clear();
    gState.nextFreeSlot = 0;
    gState.pendingClear = false;
    gState.cacheGen++;
    gState.lastDispatchFence = 0;

    gState.batchActive = false;
    gState.batchCmdCtx = nullptr;
    gState.batchCmdFence = UINT64_MAX;
    gState.batchCmdSlot = UINT_MAX;
    gState.batchAtlasRes = nullptr;
    gState.cachedAtlasRes = nullptr;
    gState.cachedAtlasDesc = {};
    std::memset(gState.srvDescCache, 0, sizeof(gState.srvDescCache));
    std::memset(gState.uavDescCache, 0, sizeof(gState.uavDescCache));
    std::memset(gState.seenSlotGen, 0, sizeof(gState.seenSlotGen));
    gState.curBarrierGen = 0;
    gState.scratchUpdates.clear();

    gState.psoStep.Reset();
    gState.pso.Reset();
    gState.rootSig.Reset();
    gState.useUnivRootSig = false;
    gState.useBindlessHeap = false;
    gState.lastCmdCtx = nullptr;
    gState.lastCmdFence = UINT64_MAX;
    gState.lastCmdSlot = UINT_MAX;
}

bool isReady() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.ready;
}

uint32_t registerFrameTex(Dx12Object* texView) {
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

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        return UINT32_MAX;
    }

    reclaimDeferredFreesLocked();
    maybeExecutePendingClearLocked();
    if (gState.pendingClear) {
        // Defer registration until the pending clear completes so callers never
        // cache old slot indices that are about to be wiped.
        return UINT32_MAX;
    }

    auto it = gState.resToSlot.find(res);
    if (it != gState.resToSlot.end()) {
        return it->second;
    }

    if (gState.nextFreeSlot >= kBindlessCount) {
        setErr("Bindless animated frame table full (1024 slots)");
        return UINT32_MAX;
    }

    uint32_t slot = gState.nextFreeSlot++;
    dc.device->CopyDescriptorsSimple(
        1,
        descCpu(kBindlessBase + slot),
        texView->cpuHandle,
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    FrameSlotEntry& entry = gState.frames[slot];
    entry.retainedResource = res;
    entry.resource = res;
    entry.inUse = true;

    gState.resToSlot.emplace(res, slot);
    return slot;
}

void clearFrameCache() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) {
        gState.frames.clear();
        gState.resToSlot.clear();
        gState.deferredFrees.clear();
        gState.nextFreeSlot = 0;
        gState.pendingClear = false;
        gState.cacheGen++;
        gState.lastDispatchFence = 0;
        return;
    }

    // Defer clearing bindless slots until no command list is open and all prior
    // GPU dispatches referencing these slots have completed.
    gState.pendingClear = true;
    maybeExecutePendingClearLocked();
}

uint64_t getCacheGeneration() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.cacheGen;
}

bool dispatchAtlasUpdates(CommandContext* ctx,
                          Dx12Object* atlasTex,
                          uint32_t mipLevel,
                          const AnimSpriteUpdate* updates,
                          uint32_t count) {
    return dispatchAtlasUpdatesEx(ctx, atlasTex, mipLevel, updates, count, false);
}

bool dispatchAtlasUpdatesEx(CommandContext* ctx,
                            Dx12Object* atlasTex,
                            uint32_t mipLevel,
                            const AnimSpriteUpdate* updates,
                            uint32_t count,
                            bool keepAtlasInUav) {
    if (!ctx || !ctx->commandList || !atlasTex || !atlasTex->resource || !updates || count == 0) {
        return false;
    }

    ID3D12Resource* atlasRes = atlasTex->resource.Get();

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) {
        return false;
    }

    bool isContinuation =
        gState.batchActive &&
        gState.batchCmdCtx == ctx &&
        gState.batchCmdFence == ctx->fenceValue &&
        gState.batchCmdSlot == ctx->currentListSlot &&
        gState.batchAtlasRes == atlasRes;

    D3D12_RESOURCE_DESC atlasDesc{};
    if (isContinuation && gState.cachedAtlasRes == atlasRes) {
        atlasDesc = gState.cachedAtlasDesc;
    } else {
        atlasDesc = atlasRes->GetDesc();
        gState.cachedAtlasRes = atlasRes;
        gState.cachedAtlasDesc = atlasDesc;
    }
    if ((atlasDesc.Flags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) == 0) {
        // Safe fallback: caller must fall back to vanilla upload without risking device removal.
        return false;
    }
    if (mipLevel >= atlasDesc.MipLevels) {
        return false;
    }

    DXGI_FORMAT rawFmt = (atlasTex->dxgiFormat != DXGI_FORMAT_UNKNOWN)
        ? atlasTex->dxgiFormat
        : atlasDesc.Format;
    DXGI_FORMAT uavFmt = uavFormatFor(rawFmt);
    if (isSrgbFormat(uavFmt) || uavFmt == DXGI_FORMAT_UNKNOWN) {
        return false;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        return false;
    }

    reclaimDeferredFreesLocked();
    maybeExecutePendingClearLocked();

    // Flush any pending render pass before emitting compute transitions.
    std::string flushErr;
    if (!flushPendingEndRenderPass(ctx, flushErr)) {
        setErr(flushErr);
        return false;
    }

    syncCommandListGenerationLocked(ctx);

    UINT slot = ctx->currentListSlot % kFrameSlots;
    if (gState.dispatchCursor[slot] >= kMaxDispatchesPerFrame) {
        return false;
    }
    if (count > gState.maxUpdatesPerDispatch) {
        return false;
    }
    if (gState.updateCursor[slot] + count > gState.maxUpdatesPerFrame) {
        return false;
    }

    // 1. Inspect tile sizes & interp/step distribution in one pass, then upload.
    uint32_t maxTileW = 1;
    uint32_t maxTileH = 1;
    uint32_t smallCount = 0;
    uint32_t largeCount = 0;
    uint32_t smallMaxW = 1;
    uint32_t smallMaxH = 1;
    uint32_t largeMaxW = 1;
    uint32_t largeMaxH = 1;
    uint32_t interpCount = 0;
    bool interpPrefixContiguous = true;
    bool seenStep = false;

    for (uint32_t i = 0; i < count; ++i) {
        const AnimSpriteUpdate& u = updates[i];
        uint32_t paddedW = u.width + 2u * u.padding;
        uint32_t paddedH = u.height + 2u * u.padding;
        if (paddedW > maxTileW) maxTileW = paddedW;
        if (paddedH > maxTileH) maxTileH = paddedH;
        if (paddedW <= 16u && paddedH <= 16u) {
            ++smallCount;
            if (paddedW > smallMaxW) smallMaxW = paddedW;
            if (paddedH > smallMaxH) smallMaxH = paddedH;
        } else {
            ++largeCount;
            if (paddedW > largeMaxW) largeMaxW = paddedW;
            if (paddedH > largeMaxH) largeMaxH = paddedH;
        }
        const bool isInterp = (u.flags & kFlagInterpolate) != 0u;
        if (isInterp) {
            ++interpCount;
            if (seenStep) {
                interpPrefixContiguous = false;
            }
        } else {
            seenStep = true;
        }
    }

    const bool splitTileSizes = (smallCount > 0 && largeCount > 0);
    uint32_t baseUpdate = gState.updateCursor[slot];
    AnimSpriteUpdate* dstPtr = gState.updatePtr[slot] + baseUpdate;
    if (splitTileSizes) {
        if (gState.scratchUpdates.size() < count) {
            gState.scratchUpdates.resize(count);
        }
        uint32_t wSmall = 0;
        uint32_t wLarge = smallCount;
        for (uint32_t i = 0; i < count; ++i) {
            const AnimSpriteUpdate& u = updates[i];
            uint32_t paddedW = u.width + 2u * u.padding;
            uint32_t paddedH = u.height + 2u * u.padding;
            if (paddedW <= 16u && paddedH <= 16u) {
                gState.scratchUpdates[wSmall++] = u;
            } else {
                gState.scratchUpdates[wLarge++] = u;
            }
        }
        std::memcpy(dstPtr, gState.scratchUpdates.data(),
            static_cast<size_t>(count) * sizeof(AnimSpriteUpdate));
    } else {
        std::memcpy(dstPtr, updates,
            static_cast<size_t>(count) * sizeof(AnimSpriteUpdate));
    }
    gState.updateCursor[slot] += count;

    UINT dispatchIdx = gState.dispatchCursor[slot]++;

    // 2. Reuse cached SRV (gUpdates) and UAV (gAtlasMip) descriptors per (slot, dispatchIdx).
    UINT srvIdx = dynDescIndex(slot, dispatchIdx, 0);
    UINT uavIdx = dynDescIndex(slot, dispatchIdx, 1);

    ID3D12Resource* updateBufRes = gState.updateBuf[slot].Get();
    CachedSrvDesc& srvCache = gState.srvDescCache[slot][dispatchIdx];
    if (!srvCache.valid ||
        srvCache.buffer != updateBufRes ||
        srvCache.firstElement != baseUpdate ||
        srvCache.numElements != count) {
        D3D12_SHADER_RESOURCE_VIEW_DESC srvDesc{};
        srvDesc.Format = DXGI_FORMAT_UNKNOWN;
        srvDesc.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        srvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srvDesc.Buffer.FirstElement = baseUpdate;
        srvDesc.Buffer.NumElements = count;
        srvDesc.Buffer.StructureByteStride = sizeof(AnimSpriteUpdate);
        srvDesc.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_NONE;
        dc.device->CreateShaderResourceView(updateBufRes, &srvDesc, descCpu(srvIdx));
        srvCache = { updateBufRes, baseUpdate, count, true };
    }

    CachedUavDesc& uavCache = gState.uavDescCache[slot][dispatchIdx];
    if (!uavCache.valid ||
        uavCache.resource != atlasRes ||
        uavCache.mipLevel != mipLevel ||
        uavCache.format != uavFmt) {
        D3D12_UNORDERED_ACCESS_VIEW_DESC uavDesc{};
        uavDesc.Format = uavFmt;
        uavDesc.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
        uavDesc.Texture2D.MipSlice = mipLevel;
        uavDesc.Texture2D.PlaneSlice = 0;
        dc.device->CreateUnorderedAccessView(atlasRes, nullptr, &uavDesc, descCpu(uavIdx));
        uavCache = { atlasRes, mipLevel, uavFmt, true };
    }

    // 3. Transition deduplicated source frame textures to NON_PIXEL_SHADER_RESOURCE and atlas to UAV.
    //    (When continuing a multi-mip batch, source textures are already in
    //    NON_PIXEL_SHADER_RESOURCE from mip 0 and are not transitioned back between mips.)
    D3D12_RESOURCE_BARRIER barriers[64];
    UINT bCount = 0;
    if (!isContinuation) {
        uint32_t gen = ++gState.curBarrierGen;
        if (gen == 0) {
            std::memset(gState.seenSlotGen, 0, sizeof(gState.seenSlotGen));
            gen = ++gState.curBarrierGen;
        }
        const size_t frameCount = gState.frames.size();
        for (uint32_t i = 0; i < count; ++i) {
            const AnimSpriteUpdate& u = updates[i];
            if (u.srcASlot < frameCount && u.srcASlot < kMaxBindlessFrames &&
                gState.seenSlotGen[u.srcASlot] != gen) {
                gState.seenSlotGen[u.srcASlot] = gen;
                if (gState.frames[u.srcASlot].inUse) {
                    ID3D12Resource* srcRes = gState.frames[u.srcASlot].resource;
                    if (srcRes && srcRes != atlasRes) {
                        appendTransition(ctx, srcRes,
                            D3D12_RESOURCE_STATE_COMMON,
                            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE,
                            barriers, bCount, 64);
                    }
                }
            }
            if ((u.flags & kFlagInterpolate) != 0u &&
                u.srcBSlot < frameCount && u.srcBSlot < kMaxBindlessFrames &&
                gState.seenSlotGen[u.srcBSlot] != gen) {
                gState.seenSlotGen[u.srcBSlot] = gen;
                if (gState.frames[u.srcBSlot].inUse) {
                    ID3D12Resource* srcRes = gState.frames[u.srcBSlot].resource;
                    if (srcRes && srcRes != atlasRes) {
                        appendTransition(ctx, srcRes,
                            D3D12_RESOURCE_STATE_COMMON,
                            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE,
                            barriers, bCount, 64);
                    }
                }
            }
        }
    }
    appendTransition(ctx, atlasRes,
        D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_UNORDERED_ACCESS,
        barriers, bCount, 64);
    if (bCount > 0) {
        ctx->commandList->ResourceBarrier(bCount, barriers);
    }

    // 4. Bind compute state (only on first mip of a batch) and dispatch.
    ID3D12GraphicsCommandList* list = ctx->commandList;
    const bool allStep = (interpCount == 0 && gState.psoStep != nullptr);
    const bool splitInterpStep = (!splitTileSizes && interpCount > 0 && interpCount < count &&
        interpPrefixContiguous && gState.psoStep != nullptr);
    ID3D12PipelineState* initialPso = allStep ? gState.psoStep.Get() : gState.pso.Get();
    if (!isContinuation) {
        if (gState.useBindlessHeap) {
            ID3D12DescriptorHeap* heaps[] = { scene::getBindlessHeap() };
            list->SetDescriptorHeaps(1, heaps);
            ctx->drawHeapBound = false;
        } else {
            ensureDrawHeapBound(ctx);
        }
        list->SetComputeRootSignature(gState.rootSig.Get());
        list->SetPipelineState(initialPso);
        list->SetComputeRootDescriptorTable(gState.useUnivRootSig ? 4 : 3, descGpu(kBindlessBase));
    } else {
        // Always restore initialPso on continuation mips because a prior splitInterpStep
        // dispatch leaves psoStep (CSMainStep) bound.
        list->SetPipelineState(initialPso);
    }

    list->SetComputeRootDescriptorTable(gState.useUnivRootSig ? 2 : 1, descGpu(srvIdx));
    list->SetComputeRootDescriptorTable(gState.useUnivRootSig ? 3 : 2, descGpu(uavIdx));

    if (splitTileSizes) {
        uint32_t constsSmall[4] = { smallCount, 0u, std::max(smallMaxW, smallMaxH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, constsSmall, 0);
        list->Dispatch((smallMaxW + 7u) / 8u, (smallMaxH + 7u) / 8u, smallCount);

        uint32_t constsLarge[4] = { largeCount, smallCount, std::max(largeMaxW, largeMaxH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, constsLarge, 0);
        list->Dispatch((largeMaxW + 7u) / 8u, (largeMaxH + 7u) / 8u, largeCount);
    } else if (splitInterpStep) {
        UINT groupsX = (maxTileW + 7u) / 8u;
        UINT groupsY = (maxTileH + 7u) / 8u;
        uint32_t constsInterp[4] = { interpCount, 0u, std::max(maxTileW, maxTileH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, constsInterp, 0);
        list->Dispatch(groupsX, groupsY, interpCount);

        list->SetPipelineState(gState.psoStep.Get());
        uint32_t constsStep[4] = { count - interpCount, interpCount, std::max(maxTileW, maxTileH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, constsStep, 0);
        list->Dispatch(groupsX, groupsY, count - interpCount);
    } else {
        uint32_t consts[4] = { count, 0u, std::max(maxTileW, maxTileH), 0u };
        list->SetComputeRoot32BitConstants(0, 4, consts, 0);
        UINT groupsX = (maxTileW + 7u) / 8u;
        UINT groupsY = (maxTileH + 7u) / 8u;
        list->Dispatch(groupsX, groupsY, count);
    }
    gState.lastDispatchFence = std::max(gState.lastDispatchFence, dc.queueFenceValue.load(std::memory_order_acquire) + 1);

    // 6. Collapse barriers across multi-mip dispatches: only emit the single UAV barrier,
    //    UAV -> COMMON transition, and state cache invalidation on the final mip.
    if (keepAtlasInUav) {
        gState.batchActive = true;
        gState.batchCmdCtx = ctx;
        gState.batchCmdFence = ctx->fenceValue;
        gState.batchCmdSlot = ctx->currentListSlot;
        gState.batchAtlasRes = atlasRes;
    } else {
        gState.batchActive = false;
        gState.batchCmdCtx = nullptr;
        gState.batchCmdFence = UINT64_MAX;
        gState.batchCmdSlot = UINT_MAX;
        gState.batchAtlasRes = nullptr;

        // Transitioning out of UNORDERED_ACCESS already performs a full UAV
        // execution/memory flush in D3D12, so no separate TYPE_UAV barrier is needed.
        D3D12_RESOURCE_BARRIER post[1];
        UINT postCount = 0;
        appendTransition(ctx, atlasRes,
            D3D12_RESOURCE_STATE_COMMON,
            D3D12_RESOURCE_STATE_COMMON,
            post, postCount, 1);
        if (postCount > 0) {
            list->ResourceBarrier(postCount, post);
        }

        // Compute dispatch only clobbers the bound PSO, not graphics IA/OM/RS/table state.
        ctx->cachedPso = nullptr;
        ctx->currentPipeline = nullptr;
    }
    return true;
}

void finalizeAtlas(CommandContext* ctx, Dx12Object* atlasTex) {
    if (!ctx || !ctx->commandList || !atlasTex || !atlasTex->resource) {
        return;
    }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.batchActive || gState.batchAtlasRes != atlasTex->resource.Get()) {
        return;
    }
    gState.batchActive = false;
    gState.batchCmdCtx = nullptr;
    gState.batchCmdFence = UINT64_MAX;
    gState.batchCmdSlot = UINT_MAX;
    gState.batchAtlasRes = nullptr;

    ID3D12Resource* atlasRes = atlasTex->resource.Get();
    // Transitioning out of UNORDERED_ACCESS already performs a full UAV
    // execution/memory flush in D3D12, so no separate TYPE_UAV barrier is needed.
    D3D12_RESOURCE_BARRIER post[1];
    UINT postCount = 0;
    appendTransition(ctx, atlasRes,
        D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_COMMON,
        post, postCount, 1);
    if (postCount > 0) {
        ctx->commandList->ResourceBarrier(postCount, post);
    }

    // Compute dispatch only clobbers the bound PSO, not graphics IA/OM/RS/table state.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
}

}  // namespace dx12mc::gpu_anim_tex
