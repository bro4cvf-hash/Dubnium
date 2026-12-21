// Compute/graphics pipeline creation and Hi-Z texture setup for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"
#include "dx12_gpu_terrain_shaders_cull_a.h"
#include "dx12_gpu_terrain_shaders_cull_b.h"
#include "dx12_gpu_terrain_shaders_gfx.h"
#include "dx12_gpu_terrain_shaders_hiz_pass1.h"
#include "dx12_gpu_terrain_shaders_hiz_pass2.h"
#include "dx12_gpu_terrain_shaders_sort_a.h"
#include "dx12_gpu_terrain_shaders_sort_b.h"

namespace dx12mc::gpu_terrain::detail {

bool createComputePipelines(ID3D12Device* dev) {
    ID3D12RootSignature* univRs = gState.univRootSig.Get();
    if (!univRs) {
        setErr("Universal root signature not initialized for compute pipelines");
        return false;
    }

    auto pass1Blob = compileShader(kHiZPass1Cs, "cs_5_1", nullptr, "gpu_terrain_hiz_pass1");
    auto pass2Blob = compileShader(kHiZPass2Cs, "cs_5_1", nullptr, "gpu_terrain_hiz_pass2");
    auto downBlob = compileShader(kHiZDownsampleCs, "cs_5_1", nullptr, "gpu_terrain_hiz_down");
    if (!pass1Blob || !pass2Blob || !downBlob) return false;

    static const char kHizRsId[] = "gpu_terrain_hiz_univ_v2";
    D3D12_COMPUTE_PIPELINE_STATE_DESC cpsd{};
    cpsd.pRootSignature = univRs;
    cpsd.CS = { pass1Blob->GetBufferPointer(), pass1Blob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kHizRsId, sizeof(kHizRsId) - 1, 0u),
            cpsd, IID_PPV_ARGS(&gState.hizPass1Pso)))) {
        setErr("Create HiZ pass1 PSO failed");
        return false;
    }
    cpsd.CS = { pass2Blob->GetBufferPointer(), pass2Blob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kHizRsId, sizeof(kHizRsId) - 1, 1u),
            cpsd, IID_PPV_ARGS(&gState.hizPass2Pso)))) {
        setErr("Create HiZ pass2 PSO failed");
        return false;
    }
    cpsd.CS = { downBlob->GetBufferPointer(), downBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kHizRsId, sizeof(kHizRsId) - 1, 2u),
            cpsd, IID_PPV_ARGS(&gState.hizDownsamplePso)))) {
        setErr("Create HiZ downsample PSO failed");
        return false;
    }

    static const char kCullRsId[] = "gpu_terrain_cull_univ_v3";
    const std::string cullSrc = std::string(kCullCsPart1) + kCullCsPart2;
    auto cullBlob = compileShader(cullSrc.c_str(), "cs_5_1", nullptr, "gpu_terrain_cull");
    if (!cullBlob) return false;
    cpsd.pRootSignature = univRs;
    cpsd.CS = { cullBlob->GetBufferPointer(), cullBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kCullRsId, sizeof(kCullRsId) - 1, 0u),
            cpsd, IID_PPV_ARGS(&gState.cullPso)))) {
        setErr("Create cull PSO failed");
        return false;
    }

    D3D_SHADER_MACRO transOnlyMacros[] = { { "TRANSLUCENT_ONLY", "1" }, { nullptr, nullptr } };
    auto cullTransBlob = compileShader(cullSrc.c_str(), "cs_5_1", transOnlyMacros, "gpu_terrain_cull_translucent");
    if (!cullTransBlob) return false;
    cpsd.CS = { cullTransBlob->GetBufferPointer(), cullTransBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kCullRsId, sizeof(kCullRsId) - 1, 1u),
            cpsd, IID_PPV_ARGS(&gState.cullTranslucentOnlyPso)))) {
        setErr("Create translucent cull PSO failed");
        return false;
    }

    static const char kSortRsId[] = "gpu_terrain_sort_univ_v4";
    auto sortBlob = compileShader(kTranslucentSortCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort");
    auto sortInitBlob = compileShader(kTranslucentSortInitCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort_init");
    auto sortStepBlob = compileShader(kTranslucentSortStepCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort_step");
    auto sortLocalBlob = compileShader(kTranslucentSortLocalMergeCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort_local");
    auto sortScatterBlob = compileShader(kTranslucentSortScatterCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort_scatter");
    if (!sortBlob || !sortInitBlob || !sortStepBlob || !sortLocalBlob || !sortScatterBlob) return false;
    cpsd.pRootSignature = univRs;
    cpsd.CS = { sortBlob->GetBufferPointer(), sortBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 0u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortPso)))) {
        setErr("Create translucent sort PSO failed");
        return false;
    }
    cpsd.CS = { sortInitBlob->GetBufferPointer(), sortInitBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 1u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortInitPso)))) {
        setErr("Create translucent sort init PSO failed");
        return false;
    }
    cpsd.CS = { sortStepBlob->GetBufferPointer(), sortStepBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 2u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortStepPso)))) {
        setErr("Create translucent sort step PSO failed");
        return false;
    }
    cpsd.CS = { sortLocalBlob->GetBufferPointer(), sortLocalBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 3u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortLocalMergePso)))) {
        setErr("Create translucent sort local merge PSO failed");
        return false;
    }
    cpsd.CS = { sortScatterBlob->GetBufferPointer(), sortScatterBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 4u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortScatterPso)))) {
        setErr("Create translucent sort scatter PSO failed");
        return false;
    }
    return true;
}

