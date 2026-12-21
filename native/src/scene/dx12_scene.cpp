// Unified native D3D12 scene engine for DirectXmod (Phase 3A).
// Compiles cleanly under MSVC /W3 /utf-8 /MD C++17.

#include "dx12_scene_internal.h"

#include "dx12_device.h"

#include <cstdio>
#include <cstring>

namespace dx12mc::scene {

SceneState gScene;
std::mutex gSharedCoreMutex;

bool init(int maxVertices, int maxSections, int maxInstances, bool use20ByteVerts) {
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

    gScene.use20ByteVerts = use20ByteVerts;
    gScene.vertexStrideBytes = use20ByteVerts ? 20u : 16u;
    gScene.maxVertices = (maxVertices > 0) ? static_cast<uint32_t>(maxVertices) : kDefaultMaxVertices;
    gScene.maxSections = (maxSections > 0) ? static_cast<uint32_t>(maxSections) : kDefaultMaxSections;
    gScene.maxInstances = (maxInstances > 0) ? static_cast<uint32_t>(maxInstances) : kDefaultMaxInstances;
    gScene.vertexArenaBytes = static_cast<uint64_t>(gScene.maxVertices) * gScene.vertexStrideBytes;
    gScene.sectionBufferBytes = static_cast<uint64_t>(gScene.maxSections) * kSectionDescBytes;
    gScene.asyncCopyQueueActive = isCopyQueueEnabled();

    // 1. Dynamic 4-slot frame ring (32 MB, always persistently mapped D3D12_HEAP_TYPE_UPLOAD).
    // Non-ReBAR GPUs (e.g. RTX 5060 without ReBAR) do not support GPU_UPLOAD heaps.
    // WARNING: UPLOAD heap is write-combined on CPU — strictly write-once-read-once for
    // tiny uniforms, root constants, command stream, and small dirty-delta lists. NEVER read back!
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

    // 5. Global bindless descriptor heap + universal root signature + shared 1x1 white tex
    // (reuses shared core if already initialized lazily on the title screen).
    if (!ensureSharedCore()) {
        shutdown();
        return false;
    }

    // 6. Initialize bookkeeping
    {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        gScene.pendingSections.clear();
        gScene.pendingInlineCopies.clear();
        gScene.dirtySectionSlots.clear();
        gScene.extDirtySectionSlots.clear();
        gScene.extCopyScratch.clear();
        gScene.extMetaScratch.clear();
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
    dbgLogInfo("[dx12_scene] Initialized: dyn=UPLOAD(32MB) slab=64MB vram=%.1fMB stride=%u "
               "bindless=%u srvTable=%u copyQueue=%d",
               static_cast<double>(gScene.vertexArenaBytes) / (1024.0 * 1024.0),
               gScene.vertexStrideBytes,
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
    {
        std::lock_guard<std::mutex> coreLock(gSharedCoreMutex);
        gScene.bindlessHeap.Reset();
        gScene.rootSignature.Reset();
        gScene.whiteTexStaging.Reset();
        gScene.whiteTex.Reset();
        gScene.whiteTexUploaded.store(false, std::memory_order_relaxed);
        gScene.sharedCoreInitialized.store(false, std::memory_order_release);
    }

    {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        gScene.pendingSections.clear();
        gScene.pendingInlineCopies.clear();
        gScene.dirtySectionSlots.clear();
        gScene.extDirtySectionSlots.clear();
        gScene.extCopyScratch.clear();
        gScene.extMetaScratch.clear();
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

uint32_t getVertexStrideBytes() {
    return gScene.vertexStrideBytes;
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

ID3D12Resource* getVertexArena() {
    return gScene.initialized ? gScene.vertexArena.Get() : nullptr;
}

ID3D12Resource* getSectionBuffer() {
    return gScene.initialized ? gScene.sectionBuffer.Get() : nullptr;
}

ID3D12Resource* getSectionStaging() {
    return gScene.initialized ? gScene.sectionStaging.Get() : nullptr;
}

uint64_t getVertexArenaBytes() {
    return gScene.initialized ? gScene.vertexArenaBytes : 0;
}

uint32_t getMaxSections() {
    return gScene.initialized ? gScene.maxSections : 0;
}

ID3D12Resource* getStaticUploadSlab() {
    return gScene.initialized ? gScene.staticUploadSlab.Get() : nullptr;
}

int beginFrameSlot(int slotHint) {
    if (!gScene.initialized) return -1;
    const int slot = (slotHint >= 0)
        ? (slotHint % static_cast<int>(kSceneFrameSlots))
        : (gScene.currentFrameSlot.load(std::memory_order_relaxed) % static_cast<int>(kSceneFrameSlots));
    gScene.currentFrameSlot.store(slot, std::memory_order_relaxed);
    return slot;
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
