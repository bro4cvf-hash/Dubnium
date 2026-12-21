package com.xgdt.dx12.dx12;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * DLSS / XeSS 投影抖动、相机矩阵计算与 98-float 原生捕获缓冲打包辅助类。
 */
@Environment(EnvType.CLIENT)
final class DlssFrameMatrices {
    /** 与 native/src/ngx_dlss_render.h 中的 98-float 布局保持一致。 */
    private static final int CAPTURE_FLOAT_COUNT = 98;

    private static final Matrix4f projCol = new Matrix4f();
    private static final Matrix4f jitteredProjCol = new Matrix4f();
    private static final Matrix4f viewCol = new Matrix4f();
    private static final Matrix4f viewProjCol = new Matrix4f();
    private static final Matrix4f invViewProjCol = new Matrix4f();
    private static final Matrix4f jitteredViewProjCol = new Matrix4f();
    private static final Matrix4f invJitteredViewProjCol = new Matrix4f();
    private static final Matrix4f invProjCol = new Matrix4f();
    private static final Matrix4f jitterMat = new Matrix4f();

    private static final Vector3f camUp = new Vector3f();
    private static final Vector3f camRight = new Vector3f();
    private static final Vector3f camFwd = new Vector3f();

    private static final float[] captureData = new float[CAPTURE_FLOAT_COUNT];

    private DlssFrameMatrices() {}

    static void applyProjectionJitter(
        Matrix4f projection,
        CameraRenderState camera,
        boolean jitterActive,
        float jitterX,
        float jitterY,
        int renderWidth,
        int renderHeight
    ) {
        projCol.set(projection);

        if (jitterActive) {
            // 行向量约定下 Pj = T_clip * P；等价于在 NDC 上平移。
            float dx = 2.0f * jitterX / (float) renderWidth;
            float dy = -2.0f * jitterY / (float) renderHeight;
            jitterMat.identity().translation(dx, dy, 0.0f).mul(projection);
            projection.set(jitterMat);
        }
        jitteredProjCol.set(projection);

        // 列向量约定：V = R * T(-pos)；VP = P * V。
        viewCol.set(camera.viewRotationMatrix)
            .translate((float) -camera.pos.x, (float) -camera.pos.y, (float) -camera.pos.z);

        viewProjCol.set(projCol).mul(viewCol);
        invViewProjCol.set(viewProjCol).invert();

        jitteredViewProjCol.set(jitteredProjCol).mul(viewCol);
        invJitteredViewProjCol.set(jitteredViewProjCol).invert();

        invProjCol.set(projCol).invert();

        camUp.set(0.0f, 1.0f, 0.0f).rotate(camera.orientation);
        camRight.set(1.0f, 0.0f, 0.0f).rotate(camera.orientation);
        camFwd.set(0.0f, 0.0f, -1.0f).rotate(camera.orientation);
    }

    static float[] fillCaptureData(
        CameraRenderState camera,
        int renderWidth,
        int renderHeight,
        float jitterX,
        float jitterY
    ) {
        // 行主序 / 行向量约定：JOML 的列主序 get() 正好等于矩阵转置的行主序。
        viewProjCol.get(captureData, 0);
        invViewProjCol.get(captureData, 16);
        invJitteredViewProjCol.get(captureData, 32);
        projCol.get(captureData, 48);
        invProjCol.get(captureData, 64);

        captureData[80] = (float) camera.pos.x;
        captureData[81] = (float) camera.pos.y;
        captureData[82] = (float) camera.pos.z;
        captureData[83] = camUp.x;
        captureData[84] = camUp.y;
        captureData[85] = camUp.z;
        captureData[86] = camRight.x;
        captureData[87] = camRight.y;
        captureData[88] = camRight.z;
        captureData[89] = camFwd.x;
        captureData[90] = camFwd.y;
        captureData[91] = camFwd.z;

        float near = 0.05f;
        float far = camera.depthFar > near ? camera.depthFar : 1024.0f;
        captureData[92] = near;
        captureData[93] = far;

        // 垂直 FOV：JOML perspective 的 m11 = 1 / tan(fov / 2)。
        float m11 = camera.projectionMatrix.m11();
        float fov = m11 > 1.0e-6f ? (2.0f * (float) Math.atan(1.0f / m11))
            : (70.0f * (float) Math.PI / 180.0f);
        captureData[94] = fov;
        captureData[95] = (float) renderWidth / (float) renderHeight;
        captureData[96] = jitterX;
        captureData[97] = jitterY;
        return captureData;
    }

    /** Halton 序列：index 从 1 开始，返回 [0,1)。 */
    static float halton(int index, int base) {
        float result = 0.0f;
        float fraction = 1.0f;
        int i = index;
        while (i > 0) {
            fraction /= base;
            result += fraction * (i % base);
            i /= base;
        }
        return result;
    }
}
