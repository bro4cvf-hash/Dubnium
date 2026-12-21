#pragma once

// Shared tiny helpers for dx12_gpu_* modules (alignment, free-list blocks).

#include <algorithm>
#include <cstdint>
#include <vector>

namespace dx12mc::gpu_common {

inline uint64_t alignUp(uint64_t value, uint64_t alignment) {
    if (alignment == 0) {
        return value;
    }
    return (value + alignment - 1u) & ~(alignment - 1u);
}

inline uint32_t nextPow2(uint32_t v) {
    if (v <= 1u) {
        return 1u;
    }
    --v;
    v |= v >> 1;
    v |= v >> 2;
    v |= v >> 4;
    v |= v >> 8;
    v |= v >> 16;
    return v + 1u;
}

struct FreeBlock {
    int offset = 0;
    int count = 0;
};

inline void coalesceFreeList(std::vector<FreeBlock>& list) {
    if (list.size() <= 1) {
        return;
    }
    std::sort(list.begin(), list.end(), [](const FreeBlock& a, const FreeBlock& b) {
        return a.offset < b.offset;
    });
    size_t writeIdx = 0;
    for (size_t i = 1; i < list.size(); ++i) {
        if (list[writeIdx].offset + list[writeIdx].count == list[i].offset) {
            list[writeIdx].count += list[i].count;
        } else {
            ++writeIdx;
            list[writeIdx] = list[i];
        }
    }
    list.resize(writeIdx + 1);
}

inline int allocFromFreeList(std::vector<FreeBlock>& list, int count, int& usedCount) {
    for (size_t i = 0; i < list.size(); ++i) {
        if (list[i].count >= count) {
            int offset = list[i].offset;
            list[i].offset += count;
            list[i].count -= count;
            if (list[i].count == 0) {
                list.erase(list.begin() + static_cast<ptrdiff_t>(i));
            }
            usedCount += count;
            return offset;
        }
    }
    return -1;
}

} // namespace dx12mc::gpu_common
