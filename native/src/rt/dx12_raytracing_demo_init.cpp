// P67 可见光追演示初始化（资源 / AS / 根签名 / RTPSO / SBT / CB）。

#include "dx12_raytracing_internal.h"
#include "dxr_demo_bytes.h"

#include <cstring>

namespace dx12mc {

bool initDxrDemoPipelineAndSbt(ID3D12Device* dev, ID3D12Device5* dev5,
                               const DemoScene& scene, std::string& err) {
    // ---- 全局根签名：CBV(b0) + SRV table(t0) + UAV table(u0) ----
    {
        D3D12_DESCRIPTOR_RANGE ranges[2]{};
        ranges[0].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        ranges[0].NumDescriptors = 1;
        ranges[0].BaseShaderRegister = 0;
        ranges[1].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
        ranges[1].NumDescriptors = 1;
        ranges[1].BaseShaderRegister = 0;

        D3D12_ROOT_PARAMETER params[3]{};
        params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
        params[0].Descriptor.ShaderRegister = 0;
        params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[1].DescriptorTable.NumDescriptorRanges = 1;
        params[1].DescriptorTable.pDescriptorRanges = &ranges[0];
        params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[2].DescriptorTable.NumDescriptorRanges = 1;
        params[2].DescriptorTable.pDescriptorRanges = &ranges[1];
        params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

        D3D12_ROOT_SIGNATURE_DESC rsDesc{};
        rsDesc.NumParameters = 3;
        rsDesc.pParameters = params;

        ComPtr<ID3DBlob> sigBlob, sigErr;
        HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
            &sigBlob, &sigErr);
        if (FAILED(hr)) {
            err = "demo SerializeRootSignature hr=0x" + dxrHrText(hr);
            return false;
        }
        hr = dev->CreateRootSignature(0, sigBlob->GetBufferPointer(),
            sigBlob->GetBufferSize(), IID_PPV_ARGS(&gDxrDemo.rootSig));
        if (FAILED(hr)) {
            err = "demo CreateRootSignature hr=0x" + dxrHrText(hr);
            return false;
        }
    }

    // ---- RTPSO ----
    {
        D3D12_DXIL_LIBRARY_DESC libDesc{};
        libDesc.DXILLibrary.pShaderBytecode = g_dxrDemoLib;
        libDesc.DXILLibrary.BytecodeLength = sizeof(g_dxrDemoLib);
        D3D12_EXPORT_DESC exports[4]{};
        exports[0].Name = L"RayGen";
        exports[1].Name = L"ClosestHit";
        exports[2].Name = L"AnyHit";
        exports[3].Name = L"Miss";
        libDesc.NumExports = 4;
        libDesc.pExports = exports;

        D3D12_HIT_GROUP_DESC hitGroup{};
        hitGroup.HitGroupExport = L"HitGroup";
        hitGroup.Type = D3D12_HIT_GROUP_TYPE_TRIANGLES;
        hitGroup.ClosestHitShaderImport = L"ClosestHit";
        hitGroup.AnyHitShaderImport = L"AnyHit";

        D3D12_RAYTRACING_SHADER_CONFIG shaderCfg{};
        shaderCfg.MaxPayloadSizeInBytes = 32;   // Payload 实际 20 字节
        shaderCfg.MaxAttributeSizeInBytes = sizeof(float) * 2;

        D3D12_RAYTRACING_PIPELINE_CONFIG pipelineCfg{};
        pipelineCfg.MaxTraceRecursionDepth = 2;  // 主射线 + 阴影射线

        D3D12_GLOBAL_ROOT_SIGNATURE globalRoot{};
        globalRoot.pGlobalRootSignature = gDxrDemo.rootSig.Get();

        LPCWSTR assocExports[] = { L"RayGen", L"ClosestHit", L"AnyHit", L"Miss", L"HitGroup" };
        D3D12_SUBOBJECT_TO_EXPORTS_ASSOCIATION assoc{};
        assoc.NumExports = 5;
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

        HRESULT hr = dev5->CreateStateObject(&soDesc, IID_PPV_ARGS(&gDxrDemo.stateObject));
        if (FAILED(hr)) {
            err = "demo CreateStateObject hr=0x" + dxrHrText(hr);
            return false;
        }
        hr = gDxrDemo.stateObject.As(&gDxrDemo.props);
        if (FAILED(hr)) {
            err = "demo QueryInterface(ID3D12StateObjectProperties) hr=0x" + dxrHrText(hr);
            return false;
        }
    }

