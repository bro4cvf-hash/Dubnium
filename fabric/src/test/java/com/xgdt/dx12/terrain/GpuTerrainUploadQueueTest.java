package com.xgdt.dx12.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GpuTerrainUploadQueueTest {

    private static GpuTerrainPendingOp uploadOp(long node, int secX, int secY, int secZ) {
        GpuTerrainPendingOp op = new GpuTerrainPendingOp(false, node);
        op.secX = secX;
        op.secY = secY;
        op.secZ = secZ;
        return op;
    }

    @Test
    void urgentNearOpPrependsAheadOfDistantOps() {
        GpuTerrainUploadQueue queue = new GpuTerrainUploadQueue();
        Long2ObjectOpenHashMap<GpuTerrainSectionEntry> sections = new Long2ObjectOpenHashMap<>();

        for (int i = 0; i < 300; i++) {
            queue.pendingOps.add(uploadOp(i + 1L, 100 + i, 4, 0));
        }
        queue.pendingOps.add(uploadOp(999L, 0, 4, 1)); // distSq = 1 <= 4 (urgent)

        queue.drainPendingIntoStaged(sections, 8.0, 72.0, 8.0); // camSec = (0, 4, 0)

        assertEquals(301, queue.stagedCount);
        assertSame(queue.stagedByNode.get(999L), queue.stagedHead);
        assertEquals(999L, queue.stagedHead.sectionNode);
    }

    @Test
    void priorityWindowFindsNearOpBeyondLegacy128Limit() {
        GpuTerrainUploadQueue queue = new GpuTerrainUploadQueue();
        Long2ObjectOpenHashMap<GpuTerrainSectionEntry> sections = new Long2ObjectOpenHashMap<>();

        // Drain with NaN camera so all ops stay in strict FIFO order (near op at index 250).
        for (int i = 0; i < 250; i++) {
            queue.pendingOps.add(uploadOp(i + 1L, 50 + i, 4, 0));
        }
        queue.pendingOps.add(uploadOp(777L, 1, 4, 1)); // distSq = 2 <= 4, well past index 128
        queue.drainPendingIntoStaged(sections, Double.NaN, Double.NaN, Double.NaN);

        int count = queue.preparePriorityWindow(8.0, 72.0, 8.0, 8);
        assertEquals(8, count);
        assertEquals(777L, queue.priorityWindowOps[0].sectionNode);
        assertTrue(queue.isNextUrgent(0));
        assertFalse(queue.isNextUrgent(1));
        queue.clearPriorityWindow(0);
    }

    @Test
    void removeCancelsPrependedUrgentOpCleanly() {
        GpuTerrainUploadQueue queue = new GpuTerrainUploadQueue();
        Long2ObjectOpenHashMap<GpuTerrainSectionEntry> sections = new Long2ObjectOpenHashMap<>();

        queue.pendingOps.add(uploadOp(1L, 40, 4, 40));
        queue.pendingOps.add(uploadOp(2L, 0, 4, 0));
        queue.pendingOps.add(GpuTerrainPendingOp.remove(2L));

        queue.drainPendingIntoStaged(sections, 8.0, 72.0, 8.0);

        assertEquals(1, queue.stagedCount);
        assertNull(queue.stagedByNode.get(2L));
        assertEquals(1L, queue.stagedHead.sectionNode);
        assertEquals(1L, queue.stagedTail.sectionNode);
        assertTrue(queue.deferredRemoveNodes.isEmpty());
    }

    @Test
    void nanCameraFallsBackToFifoAndEmptyPriorityWindow() {
        GpuTerrainUploadQueue queue = new GpuTerrainUploadQueue();
        Long2ObjectOpenHashMap<GpuTerrainSectionEntry> sections = new Long2ObjectOpenHashMap<>();

        queue.pendingOps.add(uploadOp(10L, 50, 0, 50));
        queue.pendingOps.add(uploadOp(20L, 0, 0, 0));
        queue.drainPendingIntoStaged(sections, Double.NaN, Double.NaN, Double.NaN);

        assertEquals(10L, queue.stagedHead.sectionNode);
        assertEquals(20L, queue.stagedTail.sectionNode);
        assertEquals(0, queue.preparePriorityWindow(Double.NaN, 0.0, 0.0, 8));
        assertFalse(queue.isNextUrgent(0));
    }

    @Test
    void resetUploadCameraLeavesHiZPoseIndependent() {
        GpuTerrainResidencyState state = new GpuTerrainResidencyState();
        state.prevCamX = 12.0;
        state.uploadCamX = 24.0;
        state.uploadCamY = 64.0;
        state.uploadCamZ = -8.0;

        state.resetHiZState();
        assertTrue(Double.isNaN(state.prevCamX));
        assertEquals(24.0, state.uploadCamX);

        state.resetUploadCamera();
        assertTrue(Double.isNaN(state.uploadCamX));
        assertTrue(Double.isNaN(state.uploadCamY));
        assertTrue(Double.isNaN(state.uploadCamZ));
    }

    @Test
    void supersedingStagedOpUpdatesPriorityAndKeepsCount() {
        GpuTerrainUploadQueue queue = new GpuTerrainUploadQueue();
        Long2ObjectOpenHashMap<GpuTerrainSectionEntry> sections = new Long2ObjectOpenHashMap<>();

        queue.pendingOps.add(uploadOp(1L, 50, 4, 0));
        queue.pendingOps.add(uploadOp(2L, 60, 4, 0));
        queue.drainPendingIntoStaged(sections, 8.0, 72.0, 8.0);

        // Supersede node 2 with coordinates right next to the camera.
        queue.pendingOps.add(uploadOp(2L, 0, 4, 1));
        queue.drainPendingIntoStaged(sections, 8.0, 72.0, 8.0);

        assertEquals(2, queue.stagedCount);
        assertEquals(2L, queue.stagedHead.sectionNode);
        assertEquals(1L, queue.stagedTail.sectionNode);
    }
}
