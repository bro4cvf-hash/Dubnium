package com.xgdt.dx12.cull;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Canonicalizes non-{@link Shapes#block()} single-box {@link VoxelShape} instances whose bounds
 * match {@code [0, 1]^3} within {@value #EPSILON} back to {@link Shapes#block()}.
 *
 * <p>Returning the singleton {@link Shapes#block()} instance improves cache hit rates inside
 * {@code Block.SHAPE_FULL_BLOCK_CACHE} and allows downstream identity fast-paths
 * ({@code shape == Shapes.block()}) to succeed. Multi-box hollow shapes (e.g. cauldrons or frames)
 * whose outer AABB happens to be {@code [0, 1]^3} are never canonicalized.
 */
public final class FullCubeShapeCanon {

    /** Maximum allowed deviation per coordinate from {@code 0.0} or {@code 1.0}. */
    public static final double EPSILON = 1.0e-7;

    private FullCubeShapeCanon() {
    }

    /**
     * Pure epsilon check verifying all 6 AABB coordinates are within {@value #EPSILON} of the unit
     * cube {@code [0, 1]^3} (unit-testable without MC bootstrap).
     */
    public static boolean isBoundsUnitCube(
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ
    ) {
        return Math.abs(minX) <= EPSILON
            && Math.abs(minY) <= EPSILON
            && Math.abs(minZ) <= EPSILON
            && Math.abs(maxX - 1.0) <= EPSILON
            && Math.abs(maxY - 1.0) <= EPSILON
            && Math.abs(maxZ - 1.0) <= EPSILON;
    }

    /**
     * Returns {@link Shapes#block()} if {@code shape} is a non-empty single-box shape within
     * {@value #EPSILON} of {@code [0, 1]^3}; otherwise returns {@code shape} unchanged.
     */
    public static VoxelShape canonicalize(VoxelShape shape) {
        VoxelShape fullBlock = Shapes.block();
        if (shape == null || shape == fullBlock || !Dx12Config.getInstance().isFullCubeShapeCanon()) {
            return shape;
        }
        if (shape.isEmpty()) {
            return shape;
        }
        if (!isBoundsUnitCube(
            shape.min(Direction.Axis.X),
            shape.min(Direction.Axis.Y),
            shape.min(Direction.Axis.Z),
            shape.max(Direction.Axis.X),
            shape.max(Direction.Axis.Y),
            shape.max(Direction.Axis.Z)
        )) {
            return shape;
        }

        // Verify the shape consists of exactly one solid box covering [0, 1]^3 so hollow shapes
        // (e.g. cauldrons/frames) with unit outer bounds are never misclassified as full cubes.
        int[] boxCount = new int[1];
        boolean[] matchesUnitCube = new boolean[1];
        shape.forAllBoxes((minX, minY, minZ, maxX, maxY, maxZ) -> {
            boxCount[0]++;
            if (boxCount[0] == 1) {
                matchesUnitCube[0] = isBoundsUnitCube(minX, minY, minZ, maxX, maxY, maxZ);
            }
        });
        return (boxCount[0] == 1 && matchesUnitCube[0]) ? fullBlock : shape;
    }
}