    // ---- SBT：raygen / miss / hitgroup 各 1 条 ----
    {
        const UINT record = D3D12_SHADER_IDENTIFIER_SIZE_IN_BYTES;
        const UINT64 sbtSize = (UINT64)record * 3;
        if (!dxrCreateBuffer(dev, sbtSize, D3D12_HEAP_TYPE_UPLOAD,
                D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
                &gDxrDemo.sbt, err, "demo sbt")) {
            return false;
        }
        void* mapped = nullptr;
        if (FAILED(gDxrDemo.sbt->Map(0, nullptr, &mapped))) {
            err = "demo sbt Map failed";
            return false;
        }
        const void* rg = gDxrDemo.props->GetShaderIdentifier(L"RayGen");
        const void* ms = gDxrDemo.props->GetShaderIdentifier(L"Miss");
        const void* hg = gDxrDemo.props->GetShaderIdentifier(L"HitGroup");
        if (!rg || !ms || !hg) {
            gDxrDemo.sbt->Unmap(0, nullptr);
            err = "demo GetShaderIdentifier returned null";
            return false;
        }
        unsigned char* p = static_cast<unsigned char*>(mapped);
        memcpy(p, rg, record);
        memcpy(p + record, ms, record);
        memcpy(p + record * 2, hg, record);
        gDxrDemo.sbt->Unmap(0, nullptr);
        gDxrDemo.sbtAddr = gDxrDemo.sbt->GetGPUVirtualAddress();
    }

    // ---- 场景常量缓冲（持久映射，每帧只更新 params）----
    {
        const UINT64 cbSize = 1792;  // sizeof(DemoCB)=1552，向上 256 对齐
        if (!dxrCreateBuffer(dev, cbSize, D3D12_HEAP_TYPE_UPLOAD,
                D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
                &gDxrDemo.cb, err, "demo cb")) {
            return false;
        }
        void* mapped = nullptr;
        if (FAILED(gDxrDemo.cb->Map(0, nullptr, &mapped))) {
            err = "demo cb Map failed";
            return false;
        }
        gDxrDemo.cbMapped = static_cast<unsigned char*>(mapped);
        DemoCB* cb = reinterpret_cast<DemoCB*>(gDxrDemo.cbMapped);
        memset(cb, 0, sizeof(DemoCB));
        for (UINT i = 0; i < scene.triCount; ++i) {
            memcpy(cb->triColor[i], &scene.triColor[i * 4], sizeof(float) * 4);
            memcpy(cb->triNormal[i], &scene.triNormal[i * 4], sizeof(float) * 4);
        }
        gDxrDemo.cbAddr = gDxrDemo.cb->GetGPUVirtualAddress();
    }

    return true;
}

