package com.xgdt.dx12.terrain;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.texture.mixinhelp.AtlasAnimVisibility;

/**
 * {@link VertexConsumer} adapter accumulating 4 fluid vertices per quad straight
 * into a {@link DirectTerrainMesher.DirectSectionBuilder}.
 */
final class DirectFluidVertexConsumer implements VertexConsumer {
    private final DirectTerrainMesher.DirectSectionBuilder builder;
    private final boolean cutout;
    private final boolean translucent;

    private final float[] px = new float[4];
    private final float[] py = new float[4];
    private final float[] pz = new float[4];
    private final int[] col = new int[4];
    private final float[] pu = new float[4];
    private final float[] pv = new float[4];
    private final int[] light = new int[4];
    private int count;

    DirectFluidVertexConsumer(DirectTerrainMesher.DirectSectionBuilder builder, boolean cutout, boolean translucent) {
        this.builder = builder;
        this.cutout = cutout;
        this.translucent = translucent;
    }

    void reset() {
        count = 0;
    }

    private void flushIfQuadComplete() {
        if (count == 4) {
            count = 0;
            // Fluids can be animated (water/lava); always pass animated=true.
            float minU = Math.min(Math.min(pu[0], pu[1]), Math.min(pu[2], pu[3]));
            float maxU = Math.max(Math.max(pu[0], pu[1]), Math.max(pu[2], pu[3]));
            float minV = Math.min(Math.min(pv[0], pv[1]), Math.min(pv[2], pv[3]));
            float maxV = Math.max(Math.max(pv[0], pv[1]), Math.max(pv[2], pv[3]));
            AtlasAnimVisibility.markBlockUvBuilt(minU, minV, maxU, maxV);
            builder.pushQuad(
                    px[0], py[0], pz[0],
                    px[1], py[1], pz[1],
                    px[2], py[2], pz[2],
                    px[3], py[3], pz[3],
                    col[0], col[1], col[2], col[3],
                    pu[0], pv[0], pu[1], pv[1],
                    pu[2], pv[2], pu[3], pv[3],
                    light[0], light[1], light[2], light[3],
                    -1,
                    cutout,
                    translucent,
                    true);
        }
    }

    @Override
    public void addVertex(
            float x, float y, float z,
            int colorArgb,
            float u, float v,
            int packedOverlay,
            int packedLight,
            float nx, float ny, float nz) {
        int i = count;
        px[i] = x;
        py[i] = y;
        pz[i] = z;
        col[i] = DirectTerrainPackMath.argbToAbgr(colorArgb);
        pu[i] = u;
        pv[i] = v;
        light[i] = packedLight;
        count = i + 1;
        flushIfQuadComplete();
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        int i = count;
        px[i] = x;
        py[i] = y;
        pz[i] = z;
        col[i] = 0xFFFFFFFF;
        pu[i] = 0.0f;
        pv[i] = 0.0f;
        light[i] = 0;
        count = i + 1;
        flushIfQuadComplete();
        return this;
    }

    @Override
    public VertexConsumer setColor(int r, int g, int b, int a) {
        int idx = (count == 0 ? 3 : count - 1);
        col[idx] = (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | ((a & 0xFF) << 24);
        return this;
    }

    @Override
    public VertexConsumer setColor(int colorArgb) {
        int idx = (count == 0 ? 3 : count - 1);
        col[idx] = DirectTerrainPackMath.argbToAbgr(colorArgb);
        return this;
    }

    @Override
    public VertexConsumer setUv(float u, float v) {
        int idx = (count == 0 ? 3 : count - 1);
        pu[idx] = u;
        pv[idx] = v;
        return this;
    }

    @Override
    public VertexConsumer setUv1(int u, int v) {
        return this;
    }

    @Override
    public VertexConsumer setUv2(int u, int v) {
        int idx = (count == 0 ? 3 : count - 1);
        light[idx] = (u & 0xFFFF) | ((v & 0xFFFF) << 16);
        return this;
    }

    @Override
    public VertexConsumer setUv3(float u, float v) {
        return this;
    }

    @Override
    public VertexConsumer setNormal(float nx, float ny, float nz) {
        return this;
    }

    @Override
    public VertexConsumer setLineWidth(float width) {
        return this;
    }
}
