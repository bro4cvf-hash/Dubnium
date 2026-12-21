package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.lod.LodRegionCache;
import java.nio.ByteBuffer;
import net.minecraft.util.Mth;

/**
 * Heightfield spike removal, smoothing, CPU vertex packing, and color blending helpers
 * extracted from {@code Dx12LodRenderer}.
 */
public final class LodHeightfieldFilter {
    private int[] spikeScratch = new int[0];
    private int[] smoothScratch = new int[0];
    private final float[] gradientScratch = new float[2];

    /**
     * 削掉「孤立」的单点尖刺与凹坑。
     */
    public void removeIsolatedSpikes(int[] heights, int n, int vertexCount) {
        int[] src = this.spikeScratch;
        if (src.length < vertexCount) {
            src = new int[vertexCount];
            this.spikeScratch = src;
        }
        System.arraycopy(heights, 0, src, 0, vertexCount);
        for (int j = 1; j < n - 1; j++) {
            for (int i = 1; i < n - 1; i++) {
                int index = j * n + i;
                int height = src[index];
                if (height == LodRenderConstants.UNKNOWN_HEIGHT) {
                    continue;
                }
                int maxNeighbor = Integer.MIN_VALUE;
                int minNeighbor = Integer.MAX_VALUE;
                boolean allKnown = true;
                for (int dj = -1; dj <= 1 && allKnown; dj++) {
                    for (int di = -1; di <= 1; di++) {
                        if (di == 0 && dj == 0) {
                            continue;
                        }
                        int nh = src[index + dj * n + di];
                        if (nh == LodRenderConstants.UNKNOWN_HEIGHT) {
                            allKnown = false;
                            break;
                        }
                        if (nh > maxNeighbor) {
                            maxNeighbor = nh;
                        }
                        if (nh < minNeighbor) {
                            minNeighbor = nh;
                        }
                    }
                }
                if (!allKnown) {
                    continue;
                }
                if (height > maxNeighbor + LodRenderConstants.PEAK_TOLERANCE) {
                    heights[index] = maxNeighbor;
                } else if (height < minNeighbor - LodRenderConstants.PEAK_TOLERANCE) {
                    heights[index] = minNeighbor;
                }
            }
        }
    }

