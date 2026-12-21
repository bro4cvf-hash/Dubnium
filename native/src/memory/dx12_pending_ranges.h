#pragma once

// Wave 1F: Header-only flat sorted interval tracker (Polydium PendingRanges port)
// for tracking pending GPU buffer write/copy ranges without heap-node overhead.

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace dx12mc {

struct PendingRange {
    uintptr_t buffer = 0;
    uint64_t start = 0;
    uint64_t end = 0;
};

class PendingRanges {
public:
    bool overlaps(uintptr_t buffer, uint64_t start, uint64_t end) const {
        if (start >= end || ranges_.empty()) return false;
        auto it = std::lower_bound(
            ranges_.begin(), ranges_.end(), PendingRange{ buffer, start, end },
            [](const PendingRange& a, const PendingRange& b) {
                if (a.buffer != b.buffer) return a.buffer < b.buffer;
                return a.start < b.start;
            });
        // Check first interval starting at or after (buffer, start).
        if (it != ranges_.end() && it->buffer == buffer && it->start < end) {
            return true;
        }
        // Check predecessor interval that started before (buffer, start).
        if (it != ranges_.begin()) {
            const PendingRange& prev = *(it - 1);
            if (prev.buffer == buffer && prev.end > start) {
                return true;
            }
        }
        return false;
    }

    void add(uintptr_t buffer, uint64_t start, uint64_t end) {
        if (start >= end) return;
        // Find first interval with (r.buffer > buffer) or (r.buffer == buffer && r.end >= start).
        auto first = std::lower_bound(
            ranges_.begin(), ranges_.end(), PendingRange{ buffer, start, end },
            [](const PendingRange& a, const PendingRange& b) {
                if (a.buffer != b.buffer) return a.buffer < b.buffer;
                return a.end < b.start;
            });
        auto mergeEnd = first;
        while (mergeEnd != ranges_.end() && mergeEnd->buffer == buffer && mergeEnd->start <= end) {
            if (mergeEnd->start < start) start = mergeEnd->start;
            if (mergeEnd->end > end) end = mergeEnd->end;
            ++mergeEnd;
        }
        if (mergeEnd != first) {
            first->start = start;
            first->end = end;
            ranges_.erase(first + 1, mergeEnd);
        } else {
            ranges_.insert(first, PendingRange{ buffer, start, end });
        }
    }

    void clear() { ranges_.clear(); }
    bool empty() const { return ranges_.empty(); }
    size_t size() const { return ranges_.size(); }
    const std::vector<PendingRange>& data() const { return ranges_; }

private:
    std::vector<PendingRange> ranges_;
};

inline bool pendingRangesSelfTest() {
    PendingRanges pr;
    if (!pr.empty() || pr.size() != 0) return false;
    if (pr.overlaps(1, 0, 10)) return false;

    // Zero/inverted intervals are no-ops.
    pr.add(1, 5, 5);
    pr.add(1, 10, 5);
    if (!pr.empty()) return false;

    // Single range and overlap checks.
    pr.add(1, 10, 20);
    if (pr.size() != 1) return false;
    if (!pr.overlaps(1, 10, 20)) return false;
    if (!pr.overlaps(1, 15, 25)) return false;
    if (!pr.overlaps(1, 5, 11)) return false;
    if (!pr.overlaps(1, 12, 18)) return false;
    if (!pr.overlaps(1, 0, 100)) return false;
    if (pr.overlaps(1, 0, 10)) return false;
    if (pr.overlaps(1, 20, 30)) return false;
    if (pr.overlaps(2, 10, 20)) return false;

    // Disjoint insert + multi-buffer isolation.
    pr.add(1, 30, 40);
    pr.add(2, 15, 25);
    pr.add(0, 100, 200);
    if (pr.size() != 4) return false;
    if (pr.overlaps(1, 20, 30)) return false;
    if (!pr.overlaps(2, 20, 21)) return false;
    if (!pr.overlaps(0, 150, 160)) return false;

    // Adjacent bridge merge across two intervals for buffer 1.
    pr.add(1, 20, 30);
    if (pr.size() != 3) return false;
    if (!pr.overlaps(1, 19, 21)) return false;
    if (!pr.overlaps(1, 29, 31)) return false;
    if (!pr.overlaps(1, 22, 28)) return false;

    // Overlapping extension on both ends.
    pr.add(1, 5, 50);
    if (pr.size() != 3) return false;
    if (!pr.overlaps(1, 5, 6) || !pr.overlaps(1, 49, 50)) return false;
    if (pr.overlaps(1, 0, 5) || pr.overlaps(1, 50, 60)) return false;

    // Verify sorted invariant across buffers.
    const auto& d = pr.data();
    for (size_t i = 1; i < d.size(); ++i) {
        if (d[i].buffer < d[i - 1].buffer) return false;
        if (d[i].buffer == d[i - 1].buffer && d[i - 1].end >= d[i].start) return false;
    }

    pr.clear();
    if (!pr.empty() || pr.size() != 0 || pr.overlaps(1, 10, 20)) return false;
    return true;
}

}  // namespace dx12mc
