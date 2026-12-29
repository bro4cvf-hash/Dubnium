// Palette sync, free-list allocator, and section upload/bucketing for dx12_gpu_block_entities.

#include "dx12_gpu_be_internal.h"

#include "dx12_device.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::gpu_be {

namespace {

int idxBucket(uint32_t ic) {
    if (ic <= kBucketSmall) return 0;
    if (ic <= kBucketMed0)  return 1;
    if (ic <= kBucketMed1)  return 2;
    if (ic <= kBucketMed2)  return 3;
    return 4;
}

uint32_t instSkin(const GpuBeInstance& inst) {
    return (inst.lightSkinFlags >> 16) & 0xFFFu;
}

uint32_t instIdxCount(const GpuBeInstance& inst) {
    return (inst.spriteAndIdx >> 16) & 0xFFFFu;
}

void freeSectionRangeLocked(const SectionEntry& sec) {
    if (sec.instanceCount <= 0) return;
    DeviceContext& dc = deviceContextForJni();
    gState.instDeferredFrees.push_back({ sec.gpuOffset, sec.instanceCount, dc.queueFenceValue + 1 });
}

bool stagePaletteLocked(ID3D12Resource* dst, uint64_t dstByteOff,
                        const void* data, size_t byteSize) {
    ID3D12Resource* src = nullptr;
    uint64_t srcOff = 0;
    if (!stageBytesLocked(data, byteSize, 16, src, srcOff)) return false;
    gState.pendingCopies.push_back({ src, srcOff, dst, dstByteOff, static_cast<uint64_t>(byteSize) });
    gState.hasPendingCopyFlag.store(true, std::memory_order_release);
    return true;
}

}  // namespace

void coalesceFreeList(std::vector<FreeBlock>& list) {
    if (list.size() <= 1) return;
    std::sort(list.begin(), list.end(),
        [](const FreeBlock& a, const FreeBlock& b) { return a.offset < b.offset; });
    size_t out = 0;
    for (size_t i = 0; i < list.size(); ++i) {
        if (out > 0 && list[out - 1].offset + list[out - 1].count == list[i].offset) {
            list[out - 1].count += list[i].count;
        } else {
            list[out++] = list[i];
        }
    }
    list.resize(out);
}

void reclaimInstFreesLocked() {
    if (gState.instDeferredFrees.empty()) return;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    size_t write = 0;
    bool reclaimed = false;
    for (const auto& df : gState.instDeferredFrees) {
        if (completed >= df.fenceValue) {
            gState.instFreeList.push_back({ df.offset, df.count });
            gState.usedInstances = std::max(0, gState.usedInstances - df.count);
            reclaimed = true;
        } else {
            gState.instDeferredFrees[write++] = df;
        }
    }
    gState.instDeferredFrees.resize(write);
    if (reclaimed) coalesceFreeList(gState.instFreeList);
}

int allocFromFreeList(std::vector<FreeBlock>& list, int count, int& usedCount) {
    if (count <= 0) return -1;
    for (size_t i = 0; i < list.size(); ++i) {
        if (list[i].count >= count) {
            int offset = list[i].offset;
            list[i].offset += count;
            list[i].count -= count;
            if (list[i].count == 0) list.erase(list.begin() + static_cast<ptrdiff_t>(i));
            usedCount += count;
            return offset;
        }
    }
    return -1;
}

bool syncBasesRange(const GpuBeBasis* bases, int dstStart, int count) {
    if (!bases || dstStart < 0 || count <= 0 || dstStart + count > kMaxBases) return false;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready || !gState.basisBuf) return false;
    recycleStagingSlotIfDoneLocked(gState.activeUploadSlot % kFrameSlots);
    if (!stagePaletteLocked(gState.basisBuf.Get(),
            static_cast<uint64_t>(dstStart) * sizeof(GpuBeBasis),
            bases, static_cast<size_t>(count) * sizeof(GpuBeBasis))) {
        return false;
    }
    if (dstStart + count > gState.basisHighWater) gState.basisHighWater = dstStart + count;
    return true;
}

bool syncMeshesRange(const GpuBeMeshDesc* meshes, int dstStart, int count) {
    if (!meshes || dstStart < 0 || count <= 0 || dstStart + count > kMaxMeshes) return false;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready || !gState.meshBuf) return false;
    recycleStagingSlotIfDoneLocked(gState.activeUploadSlot % kFrameSlots);
    if (!stagePaletteLocked(gState.meshBuf.Get(),
            static_cast<uint64_t>(dstStart) * sizeof(GpuBeMeshDesc),
            meshes, static_cast<size_t>(count) * sizeof(GpuBeMeshDesc))) {
        return false;
    }
    if (dstStart + count > gState.meshHighWater) gState.meshHighWater = dstStart + count;
    return true;
}

