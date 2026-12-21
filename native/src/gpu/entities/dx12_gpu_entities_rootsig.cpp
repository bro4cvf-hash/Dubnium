// Root signature creation (universal alias or fallback v1.0) for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include <string>

namespace dx12mc::gpu_entities {

bool createEntityRootSignatureLocked(ID3D12Device* dev) {
    if (gState.useUnivRootSig) {
        ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
        if (!sRootSig) {
            setErr("dx12_scene universal root signature unavailable for gpu_entities");
            return false;
        }
        gState.rootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
        return true;
    }

    // Root Signature v1.0 with exact per-stage shader visibility:
    //   [0] Root CBV b0 (GpuEntityFrameUniforms) - ALL (VS + PS)
    //   [1] Root 32-bit constant b1 (instanceIdx) - VERTEX
    //   [2] VS SRV table t0, t2, t4, t5, space0 (partInstances, shadowInstances, vertexArena, indexArena) - VERTEX
    //   [3] PS SRV table t1, t3, space0 (lightmap, shadowTex) - PIXEL
    //   [4] Bindless SRV table t0..t4095, space1 (gSkinTex[4096], TEXTURE2D-only) - PIXEL
    // Static samplers:
    //   s0: point clamp (crisp MC entity skins)
    //   s1: linear clamp (MC lightmap + shadow texture)
    D3D12_DESCRIPTOR_RANGE vsFrameRanges[3] = {};
    vsFrameRanges[0].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    vsFrameRanges[0].NumDescriptors = 1;
    vsFrameRanges[0].BaseShaderRegister = 0;  // t0: partInstances
    vsFrameRanges[0].RegisterSpace = 0;
    vsFrameRanges[0].OffsetInDescriptorsFromTableStart = kDescPartInstances;

    vsFrameRanges[1].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    vsFrameRanges[1].NumDescriptors = 1;
    vsFrameRanges[1].BaseShaderRegister = 2;  // t2: shadowInstances
    vsFrameRanges[1].RegisterSpace = 0;
    vsFrameRanges[1].OffsetInDescriptorsFromTableStart = kDescShadowInsts;

    vsFrameRanges[2].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    vsFrameRanges[2].NumDescriptors = 2;
    vsFrameRanges[2].BaseShaderRegister = 4;  // t4..t5: vertexArena, indexArena
    vsFrameRanges[2].RegisterSpace = 0;
    vsFrameRanges[2].OffsetInDescriptorsFromTableStart = kDescVertexArena;

    D3D12_DESCRIPTOR_RANGE psFrameRanges[2] = {};
    psFrameRanges[0].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    psFrameRanges[0].NumDescriptors = 1;
    psFrameRanges[0].BaseShaderRegister = 1;  // t1: lightmap
    psFrameRanges[0].RegisterSpace = 0;
    psFrameRanges[0].OffsetInDescriptorsFromTableStart = kDescLightmap;

    psFrameRanges[1].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    psFrameRanges[1].NumDescriptors = 1;
    psFrameRanges[1].BaseShaderRegister = 3;  // t3: shadowTex
    psFrameRanges[1].RegisterSpace = 0;
    psFrameRanges[1].OffsetInDescriptorsFromTableStart = kDescShadowTex;

    D3D12_DESCRIPTOR_RANGE bindlessRange{};
    bindlessRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    bindlessRange.NumDescriptors = gState.maxSkinSlots;
    bindlessRange.BaseShaderRegister = 0;
    bindlessRange.RegisterSpace = 1;
    bindlessRange.OffsetInDescriptorsFromTableStart = 0;

    D3D12_ROOT_PARAMETER params[5] = {};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params[0].Descriptor.ShaderRegister = 0;
    params[0].Descriptor.RegisterSpace = 0;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[1].Constants.ShaderRegister = 1;
    params[1].Constants.RegisterSpace = 0;
    params[1].Constants.Num32BitValues = 1;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_VERTEX;

    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[2].DescriptorTable.NumDescriptorRanges = _countof(vsFrameRanges);
    params[2].DescriptorTable.pDescriptorRanges = vsFrameRanges;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_VERTEX;

    params[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[3].DescriptorTable.NumDescriptorRanges = _countof(psFrameRanges);
    params[3].DescriptorTable.pDescriptorRanges = psFrameRanges;
    params[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    params[4].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[4].DescriptorTable.NumDescriptorRanges = 1;
    params[4].DescriptorTable.pDescriptorRanges = &bindlessRange;
    params[4].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_STATIC_SAMPLER_DESC samplers[3] = {};
    samplers[0].Filter = D3D12_FILTER_MIN_MAG_MIP_POINT;
    samplers[0].AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].MipLODBias = 0.0f;
    samplers[0].MaxAnisotropy = 1;
    samplers[0].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[0].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[0].MinLOD = 0.0f;
    samplers[0].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[0].ShaderRegister = 0;
    samplers[0].RegisterSpace = 0;
    samplers[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    samplers[1].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[1].AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].MipLODBias = 0.0f;
    samplers[1].MaxAnisotropy = 1;
    samplers[1].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[1].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[1].MinLOD = 0.0f;
    samplers[1].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[1].ShaderRegister = 1;
    samplers[1].RegisterSpace = 0;
    samplers[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    samplers[2].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[2].AddressU = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].AddressV = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].AddressW = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].MipLODBias = 0.0f;
    samplers[2].MaxAnisotropy = 1;
    samplers[2].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[2].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[2].MinLOD = 0.0f;
    samplers[2].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[2].ShaderRegister = 2;
    samplers[2].RegisterSpace = 0;
    samplers[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_ROOT_SIGNATURE_DESC rsd{};
    rsd.NumParameters = _countof(params);
    rsd.pParameters = params;
    rsd.NumStaticSamplers = _countof(samplers);
    rsd.pStaticSamplers = samplers;
    rsd.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

    ComPtr<ID3DBlob> sig, err;
    if (FAILED(D3D12SerializeRootSignature(&rsd, D3D_ROOT_SIGNATURE_VERSION_1, &sig, &err))) {
        std::string msg = "Serialize entity root signature failed";
        if (err && err->GetBufferPointer()) {
            msg += ": ";
            msg.append(static_cast<const char*>(err->GetBufferPointer()), err->GetBufferSize());
        }
        setErr(msg);
        return false;
    }
    if (FAILED(dev->CreateRootSignature(0, sig->GetBufferPointer(), sig->GetBufferSize(),
            IID_PPV_ARGS(&gState.rootSig)))) {
        setErr("Create entity root signature failed");
        return false;
    }
    return true;
}

}  // namespace dx12mc::gpu_entities
