package com.xgdt.dx12.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free cross-thread submission queues, object pools, and render-thread staged
 * doubly-linked queue with distance-priority windowing.
 */
final class GpuTerrainUploadQueue {
    final ConcurrentLinkedQueue<GpuTerrainPendingOp> pendingOps = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<GpuTerrainPendingOp> payloadPool = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<GpuTerrainPendingOp> removeOpPool = new ConcurrentLinkedQueue<>();
    final AtomicInteger pooledOpCount = new AtomicInteger(0);
    final AtomicInteger pooledRemoveOpCount = new AtomicInteger(0);
    final AtomicBoolean clearRequested = new AtomicBoolean(false);

    // Render-thread owned state
    GpuTerrainPendingOp stagedHead = null;
    GpuTerrainPendingOp stagedTail = null;
    int stagedCount = 0;
    final Long2ObjectOpenHashMap<GpuTerrainPendingOp> stagedByNode = new Long2ObjectOpenHashMap<>();
    final ArrayDeque<GpuTerrainSectionEntry> sectionEntryPool = new ArrayDeque<>();
    final LongArrayList deferredRemoveNodes = new LongArrayList();

    GpuTerrainPendingOp[] priorityWindowOps = null;
    long[] priorityWindowDistSq = null;
    int priorityWindowSize = 0;

    void drainPendingIntoStaged(
            Long2ObjectOpenHashMap<GpuTerrainSectionEntry> sections,
            double camX, double camY, double camZ) {
        boolean hasCam = Double.isFinite(camX) && Double.isFinite(camY) && Double.isFinite(camZ);
        int camSecX = hasCam ? (int) Math.floor(camX / 16.0) : 0;
        int camSecY = hasCam ? (int) Math.floor(camY / 16.0) : 0;
        int camSecZ = hasCam ? (int) Math.floor(camZ / 16.0) : 0;
        GpuTerrainPendingOp op;
        while ((op = pendingOps.poll()) != null) {
            if (op.isRemove) {
                GpuTerrainPendingOp prevStaged = stagedByNode.remove(op.sectionNode);
                if (prevStaged != null) {
                    unlinkStaged(prevStaged);
                    recycleOp(prevStaged);
                }
                if (sections.containsKey(op.sectionNode)) {
                    deferredRemoveNodes.add(op.sectionNode);
                }
                recycleRemoveOp(op);
                continue;
            }

            // Do NOT insert into `sections` yet: only commit residency inside applyUpload()
            // during drainStagedUploads() right here (BEFORE prepareChunkRenders checks
            // isSectionResident / hasTranslucentResident). That guarantees zero 1-frame
            // missing chunks (when upload cap defers a section) and zero dual-draw Z-fighting.
            // Immediately unlink & recycle any superseded staged op so rapid piston/water
            // rebuilds coalesce in O(1) without tombstones or payload retention.
            // Also cancel any earlier deferred remove for this node so a stale reset()
            // never deletes a freshly compiled section upload.
            if (!deferredRemoveNodes.isEmpty()) {
                for (int i = deferredRemoveNodes.size() - 1; i >= 0; i--) {
                    if (deferredRemoveNodes.getLong(i) == op.sectionNode) {
                        int last = deferredRemoveNodes.size() - 1;
                        if (i != last) {
                            deferredRemoveNodes.set(i, deferredRemoveNodes.getLong(last));
                        }
                        deferredRemoveNodes.removeLong(last);
                    }
                }
            }
            GpuTerrainPendingOp prevStaged = stagedByNode.put(op.sectionNode, op);
            if (prevStaged != null) {
                unlinkStaged(prevStaged);
                recycleOp(prevStaged);
            }
            if (hasCam && sectionDistSq(op, camSecX, camSecY, camSecZ) <= GpuTerrainConstants.URGENT_NEAR_DIST_SQ) {
                prependStaged(op);
            } else {
                appendStaged(op);
            }
        }
    }

    void clearAllOnShutdown() {
        pendingOps.clear();
        recycleStagedOps();
        stagedByNode.clear();
        deferredRemoveNodes.clear();
        payloadPool.clear();
        removeOpPool.clear();
        sectionEntryPool.clear();
        pooledOpCount.set(0);
        pooledRemoveOpCount.set(0);
        clearRequested.set(false);
    }

    GpuTerrainSectionEntry acquireSectionEntry(int slot) {
        GpuTerrainSectionEntry entry = sectionEntryPool.pollFirst();
        if (entry != null) {
            entry.reset(slot);
            return entry;
        }
        return new GpuTerrainSectionEntry(slot);
    }

    void recycleSectionEntry(GpuTerrainSectionEntry entry) {
        if (entry != null && sectionEntryPool.size() < GpuTerrainConstants.MAX_POOLED_SECTION_ENTRIES) {
            sectionEntryPool.addFirst(entry);
        }
    }

    GpuTerrainPendingOp acquireRemoveOp(long sectionNode) {
        GpuTerrainPendingOp op = removeOpPool.poll();
        if (op != null) {
            pooledRemoveOpCount.decrementAndGet();
            op.sectionNode = sectionNode;
            return op;
        }
        return new GpuTerrainPendingOp(true, sectionNode);
    }

    void recycleRemoveOp(GpuTerrainPendingOp op) {
        if (op == null || !op.isRemove) {
            return;
        }
        if (pooledRemoveOpCount.incrementAndGet() <= GpuTerrainConstants.MAX_POOLED_REMOVE_OPS) {
            removeOpPool.add(op);
        } else {
            pooledRemoveOpCount.decrementAndGet();
        }
    }

