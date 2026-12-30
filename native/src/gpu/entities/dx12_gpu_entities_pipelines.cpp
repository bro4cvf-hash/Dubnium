// CommandSignature and entity/shadow PSO matrix creation for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"
#include "dx12_gpu_entities_hlsl_common.h"
#include "dx12_gpu_entities_shaders_a.h"
#include "dx12_gpu_entities_shaders_b.h"

#include "dx12_pso_cache.h"

#include <cstring>

namespace dx12mc::gpu_entities {

bool createRootSigAndPipelines(ID3D12Device* dev) {
    ID3D12RootSignature* univRs = scene::getUniversalRootSignature();
    if (!univRs) {
        setErr("Universal root signature unavailable for gpu_entities");
        return false;
    }
    gState.rootSig = univRs;

    // Command signature: 24-byte stride (1 root constant instanceIdx + DrawIndexed)
    D3D12_INDIRECT_ARGUMENT_DESC args[2] = {};
    args[0].Type = D3D12_INDIRECT_ARGUMENT_TYPE_CONSTANT;
    args[0].Constant.RootParameterIndex = 0u;
    args[0].Constant.DestOffsetIn32BitValues = 0;
    args[0].Constant.Num32BitValuesToSet = 1;

    args[1].Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW_INDEXED;

    D3D12_COMMAND_SIGNATURE_DESC csd{};
    csd.ByteStride = sizeof(GpuEntityDrawCmd);
    csd.NumArgumentDescs = 2;
    csd.pArgumentDescs = args;
    if (FAILED(dev->CreateCommandSignature(&csd, gState.rootSig.Get(),
            IID_PPV_ARGS(&gState.cmdSig)))) {
        setErr("Create entity CommandSignature failed");
        return false;
    }

    // Compile SM 5.1 entity (IA + vertex-pulling) & shadow shaders
    const bool isTier1 = gState.tier1Mode.load(std::memory_order_relaxed);
    const D3D_SHADER_MACRO tier1Defines[] = {
        { "ENTITY_SKIN_TEX_SLOTS", "128" },
        { nullptr, nullptr }
    };
    const D3D_SHADER_MACRO* entDefines = isTier1 ? tier1Defines : nullptr;
    const std::string entShaderSrc = std::string(kEntityHlslCommon) + kEntityShaderSrc;
    auto entVs = compileShader(entShaderSrc.c_str(), "VSMain", "vs_5_1", "gpu_entities_vs", entDefines);
    auto entPullVs = compileShader(entShaderSrc.c_str(), "VSMainPull", "vs_5_1", "gpu_entities_pull_vs", entDefines);
    auto entOpaquePs = compileShader(entShaderSrc.c_str(), "PSMainOpaque", "ps_5_1", "gpu_entities_opaque_ps", entDefines);
    auto entCutoutPs = compileShader(entShaderSrc.c_str(), "PSMainCutout", "ps_5_1", "gpu_entities_cutout_ps", entDefines);
    auto entGlintPs = compileShader(entShaderSrc.c_str(), "PSGlintMain", "ps_5_1", "gpu_entities_glint_ps", entDefines);
    auto entOutlinePs = compileShader(entShaderSrc.c_str(), "PSOutlineMain", "ps_5_1", "gpu_entities_outline_ps", entDefines);
    auto shdVs = compileShader(kShadowShaderSrc, "VSMain", "vs_5_1", "gpu_shadows_vs");
    auto shdPs = compileShader(kShadowShaderSrc, "PSMain", "ps_5_1", "gpu_shadows_ps");
    if (!entVs || !entPullVs || !entOpaquePs || !entCutoutPs || !entGlintPs || !entOutlinePs || !shdVs || !shdPs) return false;

    D3D12_INPUT_ELEMENT_DESC entLayout[] = {
        { "POSITION", 0, DXGI_FORMAT_R32G32B32_FLOAT, 0,  0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "TEXCOORD", 0, DXGI_FORMAT_R32G32_FLOAT,    0, 12, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "NORMAL",   0, DXGI_FORMAT_R8G8B8A8_SNORM,  0, 20, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
    };

    for (int pass = 0; pass < kPassCount; ++pass) {
        for (int hasDepth = 0; hasDepth < 2; ++hasDepth) {
            for (int revZ = 0; revZ < 2; ++revZ) {
                D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                gpsd.pRootSignature = gState.rootSig.Get();
                gpsd.VS = { entVs->GetBufferPointer(), entVs->GetBufferSize() };
                ID3DBlob* psBlob = (pass == kPassOutlineNoCull) ? entOutlinePs.Get()
                    : (pass == kPassGlintAdditive) ? entGlintPs.Get()
                    : (pass == kPassOpaque) ? entOpaquePs.Get()
                    : entCutoutPs.Get();
                gpsd.PS = { psBlob->GetBufferPointer(), psBlob->GetBufferSize() };
                gpsd.InputLayout = { entLayout, _countof(entLayout) };
                gpsd.SampleMask = UINT_MAX;
                gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
                gpsd.RasterizerState.CullMode = (pass == kPassOpaque || pass == kPassDecal || pass == kPassCutoutCull)
                    ? D3D12_CULL_MODE_BACK
                    : D3D12_CULL_MODE_NONE;
                if (pass == kPassDecal) {
                    // Positive bias pulls closer in reverse-Z (GREATER_EQUAL); negative pulls closer in forward-Z (LESS_EQUAL).
                    gpsd.RasterizerState.DepthBias = revZ ? 2 : -2;
                    gpsd.RasterizerState.DepthBiasClamp = 0.0f;
                    gpsd.RasterizerState.SlopeScaledDepthBias = revZ ? 2.0f : -2.0f;
                }
                gpsd.RasterizerState.FrontCounterClockwise = TRUE;
                gpsd.RasterizerState.DepthClipEnable = TRUE;
                gpsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
                gpsd.NumRenderTargets = 1;
                gpsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
                gpsd.SampleDesc.Count = 1;

                auto& rt0 = gpsd.BlendState.RenderTarget[0];
                rt0.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
                if (pass == kPassTranslucent || pass == kPassDecal) {
                    rt0.BlendEnable = TRUE;
                    rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                    rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOp = D3D12_BLEND_OP_ADD;
                    rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
                    rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                } else if (pass == kPassGlintAdditive) {
                    rt0.BlendEnable = TRUE;
                    rt0.SrcBlend = D3D12_BLEND_SRC_COLOR;
                    rt0.DestBlend = D3D12_BLEND_ONE;
                    rt0.BlendOp = D3D12_BLEND_OP_ADD;
                    rt0.SrcBlendAlpha = D3D12_BLEND_ZERO;
                    rt0.DestBlendAlpha = D3D12_BLEND_ONE;
                    rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                }

                if (hasDepth) {
                    gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                    gpsd.DepthStencilState.DepthEnable = TRUE;
                    // Match MC 26.2 RenderPipelines.ENTITY_TRANSLUCENT (writeDepth=true + ALPHA_CUTOUT=0.1f).
                    // Without depth writes, inside/back faces overwrite front faces (hollow piglin head/arms)
                    // and translucent water draws straight across mobs.
                    gpsd.DepthStencilState.DepthWriteMask =
                        (pass == kPassGlintAdditive || pass == kPassDecal)
                            ? D3D12_DEPTH_WRITE_MASK_ZERO
                            : D3D12_DEPTH_WRITE_MASK_ALL;
                    if (pass == kPassGlintAdditive) {
                        gpsd.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_EQUAL;
                    } else {
                        gpsd.DepthStencilState.DepthFunc = revZ
                            ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                            : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                    }
                } else {
                    gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                    gpsd.DepthStencilState.DepthEnable = FALSE;
                }

                const char* entRsId = isTier1 ? "gpu_entities_v12_t1" : "gpu_entities_v12";
                const size_t entRsIdLen = std::strlen(entRsId);
                const uint32_t tierBit = isTier1 ? 0x200u : 0u;
                const uint32_t entVariant = tierBit | static_cast<uint32_t>((pass << 2) | (hasDepth << 1) | revZ);
                const psocache::Key128 entKey = psocache::computeGraphicsPsoKey(
                    gpsd, entRsId, entRsIdLen, entVariant);
                if (FAILED(psocache::getOrCreateGraphicsPso(dev, entKey, gpsd,
                        IID_PPV_ARGS(&gState.entityPso[pass][hasDepth][revZ])))) {
                    setErr("CreateGraphicsPipelineState (entity) failed");
                    return false;
                }

                // Single-draw vertex-pulling PSO (zero input-assembler VB/IB fetch)
                gpsd.VS = { entPullVs->GetBufferPointer(), entPullVs->GetBufferSize() };
                gpsd.InputLayout = { nullptr, 0 };
                const psocache::Key128 entPullKey = psocache::computeGraphicsPsoKey(
                    gpsd, entRsId, entRsIdLen, 0x100u | entVariant);
                if (FAILED(psocache::getOrCreateGraphicsPso(dev, entPullKey, gpsd,
                        IID_PPV_ARGS(&gState.entityPullPso[pass][hasDepth][revZ])))) {
                    setErr("CreateGraphicsPipelineState (entityPull) failed");
                    return false;
                }
            }
        }
    }

    for (int hasDepth = 0; hasDepth < 2; ++hasDepth) {
        for (int revZ = 0; revZ < 2; ++revZ) {
            D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
            gpsd.pRootSignature = gState.rootSig.Get();
            gpsd.VS = { shdVs->GetBufferPointer(), shdVs->GetBufferSize() };
            gpsd.PS = { shdPs->GetBufferPointer(), shdPs->GetBufferSize() };
            gpsd.InputLayout = { nullptr, 0 };
            gpsd.SampleMask = UINT_MAX;
            gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
            gpsd.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
            gpsd.RasterizerState.DepthClipEnable = TRUE;
            gpsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
            gpsd.NumRenderTargets = 1;
            gpsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
            gpsd.SampleDesc.Count = 1;

            auto& rt0 = gpsd.BlendState.RenderTarget[0];
            rt0.BlendEnable = TRUE;
            rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
            rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
            rt0.BlendOp = D3D12_BLEND_OP_ADD;
            rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
            rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
            rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
            rt0.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;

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
            }

            const char* shdRsId = isTier1 ? "gpu_entities_shadow_v4_t1" : "gpu_entities_shadow_v4";
            const size_t shdRsIdLen = std::strlen(shdRsId);
            const uint32_t shdVariant = (isTier1 ? 0x10u : 0u) | static_cast<uint32_t>((hasDepth << 1) | revZ);
            const psocache::Key128 shdKey = psocache::computeGraphicsPsoKey(
                gpsd, shdRsId, shdRsIdLen, shdVariant);
            if (FAILED(psocache::getOrCreateGraphicsPso(dev, shdKey, gpsd,
                    IID_PPV_ARGS(&gState.shadowPso[hasDepth][revZ])))) {
                setErr("CreateGraphicsPipelineState (shadow) failed");
                return false;
            }
        }
    }

    return true;
}

}  // namespace dx12mc::gpu_entities
