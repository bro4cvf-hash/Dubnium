// ===========================================================================
// P68：世界几何光追场景（DXR）
//
// 数据流：
//   Java（区块网格 worker 线程）
//     -> rtUpdateSection(key, section 坐标, 顶点/索引字节)
//     -> 每个 section 一份 UPLOAD 堆顶点/索引 + 一个 BLAS
//   native（渲染线程，每帧）
//     -> rtBuildAccelerationStructures：分帧构建 BLAS，脏时重建 TLAS
//     -> rtDispatch：深度重建世界位置 -> 向太阳发 shadow ray -> UAV 可见性
//
// 只在 RT 可用（ID3D12Device5 非空）时工作；否则各入口直接返回 false，
// 光影包会退化为不带光追阴影的画面。
// ===========================================================================

#include "dx12_rt_scene_internal.h"

#include <algorithm>
#include <cstring>
#include <unordered_set>

namespace dx12mc {

std::mutex gRtSceneMutex;
std::unordered_map<RtKey, std::unique_ptr<RtSection>, RtKeyHash> gRtSections;
std::vector<RtPendingFree> gRtPendingFree;
bool gRtTlasDirty = true;
int gRtStatsFrame = 0;

RtTlasSlot gRtTlas[kTlasSlotCount];
int gRtTlasIndex = 0;
int gRtTlasActive = -1;

ComPtr<ID3D12Resource> gRtInstanceBuffer[kTlasSlotCount];
UINT gRtInstanceCapacity[kTlasSlotCount] = {};

RtPipeline gRtPipeline;

// ---------------------------------------------------------------------------
// 场景登记（可在 worker 线程调用）
// ---------------------------------------------------------------------------

bool rtUpdateSection(long long key, int layer, int cx, int cy, int cz,
    const void* vertices, int vertexBytes, int vertexStride, int vertexCount,
    const void* indices, int indexBytes, int indexCount, bool index32,
    std::string& err)
{
    DeviceContext* dev = nullptr;
    if (!rtSceneAvailable(dev)) {
        err = "DXR 不可用";
        return false;
    }
    if (!vertices || vertexBytes <= 0 || vertexCount < 3 || !indices || indexCount < 3) {
        err = "RT section 几何为空";
        return false;
    }
    if (vertexStride < 12) {
        err = "RT section 顶点 stride 过小: " + std::to_string(vertexStride);
        return false;
    }

    ComPtr<ID3D12Resource> vb;
    ComPtr<ID3D12Resource> ib;
    if (!rtCreateBuffer(dev->device.Get(), (UINT64)vertexBytes, D3D12_HEAP_TYPE_UPLOAD,
            D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
            &vb, err, "RT section vb")) {
        return false;
    }
    if (!rtCreateBuffer(dev->device.Get(), (UINT64)indexBytes, D3D12_HEAP_TYPE_UPLOAD,
            D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
            &ib, err, "RT section ib")) {
        return false;
    }

    void* dst = nullptr;
    if (FAILED(vb->Map(0, nullptr, &dst))) {
        err = "RT section vb Map 失败";
        return false;
    }
    memcpy(dst, vertices, (size_t)vertexBytes);
    vb->Unmap(0, nullptr);

    dst = nullptr;
    if (FAILED(ib->Map(0, nullptr, &dst))) {
        err = "RT section ib Map 失败";
        return false;
    }
    memcpy(dst, indices, (size_t)indexBytes);
    ib->Unmap(0, nullptr);

    auto section = std::make_unique<RtSection>();
    section->key = key;
    section->layer = layer;
    section->cx = cx;
    section->cy = cy;
    section->cz = cz;
    section->vertexCount = vertexCount;
    section->vertexStride = vertexStride;
    section->indexCount = indexCount;
    section->index32 = index32;
    section->vb = vb;
    section->ib = ib;

    const RtKey mapKey{key, layer};
    {
        std::lock_guard<std::mutex> lock(gRtSceneMutex);
        auto it = gRtSections.find(mapKey);
        if (it != gRtSections.end() && it->second->blasBuilt) {
            // 旧几何/BLAS 已被 TLAS 读过，延迟释放（立即释放会在飞帧引用悬垂）。
            RtPendingFree pending;
            pending.vb = it->second->vb;
            pending.ib = it->second->ib;
            pending.blas = it->second->blas;
            pending.framesLeft = kGeomFreeDelayFrames;
            gRtPendingFree.push_back(std::move(pending));
        }
        gRtSections[mapKey] = std::move(section);
        gRtTlasDirty = true;
    }
    return true;
}

bool rtRemoveSection(long long key)
{
    std::lock_guard<std::mutex> lock(gRtSceneMutex);
    bool removed = false;
    for (auto it = gRtSections.begin(); it != gRtSections.end();) {
        if (it->first.node != key) {
            ++it;
            continue;
        }
        if (it->second->blasBuilt) {
            RtPendingFree pending;
            pending.vb = it->second->vb;
            pending.ib = it->second->ib;
            pending.blas = it->second->blas;
            pending.framesLeft = kGeomFreeDelayFrames;
            gRtPendingFree.push_back(std::move(pending));
        }
        it = gRtSections.erase(it);
        removed = true;
    }
    if (removed) {
        gRtTlasDirty = true;
    }
    return removed;
}

void rtResetScene()
{
    std::lock_guard<std::mutex> lock(gRtSceneMutex);
    // 不能立即销毁：在飞帧的 TLAS 构建 / DispatchRays 可能仍引用这些资源，
    // 全部转入延迟释放队列，由后续帧的构建调用逐步回收。
    for (auto& entry : gRtSections) {
        RtPendingFree pending;
        pending.vb = entry.second->vb;
        pending.ib = entry.second->ib;
        pending.blas = entry.second->blas;
        if (pending.vb || pending.blas) {
            pending.framesLeft = kGeomFreeDelayFrames;
            gRtPendingFree.push_back(std::move(pending));
        }
    }
    gRtSections.clear();
    gRtTlasDirty = true;
    gRtTlasActive = -1;
}

RtStats rtGetStats()
{
    std::lock_guard<std::mutex> lock(gRtSceneMutex);
    RtStats stats;
    std::unordered_set<long long> nodes;
    for (const auto& entry : gRtSections) {
        nodes.insert(entry.first.node);
        if (!entry.second->blasBuilt) {
            continue;
        }
        ++stats.builtSections;
        stats.triangles += entry.second->indexCount / 3;
    }
    stats.sections = (int)nodes.size();
    stats.tlasReady = gRtTlasActive >= 0;
    return stats;
}

// ---------------------------------------------------------------------------
// DispatchRays
// ---------------------------------------------------------------------------

bool rtDispatch(CommandContext* ctx, Dx12Object* depthView,
    Dx12Object* outTex, Dx12Object* uniformBuffer, long long uniformOffset,
    int width, int height, std::string& err)
{
    std::string e;
    if (!rtEnsurePipeline(e)) {
        err = e;
        return false;
    }
    if (!ctx || !ctx->commandList || !depthView || !outTex || !uniformBuffer) {
        err = "RT dispatch 参数不完整";
        return false;
    }
    if (gRtTlasActive < 0) {
        err = "RT: TLAS 尚未构建";
        return false;
    }
    if (!depthView->sourceTexture) {
        err = "RT: 深度视图没有底层纹理";
        return false;
    }

    DeviceContext& dev = deviceContextForJni();
    ComPtr<ID3D12GraphicsCommandList4> list4;
    if (FAILED(ctx->commandList->QueryInterface(IID_PPV_ARGS(&list4)))) {
        err = "RT: 命令列表没有 GraphicsCommandList4";
        return false;
    }

    // ---- 写描述符：t0 深度 / t1 TLAS / u0 输出 ----
    // 描述符按 TLAS 槽位分段：同一段要隔 kTlasSlotCount 帧才会被重写，
    // 避免覆盖在飞帧 DispatchRays 仍在读取的描述符。
    const UINT inc = dev.device->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gRtPipeline.heap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)inc * 3 * gRtTlasActive;

