// Pipeline, descriptor, and buffer helpers for GPU-driven D3D12 weather.

#include "dx12_gpu_weather_internal.h"
#include "dx12_gpu_weather_shaders.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

namespace dx12mc::gpu_weather {

void setErr(const std::string& msg) {
    gState.lastError = msg;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    return gpu_d3d::bindlessCpu(scene::kBindlessWeatherBase + index);
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    return gpu_d3d::bindlessGpu(scene::kBindlessWeatherBase + index);
}

UINT batchDescBase(UINT slot, UINT batchIdx) {
    return ((slot % kFrameSlots) * kMaxBatchesPerFrame + (batchIdx % kMaxBatchesPerFrame)) * kDescStride;
}

bool createRootSignatureLocked(ID3D12Device* /*dev*/) {
    ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
    if (!sRootSig) {
        setErr("dx12_scene universal root signature unavailable for gpu_weather");
        return false;
    }
    gState.rootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
    return true;
}

bool createPsosLocked(ID3D12Device* dev) {
    std::string err;
    ComPtr<ID3DBlob> vs = gpu_d3d::compileShader(kWeatherShaderSrc, "VSMain", "vs_5_1", "gpu_weather_vs_v5", nullptr, &err);
    if (!vs) { if (!err.empty()) setErr(err); return false; }
    ComPtr<ID3DBlob> ps = gpu_d3d::compileShader(kWeatherShaderSrc, "PSMain", "ps_5_1", "gpu_weather_ps_v5", nullptr, &err);
    if (!ps) { if (!err.empty()) setErr(err); return false; }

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

            static const char kWeatherRsId[] = "gpu_weather_v5";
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
            gState.cachedColOffset[s][b] = UINT32_MAX;
            gState.cachedColCount[s][b] = 0;
        }
    }

    for (int hd = 0; hd < 2; ++hd) {
        for (int rz = 0; rz < 2; ++rz) {
            gState.psos[hd][rz].Reset();
        }
    }

    gState.rootSig.Reset();
    gState.frameSlot = 0;
    gState.lastFrameFlags = 0;
}

}  // namespace dx12mc::gpu_weather
