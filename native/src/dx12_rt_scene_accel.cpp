// ===========================================================================
// P68：世界几何光追加速结构构建（BLAS / TLAS，渲染线程）
// ===========================================================================

#include "dx12_rt_scene_internal.h"

#include <cstring>
#include <vector>

namespace dx12mc {

bool rtBuildOneBlas(ID3D12GraphicsCommandList4* list, RtSection& section, std::string& err)
{
    DeviceContext& dev = deviceContextForJni();

    D3D12_RAYTRACING_GEOMETRY_DESC geom{};
    geom.Type = D3D12_RAYTRACING_GEOMETRY_TYPE_TRIANGLES;
    geom.Flags = D3D12_RAYTRACING_GEOMETRY_FLAG_OPAQUE;
    geom.Triangles.VertexBuffer.StartAddress = section.vb->GetGPUVirtualAddress();
    geom.Triangles.VertexBuffer.StrideInBytes = (UINT)section.vertexStride;
    geom.Triangles.VertexCount = (UINT)section.vertexCount;
    geom.Triangles.VertexFormat = DXGI_FORMAT_R32G32B32_FLOAT;
    geom.Triangles.IndexBuffer = section.ib->GetGPUVirtualAddress();
    geom.Triangles.IndexCount = (UINT)section.indexCount;
    geom.Triangles.IndexFormat = section.index32 ? DXGI_FORMAT_R32_UINT : DXGI_FORMAT_R16_UINT;
    geom.Triangles.Transform3x4 = 0;

    D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_INPUTS inputs{};
    inputs.Type = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL;
    inputs.DescsLayout = D3D12_ELEMENTS_LAYOUT_ARRAY;
    inputs.NumDescs = 1;
    inputs.pGeometryDescs = &geom;
    inputs.Flags = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_BUILD_FLAG_PREFER_FAST_TRACE;

    D3D12_RAYTRACING_ACCELERATION_STRUCTURE_PREBUILD_INFO info{};
    dev.device5->GetRaytracingAccelerationStructurePrebuildInfo(&inputs, &info);
    if (info.ResultDataMaxSizeInBytes == 0 || info.ScratchDataSizeInBytes == 0) {
        err = "BLAS prebuild info 为空";
        return false;
    }

    ComPtr<ID3D12Resource> blas;
    if (!rtCreateBuffer(dev.device.Get(), info.ResultDataMaxSizeInBytes,
            D3D12_HEAP_TYPE_DEFAULT, D3D12_RESOURCE_STATE_RAYTRACING_ACCELERATION_STRUCTURE,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &blas, err, "BLAS")) {
        return false;
    }
    // 暂存缓冲：构建命令只是被录制，资源必须存活到 GPU 执行完成——局部 ComPtr
    // 会在录制后立刻销毁，留下悬垂的 ScratchAccelerationStructureData。
    // 录制完成后转入延迟释放队列（8 帧后回收，避免长期占用显存）。
    ComPtr<ID3D12Resource> scratch;
    if (!rtCreateBuffer(dev.device.Get(), info.ScratchDataSizeInBytes,
            D3D12_HEAP_TYPE_DEFAULT, D3D12_RESOURCE_STATE_UNORDERED_ACCESS,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &scratch, err, "BLAS scratch")) {
        return false;
    }

    D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_DESC desc{};
    desc.Inputs = inputs;
    desc.DestAccelerationStructureData = blas->GetGPUVirtualAddress();
    desc.ScratchAccelerationStructureData = scratch->GetGPUVirtualAddress();
    desc.SourceAccelerationStructureData = 0;
    list->BuildRaytracingAccelerationStructure(&desc, 0, nullptr);

    {
        RtPendingFree pending;
        pending.scratch = scratch;
        pending.framesLeft = kGeomFreeDelayFrames;
        gRtPendingFree.push_back(std::move(pending));
    }

    D3D12_RESOURCE_BARRIER barrier{};
    barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
    barrier.UAV.pResource = blas.Get();
    list->ResourceBarrier(1, &barrier);

    section.blas = blas;
    section.blasBuilt = true;
    return true;
}

struct RtInstanceEntry {
    long long key;
    int layer;
    float tx, ty, tz;
};

bool rtRebuildTlas(ID3D12GraphicsCommandList4* list4, std::string& err)
{
    DeviceContext& dev = deviceContextForJni();

    std::vector<RtInstanceEntry> entries;
    for (const auto& entry : gRtSections) {
        const RtSection& s = *entry.second;
        if (!s.blasBuilt) {
            continue;
        }
        RtInstanceEntry e;
        e.key = s.key;
        e.layer = s.layer;
        // section 局部坐标 0..16 -> 世界坐标：section 原点 = 坐标 * 16
        e.tx = (float)(s.cx * 16);
        e.ty = (float)(s.cy * 16);
        e.tz = (float)(s.cz * 16);
        entries.push_back(e);
    }
    if (entries.empty()) {
        gRtTlasActive = -1;
        gRtTlasDirty = false;
        return true;
    }

    const UINT count = (UINT)entries.size();
    const UINT64 instanceBytes = (UINT64)count * sizeof(D3D12_RAYTRACING_INSTANCE_DESC);

    // 轮换槽位：槽位数 > 在飞帧数，保证被重写的槽位已经执行完毕。
    const int slot = (gRtTlasActive >= 0) ? (gRtTlasActive + 1) % kTlasSlotCount : 0;

    // 实例描述缓冲同样按槽位轮换：在飞帧可能仍在读旧内容。
    if (!gRtInstanceBuffer[slot] || gRtInstanceCapacity[slot] < count) {
        UINT capacity = gRtInstanceCapacity[slot];
        while (capacity < count) {
            capacity = capacity == 0 ? 256 : capacity * 2;
        }
        ComPtr<ID3D12Resource> buffer;
        if (!rtCreateBuffer(dev.device.Get(), (UINT64)capacity * sizeof(D3D12_RAYTRACING_INSTANCE_DESC),
                D3D12_HEAP_TYPE_UPLOAD, D3D12_RESOURCE_STATE_GENERIC_READ,
                D3D12_RESOURCE_FLAG_NONE, &buffer, err, "TLAS instances")) {
            return false;
        }
        if (gRtInstanceBuffer[slot]) {
            // 旧缓冲可能仍被在飞帧的 TLAS 构建命令读取，延迟释放。
            RtPendingFree pending;
            pending.instance = gRtInstanceBuffer[slot];
            pending.framesLeft = kGeomFreeDelayFrames;
            gRtPendingFree.push_back(std::move(pending));
        }
        gRtInstanceBuffer[slot] = buffer;
        gRtInstanceCapacity[slot] = capacity;
    }

    void* mapped = nullptr;
    if (FAILED(gRtInstanceBuffer[slot]->Map(0, nullptr, &mapped))) {
        err = "TLAS instances Map 失败";
        return false;
    }
    auto* descs = static_cast<D3D12_RAYTRACING_INSTANCE_DESC*>(mapped);
    memset(descs, 0, (size_t)instanceBytes);
    for (UINT i = 0; i < count; ++i) {
        auto it = gRtSections.find(RtKey{entries[i].key, entries[i].layer});
        if (it == gRtSections.end() || !it->second->blasBuilt) {
            continue;
        }
        D3D12_RAYTRACING_INSTANCE_DESC& d = descs[i];
        // 仅平移：3x4 row-major 仿射矩阵
        d.Transform[0][0] = 1.0f;
        d.Transform[1][1] = 1.0f;
        d.Transform[2][2] = 1.0f;
        d.Transform[0][3] = entries[i].tx;
        d.Transform[1][3] = entries[i].ty;
        d.Transform[2][3] = entries[i].tz;
        d.InstanceID = i;
        d.InstanceContributionToHitGroupIndex = 0;
        d.InstanceMask = 0xFF;
        // MC 的三角形绕序与 DXR 默认的顺时针前向不一定一致，关闭裁剪保证不漏遮挡。
        d.Flags = D3D12_RAYTRACING_INSTANCE_FLAG_TRIANGLE_CULL_DISABLE;
        d.AccelerationStructure = it->second->blas->GetGPUVirtualAddress();
    }
    gRtInstanceBuffer[slot]->Unmap(0, nullptr);

    D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_INPUTS inputs{};
    inputs.Type = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL;
    inputs.DescsLayout = D3D12_ELEMENTS_LAYOUT_ARRAY;
    inputs.NumDescs = count;
    inputs.InstanceDescs = gRtInstanceBuffer[slot]->GetGPUVirtualAddress();
    inputs.Flags = D3D12_RAYTRACING_ACCELERATION_STRUCTURE_BUILD_FLAG_PREFER_FAST_TRACE;

    D3D12_RAYTRACING_ACCELERATION_STRUCTURE_PREBUILD_INFO info{};
    dev.device5->GetRaytracingAccelerationStructurePrebuildInfo(&inputs, &info);
    if (info.ResultDataMaxSizeInBytes == 0) {
        err = "TLAS prebuild info 为空";
        return false;
    }

    // 槽位已在上面选好；写目标槽位，避免与在飞帧 DispatchRays 抢同一资源。
    RtTlasSlot& target = gRtTlas[slot];
    if (!target.tlas || target.tlasSize < info.ResultDataMaxSizeInBytes) {
        ComPtr<ID3D12Resource> tlas;
        if (!rtCreateBuffer(dev.device.Get(), info.ResultDataMaxSizeInBytes,
                D3D12_HEAP_TYPE_DEFAULT, D3D12_RESOURCE_STATE_RAYTRACING_ACCELERATION_STRUCTURE,
                D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &tlas, err, "TLAS")) {
            return false;
        }
        target.tlas = tlas;
        target.tlasSize = info.ResultDataMaxSizeInBytes;
    }
    if (!target.scratch || target.scratch->GetDesc().Width < info.ScratchDataSizeInBytes) {
        ComPtr<ID3D12Resource> scratch;
        if (!rtCreateBuffer(dev.device.Get(), info.ScratchDataSizeInBytes,
                D3D12_HEAP_TYPE_DEFAULT, D3D12_RESOURCE_STATE_UNORDERED_ACCESS,
                D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, &scratch, err, "TLAS scratch")) {
            return false;
        }
        target.scratch = scratch;
    }

    D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_DESC desc{};
    desc.Inputs = inputs;
    desc.DestAccelerationStructureData = target.tlas->GetGPUVirtualAddress();
    desc.ScratchAccelerationStructureData = target.scratch->GetGPUVirtualAddress();
    desc.SourceAccelerationStructureData = 0;
    list4->BuildRaytracingAccelerationStructure(&desc, 0, nullptr);

    D3D12_RESOURCE_BARRIER barrier{};
    barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
    barrier.UAV.pResource = target.tlas.Get();
    list4->ResourceBarrier(1, &barrier);

    gRtTlasIndex = slot;
    gRtTlasActive = slot;
    gRtTlasDirty = false;
    return true;
}

bool rtBuildAccelerationStructures(CommandContext* ctx, std::string& err)
{
    DeviceContext* dev = nullptr;
    if (!rtSceneAvailable(dev)) {
        err = "DXR 不可用";
        return false;
    }
    if (!ctx || !ctx->commandList) {
        err = "RT: 命令列表未打开";
        return false;
    }

    std::lock_guard<std::mutex> lock(gRtSceneMutex);

    ComPtr<ID3D12GraphicsCommandList4> list4;
    if (FAILED(ctx->commandList->QueryInterface(IID_PPV_ARGS(&list4)))) {
        err = "RT: 命令列表没有 GraphicsCommandList4";
        return false;
    }

    // 1) 分帧构建 BLAS
    int built = 0;
    for (auto& entry : gRtSections) {
        RtSection& s = *entry.second;
        if (s.blasBuilt) {
            continue;
        }
        if (built >= kBlasBuildsPerFrame) {
            break;
        }
        if (rtBuildOneBlas(list4.Get(), s, err)) {
            gRtTlasDirty = true;
            ++built;
        }
        // 单个 section 失败不致命（可能是退化三角形），继续下一个。
    }

    // 2) 延迟释放 BLAS 已消费的几何缓冲
    for (size_t i = 0; i < gRtPendingFree.size();) {
        RtPendingFree& p = gRtPendingFree[i];
        if (--p.framesLeft <= 0) {
            gRtPendingFree.erase(gRtPendingFree.begin() + (long long)i);
        } else {
            ++i;
        }
    }

    // 3) TLAS
    if (gRtTlasDirty) {
        rtRebuildTlas(list4.Get(), err);
    }

    // 诊断：每 120 帧打印一次场景规模，便于确认几何是否真的送进来了。
    if (++gRtStatsFrame >= 120) {
        gRtStatsFrame = 0;
        int builtCount = 0;
        long long tris = 0;
        for (const auto& entry : gRtSections) {
            if (!entry.second->blasBuilt) {
                continue;
            }
            ++builtCount;
            tris += entry.second->indexCount / 3;
        }
        dbgLog("RT scene: sections=%zu built=%d tris=%lld tlas=%d",
            gRtSections.size(), builtCount, tris, gRtTlasActive);
    }
    return true;
}

}  // namespace dx12mc
