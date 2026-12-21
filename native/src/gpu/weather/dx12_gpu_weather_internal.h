#pragma once

#include "dx12_gpu_weather.h"

#include <d3d12.h>
#include <wrl/client.h>

#include <cstdint>
#include <mutex>
#include <string>

namespace dx12mc::gpu_weather {

using Microsoft::WRL::ComPtr;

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
    uint32_t cachedColOffset[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedColCount[kFrameSlots][kMaxBatchesPerFrame] = {};

    ComPtr<ID3D12RootSignature> rootSig;
    // [hasDepth: 0,1][revZ: 0,1]
    ComPtr<ID3D12PipelineState> psos[2][2];

    ComPtr<ID3D12Resource> columnBuf[kFrameSlots];
    GpuWeatherColumn* columnPtr[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    D3D12_GPU_VIRTUAL_ADDRESS frameUniformGpuVa[kFrameSlots] = {};

    // 1x1 white fallback Texture2D (AddRef alias of dx12_scene shared whiteTex)
    ComPtr<ID3D12Resource> whiteTex;
    D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrvDesc{};
};

extern State gState;

void setErr(const std::string& msg);
ComPtr<ID3D12Resource> createUploadBuffer(ID3D12Device* dev, UINT64 byteSize);
ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label);
D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index);
D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index);
UINT batchDescBase(UINT slot, UINT batchIdx);
void ensureWhiteTexUploadedLocked(CommandContext* ctx);
bool createRootSignatureLocked(ID3D12Device* dev);
bool createPsosLocked(ID3D12Device* dev);
void shutdownLocked();

}  // namespace dx12mc::gpu_weather
