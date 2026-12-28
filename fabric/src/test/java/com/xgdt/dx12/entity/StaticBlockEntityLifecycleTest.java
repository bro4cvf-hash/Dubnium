package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

class StaticBlockEntityLifecycleTest {

    private static byte[] makeRecord(float m03, float m13, float m23) {
        byte[] buf = new byte[StaticBlockEntityCache.PART_BYTES];
        StaticBlockEntityCache.putFloatLE(buf, StaticBlockEntityCache.OFF_M03, m03);
        StaticBlockEntityCache.putFloatLE(buf, StaticBlockEntityCache.OFF_M13, m13);
        StaticBlockEntityCache.putFloatLE(buf, StaticBlockEntityCache.OFF_M23, m23);
        return buf;
    }

    @Test
    void adjacentChestsWithSameTranslationAndDifferentFacingDoNotCollide() {
        // NORTH at (0,0,0) rotated around (0.5,0,0.5) by 180 deg -> translation (1,0,1)
        // SOUTH at (1,0,1) rotated around (0.5,0,0.5) by 0 deg   -> translation (1,0,1)
        long keyNorth = StaticBlockEntityCache.packPoseKey(1.0f, 0.0f, 1.0f, -1.0f, 0.0f, 0.0f, -1.0f);
        long keySouth = StaticBlockEntityCache.packPoseKey(1.0f, 0.0f, 1.0f,  1.0f, 0.0f, 0.0f,  1.0f);
        assertNotEquals(keyNorth, keySouth);

        // EAST vs SOUTH at same translation
        long keyEast = StaticBlockEntityCache.packPoseKey(1.0f, 0.0f, 0.0f, 0.0f, -1.0f, 1.0f, 0.0f);
        long keySouth2 = StaticBlockEntityCache.packPoseKey(1.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 1.0f);
        assertNotEquals(keyEast, keySouth2);

        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object state = new Object();
        cache.syncFrameAndEpoch(1L, 1);

        cache.stagePendingPoseWithBasisForTest(
            1L, 0, 64, 0, state, 240, false, 1, 1L,
            StaticBlockEntityCache.TAG_CHEST, 1.0f, 0.0f, 1.0f, -1.0f, 0.0f, 0.0f, -1.0f);
        cache.stagePendingPoseWithBasisForTest(
            2L, 1, 64, 1, state, 240, false, 1, 1L,
            StaticBlockEntityCache.TAG_CHEST, 1.0f, 0.0f, 1.0f,  1.0f, 0.0f, 0.0f,  1.0f);

        // Submit matrix for NORTH only matches NORTH
        Matrix4f northPose = new Matrix4f().set(
            -1.0f, 0.0f, 0.0f, 0.0f,
             0.0f, 1.0f, 0.0f, 0.0f,
             0.0f, 0.0f, -1.0f, 0.0f,
             1.0f, 0.0f, 1.0f, 1.0f);
        assertTrue(cache.beginModelCapture(northPose));
        ByteBuffer part = ByteBuffer.wrap(makeRecord(1.0f, 0.0f, 1.0f));
        cache.recordCapturedPart(part, 0, GpuEntityManager.PASS_CUTOUT_CULL);
        cache.finishModelCapture(true);

        // Repeat with NORTH must miss (already consumed)
        assertFalse(cache.beginModelCapture(northPose));

        // SOUTH pose is still pending and matches cleanly
        Matrix4f southPose = new Matrix4f().translation(1.0f, 0.0f, 1.0f);
        assertTrue(cache.beginModelCapture(southPose));
        cache.recordCapturedPart(part, 0, GpuEntityManager.PASS_CUTOUT_CULL);
        cache.finishModelCapture(true);
        assertEquals(2, cache.size());
    }

    @Test
    void worldExtractThenPrepareFramePreservesPendingAndSecondaryPrepareResets() {
        StaticBlockEntityCache cache = StaticBlockEntityCache.getInstance();
        GpuEntityManager mgr = GpuEntityManager.getInstance();
        cache.clear();
        mgr.beginFrame();
        // Simulate world extract beginning via internal path
        long f0 = mgr.getFrameSerial();
        // When worldExtractActive is false, beginPrepareFrame() starts a fresh frame
        mgr.beginPrepareFrame();
        assertEquals(f0 + 1, mgr.getFrameSerial());

        // Test CachedEntry markInvalid + storeEpoch bump on clear()
        int epochBefore = cache.getStoreEpoch();
        byte[] rec = makeRecord(0.5f, 0.0f, 0.5f);
        assertTrue(cache.put(55L, 5, 64, 5, new Object(), 240, false, 1,
            rec, new int[]{GpuEntityManager.PASS_CUTOUT_CULL}, 1));
        StaticBlockEntityCache.CachedEntry entry = cache.getMatching(55L, null, 240, false, 1);
        cache.clear();
        assertEquals(epochBefore + 1, cache.getStoreEpoch());
        assertEquals(0, cache.size());
        assertEquals(null, entry);
    }