bool syncSpritesRange(const GpuBeSprite* sprites, int dstStart, int count) {
    if (!sprites || dstStart < 0 || count <= 0 || dstStart + count > kMaxSprites) return false;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready || !gState.spriteBuf) return false;
    recycleStagingSlotIfDoneLocked(gState.activeUploadSlot % kFrameSlots);
    if (!stagePaletteLocked(gState.spriteBuf.Get(),
            static_cast<uint64_t>(dstStart) * sizeof(GpuBeSprite),
            sprites, static_cast<size_t>(count) * sizeof(GpuBeSprite))) {
        return false;
    }
    if (dstStart + count > gState.spriteHighWater) gState.spriteHighWater = dstStart + count;
    return true;
}

bool uploadSection(uint64_t sectionKey, int ox, int oy, int oz, int passMode,
                   float minX, float minY, float minZ,
                   float maxX, float maxY, float maxZ,
                   const GpuBeInstance* instances, int instanceCount) {
    if (!instances || instanceCount <= 0) {
        removeSection(sectionKey);
        return false;
    }
    if (passMode < kBePassOpaque || passMode >= kBePassCount) passMode = kBePassOpaque;

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready || !gState.instanceBuf) return false;
    reclaimInstFreesLocked();
    recycleStagingSlotIfDoneLocked(gState.activeUploadSlot % kFrameSlots);

    auto existing = gState.sections.find(sectionKey);
    if (existing != gState.sections.end()) {
        freeSectionRangeLocked(existing->second);
        gState.sections.erase(existing);
        gState.sectionsDirty = true;
    }

    int gpuOffset = allocFromFreeList(gState.instFreeList, instanceCount, gState.usedInstances);
    if (gpuOffset < 0) {
        setErr("gpu_be instance VRAM arena full");
        return false;
    }

    // Partition instances by index-count bucket so 36-index chest parts never pad to 256.
    int bucketCounts[5] = {};
    int activeBuckets = 0;
    for (int i = 0; i < instanceCount; ++i) {
        uint32_t ic = instIdxCount(instances[i]);
        if (ic == 0u) continue;
        int b = idxBucket(ic);
        if (bucketCounts[b] == 0) ++activeBuckets;
        ++bucketCounts[b];
    }

    static thread_local std::vector<GpuBeInstance> sPacked;
    const GpuBeInstance* uploadPtr = instances;
    int uploadCount = 0;
    std::vector<DrawRangeEntry> ranges;

    if (activeBuckets <= 1) {
        uint32_t maxIdx = 0;
        uint32_t commonSkin = 0;
        bool first = true;
        for (int i = 0; i < instanceCount; ++i) {
            uint32_t ic = instIdxCount(instances[i]);
            if (ic == 0u) continue;
            if (ic > maxIdx) maxIdx = ic;
            uint32_t sk = instSkin(instances[i]);
            if (first) { commonSkin = sk; first = false; }
            else if (commonSkin != sk) commonSkin = kBeMixedSkin;
            ++uploadCount;
        }
        if (uploadCount > 0 && maxIdx > 0) {
            uploadCount = instanceCount;
            DrawRangeEntry re{};
            re.desc.ox = ox; re.desc.oy = oy; re.desc.oz = oz;
            re.desc.passMode = static_cast<uint32_t>(passMode);
            re.desc.minX = minX; re.desc.minY = minY; re.desc.minZ = minZ;
            re.desc.maxX = maxX; re.desc.maxY = maxY; re.desc.maxZ = maxZ;
            re.desc.instOffset = static_cast<uint32_t>(gpuOffset);
            re.desc.instCount = static_cast<uint32_t>(instanceCount);
            re.desc.drawVertCount = maxIdx;
            re.desc.uniformSkin = commonSkin;
            ranges.push_back(re);
        }
    } else {
        sPacked.clear();
        sPacked.reserve(static_cast<size_t>(instanceCount));
        int bucketStart[5] = {};
        for (int b = 1; b < 5; ++b) bucketStart[b] = bucketStart[b - 1] + bucketCounts[b - 1];
        sPacked.resize(static_cast<size_t>(bucketStart[4] + bucketCounts[4]));
        int bucketWrite[5] = { bucketStart[0], bucketStart[1], bucketStart[2], bucketStart[3], bucketStart[4] };
        uint32_t bucketMaxIdx[5] = {};
        uint32_t bucketSkin[5] = {};
        bool bucketFirst[5] = { true, true, true, true, true };
        for (int i = 0; i < instanceCount; ++i) {
            uint32_t ic = instIdxCount(instances[i]);
            if (ic == 0u) continue;
            int b = idxBucket(ic);
            sPacked[static_cast<size_t>(bucketWrite[b]++)] = instances[i];
            if (ic > bucketMaxIdx[b]) bucketMaxIdx[b] = ic;
            uint32_t sk = instSkin(instances[i]);
            if (bucketFirst[b]) { bucketSkin[b] = sk; bucketFirst[b] = false; }
            else if (bucketSkin[b] != sk) bucketSkin[b] = kBeMixedSkin;
        }
        uploadPtr = sPacked.data();
        uploadCount = static_cast<int>(sPacked.size());
        for (int b = 0; b < 5; ++b) {
            if (bucketCounts[b] <= 0 || bucketMaxIdx[b] == 0u) continue;
            DrawRangeEntry re{};
            re.desc.ox = ox; re.desc.oy = oy; re.desc.oz = oz;
            re.desc.passMode = static_cast<uint32_t>(passMode);
            re.desc.minX = minX; re.desc.minY = minY; re.desc.minZ = minZ;
            re.desc.maxX = maxX; re.desc.maxY = maxY; re.desc.maxZ = maxZ;
            re.desc.instOffset = static_cast<uint32_t>(gpuOffset + bucketStart[b]);
            re.desc.instCount = static_cast<uint32_t>(bucketCounts[b]);
            re.desc.drawVertCount = bucketMaxIdx[b];
            re.desc.uniformSkin = bucketSkin[b];
            ranges.push_back(re);
        }
    }

    if (uploadCount == 0 || ranges.empty()) {
        gState.instFreeList.push_back({ gpuOffset, instanceCount });
        coalesceFreeList(gState.instFreeList);
        gState.usedInstances = std::max(0, gState.usedInstances - instanceCount);
        return false;
    }

    const size_t bytes = static_cast<size_t>(uploadCount) * sizeof(GpuBeInstance);
    ID3D12Resource* src = nullptr;
    uint64_t srcOff = 0;
    if (!stageBytesLocked(uploadPtr, bytes, 16, src, srcOff)) {
        gState.instFreeList.push_back({ gpuOffset, instanceCount });
        coalesceFreeList(gState.instFreeList);
        gState.usedInstances = std::max(0, gState.usedInstances - instanceCount);
        return false;
    }
    gState.pendingCopies.push_back({
        src, srcOff, gState.instanceBuf.Get(),
        static_cast<uint64_t>(gpuOffset) * sizeof(GpuBeInstance),
        static_cast<uint64_t>(bytes)
    });
    gState.hasPendingCopyFlag.store(true, std::memory_order_release);

    SectionEntry entry;
    entry.sectionKey = sectionKey;
    entry.gpuOffset = gpuOffset;
    entry.instanceCount = instanceCount;
    entry.passMode = passMode;
    entry.ranges = std::move(ranges);
    gState.sections[sectionKey] = std::move(entry);
    gState.sectionsDirty = true;
    return true;
}

void removeSection(uint64_t sectionKey) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    auto it = gState.sections.find(sectionKey);
    if (it == gState.sections.end()) return;
    freeSectionRangeLocked(it->second);
    gState.sections.erase(it);
    gState.sectionsDirty = true;
}

void clearSectionsLocked() {
    for (const auto& kv : gState.sections) freeSectionRangeLocked(kv.second);
    gState.sections.clear();
    gState.flatSections.clear();
    std::memset(gState.passDrawCap, 0, sizeof(gState.passDrawCap));
    gState.sectionsDirty = true;
}

void clearSections() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    clearSectionsLocked();
}

int getSectionCount() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return static_cast<int>(gState.sections.size());
}

int getDrawRangeCount() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    int total = 0;
    for (const auto& kv : gState.sections) total += static_cast<int>(kv.second.ranges.size());
    return total;
}

int getInstanceCount() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    int total = 0;
    for (const auto& kv : gState.sections) total += kv.second.instanceCount;
    return total;
}

}  // namespace dx12mc::gpu_be
