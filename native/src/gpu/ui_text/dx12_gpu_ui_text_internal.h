#pragma once

#include "dx12_gpu_ui_text.h"

#include <d3d12.h>
#include <wrl/client.h>

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>

namespace dx12mc::gpu_ui_text {

using Microsoft::WRL::ComPtr;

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
static constexpr UINT kTier1UiTexCount = 128;                        // Tier 1 hardware cap [0..127]

static constexpr UINT kTotalDescCount = kUiBindlessBase + kUiBindlessCount;  // 749

static constexpr UINT kDescGlyphs   = 0;  // t0
static constexpr UINT kDescFont     = 1;  // t1
static constexpr UINT kDescLightmap = 2;  // t2

// ---------------------------------------------------------------------------
// Internal State
// ---------------------------------------------------------------------------

struct State {
    std::mutex mutex;
    bool ready = false;
    bool tier1 = false;
    uint32_t uiTexCapacity = kMaxUiTextures;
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
    uint32_t cachedGlyphOff[kFrameSlots][kMaxGlyphBatchesPerFrame] = {};
    uint32_t cachedGlyphCnt[kFrameSlots][kMaxGlyphBatchesPerFrame] = {};

    ComPtr<ID3D12RootSignature> glyphRootSig;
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
    D3D12_GPU_VIRTUAL_ADDRESS frameUniformGpuVa[kFrameSlots] = {};

    // Bindless UI texture cache (slots [0..511])
    std::unordered_map<ID3D12Resource*, uint32_t> uiTexToSlot;
    ComPtr<ID3D12Resource> uiTexRetained[kMaxUiTextures];
    uint32_t nextUiTexSlot = 0;
    bool uiTexTableFullLogged = false;
    bool pendingClear = false;
    uint64_t lastDispatchFence = 0;

    // 1x1 white fallback Texture2D (AddRef alias of dx12_scene shared whiteTex)
    ComPtr<ID3D12Resource> whiteTex;
    D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrvDesc{};
};

extern State gState;

void setErr(const std::string& msg);
ComPtr<ID3D12Resource> createUploadBuffer(ID3D12Device* dev, UINT64 byteSize);
ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label, const D3D_SHADER_MACRO* defines = nullptr);
D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index);
D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index);
UINT glyphBatchDescBase(UINT slot, UINT batchIdx);
UINT uiBatchDescBase(UINT slot, UINT batchIdx);
void fillUiBindlessWhiteLocked(ID3D12Device* dev);
void maybeExecutePendingClearLocked();
void ensureWhiteTexUploadedLocked(CommandContext* ctx);
bool createGlyphRootSignatureLocked(ID3D12Device* dev);
bool createUiRootSignatureLocked(ID3D12Device* dev);
bool createPsosLocked(ID3D12Device* dev);
void shutdownLocked();

}  // namespace dx12mc::gpu_ui_text
