// DXR 冒烟测试资源构建（输出纹理 / AS / 描述符堆 / 根签名 / RTPSO / SBT）。

#include "dx12_raytracing_internal.h"
#include "dxr_shader_bytes.h"

#include <cstdio>
#include <cstring>

namespace dx12mc {

std::string dxrHrText(HRESULT hr) {
    char buf[16];
    snprintf(buf, sizeof(buf), "%08X", (unsigned)hr);
    return buf;
}

bool dxrCreateBuffer(ID3D12Device* dev, UINT64 size, D3D12_HEAP_TYPE heapType,
                     D3D12_RESOURCE_STATES state, D3D12_RESOURCE_FLAGS flags,
                     ID3D12Resource** out, std::string& err, const char* what) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;
    hp.CreationNodeMask = 1;
    hp.VisibleNodeMask = 1;

    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = size;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = flags;

    HRESULT hr = dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd, state,
        nullptr, IID_PPV_ARGS(out));
    if (FAILED(hr)) {
        err = std::string(what) + " hr=0x" + dxrHrText(hr);
        return false;
    }
    return true;
}

// 上传堆缓冲：Map 后拷贝数据，Unmap。
bool dxrUploadBuffer(ID3D12Device* dev, const void* data, size_t size,
                     ID3D12Resource** out, std::string& err, const char* what) {
    if (!dxrCreateBuffer(dev, size, D3D12_HEAP_TYPE_UPLOAD,
            D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
            out, err, what)) {
        return false;
    }
    void* dst = nullptr;
    D3D12_RANGE range{0, size};
    HRESULT hr = (*out)->Map(0, &range, &dst);
    if (FAILED(hr)) {
        err = std::string(what) + " Map hr=0x" + dxrHrText(hr);
        return false;
    }
    memcpy(dst, data, size);
    D3D12_RANGE written{0, size};
    (*out)->Unmap(0, &written);
    return true;
}

