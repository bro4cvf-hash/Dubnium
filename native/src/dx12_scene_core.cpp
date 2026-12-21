// Core D3D12 buffer, global bindless heap, and universal root signature builders for dx12_scene.

#include "dx12_scene_internal.h"

#include "dx12_device.h"

#include <cstdio>

namespace dx12mc::scene {

void setError(const std::string& msg) {
    gScene.lastError = msg;
    dbgLog("[dx12_scene] %s", msg.c_str());
}

bool createCommittedBuffer(ID3D12Device* dev,
                           D3D12_HEAP_TYPE heapType,
                           UINT64 sizeBytes,
                           D3D12_RESOURCE_STATES initialState,
                           D3D12_RESOURCE_FLAGS flags,
                           ComPtr<ID3D12Resource>& outRes,
                           HRESULT* outHr) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;
    hp.CPUPageProperty = D3D12_CPU_PAGE_PROPERTY_UNKNOWN;
    hp.MemoryPoolPreference = D3D12_MEMORY_POOL_UNKNOWN;
    hp.CreationNodeMask = 1;
    hp.VisibleNodeMask = 1;

    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Alignment = 0;
    rd.Width = sizeBytes;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.SampleDesc.Quality = 0;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = flags;

    outRes.Reset();
    const HRESULT hr = dev->CreateCommittedResource(
        &hp, D3D12_HEAP_FLAG_NONE, &rd, initialState, nullptr,
        IID_PPV_ARGS(outRes.GetAddressOf()));
    if (outHr) *outHr = hr;
    return SUCCEEDED(hr);
}

bool createGlobalBindlessHeap(ID3D12Device* dev) {
    D3D12_DESCRIPTOR_HEAP_DESC hd{};
    hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    hd.NumDescriptors = kBindlessHeapCapacity;
    hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
    hd.NodeMask = 0;

    gScene.bindlessHeap.Reset();
    const HRESULT hr = dev->CreateDescriptorHeap(
        &hd, IID_PPV_ARGS(gScene.bindlessHeap.GetAddressOf()));
    if (FAILED(hr)) {
        char buf[128];
        std::snprintf(buf, sizeof(buf),
                      "CreateDescriptorHeap(bindless %u) failed: hr=0x%08lX",
                      kBindlessHeapCapacity, static_cast<unsigned long>(hr));
        setError(buf);
        return false;
    }
    gScene.bindlessInc = dev->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    gScene.bindlessCpuStart = gScene.bindlessHeap->GetCPUDescriptorHandleForHeapStart();
    gScene.bindlessGpuStart = gScene.bindlessHeap->GetGPUDescriptorHandleForHeapStart();
    return true;
}

