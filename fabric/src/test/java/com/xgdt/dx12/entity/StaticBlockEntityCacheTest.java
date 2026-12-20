package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

class StaticBlockEntityCacheTest {

    private static byte[] makeRecord(float m03, float m13, float m23) {
        byte[] buf = new byte[StaticBlockEntityCache.PART_BYTES];
        StaticBlockEntityCache.putFloatLE(buf, StaticBlockEntityCache.OFF_M03, m03);
        StaticBlockEntityCache.putFloatLE(buf, StaticBlockEntityCache.OFF_M13, m13);
        StaticBlockEntityCache.putFloatLE(buf, StaticBlockEntityCache.OFF_M23, m23);
        return buf;
    }

    @Test
    void insertHitMissAndStateInvalidation() {
        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object stateA = new Object();
        Object stateB = new Object();

        assertNull(cache.getMatching(10L, stateA, 240, false, 1));
        assertTrue(cache.put(10L, 1, 64, 2, stateA, 240, false, 1, makeRecord(0.5f, 0.0f, 0.5f), new int[]{0}, 1));
        assertEquals(1, cache.size());

        StaticBlockEntityCache.CachedEntry hit = cache.getMatching(10L, stateA, 240, false, 1);
        assertNotNull(hit);
        assertEquals(1, hit.partCount);

        // State change invalidates entry immediately
        assertNull(cache.getMatching(10L, stateB, 240, false, 1));
        assertEquals(0, cache.size());
    }

    @Test
    void lightXmasAndEpochInvalidation() {
        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object state = new Object();

        // Light change
        cache.put(1L, 0, 64, 0, state, 100, false, 1, makeRecord(0, 0, 0), new int[]{0}, 1);
        assertNull(cache.getMatching(1L, state, 120, false, 1));
        assertEquals(0, cache.size());

        // Xmas flag change
        cache.put(2L, 1, 64, 0, state, 100, false, 1, makeRecord(0, 0, 0), new int[]{0}, 1);
        assertNull(cache.getMatching(2L, state, 100, true, 1));
        assertEquals(0, cache.size());

        // Epoch mismatch
        cache.put(3L, 2, 64, 0, state, 100, false, 1, makeRecord(0, 0, 0), new int[]{0}, 1);
        assertNull(cache.getMatching(3L, state, 100, false, 2));
        assertEquals(0, cache.size());
    }

    @Test
    void chunkEvictionOnlyRemovesTargetChunk() {
        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object state = new Object();

        // Chunk (0, 0)
        cache.put(1L, 3, 64, 4, state, 200, false, 1, makeRecord(0, 0, 0), new int[]{0}, 1);
        cache.put(2L, 15, 65, 15, state, 200, false, 1, makeRecord(0, 0, 0), new int[]{0}, 1);
        // Chunk (1, 0)
        cache.put(3L, 16, 64, 4, state, 200, false, 1, makeRecord(0, 0, 0), new int[]{0}, 1);
        assertEquals(3, cache.size());
        assertEquals(2, cache.getChunkCount());

        assertEquals(2, cache.evictChunk(0, 0));
        assertEquals(1, cache.size());
        assertEquals(1, cache.getChunkCount());
        assertNull(cache.getMatching(1L, state, 200, false, 1));
        assertNull(cache.getMatching(2L, state, 200, false, 1));
        assertNotNull(cache.getMatching(3L, state, 200, false, 1));

        cache.clear();
        assertEquals(0, cache.size());
        assertEquals(0, cache.getChunkCount());
    }

    @Test
    void capacityCapPreventsUnboundedGrowth() {
        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object state = new Object();
        byte[] rec = makeRecord(0, 0, 0);
        int[] passes = new int[]{0};

        for (int i = 0; i < StaticBlockEntityCache.MAX_ENTRIES; i++) {
            assertTrue(cache.put(i, i, 64, 0, state, 200, false, 1, rec, passes, 1));
        }
        assertEquals(StaticBlockEntityCache.MAX_ENTRIES, cache.size());
        assertFalse(cache.put(999999L, 999999, 64, 0, state, 200, false, 1, rec, passes, 1));
        assertEquals(StaticBlockEntityCache.MAX_ENTRIES, cache.size());
    }

