package com.xgdt.dx12.lod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import org.slf4j.Logger;

/**
 * {@link LodRegionCache} 的方块/流体六面图集 sprite UV 与染色值缓存。
 */
@Environment(EnvType.CLIENT)
final class LodSpriteUvCache {

    /** 图集 UV 映射刷新失败后的重试间隔（0.5 秒）。 */
    private static final long SPRITE_UV_RETRY_NS = 500_000_000L;

    /** 方块注册名 → 6 面 UV 矩形（下标 = Direction.ordinal()）。 */
    private final Map<String, float[][]> spriteUvMap = new ConcurrentHashMap<>();
    /** 方块注册名 → 6 面染色值（0xRRGGBB，0xFFFFFF 表示不染色）。 */
    private final Map<String, int[]> spriteTintMap = new ConcurrentHashMap<>();
    /** 首次刷新时打一条日志，避免每帧都打。 */
    private boolean activeLogged;
    /** 方块→图集 UV 映射是否已就绪。 */
    private volatile boolean spriteUvReady;
    /** 下次允许重试图集 UV 刷新的时刻；0 = 立即允许。 */
    private volatile long spriteUvRetryAtNanos;

    void clear() {
        this.spriteUvMap.clear();
        this.spriteTintMap.clear();
        this.spriteUvReady = false;
        this.spriteUvRetryAtNanos = 0L;
    }

    boolean isReady() {
        return this.spriteUvReady;
    }

    float[][] getSpriteUv(String blockName) {
        return blockName == null ? null : this.spriteUvMap.get(blockName);
    }

    int[] getSpriteTint(String blockName) {
        return blockName == null ? null : this.spriteTintMap.get(blockName);
    }

    /** 按 {@link #SPRITE_UV_RETRY_NS} 退避地尝试刷新图集 UV 映射；已就绪时直接返回。 */
    void refreshIfDue(Logger logger) {
        if (this.spriteUvReady) {
            return;
        }
        long now = System.nanoTime();
        if (now < this.spriteUvRetryAtNanos) {
            return;
        }
        refreshSpriteUv(logger);
        this.spriteUvRetryAtNanos = this.spriteUvReady ? 0L : System.nanoTime() + SPRITE_UV_RETRY_NS;
    }

    private void refreshSpriteUv(Logger logger) {
        Minecraft minecraft = Minecraft.getInstance();
        try {
            var modelManager = minecraft.getModelManager();
            if (modelManager == null) {
                return;
            }
            var modelSet = modelManager.getBlockStateModelSet();
            var fluidModelSet = modelManager.getFluidStateModelSet();
            var blockColors = minecraft.getBlockColors();
            for (Block block : BuiltInRegistries.BLOCK) {
                try {
                    refreshBlockSpriteUv(block, modelSet, fluidModelSet, blockColors);
                } catch (Throwable ignored) {
                    // 跳过坏模型，其余方块继续
                }
            }
            if (!this.activeLogged && logger.isInfoEnabled()) {
                logger.info("[lod] 方块 sprite UV 映射已刷新：{} 项（每面独立，BlockStateModelSet）",
                    this.spriteUvMap.size());
                this.activeLogged = true;
                for (String name : new String[]{"minecraft:oak_leaves", "minecraft:grass_block",
                    "minecraft:stone", "minecraft:dirt", "minecraft:water"}) {
                    float[][] rects = this.spriteUvMap.get(name);
                    logger.info("[lod] sprite rect {} UP={}", name,
                        rects == null || rects[1] == null ? "null" : Arrays.toString(rects[1]));
                }
            }
            this.spriteUvReady = !this.spriteUvMap.isEmpty();
        } catch (Throwable t) {
            logger.warn("[lod] 刷新方块 sprite UV 映射失败（图集可能未加载）", t);
        }
    }

    private void refreshBlockSpriteUv(Block block, BlockStateModelSet modelSet,
                                      FluidStateModelSet fluidModelSet, BlockColors blockColors) {
        var key = BuiltInRegistries.BLOCK.getKey(block);
        if (key == null) {
            return;
        }
        String blockName = key.toString();
        var state = block.defaultBlockState();
        if (state.getRenderShape() == net.minecraft.world.level.block.RenderShape.INVISIBLE) {
            refreshFluidSpriteUv(blockName, state, fluidModelSet);
            return;
        }
        var model = modelSet.get(state);
        if (model == null) {
            return;
        }
        List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(net.minecraft.util.RandomSource.create(42L), parts);

        float[][] rects = new float[6][];
        int[] tints = new int[6];
        Arrays.fill(tints, 0xFFFFFF);
        for (var part : parts) {
            for (var dir : net.minecraft.core.Direction.values()) {
                int idx = dir.ordinal();
                if (rects[idx] != null) {
                    continue;
                }
                var quads = part.getQuads(dir);
                if (quads == null) {
                    continue;
                }
                for (var quad : quads) {
                    var materialInfo = quad.materialInfo();
                    if (materialInfo == null) {
                        continue;
                    }
                    var sprite = materialInfo.sprite();
                    if (sprite == null) {
                        continue;
                    }
                    rects[idx] = new float[]{
                        sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1()
                    };
                    tints[idx] = tintColor(blockColors, state, materialInfo.tintIndex());
                    break;
                }
            }
        }
        float[] fallback = rects[1];
        if (fallback == null) {
            for (float[] r : rects) {
                if (r != null) {
                    fallback = r;
                    break;
                }
            }
        }
        if (fallback == null) {
            return;
        }
        for (int i = 0; i < 6; i++) {
            if (rects[i] == null) {
                rects[i] = fallback;
            }
        }
        this.spriteUvMap.put(blockName, rects);
        this.spriteTintMap.put(blockName, tints);
    }

    private void refreshFluidSpriteUv(String blockName, BlockState state,
                                      FluidStateModelSet fluidModelSet) {
        if (fluidModelSet == null) {
            return;
        }
        var fluidState = state.getFluidState();
        if (fluidState == null || fluidState.isEmpty()) {
            return;
        }
        var model = fluidModelSet.get(fluidState);
        if (model == null) {
            return;
        }
        var material = model.stillMaterial();
        var sprite = material == null ? null : material.sprite();
        if (sprite == null) {
            return;
        }
        float[] rect = new float[]{sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1()};
        int tint = 0xFFFFFF;
        var tintSource = model.tintSource();
        if (tintSource != null) {
            int color = tintSource.color(state);
            tint = (color == -1 ? MapColor.WATER.col : color) & 0xFFFFFF;
        }
        float[][] rects = new float[6][];
        int[] tints = new int[6];
        for (int i = 0; i < 6; i++) {
            rects[i] = rect;
            tints[i] = tint;
        }
        this.spriteUvMap.put(blockName, rects);
        this.spriteTintMap.put(blockName, tints);
    }

    private static int tintColor(BlockColors blockColors, BlockState state, int tintIndex) {
        if (blockColors == null || tintIndex < 0) {
            return 0xFFFFFF;
        }
        var source = blockColors.getTintSource(state, tintIndex);
        if (source == null) {
            return 0xFFFFFF;
        }
        int argb = source.color(state);
        int rgb = argb & 0xFFFFFF;
        return (rgb == 0xFFFFFF || rgb == 0) ? 0xFFFFFF : rgb;
    }
}
