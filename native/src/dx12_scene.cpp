// Unified native D3D12 scene engine for DirectXmod (Phase 3A).
// Compiles cleanly under MSVC /W3 /utf-8 /MD C++17.

#include "dx12_scene.h"

#include "dx12_device.h"
#include "dx12_gpu_terrain.h"

#include <algorithm>
#include <atomic>
#include <cstring>
#include <deque>
#include <mutex>
#include <vector>

namespace dx12mc::scene {

namespace {

static constexpr uint32_t kDefaultMaxVertices = 8u * 1024u * 1024u;
static constexpr uint32_t kDefaultMaxSections = 16384u;
static constexpr uint32_t kDefaultMaxInstances = 65536u;
static constexpr uint32_t kVertexStrideBytes = 16u;
static constexpr uint32_t kMaxBatchedBarriers = 64u;
static constexpr uint32_t kSectionDescBytes = 176u;
static constexpr uint32_t kSectionDescFlagsOffset = 12u; // offsetof(GpuSectionDesc, flags)

static_assert(sizeof(gpu_terrain::GpuSectionDesc) == kSectionDescBytes,
              "GpuSectionDesc must remain 176 bytes");

struct PendingSectionEntry {
    uint64_t copyFence = 0;
    uint32_t sectionSlot = 0;
    uint8_t desc176[kSectionDescBytes] = {};
};

struct PendingInlineCopy {
    uint64_t syntheticFence = 0;
    uint64_t srcOffset = 0;
    uint64_t dstOffset = 0;
    uint64_t sizeBytes = 0;
};

struct SceneState {
    bool initialized = false;
    bool asyncCopyQueueActive = false;

    uint32_t maxVertices = 0;
    uint32_t maxSections = 0;
    uint32_t maxInstances = 0;
    uint64_t vertexArenaBytes = 0;
    uint64_t sectionBufferBytes = 0;

    // 4-slot dynamic frame ring (32 MB total: persistently mapped UPLOAD).
    // WARNING: Write-combined memory — strictly write-once-read-once for tiny uniforms,
    // root constants, command stream, and small dirty-delta lists. NEVER read back!
    ComPtr<ID3D12Resource> dynamicRing;
    uint8_t* dynamicRingPtr = nullptr;

    // 4-slot static upload slab (64 MB UPLOAD ring for async COPY streaming)
    ComPtr<ID3D12Resource> staticUploadSlab;
    uint8_t* staticUploadSlabPtr = nullptr;

    // Static terrain VRAM (STRICTLY D3D12_HEAP_TYPE_DEFAULT)
    ComPtr<ID3D12Resource> vertexArena;
    D3D12_RESOURCE_STATES vertexArenaState = D3D12_RESOURCE_STATE_COMMON;

    // GPU section descriptor table (UPLOAD staging mirror + DEFAULT GPU buffer)
    ComPtr<ID3D12Resource> sectionStaging;
    uint8_t* sectionStagingPtr = nullptr;
    ComPtr<ID3D12Resource> sectionBuffer;
    D3D12_RESOURCE_STATES sectionBufferState = D3D12_RESOURCE_STATE_COMMON;

    // 1 global bindless SHADER_VISIBLE CBV/SRV/UAV descriptor heap
    ComPtr<ID3D12DescriptorHeap> bindlessHeap;
    UINT bindlessInc = 0;
    D3D12_CPU_DESCRIPTOR_HANDLE bindlessCpuStart{};
    D3D12_GPU_DESCRIPTOR_HANDLE bindlessGpuStart{};

    // 1 universal root signature
    ComPtr<ID3D12RootSignature> rootSignature;
    uint32_t srvTableCount = kBindlessSrvCount;

    // Streaming synchronization state
    std::mutex pendingMutex;
    std::deque<PendingSectionEntry> pendingSections;
    std::vector<PendingInlineCopy> pendingInlineCopies;
    std::vector<uint32_t> dirtySectionSlots;
    std::vector<uint8_t> sectionValidFlags;

    std::atomic<uint32_t> pendingSectionCount{0};
    std::atomic<int32_t> validSectionCount{0};
    std::atomic<uint64_t> lastCopyFence{0};
    std::atomic<uint64_t> syntheticCopyFenceSeq{1};
    std::atomic<uint64_t> completedSyntheticCopyFence{0};

