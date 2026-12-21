package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.lod.LodRegionCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

/**
 * Corner height/color sampling helpers extracted from {@code Dx12LodRenderer}.
 */
public final class LodHeightfieldSampler {
    private LodHeightfieldSampler() {
    }

    /**
     * 取一个角点的高度与地表颜色（打包成 long：高 32 位高度，低 32 位 RGB）。
     */
    public static long sampleCorner(ClientLevel level, int x, int z) {
        LevelChunk chunk = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
        if (chunk != null) {
            int height = surfaceHeight(chunk, x & 15, z & 15);
            if (height != LodRenderConstants.UNKNOWN_HEIGHT) {
                // 树干挡光，会被 MOTION_BLOCKING_NO_LEAVES 算进地表，往下跳过原木
                height = stripLogs(chunk, x, height, z, level.getMinY());
                int rgb = LodRegionCache.getInstance().colorAt(x, z);
                if (rgb < 0) {
                    rgb = blockColorAt(level, x, height, z);
                }
                return ((long) height << 32) | (rgb & 0xFFFFFFFFL);
            }
        }
        long sample = LodRegionCache.getInstance().sample(x, z);
        return sample == LodRegionCache.NO_SAMPLE ? LodRenderConstants.UNKNOWN_SAMPLE : sample;
    }

    /**
     * 取一列的地表高度，<b>避开树叶与雪层</b>。
     */
    public static int surfaceHeight(LevelChunk chunk, int x, int z) {
        int height = heightOf(chunk, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
        if (height == LodRenderConstants.UNKNOWN_HEIGHT) {
            height = heightOf(chunk, Heightmap.Types.WORLD_SURFACE, x, z);
        }
        return height;
    }

    /**
     * 从高度图往下跳过连续的原木，取真正的地面高度。
     */
    public static int stripLogs(LevelChunk chunk, int x, int height, int z, int minY) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int y = height - 1;
        for (int guard = 0; guard < 32 && y > minY; guard++) {
            pos.set(x, y, z);
            if (!chunk.getBlockState(pos).is(BlockTags.LOGS)) {
                break;
            }
            y--;
        }
        return y + 1;
    }

    private static int heightOf(LevelChunk chunk, Heightmap.Types type, int x, int z) {
        try {
            return chunk.getHeight(type, x, z);
        } catch (Throwable t) {
            return LodRenderConstants.UNKNOWN_HEIGHT;
        }
    }

    /**
     * 取某一列真正的地表方块颜色。
     */
    public static int blockColorAt(ClientLevel level, int x, int y, int z) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
        try {
            int minY = level.getMinY();
            for (int probe = y; probe >= minY && probe > y - 32; probe--) {
                pos.set(x, probe, z);
                BlockState state = level.getBlockState(pos);
                if (!state.getFluidState().isEmpty()) {
                    return LodRegionCache.FLAG_WATER | (MapColor.WATER.col & 0xFFFFFF);
                }
                if (state.isAir()) {
                    continue;
                }
                MapColor color = state.getMapColor(level, pos);
                int rgb = color == null ? 0 : color.col;
                if (rgb == 0) {
                    continue;
                }
                return LodRegionCache.adjustMapColor(rgb);
            }
        } catch (Throwable t) {
            return -1;
        }
        return LodRenderConstants.FALLBACK_COLOR;
    }
}
