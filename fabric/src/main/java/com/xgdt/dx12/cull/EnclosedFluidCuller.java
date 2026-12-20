package com.xgdt.dx12.cull;

import com.xgdt.dx12.config.Dx12Config;
import java.lang.reflect.Method;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;

/**
 * Skips rendering enclosed fluid blocks when all 6 direct neighbors contain the same fluid.
 *
 * <p>In MC 26.2 {@code FluidRenderer#tesselate}, every face test returns {@code false} when
 * {@code isNeighborSameFluid} is {@code true} ({@code neighborFluid.isSame(selfFluid)}). Checking
 * all 6 neighbors up front with a reusable {@link BlockPos.MutableBlockPos} short-circuits deep
 * ocean, lake, and lava-sea interiors without allocating 6 {@link BlockPos} objects per block.
 *
 * <p>If Fabric API's {@code FluidRenderingRegistry#getOverride(Fluid)} is present and returns a
 * non-null override for the fluid, culling is skipped so custom fluid renderers run unchanged.
 */
public final class EnclosedFluidCuller {

    private static final ThreadLocal<BlockPos.MutableBlockPos> SCRATCH_POS =
        ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private static final Method GET_FLUID_OVERRIDE = resolveGetOverrideMethod();

    private EnclosedFluidCuller() {
    }

    private static Method resolveGetOverrideMethod() {
        try {
            Class<?> registry = Class.forName(
                "net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderingRegistry"
            );
            return registry.getMethod("getOverride", Fluid.class);
        } catch (Throwable ignored) {
            // Fabric API fluid override registry unavailable — proceed without override checks.
            return null;
        }
    }

    private static boolean hasFabricOverride(Fluid fluid) {
        Method method = GET_FLUID_OVERRIDE;
        if (method == null) {
            return false;
        }
        try {
            return method.invoke(null, fluid) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Pure decision helper for enclosed fluid culling (unit-testable without MC bootstrap).
     */
    public static boolean evalAllNeighborsSameFluid(
        boolean enabled,
        boolean hasOverride,
        boolean downSame,
        boolean upSame,
        boolean northSame,
        boolean southSame,
        boolean westSame,
        boolean eastSame
    ) {
        return enabled
            && !hasOverride
            && downSame
            && upSame
            && northSame
            && southSame
            && westSame
            && eastSame;
    }

    /**
     * Returns {@code true} if {@code fluidState} at {@code pos} is completely enclosed by the same
     * fluid on all 6 cardinal sides and can safely skip {@code FluidRenderer#tesselate}.
     */
    public static boolean shouldSkipEnclosedFluid(
        BlockAndTintGetter level,
        BlockPos pos,
        FluidState fluidState
    ) {
        if (!Dx12Config.getInstance().isEnclosedFluidCull() || fluidState.isEmpty()) {
            return false;
        }
        Fluid fluid = fluidState.getType();
        if (hasFabricOverride(fluid)) {
            return false;
        }

        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        BlockPos.MutableBlockPos cursor = SCRATCH_POS.get();

        // Check DOWN, UP, NORTH, SOUTH, WEST, EAST without allocating BlockPos instances.
        cursor.set(x, y - 1, z);
        if (!fluid.isSame(level.getFluidState(cursor).getType())) {
            return false;
        }
        cursor.set(x, y + 1, z);
        if (!fluid.isSame(level.getFluidState(cursor).getType())) {
            return false;
        }
        cursor.set(x, y, z - 1);
        if (!fluid.isSame(level.getFluidState(cursor).getType())) {
            return false;
        }
        cursor.set(x, y, z + 1);
        if (!fluid.isSame(level.getFluidState(cursor).getType())) {
            return false;
        }
        cursor.set(x - 1, y, z);
        if (!fluid.isSame(level.getFluidState(cursor).getType())) {
            return false;
        }
        cursor.set(x + 1, y, z);
        return fluid.isSame(level.getFluidState(cursor).getType());
    }
}
