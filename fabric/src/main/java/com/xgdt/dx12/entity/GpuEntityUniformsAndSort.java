package com.xgdt.dx12.entity;

import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.util.Util;
import org.joml.Matrix4fc;

/**
 * Per-frame uniform packing, light/overlay encoding, and zero-allocation Java fallback
 * translucent back-to-front merge sort for {@link GpuEntityManager}.
 */
final class GpuEntityUniformsAndSort {
    // Exact MC 26.2 TextureTransform.setupGlintTexturing() constants (verified via javap).
    private static final float GLINT_ROT_RAD = 0.17453292f; // 10 degrees
    private static final float GLINT_COS = (float) Math.cos(GLINT_ROT_RAD);
    private static final float GLINT_SIN = (float) Math.sin(GLINT_ROT_RAD);
    private static final float ENTITY_GLINT_SCALE = 0.5f;
    private static final float ARMOR_GLINT_SCALE = 0.16f;
    private static final double GLINT_SPEED_MULT = 8.0;
    private static final long GLINT_U_PERIOD = 110000L;
    private static final long GLINT_V_PERIOD = 30000L;

    private GpuEntityUniformsAndSort() {}

    static boolean sortTranslucentBackToFrontJava(
            ByteBuffer src, ByteBuffer dst, int count,
            int[] idx, int[] tmp, float[] distSq) {
        boolean alreadySorted = true;
        float prev = Float.POSITIVE_INFINITY;
        for (int i = 0; i < count; i++) {
            int base = i * GpuEntityManager.PART_INSTANCE_BYTES;
            float m03 = src.getFloat(base + 12);
            float m13 = src.getFloat(base + 28);
            float m23 = src.getFloat(base + 44);
            float d = m03 * m03 + m13 * m13 + m23 * m23;
            idx[i] = i;
            distSq[i] = d;
            if (d > prev) {
                alreadySorted = false;
            }
            prev = d;
        }
        if (alreadySorted) {
            return false;
        }

        mergeSortDesc(idx, tmp, distSq, 0, count);

        dst.clear();
        for (int i = 0; i < count; i++) {
            int sOff = idx[i] * GpuEntityManager.PART_INSTANCE_BYTES;
            int dOff = i * GpuEntityManager.PART_INSTANCE_BYTES;
            for (int b = 0; b < GpuEntityManager.PART_INSTANCE_BYTES; b += 8) {
                dst.putLong(dOff + b, src.getLong(sOff + b));
            }
        }
        return true;
    }

    private static void mergeSortDesc(int[] idx, int[] tmp, float[] distSq, int lo, int hi) {
        int len = hi - lo;
        if (len <= 16) {
            for (int i = lo + 1; i < hi; i++) {
                int key = idx[i];
                float keyDist = distSq[key];
                int j = i - 1;
                while (j >= lo && distSq[idx[j]] < keyDist) {
                    idx[j + 1] = idx[j];
                    j--;
                }
                idx[j + 1] = key;
            }
            return;
        }
        int mid = (lo + hi) >>> 1;
        mergeSortDesc(idx, tmp, distSq, lo, mid);
        mergeSortDesc(idx, tmp, distSq, mid, hi);
        if (distSq[idx[mid - 1]] >= distSq[idx[mid]]) {
            return;
        }
        int i = lo, j = mid, k = lo;
        while (i < mid && j < hi) {
            if (distSq[idx[i]] >= distSq[idx[j]]) {
                tmp[k++] = idx[i++];
            } else {
                tmp[k++] = idx[j++];
            }
        }
        while (i < mid) {
            tmp[k++] = idx[i++];
        }
        while (j < hi) {
            tmp[k++] = idx[j++];
        }
        System.arraycopy(tmp, lo, idx, lo, len);
    }

