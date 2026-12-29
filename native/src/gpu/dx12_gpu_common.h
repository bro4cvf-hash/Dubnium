#pragma once

// Shared tiny helpers for dx12_gpu_* modules (alignment, free-list blocks).

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace dx12mc::gpu_common {

inline uint64_t alignUp(uint64_t value, uint64_t alignment) {
    if (alignment == 0) {
        return value;
    }
    return (value + alignment - 1u) & ~(alignment - 1u);
}

inline void normalizeVec3(float v[3]) {
    float lenSq = v[0] * v[0] + v[1] * v[1] + v[2] * v[2];
    if (lenSq > 1e-8f) {
        float invLen = 1.0f / std::sqrt(lenSq);
        v[0] *= invLen;
        v[1] *= invLen;
        v[2] *= invLen;
    } else {
        v[0] = 0.0f;
        v[1] = 1.0f;
        v[2] = 0.0f;
    }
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

template <typename BlockT>
inline void coalesceFreeList(std::vector<BlockT>& list) {
    if (list.size() <= 1) {
        return;
    }
    std::sort(list.begin(), list.end(), [](const BlockT& a, const BlockT& b) {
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

template <typename BlockT, typename CountT>
inline int allocFromFreeList(std::vector<BlockT>& list, CountT count, CountT& usedCount) {
    for (size_t i = 0; i < list.size(); ++i) {
        if (list[i].count >= count) {
            int offset = static_cast<int>(list[i].offset);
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