    D3D12_CPU_DESCRIPTOR_HANDLE hDepth = cpu;
    D3D12_CPU_DESCRIPTOR_HANDLE hTlas{ cpu.ptr + inc };
    D3D12_CPU_DESCRIPTOR_HANDLE hUav{ cpu.ptr + (SIZE_T)inc * 2 };

    dev.device->CopyDescriptorsSimple(1, hDepth, depthView->cpuHandle,
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    D3D12_SHADER_RESOURCE_VIEW_DESC tlasSrv{};
    tlasSrv.ViewDimension = D3D12_SRV_DIMENSION_RAYTRACING_ACCELERATION_STRUCTURE;
    tlasSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    tlasSrv.RaytracingAccelerationStructure.Location =
        gRtTlas[gRtTlasActive].tlas->GetGPUVirtualAddress();
    dev.device->CreateShaderResourceView(nullptr, &tlasSrv, hTlas);

    D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
    uav.Format = outTex->dxgiFormat;
    uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
    uav.Texture2D.MipSlice = 0;
    uav.Texture2D.PlaneSlice = 0;
    dev.device->CreateUnorderedAccessView(outTex->resource.Get(), nullptr, &uav, hUav);

    // ---- 资源状态 ----
    transitionTextureTo(ctx, depthView->sourceTexture,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTextureTo(ctx, outTex, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);

    // ---- 绑定 & dispatch ----
    ID3D12DescriptorHeap* heaps[] = { gRtPipeline.heap.Get() };
    list4->SetDescriptorHeaps(1, heaps);
    list4->SetComputeRootSignature(gRtPipeline.rootSig.Get());
    list4->SetComputeRootConstantBufferView(0,
        uniformBuffer->resource->GetGPUVirtualAddress() + (UINT64)uniformOffset);

    D3D12_GPU_DESCRIPTOR_HANDLE gpu = gRtPipeline.heap->GetGPUDescriptorHandleForHeapStart();
    gpu.ptr += (UINT64)inc * 3 * gRtTlasActive;
    D3D12_GPU_DESCRIPTOR_HANDLE gpuDepth{ gpu.ptr };
    D3D12_GPU_DESCRIPTOR_HANDLE gpuTlas{ gpu.ptr + inc };
    D3D12_GPU_DESCRIPTOR_HANDLE gpuUav{ gpu.ptr + (SIZE_T)inc * 2 };
    list4->SetComputeRootDescriptorTable(1, gpuDepth);
    list4->SetComputeRootDescriptorTable(2, gpuTlas);
    list4->SetComputeRootDescriptorTable(3, gpuUav);

    list4->SetPipelineState1(gRtPipeline.stateObject.Get());

    const UINT record = D3D12_SHADER_IDENTIFIER_SIZE_IN_BYTES;
    D3D12_DISPATCH_RAYS_DESC dispatch{};
    dispatch.RayGenerationShaderRecord.StartAddress = gRtPipeline.sbtAddr;
    dispatch.RayGenerationShaderRecord.SizeInBytes = record;
    dispatch.MissShaderTable.StartAddress = gRtPipeline.sbtAddr + record;
    dispatch.MissShaderTable.SizeInBytes = record;
    dispatch.MissShaderTable.StrideInBytes = record;
    dispatch.HitGroupTable.StartAddress = gRtPipeline.sbtAddr + record * 2;
    dispatch.HitGroupTable.SizeInBytes = record;
    dispatch.HitGroupTable.StrideInBytes = record;
    dispatch.Width = (UINT)std::max(width, 1);
    dispatch.Height = (UINT)std::max(height, 1);
    dispatch.Depth = 1;
    list4->DispatchRays(&dispatch);

    // 输出纹理随后会被普通 pass 采样。
    transitionTextureTo(ctx, outTex, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    return true;
}

void rtResetAll()
{
    std::lock_guard<std::mutex> lock(gRtSceneMutex);
    gRtSections.clear();
    gRtPendingFree.clear();
    for (int i = 0; i < kTlasSlotCount; ++i) {
        gRtInstanceBuffer[i].Reset();
        gRtInstanceCapacity[i] = 0;
    }
    for (int i = 0; i < kTlasSlotCount; ++i) {
        gRtTlas[i].tlas.Reset();
        gRtTlas[i].scratch.Reset();
        gRtTlas[i].tlasSize = 0;
    }
    gRtTlasIndex = 0;
    gRtTlasActive = -1;
    gRtTlasDirty = true;

    gRtPipeline = RtPipeline{};
}

}  // namespace dx12mc
