// Root signature, PSO matrix, shutdown cleanup, and descriptor writes for dx12_gpu_items.

#include "dx12_gpu_items_internal.h"
#include "dx12_gpu_items_shaders.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"

namespace dx12mc::gpu_items {

// ---------------------------------------------------------------------------
// Root Signature & PSO Creation
// ---------------------------------------------------------------------------

bool createRootSignatureLocked(ID3D12Device* /*dev*/) {
    ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
    if (!sRootSig) {
        setErr("dx12_scene universal root signature unavailable for gpu_items");
        return false;
    }
    gState.rootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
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
            gState.cachedInstOff[s][b] = UINT32_MAX;
            gState.cachedInstCnt[s][b] = 0;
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

    gState.whiteTex.Reset();

    gState.rootSig.Reset();
    gState.frameSlot = 0;
    gState.lastFrameFlags = 0;
}

void writeBatchDescriptorsLocked(ID3D12Device* dev, UINT slot, UINT batchIdx, UINT base,
                                 ID3D12Resource* instBuf, uint32_t instOffset, uint32_t instCount,
                                 Dx12Object* atlasTex, Dx12Object* lightmapTex) {
    // t0: StructuredBuffer<GpuItemInstance> (cached per slot/batch)
    if (gState.cachedInstOff[slot][batchIdx] != instOffset ||
        gState.cachedInstCnt[slot][batchIdx] != instCount) {
        D3D12_SHADER_RESOURCE_VIEW_DESC instSrv{};
        instSrv.Format = DXGI_FORMAT_UNKNOWN;
        instSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        instSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        instSrv.Buffer.FirstElement = instOffset;
        instSrv.Buffer.NumElements = instCount;
        instSrv.Buffer.StructureByteStride = sizeof(GpuItemInstance);
        dev->CreateShaderResourceView(instBuf, &instSrv, descCpu(base + kDescInstances));
        gState.cachedInstOff[slot][batchIdx] = instOffset;
        gState.cachedInstCnt[slot][batchIdx] = instCount;
    }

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

}  // namespace dx12mc::gpu_items
