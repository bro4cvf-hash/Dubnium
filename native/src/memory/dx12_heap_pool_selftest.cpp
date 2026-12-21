#include "dx12_heap_pool_internal.h"

#include <sstream>

namespace dx12mc::heappool {

// ===========================================================================
// Pure Self-Test
// ===========================================================================

bool selfTest(std::string* outError) {
    // 1. 64 KiB alignment and basic allocation.
    constexpr UINT64 kOneMiB = 1024ull * 1024ull;
    SubAllocator alloc(4ull * kOneMiB);
    if (!alloc.isEmpty() || alloc.freeBlockCount() != 1 || alloc.largestFreeBlock() != 4ull * kOneMiB) {
        return setErr(outError, "initial state mismatch");
    }

    UINT64 o1 = 0, s1 = 0;
    if (!alloc.allocate(1, 1, o1, s1) || o1 != 0 || s1 != kPlacementAlignment) {
        return setErr(outError, "1-byte alloc should round up to 64 KiB at offset 0");
    }
    UINT64 o2 = 0, s2 = 0;
    if (!alloc.allocate(kPlacementAlignment + 1, 256, o2, s2) ||
        o2 != kPlacementAlignment || s2 != 2 * kPlacementAlignment) {
        return setErr(outError, "unaligned size alloc mismatch");
    }
    UINT64 o3 = 0, s3 = 0;
    if (!alloc.allocate(kOneMiB, 128ull * 1024ull, o3, s3) ||
        (o3 % (128ull * 1024ull)) != 0 || s3 != kOneMiB) {
        return setErr(outError, "128 KiB alignment request failed");
    }

    // 2. Zero-size and overflow guards (must not corrupt state).
    const UINT64 usedBefore = alloc.usedBytes();
    const size_t blocksBefore = alloc.freeBlockCount();
    UINT64 ox = 0, sx = 0;
    if (alloc.allocate(0, kPlacementAlignment, ox, sx)) {
        return setErr(outError, "zero-size alloc should fail");
    }
    if (alloc.allocate((std::numeric_limits<UINT64>::max)(), kPlacementAlignment, ox, sx)) {
        return setErr(outError, "overflow-size alloc should fail");
    }
    if (alloc.allocate(kPlacementAlignment, 12345, ox, sx)) {
        return setErr(outError, "non-power-of-two alignment should fail");
    }
    if (alloc.allocate(10ull * kOneMiB, kPlacementAlignment, ox, sx)) {
        return setErr(outError, "oversized OOM alloc should fail");
    }
    if (alloc.usedBytes() != usedBefore || alloc.freeBlockCount() != blocksBefore) {
        return setErr(outError, "failed allocs corrupted allocator state");
    }

    // 3. Free + left/right/middle coalescing back to 1 full block.
    if (!alloc.free(o2, s2)) {
        return setErr(outError, "free(o2) failed");
    }
    if (!alloc.free(o3, s3)) {
        return setErr(outError, "free(o3) failed");
    }
    if (!alloc.free(o1, s1)) {
        return setErr(outError, "free(o1) failed");
    }
    if (!alloc.isEmpty() || alloc.freeBlockCount() != 1 || alloc.largestFreeBlock() != 4ull * kOneMiB) {
        std::ostringstream oss;
        oss << "coalesce failed: used=" << alloc.usedBytes()
            << " blocks=" << alloc.freeBlockCount()
            << " largest=" << alloc.largestFreeBlock();
        return setErr(outError, oss.str());
    }

    // 4. Best-fit selection.
    // Layout: [A: 512K][B: 128K][C: 256K][D: 128K][E: rest]
    UINT64 a = 0, sa = 0, b = 0, sb = 0, c = 0, sc = 0, d = 0, sd = 0, e = 0, se = 0;
    const UINT64 k512 = 512ull * 1024ull;
    const UINT64 k256 = 256ull * 1024ull;
    const UINT64 k128 = 128ull * 1024ull;
    if (!alloc.allocate(k512, kPlacementAlignment, a, sa) ||
        !alloc.allocate(k128, kPlacementAlignment, b, sb) ||
        !alloc.allocate(k256, kPlacementAlignment, c, sc) ||
        !alloc.allocate(k128, kPlacementAlignment, d, sd) ||
        !alloc.allocate(kOneMiB, kPlacementAlignment, e, se)) {
        return setErr(outError, "best-fit setup alloc failed");
    }
    // Create two holes: A (512K) and C (256K).
    if (!alloc.free(a, sa) || !alloc.free(c, sc)) {
        return setErr(outError, "best-fit hole creation failed");
    }
    // Requesting 256K should choose exact-fit C instead of A.
    UINT64 fit = 0, sfit = 0;
    if (!alloc.allocate(k256, kPlacementAlignment, fit, sfit) || fit != c || sfit != k256) {
        return setErr(outError, "best-fit did not choose exact-fit hole C");
    }
    // Clean up and verify full middle coalesce.
    if (!alloc.free(b, sb) || !alloc.free(fit, sfit) || !alloc.free(d, sd) || !alloc.free(e, se)) {
        return setErr(outError, "best-fit cleanup free failed");
    }
    if (!alloc.isEmpty() || alloc.freeBlockCount() != 1) {
        return setErr(outError, "best-fit cleanup did not coalesce to 1 block");
    }

    // 5. VRAM pressure classification thresholds.
    if (classifyVramPressure(100, 0) != VramPressure::Normal) {
        return setErr(outError, "budget=0 should classify as Normal");
    }
    if (classifyVramPressure(740, 1000) != VramPressure::Normal) {
        return setErr(outError, "74% should classify as Normal");
    }
    if (classifyVramPressure(750, 1000) != VramPressure::Pressure) {
        return setErr(outError, "75% should classify as Pressure");
    }
    if (classifyVramPressure(899, 1000) != VramPressure::Pressure) {
        return setErr(outError, "89.9% should classify as Pressure");
    }
    if (classifyVramPressure(900, 1000) != VramPressure::Critical) {
        return setErr(outError, "90% should classify as Critical");
    }

    // 6. recommendedFreeBufferCapBytes.
    constexpr size_t kBaseCap = 128ull * 1024ull * 1024ull;
    if (recommendedFreeBufferCapBytes(kBaseCap, VramPressure::Normal) != kBaseCap ||
        recommendedFreeBufferCapBytes(kBaseCap, VramPressure::Pressure) != kBaseCap / 2 ||
        recommendedFreeBufferCapBytes(kBaseCap, VramPressure::Critical) != 0) {
        return setErr(outError, "recommendedFreeBufferCapBytes mismatch");
    }

    // 7. recommendedAdaptiveFreeBufferCapBytes.
    constexpr size_t kCap32M = 32ull * kOneMiB;
    constexpr size_t kCap96M = 96ull * kOneMiB;
    auto makeSnap = [](uint64_t usage, uint64_t budget, VramPressure pressure) {
        VramBudgetSnapshot s{};
        s.currentUsageBytes = usage;
        s.budgetBytes = budget;
        s.usageRatio = (budget > 0) ? static_cast<double>(usage) / static_cast<double>(budget) : 0.0;
        s.pressure = pressure;
        s.supported = (budget > 0);
        return s;
    };
    // High-VRAM (base == max == 96 MiB) stays exact.
    if (recommendedAdaptiveFreeBufferCapBytes(kCap96M, kCap96M, makeSnap(100 * kOneMiB, 8000 * kOneMiB, VramPressure::Normal)) != kCap96M ||
        recommendedAdaptiveFreeBufferCapBytes(kCap96M, kCap96M, makeSnap(6400 * kOneMiB, 8000 * kOneMiB, VramPressure::Pressure)) != 48ull * kOneMiB ||
        recommendedAdaptiveFreeBufferCapBytes(kCap96M, kCap96M, makeSnap(7600 * kOneMiB, 8000 * kOneMiB, VramPressure::Critical)) != 0) {
        return setErr(outError, "adaptive high-VRAM cap mismatch");
    }
    // Low-VRAM (base = 32 MiB, max = 96 MiB) adaptive scaling.
    if (recommendedAdaptiveFreeBufferCapBytes(kCap32M, kCap96M, makeSnap(0, 0, VramPressure::Normal)) != kCap32M ||
        recommendedAdaptiveFreeBufferCapBytes(kCap32M, kCap96M, makeSnap(200 * kOneMiB, 2048 * kOneMiB, VramPressure::Normal)) != kCap96M ||
        recommendedAdaptiveFreeBufferCapBytes(kCap32M, kCap96M, makeSnap(300 * kOneMiB, 601 * kOneMiB, VramPressure::Normal)) != 75ull * kOneMiB ||
        recommendedAdaptiveFreeBufferCapBytes(kCap32M, kCap96M, makeSnap(650 * kOneMiB, 1000 * kOneMiB, VramPressure::Normal)) != kCap32M ||
        recommendedAdaptiveFreeBufferCapBytes(kCap32M, kCap96M, makeSnap(200 * kOneMiB, 400 * kOneMiB, VramPressure::Normal)) != kCap32M ||
        recommendedAdaptiveFreeBufferCapBytes(kCap32M, kCap96M, makeSnap(1000 * kOneMiB, 1000 * kOneMiB, VramPressure::Normal)) != 16ull * kOneMiB ||
        recommendedAdaptiveFreeBufferCapBytes(kCap32M, kCap96M, makeSnap(800 * kOneMiB, 1000 * kOneMiB, VramPressure::Pressure)) != 16ull * kOneMiB ||
        recommendedAdaptiveFreeBufferCapBytes(kCap32M, kCap96M, makeSnap(950 * kOneMiB, 1000 * kOneMiB, VramPressure::Critical)) != 0) {
        return setErr(outError, "adaptive low-VRAM cap mismatch");
    }

    return true;
}

}  // namespace dx12mc::heappool