    // Frame slot cursor
    std::atomic<int> currentFrameSlot{0};

    // Reusable barrier batching vector for executeFrameGraph
    std::vector<D3D12_RESOURCE_BARRIER> barrierBatch;

    std::string lastError;
};

SceneState gScene;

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
                           HRESULT* outHr = nullptr) {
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
    const UINT srvCount = (resourceBindingTier >= 2) ? kBindlessSrvCount : 128u;
    gScene.srvTableCount = srvCount;

    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = srvCount;
    srvRange.BaseShaderRegister = 0;
    srvRange.RegisterSpace = 0;
    srvRange.OffsetInDescriptorsFromTableStart = 0;

    D3D12_DESCRIPTOR_RANGE uavRange{};
    uavRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
    uavRange.NumDescriptors = kUavTableCount;
    uavRange.BaseShaderRegister = 0;
    uavRange.RegisterSpace = 0;
    uavRange.OffsetInDescriptorsFromTableStart = 0;

    D3D12_ROOT_PARAMETER params[4]{};
    // Root 0: 8 x 32-bit root constants (b1, space0)
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[0].Constants.ShaderRegister = 1;
    params[0].Constants.RegisterSpace = 0;
    params[0].Constants.Num32BitValues = 8;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // Root 1: Shared frame CBV (b0, space0)
    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params[1].Descriptor.ShaderRegister = 0;
    params[1].Descriptor.RegisterSpace = 0;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // Root 2: Bindless SRV descriptor table (t0, space0)
    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[2].DescriptorTable.NumDescriptorRanges = 1;
    params[2].DescriptorTable.pDescriptorRanges = &srvRange;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // Root 3: UAV descriptor table (u0..u7, space0)
    params[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[3].DescriptorTable.NumDescriptorRanges = 1;
    params[3].DescriptorTable.pDescriptorRanges = &uavRange;
    params[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    D3D12_STATIC_SAMPLER_DESC samplers[3]{};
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

    // s1: linear clamp
    samplers[1] = samplers[0];
    samplers[1].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[1].ShaderRegister = 1;

    // s2: linear wrap
    samplers[2] = samplers[1];
    samplers[2].AddressU = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].AddressV = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].AddressW = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    samplers[2].ShaderRegister = 2;

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = 4;
    rsDesc.pParameters = params;
    rsDesc.NumStaticSamplers = 3;
    rsDesc.pStaticSamplers = samplers;
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

    ComPtr<ID3DBlob> sigBlob;
    ComPtr<ID3DBlob> errBlob;
    HRESULT hr = D3D12SerializeRootSignature(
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

void writeSectionDescToStagingLocked(uint32_t slot, const uint8_t* desc176, bool forceInvalid) {
    if (!gScene.sectionStagingPtr || slot >= gScene.maxSections) return;
    uint8_t* dst = gScene.sectionStagingPtr + static_cast<size_t>(slot) * kSectionDescBytes;
    std::memcpy(dst, desc176, kSectionDescBytes);
    uint32_t flags = 0;
    std::memcpy(&flags, dst + kSectionDescFlagsOffset, sizeof(flags));
    if (forceInvalid) {
        flags &= ~gpu_terrain::kSectionFlagValid;
    } else {
        flags |= gpu_terrain::kSectionFlagValid;
    }
    std::memcpy(dst + kSectionDescFlagsOffset, &flags, sizeof(flags));
    gScene.dirtySectionSlots.push_back(slot);
}

void flushBatchedBarriers(ID3D12GraphicsCommandList* list,
                          std::vector<D3D12_RESOURCE_BARRIER>& barriers) {
    if (!list || barriers.empty()) return;
    list->ResourceBarrier(static_cast<UINT>(barriers.size()), barriers.data());
    barriers.clear();
}

void queueTransition(ID3D12GraphicsCommandList* list,
                     std::vector<D3D12_RESOURCE_BARRIER>& barriers,
                     ID3D12Resource* res,
                     D3D12_RESOURCE_STATES& currentState,
                     D3D12_RESOURCE_STATES nextState) {
    if (!res || currentState == nextState) return;
    if (barriers.size() >= kMaxBatchedBarriers) {
        flushBatchedBarriers(list, barriers);
    }
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = currentState;
    b.Transition.StateAfter = nextState;
    barriers.push_back(b);
    currentState = nextState;
}

void flushPendingInlineCopiesLocked(ID3D12GraphicsCommandList* list) {
    if (gScene.pendingInlineCopies.empty()) return;
    if (!gScene.staticUploadSlab || !gScene.vertexArena) {
        gScene.pendingInlineCopies.clear();
        return;
    }

    queueTransition(list, gScene.barrierBatch,
                    gScene.vertexArena.Get(),
                    gScene.vertexArenaState,
                    D3D12_RESOURCE_STATE_COPY_DEST);
    flushBatchedBarriers(list, gScene.barrierBatch);

    uint64_t maxFence = gScene.completedSyntheticCopyFence.load(std::memory_order_relaxed);
    for (const auto& op : gScene.pendingInlineCopies) {
        list->CopyBufferRegion(gScene.vertexArena.Get(), op.dstOffset,
                               gScene.staticUploadSlab.Get(), op.srcOffset,
                               op.sizeBytes);
        if (op.syntheticFence > maxFence) {
            maxFence = op.syntheticFence;
        }
    }
    gScene.pendingInlineCopies.clear();

    queueTransition(list, gScene.barrierBatch,
                    gScene.vertexArena.Get(),
                    gScene.vertexArenaState,
                    D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    gScene.completedSyntheticCopyFence.store(maxFence, std::memory_order_release);
}

void flushDirtySectionCopiesLocked(ID3D12GraphicsCommandList* list) {
    if (gScene.dirtySectionSlots.empty() || !gScene.sectionStaging || !gScene.sectionBuffer) {
        return;
    }
    queueTransition(list, gScene.barrierBatch,
                    gScene.sectionBuffer.Get(),
                    gScene.sectionBufferState,
                    D3D12_RESOURCE_STATE_COPY_DEST);
    flushBatchedBarriers(list, gScene.barrierBatch);

    for (uint32_t slot : gScene.dirtySectionSlots) {
        if (slot >= gScene.maxSections) continue;
        const UINT64 off = static_cast<UINT64>(slot) * kSectionDescBytes;
        list->CopyBufferRegion(gScene.sectionBuffer.Get(), off,
                               gScene.sectionStaging.Get(), off,
                               kSectionDescBytes);
    }
    gScene.dirtySectionSlots.clear();

    queueTransition(list, gScene.barrierBatch,
                    gScene.sectionBuffer.Get(),
                    gScene.sectionBufferState,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
}

int pollCompletedStaticCopiesLocked() {
    if (!gScene.initialized) return 0;
    if (gScene.pendingSectionCount.load(std::memory_order_acquire) == 0) {
        return 0;
    }

    const uint64_t completed = gScene.asyncCopyQueueActive
        ? completedCopyFenceValue()
        : gScene.completedSyntheticCopyFence.load(std::memory_order_acquire);

    if (completed == UINT64_MAX) {
        return 0;
    }

    int activated = 0;
    auto it = gScene.pendingSections.begin();
    while (it != gScene.pendingSections.end()) {
        if (it->copyFence <= completed) {
            writeSectionDescToStagingLocked(it->sectionSlot, it->desc176, /*forceInvalid=*/false);
            if (it->sectionSlot < gScene.maxSections &&
                gScene.sectionValidFlags[it->sectionSlot] == 0) {
                gScene.sectionValidFlags[it->sectionSlot] = 1;
                gScene.validSectionCount.fetch_add(1, std::memory_order_relaxed);
            }
            ++activated;
            it = gScene.pendingSections.erase(it);
        } else {
            ++it;
        }
    }
    gScene.pendingSectionCount.store(
        static_cast<uint32_t>(gScene.pendingSections.size()), std::memory_order_release);
    return activated;
}

}  // namespace

bool init(int maxVertices, int maxSections, int maxInstances, bool preferGpuUpload) {
    if (gScene.initialized) {
        return true;
    }
    gScene.lastError.clear();

    std::string devErr;
    if (!ensureDevice(devErr)) {
        setError("ensureDevice failed: " + devErr);
        return false;
    }

    DeviceContext& dc = deviceContextForJni();
    ID3D12Device* dev = dc.device.Get();
    if (!dev) {
        setError("DeviceContext.device is null");
        return false;
    }

    gScene.maxVertices = (maxVertices > 0) ? static_cast<uint32_t>(maxVertices) : kDefaultMaxVertices;
    gScene.maxSections = (maxSections > 0) ? static_cast<uint32_t>(maxSections) : kDefaultMaxSections;
    gScene.maxInstances = (maxInstances > 0) ? static_cast<uint32_t>(maxInstances) : kDefaultMaxInstances;
    gScene.vertexArenaBytes = static_cast<uint64_t>(gScene.maxVertices) * kVertexStrideBytes;
    gScene.sectionBufferBytes = static_cast<uint64_t>(gScene.maxSections) * kSectionDescBytes;
    gScene.asyncCopyQueueActive = isCopyQueueEnabled();

    // 1. Dynamic 4-slot frame ring (32 MB, always persistently mapped D3D12_HEAP_TYPE_UPLOAD).
    // Non-ReBAR GPUs (e.g. RTX 5060 without ReBAR) do not support GPU_UPLOAD heaps.
    // WARNING: UPLOAD heap is write-combined on CPU — strictly write-once-read-once for
    // tiny uniforms, root constants, command stream, and small dirty-delta lists. NEVER read back!
    (void)preferGpuUpload;
    HRESULT hr = S_OK;
    if (!createCommittedBuffer(dev, D3D12_HEAP_TYPE_UPLOAD, kSceneFrameRingTotalBytes,
                               D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
                               gScene.dynamicRing, &hr)) {
        char buf[128];
        std::snprintf(buf, sizeof(buf),
                      "Failed to allocate dynamic frame ring (%u MB): hr=0x%08lX",
                      kSceneFrameRingTotalBytes / (1024u * 1024u),
                      static_cast<unsigned long>(hr));
        setError(buf);
        shutdown();
        return false;
    }

    D3D12_RANGE noRead{0, 0};
    void* mappedDyn = nullptr;
    hr = gScene.dynamicRing->Map(0, &noRead, &mappedDyn);
    if (FAILED(hr) || !mappedDyn) {
        char buf[128];
        std::snprintf(buf, sizeof(buf), "Map(dynamicRing) failed: hr=0x%08lX",
                      static_cast<unsigned long>(hr));
        setError(buf);
        shutdown();
        return false;
    }
    gScene.dynamicRingPtr = static_cast<uint8_t*>(mappedDyn);

    // 2. Static upload slab (64 MB mapped UPLOAD ring for async COPY queue streaming)
    if (!createCommittedBuffer(dev, D3D12_HEAP_TYPE_UPLOAD, kSceneStaticSlabTotalBytes,
                               D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
                               gScene.staticUploadSlab, &hr)) {
        char buf[128];
        std::snprintf(buf, sizeof(buf),
                      "Failed to allocate staticUploadSlab (%u MB): hr=0x%08lX",
                      kSceneStaticSlabTotalBytes / (1024u * 1024u),
                      static_cast<unsigned long>(hr));
        setError(buf);
        shutdown();
        return false;
    }
    void* mappedSlab = nullptr;
    hr = gScene.staticUploadSlab->Map(0, &noRead, &mappedSlab);
    if (FAILED(hr) || !mappedSlab) {
        char buf[128];
        std::snprintf(buf, sizeof(buf), "Map(staticUploadSlab) failed: hr=0x%08lX",
                      static_cast<unsigned long>(hr));
        setError(buf);
        shutdown();
        return false;
    }
    gScene.staticUploadSlabPtr = static_cast<uint8_t*>(mappedSlab);

    // 3. Static terrain vertexArena (STRICTLY D3D12_HEAP_TYPE_DEFAULT VRAM)
    if (!createCommittedBuffer(dev, D3D12_HEAP_TYPE_DEFAULT, gScene.vertexArenaBytes,
                               D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_FLAG_NONE,
                               gScene.vertexArena, &hr)) {
        char buf[128];
        std::snprintf(buf, sizeof(buf),
                      "Failed to allocate DEFAULT vertexArena (%llu MB): hr=0x%08lX",
                      static_cast<unsigned long long>(gScene.vertexArenaBytes / (1024ULL * 1024ULL)),
                      static_cast<unsigned long>(hr));
        setError(buf);
        shutdown();
        return false;
    }
    gScene.vertexArenaState = D3D12_RESOURCE_STATE_COMMON;

    // 4. GPU section descriptor buffer (UPLOAD staging + DEFAULT GPU buffer)
    if (!createCommittedBuffer(dev, D3D12_HEAP_TYPE_UPLOAD, gScene.sectionBufferBytes,
                               D3D12_RESOURCE_STATE_GENERIC_READ, D3D12_RESOURCE_FLAG_NONE,
                               gScene.sectionStaging, &hr) ||
        !createCommittedBuffer(dev, D3D12_HEAP_TYPE_DEFAULT, gScene.sectionBufferBytes,
                               D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_FLAG_NONE,
                               gScene.sectionBuffer, &hr)) {
        char buf[128];
        std::snprintf(buf, sizeof(buf),
                      "Failed to allocate section buffers: hr=0x%08lX",
                      static_cast<unsigned long>(hr));
        setError(buf);
        shutdown();
        return false;
    }
    void* mappedSec = nullptr;
    hr = gScene.sectionStaging->Map(0, &noRead, &mappedSec);
    if (FAILED(hr) || !mappedSec) {
        char buf[128];
        std::snprintf(buf, sizeof(buf), "Map(sectionStaging) failed: hr=0x%08lX",
                      static_cast<unsigned long>(hr));
        setError(buf);
        shutdown();
        return false;
    }
    gScene.sectionStagingPtr = static_cast<uint8_t*>(mappedSec);
    std::memset(gScene.sectionStagingPtr, 0, static_cast<size_t>(gScene.sectionBufferBytes));
    gScene.sectionBufferState = D3D12_RESOURCE_STATE_COMMON;

    // 5. Global bindless descriptor heap + universal root signature
    if (!createGlobalBindlessHeap(dev) ||
        !createUniversalRootSignature(dev, dc.resourceBindingTier)) {
        shutdown();
        return false;
    }

    // 6. Initialize bookkeeping
    {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        gScene.pendingSections.clear();
        gScene.pendingInlineCopies.clear();
        gScene.dirtySectionSlots.clear();
        gScene.sectionValidFlags.assign(gScene.maxSections, 0);
    }
    gScene.pendingSectionCount.store(0, std::memory_order_relaxed);
    gScene.validSectionCount.store(0, std::memory_order_relaxed);
    gScene.lastCopyFence.store(0, std::memory_order_relaxed);
    gScene.syntheticCopyFenceSeq.store(1, std::memory_order_relaxed);
    gScene.completedSyntheticCopyFence.store(0, std::memory_order_relaxed);
    gScene.currentFrameSlot.store(0, std::memory_order_relaxed);
    gScene.barrierBatch.reserve(kMaxBatchedBarriers);

    gScene.initialized = true;
    dbgLogInfo("[dx12_scene] Initialized: dyn=UPLOAD(32MB) slab=64MB vram=%.1fMB "
               "bindless=%u srvTable=%u copyQueue=%d",
               static_cast<double>(gScene.vertexArenaBytes) / (1024.0 * 1024.0),
               kBindlessHeapCapacity, gScene.srvTableCount,
               gScene.asyncCopyQueueActive ? 1 : 0);
    return true;
}

void shutdown() {
    if (gScene.dynamicRing && gScene.dynamicRingPtr) {
        D3D12_RANGE empty{0, 0};
        gScene.dynamicRing->Unmap(0, &empty);
    }
    if (gScene.staticUploadSlab && gScene.staticUploadSlabPtr) {
        D3D12_RANGE empty{0, 0};
        gScene.staticUploadSlab->Unmap(0, &empty);
    }
    if (gScene.sectionStaging && gScene.sectionStagingPtr) {
        D3D12_RANGE empty{0, 0};
        gScene.sectionStaging->Unmap(0, &empty);
    }

    gScene.dynamicRingPtr = nullptr;
    gScene.staticUploadSlabPtr = nullptr;
    gScene.sectionStagingPtr = nullptr;

    gScene.dynamicRing.Reset();
    gScene.staticUploadSlab.Reset();
    gScene.vertexArena.Reset();
    gScene.sectionStaging.Reset();
    gScene.sectionBuffer.Reset();
    gScene.bindlessHeap.Reset();
    gScene.rootSignature.Reset();

    {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        gScene.pendingSections.clear();
        gScene.pendingInlineCopies.clear();
        gScene.dirtySectionSlots.clear();
        gScene.sectionValidFlags.clear();
    }
    gScene.barrierBatch.clear();

    gScene.pendingSectionCount.store(0, std::memory_order_relaxed);
    gScene.validSectionCount.store(0, std::memory_order_relaxed);
    gScene.lastCopyFence.store(0, std::memory_order_relaxed);
    gScene.asyncCopyQueueActive = false;
    gScene.initialized = false;
}

bool isReady() {
    return gScene.initialized;
}

bool isGpuUploadHeap() {
    return false;
}

bool isAsyncCopyQueueActive() {
    return gScene.asyncCopyQueueActive;
}

void* getDynamicRingPtr() {
    return gScene.dynamicRingPtr;
}

void* getStaticUploadSlabPtr() {
    return gScene.staticUploadSlabPtr;
}

uint32_t getDynamicSlotBytes() {
    return kSceneFrameRingSlotBytes;
}

uint32_t getStaticSlabSlotBytes() {
    return kSceneStaticSlabSlotBytes;
}

int beginFrameSlot(int slotHint) {
    if (!gScene.initialized) return -1;
    const int slot = (slotHint >= 0)
        ? (slotHint % static_cast<int>(kSceneFrameSlots))
        : (gScene.currentFrameSlot.load(std::memory_order_relaxed) % static_cast<int>(kSceneFrameSlots));
    gScene.currentFrameSlot.store(slot, std::memory_order_relaxed);
    return slot;
}

uint64_t submitStaticTerrainCopies(int slabSlot,
                                   int sectionOpCount, const SceneSectionOp* sectionOps,
                                   int copyOpCount, const SceneCopyOp* copyOps) {
    if (!gScene.initialized) return 0;
    if (slabSlot < 0 || slabSlot >= static_cast<int>(kSceneFrameSlots)) {
        setError("submitStaticTerrainCopies: invalid slabSlot");
        return 0;
    }

    const uint64_t slabBase = static_cast<uint64_t>(slabSlot) * kSceneStaticSlabSlotBytes;
    uint64_t copyFence = 0;
    const bool useCopyQueue = isCopyQueueEnabled();
    gScene.asyncCopyQueueActive = useCopyQueue;

    if (copyOpCount > 0 && copyOps) {
        if (useCopyQueue) {
            std::vector<CopyBufferRegionOp> batch;
            batch.reserve(static_cast<size_t>(copyOpCount));
            for (int i = 0; i < copyOpCount; ++i) {
                const SceneCopyOp& op = copyOps[i];
                if (op.sizeBytes == 0) continue;
                if (op.srcOffset + op.sizeBytes > kSceneStaticSlabSlotBytes ||
                    op.dstOffset + op.sizeBytes > gScene.vertexArenaBytes) {
                    continue;
                }
                CopyBufferRegionOp c{};
                c.src = gScene.staticUploadSlab.Get();
                c.srcOffset = slabBase + op.srcOffset;
                c.dst = gScene.vertexArena.Get();
                c.dstOffset = op.dstOffset;
                c.size = op.sizeBytes;
                batch.push_back(c);
            }
            if (!batch.empty()) {
                copyFence = submitCopyQueueBatch(batch.data(), batch.size());
                if (copyFence > 0) {
                    gScene.lastCopyFence.store(copyFence, std::memory_order_release);
                }
            }
        } else {
            // Safe fallback: queue inline copies to execute during next executeFrameGraph prologue.
            copyFence = gScene.syntheticCopyFenceSeq.fetch_add(1, std::memory_order_relaxed);
            std::lock_guard<std::mutex> lock(gScene.pendingMutex);
            for (int i = 0; i < copyOpCount; ++i) {
                const SceneCopyOp& op = copyOps[i];
                if (op.sizeBytes == 0) continue;
                if (op.srcOffset + op.sizeBytes > kSceneStaticSlabSlotBytes ||
                    op.dstOffset + op.sizeBytes > gScene.vertexArenaBytes) {
                    continue;
                }
                PendingInlineCopy p{};
                p.syntheticFence = copyFence;
                p.srcOffset = slabBase + op.srcOffset;
                p.dstOffset = op.dstOffset;
                p.sizeBytes = op.sizeBytes;
                gScene.pendingInlineCopies.push_back(p);
            }
            gScene.lastCopyFence.store(copyFence, std::memory_order_release);
        }
    }

    if (sectionOpCount > 0 && sectionOps) {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        for (int i = 0; i < sectionOpCount; ++i) {
            const SceneSectionOp& s = sectionOps[i];
            if (s.sectionSlot >= gScene.maxSections) continue;

            // Force kSectionFlagValid OFF until the copy fence signals (zero holes!).
            writeSectionDescToStagingLocked(s.sectionSlot, s.desc176, /*forceInvalid=*/true);

            // Track valid count transition if section was previously valid.
            if (gScene.sectionValidFlags[s.sectionSlot] != 0) {
                gScene.sectionValidFlags[s.sectionSlot] = 0;
                gScene.validSectionCount.fetch_sub(1, std::memory_order_relaxed);
            }

            if (copyFence == 0) {
                // No copy required for this section op — activate immediately.
                writeSectionDescToStagingLocked(s.sectionSlot, s.desc176, /*forceInvalid=*/false);
                if (gScene.sectionValidFlags[s.sectionSlot] == 0) {
                    gScene.sectionValidFlags[s.sectionSlot] = 1;
                    gScene.validSectionCount.fetch_add(1, std::memory_order_relaxed);
                }
            } else {
                PendingSectionEntry entry{};
                entry.copyFence = copyFence;
                entry.sectionSlot = s.sectionSlot;
                std::memcpy(entry.desc176, s.desc176, kSectionDescBytes);
                gScene.pendingSections.push_back(entry);
            }
        }
        gScene.pendingSectionCount.store(
            static_cast<uint32_t>(gScene.pendingSections.size()), std::memory_order_release);
    }

    return copyFence;
}

int pollCompletedStaticCopies() {
    if (!gScene.initialized) return 0;
    // Lock-free fast path when nothing is waiting on a copy fence.
    if (gScene.pendingSectionCount.load(std::memory_order_acquire) == 0) {
        return 0;
    }

    std::lock_guard<std::mutex> lock(gScene.pendingMutex);
    return pollCompletedStaticCopiesLocked();
}

bool executeFrameGraph(CommandContext* ctx,
                       int frameSlot,
                       uint64_t cmdOffset,
                       uint64_t cmdCount,
                       Dx12Object* colorTarget,
                       Dx12Object* depthTarget,
                       int width,
                       int height) {
    if (!gScene.initialized) {
        setError("executeFrameGraph: scene engine not initialized");
        return false;
    }
    if (!ctx || !ctx->commandList || !ctx->listOpen) {
        setError("executeFrameGraph: invalid or closed CommandContext");
        return false;
    }
    if (frameSlot < 0 || frameSlot >= static_cast<int>(kSceneFrameSlots)) {
        setError("executeFrameGraph: frameSlot out of range");
        return false;
    }

    const uint64_t cmdBytes = cmdCount * sizeof(SceneCmd);
    if (cmdCount > 0 &&
        (cmdOffset > kSceneFrameRingSlotBytes ||
         cmdBytes > kSceneFrameRingSlotBytes - cmdOffset)) {
        setError("executeFrameGraph: command stream out of dynamicRing slot bounds");
        return false;
    }

    ID3D12GraphicsCommandList* list = ctx->commandList;
    gScene.barrierBatch.clear();

    // Flush any queued inline copies (when COPY queue is disabled) & dirty section updates.
    {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        flushPendingInlineCopiesLocked(list);
        pollCompletedStaticCopiesLocked();
        flushDirtySectionCopiesLocked(list);
    }
    flushBatchedBarriers(list, gScene.barrierBatch);

    // Bind the single global bindless descriptor heap + universal root signature ONCE.
    ID3D12DescriptorHeap* heaps[] = { gScene.bindlessHeap.Get() };
    list->SetDescriptorHeaps(1, heaps);
    list->SetGraphicsRootSignature(gScene.rootSignature.Get());
    list->SetComputeRootSignature(gScene.rootSignature.Get());
    ctx->drawHeapBound = false; // We switched away from gCtx.drawHeap.

    const uint8_t* slotPtr = gScene.dynamicRingPtr
        + static_cast<size_t>(frameSlot) * kSceneFrameRingSlotBytes;
    const SceneCmd* cmds = (cmdCount > 0)
        ? reinterpret_cast<const SceneCmd*>(slotPtr + cmdOffset)
        : nullptr;

    bool passOpen = (ctx->inRenderPass != 0);
    std::string passErr;

    auto ensurePassOpen = [&]() -> bool {
        if (passOpen) return true;
        if (!colorTarget && !depthTarget) return true; // headless/test mode
        if (width <= 0 || height <= 0) return true;
        Dx12Object* colors[1] = { colorTarget };
        int clearFlags[1] = { 0 };
        float clearColors[4] = { 0.0f, 0.0f, 0.0f, 1.0f };
        int colorCount = colorTarget ? 1 : 0;
        if (!beginRenderPass(ctx, colors, colorCount, nullptr, clearFlags, clearColors,
                             depthTarget, 0, 0, 0.0, 0, 0, width, height, passErr)) {
            setError("beginRenderPass failed: " + passErr);
            return false;
        }
        passOpen = true;
        return true;
    };

    auto ensurePassClosed = [&]() {
        if (!passOpen) return;
        flushBatchedBarriers(list, gScene.barrierBatch);
        endRenderPass(ctx, passErr);
        passOpen = false;
    };

    for (uint64_t i = 0; i < cmdCount; ++i) {
        const SceneCmd& cmd = cmds[i];
        switch (cmd.opcode) {
        case kCmdClear: {
            ensurePassClosed();
            if (colorTarget) {
                float r = 0.0f, g = 0.0f, b = 0.0f, a = 1.0f;
                std::memcpy(&r, &cmd.arg0, sizeof(float));
                std::memcpy(&g, &cmd.arg1, sizeof(float));
                std::memcpy(&b, &cmd.arg2, sizeof(float));
                std::memcpy(&a, &cmd.arg3, sizeof(float));
                clearColorTexture(ctx, colorTarget, r, g, b, a, passErr);
            }
            if (depthTarget && (cmd.flags & 1u) != 0) {
                clearDepthTexture(ctx, depthTarget, 0.0, passErr);
            }
            break;
        }
        case kCmdTerrainOpaque:
        case kCmdTerrainTranslucent:
        case kCmdInstancesSolid:
        case kCmdInstancesTranslucent:
        case kCmdUiQuadBatch: {
            if (!ensurePassOpen()) return false;
            // Phase 3A shell: shaders/PSOs attach in Phase 3B/4.
            // Root constants remain updated so downstream passes see exact draw arguments.
            uint32_t rc[8] = {
                cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
                cmd.arg2, cmd.arg3,
                static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
                static_cast<uint32_t>(cmd.payloadOffset >> 32)
            };
            list->SetGraphicsRoot32BitConstants(0, 8, rc, 0);
            break;
        }
        case kCmdParticlesCompute:
        case kCmdAnimTexCompute: {
            ensurePassClosed();
            uint32_t rc[8] = {
                cmd.opcode, cmd.flags, cmd.arg0, cmd.arg1,
                cmd.arg2, cmd.arg3,
                static_cast<uint32_t>(cmd.payloadOffset & 0xFFFFFFFFULL),
                static_cast<uint32_t>(cmd.payloadOffset >> 32)
            };
            list->SetComputeRoot32BitConstants(0, 8, rc, 0);
            break;
        }
        case kCmdBarrierFlush: {
            flushBatchedBarriers(list, gScene.barrierBatch);
            break;
        }
        default:
            // Unknown opcode: ignore gracefully to preserve forward compatibility.
            break;
        }
    }

    flushBatchedBarriers(list, gScene.barrierBatch);
    invalidateCommandStateCaches(ctx);
    return true;
}

uint64_t getLastCopyFence() {
    return gScene.lastCopyFence.load(std::memory_order_acquire);
}

uint64_t getCompletedCopyFence() {
    if (!gScene.initialized) return 0;
    return gScene.asyncCopyQueueActive
        ? completedCopyFenceValue()
        : gScene.completedSyntheticCopyFence.load(std::memory_order_acquire);
}

int getValidSectionCount() {
    return gScene.validSectionCount.load(std::memory_order_relaxed);
}

int getPendingCopySectionCount() {
    return static_cast<int>(gScene.pendingSectionCount.load(std::memory_order_acquire));
}

const std::string& getLastError() {
    return gScene.lastError;
}

}  // namespace dx12mc::scene