    @Test
    void translationOriginRoundTrip() {
        float wx = 123.0f, wy = 68.0f, wz = -45.0f;
        float camX1 = 100.25f, camY1 = 70.5f, camZ1 = -50.75f;
        float localX = 0.5f, localY = 0.0f, localZ = 0.5f;

        float ox1 = wx - camX1, oy1 = wy - camY1, oz1 = wz - camZ1;
        byte[] rec = makeRecord(ox1 + localX, oy1 + localY, oz1 + localZ);
        StaticBlockEntityCache.subtractOrigin(rec, 1, ox1, oy1, oz1);

        assertEquals(localX, StaticBlockEntityCache.getFloatLE(rec, StaticBlockEntityCache.OFF_M03), 1e-4f);
        assertEquals(localY, StaticBlockEntityCache.getFloatLE(rec, StaticBlockEntityCache.OFF_M13), 1e-4f);
        assertEquals(localZ, StaticBlockEntityCache.getFloatLE(rec, StaticBlockEntityCache.OFF_M23), 1e-4f);

        float camX2 = 110.0f, camY2 = 64.0f, camZ2 = -40.0f;
        float ox2 = wx - camX2, oy2 = wy - camY2, oz2 = wz - camZ2;
        assertEquals(ox2 + localX, StaticBlockEntityCache.getFloatLE(rec, StaticBlockEntityCache.OFF_M03) + ox2, 1e-4f);
        assertEquals(oy2 + localY, StaticBlockEntityCache.getFloatLE(rec, StaticBlockEntityCache.OFF_M13) + oy2, 1e-4f);
        assertEquals(oz2 + localZ, StaticBlockEntityCache.getFloatLE(rec, StaticBlockEntityCache.OFF_M23) + oz2, 1e-4f);
    }

    @Test
    void eligibilityPredicatesAndPoseKeys() {
        assertTrue(StaticBlockEntityCache.isChestEligible(true, 0.0f));
        assertFalse(StaticBlockEntityCache.isChestEligible(false, 0.0f));
        assertFalse(StaticBlockEntityCache.isChestEligible(true, 0.1f));

        assertTrue(StaticBlockEntityCache.isShulkerEligible(true, 0.0f));
        assertFalse(StaticBlockEntityCache.isShulkerEligible(false, 0.0f));
        assertFalse(StaticBlockEntityCache.isShulkerEligible(true, 0.2f));

        assertTrue(StaticBlockEntityCache.isBellEligible(false));
        assertFalse(StaticBlockEntityCache.isBellEligible(true));

        assertTrue(StaticBlockEntityCache.isDecoratedPotEligible(false, 0L, 100L));
        assertTrue(StaticBlockEntityCache.isDecoratedPotEligible(true, 0L, 100L));
        assertFalse(StaticBlockEntityCache.isDecoratedPotEligible(true, 90L, 100L));
        assertTrue(StaticBlockEntityCache.isDecoratedPotEligible(true, 80L, 100L));

        assertTrue(StaticBlockEntityCache.isDoubleChestEligible(0.0f, 0.0f));
        assertFalse(StaticBlockEntityCache.isDoubleChestEligible(0.1f, 0.0f));
        assertFalse(StaticBlockEntityCache.isDoubleChestEligible(0.0f, 0.1f));
        assertFalse(StaticBlockEntityCache.isDoubleChestEligible(0.5f, 0.5f));

        assertTrue(StaticBlockEntityCache.isSkullEligible(false, false, 0.0f, 0.0f));
        assertTrue(StaticBlockEntityCache.isSkullEligible(false, false, 10.0f, 10.0f));
        assertFalse(StaticBlockEntityCache.isSkullEligible(false, false, 10.0f, 11.0f));
        assertFalse(StaticBlockEntityCache.isSkullEligible(false, true, 10.0f, 10.0f));
        assertFalse(StaticBlockEntityCache.isSkullEligible(true, false, 0.0f, 0.0f));

        assertEquals(
            StaticBlockEntityCache.packPoseKey(1.0f, 2.0f, -3.0f),
            StaticBlockEntityCache.packPoseKey(1.0f, 2.0f, -3.0f));
        assertEquals(
            StaticBlockEntityCache.packChunkKey(3, -5),
            StaticBlockEntityCache.packChunkKey(3, -5));
    }

    @Test
    void lightKeyMismatchSkipsCommitToPreventThrashing() {
        assertTrue(StaticBlockEntityCache.canCommitLightKey(240, 240));
        assertFalse(StaticBlockEntityCache.canCommitLightKey(240, 200));
        assertFalse(StaticBlockEntityCache.canCommitLightKey(0, 15));
    }

    @Test
    void pendingPoseConsumeOnceTightEpsilonAndStaleFrameRejection() {
        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object state = new Object();
        cache.syncFrameAndEpoch(10L, 1);

        // Stage a pose for frame 10
        cache.stagePendingPoseForTest(
            42L, 1, 64, 2, state, 240, false, 1, 10L,
            StaticBlockEntityCache.TAG_CHEST, 5.0f, 64.0f, 8.0f);

        // Tight epsilon (1e-4f): offset of 5e-4f must be rejected (would have passed old 1e-3f)
        Matrix4f tooFar = new Matrix4f().translation(5.0005f, 64.0f, 8.0f);
        assertFalse(cache.beginModelCapture(tooFar));

        // Exact match succeeds once
        Matrix4f exact = new Matrix4f().translation(5.0f, 64.0f, 8.0f);
        assertTrue(cache.beginModelCapture(exact));
        cache.finishModelCapture(false);

        // Consume-once: second match against same pose must fail
        assertFalse(cache.beginModelCapture(exact));

        // Stale frame entry must be rejected and discarded
        cache.stagePendingPoseForTest(
            43L, 2, 64, 2, state, 240, false, 1, 9L,
            StaticBlockEntityCache.TAG_SHULKER, 6.0f, 64.0f, 8.0f);
        Matrix4f stalePose = new Matrix4f().translation(6.0f, 64.0f, 8.0f);
        assertFalse(cache.beginModelCapture(stalePose));
    }