bool initDxrDemo(std::string& err) {
    DeviceContext& ctx = deviceContextForJni();
    if (!ctx.device || !ctx.device5) {
        err = "DXR not available (no ID3D12Device5)";
        return false;
    }
    ID3D12Device* dev = ctx.device.Get();
    ID3D12Device5* dev5 = ctx.device5.Get();

    DemoScene scene;
    buildDxrDemoScene(scene);
    if (scene.triCount == 0) {
        err = "empty demo scene";
        return false;
    }
    gDxrDemo.triCount = scene.triCount;

    // ---- 输出纹理（UAV，供 DispatchRays 写入）----
    {
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_DEFAULT;
        hp.CreationNodeMask = 1;
        hp.VisibleNodeMask = 1;

        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        rd.Width = kDemoWidth;
        rd.Height = kDemoHeight;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        rd.SampleDesc.Count = 1;
        rd.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN;
        rd.Flags = D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;

        HRESULT hr = dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&gDxrDemo.output));
        if (FAILED(hr)) {
            err = "demo output texture hr=0x" + dxrHrText(hr);
            return false;
        }
        gDxrDemo.outputState = D3D12_RESOURCE_STATE_COMMON;
    }

    // ---- 顶点缓冲 ----
    if (!dxrUploadBuffer(dev, scene.verts.data(), scene.verts.size() * sizeof(float),
            &gDxrDemo.vertexBuffer, err, "demo vb")) {
        return false;
    }

    // ---- BLAS ----
    D3D12_RAYTRACING_GEOMETRY_DESC geom{};
    geom.Type = D3D12_RAYTRACING_GEOMETRY_TYPE_TRIANGLES;
    // 不能用 OPAQUE：否则 any-hit 不会被调用，阴影射线无法判定命中
    //（SKIP_CLOSEST_HIT_SHADER 下 payload 永远不会被置位）。
    geom.Flags = D3D12_RAYTRACING_GEOMETRY_FLAG_NONE;
    geom.Triangles.VertexBuffer.StartAddress = gDxrDemo.vertexBuffer->GetGPUVirtualAddress();
    geom.Triangles.VertexBuffer.StrideInBytes = sizeof(float) * 3;
    geom.Triangles.VertexCount = scene.triCount * 3;
    geom.Triangles.VertexFormat = DXGI_FORMAT_R32G32B32_FLOAT;

    D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_INPUTS blasInputs{};
    blasInputs.Type = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL;
    blasInputs.DescsLayout = D3D12_ELEMENTS_LAYOUT_ARRAY;
    blasInputs.NumDescs = 1;
    blasInputs.pGeometryDescs = &geom;
    blasInputs.Flags = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_BUILD_FLAG_PREFER_FAST_TRACE;

    D3D12_RAYTRACING_ACCELERATION_STRUCTURE_PREBUILD_INFO blasInfo{};
    dev5->GetRaytracingAccelerationStructurePrebuildInfo(&blasInputs, &blasInfo);
    if (blasInfo.ResultDataMaxSizeInBytes == 0) {
        err = "demo BLAS prebuild info is zero";
        return false;
    }
    if (!dxrCreateBuffer(dev, blasInfo.ResultDataMaxSizeInBytes, D3D12_HEAP_TYPE_DEFAULT,
            D3D12_RESOURCE_STATE_RAYTRACING_ACCELERATION_STRUCTURE,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &gDxrDemo.blas, err, "demo blas")) {
        return false;
    }

    // ---- TLAS（单实例，单位变换）----
    D3D12_RAYTRACING_INSTANCE_DESC inst{};
    inst.Transform[0][0] = 1.0f;
    inst.Transform[1][1] = 1.0f;
    inst.Transform[2][2] = 1.0f;
    inst.InstanceMask = 0xFF;
    inst.AccelerationStructure = gDxrDemo.blas->GetGPUVirtualAddress();
    if (!dxrUploadBuffer(dev, &inst, sizeof(inst), &gDxrDemo.instanceBuffer, err, "demo instance")) {
        return false;
    }

    D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_INPUTS tlasInputs{};
    tlasInputs.Type = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL;
    tlasInputs.DescsLayout = D3D12_ELEMENTS_LAYOUT_ARRAY;
    tlasInputs.NumDescs = 1;
    tlasInputs.InstanceDescs = gDxrDemo.instanceBuffer->GetGPUVirtualAddress();
    tlasInputs.Flags = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_BUILD_FLAG_PREFER_FAST_TRACE;

    D3D12_RAYTRACING_ACCELERATION_STRUCTURE_PREBUILD_INFO tlasInfo{};
    dev5->GetRaytracingAccelerationStructurePrebuildInfo(&tlasInputs, &tlasInfo);
    if (tlasInfo.ResultDataMaxSizeInBytes == 0) {
        err = "demo TLAS prebuild info is zero";
        return false;
    }
    if (!dxrCreateBuffer(dev, tlasInfo.ResultDataMaxSizeInBytes, D3D12_HEAP_TYPE_DEFAULT,
            D3D12_RESOURCE_STATE_RAYTRACING_ACCELERATION_STRUCTURE,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &gDxrDemo.tlas, err, "demo tlas")) {
        return false;
    }

    const UINT64 scratchSize = (blasInfo.ScratchDataSizeInBytes > tlasInfo.ScratchDataSizeInBytes
        ? blasInfo.ScratchDataSizeInBytes : tlasInfo.ScratchDataSizeInBytes);
    if (!dxrCreateBuffer(dev, scratchSize, D3D12_HEAP_TYPE_DEFAULT,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &gDxrDemo.scratch, err, "demo scratch")) {
        return false;
    }

    // ---- 描述符堆：SRV(t0)=TLAS, UAV(u0)=输出纹理 ----
    D3D12_DESCRIPTOR_HEAP_DESC hd{};
    hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    hd.NumDescriptors = 2;
    hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
    HRESULT hr = dev->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gDxrDemo.heap));
    if (FAILED(hr)) {
        err = "demo descriptor heap hr=0x" + dxrHrText(hr);
        return false;
    }
    const UINT inc = dev->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    D3D12_CPU_DESCRIPTOR_HANDLE cpuSrv = gDxrDemo.heap->GetCPUDescriptorHandleForHeapStart();
    D3D12_CPU_DESCRIPTOR_HANDLE cpuUav = { cpuSrv.ptr + inc };
    gDxrDemo.gpuSrv = gDxrDemo.heap->GetGPUDescriptorHandleForHeapStart();
    gDxrDemo.gpuUav = { gDxrDemo.gpuSrv.ptr + inc };

    D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
    srv.ViewDimension = D3D12_SRV_DIMENSION_RAYTRACING_ACCELERATION_STRUCTURE;
    srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    srv.RaytracingAccelerationStructure.Location = gDxrDemo.tlas->GetGPUVirtualAddress();
    dev->CreateShaderResourceView(nullptr, &srv, cpuSrv);

    D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
    uav.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
    dev->CreateUnorderedAccessView(gDxrDemo.output.Get(), nullptr, &uav, cpuUav);

    if (!initDxrDemoPipelineAndSbt(dev, dev5, scene, err)) {
        return false;
    }
    gDxrDemo.initialized = true;
    return true;
}

}  // namespace dx12mc