    static void writeFrameUniforms(
            ByteBuffer u, Matrix4fc viewProj, int frameFlags,
            float l0x, float l0y, float l0z,
            float l1x, float l1y, float l1z,
            float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd, float alphaCutoff,
            boolean glintTransformExplicit,
            float glintOffsetX, float glintOffsetY, float glintScaleX, float glintScaleY) {
        u.clear();
        u.putFloat(viewProj.m00()).putFloat(viewProj.m01()).putFloat(viewProj.m02()).putFloat(viewProj.m03());
        u.putFloat(viewProj.m10()).putFloat(viewProj.m11()).putFloat(viewProj.m12()).putFloat(viewProj.m13());
        u.putFloat(viewProj.m20()).putFloat(viewProj.m21()).putFloat(viewProj.m22()).putFloat(viewProj.m23());
        u.putFloat(viewProj.m30()).putFloat(viewProj.m31()).putFloat(viewProj.m32()).putFloat(viewProj.m33());
        u.putFloat(l0x).putFloat(l0y).putFloat(l0z).putFloat(0.0f);
        u.putFloat(l1x).putFloat(l1y).putFloat(l1z).putFloat(0.0f);
        u.putFloat(fogR).putFloat(fogG).putFloat(fogB).putFloat(fogA);
        u.putFloat(fogStart).putFloat(fogEnd).putFloat(alphaCutoff).putInt(frameFlags);
        // MC 26.2 TextureTransform.setupGlintTexturing(scale):
        //   T(-uShift, vShift, 0) * Rz(10 deg) * S(scale)
        if (glintTransformExplicit) {
            // entityGlintRow0/1
            u.putFloat(glintScaleX).putFloat(0.0f).putFloat(glintOffsetX).putFloat(1.0f);
            u.putFloat(0.0f).putFloat(glintScaleY).putFloat(glintOffsetY).putFloat(0.0f);
            // armorGlintRow0/1
            u.putFloat(glintScaleX).putFloat(0.0f).putFloat(glintOffsetX).putFloat(1.0f);
            u.putFloat(0.0f).putFloat(glintScaleY).putFloat(glintOffsetY).putFloat(0.0f);
        } else {
            double glintSpeed = 1.0;
            float glintStrength = 0.75f;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameRenderer != null && mc.gameRenderer.gameRenderState() != null) {
                OptionsRenderState opts = mc.gameRenderer.gameRenderState().optionsRenderState;
                if (opts != null) {
                    glintSpeed = opts.glintSpeed;
                    glintStrength = (float) opts.glintStrength;
                }
            }
            long tMs = (long) ((double) Util.getMillis() * glintSpeed * GLINT_SPEED_MULT);
            float uShift = (float) (tMs % GLINT_U_PERIOD) / (float) GLINT_U_PERIOD;
            float vShift = (float) (tMs % GLINT_V_PERIOD) / (float) GLINT_V_PERIOD;
            // entityGlintRow0/1 (scale = 0.5f)
            float eM00 = ENTITY_GLINT_SCALE * GLINT_COS;
            float eM01 = -ENTITY_GLINT_SCALE * GLINT_SIN;
            float eM10 = ENTITY_GLINT_SCALE * GLINT_SIN;
            float eM11 = ENTITY_GLINT_SCALE * GLINT_COS;
            u.putFloat(eM00).putFloat(eM01).putFloat(-uShift).putFloat(glintStrength);
            u.putFloat(eM10).putFloat(eM11).putFloat(vShift).putFloat(0.0f);
            // armorGlintRow0/1 (scale = 0.16f)
            float aM00 = ARMOR_GLINT_SCALE * GLINT_COS;
            float aM01 = -ARMOR_GLINT_SCALE * GLINT_SIN;
            float aM10 = ARMOR_GLINT_SCALE * GLINT_SIN;
            float aM11 = ARMOR_GLINT_SCALE * GLINT_COS;
            u.putFloat(aM00).putFloat(aM01).putFloat(-uShift).putFloat(glintStrength);
            u.putFloat(aM10).putFloat(aM11).putFloat(vShift).putFloat(0.0f);
        }
        for (int i = 0; i < 16; i++) {
            u.putInt(0);
        }
        u.flip();
    }

    static int packLightOverlay(int lightCoords, int overlayCoords) {
        int lmU = lightCoords & 0xFF;
        int lmV = (lightCoords >>> 16) & 0xFF;
        int ovU = overlayCoords & 0xFF;
        int ovV = (overlayCoords >>> 16) & 0xFF;
        return lmU | (lmV << 8) | (ovU << 16) | (ovV << 24);
    }
}
