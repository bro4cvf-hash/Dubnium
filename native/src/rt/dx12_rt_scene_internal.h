// Internal state and helpers shared across dx12_rt_scene*.cpp translation units.
#pragma once

#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "dx12_rt_scene.h"

namespace dx12mc {

// 原版地形 BLOCK 顶点：stride 40，position 为 RGB32_FLOAT @ offset 0。
constexpr int kRtVertexStride = 40;
// 每帧最多新建多少个 BLAS：初次进入世界时 section 数量很大，分帧构建避免
// 长时间占用 scene 锁阻塞区块 worker 线程。
constexpr int kBlasBuildsPerFrame = 24;
// 延迟释放帧数：必须覆盖「TLAS 槽位复用的最短间隔 + 引擎最大在飞帧数」。
// BLAS/vb/ib 在 TLAS 重建后仍可能被在飞帧的 DispatchRays 遍历到。
constexpr int kGeomFreeDelayFrames = 8;
// TLAS 槽位轮换：槽位数必须大于引擎最大在飞帧数（交换链 3 缓冲，约 2-3 帧），
// 否则重建会覆盖 GPU 仍在读取的 TLAS。原为 2 槽，重建频繁时必踩在飞帧。
constexpr int kTlasSlotCount = 4;

struct RtSection {
    long long key = 0;
    int layer = 0;
    int cx = 0, cy = 0, cz = 0;
    int vertexCount = 0;
    int vertexStride = kRtVertexStride;
    int indexCount = 0;
    bool index32 = false;

    ComPtr<ID3D12Resource> vb;  // UPLOAD
    ComPtr<ID3D12Resource> ib;  // UPLOAD
    ComPtr<ID3D12Resource> blas;
    bool blasBuilt = false;
};

// section 的每一渲染层是独立网格，所以场景键 = (SectionPos, layer)。
struct RtKey {
    long long node = 0;
    int layer = 0;
    bool operator==(const RtKey& o) const { return node == o.node && layer == o.layer; }
};

struct RtKeyHash {
    size_t operator()(const RtKey& k) const
    {
        return std::hash<long long>()(k.node) * 31u + (size_t)(unsigned)k.layer;
    }
};

// 等待释放的几何缓冲 / BLAS（TLAS 与非 PixelShader 阶段的 GPU 可能仍在引用）。
struct RtPendingFree {
    ComPtr<ID3D12Resource> vb;
    ComPtr<ID3D12Resource> ib;
    ComPtr<ID3D12Resource> blas;
    ComPtr<ID3D12Resource> scratch;
    ComPtr<ID3D12Resource> instance;   // 实例缓冲扩容时替换下来的旧缓冲
    int framesLeft = 0;
};

// ---- TLAS ----
struct RtTlasSlot {
    ComPtr<ID3D12Resource> tlas;
    ComPtr<ID3D12Resource> scratch;
    UINT64 tlasSize = 0;
};

// ---- 光追管线 ----
struct RtPipeline {
    bool ready = false;
    bool failed = false;
    std::string failReason;

    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12StateObject> stateObject;
    ComPtr<ID3D12StateObjectProperties> props;
    ComPtr<ID3D12DescriptorHeap> heap;   // 3 槽：t0 深度 / t1 TLAS / u0 输出
    ComPtr<ID3D12Resource> sbt;          // 3 条记录，UPLOAD
    D3D12_GPU_VIRTUAL_ADDRESS sbtAddr = 0;
};

extern std::mutex gRtSceneMutex;
extern std::unordered_map<RtKey, std::unique_ptr<RtSection>, RtKeyHash> gRtSections;
extern std::vector<RtPendingFree> gRtPendingFree;
extern bool gRtTlasDirty;
extern int gRtStatsFrame;

extern RtTlasSlot gRtTlas[kTlasSlotCount];
extern int gRtTlasIndex;
extern int gRtTlasActive;

extern ComPtr<ID3D12Resource> gRtInstanceBuffer[kTlasSlotCount];
extern UINT gRtInstanceCapacity[kTlasSlotCount];

extern RtPipeline gRtPipeline;

bool rtSceneAvailable(DeviceContext*& dev);
std::string rtSceneHrText(HRESULT hr);
bool rtCreateBuffer(ID3D12Device* device, UINT64 size, D3D12_HEAP_TYPE heap,
    D3D12_RESOURCE_STATES state, D3D12_RESOURCE_FLAGS flags,
    ID3D12Resource** out, std::string& err, const char* what);
bool rtInitPipeline(std::string& err);
bool rtBuildOneBlas(ID3D12GraphicsCommandList4* list, RtSection& section, std::string& err);
bool rtRebuildTlas(ID3D12GraphicsCommandList4* list4, std::string& err);

}  // namespace dx12mc
