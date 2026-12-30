package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;

/**
 * Wave 3C (Polydium MC 26.2 port): sorts contiguous opaque draw runs by pipeline identity hash
 * to reduce pipeline state switches while preserving translucent barriers and submission order.
 *
 * <p>Disabled when {@link ShaderPackManager#isEnabled()} is true or when
 * {@link Dx12Config#isOpaqueBatchPipelineSort()} is false.
 */
public final class BatchOrder {
    private static final int INSERTION_SORT_THRESHOLD = 16;

    private BatchOrder() {
    }

    public static boolean isEnabled() {
        return Dx12Config.getInstance().isOpaqueBatchPipelineSort()
            && ShaderPackManager.getInstance().allowsRasterGpuEngines();
    }

    public static boolean isOpaque(RenderType renderType) {
        return renderType != null && !renderType.hasBlending();
    }

    public static boolean isOpaque(PreparedRenderType renderType) {
        if (renderType == null || renderType.pipeline() == null) {
            return false;
        }
        List<ColorTargetState> colorTargets = renderType.pipeline().getColorTargetStates();
        if (colorTargets == null || colorTargets.isEmpty()) {
            return false;
        }
        ColorTargetState colorTarget = colorTargets.get(0);
        return colorTarget != null && colorTarget.blendFunction().isEmpty();
    }

    public static int pipelineKey(RenderType renderType) {
        return System.identityHashCode(renderType.pipeline());
    }

    public static int pipelineKey(PreparedRenderType renderType) {
        return System.identityHashCode(renderType.pipeline());
    }

    /**
     * Sorts contiguous opaque runs inside {@code items} in-place by {@code pipelineKey},
     * leaving non-opaque (translucent) elements fixed as ordering barriers.
     */
    public static <T> void sortOpaqueRuns(
        List<T> items,
        Predicate<? super T> isOpaque,
        ToIntFunction<? super T> pipelineKey
    ) {
        int size = items.size();
        if (size < 2) {
            return;
        }
        int i = 0;
        while (i < size) {
            while (i < size && !isOpaque.test(items.get(i))) {
                i++;
            }
            int start = i;
            while (i < size && isOpaque.test(items.get(i))) {
                i++;
            }
            int end = i;
            if (end - start >= 2 && isOutOfOrder(items, start, end, pipelineKey)) {
                sortSingleRun(items, start, end, pipelineKey);
            }
        }
    }

    /**
     * Sorts contiguous opaque runs inside parallel lists {@code keys} and {@code values}
     * in lockstep by {@code pipelineKey(key)}, keeping translucent entries fixed as barriers.
     */
    public static <K, V> void sortOpaqueRunsParallel(
        List<K> keys,
        List<V> values,
        Predicate<? super K> isOpaque,
        ToIntFunction<? super K> pipelineKey
    ) {
        int size = keys.size();
        if (size < 2 || values.size() != size) {
            return;
        }
        int i = 0;
        while (i < size) {
            while (i < size && !isOpaque.test(keys.get(i))) {
                i++;
            }
            int start = i;
            while (i < size && isOpaque.test(keys.get(i))) {
                i++;
            }
            int end = i;
            if (end - start >= 2 && isOutOfOrder(keys, start, end, pipelineKey)) {
                sortParallelRun(keys, values, start, end, pipelineKey);
            }
        }
    }

    /**
     * Convenience entry point for {@code RenderTypeFeatureRenderer$Group}.
     */
    public static void sortPreparedRenderTypeGroup(
        List<PreparedRenderType> drawRenderTypes,
        List<?> draws
    ) {
        if (drawRenderTypes == null || draws == null || drawRenderTypes.size() < 2) {
            return;
        }
        sortOpaqueRunsParallel(drawRenderTypes, draws, BatchOrder::isOpaque, BatchOrder::pipelineKey);
    }

    private static <T> boolean isOutOfOrder(
        List<T> items,
        int start,
        int end,
        ToIntFunction<? super T> pipelineKey
    ) {
        int prev = pipelineKey.applyAsInt(items.get(start));
        for (int i = start + 1; i < end; i++) {
            int curr = pipelineKey.applyAsInt(items.get(i));
            if (curr < prev) {
                return true;
            }
            prev = curr;
        }
        return false;
    }

    private static <T> void sortSingleRun(
        List<T> items,
        int start,
        int end,
        ToIntFunction<? super T> pipelineKey
    ) {
        int len = end - start;
        if (len <= INSERTION_SORT_THRESHOLD) {
            for (int i = start + 1; i < end; i++) {
                T item = items.get(i);
                int key = pipelineKey.applyAsInt(item);
                int j = i - 1;
                while (j >= start && pipelineKey.applyAsInt(items.get(j)) > key) {
                    items.set(j + 1, items.get(j));
                    j--;
                }
                items.set(j + 1, item);
            }
            return;
        }
        items.subList(start, end).sort(Comparator.comparingInt(pipelineKey));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static <K, V> void sortParallelRun(
        List<K> keys,
        List<V> values,
        int start,
        int end,
        ToIntFunction<? super K> pipelineKey
    ) {
        int len = end - start;
        if (len <= INSERTION_SORT_THRESHOLD) {
            for (int i = start + 1; i < end; i++) {
                K keyItem = keys.get(i);
                V valItem = values.get(i);
                int key = pipelineKey.applyAsInt(keyItem);
                int j = i - 1;
                while (j >= start && pipelineKey.applyAsInt(keys.get(j)) > key) {
                    keys.set(j + 1, keys.get(j));
                    values.set(j + 1, values.get(j));
                    j--;
                }
                keys.set(j + 1, keyItem);
                values.set(j + 1, valItem);
            }
            return;
        }

        Integer[] order = new Integer[len];
        int[] sortKeys = new int[len];
        List<K> keySnap = new ArrayList<>(len);
        List<V> valSnap = new ArrayList<>(len);
        for (int i = 0; i < len; i++) {
            order[i] = i;
            K k = keys.get(start + i);
            sortKeys[i] = pipelineKey.applyAsInt(k);
            keySnap.add(k);
            valSnap.add(values.get(start + i));
        }
        Arrays.sort(order, (a, b) -> Integer.compare(sortKeys[a], sortKeys[b]));
        for (int i = 0; i < len; i++) {
            int src = order[i];
            keys.set(start + i, keySnap.get(src));
            values.set(start + i, valSnap.get(src));
        }
    }
}
