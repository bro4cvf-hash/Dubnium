#include "dx12_heap_pool_internal.h"

#include <algorithm>
#include <cassert>

namespace dx12mc::heappool {

// ===========================================================================
// SubAllocator
// ===========================================================================

SubAllocator::SubAllocator(UINT64 totalSize) {
    reset(totalSize);
}

void SubAllocator::reset(UINT64 totalSize) {
    m_totalSize = totalSize;
    m_usedBytes = 0;
    m_freeList.clear();
    if (totalSize > 0) {
        m_freeList.push_back(FreeBlock{0, totalSize});
    }
}

bool SubAllocator::allocate(UINT64 size, UINT64 alignment, UINT64& outOffset, UINT64& outAlignedSize) {
    if (size == 0 || m_totalSize == 0) {
        return false;
    }

    if (alignment != 0 && !isPowerOfTwo(alignment)) {
        return false;
    }
    const UINT64 effectiveAlign = (alignment < kPlacementAlignment) ? kPlacementAlignment : alignment;

    UINT64 alignedSize = 0;
    if (!alignUpChecked(size, kPlacementAlignment, alignedSize)) {
        return false;
    }
    if (alignedSize == 0 || alignedSize > m_totalSize) {
        return false;
    }

    // Best-fit search over sorted free blocks.
    size_t bestIdx = m_freeList.size();
    UINT64 bestWaste = (std::numeric_limits<UINT64>::max)();
    UINT64 bestAlignedOffset = 0;

    for (size_t i = 0; i < m_freeList.size(); ++i) {
        const FreeBlock& blk = m_freeList[i];
        if (blk.size < alignedSize) {
            continue;
        }
        UINT64 alignedOffset = 0;
        if (!alignUpChecked(blk.offset, effectiveAlign, alignedOffset)) {
            continue;
        }
        if (alignedOffset < blk.offset) {
            continue;
        }
        const UINT64 pad = alignedOffset - blk.offset;
        if (pad >= blk.size) {
            continue;
        }
        UINT64 end = 0;
        if (!addChecked(alignedOffset, alignedSize, end)) {
            continue;
        }
        UINT64 blkEnd = 0;
        if (!addChecked(blk.offset, blk.size, blkEnd) || end > blkEnd) {
            continue;
        }
        const UINT64 waste = blk.size - alignedSize;
        if (waste < bestWaste) {
            bestWaste = waste;
            bestIdx = i;
            bestAlignedOffset = alignedOffset;
            if (waste == 0) {
                break; // exact fit
            }
        }
    }

    if (bestIdx == m_freeList.size()) {
        return false;
    }

    const FreeBlock chosen = m_freeList[bestIdx];
    const UINT64 pad = bestAlignedOffset - chosen.offset;
    const UINT64 tailOffset = bestAlignedOffset + alignedSize;
    const UINT64 tailSize = (chosen.offset + chosen.size) - tailOffset;

    if (pad == 0 && tailSize == 0) {
        m_freeList.erase(m_freeList.begin() + static_cast<ptrdiff_t>(bestIdx));
    } else if (pad == 0 && tailSize > 0) {
        m_freeList[bestIdx] = FreeBlock{tailOffset, tailSize};
    } else if (pad > 0 && tailSize == 0) {
        m_freeList[bestIdx] = FreeBlock{chosen.offset, pad};
    } else {
        m_freeList[bestIdx] = FreeBlock{chosen.offset, pad};
        m_freeList.insert(m_freeList.begin() + static_cast<ptrdiff_t>(bestIdx + 1),
                          FreeBlock{tailOffset, tailSize});
    }

    m_usedBytes += alignedSize;
    outOffset = bestAlignedOffset;
    outAlignedSize = alignedSize;
    return true;
}

bool SubAllocator::free(UINT64 offset, UINT64 size) {
    if (size == 0) {
        return false;
    }
    UINT64 end = 0;
    if (!addChecked(offset, size, end) || end > m_totalSize) {
        assert(false && "SubAllocator::free out of bounds");
        return false;
    }
    if (size > m_usedBytes) {
        assert(false && "SubAllocator::free exceeds usedBytes");
        return false;
    }

    // Find first block with blk.offset >= offset (keeps list sorted).
    auto it = std::lower_bound(
        m_freeList.begin(), m_freeList.end(), offset,
        [](const FreeBlock& blk, UINT64 val) { return blk.offset < val; });

    // Validate non-overlap with left neighbor.
    if (it != m_freeList.begin()) {
        const FreeBlock& left = *(it - 1);
        UINT64 leftEnd = 0;
        if (!addChecked(left.offset, left.size, leftEnd) || leftEnd > offset) {
            assert(false && "SubAllocator::free overlaps left free block");
            return false;
        }
    }

    // Validate non-overlap with right neighbor.
    if (it != m_freeList.end()) {
        if (end > it->offset) {
            assert(false && "SubAllocator::free overlaps right free block");
            return false;
        }
    }

    // Check immediate adjacency with left and/or right free blocks and coalesce.
    const bool mergeLeft = (it != m_freeList.begin()) &&
                           (((it - 1)->offset + (it - 1)->size) == offset);
    const bool mergeRight = (it != m_freeList.end()) &&
                            (end == it->offset);

    if (mergeLeft && mergeRight) {
        auto leftIt = it - 1;
        leftIt->size += size + it->size;
        m_freeList.erase(it);
    } else if (mergeLeft) {
        (it - 1)->size += size;
    } else if (mergeRight) {
        it->offset = offset;
        it->size += size;
    } else {
        m_freeList.insert(it, FreeBlock{offset, size});
    }

    m_usedBytes -= size;
    return true;
}

UINT64 SubAllocator::largestFreeBlock() const {
    UINT64 largest = 0;
    for (const FreeBlock& blk : m_freeList) {
        if (blk.size > largest) {
            largest = blk.size;
        }
    }
    return largest;
}

}  // namespace dx12mc::heappool
