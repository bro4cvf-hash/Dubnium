package com.xgdt.dx12.cull;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.MangroveRootsBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.WallSide;

/**
 * MoreCulling-style block and leaf face culling helpers.
 *
 * <p>All checks preserve exact outer silhouettes and Fancy cutout edges:
 * <ul>
 *   <li>{@code neighborState.isSolidRender()} fast-path in {@code Block#shouldRenderFace} is
 *       mathematically equivalent to vanilla's first check ({@code occlusionShapesByFace[opposite]
 *       == Shapes.block()}), skipping {@code Direction.getOpposite()}, array indexing,
 *       {@code skipRendering}, and {@code OCCLUSION_CACHE} lookups on full solid-opaque neighbors
 *       (stone, dirt, deepslate, netherrack, etc.).</li>
 *   <li>Vertical faces between identical stacked {@link WallBlock}s are culled only when the two
 *       states match identically and have no {@link WallSide#LOW} (14/16-high) arms that leave a
 *       visible top/bottom step.</li>
 *   <li>{@code IronBarsBlock} already implements {@code skipRendering} in MC 26.2 for touching
 *       bars/panes, and {@code BaseRailBlock} top/side faces are never culled.</li>
 *   <li>Same-type interior leaf faces are culled while outer canopy faces touching air, wood,
 *       ground, or different leaf species remain 100% crisp Fancy cutouts.</li>
 * </ul>
 */
public final class BlockFaceCuller {

    /** Master toggle for {@code BlockFaceCullingMixin} ({@code -Ddx12.cullFaces=false} to disable). */
    public static final boolean ENABLE_FACE_CULLING =
        Boolean.parseBoolean(System.getProperty("dx12.cullFaces", "true"));

    /** Master toggle for {@code LeavesCullingMixin} ({@code -Ddx12.cullLeaves=false} to disable). */
    public static volatile boolean ENABLE_LEAF_CULLING =
        Boolean.parseBoolean(System.getProperty("dx12.cullLeaves", "true"));

    /** Cross-species interior leaf face culling toggle (defaults to {@code true}). */
    public static volatile boolean ENABLE_CROSS_SPECIES_LEAVES = true;

    /** Mangrove roots shared-face culling toggle (defaults to {@code true}). */
    public static volatile boolean ENABLE_MANGROVE_ROOTS_CULLING = true;

    private BlockFaceCuller() {
    }

    /**
     * Extra non-solid face culling invoked only when {@code !neighborState.isSolidRender()}.
     *
     * @return {@code true} if the face is completely occluded by {@code neighborState} and can be skipped.
     */
    public static boolean shouldCullNonSolidFace(BlockState state, BlockState neighborState, Direction direction) {
        if (direction.getAxis() == Direction.Axis.Y
            && state.getBlock() == neighborState.getBlock()
            && state.getBlock() instanceof WallBlock) {
            return shouldCullStackedWallFace(state, neighborState);
        }
        return false;
    }

    /**
     * Culls vertical shared faces between two identical stacked {@link WallBlock}s only when their
     * silhouettes match identically and reach full block height (no {@link WallSide#LOW} arms).
     */
    private static boolean shouldCullStackedWallFace(BlockState state, BlockState neighborState) {
        if (state.getValue(WallBlock.UP) != neighborState.getValue(WallBlock.UP)) {
            return false;
        }
        WallSide n = state.getValue(WallBlock.NORTH);
        WallSide s = state.getValue(WallBlock.SOUTH);
        WallSide e = state.getValue(WallBlock.EAST);
        WallSide w = state.getValue(WallBlock.WEST);
        if (n == WallSide.LOW || s == WallSide.LOW || e == WallSide.LOW || w == WallSide.LOW) {
            return false;
        }
        return n == neighborState.getValue(WallBlock.NORTH)
            && s == neighborState.getValue(WallBlock.SOUTH)
            && e == neighborState.getValue(WallBlock.EAST)
            && w == neighborState.getValue(WallBlock.WEST);
    }

    private static boolean isCrossSpeciesLeavesEnabled() {
        return ENABLE_CROSS_SPECIES_LEAVES && Dx12Config.getInstance().isCullLeavesCrossSpecies();
    }

    private static boolean isMangroveRootsCullingEnabled() {
        return ENABLE_MANGROVE_ROOTS_CULLING && Dx12Config.getInstance().isCullMangroveRoots();
    }

    /**
     * Pure decision helper for interior leaf face culling (unit-testable without MC bootstrap).
     */
    public static boolean evalLeafCull(
        boolean cullLeaves,
        boolean crossSpecies,
        boolean sameBlock,
        boolean adjacentIsLeaves
    ) {
        if (!cullLeaves) {
            return false;
        }
        return sameBlock || (crossSpecies && adjacentIsLeaves);
    }

    /**
     * Pure decision helper for mangrove roots face culling (unit-testable without MC bootstrap).
     */
    public static boolean evalMangroveRootsCull(
        boolean enabled,
        boolean adjacentIsRoots,
        boolean selfWaterlogged,
        boolean adjacentWaterlogged
    ) {
        return enabled && adjacentIsRoots && (selfWaterlogged == adjacentWaterlogged);
    }

    /**
     * MoreCulling interior leaf face culling.
     * Culls shared hidden interior faces between touching identical leaf blocks, and optionally
     * between different {@link LeavesBlock} species when cross-species culling is enabled.
     */
    public static boolean shouldCullLeafFace(BlockState state, BlockState adjacentState, Direction side) {
        if (!ENABLE_LEAF_CULLING) {
            return false;
        }
        if (adjacentState.getBlock() == state.getBlock()) {
            return true;
        }
        return evalLeafCull(
            true,
            isCrossSpeciesLeavesEnabled(),
            false,
            adjacentState.getBlock() instanceof LeavesBlock
        );
    }

    /**
     * Culls shared faces between touching {@link MangroveRootsBlock}s only when their
     * {@link MangroveRootsBlock#WATERLOGGED} states match.
     */
    public static boolean shouldCullMangroveRootsFace(BlockState state, BlockState adjacentState, Direction side) {
        if (!isMangroveRootsCullingEnabled() || !(adjacentState.getBlock() instanceof MangroveRootsBlock)) {
            return false;
        }
        if (!state.hasProperty(MangroveRootsBlock.WATERLOGGED)
            || !adjacentState.hasProperty(MangroveRootsBlock.WATERLOGGED)) {
            return false;
        }
        return evalMangroveRootsCull(
            true,
            true,
            state.getValue(MangroveRootsBlock.WATERLOGGED),
            adjacentState.getValue(MangroveRootsBlock.WATERLOGGED)
        );
    }
}