bool createGraphicsPipelines(ID3D12Device* dev) {
    ID3D12RootSignature* univRs = gState.univRootSig.Get();
    if (!univRs) {
        setErr("Universal root signature not initialized for graphics pipelines");
        return false;
    }

    // Command signature: 20-byte stride (pure DrawIndexed; sectionIdx via StartInstanceLocation + VB slot 1).
    D3D12_INDIRECT_ARGUMENT_DESC args[1] = {};
    args[0].Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW_INDEXED;

    D3D12_COMMAND_SIGNATURE_DESC csd{};
    csd.ByteStride = sizeof(GpuTerrainDrawCmd);
    csd.NumArgumentDescs = 1;
    csd.pArgumentDescs = args;
    if (FAILED(dev->CreateCommandSignature(&csd, nullptr,
            IID_PPV_ARGS(&gState.cmdSig)))) {
        setErr("Create CommandSignature failed");
        return false;
    }

    std::string vsSrc = std::string(kTerrainVsHeader) +
        (gState.use20ByteVerts ? kTerrainVs20 : kTerrainVs16);
    auto vsBlob = compileShader(vsSrc.c_str(), "vs_5_1", nullptr, "gpu_terrain_vs");
    auto psSolidBlob = compileShader(kTerrainPsBody, "ps_5_1", nullptr, "gpu_terrain_ps_solid");
    D3D_SHADER_MACRO cutoutMacros[] = { { "CUTOUT_PASS", "1" }, { nullptr, nullptr } };
    auto psCutoutBlob = compileShader(kTerrainPsBody, "ps_5_1", cutoutMacros, "gpu_terrain_ps_cutout");
    if (!vsBlob || !psSolidBlob || !psCutoutBlob) return false;

    D3D12_INPUT_ELEMENT_DESC layout16[] = {
        { "POSITION", 0, DXGI_FORMAT_R32G32B32A32_UINT, 0, 0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "SECTION_IDX", 0, DXGI_FORMAT_R32_UINT, 1, 0, D3D12_INPUT_CLASSIFICATION_PER_INSTANCE_DATA, 1 },
    };
    D3D12_INPUT_ELEMENT_DESC layout20[] = {
        { "TEXCOORD", 0, DXGI_FORMAT_R32G32B32_UINT, 0, 0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "TEXCOORD", 1, DXGI_FORMAT_R32G32_FLOAT, 0, 12, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "SECTION_IDX", 0, DXGI_FORMAT_R32_UINT, 1, 0, D3D12_INPUT_CLASSIFICATION_PER_INSTANCE_DATA, 1 },
    };

    for (int pass = 0; pass < 3; ++pass) {
        for (int hasDepth = 0; hasDepth < 2; ++hasDepth) {
            for (int revZ = 0; revZ < 2; ++revZ) {
                for (int flipY = 0; flipY < 2; ++flipY) {
                    D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                    gpsd.pRootSignature = univRs;
                    gpsd.VS = { vsBlob->GetBufferPointer(), vsBlob->GetBufferSize() };
                    // Translucent reuses psSolidBlob (no discard, preserves alpha + fog lerp).
                    ID3DBlob* ps = (pass == kPassCutout) ? psCutoutBlob.Get() : psSolidBlob.Get();
                    gpsd.PS = { ps->GetBufferPointer(), ps->GetBufferSize() };
                    auto& rt = gpsd.BlendState.RenderTarget[0];
                    if (pass == kPassTranslucent) {
                        rt.BlendEnable = TRUE;
                        rt.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                        rt.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                        rt.BlendOp = D3D12_BLEND_OP_ADD;
                        rt.SrcBlendAlpha = D3D12_BLEND_ONE;
                        rt.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                        rt.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                    }
                    rt.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
                    gpsd.SampleMask = UINT_MAX;
                    gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
                    // MC 26.2 CUTOUT_TERRAIN and SOLID_TERRAIN both use BACK-face culling!
                    // Models like flowerbed_1 (pink_petals/wildflowers) and cross (flowers/grass)
                    // emit two coplanar opposite-facing quads (up+down, north+south, east+west) at
                    // identical coordinates; CULL_MODE_NONE causes them to Z-fight and flicker!
                    gpsd.RasterizerState.CullMode = D3D12_CULL_MODE_BACK;
                    gpsd.RasterizerState.FrontCounterClockwise = flipY ? FALSE : TRUE;
                    gpsd.RasterizerState.DepthClipEnable = TRUE;
                    gpsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
                    gpsd.NumRenderTargets = 1;
                    gpsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
                    gpsd.SampleDesc.Count = 1;

                    if (gState.use20ByteVerts) {
                        gpsd.InputLayout = { layout20, _countof(layout20) };
                    } else {
                        gpsd.InputLayout = { layout16, _countof(layout16) };
                    }

                    if (hasDepth) {
                        gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                        gpsd.DepthStencilState.DepthEnable = TRUE;
                        // Translucent color keeps depth write OFF (no ladder striping from double-sided
                        // water); gfxPsoTransDepth writes depth afterward so clouds stay occluded.
                        gpsd.DepthStencilState.DepthWriteMask = (pass == kPassTranslucent)
                            ? D3D12_DEPTH_WRITE_MASK_ZERO : D3D12_DEPTH_WRITE_MASK_ALL;
                        gpsd.DepthStencilState.DepthFunc = revZ
                            ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                            : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                    } else {
                        gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                        gpsd.DepthStencilState.DepthEnable = FALSE;
                    }

                    static const char kGfxRsId[] = "gpu_terrain_gfx_univ_v4";
                    const uint32_t gfxVariant = static_cast<uint32_t>((pass << 3) | (hasDepth << 2) | (revZ << 1) | flipY);
                    const psocache::Key128 gfxKey = psocache::computeGraphicsPsoKey(
                        gpsd, kGfxRsId, sizeof(kGfxRsId) - 1, gfxVariant);
                    if (FAILED(psocache::getOrCreateGraphicsPso(dev, gfxKey, gpsd,
                            IID_PPV_ARGS(&gState.gfxPso[pass][hasDepth][revZ][flipY])))) {
                        setErr("CreateGraphicsPipelineState failed");
                        return false;
                    }
                }
            }
        }
    }
    static const char kGfxTransDepthRsId[] = "gpu_terrain_trans_depth_v1";
    for (int r = 0; r < 2; ++r) {
        for (int f = 0; f < 2; ++f) {
            D3D12_GRAPHICS_PIPELINE_STATE_DESC d{};
            d.pRootSignature = univRs;
            d.VS = { vsBlob->GetBufferPointer(), vsBlob->GetBufferSize() };
            d.PS = { nullptr, 0 };  // Zero pixel shader cost; color write mask is 0.
            d.BlendState.RenderTarget[0].RenderTargetWriteMask = 0;
            d.SampleMask = UINT_MAX;
            d.RasterizerState = { D3D12_FILL_MODE_SOLID, D3D12_CULL_MODE_BACK, f ? FALSE : TRUE, 0, 0.0f, 0.0f, TRUE };
            d.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
            d.NumRenderTargets = 1;
            d.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
            d.DSVFormat = DXGI_FORMAT_D32_FLOAT;
            d.SampleDesc.Count = 1;
            d.InputLayout = gState.use20ByteVerts ? D3D12_INPUT_LAYOUT_DESC{ layout20, _countof(layout20) } : D3D12_INPUT_LAYOUT_DESC{ layout16, _countof(layout16) };
            d.DepthStencilState.DepthEnable = TRUE;
            d.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ALL;
            d.DepthStencilState.DepthFunc = r ? D3D12_COMPARISON_FUNC_GREATER_EQUAL : D3D12_COMPARISON_FUNC_LESS_EQUAL;
            const auto key = psocache::computeGraphicsPsoKey(d, kGfxTransDepthRsId, sizeof(kGfxTransDepthRsId) - 1, static_cast<uint32_t>((r << 1) | f));
            if (FAILED(psocache::getOrCreateGraphicsPso(dev, key, d, IID_PPV_ARGS(&gState.gfxPsoTransDepth[r][f])))) {
                setErr("CreateGraphicsPipelineState (transDepth) failed"); return false;
            }
        }
    }
    return true;
}

