package com.xgdt.dx12.lod;

import com.xgdt.dx12.lod.LodRegionCache.ChunkColumns;
import com.xgdt.dx12.lod.LodRegionCache.VoxelChunk;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * {@link LodRegionCache} 的 NBT → {@link VoxelChunk} / {@link ChunkColumns} 解码器。
 */
final class LodChunkDecoder {

    /** 高度图每区块的列数（16 × 16）。 */
    static final int COLUMNS = 256;
    /** 单个 section 的方块数（16 × 16 × 16）。 */
    private static final int SECTION_VOLUME = 4096;
    /** 单列无数据标记。 */
    static final short UNAVAILABLE = Short.MIN_VALUE;
    /** 整个区块不可用的标记（用空数组区分，避免为每列存一份哨兵）。 */
    static final ChunkColumns MISSING = new ChunkColumns(new short[0], new int[0]);

    private LodChunkDecoder() {
    }

    /** 把区块 NBT 展开成整块调色板下标数组。 */
    static VoxelChunk voxelFromTag(CompoundTag tag, int minY, int height) {
        int sections = height / 16;
        short[] blocks = new short[16 * 16 * height];
        int[] palette = new int[256];
        String[] paletteNames = new String[256];
        byte[] paletteShapes = new byte[256];
        palette[0] = -1;
        paletteNames[0] = null;
        int paletteSize = 1;
        Map<String, Integer> nameToIndex = new HashMap<>();

        ListTag list = tag.getListOrEmpty("sections");
        int topY = minY;
        for (int s = 0; s < list.size(); s++) {
            CompoundTag section = list.getCompoundOrEmpty(s);
            int sectionY = section.getByteOr("Y", (byte) 0) - Math.floorDiv(minY, 16);
            if (sectionY < 0 || sectionY >= sections) {
                continue;
            }
            SectionData data = buildSection(section);
            if (data == null) {
                continue;
            }
            int[] remap = new int[data.paletteColors.length];
            for (int p = 0; p < remap.length; p++) {
                int color = data.paletteColors[p];
                String name = p < data.paletteNames.length ? data.paletteNames[p] : null;
                if (color == -1 || !data.paletteSolid[p]) {
                    remap[p] = 0;
                    continue;
                }
                byte shape = p < data.paletteShapes.length
                    ? data.paletteShapes[p] : LodVoxelMesher.SHAPE_CUBE;
                String key = name == null || shape == LodVoxelMesher.SHAPE_CUBE
                    ? name : name + "#" + shape;
                int found = -1;
                if (key != null) {
                    Integer cached = nameToIndex.get(key);
                    if (cached != null) {
                        found = cached;
                    }
                }
                if (found < 0) {
                    if (paletteSize == palette.length) {
                        int newCap = paletteSize * 2;
                        palette = Arrays.copyOf(palette, newCap);
                        paletteNames = Arrays.copyOf(paletteNames, newCap);
                        paletteShapes = Arrays.copyOf(paletteShapes, newCap);
                    }
                    found = paletteSize;
                    palette[paletteSize] = color;
                    paletteNames[paletteSize] = name;
                    paletteShapes[paletteSize] = shape;
                    if (key != null) {
                        nameToIndex.put(key, paletteSize);
                    }
                    paletteSize++;
                }
                remap[p] = found;
            }
            int base = sectionY * 16;
            for (int i = 0; i < SECTION_VOLUME; i++) {
                int index = data.storage == null ? 0 : data.storage.get(i);
                int mapped = index >= 0 && index < remap.length ? remap[index] : 0;
                if (mapped == 0) {
                    continue;
                }
                int y = i >> 8;
                int z = (i >> 4) & 15;
                int x = i & 15;
                blocks[((base + y) * 16 + z) * 16 + x] = (short) mapped;
                int absoluteY = minY + base + y;
                if (absoluteY > topY) {
                    topY = absoluteY;
                }
            }
        }
        if (topY <= minY) {
            Optional<long[]> heightmap = surfaceHeightmap(tag);
            if (heightmap.isPresent()) {
                for (long bits : heightmap.get()) {
                    if (bits != 0L) {
                        return null;
                    }
                }
            }
        }
        return new VoxelChunk(minY, height, topY,
            Arrays.copyOf(palette, paletteSize),
            Arrays.copyOf(paletteNames, paletteSize),
            Arrays.copyOf(paletteShapes, paletteSize),
            blocks);
    }

    /** 取「地表」高度图，优先 {@code MOTION_BLOCKING_NO_LEAVES}。 */
    static Optional<long[]> surfaceHeightmap(CompoundTag tag) {
        CompoundTag heightmaps = tag.getCompoundOrEmpty("Heightmaps");
        Optional<long[]> heights = heightmaps.getLongArray(
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.getSerializationKey());
        if (heights.isEmpty()) {
            heights = heightmaps.getLongArray(Heightmap.Types.OCEAN_FLOOR.getSerializationKey());
        }
        if (heights.isEmpty()) {
            heights = heightmaps.getLongArray(Heightmap.Types.WORLD_SURFACE.getSerializationKey());
        }
        return heights;
    }

    /** 解包高度图：每位表示「最高方块 + 1 − minY」，即该列首个空气方块的 y。 */
    static short[] unpack(long[] data, int minY, int bits) {
        if (bits <= 0 || bits > 32) {
            return MISSING.heights();
        }
        int valuesPerLong = 64 / bits;
        if (data.length != (COLUMNS + valuesPerLong - 1) / valuesPerLong) {
            return MISSING.heights();
        }
        SimpleBitStorage storage;
        try {
            storage = new SimpleBitStorage(bits, COLUMNS, data);
        } catch (Throwable t) {
            return MISSING.heights();
        }
        short[] result = new short[COLUMNS];
        for (int i = 0; i < COLUMNS; i++) {
            int stored = storage.get(i);
            int top = stored + minY;
            result[i] = stored > 0 ? (short) top : UNAVAILABLE;
        }
        return result;
    }

