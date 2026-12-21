package com.xgdt.dx12.dx12.lod;

import java.util.Arrays;

/**
 * Heightfield coordinate-axis construction and voxel-rectangle alignment helpers
 * extracted from {@code Dx12LodRenderer}.
 */
public final class LodHeightfieldAxis {
    private LodHeightfieldAxis() {
    }

    /** 角点 (i,j) 周边最大格宽（方块），用来决定降噪强度。 */
    public static int cellWidth(int[] axis, int i, int j) {
        int width = 0;
        if (i > 0) {
            width = Math.max(width, axis[i] - axis[i - 1]);
        }
        if (i + 1 < axis.length) {
            width = Math.max(width, axis[i + 1] - axis[i]);
        }
        if (j > 0) {
            width = Math.max(width, axis[j] - axis[j - 1]);
        }
        if (j + 1 < axis.length) {
            width = Math.max(width, axis[j + 1] - axis[j]);
        }
        return width;
    }

    /**
     * 生成以 0 为中心、对称的坐标轴。整张网格因此是一张连续的高度场，没有拼接缝。
     */
    public static int[] buildAxis(int maxRadius, int base, float fineStart) {
        int[] forward = new int[512];
        int count = 1;
        forward[0] = 0;
        int coord = 0;

        int nearWidth = Math.max(1, base / 4);
        int fineStartCoord = Math.min(maxRadius, Math.max(0, (int) fineStart));
        // 第一段：原版方阵内部。
        int coarseWidth = nearWidth;
        while (coord < fineStartCoord) {
            coord = Math.min(coord + coarseWidth, fineStartCoord);
            if (count == forward.length) {
                forward = Arrays.copyOf(forward, count * 2);
            }
            forward[count++] = coord;
        }
        // 第二段：细格段从原版视距圈内侧开始，宽度固定 NEAR_DETAIL_BAND 方块。
        int fineRingCap = Math.max(0, LodRenderConstants.AXIS_RINGS - (count - 1) - 8);
        int fineRings = Math.min(LodRenderConstants.NEAR_DETAIL_BAND / nearWidth, fineRingCap);
        int fineEnd = Math.min(maxRadius, coord + fineRings * nearWidth);
        while (coord < fineEnd) {
            coord = Math.min(coord + nearWidth, fineEnd);
            if (count == forward.length) {
                forward = Arrays.copyOf(forward, count * 2);
            }
            forward[count++] = coord;
        }
        // 第三段：等比放大到最远半径，格宽与距离成正比（固定张角）
        int remaining = LodRenderConstants.AXIS_RINGS - (count - 1);
        double growth = solveGrowth(maxRadius - coord, nearWidth, remaining);
        double widthAcc = nearWidth;
        double coordAcc = coord;
        while (coord < maxRadius) {
            widthAcc *= growth;
            coordAcc += widthAcc;
            int next = coordAcc >= maxRadius ? maxRadius : (int) Math.round(coordAcc);
            if (next <= coord) {
                next = coord + 1;
            }
            coord = next;
            if (count == forward.length) {
                forward = Arrays.copyOf(forward, count * 2);
            }
            forward[count++] = coord;
        }

        int[] axis = new int[count * 2 - 1];
        for (int i = 0; i < count; i++) {
            axis[count - 1 - i] = -forward[i];
            axis[count - 1 + i] = forward[i];
        }
        return axis;
    }

    /**
     * 把体素覆盖矩形的四条边并入坐标轴，保证没有格子横跨体素/高度场接缝。
     */
    public static int[] alignAxisToVoxelRect(int[] axis, int minX, int maxX,
                                             int minZ, int maxZ) {
        if (maxX <= minX || maxZ <= minZ) {
            return axis;
        }
        int limit = Math.max(Math.abs(axis[0]), Math.abs(axis[axis.length - 1]));
        int[] extra = {minX, maxX, minZ, maxZ, -minX, -maxX, -minZ, -maxZ};
        int[] all = Arrays.copyOf(axis, axis.length + extra.length);
        System.arraycopy(extra, 0, all, axis.length, extra.length);
        Arrays.sort(all);
        int count = 0;
        for (int value : all) {
            if (value < -limit || value > limit) {
                continue;
            }
            if (count == 0 || all[count - 1] != value) {
                all[count++] = value;
            }
        }
        return count == all.length ? all : Arrays.copyOf(all, count);
    }

    /**
     * 解出等比增长率 {@code r}，使从 {@code startWidth} 起连续乘 {@code rings} 次、
     * 每环推进当前格宽，累计正好走到 {@code span}。
     */
    public static double solveGrowth(double span, double startWidth, int rings) {
        if (span <= 0.0) {
            return 1.0;
        }
        if (rings <= 0 || startWidth <= 0.0) {
            return 1.5;
        }
        double lo = 1.0 + 1e-9;
        double hi = 1.5;
        for (int it = 0; it < 60; it++) {
            double mid = (lo + hi) * 0.5;
            double sum = mid <= 1.0 + 1e-9
                ? startWidth * rings
                : startWidth * (Math.pow(mid, rings) - 1.0) / (mid - 1.0);
            if (sum > span) {
                hi = mid;
            } else {
                lo = mid;
            }
        }
        return (lo + hi) * 0.5;
    }

    /**
     * 该角点是否被任何「会被绘制」的高度场格用到。
     */
    public static boolean cornerNeeded(int[] axis, int i, int j, int n,
                                       int centerX, int centerZ,
                                       int vanillaMinX, int vanillaMaxX,
                                       int vanillaMinZ, int vanillaMaxZ,
                                       int voxelMinX, int voxelMaxX,
                                       int voxelMinZ, int voxelMaxZ) {
        for (int cj = j - 1; cj <= j; cj++) {
            if (cj < 0 || cj >= n - 1) {
                continue;
            }
            for (int ci = i - 1; ci <= i; ci++) {
                if (ci < 0 || ci >= n - 1) {
                    continue;
                }
                int x0 = axis[ci];
                int x1 = axis[ci + 1];
                int z0 = axis[cj];
                int z1 = axis[cj + 1];
                boolean insideVanilla = x0 >= vanillaMinX && x1 <= vanillaMaxX
                    && z0 >= vanillaMinZ && z1 <= vanillaMaxZ;
                boolean insideVoxel = x0 >= voxelMinX && x1 <= voxelMaxX
                    && z0 >= voxelMinZ && z1 <= voxelMaxZ;
                if (!insideVoxel || insideVanilla) {
                    return true;
                }
            }
        }
        return false;
    }
}
