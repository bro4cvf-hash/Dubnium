// Pipeline, descriptor, and buffer helpers for GPU-instanced D3D12 UI & Text.

#include "dx12_gpu_ui_text_internal.h"
#include "dx12_gpu_ui_text_shaders.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <d3dcompiler.h>

#include <cstring>

namespace dx12mc::gpu_ui_text {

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
    const char* label, const D3D_SHADER_MACRO* defines) {
    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    UINT flags = D3DCOMPILE_OPTIMIZATION_LEVEL3;
    HRESULT hr = psocache::compileShaderCached(src, std::strlen(src), label, defines, nullptr,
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
    const uint32_t slot = (index < kUiBindlessBase)
        ? (scene::kBindlessUiFrameBase + index)
        : (scene::kBindlessUiTexBase + (index - kUiBindlessBase));
    h.ptr += static_cast<SIZE_T>(slot) * scene::getSrvDescSize();
    return h;
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
    const uint32_t slot = (index < kUiBindlessBase)
        ? (scene::kBindlessUiFrameBase + index)
        : (scene::kBindlessUiTexBase + (index - kUiBindlessBase));
    h.ptr += static_cast<UINT64>(slot) * scene::getSrvDescSize();
    return h;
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
    if (!gState.whiteTex || scene::getBindlessHeap() == nullptr) {
        return;
    }
    for (UINT i = 0; i < gState.uiTexCapacity; ++i) {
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
    for (uint32_t i = 0; i < gState.uiTexCapacity; ++i) {
        gState.uiTexRetained[i].Reset();
    }
    gState.nextUiTexSlot = 0;
    gState.uiTexTableFullLogged = false;
    gState.pendingClear = false;

    if (scene::getBindlessHeap() != nullptr) {
        fillUiBindlessWhiteLocked(dc.device.Get());
    }
}

void ensureWhiteTexUploadedLocked(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) {
        return;
    }
    scene::ensureWhiteTexUploaded(ctx->commandList);
}

bool createGlyphRootSignatureLocked(ID3D12Device* /*dev*/) {
    ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
    if (!sRootSig) {
        setErr("dx12_scene universal root signature unavailable for gpu_ui_text glyph");
        return false;
    }
    gState.glyphRootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
    return true;
}

bool createUiRootSignatureLocked(ID3D12Device* /*dev*/) {
    ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
    if (!sRootSig) {
        setErr("dx12_scene universal root signature unavailable for gpu_ui_text ui");
        return false;
    }
    gState.uiRootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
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
    const bool tier1 = gState.tier1;
    const D3D_SHADER_MACRO t1Defs[] = { { "UI_TEX_SLOTS", "128" }, { nullptr, nullptr } };
    const D3D_SHADER_MACRO* uDefs = tier1 ? t1Defs : nullptr;
    ComPtr<ID3DBlob> uVs = compileShader(kUiQuadShaderSrc, "VSMain", "vs_5_1",
        tier1 ? "gpu_ui_text_ui_vs_t1" : "gpu_ui_text_ui_vs", uDefs);
    if (!uVs) return false;
    ComPtr<ID3DBlob> uPs = compileShader(kUiQuadShaderSrc, "PSMain", "ps_5_1",
        tier1 ? "gpu_ui_text_ui_ps_t1" : "gpu_ui_text_ui_ps", uDefs);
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

        const char* kUiRsId = tier1 ? "gpu_ui_quad_v3_t1" : "gpu_ui_quad_v3";
        const uint32_t uiVariant = static_cast<uint32_t>(hd) | (tier1 ? 0x10u : 0u);
        const psocache::Key128 uiKey = psocache::computeGraphicsPsoKey(
            upsd, kUiRsId, std::strlen(kUiRsId), uiVariant);
        if (FAILED(psocache::getOrCreateGraphicsPso(dev, uiKey, upsd, IID_PPV_ARGS(&gState.uiPsos[hd])))) {
            setErr("CreateGraphicsPipelineState failed for gpu_ui_text UI PSO");
            return false;
        }
    }

    return true;
}

void shutdownLocked() {
    gState.ready = false;
    gState.tier1 = false;
    gState.uiTexCapacity = kMaxUiTextures;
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

    gState.whiteTex.Reset();

    gState.glyphRootSig.Reset();
    gState.uiRootSig.Reset();
    gState.frameSlot = 0;
    gState.lastFrameFlags = 0;
}

}  // namespace dx12mc::gpu_ui_text
