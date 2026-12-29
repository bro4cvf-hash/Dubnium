// Lifecycle, palette sync, staging ring, and shared helpers for dx12_gpu_block_entities.

#include "dx12_gpu_be_internal.h"

#include "dx12_device.h"
#include "dx12_gpu_entities.h"
#include "dx12_pso_cache.h"

#include <d3dcompiler.h>

#include <cmath>
#include <cstdio>
#include <cstring>

namespace dx12mc::gpu_be {

State gState;

void setErr(const std::string& msg) { gState.lastError = msg; dbgLog("[gpu_be] %s", msg.c_str()); }
uint64_t alignUp(uint64_t v, uint64_t a) { return (v + (a - 1)) & ~(a - 1); }

void normalizeVec3(float v[3]) {
    float lenSq = v[0] * v[0] + v[1] * v[1] + v[2] * v[2];
    if (lenSq > 1e-8f) { float inv = 1.0f / std::sqrt(lenSq); v[0] *= inv; v[1] *= inv; v[2] *= inv; }
    else { v[0] = 0.0f; v[1] = 1.0f; v[2] = 0.0f; }
}

ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = sizeBytes;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = flags;
    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            initState, nullptr, IID_PPV_ARGS(&res)))) {
        setErr(std::string("CreateCommittedResource failed: ") + name);
        return nullptr;
    }
    return res;
}

ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label, const D3D_SHADER_MACRO* defines) {
    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    UINT flags = D3DCOMPILE_OPTIMIZATION_LEVEL3;
    HRESULT hr = psocache::compileShaderCached(src, std::strlen(src), label, defines, nullptr,
        entry, target, flags, 0, &blob, &errBlob);
    if (FAILED(hr)) {
        std::string msg = std::string("D3DCompile failed (") + label + "): ";
        if (errBlob && errBlob->GetBufferPointer()) {
            msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        setErr(msg);
        return nullptr;
    }
    return blob;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT slot, UINT offset) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
    const UINT idx = scene::kBindlessBlockEntitiesBase + (slot % kFrameSlots) * kDescStridePerSlot + offset;
    h.ptr += static_cast<SIZE_T>(idx) * scene::getSrvDescSize();
    return h;
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT slot, UINT offset) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
    const UINT idx = scene::kBindlessBlockEntitiesBase + (slot % kFrameSlots) * kDescStridePerSlot + offset;
    h.ptr += static_cast<UINT64>(idx) * scene::getSrvDescSize();
    return h;
}

void syncCommandListGeneration(CommandContext* ctx) {
    if (!ctx) return;
    if (gState.lastCmdCtx != ctx ||
        gState.lastCmdFence != ctx->fenceValue ||
        gState.lastCmdSlot != ctx->currentListSlot) {
        gState.lastCmdCtx = ctx;
        gState.lastCmdFence = ctx->fenceValue;
        gState.lastCmdSlot = ctx->currentListSlot;
        gState.instanceState = D3D12_RESOURCE_STATE_COMMON;
        gState.basisState = D3D12_RESOURCE_STATE_COMMON;
        gState.meshState = D3D12_RESOURCE_STATE_COMMON;
        gState.spriteState = D3D12_RESOURCE_STATE_COMMON;
        gState.sectionState = D3D12_RESOURCE_STATE_COMMON;
        gState.indirectArgsState = D3D12_RESOURCE_STATE_COMMON;
        gState.countsState = D3D12_RESOURCE_STATE_COMMON;

        UINT slot = ctx->currentListSlot % kFrameSlots;
        gState.frameUniformCursor[slot] = 0;
        gState.activeFrameCbvSlot[slot] = 0;
    }
}

void markSlotUsed(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (slot < kFrameSlots) {
        gState.slotPendingFence[slot] = dc.queueFenceValue + 1;
    }
}

void queueBarrier(D3D12_RESOURCE_BARRIER* arr, UINT& count, ID3D12Resource* res,
    D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
    if (!res || cur == dst) return;
    D3D12_RESOURCE_BARRIER& b = arr[count++];
    b = {};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = cur;
    b.Transition.StateAfter = dst;
    cur = dst;
}

void recycleStagingSlotIfDoneLocked(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence || slot >= kFrameSlots) return;
    if (dc.queueFence->GetCompletedValue() < gState.slotPendingFence[slot]) return;
    ID3D12Resource* ringRes = gState.stagingRing[slot].Get();
    for (const auto& c : gState.pendingCopies) {
        if (c.src == ringRes) return;
        for (const auto& ob : gState.overflow[slot]) {
            if (c.src == ob.res.Get()) return;
        }
    }
    gState.stagingCursor[slot] = 0;
    for (auto& ob : gState.overflow[slot]) {
        if (ob.res && ob.mapped && ob.size > 0 &&
            gState.overflowPoolBytes + ob.size <= kOverflowPoolMaxBytes) {
            gState.overflowPoolBytes += ob.size;
            gState.overflowPool.push_back(std::move(ob));
        } else if (ob.res && ob.mapped) {
            ob.res->Unmap(0, nullptr);
        }
    }
    gState.overflow[slot].clear();
}