    @Test
    void evictChunkReleasesCapacityAndEvictOldestWorks() {
        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object state = new Object();
        byte[] rec = makeRecord(0, 0, 0);
        int[] passes = new int[]{0};

        cache.syncFrameAndEpoch(1L, 1);
        for (int i = 0; i < StaticBlockEntityCache.MAX_ENTRIES; i++) {
            assertTrue(cache.put(i, i, 64, 0, state, 200, false, 1, rec, passes, 1));
        }
        assertEquals(StaticBlockEntityCache.MAX_ENTRIES, cache.size());
        assertFalse(cache.put(999999L, 999999, 64, 0, state, 200, false, 1, rec, passes, 1));

        // Evicting chunk (0, 0) removes 16 entries (x = 0..15) and allows new entries again
        assertEquals(16, cache.evictChunk(0, 0));
        assertEquals(StaticBlockEntityCache.MAX_ENTRIES - 16, cache.size());
        assertTrue(cache.put(999999L, 999999, 64, 0, state, 200, false, 1, rec, passes, 1));

        // Access entry 16 on frame 5, then evictOldestEntry should remove an older frame-1 entry
        cache.syncFrameAndEpoch(5L, 1);
        assertNotNull(cache.getMatching(16L, state, 200, false, 1));
        assertTrue(cache.evictOldestEntry());
        assertNotNull(cache.getMatching(16L, state, 200, false, 1));
    }

    @Test
    void finishModelCaptureRejectsZeroOrOverflowParts() {
        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object state = new Object();
        cache.syncFrameAndEpoch(1L, 1);

        // Zero parts discarded
        cache.stagePendingPoseForTest(
            100L, 1, 64, 1, state, 240, false, 1, 1L,
            StaticBlockEntityCache.TAG_BELL, 1.0f, 64.0f, 1.0f);
        assertTrue(cache.beginModelCapture(new Matrix4f().translation(1.0f, 64.0f, 1.0f)));
        cache.finishModelCapture(true);
        assertEquals(0, cache.size());

        // Overflow (> MAX_PARTS_PER_BE) discarded
        cache.stagePendingPoseForTest(
            101L, 2, 64, 1, state, 240, false, 1, 1L,
            StaticBlockEntityCache.TAG_CHEST, 2.0f, 64.0f, 1.0f);
        assertTrue(cache.beginModelCapture(new Matrix4f().translation(2.0f, 64.0f, 1.0f)));
        ByteBuffer part = ByteBuffer.wrap(makeRecord(2.0f, 64.0f, 1.0f));
        for (int i = 0; i <= StaticBlockEntityCache.MAX_PARTS_PER_BE; i++) {
            cache.recordCapturedPart(part, 0, 0);
        }
        cache.finishModelCapture(true);
        assertEquals(0, cache.size());
    }

    @Test
    void skullCaptureRoundTripAndDoubleChestCombinedLightInvalidation() {
        StaticBlockEntityCache cache = new StaticBlockEntityCache();
        Object skullState = new Object();
        cache.syncFrameAndEpoch(3L, 1);

        // Idle non-player skull capture round-trip via TAG_SKULL
        cache.stagePendingPoseForTest(
            200L, 4, 65, -2, skullState, 220, false, 1, 3L,
            StaticBlockEntityCache.TAG_SKULL, 4.5f, 65.0f, -1.5f);
        assertTrue(cache.beginModelCapture(new Matrix4f().translation(4.5f, 65.0f, -1.5f)));
        ByteBuffer skullPart = ByteBuffer.wrap(makeRecord(4.5f, 65.0f, -1.5f));
        cache.recordCapturedPart(skullPart, 0, 0);
        cache.finishModelCapture(true);

        assertEquals(1, cache.size());
        assertNotNull(cache.getMatching(200L, skullState, 220, false, 1));

        // Double chest combined light change (e.g., neighbor half brightened) invalidates cached entry
        Object chestState = new Object();
        int combinedLightInitial = 0x00500020;
        int combinedLightNeighborBrighter = 0x005000E0;
        assertTrue(cache.put(
            201L, 10, 64, 10, chestState, combinedLightInitial, false, 1,
            makeRecord(0.5f, 0.0f, 0.5f), new int[]{0}, 1));
        assertNotNull(cache.getMatching(201L, chestState, combinedLightInitial, false, 1));
        assertNull(cache.getMatching(201L, chestState, combinedLightNeighborBrighter, false, 1));
    }
}
