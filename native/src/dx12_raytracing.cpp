// P67 可见光追演示 dispatch / 生命周期 / 独立诊断入口。

#include "dx12_raytracing_internal.h"

#include <cstdio>
#include <string>

namespace dx12mc {

bool ensureDxrDemo(std::string& err) {
    if (gDxrDemo.initialized) return true;
    if (gDxrDemo.failed) {
        err = gDxrDemo.failReason;
        return false;
    }
    std::string e;
    if (!initDxrDemo(e)) {
        gDxrDemo.failed = true;
        gDxrDemo.failReason = e;
        dbgLog("DXR demo: disabled (%s)", e.c_str());
        err = e;
        return false;
    }
    dbgLog("DXR demo: ready (%ux%u, %u tris, RTPSO + SBT built)",
        kDemoWidth, kDemoHeight, gDxrDemo.triCount);
    return true;
}

bool dxrDemoDispatch(ID3D12GraphicsCommandList* list, double timeSec, std::string& err) {
    if (!gDxrDemo.initialized) {
        err = "DXR demo not initialized";
        return false;
    }
    ComPtr<ID3D12GraphicsCommandList4> list4;
    if (FAILED(list->QueryInterface(IID_PPV_ARGS(&list4)))) {
        err = "command list has no ID3D12GraphicsCommandList4";
        return false;
    }

    // 首次 dispatch 时构建 BLAS/TLAS（init 阶段只创建资源，不能录命令）。
    // 顶点缓冲在 UPLOAD 堆，数据已就绪。
    if (!gDxrDemo.asBuilt) {
        D3D12_RAYTRACING_GEOMETRY_DESC geom{};
        geom.Type = D3D12_RAYTRACING_GEOMETRY_TYPE_TRIANGLES;
        geom.Flags = D3D12_RAYTRACING_GEOMETRY_FLAG_NONE;
        geom.Triangles.VertexBuffer.StartAddress = gDxrDemo.vertexBuffer->GetGPUVirtualAddress();
        geom.Triangles.VertexBuffer.StrideInBytes = sizeof(float) * 3;
        geom.Triangles.VertexCount = gDxrDemo.triCount * 3;
        geom.Triangles.VertexFormat = DXGI_FORMAT_R32G32B32_FLOAT;

        D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_INPUTS blasInputs{};
        blasInputs.Type = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL;
        blasInputs.DescsLayout = D3D12_ELEMENTS_LAYOUT_ARRAY;
        blasInputs.NumDescs = 1;
        blasInputs.pGeometryDescs = &geom;
        blasInputs.Flags = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_BUILD_FLAG_PREFER_FAST_TRACE;

        D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_DESC blasBuild{};
        blasBuild.Inputs = blasInputs;
        blasBuild.DestAccelerationStructureData = gDxrDemo.blas->GetGPUVirtualAddress();
        blasBuild.ScratchAccelerationStructureData = gDxrDemo.scratch->GetGPUVirtualAddress();
        list4->BuildRaytracingAccelerationStructure(&blasBuild, 0, nullptr);

        D3D12_RESOURCE_BARRIER uav{};
        uav.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
        uav.UAV.pResource = gDxrDemo.blas.Get();
        list->ResourceBarrier(1, &uav);

        D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_INPUTS tlasInputs{};
        tlasInputs.Type = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL;
        tlasInputs.DescsLayout = D3D12_ELEMENTS_LAYOUT_ARRAY;
        tlasInputs.NumDescs = 1;
        tlasInputs.InstanceDescs = gDxrDemo.instanceBuffer->GetGPUVirtualAddress();
        tlasInputs.Flags = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_BUILD_FLAG_PREFER_FAST_TRACE;

        D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_DESC tlasBuild{};
        tlasBuild.Inputs = tlasInputs;
        tlasBuild.DestAccelerationStructureData = gDxrDemo.tlas->GetGPUVirtualAddress();
        tlasBuild.ScratchAccelerationStructureData = gDxrDemo.scratch->GetGPUVirtualAddress();
        list4->BuildRaytracingAccelerationStructure(&tlasBuild, 0, nullptr);

        uav.UAV.pResource = gDxrDemo.tlas.Get();
        list->ResourceBarrier(1, &uav);
        gDxrDemo.asBuilt = true;
    }

    // 更新时间（相机公转）。
    DemoCB* cb = reinterpret_cast<DemoCB*>(gDxrDemo.cbMapped);
    cb->params[0] = (float)timeSec;
    cb->params[1] = (float)kDemoWidth / (float)kDemoHeight;
    cb->params[2] = 0.0f;
    cb->params[3] = 0.0f;

    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = gDxrDemo.output.Get();
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = gDxrDemo.outputState;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
    list->ResourceBarrier(1, &b);
    gDxrDemo.outputState = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;

    ID3D12DescriptorHeap* heaps[] = { gDxrDemo.heap.Get() };
    list->SetDescriptorHeaps(1, heaps);
    list->SetComputeRootSignature(gDxrDemo.rootSig.Get());
    list->SetComputeRootConstantBufferView(0, gDxrDemo.cbAddr);
    list->SetComputeRootDescriptorTable(1, gDxrDemo.gpuSrv);
    list->SetComputeRootDescriptorTable(2, gDxrDemo.gpuUav);
    list4->SetPipelineState1(gDxrDemo.stateObject.Get());

    const UINT record = D3D12_SHADER_IDENTIFIER_SIZE_IN_BYTES;
    D3D12_DISPATCH_RAYS_DESC desc{};
    desc.RayGenerationShaderRecord.StartAddress = gDxrDemo.sbtAddr;
    desc.RayGenerationShaderRecord.SizeInBytes = record;
    desc.MissShaderTable.StartAddress = gDxrDemo.sbtAddr + record;
    desc.MissShaderTable.SizeInBytes = record;
    desc.MissShaderTable.StrideInBytes = record;
    desc.HitGroupTable.StartAddress = gDxrDemo.sbtAddr + record * 2;
    desc.HitGroupTable.SizeInBytes = record;
    desc.HitGroupTable.StrideInBytes = record;
    desc.Width = kDemoWidth;
    desc.Height = kDemoHeight;
    desc.Depth = 1;
    list4->DispatchRays(&desc);

    b.Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    list->ResourceBarrier(1, &b);
    gDxrDemo.outputState = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    return true;
}

ID3D12Resource* dxrDemoOutputTexture() {
    return gDxrDemo.initialized ? gDxrDemo.output.Get() : nullptr;
}

void resetDxrDemo() {
    if (gDxrDemo.cb && gDxrDemo.cbMapped) {
        gDxrDemo.cb->Unmap(0, nullptr);
    }
    gDxrDemo = DxrDemoState{};
}

// 独立验证：跑一次 demo dispatch 并把 512x288 结果读回，报告若干采样点。
// 仅供 dllexport 诊断入口使用，不参与游戏渲染。
std::string runDxrDemoTest() {
    std::string err;
    DeviceContext& ctx = deviceContextForJni();
    if (!ctx.device || !ctx.device5) {
        return "DXR demo: skipped (no ID3D12Device5)";
    }
    const double t0 = nowMs();
    if (!ensureDxrDemo(err)) {
        return "DXR demo: FAIL " + err;
    }

    ID3D12Device* dev = ctx.device.Get();
    ComPtr<ID3D12CommandAllocator> allocator;
    ComPtr<ID3D12GraphicsCommandList> list;
    ComPtr<ID3D12CommandQueue> queue;
    ComPtr<ID3D12Fence> fence;
    HANDLE ev = nullptr;

    HRESULT hr = dev->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
        IID_PPV_ARGS(&allocator));
    if (FAILED(hr)) return "DXR demo: FAIL CreateCommandAllocator 0x" + dxrHrText(hr);
    hr = dev->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, allocator.Get(),
        nullptr, IID_PPV_ARGS(&list));
    if (FAILED(hr)) return "DXR demo: FAIL CreateCommandList 0x" + dxrHrText(hr);
    D3D12_COMMAND_QUEUE_DESC qd{};
    qd.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    hr = dev->CreateCommandQueue(&qd, IID_PPV_ARGS(&queue));
    if (FAILED(hr)) return "DXR demo: FAIL CreateCommandQueue 0x" + dxrHrText(hr);
    hr = dev->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&fence));
    if (FAILED(hr)) return "DXR demo: FAIL CreateFence 0x" + dxrHrText(hr);
    ev = CreateEvent(nullptr, FALSE, FALSE, nullptr);
    if (!ev) return "DXR demo: FAIL CreateEvent";

    // DispatchRays（t=1.0s，固定相机角度便于比对）。
    if (!dxrDemoDispatch(list.Get(), 1.0, err)) {
        CloseHandle(ev);
        return "DXR demo: FAIL dispatch " + err;
    }

    // 读回缓冲。
    const UINT rowPitch = (kDemoWidth * 4 + 255) & ~255u;
    ComPtr<ID3D12Resource> readback;
    if (!dxrCreateBuffer(dev, (UINT64)rowPitch * kDemoHeight, D3D12_HEAP_TYPE_READBACK,
            D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_FLAG_NONE,
            &readback, err, "demo readback")) {
        CloseHandle(ev);
        return "DXR demo: FAIL " + err;
    }

    // 输出纹理 PIXEL_SHADER_RESOURCE -> COPY_SOURCE。
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = gDxrDemo.output.Get();
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = gDxrDemo.outputState;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_SOURCE;
    list->ResourceBarrier(1, &b);
    gDxrDemo.outputState = D3D12_RESOURCE_STATE_COPY_SOURCE;

    D3D12_TEXTURE_COPY_LOCATION dst{};
    dst.pResource = readback.Get();
    dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
    dst.PlacedFootprint.Footprint.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    dst.PlacedFootprint.Footprint.Width = kDemoWidth;
    dst.PlacedFootprint.Footprint.Height = kDemoHeight;
    dst.PlacedFootprint.Footprint.Depth = 1;
    dst.PlacedFootprint.Footprint.RowPitch = rowPitch;

    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = gDxrDemo.output.Get();
    src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    src.SubresourceIndex = 0;
    list->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);

    // 复位为 PIXEL_SHADER_RESOURCE，保持与游戏路径一致。
    b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_SOURCE;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    list->ResourceBarrier(1, &b);
    gDxrDemo.outputState = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;

    hr = list->Close();
    if (FAILED(hr)) {
        CloseHandle(ev);
        return "DXR demo: FAIL list Close 0x" + dxrHrText(hr);
    }
    ID3D12CommandList* lists[] = { list.Get() };
    queue->ExecuteCommandLists(1, lists);
    hr = queue->Signal(fence.Get(), 1);
    if (FAILED(hr)) {
        CloseHandle(ev);
        return "DXR demo: FAIL queue Signal 0x" + dxrHrText(hr);
    }
    if (fence->GetCompletedValue() < 1) {
        fence->SetEventOnCompletion(1, ev);
        if (WaitForSingleObject(ev, 10000) != WAIT_OBJECT_0) {
            CloseHandle(ev);
            return "DXR demo: FAIL GPU wait timeout (10s)";
        }
    }
    CloseHandle(ev);
    hr = dev->GetDeviceRemovedReason();
    if (FAILED(hr)) {
        return "DXR demo: FAIL device removed 0x" + dxrHrText(hr);
    }

    unsigned char* pixels = nullptr;
    D3D12_RANGE readRange{0, (SIZE_T)rowPitch * kDemoHeight};
    hr = readback->Map(0, &readRange, reinterpret_cast<void**>(&pixels));
    if (FAILED(hr)) return "DXR demo: FAIL readback Map 0x" + dxrHrText(hr);

    auto sample = [&](UINT x, UINT y, int out[3]) {
        const size_t idx = (size_t)y * rowPitch + (size_t)x * 4;
        out[0] = pixels[idx + 0];
        out[1] = pixels[idx + 1];
        out[2] = pixels[idx + 2];
    };
    int center[3], sky[3], floorPx[3];
    sample(kDemoWidth / 2, kDemoHeight / 2, center);
    sample(kDemoWidth / 8, kDemoHeight / 8, sky);
    sample(kDemoWidth / 2, (UINT)(kDemoHeight * 0.85f), floorPx);
    D3D12_RANGE noWrite{0, 0};
    readback->Unmap(0, &noWrite);

    const bool notBlack = (center[0] + center[1] + center[2]) > 24;
    const double elapsed = nowMs() - t0;
    char buf[400];
    snprintf(buf, sizeof(buf),
        "DXR demo: %s (512x288, center=[%d,%d,%d] sky=[%d,%d,%d] "
        "floor=[%d,%d,%d], %.1f ms)",
        notBlack ? "PASS" : "BLACK",
        center[0], center[1], center[2], sky[0], sky[1], sky[2],
        floorPx[0], floorPx[1], floorPx[2], elapsed);
    dbgLog("%s", buf);
    return buf;
}

}  // namespace dx12mc

// 诊断入口：可见 RT 演示（512x288 场景）单次执行 + 读回验证。
extern "C" __declspec(dllexport) int dxrDemoStandalone() {
    std::string err;
    if (!dx12mc::ensureDevice(err)) {
        std::fprintf(stderr, "[dxr-demo-standalone] ensureDevice failed: %s\n", err.c_str());
        return 1;
    }
    std::string result = dx12mc::runDxrDemoTest();
    std::fprintf(stderr, "[dxr-demo-standalone] %s\n", result.c_str());
    return result.find("PASS") != std::string::npos ? 0 : 2;
}