bool createUniversalRootSignature(ID3D12Device* dev, int resourceBindingTier) {
    // Tier 1 hardware limits SRV descriptors per root signature table.
    const bool unboundedBindless = (resourceBindingTier >= 2);
    const UINT srvCount = unboundedBindless ? UINT_MAX : 128u;
    gScene.srvTableCount = unboundedBindless ? kBindlessSrvCount : 128u;

    D3D12_DESCRIPTOR_RANGE1 srvRange1{};
    srvRange1.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange1.NumDescriptors = srvCount;
    srvRange1.BaseShaderRegister = 0;
    srvRange1.RegisterSpace = 0;
    srvRange1.Flags = D3D12_DESCRIPTOR_RANGE_FLAG_DESCRIPTORS_VOLATILE;
    srvRange1.OffsetInDescriptorsFromTableStart = 0;

    D3D12_DESCRIPTOR_RANGE1 uavRange1{};
    uavRange1.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
    uavRange1.NumDescriptors = kUavTableCount;
    uavRange1.BaseShaderRegister = 0;
    uavRange1.RegisterSpace = 0;
    uavRange1.Flags = D3D12_DESCRIPTOR_RANGE_FLAG_DESCRIPTORS_VOLATILE
                    | D3D12_DESCRIPTOR_RANGE_FLAG_DATA_VOLATILE;
    uavRange1.OffsetInDescriptorsFromTableStart = 0;

    D3D12_DESCRIPTOR_RANGE1 bindlessTexRange1{};
    bindlessTexRange1.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    bindlessTexRange1.NumDescriptors = srvCount;
    bindlessTexRange1.BaseShaderRegister = 0;
    bindlessTexRange1.RegisterSpace = 1;
    bindlessTexRange1.Flags = D3D12_DESCRIPTOR_RANGE_FLAG_DESCRIPTORS_VOLATILE;
    bindlessTexRange1.OffsetInDescriptorsFromTableStart = 0;

    D3D12_ROOT_PARAMETER1 params1[5]{};
    // Root 0: 8 x 32-bit root constants (b1, space0)
    params1[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params1[0].Constants.ShaderRegister = 1;
    params1[0].Constants.RegisterSpace = 0;
    params1[0].Constants.Num32BitValues = 8;
    params1[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // Root 1: Shared frame CBV (b0, space0)
    params1[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params1[1].Descriptor.ShaderRegister = 0;
    params1[1].Descriptor.RegisterSpace = 0;
    params1[1].Descriptor.Flags = D3D12_ROOT_DESCRIPTOR_FLAG_DATA_VOLATILE;
    params1[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // Root 2: Bindless SRV descriptor table (t0, space0)
    params1[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params1[2].DescriptorTable.NumDescriptorRanges = 1;
    params1[2].DescriptorTable.pDescriptorRanges = &srvRange1;
    params1[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // Root 3: UAV descriptor table (u0..u7, space0)
    params1[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params1[3].DescriptorTable.NumDescriptorRanges = 1;
    params1[3].DescriptorTable.pDescriptorRanges = &uavRange1;
    params1[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // Root 4: Bindless Texture2D SRV array table (t0.., space1) for gpu_entities skins etc.
    params1[4].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params1[4].DescriptorTable.NumDescriptorRanges = 1;
    params1[4].DescriptorTable.pDescriptorRanges = &bindlessTexRange1;
    params1[4].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    D3D12_STATIC_SAMPLER_DESC samplers[4]{};
    // s0: point clamp
    samplers[0].Filter = D3D12_FILTER_MIN_MAG_MIP_POINT;
    samplers[0].AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[0].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[0].ShaderRegister = 0;
    samplers[0].RegisterSpace = 0;
    samplers[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // s1: linear clamp (also used by MC terrain 16x16 lightmap)
    samplers[1] = samplers[0];
    samplers[1].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[1].ShaderRegister = 1;

    // s2: linear wrap
    samplers[2] = samplers[1];
    samplers[2].AddressU = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].AddressV = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].AddressW = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].ShaderRegister = 2;

    // s3: linear min/mag, point mip clamp (required by MC 26.2 terrain sampleNearest())
    samplers[3] = samplers[0];
    samplers[3].Filter = D3D12_FILTER_MIN_MAG_LINEAR_MIP_POINT;
    samplers[3].ShaderRegister = 3;

    D3D12_VERSIONED_ROOT_SIGNATURE_DESC vrsd{};
    vrsd.Version = D3D_ROOT_SIGNATURE_VERSION_1_1;
    vrsd.Desc_1_1.NumParameters = 5;
    vrsd.Desc_1_1.pParameters = params1;
    vrsd.Desc_1_1.NumStaticSamplers = 4;
    vrsd.Desc_1_1.pStaticSamplers = samplers;
    vrsd.Desc_1_1.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

    ComPtr<ID3DBlob> sigBlob;
    ComPtr<ID3DBlob> errBlob;
    HRESULT hr = D3D12SerializeVersionedRootSignature(
        &vrsd, sigBlob.GetAddressOf(), errBlob.GetAddressOf());
    if (FAILED(hr)) {
        // Fallback to v1.0 root signature if driver/OS lacks v1.1 serialization.
        D3D12_DESCRIPTOR_RANGE srvRange{};
        srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        srvRange.NumDescriptors = unboundedBindless ? kBindlessSrvCount : 128u;
        srvRange.BaseShaderRegister = 0;
        srvRange.RegisterSpace = 0;
        srvRange.OffsetInDescriptorsFromTableStart = 0;

        D3D12_DESCRIPTOR_RANGE uavRange{};
        uavRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
        uavRange.NumDescriptors = kUavTableCount;
        uavRange.BaseShaderRegister = 0;
        uavRange.RegisterSpace = 0;
        uavRange.OffsetInDescriptorsFromTableStart = 0;

        D3D12_DESCRIPTOR_RANGE bindlessTexRange{};
        bindlessTexRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        bindlessTexRange.NumDescriptors = unboundedBindless ? kBindlessSrvCount : 128u;
        bindlessTexRange.BaseShaderRegister = 0;
        bindlessTexRange.RegisterSpace = 1;
        bindlessTexRange.OffsetInDescriptorsFromTableStart = 0;

        D3D12_ROOT_PARAMETER params[5]{};
        params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        params[0].Constants.ShaderRegister = 1;
        params[0].Constants.RegisterSpace = 0;
        params[0].Constants.Num32BitValues = 8;
        params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
        params[1].Descriptor.ShaderRegister = 0;
        params[1].Descriptor.RegisterSpace = 0;
        params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[2].DescriptorTable.NumDescriptorRanges = 1;
        params[2].DescriptorTable.pDescriptorRanges = &srvRange;
        params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[3].DescriptorTable.NumDescriptorRanges = 1;
        params[3].DescriptorTable.pDescriptorRanges = &uavRange;
        params[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        params[4].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[4].DescriptorTable.NumDescriptorRanges = 1;
        params[4].DescriptorTable.pDescriptorRanges = &bindlessTexRange;
        params[4].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        D3D12_ROOT_SIGNATURE_DESC rsDesc{};
        rsDesc.NumParameters = 5;
        rsDesc.pParameters = params;
        rsDesc.NumStaticSamplers = 4;
        rsDesc.pStaticSamplers = samplers;
        rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

        errBlob.Reset();
        hr = D3D12SerializeRootSignature(
            &rsDesc, D3D_ROOT_SIGNATURE_VERSION_1,
            sigBlob.GetAddressOf(), errBlob.GetAddressOf());
        if (FAILED(hr)) {
            std::string msg = "D3D12SerializeRootSignature failed";
            if (errBlob && errBlob->GetBufferPointer()) {
                msg += ": ";
                msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                           errBlob->GetBufferSize());
            }
            setError(msg);
            return false;
        }
    }

    gScene.rootSignature.Reset();
    hr = dev->CreateRootSignature(
        0, sigBlob->GetBufferPointer(), sigBlob->GetBufferSize(),
        IID_PPV_ARGS(gScene.rootSignature.GetAddressOf()));
    if (FAILED(hr)) {
        char buf[128];
        std::snprintf(buf, sizeof(buf),
                      "CreateRootSignature failed: hr=0x%08lX",
                      static_cast<unsigned long>(hr));
        setError(buf);
        return false;
    }
    return true;
}

}  // namespace dx12mc::scene
