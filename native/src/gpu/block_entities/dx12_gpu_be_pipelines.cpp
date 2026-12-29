// Compute cull PSO, graphics PSO matrix, and CommandSignature for dx12_gpu_block_entities.

#include "dx12_gpu_be_internal.h"
#include "dx12_gpu_be_shaders.h"
#include "dx12_gpu_be_shaders_cull.h"
#include "dx12_gpu_entities_hlsl_common.h"

#include "dx12_pso_cache.h"

#include <cstring>

namespace dx12mc::gpu_be {

bool createPipelines(ID3D12Device* dev) {
    ID3D12RootSignature* rootSig = scene::getUniversalRootSignature();
    if (!rootSig) {
        setErr("Universal root signature unavailable");
        return false;
    }

    // Command signature: 5 DWORD root constants (b1) + Draw (36B stride)
    D3D12_INDIRECT_ARGUMENT_DESC args[2] = {};
    args[0].Type = D3D12_INDIRECT_ARGUMENT_TYPE_CONSTANT;
    args[0].Constant.RootParameterIndex = 0;
    args[0].Constant.DestOffsetIn32BitValues = 0;
    args[0].Constant.Num32BitValuesToSet = 5;
    args[1].Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW;

    D3D12_COMMAND_SIGNATURE_DESC csd{};
    csd.ByteStride = sizeof(GpuBeDrawCmd);
    csd.NumArgumentDescs = 2;
    csd.pArgumentDescs = args;
    if (FAILED(dev->CreateCommandSignature(&csd, rootSig, IID_PPV_ARGS(&gState.cmdSig)))) {
        setErr("CreateCommandSignature (gpu_be) failed");
        return false;
    }

    const bool isTier1 = gState.tier1Mode;
    const D3D_SHADER_MACRO tier1Defines[] = {
        { "BE_SKIN_TEX_SLOTS", "128" },
        { nullptr, nullptr }
    };
    const D3D_SHADER_MACRO* gfxDefines = isTier1 ? tier1Defines : nullptr;

    auto cullCs = compileShader(kBeCullShaderSrc, "CSMain", "cs_5_1", "gpu_be_cull_cs");
    const std::string gfxShaderSrc = std::string(gpu_entities::kEntityHlslCommon) + kBeGfxShaderSrc;
    auto gfxVs = compileShader(gfxShaderSrc.c_str(), "VSMain", "vs_5_1", "gpu_be_vs", gfxDefines);
    auto gfxOpaquePs = compileShader(gfxShaderSrc.c_str(), "PSMainOpaque", "ps_5_1", "gpu_be_opaque_ps", gfxDefines);
    auto gfxCutoutPs = compileShader(gfxShaderSrc.c_str(), "PSMainCutout", "ps_5_1", "gpu_be_cutout_ps", gfxDefines);
    if (!cullCs || !gfxVs || !gfxOpaquePs || !gfxCutoutPs) return false;

    D3D12_COMPUTE_PIPELINE_STATE_DESC cpsd{};
    cpsd.pRootSignature = rootSig;
    cpsd.CS = { cullCs->GetBufferPointer(), cullCs->GetBufferSize() };
    const char* cullId = "gpu_be_cull_v1";
    const psocache::Key128 cullKey = psocache::computeComputePsoKey(cpsd, cullId, std::strlen(cullId), 0u);
    if (FAILED(psocache::getOrCreateComputePso(dev, cullKey, cpsd, IID_PPV_ARGS(&gState.cullPso)))) {
        setErr("CreateComputePipelineState (gpu_be_cull) failed");
        return false;
    }

    const char* rsId = isTier1 ? "gpu_be_v3_t1" : "gpu_be_v3";
    const size_t rsIdLen = std::strlen(rsId);
    const uint32_t tierBit = isTier1 ? 0x100u : 0u;

    for (int pass = 0; pass < kBePassCount; ++pass) {
        for (int hasDepth = 0; hasDepth < 2; ++hasDepth) {
            for (int revZ = 0; revZ < 2; ++revZ) {
                D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                gpsd.pRootSignature = rootSig;
                gpsd.VS = { gfxVs->GetBufferPointer(), gfxVs->GetBufferSize() };
                ID3DBlob* psBlob = (pass == kBePassOpaque) ? gfxOpaquePs.Get() : gfxCutoutPs.Get();
                gpsd.PS = { psBlob->GetBufferPointer(), psBlob->GetBufferSize() };
                gpsd.InputLayout = { nullptr, 0 };
                gpsd.SampleMask = UINT_MAX;
                gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
                gpsd.RasterizerState.CullMode = (pass == kBePassOpaque || pass == kBePassDecal || pass == kBePassCutoutCull)
                    ? D3D12_CULL_MODE_BACK
                    : D3D12_CULL_MODE_NONE;
                if (pass == kBePassDecal) {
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
                if (pass == kBePassTranslucent || pass == kBePassDecal) {
                    rt0.BlendEnable = TRUE;
                    rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                    rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOp = D3D12_BLEND_OP_ADD;
                    rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
                    rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                } else if (pass == kBePassGlintAdditive) {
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
                    gpsd.DepthStencilState.DepthWriteMask =
                        (pass == kBePassGlintAdditive || pass == kBePassDecal)
                            ? D3D12_DEPTH_WRITE_MASK_ZERO
                            : D3D12_DEPTH_WRITE_MASK_ALL;
                    if (pass == kBePassGlintAdditive) {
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

                const uint32_t variant = tierBit | static_cast<uint32_t>((pass << 2) | (hasDepth << 1) | revZ);
                const psocache::Key128 key = psocache::computeGraphicsPsoKey(gpsd, rsId, rsIdLen, variant);
                if (FAILED(psocache::getOrCreateGraphicsPso(dev, key, gpsd,
                        IID_PPV_ARGS(&gState.bePso[pass][hasDepth][revZ])))) {
                    setErr("CreateGraphicsPipelineState (gpu_be) failed");
                    return false;
                }
            }
        }
    }
    return true;
}

}  // namespace dx12mc::gpu_be