bool ensureStagingSlotAllocatedLocked(UINT slot) {
    if (slot >= kFrameSlots) return false;
    if (gState.stagingRing[slot] && gState.stagingPtr[slot]) return true;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    gState.stagingRing[slot] = createBufferRes(dc.device.Get(), D3D12_HEAP_TYPE_UPLOAD,
        kStagingSlotBytes, D3D12_RESOURCE_FLAG_NONE,
        D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_be_staging");
    if (!gState.stagingRing[slot]) return false;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(gState.stagingRing[slot]->Map(0, &noRead,
            reinterpret_cast<void**>(&gState.stagingPtr[slot]))) || !gState.stagingPtr[slot]) {
        gState.stagingRing[slot].Reset();
        gState.stagingPtr[slot] = nullptr;
        return false;
    }
    gState.stagingCursor[slot] = 0;
    return true;
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset) {
    if (!data || size == 0) return false;
    UINT slot = gState.activeUploadSlot % kFrameSlots;
    if (size <= kStagingSlotBytes && !gState.stagingPtr[slot]) {
        ensureStagingSlotAllocatedLocked(slot);
    }
    uint64_t cur = alignUp(gState.stagingCursor[slot], align);
    if (cur + size <= kStagingSlotBytes && gState.stagingPtr[slot]) {
        std::memcpy(gState.stagingPtr[slot] + cur, data, size);
        gState.stagingCursor[slot] = cur + size;
        outRes = gState.stagingRing[slot].Get();
        outOffset = cur;
        return true;
    }
    uint64_t allocSize = alignUp(static_cast<uint64_t>(size), 65536);
    for (size_t i = 0; i < gState.overflowPool.size(); ++i) {
        if (gState.overflowPool[i].size >= allocSize && gState.overflowPool[i].mapped) {
            OverflowBuf reused = std::move(gState.overflowPool[i]);
            gState.overflowPool[i] = std::move(gState.overflowPool.back());
            gState.overflowPool.pop_back();
            gState.overflowPoolBytes -= reused.size;
            std::memcpy(reused.mapped, data, size);
            outRes = reused.res.Get();
            outOffset = 0;
            gState.overflow[slot].push_back(std::move(reused));
            return true;
        }
    }
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    ComPtr<ID3D12Resource> ov = createBufferRes(dc.device.Get(), D3D12_HEAP_TYPE_UPLOAD,
        allocSize, D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_be_ov");
    if (!ov) return false;
    void* mapped = nullptr;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(ov->Map(0, &noRead, &mapped)) || !mapped) return false;
    std::memcpy(mapped, data, size);
    outRes = ov.Get();
    outOffset = 0;
    gState.overflow[slot].push_back({ std::move(ov), allocSize, mapped });
    return true;
}

