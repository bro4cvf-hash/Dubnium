package com.xgdt.dx12.lod;

import com.xgdt.dx12.lod.LodRegionCache.VoxelChunk;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * 从当前客户端已加载的 {@link LevelChunk} 抽取实时体素快照（必须在渲染线程调用）。
 */
final class LodLiveVoxelBuilder {

    private LodLiveVoxelBuilder() {
    }

    static VoxelChunk buildLiveVoxel(LevelChunk chunk, int minY, int height) {
        short[] blocks = new short[16 * 16 * height];
        int[] palette = new int[256];
        String[] paletteNames = new String[256];
        byte[] paletteShapes = new byte[256];
        palette[0] = -1;
        paletteNames[0] = null;
        int paletteSize = 1;
        Map<String, Integer> nameToIndex = new HashMap<>();
        int topY = minY;
        LevelChunkSection[] sections = chunk.getSections();
        int minSectionY = chunk.getMinY() >> 4;
        for (int si = 0; si < sections.length; si++) {
            LevelChunkSection section = sections[si];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            int baseY = (minSectionY + si) * 16;
            int localBase = baseY - minY;
            if (localBase < 0 || localBase + 16 > height) {
                continue;
            }
            for (int i = 0; i < 4096; i++) {
                int x = i & 15;
                int z = (i >> 4) & 15;
                int y = i >> 8;
                BlockState state = section.getBlockState(x, y, z);
                if (state.isAir()) {
                    continue;
                }
                String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                int color = LodBlockClassifier.blockColor(name);
                if (color == -1 || !LodBlockClassifier.isSolidBlock(name)) {
                    continue;
                }
                byte shape = LodBlockClassifier.shapeOf(state);
                String key = shape == LodVoxelMesher.SHAPE_CUBE ? name : name + "#" + shape;
                Integer id = nameToIndex.get(key);
                if (id == null) {
                    if (paletteSize == palette.length) {
                        int capacity = paletteSize * 2;
                        palette = Arrays.copyOf(palette, capacity);
                        paletteNames = Arrays.copyOf(paletteNames, capacity);
                        paletteShapes = Arrays.copyOf(paletteShapes, capacity);
                    }
                    id = paletteSize;
                    palette[paletteSize] = color;
                    paletteNames[paletteSize] = name;
                    paletteShapes[paletteSize] = shape;
                    nameToIndex.put(key, paletteSize);
                    paletteSize++;
                }
                blocks[((localBase + y) * 16 + z) * 16 + x] = (short) (int) id;
                int absoluteY = baseY + y;
                if (absoluteY > topY) {
                    topY = absoluteY;
                }
            }
        }
        return new VoxelChunk(minY, height, topY,
            Arrays.copyOf(palette, paletteSize),
            Arrays.copyOf(paletteNames, paletteSize),
            Arrays.copyOf(paletteShapes, paletteSize),
            blocks);
    }
}