    GpuTerrainPendingOp acquirePooledOp() {
        GpuTerrainPendingOp op = payloadPool.poll();
        if (op != null) {
            pooledOpCount.decrementAndGet();
            return op;
        }
        return new GpuTerrainPendingOp(false, 0L);
    }

    void recycleOp(GpuTerrainPendingOp op) {
        if (op == null || op.isRemove || op.payload == null) {
            return;
        }
        if (op.payload.capacity() > GpuTerrainConstants.MAX_POOLED_PAYLOAD_BYTES) {
            return;
        }
        if (pooledOpCount.incrementAndGet() <= GpuTerrainConstants.MAX_POOLED_OPS) {
            payloadPool.add(op);
        } else {
            pooledOpCount.decrementAndGet();
        }
    }

    void prependStaged(GpuTerrainPendingOp op) {
        op.prev = null;
        op.next = stagedHead;
        if (stagedHead != null) {
            stagedHead.prev = op;
        } else {
            stagedTail = op;
        }
        stagedHead = op;
        stagedCount++;
    }

    void appendStaged(GpuTerrainPendingOp op) {
        op.prev = stagedTail;
        op.next = null;
        if (stagedTail != null) {
            stagedTail.next = op;
        } else {
            stagedHead = op;
        }
        stagedTail = op;
        stagedCount++;
    }

    void unlinkStaged(GpuTerrainPendingOp op) {
        GpuTerrainPendingOp p = op.prev;
        GpuTerrainPendingOp n = op.next;
        if (p != null) {
            p.next = n;
        } else if (stagedHead == op) {
            stagedHead = n;
        }
        if (n != null) {
            n.prev = p;
        } else if (stagedTail == op) {
            stagedTail = p;
        }
        op.prev = null;
        op.next = null;
        stagedCount--;
    }

    GpuTerrainPendingOp pollStagedHead() {
        GpuTerrainPendingOp op = stagedHead;
        if (op == null) {
            return null;
        }
        unlinkStaged(op);
        return op;
    }

    static long sectionDistSq(GpuTerrainPendingOp op, int camSecX, int camSecY, int camSecZ) {
        int dx = op.secX - camSecX;
        int dy = op.secY - camSecY;
        int dz = op.secZ - camSecZ;
        return (long) dx * dx + (long) dy * dy + (long) dz * dz;
    }

    int preparePriorityWindow(double camX, double camY, double camZ, int maxK) {
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ) || stagedCount <= 0) {
            priorityWindowSize = 0;
            return 0;
        }
        int camSecX = (int) Math.floor(camX / 16.0);
        int camSecY = (int) Math.floor(camY / 16.0);
        int camSecZ = (int) Math.floor(camZ / 16.0);
        return buildPriorityWindow(camSecX, camSecY, camSecZ, maxK);
    }

    boolean isNextUrgent(int priorityIdx) {
        return priorityIdx < priorityWindowSize
                && priorityWindowDistSq != null
                && priorityWindowDistSq[priorityIdx] <= GpuTerrainConstants.URGENT_NEAR_DIST_SQ;
    }

    /**
     * Populates a reusable sorted window of up to {@code k} closest staged ops in a
     * single bounded scan (up to {@link GpuTerrainConstants#MAX_PRIORITY_SCAN}), avoiding
     * repeated per-pop linked-list rescans during drain.
     */
    int buildPriorityWindow(int camSecX, int camSecY, int camSecZ, int maxK) {
        int k = Math.min(maxK, stagedCount);
        if (k <= 0) {
            priorityWindowSize = 0;
            return 0;
        }
        GpuTerrainPendingOp[] ops = priorityWindowOps;
        long[] dists = priorityWindowDistSq;
        if (ops == null || ops.length < k) {
            int cap = Math.max(16, k);
            ops = new GpuTerrainPendingOp[cap];
            dists = new long[cap];
            priorityWindowOps = ops;
            priorityWindowDistSq = dists;
        }
        int count = 0;
        int scanned = 0;
        for (GpuTerrainPendingOp cur = stagedHead;
                cur != null && scanned < GpuTerrainConstants.MAX_PRIORITY_SCAN;
                cur = cur.next, scanned++) {
            long distSq = sectionDistSq(cur, camSecX, camSecY, camSecZ);
            if (count == k && distSq >= dists[count - 1]) {
                continue;
            }
            int pos = count < k ? count++ : k - 1;
            while (pos > 0 && distSq < dists[pos - 1]) {
                ops[pos] = ops[pos - 1];
                dists[pos] = dists[pos - 1];
                pos--;
            }
            ops[pos] = cur;
            dists[pos] = distSq;
            if (count == k && dists[k - 1] == 0L) {
                break;
            }
        }
        priorityWindowSize = count;
        return count;
    }

    void clearPriorityWindow(int fromIdx) {
        if (priorityWindowSize > 0 && priorityWindowOps != null) {
            for (int i = fromIdx; i < priorityWindowSize; i++) {
                priorityWindowOps[i] = null;
            }
            priorityWindowSize = 0;
        }
    }

    void recycleStagedOps() {
        GpuTerrainPendingOp cur = stagedHead;
        stagedHead = null;
        stagedTail = null;
        stagedCount = 0;
        while (cur != null) {
            GpuTerrainPendingOp next = cur.next;
            cur.prev = null;
            cur.next = null;
            recycleOp(cur);
            cur = next;
        }
        stagedByNode.clear();
    }
}
