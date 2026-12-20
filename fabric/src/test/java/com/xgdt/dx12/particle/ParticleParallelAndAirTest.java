package com.xgdt.dx12.particle;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Pure JUnit 5 unit tests for {@link ParticleParallelExtract} and
 * {@link ParticleAirCollision#computeSweptSectionBounds} (no Minecraft bootstrap required).
 */
class ParticleParallelAndAirTest {

    @Test
    void clampWorkersMatchesCoreBounds() {
        assertEquals(0, ParticleParallelExtract.clampWorkers(1));
        assertEquals(0, ParticleParallelExtract.clampWorkers(2));
        assertEquals(1, ParticleParallelExtract.clampWorkers(3));
        assertEquals(2, ParticleParallelExtract.clampWorkers(4));
        assertEquals(6, ParticleParallelExtract.clampWorkers(8));
        assertEquals(6, ParticleParallelExtract.clampWorkers(32));
    }

    @Test
    void vanillaOnlyChecksClassPrefixAndRejectsNullOrCustom() {
        assertFalse(ParticleParallelExtract.vanillaOnly((Object[]) null));
        assertFalse(ParticleParallelExtract.vanillaOnly(new Object[0]));
        assertFalse(ParticleParallelExtract.vanillaOnly(List.of()));

        assertTrue(ParticleParallelExtract.vanillaOnlyClassName("net.minecraft.client.particle.SmokeParticle"));
        assertTrue(ParticleParallelExtract.vanillaOnlyClassName("net.minecraft.client.particle.FlameParticle"));
        assertFalse(ParticleParallelExtract.vanillaOnlyClassName("com.example.CustomParticle"));
        assertFalse(ParticleParallelExtract.vanillaOnlyClassName("net.minecraftx.SpoofParticle"));
        assertFalse(ParticleParallelExtract.vanillaOnlyClassName(null));

        assertFalse(ParticleParallelExtract.vanillaOnly(new Object[] { "not-vanilla" }));
        assertFalse(ParticleParallelExtract.vanillaOnly(new Object[] { null }));
        assertFalse(ParticleParallelExtract.vanillaOnly(List.of(new Object())));
    }

    @Test
    void chunkSplittingCapsAtMaxChunks() {
        assertEquals(ParticleParallelExtract.CHUNK_SIZE, ParticleParallelExtract.computeChunkSize(0));
        assertEquals(512, ParticleParallelExtract.computeChunkSize(512));
        assertEquals(512, ParticleParallelExtract.computeChunkSize(1024));
        assertEquals(2, ParticleParallelExtract.computeChunkCount(1024, ParticleParallelExtract.computeChunkSize(1024)));

        int maxExact = ParticleParallelExtract.CHUNK_SIZE * ParticleParallelExtract.MAX_CHUNKS;
        assertEquals(512, ParticleParallelExtract.computeChunkSize(maxExact));
        assertEquals(32, ParticleParallelExtract.computeChunkCount(maxExact, 512));

        int huge = 50000;
        int hugeChunk = ParticleParallelExtract.computeChunkSize(huge);
        int hugeCount = ParticleParallelExtract.computeChunkCount(huge, hugeChunk);
        assertTrue(hugeChunk >= ParticleParallelExtract.CHUNK_SIZE);
        assertTrue(hugeCount <= ParticleParallelExtract.MAX_CHUNKS);
        assertTrue(hugeCount * hugeChunk >= huge);
    }

    @Test
    void workStealingRunsEveryChunkExactlyOnceSequentially() {
        int chunks = 17;
        int[] hits = new int[chunks];
        ParticleParallelExtract.executeWorkStealing(chunks, 0, i -> hits[i]++);
        for (int i = 0; i < chunks; i++) {
            assertEquals(1, hits[i], "chunk " + i + " should execute exactly once");
        }
    }

    @Test
    void workStealingRunsEveryChunkExactlyOnceInParallel() {
        int chunks = 32;
        AtomicInteger[] hits = new AtomicInteger[chunks];
        for (int i = 0; i < chunks; i++) {
            hits[i] = new AtomicInteger();
        }
        AtomicInteger sum = new AtomicInteger();

        ParticleParallelExtract.executeWorkStealing(chunks, 4, i -> {
            hits[i].incrementAndGet();
            sum.addAndGet(i);
        });

        for (int i = 0; i < chunks; i++) {
            assertEquals(1, hits[i].get(), "chunk " + i + " should execute exactly once");
        }
        assertEquals(chunks * (chunks - 1) / 2, sum.get());
    }

    @Test
    void sweptSectionBoundsIncludeEpsilonAndMotion() {
        int[] out = new int[6];

        // Strictly inside section (0, 4, 0)
        ParticleAirCollision.computeSweptSectionBounds(
            1.0, 65.0, 1.0,
            1.2, 65.2, 1.2,
            0.1, -0.2, 0.3,
            out
        );
        assertArrayEquals(new int[] { 0, 4, 0, 0, 4, 0 }, out);

        // Exactly on section boundary 16.0: EPSILON expands into adjacent section -1 and +1
        ParticleAirCollision.computeSweptSectionBounds(
            16.0, 64.0, 0.0,
            16.1, 64.1, 0.1,
            0.0, 0.0, 0.0,
            out
        );
        assertArrayEquals(new int[] { 0, 3, -1, 1, 4, 0 }, out);

        // Negative motion crossing into section (-1, 3, -1)
        ParticleAirCollision.computeSweptSectionBounds(
            0.2, 64.2, 0.2,
            0.4, 64.4, 0.4,
            -0.5, -0.5, -0.5,
            out
        );
        assertArrayEquals(new int[] { -1, 3, -1, 0, 4, 0 }, out);
    }
}