    /** 一次遍历算出每列的地表色，并把树干列的高度压回地面。 */
    static int[] decodeColumns(ListTag sections, short[] heights) {
        int[] colors = new int[COLUMNS];
        Arrays.fill(colors, -1);
        if (sections == null || sections.size() == 0) {
            return colors;
        }
        Map<Integer, SectionData> decoded = new HashMap<>();
        for (int i = 0; i < COLUMNS; i++) {
            stripLogsAt(decoded, sections, heights, i);
            int surface = heights[i];
            if (surface == UNAVAILABLE) {
                continue;
            }
            int y = surface - 1;
            SectionData data = decoded.computeIfAbsent(Math.floorDiv(y, 16),
                sectionY -> findSection(sections, sectionY));
            if (data == null) {
                continue;
            }
            int color = data.colorAt(y & 15, i & 15, i >> 4);
            if (color == -1) {
                for (int probe = (y & 15) - 1; probe >= 0 && color == -1; probe--) {
                    color = data.colorAt(probe, i & 15, i >> 4);
                }
            }
            colors[i] = color;
        }
        return colors;
    }

    /** 从完整方块数据反推 256 列的地表高度与颜色，供没有 {@code Heightmaps} 的区块兜底。 */
    static ChunkColumns columnsFromVoxel(VoxelChunk chunk) {
        short[] heights = new short[COLUMNS];
        int[] colors = new int[COLUMNS];
        int minY = chunk.minY();
        int topY = chunk.topY();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int index = x + z * 16;
                int color = -1;
                int y = topY;
                for (; y >= minY; y--) {
                    int c = chunk.color(x, y, z);
                    if (c != -1) {
                        color = c;
                        break;
                    }
                }
                if (color == -1) {
                    heights[index] = UNAVAILABLE;
                    colors[index] = -1;
                } else {
                    heights[index] = (short) (y + 1);
                    colors[index] = color;
                }
            }
        }
        return new ChunkColumns(heights, colors);
    }

    private static void stripLogsAt(Map<Integer, SectionData> decoded, ListTag sections,
                                    short[] heights, int i) {
        int top = heights[i];
        if (top == UNAVAILABLE) {
            return;
        }
        int y = top - 1;
        int guard = 0;
        while (guard++ < 32) {
            SectionData data = decoded.computeIfAbsent(Math.floorDiv(y, 16),
                sectionY -> findSection(sections, sectionY));
            if (data == null || !data.isLogAt(y & 15, i & 15, i >> 4)) {
                break;
            }
            y--;
        }
        if (y + 1 != top) {
            heights[i] = (short) (y + 1);
        }
    }

    private static SectionData findSection(ListTag sections, int sectionY) {
        for (int s = sections.size() - 1; s >= 0; s--) {
            CompoundTag section = sections.getCompoundOrEmpty(s);
            if (section.getByteOr("Y", (byte) 0) == sectionY) {
                return buildSection(section);
            }
        }
        return null;
    }

    private static SectionData buildSection(CompoundTag section) {
        CompoundTag blockStates = section.getCompoundOrEmpty("block_states");
        ListTag palette = blockStates.getListOrEmpty("palette");
        int size = palette.size();
        if (size == 0) {
            return null;
        }
        int[] colors = new int[size];
        boolean[] logs = new boolean[size];
        boolean[] solid = new boolean[size];
        String[] names = new String[size];
        byte[] shapes = new byte[size];
        for (int p = 0; p < size; p++) {
            CompoundTag entry = palette.getCompoundOrEmpty(p);
            String name = entry.getStringOr("Name", "minecraft:air");
            colors[p] = LodBlockClassifier.blockColor(name);
            logs[p] = LodBlockClassifier.isLogName(name);
            solid[p] = LodBlockClassifier.isSolidBlock(name);
            names[p] = name;
            shapes[p] = LodBlockClassifier.shapeForEntry(name, entry);
        }
        if (size == 1) {
            return new SectionData(colors, logs, solid, names, shapes, null);
        }
        Optional<long[]> rawData = blockStates.getLongArray("data");
        if (rawData.isEmpty()) {
            return null;
        }
        long[] data = rawData.get();
        int entryBits = Math.max(4, Mth.ceillog2(size));
        int valuesPerLong = 64 / entryBits;
        if (data.length != (SECTION_VOLUME + valuesPerLong - 1) / valuesPerLong) {
            return null;
        }
        SimpleBitStorage storage;
        try {
            storage = new SimpleBitStorage(entryBits, SECTION_VOLUME, data);
        } catch (Throwable t) {
            return null;
        }
        return new SectionData(colors, logs, solid, names, shapes, storage);
    }

    /** 已解析的 section：{@code storage == null} 表示整节同一种方块。 */
    private record SectionData(int[] paletteColors, boolean[] paletteLogs, boolean[] paletteSolid,
                               String[] paletteNames, byte[] paletteShapes,
                               SimpleBitStorage storage) {
        int colorAt(int y, int x, int z) {
            int index = this.storage == null ? 0 : this.storage.get((y << 4 | z) << 4 | x);
            return index >= 0 && index < this.paletteColors.length ? this.paletteColors[index] : -1;
        }

        boolean isLogAt(int y, int x, int z) {
            int index = this.storage == null ? 0 : this.storage.get((y << 4 | z) << 4 | x);
            return index >= 0 && index < this.paletteLogs.length && this.paletteLogs[index];
        }
    }
}
