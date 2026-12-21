package com.xgdt.dx12.entity;

import java.nio.ByteBuffer;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Matrix4fc;

/**
 * Zero-allocation recursive {@link ModelPart} hierarchy walker and affine 4x3 matrix stack
 * for {@link GpuEntityManager}.
 */
final class GpuEntityPartWalker {
    private static final int MAX_STACK_DEPTH = 16;
    private static final float INV_16 = 1.0f / 16.0f;

    // Flat affine 4x3 row-major matrix stack: 12 floats per depth level (no PoseStack/Quaternionf allocs).
    private final float[] matStack = new float[MAX_STACK_DEPTH * 12];

    void loadRootPose(Matrix4fc pose) {
        // Convert JOML column-major Matrix4fc to row-major 4x3 affine matrix at stack depth 0.
        float[] s = this.matStack;
        s[0] = pose.m00(); s[1] = pose.m10(); s[2] = pose.m20(); s[3] = pose.m30();
        s[4] = pose.m01(); s[5] = pose.m11(); s[6] = pose.m21(); s[7] = pose.m31();
        s[8] = pose.m02(); s[9] = pose.m12(); s[10] = pose.m22(); s[11] = pose.m32();
    }

    /**
     * Recursive zero-alloc ModelPart walker matching {@code ModelPart.translateAndRotate} bit-for-bit:
     * {@code translate(x/16, y/16, z/16) -> rotationZYX(zRot, yRot, xRot) -> scale(xScale, yScale, zScale)}.
     */
    int walkPart(
            GpuEntityGeometryCache geometryCache,
            ModelPart part, int depth, ByteBuffer dst, int pass,
            int tintedColor, int lightOverlay, int skinSlot, int flags,
            float u0, float v0, float u1, float v1, int depthBiasBucket) {
        if (!part.visible) {
            return 0;
        }
        GpuEntityGeometryCache.BakedPart baked = geometryCache.getOrBake(part);
        if (baked == null) {
            return -1;
        }
        if (!baked.hasGeometry && baked.children.length == 0) {
            return 0;
        }
        if (depth + 1 >= MAX_STACK_DEPTH) {
            return 0;
        }

        float[] s = this.matStack;
        int pOff = depth * 12;
        int cOff = (depth + 1) * 12;

        float pm00 = s[pOff],     pm01 = s[pOff + 1], pm02 = s[pOff + 2],  pm03 = s[pOff + 3];
        float pm10 = s[pOff + 4], pm11 = s[pOff + 5], pm12 = s[pOff + 6],  pm13 = s[pOff + 7];
        float pm20 = s[pOff + 8], pm21 = s[pOff + 9], pm22 = s[pOff + 10], pm23 = s[pOff + 11];

        // 1. translate(x/16, y/16, z/16)
        float tx = part.x * INV_16;
        float ty = part.y * INV_16;
        float tz = part.z * INV_16;
        float cm03 = pm00 * tx + pm01 * ty + pm02 * tz + pm03;
        float cm13 = pm10 * tx + pm11 * ty + pm12 * tz + pm13;
        float cm23 = pm20 * tx + pm21 * ty + pm22 * tz + pm23;

        // 2. rotationZYX(zRot, yRot, xRot)
        float cm00, cm01, cm02, cm10, cm11, cm12, cm20, cm21, cm22;
        if (part.xRot != 0.0f || part.yRot != 0.0f || part.zRot != 0.0f) {
            float cx = (float) Math.cos(part.xRot);
            float sx = (float) Math.sin(part.xRot);
            float cy = (float) Math.cos(part.yRot);
            float sy = (float) Math.sin(part.yRot);
            float cz = (float) Math.cos(part.zRot);
            float sz = (float) Math.sin(part.zRot);

            float r00 = cy * cz;
            float r01 = cz * sy * sx - sz * cx;
            float r02 = cz * sy * cx + sz * sx;
            float r10 = cy * sz;
            float r11 = sz * sy * sx + cz * cx;
            float r12 = sz * sy * cx - cz * sx;
            float r20 = -sy;
            float r21 = cy * sx;
            float r22 = cy * cx;

            cm00 = pm00 * r00 + pm01 * r10 + pm02 * r20;
            cm01 = pm00 * r01 + pm01 * r11 + pm02 * r21;
            cm02 = pm00 * r02 + pm01 * r12 + pm02 * r22;
            cm10 = pm10 * r00 + pm11 * r10 + pm12 * r20;
            cm11 = pm10 * r01 + pm11 * r11 + pm12 * r21;
            cm12 = pm10 * r02 + pm11 * r12 + pm12 * r22;
            cm20 = pm20 * r00 + pm21 * r10 + pm22 * r20;
            cm21 = pm20 * r01 + pm21 * r11 + pm22 * r21;
            cm22 = pm20 * r02 + pm21 * r12 + pm22 * r22;
        } else {
            cm00 = pm00; cm01 = pm01; cm02 = pm02;
            cm10 = pm10; cm11 = pm11; cm12 = pm12;
            cm20 = pm20; cm21 = pm21; cm22 = pm22;
        }

        // 3. scale(xScale, yScale, zScale)
        if (part.xScale != 1.0f || part.yScale != 1.0f || part.zScale != 1.0f) {
            float xs = part.xScale;
            float ys = part.yScale;
            float zs = part.zScale;
            cm00 *= xs; cm10 *= xs; cm20 *= xs;
            cm01 *= ys; cm11 *= ys; cm21 *= ys;
            cm02 *= zs; cm12 *= zs; cm22 *= zs;
        }

        s[cOff]     = cm00; s[cOff + 1] = cm01; s[cOff + 2]  = cm02; s[cOff + 3]  = cm03;
        s[cOff + 4] = cm10; s[cOff + 5] = cm11; s[cOff + 6]  = cm12; s[cOff + 7]  = cm13;
        s[cOff + 8] = cm20; s[cOff + 9] = cm21; s[cOff + 10] = cm22; s[cOff + 11] = cm23;

        int emitted = 0;
        if (!part.skipDraw && baked.hasGeometry) {
            if (dst.remaining() < GpuEntityManager.PART_INSTANCE_BYTES) {
                return -1;
            }
            int partStartPos = dst.position();
            dst.putFloat(cm00).putFloat(cm01).putFloat(cm02).putFloat(cm03);
            dst.putFloat(cm10).putFloat(cm11).putFloat(cm12).putFloat(cm13);
            dst.putFloat(cm20).putFloat(cm21).putFloat(cm22).putFloat(cm23);
            dst.putInt(tintedColor);
            dst.putInt(lightOverlay);
            dst.putInt(skinSlot);
            dst.putInt(flags);
            dst.putInt(baked.baseIndex);
            dst.putInt(baked.indexCount);
            dst.putInt(baked.baseVertex);
            dst.putFloat(u0);
            dst.putFloat(v0);
            dst.putFloat(u1);
            dst.putFloat(v1);
            dst.putInt(depthBiasBucket);
            if (StaticBlockEntityCache.isCapturing()) {
                StaticBlockEntityCache.getInstance().recordCapturedPart(dst, partStartPos, pass);
            }
            emitted = 1;
        }

        ModelPart[] children = baked.children;
        for (int i = 0; i < children.length; i++) {
            int sub = walkPart(geometryCache, children[i], depth + 1, dst, pass, tintedColor,
                lightOverlay, skinSlot, flags, u0, v0, u1, v1, depthBiasBucket);
            if (sub < 0) {
                return -1;
            }
            emitted += sub;
        }
        return emitted;
    }
}
