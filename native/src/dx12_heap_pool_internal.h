#pragma once

#include "dx12_heap_pool.h"

#include <limits>
#include <string>

namespace dx12mc::heappool {

inline bool isPowerOfTwo(UINT64 v) {
    return v != 0 && (v & (v - 1)) == 0;
}

inline bool alignUpChecked(UINT64 value, UINT64 alignment, UINT64& outAligned) {
    if (!isPowerOfTwo(alignment)) {
        return false;
    }
    const UINT64 mask = alignment - 1;
    if (value > (std::numeric_limits<UINT64>::max)() - mask) {
        return false;
    }
    outAligned = (value + mask) & ~mask;
    return true;
}

inline bool addChecked(UINT64 a, UINT64 b, UINT64& outSum) {
    if (a > (std::numeric_limits<UINT64>::max)() - b) {
        return false;
    }
    outSum = a + b;
    return true;
}

inline bool setErr(std::string* outError, const std::string& msg) {
    if (outError) {
        *outError = msg;
    }
    return false;
}

}  // namespace dx12mc::heappool
