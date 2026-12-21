// ===========================================================================
// P68：世界几何光追管线初始化与通用缓冲工具
// ===========================================================================

#include "dx12_rt_scene_internal.h"
#include "rt_shadow_bytes.h"

#include <cstdio>
#include <cstring>

namespace dx12mc {

bool rtSceneAvailable(DeviceContext*& dev)
{
    DeviceContext& d = deviceContextForJni();
    dev = &d;
    return d.device && d.device5;
}

std::string rtSceneHrText(HRESULT hr)
{
    char buf[16];
    snprintf(buf, sizeof(buf), "%08X", (unsigned)hr);
    return buf;
}

bool rtCreateBuffer(ID3D12Device* device, UINT64 size, D3D12_HEAP_TYPE heap,
    D3D12_RESOURCE_STATES state, D3D12_RESOURCE_FLAGS flags,
    ID3D12Resource** out, std::string& err, const char* what)
{
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heap;
    hp.CreationNodeMask = 1;
    hp.VisibleNodeMask = 1;

    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = (size + 255) & ~255ull;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = flags;

    HRESULT hr = device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
        state, nullptr, IID_PPV_ARGS(out));
    if (FAILED(hr)) {
        err = std::string(what) + " hr=0x" + rtSceneHrText(hr);
        return false;
    }
    return true;
}

// ---------------------------------------------------------------------------
// 管线
// ---------------------------------------------------------------------------