bool init(int maxInstances) {
    TimedLockGuard lock(gState.mutex, kMtxBlockEntities);
    if (gState.ready) return true;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) { setErr("Device not initialized"); return false; }
    if (!scene::ensureSharedCore()) { setErr("scene::ensureSharedCore failed"); return false; }

    ID3D12Device* dev = dc.device.Get();
    gState.maxInstances = (maxInstances > 0) ? maxInstances : kDefaultMaxInstances;
    gState.maxDrawRanges = kMaxDrawRanges;
    gState.tier1Mode = gpu_entities::getSharedArenaInfo().tier1Mode;

    gState.instanceBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(gState.maxInstances) * sizeof(GpuBeInstance),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_be_instances");
    gState.basisBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(kMaxBases) * sizeof(GpuBeBasis),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_be_bases");
    gState.meshBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(kMaxMeshes) * sizeof(GpuBeMeshDesc),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_be_meshes");
    gState.spriteBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(kMaxSprites) * sizeof(GpuBeSprite),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_be_sprites");
    gState.sectionBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(gState.maxDrawRanges) * sizeof(GpuBeSectionDesc),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_be_sections");
    gState.indirectArgsBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(kBePassCount) * gState.maxDrawRanges * sizeof(GpuBeDrawCmd),
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON, "gpu_be_args");
    gState.countsBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        kCountBufferBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON, "gpu_be_counts");

    if (!gState.instanceBuf || !gState.basisBuf || !gState.meshBuf || !gState.spriteBuf
        || !gState.sectionBuf || !gState.indirectArgsBuf || !gState.countsBuf) {
        return false;
    }

    D3D12_DESCRIPTOR_HEAP_DESC uavHd{};
    uavHd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    uavHd.NumDescriptors = 1;
    uavHd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_NONE;
    if (FAILED(dev->CreateDescriptorHeap(&uavHd, IID_PPV_ARGS(&gState.cpuUavHeap)))) {
        setErr("CreateDescriptorHeap(cpuUavHeap) failed");
        return false;
    }
    D3D12_UNORDERED_ACCESS_VIEW_DESC cntUav{};
    cntUav.Format = DXGI_FORMAT_R32_TYPELESS;
    cntUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
    cntUav.Buffer.NumElements = kCountBufferBytes / 4u;
    cntUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
    dev->CreateUnorderedAccessView(gState.countsBuf.Get(), nullptr, &cntUav,
        gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart());

    D3D12_RANGE noRead{ 0, 0 };
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.frameUniformBuf[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD,
            kMaxFrameCbvSlots * sizeof(GpuBeFrameUniforms),
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_be_frame_cb");
        if (!gState.frameUniformBuf[s] ||
            FAILED(gState.frameUniformBuf[s]->Map(0, &noRead,
                reinterpret_cast<void**>(&gState.frameUniformPtr[s])))) {
            setErr("Map frameUniformBuf failed");
            return false;
        }
        gState.frameUniformGpuVa[s] = gState.frameUniformBuf[s]->GetGPUVirtualAddress();
        gState.staticDescsWritten[s] = false;
        gState.cachedVertArena[s] = nullptr;
        gState.cachedIdxArena[s] = nullptr;
        gState.cachedLightmapCpu[s] = 0;
        gState.cachedHizRes[s] = nullptr;
    }

    if (!createPipelines(dev)) return false;

    gState.instFreeList.clear(); gState.instFreeList.push_back({ 0, gState.maxInstances });
    gState.instDeferredFrees.clear(); gState.usedInstances = 0;
    gState.sections.clear(); gState.flatSections.clear();
    std::memset(gState.passDrawCap, 0, sizeof(gState.passDrawCap));
    gState.sectionsDirty = false;
    gState.basisHighWater = 0; gState.meshHighWater = 0; gState.spriteHighWater = 0;
    gState.ready = true; gState.readyAtomic.store(true, std::memory_order_release);
    return true;
}

void shutdown() {
    TimedLockGuard lock(gState.mutex, kMtxBlockEntities);
    gState.ready = false; gState.readyAtomic.store(false, std::memory_order_release);
    gState.pendingCopies.clear();
    gState.hasPendingCopyFlag.store(false, std::memory_order_release);
    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) gState.frameUniformBuf[s]->Unmap(0, nullptr);
        gState.frameUniformBuf[s].Reset();
        gState.frameUniformPtr[s] = nullptr;
        if (gState.stagingRing[s] && gState.stagingPtr[s]) gState.stagingRing[s]->Unmap(0, nullptr);
        gState.stagingRing[s].Reset();
        gState.stagingPtr[s] = nullptr;
        for (auto& ob : gState.overflow[s]) if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
        gState.overflow[s].clear();
    }
    for (auto& ob : gState.overflowPool) if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
    gState.overflowPool.clear();
    gState.overflowPoolBytes = 0;
    gState.instanceBuf.Reset(); gState.basisBuf.Reset(); gState.meshBuf.Reset();
    gState.spriteBuf.Reset(); gState.sectionBuf.Reset(); gState.indirectArgsBuf.Reset();
    gState.countsBuf.Reset(); gState.cpuUavHeap.Reset(); gState.cmdSig.Reset(); gState.cullPso.Reset();
    for (int p = 0; p < kBePassCount; ++p)
        for (int d = 0; d < 2; ++d)
            for (int r = 0; r < 2; ++r) gState.bePso[p][d][r].Reset();
    gState.sections.clear(); gState.flatSections.clear();
    gState.instFreeList.clear(); gState.instDeferredFrees.clear();
    gState.usedInstances = 0; gState.lastCmdCtx = nullptr; gState.hasUniforms = false;
}

bool isReady() { return gState.readyAtomic.load(std::memory_order_acquire); }
bool hasPendingUploads() { return gState.hasPendingCopyFlag.load(std::memory_order_acquire); }
const std::string& getLastError() { return gState.lastError; }
int getBasisCount() { TimedLockGuard lock(gState.mutex, kMtxBlockEntities); return gState.basisHighWater; }
int getMeshCount() { TimedLockGuard lock(gState.mutex, kMtxBlockEntities); return gState.meshHighWater; }
int getSpriteCount() { TimedLockGuard lock(gState.mutex, kMtxBlockEntities); return gState.spriteHighWater; }

}  // namespace dx12mc::gpu_be
