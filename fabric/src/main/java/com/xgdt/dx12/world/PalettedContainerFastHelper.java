package com.xgdt.dx12.world;

import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;

/**
 * Pure/minimal helpers for {@code PalettedContainerFastMixin}.
 *
 * <p>Provides:
 * <ul>
 *   <li>A {@link ThreadLocal} {@code int[4096]} scratch buffer for
 *       {@code PalettedContainer.reencodeContents}, avoiding repeated 16 KB
 *       allocations during chunk saves and reads.</li>
 *   <li>Bit-exact {@code SimpleBitStorage.get(int)} extraction without
 *       {@code Validate.inclusiveBetween} overhead on in-bounds indices.</li>
 *   <li>Bounds/null-checked array lookup helper for {@code LinearPalette} and
 *       {@code HashMapPalette} fast paths, returning {@code null} on any
 *       abnormal case so the caller falls back to vanilla exception paths.</li>
 * </ul>
 */
public final class PalettedContainerFastHelper {
    public static final int SECTION_ENTRY_COUNT = 4096;

    private static final ThreadLocal<int[]> REENCODE_BUFFER =
        ThreadLocal.withInitial(() -> new int[SECTION_ENTRY_COUNT]);

    private PalettedContainerFastHelper() {
    }

    /**
     * Re-encodes {@code storage} from {@code oldPalette} into {@code newPalette}.
     * Reuses a thread-local {@code int[4096]} buffer when {@code storage.getSize() == 4096};
     * both vanilla callers ({@code pack} and {@code read}) immediately copy the returned
     * array into {@code new SimpleBitStorage(bits, size, raw)} and never retain it.
     */
    public static <T> int[] reencodeContents(
            BitStorage storage,
            Palette<T> oldPalette,
            Palette<T> newPalette) {
        int size = storage.getSize();
        int[] raw = (size == SECTION_ENTRY_COUNT) ? REENCODE_BUFFER.get() : new int[size];
        storage.unpack(raw);
        PaletteResize<T> noResize = PaletteResize.noResizeExpected();
        int lastOld = -1;
        int lastNew = -1;
        for (int i = 0; i < raw.length; i++) {
            int oldId = raw[i];
            if (oldId != lastOld) {
                lastOld = oldId;
                lastNew = newPalette.idFor(oldPalette.valueFor(oldId), noResize);
            }
            raw[i] = lastNew;
        }
        return raw;
    }

    /**
     * Extracts the packed palette id at {@code index} using the exact same
     * magic-multiply division and shift/mask math as vanilla
     * {@code SimpleBitStorage#get(int)}.
     *
     * @return the extracted id in {@code [0, mask]}, or {@code -1} if
     *         {@code index} is out of {@code [0, size - 1]} so the caller
     *         can delegate to vanilla {@code storage.get(index)} for exact
     *         exception handling.
     */
    public static int extractBitStorageIndex(
            long[] data,
            int bits,
            long mask,
            int size,
            int valuesPerLong,
            int divideMul,
            int divideAdd,
            int divideShift,
            int index) {
        if (index < 0 || index >= size) {
            return -1;
        }
        long mul = Integer.toUnsignedLong(divideMul);
        long add = Integer.toUnsignedLong(divideAdd);
        int cell = (int) ((((long) index * mul + add) >>> 32) >>> divideShift);
        long word = data[cell];
        int bitOffset = (index - cell * valuesPerLong) * bits;
        return (int) ((word >>> bitOffset) & mask);
    }

    /**
     * Looks up {@code id} in {@code values[0..validLen-1]}.
     *
     * @return the non-null entry, or {@code null} if {@code id} is out of
     *         range or the slot is {@code null} so the caller falls back to
     *         vanilla {@code palette.valueFor(id)} (preserving
     *         {@code MissingPaletteEntryException}).
     */
    @SuppressWarnings("unchecked")
    public static <T> T fastGetFromArray(Object[] values, int validLen, int id) {
        if (id >= 0 && id < validLen) {
            return (T) values[id];
        }
        return null;
    }

    /**
     * Returns the {@link ThreadLocal} scratch buffer for unit testing only.
     */
    static int[] borrowReencodeBufferForTest(int size) {
        return (size == SECTION_ENTRY_COUNT) ? REENCODE_BUFFER.get() : new int[size];
    }
}