    /**
     * 远景降噪：格宽达到上百方块时，把角点高度往四邻域均值按格宽混合。
     */
    public void smoothHeights(int[] axis, int[] heights, int n, int vertexCount) {
        int[] smoothed = this.smoothScratch;
        if (smoothed.length < vertexCount) {
            smoothed = new int[vertexCount];
            this.smoothScratch = smoothed;
        }
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int index = j * n + i;
                int height = heights[index];
                if (height == LodRenderConstants.UNKNOWN_HEIGHT) {
                    smoothed[index] = LodRenderConstants.UNKNOWN_HEIGHT;
                    continue;
                }
                int cell = LodHeightfieldAxis.cellWidth(axis, i, j);
                if (cell < LodRenderConstants.SMOOTH_START) {
                    smoothed[index] = height;
                    continue;
                }
                int sum = 0;
                int count = 0;
                if (i > 0 && heights[index - 1] != LodRenderConstants.UNKNOWN_HEIGHT) {
                    sum += heights[index - 1];
                    count++;
                }
                if (i + 1 < n && heights[index + 1] != LodRenderConstants.UNKNOWN_HEIGHT) {
                    sum += heights[index + 1];
                    count++;
                }
                if (j > 0 && heights[index - n] != LodRenderConstants.UNKNOWN_HEIGHT) {
                    sum += heights[index - n];
                    count++;
                }
                if (j + 1 < n && heights[index + n] != LodRenderConstants.UNKNOWN_HEIGHT) {
                    sum += heights[index + n];
                    count++;
                }
                if (count == 0) {
                    smoothed[index] = height;
                    continue;
                }
                float average = sum / (float) count;
                float blend = Math.min(LodRenderConstants.SMOOTH_MAX,
                    (cell - LodRenderConstants.SMOOTH_START) / LodRenderConstants.SMOOTH_SPAN);
                float mixed = height + (average - height) * blend;
                float limit = Math.max(LodRenderConstants.SMOOTH_LIMIT_MIN,
                    cell * LodRenderConstants.SMOOTH_LIMIT_SCALE);
                if (mixed > average + limit) {
                    mixed = average + limit;
                } else if (mixed < average - limit) {
                    mixed = average - limit;
                }
                smoothed[index] = Math.round(mixed);
            }
        }
        System.arraycopy(smoothed, 0, heights, 0, vertexCount);
    }

    /**
     * CPU 写顶点：真实高度 + 真实地表色，再按坡度/高度分层并烘焙。
     */
    public void writeVerticesCpu(int[] axis, int[] heights, int[] colors, int n,
                                 ByteBuffer vertices, int seaLevel, int snowLine) {
        float[] gradient = this.gradientScratch;
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int index = j * n + i;
                int height = heights[index];
                if (height == LodRenderConstants.UNKNOWN_HEIGHT) {
                    continue;
                }
                int rgb = blendCellColor(axis, colors, n, i, j, colors[index]);
                gradient(axis, heights, n, i, j, gradient);
                float slope = (float) Math.sqrt(gradient[0] * gradient[0] + gradient[1] * gradient[1]);
                int alpha;
                if (LodRegionCache.isWater(rgb)) {
                    rgb = LodRenderConstants.WATER_DEEP_COLOR;
                    alpha = 0;
                } else {
                    if (rgb < 0) {
                        rgb = LodRenderConstants.FALLBACK_COLOR;
                    }
                    float rock = Mth.clamp(
                        (slope - LodRenderConstants.ROCK_SLOPE) / LodRenderConstants.ROCK_SPAN,
                        0.0f, 1.0f);
                    rgb = mixColor(rgb, LodRenderConstants.ROCK_COLOR,
                        rock * rock * (3.0f - 2.0f * rock) * LodRenderConstants.ROCK_MAX);
                    if (slope < 0.45f && height <= seaLevel + 4 && height >= seaLevel - 4) {
                        rgb = mixColor(rgb, LodRenderConstants.SAND_COLOR, 0.35f);
                    }
                    float farBlend = Mth.clamp(
                        (LodHeightfieldAxis.cellWidth(axis, i, j) - 2.0f) / 4.0f, 0.0f, 1.0f);
                    int natural = 0x6E8B4A;
                    if (height > snowLine) {
                        natural = 0xE4EBF1;
                    } else if (slope > 1.0f) {
                        natural = 0x8A8A8A;
                    }
                    rgb = mixColor(rgb, natural, farBlend);
                    alpha = 0xFF;
                }
                putVertex(vertices, index, axis[i], height, axis[j], rgb, alpha);
            }
        }
    }

    public static int blendCellColor(int[] axis, int[] colors, int n, int i, int j, int rgb) {
        if (rgb < 0 || LodRegionCache.isWater(rgb)) {
            return rgb;
        }
        float blend = Mth.clamp((LodHeightfieldAxis.cellWidth(axis, i, j) - 6.0f) / 18.0f,
            0.0f, 1.0f);
        if (blend <= 0.0f) {
            return rgb;
        }
        int sumR = 0;
        int sumG = 0;
        int sumB = 0;
        int count = 0;
        for (int dz = -1; dz <= 1; dz++) {
            int z = j + dz;
            if (z < 0 || z >= n) {
                continue;
            }
            for (int dx = -1; dx <= 1; dx++) {
                int x = i + dx;
                if (x < 0 || x >= n) {
                    continue;
                }
                int c = colors[z * n + x];
                if (c < 0 || LodRegionCache.isWater(c)) {
                    continue;
                }
                sumR += (c >> 16) & 0xFF;
                sumG += (c >> 8) & 0xFF;
                sumB += c & 0xFF;
                count++;
            }
        }
        if (count == 0) {
            return rgb;
        }
        int average = ((sumR / count) << 16) | ((sumG / count) << 8) | (sumB / count);
        return mixColor(rgb, average, blend);
    }

    public static void gradient(int[] axis, int[] heights, int n, int i, int j, float[] out) {
        int center = heights[j * n + i];
        float dhx = 0.0f;
        float dhz = 0.0f;
        if (i > 0 && i + 1 < n) {
            int left = heights[j * n + i - 1];
            int right = heights[j * n + i + 1];
            if (left != LodRenderConstants.UNKNOWN_HEIGHT && right != LodRenderConstants.UNKNOWN_HEIGHT) {
                dhx = (right - left) / (float) (axis[i + 1] - axis[i - 1]);
            }
        } else if (i + 1 < n) {
            int right = heights[j * n + i + 1];
            if (right != LodRenderConstants.UNKNOWN_HEIGHT) {
                dhx = (right - center) / (float) (axis[i + 1] - axis[i]);
            }
        } else if (i > 0) {
            int left = heights[j * n + i - 1];
            if (left != LodRenderConstants.UNKNOWN_HEIGHT) {
                dhx = (center - left) / (float) (axis[i] - axis[i - 1]);
            }
        }
        if (j > 0 && j + 1 < n) {
            int down = heights[(j - 1) * n + i];
            int up = heights[(j + 1) * n + i];
            if (down != LodRenderConstants.UNKNOWN_HEIGHT && up != LodRenderConstants.UNKNOWN_HEIGHT) {
                dhz = (up - down) / (float) (axis[j + 1] - axis[j - 1]);
            }
        } else if (j + 1 < n) {
            int up = heights[(j + 1) * n + i];
            if (up != LodRenderConstants.UNKNOWN_HEIGHT) {
                dhz = (up - center) / (float) (axis[j + 1] - axis[j]);
            }
        } else if (j > 0) {
            int down = heights[(j - 1) * n + i];
            if (down != LodRenderConstants.UNKNOWN_HEIGHT) {
                dhz = (center - down) / (float) (axis[j] - axis[j - 1]);
            }
        }
        out[0] = dhx;
        out[1] = dhz;
    }

    public static int mixColor(int from, int to, float t) {
        if (t <= 0.0f) {
            return from;
        }
        if (t >= 1.0f) {
            return to;
        }
        int fr = (from >> 16) & 0xFF;
        int fg = (from >> 8) & 0xFF;
        int fb = from & 0xFF;
        int r = clampByte(Math.round(fr + (((to >> 16) & 0xFF) - fr) * t));
        int g = clampByte(Math.round(fg + (((to >> 8) & 0xFF) - fg) * t));
        int b = clampByte(Math.round(fb + ((to & 0xFF) - fb) * t));
        return r << 16 | g << 8 | b;
    }

    public static int clampByte(int value) {
        return value < 0 ? 0 : Math.min(value, 255);
    }

    /** 写一个顶点。alpha 是给像素着色器的材质标记：255 = 普通陆地，0 = 水体。 */
    public static void putVertex(ByteBuffer buffer, int vertexIndex, float x, float y, float z,
                                 int rgb, int alpha) {
        int offset = vertexIndex * LodRenderConstants.VERTEX_STRIDE;
        buffer.putFloat(offset, x);
        buffer.putFloat(offset + 4, y);
        buffer.putFloat(offset + 8, z);
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        buffer.putInt(offset + 12, r | (g << 8) | (b << 16) | ((alpha & 0xFF) << 24));
    }

    public static void putIndex(ByteBuffer buffer, int indexOffset, int value) {
        buffer.putInt(indexOffset * 4, value);
    }
}