bool rtInitPipeline(std::string& err)
{
    DeviceContext* dev = nullptr;
    if (!rtSceneAvailable(dev)) {
        err = "DXR 不可用（无 ID3D12Device5）";
        return false;
    }

    // ---- 根签名：b0 CBV + t0/t1 SRV 表 + u0 UAV 表 ----
    D3D12_DESCRIPTOR_RANGE rangeDepth{};
    rangeDepth.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    rangeDepth.NumDescriptors = 1;
    rangeDepth.BaseShaderRegister = 0;
    rangeDepth.RegisterSpace = 0;
    rangeDepth.OffsetInDescriptorsFromTableStart = 0;

    D3D12_DESCRIPTOR_RANGE rangeTlas{};
    rangeTlas.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    rangeTlas.NumDescriptors = 1;
    rangeTlas.BaseShaderRegister = 1;
    rangeTlas.RegisterSpace = 0;
    rangeTlas.OffsetInDescriptorsFromTableStart = 0;

    D3D12_DESCRIPTOR_RANGE rangeUav{};
    rangeUav.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
    rangeUav.NumDescriptors = 1;
    rangeUav.BaseShaderRegister = 0;
    rangeUav.RegisterSpace = 0;
    rangeUav.OffsetInDescriptorsFromTableStart = 0;

    D3D12_ROOT_PARAMETER params[4]{};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params[0].Descriptor.ShaderRegister = 0;
    params[0].Descriptor.RegisterSpace = 0;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[1].DescriptorTable.NumDescriptorRanges = 1;
    params[1].DescriptorTable.pDescriptorRanges = &rangeDepth;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[2].DescriptorTable.NumDescriptorRanges = 1;
    params[2].DescriptorTable.pDescriptorRanges = &rangeTlas;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    params[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[3].DescriptorTable.NumDescriptorRanges = 1;
    params[3].DescriptorTable.pDescriptorRanges = &rangeUav;
    params[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = 4;
    rsDesc.pParameters = params;
    rsDesc.NumStaticSamplers = 0;
    rsDesc.pStaticSamplers = nullptr;
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;

    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
        &blob, &errBlob);
    if (FAILED(hr)) {
        err = "RT D3D12SerializeRootSignature hr=0x" + rtSceneHrText(hr);
        if (errBlob) {
            err += " ";
            err.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        return false;
    }
    hr = dev->device->CreateRootSignature(0, blob->GetBufferPointer(),
        blob->GetBufferSize(), IID_PPV_ARGS(&gRtPipeline.rootSig));
    if (FAILED(hr)) {
        err = "RT CreateRootSignature hr=0x" + rtSceneHrText(hr);
        return false;
    }

    // ---- RTPSO ----
    D3D12_DXIL_LIBRARY_DESC libDesc{};
    libDesc.DXILLibrary.pShaderBytecode = g_rtShadowLib;
    libDesc.DXILLibrary.BytecodeLength = sizeof(g_rtShadowLib);

    D3D12_EXPORT_DESC exports[3]{};
    exports[0].Name = L"RayGen";
    exports[1].Name = L"ClosestHit";
    exports[2].Name = L"Miss";
    libDesc.NumExports = 3;
    libDesc.pExports = exports;

    D3D12_HIT_GROUP_DESC hitGroup{};
    hitGroup.HitGroupExport = L"HitGroup";
    hitGroup.Type = D3D12_HIT_GROUP_TYPE_TRIANGLES;
    hitGroup.ClosestHitShaderImport = L"ClosestHit";
    hitGroup.AnyHitShaderImport = nullptr;
    hitGroup.IntersectionShaderImport = nullptr;

    D3D12_RAYTRACING_SHADER_CONFIG shaderCfg{};
    shaderCfg.MaxPayloadSizeInBytes = sizeof(float);
    shaderCfg.MaxAttributeSizeInBytes = sizeof(float) * 2;

    D3D12_RAYTRACING_PIPELINE_CONFIG pipelineCfg{};
    pipelineCfg.MaxTraceRecursionDepth = 1;  // 只有主 shadow ray，无递归

    D3D12_GLOBAL_ROOT_SIGNATURE globalRoot{};
    globalRoot.pGlobalRootSignature = gRtPipeline.rootSig.Get();

    LPCWSTR assocExports[] = { L"RayGen", L"ClosestHit", L"Miss", L"HitGroup" };
    D3D12_SUBOBJECT_TO_EXPORTS_ASSOCIATION assoc{};
    assoc.NumExports = 4;
    assoc.pExports = assocExports;

    D3D12_STATE_SUBOBJECT subobjects[6]{};
    subobjects[0].Type = D3D12_STATE_SUBOBJECT_TYPE_DXIL_LIBRARY;
    subobjects[0].pDesc = &libDesc;
    subobjects[1].Type = D3D12_STATE_SUBOBJECT_TYPE_HIT_GROUP;
    subobjects[1].pDesc = &hitGroup;
    subobjects[2].Type = D3D12_STATE_SUBOBJECT_TYPE_RAYTRACING_SHADER_CONFIG;
    subobjects[2].pDesc = &shaderCfg;
    subobjects[3].Type = D3D12_STATE_SUBOBJECT_TYPE_RAYTRACING_PIPELINE_CONFIG;
    subobjects[3].pDesc = &pipelineCfg;
    subobjects[4].Type = D3D12_STATE_SUBOBJECT_TYPE_GLOBAL_ROOT_SIGNATURE;
    subobjects[4].pDesc = &globalRoot;
    subobjects[5].Type = D3D12_STATE_SUBOBJECT_TYPE_SUBOBJECT_TO_EXPORTS_ASSOCIATION;
    subobjects[5].pDesc = &assoc;
    assoc.pSubobjectToAssociate = &subobjects[2];

    D3D12_STATE_OBJECT_DESC soDesc{};
    soDesc.Type = D3D12_STATE_OBJECT_TYPE_RAYTRACING_PIPELINE;
    soDesc.NumSubobjects = 6;
    soDesc.pSubobjects = subobjects;

    hr = dev->device5->CreateStateObject(&soDesc, IID_PPV_ARGS(&gRtPipeline.stateObject));
    if (FAILED(hr)) {
        err = "RT CreateStateObject hr=0x" + rtSceneHrText(hr);
        return false;
    }
    hr = gRtPipeline.stateObject.As(&gRtPipeline.props);
    if (FAILED(hr)) {
        err = "RT QueryInterface(ID3D12StateObjectProperties) hr=0x" + rtSceneHrText(hr);
        return false;
    }

    // ---- 描述符堆 ----
    D3D12_DESCRIPTOR_HEAP_DESC hd{};
    hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    // 每个 TLAS 槽位一组（t0 深度 / t1 TLAS / u0 输出），轮换使用，
    // 避免覆盖在飞帧 DispatchRays 仍在读取的描述符。
    hd.NumDescriptors = 3 * kTlasSlotCount;
    hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
    hr = dev->device->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gRtPipeline.heap));
    if (FAILED(hr)) {
        err = "RT CreateDescriptorHeap hr=0x" + rtSceneHrText(hr);
        return false;
    }

    // ---- SBT：raygen / miss / hitgroup ----
    const UINT record = D3D12_SHADER_IDENTIFIER_SIZE_IN_BYTES;
    const UINT64 sbtSize = (UINT64)record * 3;
    if (!rtCreateBuffer(dev->device.Get(), sbtSize, D3D12_HEAP_TYPE_UPLOAD,
            D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
            &gRtPipeline.sbt, err, "RT sbt")) {
        return false;
    }
    void* mapped = nullptr;
    if (FAILED(gRtPipeline.sbt->Map(0, nullptr, &mapped))) {
        err = "RT sbt Map 失败";
        return false;
    }
    const void* rg = gRtPipeline.props->GetShaderIdentifier(L"RayGen");
    const void* ms = gRtPipeline.props->GetShaderIdentifier(L"Miss");
    const void* hg = gRtPipeline.props->GetShaderIdentifier(L"HitGroup");
    if (!rg || !ms || !hg) {
        gRtPipeline.sbt->Unmap(0, nullptr);
        err = "RT GetShaderIdentifier 返回空";
        return false;
    }
    unsigned char* p = static_cast<unsigned char*>(mapped);
    memcpy(p, rg, record);
    memcpy(p + record, ms, record);
    memcpy(p + record * 2, hg, record);
    gRtPipeline.sbt->Unmap(0, nullptr);
    gRtPipeline.sbtAddr = gRtPipeline.sbt->GetGPUVirtualAddress();

    gRtPipeline.ready = true;
    dbgLog("RT scene: pipeline ready (payload=%u B, DXIL=%u B)",
        (unsigned)sizeof(float), (unsigned)sizeof(g_rtShadowLib));
    return true;
}

bool rtEnsurePipeline(std::string& err)
{
    if (gRtPipeline.ready) {
        return true;
    }
    if (gRtPipeline.failed) {
        err = gRtPipeline.failReason;
        return false;
    }
    std::string e;
    if (!rtInitPipeline(e)) {
        gRtPipeline.failed = true;
        gRtPipeline.failReason = e;
        dbgLog("RT scene: 管线初始化失败（%s），光追 pass 将被跳过", e.c_str());
        err = e;
        return false;
    }
    return true;
}

}  // namespace dx12mc
