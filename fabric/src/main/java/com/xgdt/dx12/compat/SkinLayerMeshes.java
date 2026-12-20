package com.xgdt.dx12.compat;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * 3D Skin Layers {@code CustomizableModelPart} 批写辅助（Wave 6B）。
 *
 * <p>通过 {@link MethodHandle} 可选绑定 {@code dev.tr7zw.skinlayers.render.CustomizableModelPart}；
 * 未安装 {@code skinlayers3d} 时所有调用均为安全 no-op。
 */
public final class SkinLayerMeshes {
    /** 单个打包四边形占用的 float 数。 */
    public static final int QUAD_FLOATS = 23;

    private static final String TARGET_CLASS = "dev.tr7zw.skinlayers.render.CustomizableModelPart";
    private static final MethodHandle RENDER_HANDLE = lookupRenderHandle();

    private SkinLayerMeshes() {
    }

    private static MethodHandle lookupRenderHandle() {
        try {
            Class<?> partClass = Class.forName(TARGET_CLASS, false, SkinLayerMeshes.class.getClassLoader());
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            for (var method : partClass.getMethods()) {
                if ("render".equals(method.getName()) && method.getParameterCount() >= 4) {
                    return lookup.unreflect(method);
                }
            }
        } catch (Throwable ignored) {
            // skinlayers3d 未安装或签名变更时静默降级为 no-op
        }
        return null;
    }

    public static boolean isAvailable() {
        return RENDER_HANDLE != null;
    }

    /**
     * 计算容纳 {@code quadCount} 个四边形所需的 float 数组长度。
     */
    public static int floatBufferLength(int quadCount) {
        return Math.max(0, quadCount) * QUAD_FLOATS;
    }

    /**
     * 确保目标数组可容纳指定数量的打包四边形。
     */
    public static float[] ensureCapacity(float[] existing, int quadCount) {
        int needed = floatBufferLength(quadCount);
        if (existing != null && existing.length >= needed) {
            return existing;
        }
        return new float[Math.max(needed, existing != null ? existing.length * 2 : QUAD_FLOATS * 16)];
    }

    /**
     * 通过已解析的 {@link MethodHandle} 尝试调用批写渲染；若不可用则返回 {@code false}。
     */
    public static boolean tryBatchRender(Object part, Object... args) {
        if (RENDER_HANDLE == null || part == null) {
            return false;
        }
        try {
            MethodType type = RENDER_HANDLE.type();
            if (args.length + 1 != type.parameterCount()) {
                return false;
            }
            Object[] invokeArgs = new Object[args.length + 1];
            invokeArgs[0] = part;
            System.arraycopy(args, 0, invokeArgs, 1, args.length);
            RENDER_HANDLE.invokeWithArguments(invokeArgs);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