std::string dxrSmokeSetup(ID3D12Device* dev, ID3D12Device5* dev5, DxrSmokeCtx& sc) {
    std::string err;

    // ---- 输出纹理 64x64 R8G8B8A8_UNORM（UAV）----
    {
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_DEFAULT;
        hp.CreationNodeMask = 1;
        hp.VisibleNodeMask = 1;

        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        rd.Width = kDxrSmokeDim;
        rd.Height = kDxrSmokeDim;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        rd.SampleDesc.Count = 1;
        rd.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN;
        rd.Flags = D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;

        HRESULT hr = dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&sc.output));
        if (FAILED(hr)) {
            return "DXR smoke: FAIL output texture hr=0x" + dxrHrText(hr);
        }
    }

    // ---- readback 缓冲 ----
    if (!dxrCreateBuffer(dev, kDxrSmokeReadbackSize, D3D12_HEAP_TYPE_READBACK,
            D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_FLAG_NONE,
            &sc.readback, err, "readback")) {
        return "DXR smoke: FAIL " + err;
    }

    // ---- 几何：单三角形 ----
    const float kVertices[9] = {
        -1.0f, -1.0f, 0.0f,
         1.0f, -1.0f, 0.0f,
         0.0f,  1.0f, 0.0f,
    };
    if (!dxrUploadBuffer(dev, kVertices, sizeof(kVertices), &sc.vertexBuffer, err, "vb")) {
        return "DXR smoke: FAIL " + err;
    }

    // ---- BLAS ----
    sc.geom.Type = D3D12_RAYTRACING_GEOMETRY_TYPE_TRIANGLES;
    sc.geom.Flags = D3D12_RAYTRACING_GEOMETRY_FLAG_OPAQUE;
    sc.geom.Triangles.VertexBuffer.StartAddress = sc.vertexBuffer->GetGPUVirtualAddress();
    sc.geom.Triangles.VertexBuffer.StrideInBytes = sizeof(float) * 3;
    sc.geom.Triangles.VertexCount = 3;
    sc.geom.Triangles.VertexFormat = DXGI_FORMAT_R32G32B32_FLOAT;
    sc.geom.Triangles.IndexBuffer = 0;
    sc.geom.Triangles.IndexCount = 0;
    sc.geom.Triangles.Transform3x4 = 0;

    sc.blasInputs.Type = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL;
    sc.blasInputs.DescsLayout = D3D12_ELEMENTS_LAYOUT_ARRAY;
    sc.blasInputs.NumDescs = 1;
    sc.blasInputs.pGeometryDescs = &sc.geom;
    sc.blasInputs.Flags = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_BUILD_FLAG_PREFER_FAST_TRACE;

    D3D12_RAYTRACING_ACCELERATION_STRUCTURE_PREBUILD_INFO blasInfo{};
    dev5->GetRaytracingAccelerationStructurePrebuildInfo(&sc.blasInputs, &blasInfo);
    if (blasInfo.ResultDataMaxSizeInBytes == 0) {
        return "DXR smoke: FAIL BLAS prebuild info is zero";
    }
    if (!dxrCreateBuffer(dev, blasInfo.ResultDataMaxSizeInBytes, D3D12_HEAP_TYPE_DEFAULT,
            D3D12_RESOURCE_STATE_RAYTRACING_ACCELERATION_STRUCTURE,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &sc.blas, err, "blas")) {
        return "DXR smoke: FAIL " + err;
    }

    // ---- TLAS 实例数据 ----
    D3D12_RAYTRACING_INSTANCE_DESC inst{};
    inst.Transform[0][0] = 1.0f;
    inst.Transform[1][1] = 1.0f;
    inst.Transform[2][2] = 1.0f;
    inst.InstanceID = 0;
    inst.InstanceMask = 0xFF;
    inst.InstanceContributionToHitGroupIndex = 0;
    inst.Flags = D3D12_RAYTRACING_INSTANCE_FLAG_NONE;
    inst.AccelerationStructure = sc.blas->GetGPUVirtualAddress();

    if (!dxrUploadBuffer(dev, &inst, sizeof(inst), &sc.instanceBuffer, err, "instance desc")) {
        return "DXR smoke: FAIL " + err;
    }

    sc.tlasInputs.Type = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL;
    sc.tlasInputs.DescsLayout = D3D12_ELEMENTS_LAYOUT_ARRAY;
    sc.tlasInputs.NumDescs = 1;
    sc.tlasInputs.InstanceDescs = sc.instanceBuffer->GetGPUVirtualAddress();
    sc.tlasInputs.Flags = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_BUILD_FLAG_PREFER_FAST_TRACE;

    D3D12_RAYTRACING_ACCELERATION_STRUCTURE_PREBUILD_INFO tlasInfo{};
    dev5->GetRaytracingAccelerationStructurePrebuildInfo(&sc.tlasInputs, &tlasInfo);
    if (tlasInfo.ResultDataMaxSizeInBytes == 0) {
        return "DXR smoke: FAIL TLAS prebuild info is zero";
    }
    if (!dxrCreateBuffer(dev, tlasInfo.ResultDataMaxSizeInBytes, D3D12_HEAP_TYPE_DEFAULT,
            D3D12_RESOURCE_STATE_RAYTRACING_ACCELERATION_STRUCTURE,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &sc.tlas, err, "tlas")) {
        return "DXR smoke: FAIL " + err;
    }

    const UINT64 scratchSize = (blasInfo.ScratchDataSizeInBytes > tlasInfo.ScratchDataSizeInBytes
        ? blasInfo.ScratchDataSizeInBytes : tlasInfo.ScratchDataSizeInBytes);
    if (!dxrCreateBuffer(dev, scratchSize, D3D12_HEAP_TYPE_DEFAULT,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &sc.scratch, err, "scratch")) {
        return "DXR smoke: FAIL " + err;
    }

    // ---- 描述符堆：SRV(t0)=TLAS, UAV(u0)=输出纹理 ----
    {
        D3D12_DESCRIPTOR_HEAP_DESC hd{};
        hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
        hd.NumDescriptors = 2;
        hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
        HRESULT hr = dev->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&sc.heap));
        if (FAILED(hr)) {
            return "DXR smoke: FAIL descriptor heap hr=0x" + dxrHrText(hr);
        }
    }
    const UINT descSize = dev->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    D3D12_CPU_DESCRIPTOR_HANDLE cpuSrv = sc.heap->GetCPUDescriptorHandleForHeapStart();
    D3D12_CPU_DESCRIPTOR_HANDLE cpuUav = cpuSrv;
    cpuUav.ptr += descSize;
    sc.gpuSrv = sc.heap->GetGPUDescriptorHandleForHeapStart();
    sc.gpuUav = sc.gpuSrv;
    sc.gpuUav.ptr += descSize;

    {
        D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = DXGI_FORMAT_UNKNOWN;
        srv.ViewDimension = D3D12_SRV_DIMENSION_RAYTRACING_ACCELERATION_STRUCTURE;
        srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srv.RaytracingAccelerationStructure.Location = sc.tlas->GetGPUVirtualAddress();
        dev->CreateShaderResourceView(nullptr, &srv, cpuSrv);

        D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
        uav.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
        uav.Texture2D.MipSlice = 0;
        dev->CreateUnorderedAccessView(sc.output.Get(), nullptr, &uav, cpuUav);
    }

    // ---- 全局根签名：两个 descriptor table（t0 / u0）----
    {
        D3D12_DESCRIPTOR_RANGE ranges[2]{};
        ranges[0].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        ranges[0].NumDescriptors = 1;
        ranges[0].BaseShaderRegister = 0;
        ranges[1].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
        ranges[1].NumDescriptors = 1;
        ranges[1].BaseShaderRegister = 0;

        D3D12_ROOT_PARAMETER params[2]{};
        params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[0].DescriptorTable.NumDescriptorRanges = 1;
        params[0].DescriptorTable.pDescriptorRanges = &ranges[0];
        params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[1].DescriptorTable.NumDescriptorRanges = 1;
        params[1].DescriptorTable.pDescriptorRanges = &ranges[1];
        params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        D3D12_ROOT_SIGNATURE_DESC rsDesc{};
        rsDesc.NumParameters = 2;
        rsDesc.pParameters = params;

        ComPtr<ID3DBlob> sigBlob, sigErr;
        HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
            &sigBlob, &sigErr);
        if (FAILED(hr)) {
            return "DXR smoke: FAIL SerializeRootSignature hr=0x" + dxrHrText(hr);
        }
        hr = dev->CreateRootSignature(0, sigBlob->GetBufferPointer(),
            sigBlob->GetBufferSize(), IID_PPV_ARGS(&sc.rootSig));
        if (FAILED(hr)) {
            return "DXR smoke: FAIL CreateRootSignature hr=0x" + dxrHrText(hr);
        }
    }

    // ---- RTPSO ----
    {
        D3D12_DXIL_LIBRARY_DESC libDesc{};
        libDesc.DXILLibrary.pShaderBytecode = g_dxrSmokeLib;
        libDesc.DXILLibrary.BytecodeLength = sizeof(g_dxrSmokeLib);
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

        D3D12_RAYTRACING_SHADER_CONFIG shaderCfg{};
        shaderCfg.MaxPayloadSizeInBytes = sizeof(float) * 3;
        shaderCfg.MaxAttributeSizeInBytes = sizeof(float) * 2;

        D3D12_RAYTRACING_PIPELINE_CONFIG pipelineCfg{};
        pipelineCfg.MaxTraceRecursionDepth = 1;

        D3D12_GLOBAL_ROOT_SIGNATURE globalRoot{};
        globalRoot.pGlobalRootSignature = sc.rootSig.Get();

        LPCWSTR assocExports[] = { L"RayGen", L"ClosestHit", L"Miss", L"HitGroup" };
        D3D12_SUBOBJECT_TO_EXPORTS_ASSOCIATION assoc{};
        assoc.NumExports = 4;
        assoc.pExports = assocExports;

        D3D12_STATE_SUBOBJECT subobjects[6]{};
        subobjects[0] = { D3D12_STATE_SUBOBJECT_TYPE_DXIL_LIBRARY, &libDesc };
        subobjects[1] = { D3D12_STATE_SUBOBJECT_TYPE_HIT_GROUP, &hitGroup };
        subobjects[2] = { D3D12_STATE_SUBOBJECT_TYPE_RAYTRACING_SHADER_CONFIG, &shaderCfg };
        subobjects[3] = { D3D12_STATE_SUBOBJECT_TYPE_RAYTRACING_PIPELINE_CONFIG, &pipelineCfg };
        subobjects[4] = { D3D12_STATE_SUBOBJECT_TYPE_GLOBAL_ROOT_SIGNATURE, &globalRoot };
        subobjects[5] = { D3D12_STATE_SUBOBJECT_TYPE_SUBOBJECT_TO_EXPORTS_ASSOCIATION, &assoc };
        assoc.pSubobjectToAssociate = &subobjects[2];

        D3D12_STATE_OBJECT_DESC soDesc{};
        soDesc.Type = D3D12_STATE_OBJECT_TYPE_RAYTRACING_PIPELINE;
        soDesc.NumSubobjects = 6;
        soDesc.pSubobjects = subobjects;

        HRESULT hr = dev5->CreateStateObject(&soDesc, IID_PPV_ARGS(&sc.stateObject));
        if (FAILED(hr)) {
            return "DXR smoke: FAIL CreateStateObject hr=0x" + dxrHrText(hr);
        }
        hr = sc.stateObject.As(&sc.stateProps);
        if (FAILED(hr)) {
            return "DXR smoke: FAIL QueryInterface(ID3D12StateObjectProperties) hr=0x" + dxrHrText(hr);
        }
    }

    // ---- Shader Binding Table（raygen / miss / hitgroup 各 1 条记录）----
    const UINT kRecordSize = D3D12_SHADER_IDENTIFIER_SIZE_IN_BYTES;
    const UINT64 sbtSize = (UINT64)kRecordSize * 3;
    if (!dxrCreateBuffer(dev, sbtSize, D3D12_HEAP_TYPE_UPLOAD,
            D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
            &sc.sbt, err, "sbt")) {
        return "DXR smoke: FAIL " + err;
    }
    void* mapped = nullptr;
    D3D12_RANGE range{0, (SIZE_T)sbtSize};
    if (FAILED(sc.sbt->Map(0, &range, &mapped))) {
        return "DXR smoke: FAIL sbt Map";
    }
    struct Record {
        unsigned char id[D3D12_SHADER_IDENTIFIER_SIZE_IN_BYTES];
    };
    auto* records = static_cast<Record*>(mapped);
    const void* rayGenId = sc.stateProps->GetShaderIdentifier(L"RayGen");
    const void* missId = sc.stateProps->GetShaderIdentifier(L"Miss");
    const void* hitGroupId = sc.stateProps->GetShaderIdentifier(L"HitGroup");
    if (!rayGenId || !missId || !hitGroupId) {
        sc.sbt->Unmap(0, nullptr);
        return "DXR smoke: FAIL GetShaderIdentifier returned null";
    }
    memcpy(records[0].id, rayGenId, kRecordSize);
    memcpy(records[1].id, missId, kRecordSize);
    memcpy(records[2].id, hitGroupId, kRecordSize);
    D3D12_RANGE written{0, (SIZE_T)sbtSize};
    sc.sbt->Unmap(0, &written);
    return std::string();
}

}  // namespace dx12mc
