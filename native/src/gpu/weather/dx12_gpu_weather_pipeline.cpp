// Pipeline, descriptor, and buffer helpers for GPU-driven D3D12 weather.

#include "dx12_gpu_weather_internal.h"
#include "dx12_gpu_weather_shaders.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <d3dcompiler.h>

#include <cstring>

namespace dx12mc::gpu_weather {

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
    D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
    h.ptr += static_cast<SIZE_T>(scene::kBindlessWeatherBase + index) * scene::getSrvDescSize();
    return h;
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
    h.ptr += static_cast<UINT64>(scene::kBindlessWeatherBase + index) * scene::getSrvDescSize();
    return h;
}

UINT batchDescBase(UINT slot, UINT batchIdx) {
    return ((slot % kFrameSlots) * kMaxBatchesPerFrame + (batchIdx % kMaxBatchesPerFrame)) * kDescStride;
}

void ensureWhiteTexUploadedLocked(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) {
        return;
    }
    scene::ensureWhiteTexUploaded(ctx->commandList);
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
    ComPtr<ID3DBlob> vs = compileShader(kWeatherShaderSrc, "VSMain", "vs_5_1", "gpu_weather_vs_v5");
    if (!vs) return false;
    ComPtr<ID3DBlob> ps = compileShader(kWeatherShaderSrc, "PSMain", "ps_5_1", "gpu_weather_ps_v5");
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

    gState.whiteTex.Reset();

    gState.rootSig.Reset();
    gState.frameSlot = 0;
    gState.lastFrameFlags = 0;
}

}  // namespace dx12mc::gpu_weather
