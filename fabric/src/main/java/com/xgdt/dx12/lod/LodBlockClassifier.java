package com.xgdt.dx12.lod;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

/**
 * 方块注册名 / {@link BlockState} 到体素 LOD 颜色、实心判定与形状编号的分类器。
 */
@Environment(EnvType.CLIENT)
final class LodBlockClassifier {

    /** 方块注册名 → RGB（{@code -1} = 空气或无法解析），避免每列都做一次注册表查询。 */
    private static final Map<String, Integer> BLOCK_COLORS = new ConcurrentHashMap<>();
    /** 方块注册名 → 是否按「实心方块」参与体素 LOD。 */
    private static final Map<String, Boolean> BLOCK_SOLID = new ConcurrentHashMap<>();

    private LodBlockClassifier() {
    }

    /**
     * 从 region 的调色板项解析方块形状（只有半砖/楼梯/门等需要看 state 属性）。
     */
    static byte shapeForEntry(String name, CompoundTag entry) {
        if (name == null) {
            return LodVoxelMesher.SHAPE_CUBE;
        }
        if (name.endsWith("_fence")) {
            return LodVoxelMesher.SHAPE_FENCE;
        }
        if (name.endsWith("_wall")) {
            return LodVoxelMesher.SHAPE_WALL;
        }
        if (!name.endsWith("_slab") && !name.endsWith("_stairs")
            && !name.endsWith("_door") && !name.endsWith("_trapdoor")
            && !name.endsWith("_fence_gate")) {
            return LodVoxelMesher.SHAPE_CUBE;
        }
        try {
            Block block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(name));
            if (block == null) {
                return LodVoxelMesher.SHAPE_CUBE;
            }
            BlockState state = block.defaultBlockState();
            CompoundTag props = entry.getCompoundOrEmpty("Properties");
            if (!props.isEmpty()) {
                var definition = block.getStateDefinition();
                for (String key : props.keySet()) {
                    var property = definition.getProperty(key);
                    var value = props.getString(key);
                    if (property != null && value.isPresent()) {
                        state = applyProperty(state, property, value.get());
                    }
                }
            }
            return shapeOf(state);
        } catch (Throwable t) {
            return LodVoxelMesher.SHAPE_CUBE;
        }
    }

    private static <T extends Comparable<T>> BlockState applyProperty(
            BlockState state, net.minecraft.world.level.block.state.properties.Property<T> property,
            String value) {
        return property.getValue(value).map(v -> state.setValue(property, v)).orElse(state);
    }

    /** 由真实 {@link BlockState} 得出体素 LOD 的形状编号。 */
    static byte shapeOf(BlockState state) {
        try {
            Block block = state.getBlock();
            if (block instanceof net.minecraft.world.level.block.SlabBlock) {
                return switch (state.getValue(net.minecraft.world.level.block.SlabBlock.TYPE)) {
                    case BOTTOM -> LodVoxelMesher.SHAPE_SLAB_BOTTOM;
                    case TOP -> LodVoxelMesher.SHAPE_SLAB_TOP;
                    default -> LodVoxelMesher.SHAPE_CUBE;
                };
            }
            if (block instanceof net.minecraft.world.level.block.FenceBlock) {
                return LodVoxelMesher.SHAPE_FENCE;
            }
            if (block instanceof net.minecraft.world.level.block.WallBlock) {
                return LodVoxelMesher.SHAPE_WALL;
            }
            if (block instanceof net.minecraft.world.level.block.StairBlock) {
                int facing = switch (state.getValue(
                        net.minecraft.world.level.block.StairBlock.FACING)) {
                    case NORTH -> 0;
                    case SOUTH -> 1;
                    case WEST -> 2;
                    default -> 3;
                };
                boolean top = state.getValue(net.minecraft.world.level.block.StairBlock.HALF)
                    == net.minecraft.world.level.block.state.properties.Half.TOP;
                return LodVoxelMesher.stairsShape(facing, top);
            }
            if (block instanceof net.minecraft.world.level.block.DoorBlock) {
                int facing = switch (state.getValue(
                        net.minecraft.world.level.block.DoorBlock.FACING)) {
                    case NORTH -> 0;
                    case SOUTH -> 1;
                    case WEST -> 2;
                    default -> 3;
                };
                return LodVoxelMesher.doorShape(
                    facing, state.getValue(net.minecraft.world.level.block.DoorBlock.OPEN));
            }
            if (block instanceof net.minecraft.world.level.block.TrapDoorBlock) {
                int facing = switch (state.getValue(
                        net.minecraft.world.level.block.TrapDoorBlock.FACING)) {
                    case NORTH -> 0;
                    case SOUTH -> 1;
                    case WEST -> 2;
                    default -> 3;
                };
                boolean top = state.getValue(
                    net.minecraft.world.level.block.TrapDoorBlock.HALF)
                    == net.minecraft.world.level.block.state.properties.Half.TOP;
                return LodVoxelMesher.trapdoorShape(top, state.getValue(
                    net.minecraft.world.level.block.TrapDoorBlock.OPEN), facing);
            }
            if (block instanceof net.minecraft.world.level.block.FenceGateBlock) {
                int facing = switch (state.getValue(
                        net.minecraft.world.level.block.FenceGateBlock.FACING)) {
                    case NORTH -> 0;
                    case SOUTH -> 1;
                    case WEST -> 2;
                    default -> 3;
                };
                return LodVoxelMesher.gateShape(
                    facing, state.getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN));
            }
        } catch (Throwable ignored) {
        }
        return LodVoxelMesher.SHAPE_CUBE;
    }

    /** 方块注册名是否是树干类方块（原木 / 木头 / 菌柄 / 菌丝体）。 */
    static boolean isLogName(String name) {
        return name.endsWith("_log") || name.endsWith("_wood")
            || name.endsWith("_stem") || name.endsWith("_hyphae");
    }

    /**
     * 该方块在体素 LOD 里算不算「实心」。
     */
    static boolean isSolidBlock(String name) {
        Boolean cached = BLOCK_SOLID.get(name);
        if (cached != null) {
            return cached;
        }
        boolean solid;
        try {
            if (name.endsWith(":air") || name.endsWith(":cave_air") || name.endsWith(":void_air")) {
                solid = false;
            } else if (name.endsWith("leaves") || isLogName(name) || name.endsWith(":water")
                || name.endsWith("glass") || name.endsWith("glass_pane")) {
                solid = true;
            } else if (name.endsWith("_slab") || name.endsWith("_stairs")
                || name.endsWith("_fence") || name.endsWith("_wall")
                || name.endsWith("_door") || name.endsWith("_trapdoor")
                || name.endsWith("_fence_gate")) {
                solid = true;
            } else {
                Block block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(name));
                solid = block != null && block.defaultBlockState().canOcclude();
            }
        } catch (Throwable t) {
            solid = false;
        }
        BLOCK_SOLID.put(name, solid);
        return solid;
    }

    /** 方块注册名 → RGB；空气与非方块返回 {@code -1}。 */
    static int blockColor(String name) {
        Integer cached = BLOCK_COLORS.get(name);
        if (cached != null) {
            return cached;
        }
        int rgb = -1;
        try {
            if (name.endsWith(":water")) {
                rgb = LodRegionCache.FLAG_WATER | (MapColor.WATER.col & 0xFFFFFF);
            } else if (!name.endsWith(":air")) {
                Block block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(name));
                if (block != null) {
                    MapColor color = block.defaultMapColor();
                    rgb = color == null ? 0x7F7F7F : color.col;
                    if (rgb == 0) {
                        rgb = 0x7F7F7F;
                    }
                    rgb = adjustMapColor(rgb);
                }
            }
        } catch (Throwable t) {
            rgb = -1;
        }
        BLOCK_COLORS.put(name, rgb);
        return rgb;
    }

    /**
     * 校正几个不适合直接当渲染色的 {@link MapColor}。
     */
    static int adjustMapColor(int rgb) {
        int color = rgb & 0xFFFFFF;
        switch (color) {
            case 0x007C00:
                // MapColor.PLANT（树叶）：几乎纯绿，比真实树叶纹理暗得多，整片刷上去是死绿
                return 0x5C8C3C;
            case 0x7FB238:
                // MapColor.GRASS：荧光黄绿。真实草方块顶面纹理带大量明暗，平均下来更暗更灰
                return 0x6E9B46;
            case 0xFFFFFF:
                // MapColor.SNOW：纯白叠加远景光照后直接过曝，整片冰原糊成一张白纸
                return 0xE4EBF1;
            case 0xA0A0FF:
                // MapColor.ICE：偏紫的淡蓝，压成冰块的灰蓝
                return 0x9FB4CF;
            default:
                return rgb;
        }
    }
}