bool ensureHiZTexture(ID3D12Device* dev, int w, int h) {
    if (w < 1) w = 1;
    if (h < 1) h = 1;
    if (gState.hizTex && gState.hizWidth == w && gState.hizHeight == h) {
        return true;
    }
    UINT mips = 1;
    int mw = w, mh = h;
    while ((mw > 1 || mh > 1) && mips < kHiZMipMax) {
        mw = std::max(1, mw >> 1);
        mh = std::max(1, mh >> 1);
        ++mips;
    }

    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = D3D12_HEAP_TYPE_DEFAULT;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    rd.Width = static_cast<UINT64>(w);
    rd.Height = static_cast<UINT>(h);
    rd.DepthOrArraySize = 1;
    rd.MipLevels = static_cast<UINT16>(mips);
    rd.Format = DXGI_FORMAT_R32_FLOAT;
    rd.SampleDesc.Count = 1;
    rd.Flags = D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;

    ComPtr<ID3D12Resource> tex;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE, nullptr, IID_PPV_ARGS(&tex)))) {
        setErr("Create HiZ texture failed");
        return false;
    }
    gState.hizTex = std::move(tex);
    gState.hizWidth = w;
    gState.hizHeight = h;
    gState.hizMipCount = mips;
    gState.hizValid = false;
    gState.hizLastReverseZ = UINT32_MAX;
    gState.hizLastDepthRes = nullptr;
    gState.hizBuiltGeometryRevision = UINT64_MAX;

    // Pre-create and cache all Hi-Z mip SRV/UAV descriptors across all frame slots
    // for 2-pass LDS buildHiZ() (Pass 1: mips 0..5, Pass 2: mips 6..13).
    if (gState.useBindlessHeap ? (scene::getBindlessHeap() != nullptr) : (deviceContextForJni().drawHeap != nullptr)) {
        auto makeMipUav = [&](UINT slot, UINT descOff, UINT mipSlice) {
            D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
            uav.Format = DXGI_FORMAT_R32_FLOAT;
            uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
            uav.Texture2D.MipSlice = std::min(mipSlice, mips - 1);
            dev->CreateUnorderedAccessView(gState.hizTex.Get(), nullptr, &uav, descCpu(slot, descOff));
        };
        auto makeMipSrv = [&](UINT slot, UINT descOff, UINT mipSlice) {
            D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
            srv.Format = DXGI_FORMAT_R32_FLOAT;
            srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
            srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            srv.Texture2D.MostDetailedMip = std::min(mipSlice, mips - 1);
            srv.Texture2D.MipLevels = 1;
            dev->CreateShaderResourceView(gState.hizTex.Get(), &srv, descCpu(slot, descOff));
        };

        for (UINT s = 0; s < kFrameSlots; ++s) {
            // Pass 1 table [0..8]: t0 written dynamically on depthTex change, u0..u7 = mips 0..5 + dummies
            for (UINT i = 0; i < 8; ++i) {
                makeMipUav(s, kDescBaseHiZPass1 + 1 + i, (i < 6) ? i : 0u);
            }
            // Pass 2 table [9..17]: t0 = mip 5, u0..u7 = mips 6..13 (clamped to dummy mip 0 if <14)
            makeMipSrv(s, kDescBaseHiZPass2 + 0, 5u);
            for (UINT i = 0; i < 8; ++i) {
                UINT m = 6u + i;
                makeMipUav(s, kDescBaseHiZPass2 + 1 + i, (m < mips) ? m : 0u);
            }
            // Fallback table [18..26]: dummy UAVs for u1..u7 (t0, u0 updated per mip in >4K fallback)
            for (UINT i = 1; i < 8; ++i) {
                makeMipUav(s, kDescBaseHiZFallback + 1 + i, 0u);
            }

            gState.hizCachedDepthRes[s] = nullptr;
            gState.hizCachedDepthFmt[s] = DXGI_FORMAT_UNKNOWN;
            gState.cullCachedHizRes[s] = nullptr;
            for (UINT t = 0; t < kMaxTransientPassTables; ++t) {
                gState.meshPassCache[s][t].hizRes = nullptr;
                gState.meshPassCache[s][t].hizMips = 0;
            }
        }
    }
    return true;
}

}  // namespace dx12mc::gpu_terrain::detail