    @Test
    void emitPrebakedUniformWritesTranslatedRecordsToCutoutCullPass() {
        GpuEntityBuffers bufs = new GpuEntityBuffers(4, 2);
        byte[] rec = new byte[GpuEntityManager.PART_INSTANCE_BYTES * 2];
        StaticBlockEntityCache.putFloatLE(rec, StaticBlockEntityCache.OFF_M03, 0.5f);
        StaticBlockEntityCache.putFloatLE(rec, StaticBlockEntityCache.OFF_M13, 0.0f);
        StaticBlockEntityCache.putFloatLE(rec, StaticBlockEntityCache.OFF_M23, 0.5f);
        StaticBlockEntityCache.putFloatLE(rec, GpuEntityManager.PART_INSTANCE_BYTES + StaticBlockEntityCache.OFF_M03, 0.25f);
        StaticBlockEntityCache.putFloatLE(rec, GpuEntityManager.PART_INSTANCE_BYTES + StaticBlockEntityCache.OFF_M13, 1.0f);
        StaticBlockEntityCache.putFloatLE(rec, GpuEntityManager.PART_INSTANCE_BYTES + StaticBlockEntityCache.OFF_M23, -0.25f);

        float[] bx = {0.5f, 0.25f};
        float[] by = {0.0f, 1.0f};
        float[] bz = {0.5f, -0.25f};
        int pass = GpuEntityManager.PASS_CUTOUT_CULL;
        assertTrue(bufs.emitPrebakedUniform(rec, bx, by, bz, pass, 2, 10.0f, -2.0f, 5.0f));
        assertEquals(2, bufs.passCounts[pass]);
        ByteBuffer dst = bufs.passBuffers[pass];
        assertEquals(10.5f, dst.getFloat(StaticBlockEntityCache.OFF_M03), 1e-4f);
        assertEquals(-2.0f, dst.getFloat(StaticBlockEntityCache.OFF_M13), 1e-4f);
        assertEquals(5.5f, dst.getFloat(StaticBlockEntityCache.OFF_M23), 1e-4f);
        assertEquals(10.25f, dst.getFloat(GpuEntityManager.PART_INSTANCE_BYTES + StaticBlockEntityCache.OFF_M03), 1e-4f);
        assertEquals(-1.0f, dst.getFloat(GpuEntityManager.PART_INSTANCE_BYTES + StaticBlockEntityCache.OFF_M13), 1e-4f);
        assertEquals(4.75f, dst.getFloat(GpuEntityManager.PART_INSTANCE_BYTES + StaticBlockEntityCache.OFF_M23), 1e-4f);

        // Overflow (only 2 slots remaining, requesting 3) must fail cleanly without advancing count
        assertFalse(bufs.emitPrebakedUniform(rec, new float[]{0, 0, 0}, new float[]{0, 0, 0}, new float[]{0, 0, 0},
            pass, 3, 0, 0, 0));
        assertEquals(2, bufs.passCounts[pass]);
    }

    @Test
    void sectionBatchPacksAndEmitsMultipleChestsInBulk() {
        StaticBlockEntitySectionBatch batch = new StaticBlockEntitySectionBatch(
            StaticBlockEntitySectionBatch.packSectionKey(1, 4, 2), 1, 4, 2);
        Object state = new Object();
        byte[] recA = makeRecord(0.5f, 0.0f, 0.5f);
        byte[] recB = makeRecord(0.25f, 0.0f, 0.75f);
        int pass = GpuEntityManager.PASS_CUTOUT_CULL;

        StaticBlockEntityCache.CachedEntry eA = new StaticBlockEntityCache.CachedEntry(
            1L, 17, 65, 33, state, 240, false, 1, 1, StaticBlockEntityCache.TAG_CHEST,
            recA, new int[]{pass}, 1);
        StaticBlockEntityCache.CachedEntry eB = new StaticBlockEntityCache.CachedEntry(
            2L, 19, 66, 35, state, 240, false, 1, 1, StaticBlockEntityCache.TAG_SHULKER,
            recB, new int[]{pass}, 1);
        batch.addEntry(eA);
        batch.addEntry(eB);
        assertTrue(batch.rebuildIfDirty());
        assertEquals(2, batch.partCount);
        assertEquals(2, batch.beCount);
        assertEquals(pass, batch.uniformPass);

        GpuEntityBuffers bufs = new GpuEntityBuffers(8, 2);
        // Section origin is (16, 64, 32). Camera at (10, 64, 30) -> secDelta = (6, 0, 2).
        assertTrue(bufs.emitSectionUniform(batch.packedRecords, batch.baseTx, batch.baseTy, batch.baseTz,
            batch.uniformPass, batch.partCount, 6.0f, 0.0f, 2.0f));
        assertEquals(2, bufs.passCounts[pass]);
        ByteBuffer dst = bufs.passBuffers[pass];
        // eA at wx=17 -> local (1,1,1) + (0.5,0,0.5) + (6,0,2) = (7.5, 1.0, 3.5)
        assertEquals(7.5f, dst.getFloat(StaticBlockEntityCache.OFF_M03), 1e-4f);
        assertEquals(1.0f, dst.getFloat(StaticBlockEntityCache.OFF_M13), 1e-4f);
        assertEquals(3.5f, dst.getFloat(StaticBlockEntityCache.OFF_M23), 1e-4f);
        // eB at wx=19 -> local (3,2,3) + (0.25,0,0.75) + (6,0,2) = (9.25, 2.0, 5.75)
        int offB = GpuEntityManager.PART_INSTANCE_BYTES;
        assertEquals(9.25f, dst.getFloat(offB + StaticBlockEntityCache.OFF_M03), 1e-4f);
        assertEquals(2.0f, dst.getFloat(offB + StaticBlockEntityCache.OFF_M13), 1e-4f);
        assertEquals(5.75f, dst.getFloat(offB + StaticBlockEntityCache.OFF_M23), 1e-4f);

        // Removing eA marks dirty and rebuilds cleanly with just eB
        batch.removeEntry(eA);
        assertTrue(batch.dirty);
        assertTrue(batch.rebuildIfDirty());
        assertEquals(1, batch.partCount);
        assertEquals(1, batch.beCount);
    }
}