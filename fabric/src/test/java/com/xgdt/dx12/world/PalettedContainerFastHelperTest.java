package com.xgdt.dx12.world;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import net.minecraft.core.IdMap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.SingleValuePalette;
import org.junit.jupiter.api.Test;

class PalettedContainerFastHelperTest {

    @Test
    void bitStorageExtractionMatchesVanillaAcrossBitWidths() throws Exception {
        int[] widths = {4, 8, 15};
        int size = 4096;
        Random rng = new Random(20261221L);
        for (int bits : widths) {
            int maxVal = (1 << bits) - 1;
            int[] values = new int[size];
            for (int i = 0; i < size; i++) {
                values[i] = rng.nextInt(maxVal + 1);
            }
            SimpleBitStorage storage = new SimpleBitStorage(bits, size, values);
            long[] data = getField(storage, "data", long[].class);
            long mask = getField(storage, "mask", Long.class);
            int valuesPerLong = getField(storage, "valuesPerLong", Integer.class);
            int divideMul = getField(storage, "divideMul", Integer.class);
            int divideAdd = getField(storage, "divideAdd", Integer.class);
            int divideShift = getField(storage, "divideShift", Integer.class);

            for (int i = 0; i < size; i++) {
                int expected = storage.get(i);
                int actual = PalettedContainerFastHelper.extractBitStorageIndex(
                    data, bits, mask, size, valuesPerLong, divideMul, divideAdd, divideShift, i);
                assertEquals(expected, actual, "Mismatch at bits=" + bits + " index=" + i);
            }
            // Out-of-bounds must return -1 so caller delegates to vanilla Validate.inclusiveBetween.
            assertEquals(-1, PalettedContainerFastHelper.extractBitStorageIndex(
                data, bits, mask, size, valuesPerLong, divideMul, divideAdd, divideShift, -1));
            assertEquals(-1, PalettedContainerFastHelper.extractBitStorageIndex(
                data, bits, mask, size, valuesPerLong, divideMul, divideAdd, divideShift, size));
        }
    }

    @Test
    void zeroBitStorageSizeAndFallback() {
        ZeroBitStorage z = new ZeroBitStorage(4096);
        assertEquals(0, z.get(0));
        assertEquals(0, z.get(4095));
        assertEquals(-1, PalettedContainerFastHelper.extractBitStorageIndex(
            ZeroBitStorage.RAW, 0, 0L, z.getSize(), 64, 0, 0, 0, -1));
    }

    @Test
    void fastGetFromArrayHandlesBoundsAndNulls() {
        Object[] arr = {"a", "b", null, "d"};
        assertEquals("a", PalettedContainerFastHelper.fastGetFromArray(arr, 3, 0));
        assertEquals("b", PalettedContainerFastHelper.fastGetFromArray(arr, 3, 1));
        assertNull(PalettedContainerFastHelper.fastGetFromArray(arr, 3, 2));
        assertNull(PalettedContainerFastHelper.fastGetFromArray(arr, 3, 3));
        assertNull(PalettedContainerFastHelper.fastGetFromArray(arr, 3, -1));
    }

    @Test
    void reencodeContentsReuses4096BufferAndPreservesMapping() {
        int[] first = PalettedContainerFastHelper.borrowReencodeBufferForTest(4096);
        int[] second = PalettedContainerFastHelper.borrowReencodeBufferForTest(4096);
        assertSame(first, second);

        int[] otherA = PalettedContainerFastHelper.borrowReencodeBufferForTest(64);
        int[] otherB = PalettedContainerFastHelper.borrowReencodeBufferForTest(64);
        assertNotSame(otherA, otherB);

        // SingleValuePalette -> HashMapPalette
        SingleValuePalette<String> single = new SingleValuePalette<>(List.of("air"));
        HashMapPalette<String> dstSingle = new HashMapPalette<>(4);
        int[] outSingle = PalettedContainerFastHelper.reencodeContents(
            new ZeroBitStorage(4096), single, dstSingle);
        assertSame(first, outSingle);
        assertEquals("air", dstSingle.valueFor(outSingle[0]));
        assertEquals("air", dstSingle.valueFor(outSingle[4095]));

        // LinearPalette -> HashMapPalette
        List<String> entries = List.of("stone", "dirt", "grass", "sand");
        Palette<String> linear = LinearPalette.create(4, entries);
        int[] srcIds = new int[4096];
        for (int i = 0; i < srcIds.length; i++) {
            srcIds[i] = i % entries.size();
        }
        SimpleBitStorage srcStorage = new SimpleBitStorage(4, 4096, srcIds);
        HashMapPalette<String> dstLinear = new HashMapPalette<>(4);
        int[] outLinear = PalettedContainerFastHelper.reencodeContents(srcStorage, linear, dstLinear);
        assertSame(first, outLinear);
        for (int i = 0; i < 4096; i++) {
            assertEquals(entries.get(srcIds[i]), dstLinear.valueFor(outLinear[i]));
        }

        // HashMapPalette -> GlobalPalette
        List<String> globalList = new ArrayList<>(Arrays.asList("a", "b", "c", "d", "e"));
        IdMap<String> idMap = new SimpleStringIdMap(globalList);
        GlobalPalette<String> global = new GlobalPalette<>(idMap);
        HashMapPalette<String> srcHash = new HashMapPalette<>(4, List.of("e", "b", "a"));
        int[] hashSrcIds = new int[64];
        for (int i = 0; i < hashSrcIds.length; i++) {
            hashSrcIds[i] = i % 3;
        }
        SimpleBitStorage hashStorage = new SimpleBitStorage(4, 64, hashSrcIds);
        int[] expected = new int[64];
        for (int i = 0; i < 64; i++) {
            expected[i] = idMap.getId(srcHash.valueFor(hashSrcIds[i]));
        }
        int[] actual = PalettedContainerFastHelper.reencodeContents(hashStorage, srcHash, global);
        assertArrayEquals(expected, actual);
    }

    @SuppressWarnings("unchecked")
    private static <V> V getField(Object target, String name, Class<V> type) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (V) f.get(target);
    }

    private static final class SimpleStringIdMap implements IdMap<String> {
        private final List<String> items;

        SimpleStringIdMap(List<String> items) {
            this.items = items;
        }

        @Override
        public int getId(String value) {
            return items.indexOf(value);
        }

        @Override
        public String byId(int id) {
            return (id >= 0 && id < items.size()) ? items.get(id) : null;
        }

        @Override
        public int size() {
            return items.size();
        }

        @Override
        public Iterator<String> iterator() {
            return items.iterator();
        }
    }
}
