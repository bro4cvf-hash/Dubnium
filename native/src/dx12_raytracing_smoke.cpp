// DXR（DirectX Raytracing）冒烟测试执行、读回与独立诊断导出。

#include "dx12_raytracing_internal.h"

#include <cstdio>
#include <string>

namespace dx12mc {

std::string runDxrSmokeTest() {
    DeviceContext& ctx = deviceContextForJni();
    if (!ctx.device || !ctx.device5) {
        return "DXR smoke: skipped (no ID3D12Device5 / raytracing tier 0)";
    }
    ID3D12Device5* dev5 = ctx.device5.Get();
    ID3D12Device* dev = ctx.device.Get();
    const double t0 = nowMs();

    DxrSmokeCtx sc;
    std::string setupErr = dxrSmokeSetup(dev, dev5, sc);
    if (!setupErr.empty()) {
        return setupErr;
    }

    const UINT kRecordSize = D3D12_SHADER_IDENTIFIER_SIZE_IN_BYTES;

    // ---- 命令层：私有 queue/allocator/fence，跑完即销毁 ----
    ComPtr<ID3D12CommandQueue> queue;
    ComPtr<ID3D12CommandAllocator> allocator;
    ComPtr<ID3D12GraphicsCommandList4> cmd;
    ComPtr<ID3D12Fence> fence;
    HANDLE fenceEvent = nullptr;
    {
        D3D12_COMMAND_QUEUE_DESC qd{};
        qd.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
        qd.Flags = D3D12_COMMAND_QUEUE_FLAG_NONE;
        HRESULT hr = dev->CreateCommandQueue(&qd, IID_PPV_ARGS(&queue));
        if (FAILED(hr)) {
            return "DXR smoke: FAIL CreateCommandQueue hr=0x" + dxrHrText(hr);
        }
        hr = dev->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
            IID_PPV_ARGS(&allocator));
        if (FAILED(hr)) {
            return "DXR smoke: FAIL CreateCommandAllocator hr=0x" + dxrHrText(hr);
        }
        hr = dev->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, allocator.Get(),
            nullptr, IID_PPV_ARGS(&cmd));
        if (FAILED(hr)) {
            return "DXR smoke: FAIL CreateCommandList hr=0x" + dxrHrText(hr);
        }
        hr = dev->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&fence));
        if (FAILED(hr)) {
            return "DXR smoke: FAIL CreateFence hr=0x" + dxrHrText(hr);
        }
        fenceEvent = CreateEvent(nullptr, FALSE, FALSE, nullptr);
        if (!fenceEvent) {
            return "DXR smoke: FAIL CreateEvent";
        }
    }

    // ---- 记录：BLAS/TLAS 构建 + DispatchRays + readback ----
    {
        D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_DESC blasBuild{};
        blasBuild.Inputs = sc.blasInputs;
        blasBuild.DestAccelerationStructureData = sc.blas->GetGPUVirtualAddress();
        blasBuild.ScratchAccelerationStructureData = sc.scratch->GetGPUVirtualAddress();
        cmd->BuildRaytracingAccelerationStructure(&blasBuild, 0, nullptr);

        // BLAS 写入后，TLAS 构建需要看到完整结果。
        D3D12_RESOURCE_BARRIER uavBarrier{};
        uavBarrier.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
        uavBarrier.UAV.pResource = sc.blas.Get();
        cmd->ResourceBarrier(1, &uavBarrier);

        D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_DESC tlasBuild{};
        tlasBuild.Inputs = sc.tlasInputs;
        tlasBuild.DestAccelerationStructureData = sc.tlas->GetGPUVirtualAddress();
        tlasBuild.ScratchAccelerationStructureData = sc.scratch->GetGPUVirtualAddress();
        cmd->BuildRaytracingAccelerationStructure(&tlasBuild, 0, nullptr);

        D3D12_RESOURCE_BARRIER tlasBarrier{};
        tlasBarrier.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
        tlasBarrier.UAV.pResource = sc.tlas.Get();
        cmd->ResourceBarrier(1, &tlasBarrier);

        // 输出纹理 COMMON -> UNORDERED_ACCESS
        D3D12_RESOURCE_BARRIER toUav{};
        toUav.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        toUav.Transition.pResource = sc.output.Get();
        toUav.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        toUav.Transition.StateBefore = D3D12_RESOURCE_STATE_COMMON;
        toUav.Transition.StateAfter = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        cmd->ResourceBarrier(1, &toUav);

        ID3D12DescriptorHeap* heaps[] = { sc.heap.Get() };
        cmd->SetDescriptorHeaps(1, heaps);
        cmd->SetComputeRootSignature(sc.rootSig.Get());
        cmd->SetComputeRootDescriptorTable(0, sc.gpuSrv);
        cmd->SetComputeRootDescriptorTable(1, sc.gpuUav);
        cmd->SetPipelineState1(sc.stateObject.Get());

        D3D12_GPU_VIRTUAL_ADDRESS sbtAddr = sc.sbt->GetGPUVirtualAddress();
        D3D12_DISPATCH_RAYS_DESC dispatch{};
        dispatch.RayGenerationShaderRecord.StartAddress = sbtAddr;
        dispatch.RayGenerationShaderRecord.SizeInBytes = kRecordSize;
        dispatch.MissShaderTable.StartAddress = sbtAddr + kRecordSize;
        dispatch.MissShaderTable.SizeInBytes = kRecordSize;
        dispatch.MissShaderTable.StrideInBytes = kRecordSize;
        dispatch.HitGroupTable.StartAddress = sbtAddr + kRecordSize * 2;
        dispatch.HitGroupTable.SizeInBytes = kRecordSize;
        dispatch.HitGroupTable.StrideInBytes = kRecordSize;
        dispatch.Width = kDxrSmokeDim;
        dispatch.Height = kDxrSmokeDim;
        dispatch.Depth = 1;
        cmd->DispatchRays(&dispatch);

        // 输出纹理 UNORDERED_ACCESS -> COPY_SOURCE
        D3D12_RESOURCE_BARRIER toCopy{};
        toCopy.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        toCopy.Transition.pResource = sc.output.Get();
        toCopy.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        toCopy.Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        toCopy.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_SOURCE;
        cmd->ResourceBarrier(1, &toCopy);

        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = sc.readback.Get();
        dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        dst.PlacedFootprint.Footprint.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        dst.PlacedFootprint.Footprint.Width = kDxrSmokeDim;
        dst.PlacedFootprint.Footprint.Height = kDxrSmokeDim;
        dst.PlacedFootprint.Footprint.Depth = 1;
        dst.PlacedFootprint.Footprint.RowPitch = kDxrSmokeRowPitch;

        D3D12_TEXTURE_COPY_LOCATION src{};
        src.pResource = sc.output.Get();
        src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
        src.SubresourceIndex = 0;
        cmd->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);

        HRESULT hr = cmd->Close();
        if (FAILED(hr)) {
            CloseHandle(fenceEvent);
            return "DXR smoke: FAIL command list Close hr=0x" + dxrHrText(hr);
        }
    }

    {
        ID3D12CommandList* lists[] = { cmd.Get() };
        queue->ExecuteCommandLists(1, lists);
        HRESULT hr = queue->Signal(fence.Get(), 1);
        if (FAILED(hr)) {
            CloseHandle(fenceEvent);
            return "DXR smoke: FAIL queue Signal hr=0x" + dxrHrText(hr);
        }
        if (fence->GetCompletedValue() < 1) {
            hr = fence->SetEventOnCompletion(1, fenceEvent);
            if (FAILED(hr)) {
                CloseHandle(fenceEvent);
                return "DXR smoke: FAIL SetEventOnCompletion hr=0x" + dxrHrText(hr);
            }
            if (WaitForSingleObject(fenceEvent, 5000) != WAIT_OBJECT_0) {
                CloseHandle(fenceEvent);
                return "DXR smoke: FAIL GPU wait timeout (5s)";
            }
        }
    }
    CloseHandle(fenceEvent);

    // ---- 读回像素：中心 = 命中（暖色），左上角 = 未命中（蓝色）----
    unsigned char* pixels = nullptr;
    D3D12_RANGE readRange{0, (SIZE_T)kDxrSmokeReadbackSize};
    if (FAILED(sc.readback->Map(0, &readRange, reinterpret_cast<void**>(&pixels)))) {
        return "DXR smoke: FAIL readback Map";
    }
    const size_t centerIdx = ((size_t)(kDxrSmokeDim / 2) * kDxrSmokeRowPitch) + (kDxrSmokeDim / 2) * 4;
    const int cr = pixels[centerIdx + 0];
    const int cg = pixels[centerIdx + 1];
    const int cb = pixels[centerIdx + 2];
    const int mr = pixels[0];
    const int mg = pixels[1];
    const int mb = pixels[2];
    D3D12_RANGE noWrite{0, 0};
    sc.readback->Unmap(0, &noWrite);

    const bool hitOk = cr > 200 && cb < 100;
    const bool missOk = mb > 90 && mr < 60;
    const double elapsed = nowMs() - t0;

    char buf[320];
    snprintf(buf, sizeof(buf),
        "DXR smoke: %s (BLAS+TLAS+RTPSO+DispatchRays 64x64, center=[%d,%d,%d] "
        "corner=[%d,%d,%d], %.1f ms)",
        (hitOk && missOk) ? "PASS" : "MISMATCH",
        cr, cg, cb, mr, mg, mb, elapsed);
    dbgLog("%s", buf);
    return buf;
}

}  // namespace dx12mc

// 诊断入口：供独立测试程序（无 JVM）加载本 DLL 后直接验证 DXR 链路。
extern "C" __declspec(dllexport) int dxrSmokeTestStandalone() {
    std::string err;
    if (!dx12mc::ensureDevice(err)) {
        std::fprintf(stderr, "[dxr-standalone] ensureDevice failed: %s\n", err.c_str());
        return 1;
    }
    std::string result = dx12mc::runDxrSmokeTest();
    std::fprintf(stderr, "[dxr-standalone] %s\n", result.c_str());
    return result.find("PASS") != std::string::npos ? 0 : 2;
}
