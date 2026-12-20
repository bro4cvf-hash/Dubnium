package com.xgdt.dx12.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.BitSet;
import java.util.Set;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;

final class LodSelectiveNbtAndBitSetTest {

    private static byte[] serialize(CompoundTag tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(tag, dos);
        }
        return baos.toByteArray();
    }

    private static CompoundTag readSelective(byte[] bytes) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return SelectiveChunkNbtReader.readChunkSubset(dis);
        }
    }

    @Test
    void retainsRequiredSubsetAndSkipsHeavyTags() throws IOException {
        CompoundTag root = new CompoundTag();
        root.putInt("DataVersion", 4325);
        root.putString("Status", "minecraft:full");
        root.put("entities", new ListTag());
        root.put("block_entities", new ListTag());
        root.put("block_ticks", new ListTag());
        root.put("fluid_ticks", new ListTag());
        root.put("post_processing", new ListTag());
        root.put("structures", new CompoundTag());
        root.put("CarvingMasks", new CompoundTag());

        long[] motionBlocking = {1L, 2L, 3L};
        long[] oceanFloor = {4L, 5L};
        long[] worldSurface = {6L, 7L, 8L};
        long[] ignoredHeightmap = {99L, 100L};
        CompoundTag heightmaps = new CompoundTag();
        heightmaps.putLongArray("MOTION_BLOCKING_NO_LEAVES", motionBlocking);
        heightmaps.putLongArray("OCEAN_FLOOR", oceanFloor);
        heightmaps.putLongArray("WORLD_SURFACE", worldSurface);
        heightmaps.putLongArray("MOTION_BLOCKING", ignoredHeightmap);
        root.put("Heightmaps", heightmaps);

        ListTag sections = new ListTag();

        // Single-entry palette section (no data array)
        CompoundTag s0 = new CompoundTag();
        s0.putByte("Y", (byte) -4);
        s0.putByteArray("BlockLight", new byte[2048]);
        s0.putByteArray("SkyLight", new byte[2048]);
        s0.put("biomes", new CompoundTag());
        CompoundTag bs0 = new CompoundTag();
        ListTag p0 = new ListTag();
        CompoundTag e0 = new CompoundTag();
        e0.putString("Name", "minecraft:stone");
        e0.putInt("ExtraIgnored", 123);
        p0.add(e0);
        bs0.put("palette", p0);
        s0.put("block_states", bs0);
        sections.add(s0);

        // Multi-entry palette section with Properties and data array
        CompoundTag s1 = new CompoundTag();
        s1.putByte("Y", (byte) 4);
        s1.putByteArray("BlockLight", new byte[2048]);
        CompoundTag bs1 = new CompoundTag();
        ListTag p1 = new ListTag();
        CompoundTag e1a = new CompoundTag();
        e1a.putString("Name", "minecraft:air");
        p1.add(e1a);
        CompoundTag e1b = new CompoundTag();
        e1b.putString("Name", "minecraft:oak_stairs");
        CompoundTag props = new CompoundTag();
        props.putString("facing", "east");
        props.putString("half", "top");
        e1b.put("Properties", props);
        p1.add(e1b);
        bs1.put("palette", p1);
        long[] data = {0x123456789ABCDEFL, -42L};
        bs1.putLongArray("data", data);
        s1.put("block_states", bs1);
        sections.add(s1);

        root.put("sections", sections);

        CompoundTag out = readSelective(serialize(root));
        assertNotNull(out);
        assertEquals(Set.of("Heightmaps", "sections"), out.keySet());

        CompoundTag outHm = out.getCompoundOrEmpty("Heightmaps");
        assertEquals(
            Set.of("MOTION_BLOCKING_NO_LEAVES", "OCEAN_FLOOR", "WORLD_SURFACE"),
            outHm.keySet());
        assertArrayEquals(motionBlocking, outHm.getLongArray("MOTION_BLOCKING_NO_LEAVES").orElseThrow());
        assertArrayEquals(oceanFloor, outHm.getLongArray("OCEAN_FLOOR").orElseThrow());
        assertArrayEquals(worldSurface, outHm.getLongArray("WORLD_SURFACE").orElseThrow());

        ListTag outSections = out.getListOrEmpty("sections");
        assertEquals(2, outSections.size());

        CompoundTag os0 = outSections.getCompoundOrEmpty(0);
        assertEquals(Set.of("Y", "block_states"), os0.keySet());
        assertEquals((byte) -4, os0.getByteOr("Y", (byte) 0));
        CompoundTag obs0 = os0.getCompoundOrEmpty("block_states");
        assertEquals(Set.of("palette"), obs0.keySet());
        ListTag op0 = obs0.getListOrEmpty("palette");
        assertEquals(1, op0.size());
        assertEquals(Set.of("Name"), op0.getCompoundOrEmpty(0).keySet());
        assertEquals("minecraft:stone", op0.getCompoundOrEmpty(0).getStringOr("Name", ""));

        CompoundTag os1 = outSections.getCompoundOrEmpty(1);
        assertEquals(Set.of("Y", "block_states"), os1.keySet());
        assertEquals((byte) 4, os1.getByteOr("Y", (byte) 0));
        CompoundTag obs1 = os1.getCompoundOrEmpty("block_states");
        assertEquals(Set.of("palette", "data"), obs1.keySet());
        assertArrayEquals(data, obs1.getLongArray("data").orElseThrow());
        ListTag op1 = obs1.getListOrEmpty("palette");
        assertEquals(2, op1.size());
        CompoundTag oe1b = op1.getCompoundOrEmpty(1);
        assertEquals("minecraft:oak_stairs", oe1b.getStringOr("Name", ""));
        CompoundTag outProps = oe1b.getCompoundOrEmpty("Properties");
        assertEquals(Set.of("facing", "half"), outProps.keySet());
        assertEquals("east", outProps.getStringOr("facing", ""));
        assertEquals("top", outProps.getStringOr("half", ""));
    }

    @Test
    void handlesEdgeCasesCleanly() throws IOException {
        // Empty compound
        CompoundTag empty = readSelective(serialize(new CompoundTag()));
        assertNotNull(empty);
        assertTrue(empty.isEmpty());

        // Missing Heightmaps + empty sections + unknown fields
        CompoundTag root = new CompoundTag();
        root.put("sections", new ListTag());
        root.putString("UnknownString", "skip-me");
        root.putIntArray("UnknownInts", new int[]{1, 2, 3});
        CompoundTag out = readSelective(serialize(root));
        assertNotNull(out);
        assertEquals(Set.of("sections"), out.keySet());
        assertEquals(0, out.getListOrEmpty("sections").size());
    }

    @Test
    void parsesRegionHeaderOccupancyBitSet() {
        ByteBuffer header = ByteBuffer.allocate(4096);
        // local (0, 0) -> index 0: sector 0 (invalid)
        header.putInt(0 * 4, (0 << 8) | 5);
        // local (1, 0) -> index 1: sector 1 (invalid, header area)
        header.putInt(1 * 4, (1 << 8) | 2);
        // local (2, 0) -> index 2: sector 2, count 0 (invalid)
        header.putInt(2 * 4, (2 << 8) | 0);
        // local (3, 0) -> index 3: sector 2, count 1 (valid)
        header.putInt(3 * 4, (2 << 8) | 1);
        // local (31, 31) -> index 1023: sector 100, count 3 (valid)
        int lastIdx = 31 + 31 * 32;
        header.putInt(lastIdx * 4, (100 << 8) | 3);

        BitSet occupancy = SelectiveChunkNbtReader.parseRegionHeaderOccupancy(header);
        assertEquals(0, header.position());
        assertFalse(occupancy.get(0));
        assertFalse(occupancy.get(1));
        assertFalse(occupancy.get(2));
        assertTrue(occupancy.get(3));
        assertTrue(occupancy.get(lastIdx));
        assertEquals(2, occupancy.cardinality());

        assertTrue(SelectiveChunkNbtReader.parseRegionHeaderOccupancy(ByteBuffer.allocate(16)).isEmpty());
    }
}
