package com.xgdt.dx12.cull;

import com.xgdt.dx12.dx12.ReloadInvalidationHook;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;

/**
 * Epoch-versioned culling-box cache for fixed-bounds {@link BlockEntity} instances.
 *
 * <p>In Minecraft 26.2, {@code net.minecraft.client.renderer.blockentity.BlockEntityRenderer}
 * is an interface without a {@code getRenderBoundingBox(BlockEntity)} method. {@link #FIXED_BOUNDS}
 * reflects whether a renderer class defines a custom {@code getRenderBoundingBox(BlockEntity)}
 * override; vanilla renderers resolve to {@code true} (fixed unit-block bounds), while custom
 * dynamic renderers resolve to {@code false} and bypass caching.
 */
public final class BlockEntityCullBox {
    public static final AtomicInteger RENDERER_EPOCH = new AtomicInteger(1);

    public static final ClassValue<Boolean> FIXED_BOUNDS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return !definesGetRenderBoundingBox(type);
        }
    };

    static {
        ReloadInvalidationHook.onResourceReload(BlockEntityCullBox::bumpEpoch);
    }

    private BlockEntityCullBox() {}

    /**
     * Duck interface implemented by {@code BlockEntityCullBoxMixin} on {@link BlockEntity}.
     */
    public interface Holder {
        AABB dx12$getCachedCullBox();

        int dx12$getCachedCullBoxEpoch();

        void dx12$setCachedCullBox(AABB box, int epoch);
    }

    /**
     * Lightweight pure-Java {@link Holder} implementation for unit tests.
     */
    public static final class BoxSlot implements Holder {
        private AABB box;
        private int epoch;

        @Override
        public AABB dx12$getCachedCullBox() {
            return this.box;
        }

        @Override
        public int dx12$getCachedCullBoxEpoch() {
            return this.epoch;
        }

        @Override
        public void dx12$setCachedCullBox(AABB box, int epoch) {
            this.box = box;
            this.epoch = epoch;
        }
    }

    public static int currentEpoch() {
        return RENDERER_EPOCH.get();
    }

    public static int bumpEpoch() {
        return RENDERER_EPOCH.incrementAndGet();
    }

    public static void resetEpochForTest() {
        RENDERER_EPOCH.set(1);
    }

    /**
     * Returns {@code true} when {@code rendererClass} does not define a custom
     * {@code getRenderBoundingBox(BlockEntity)} method.
     */
    public static boolean isFixedBounds(Class<?> rendererClass) {
        return rendererClass != null && FIXED_BOUNDS.get(rendererClass);
    }

    public static boolean isFixedBoundsRenderer(Object renderer) {
        return renderer != null && FIXED_BOUNDS.get(renderer.getClass());
    }

    /**
     * Returns a cached unit-block {@link AABB} for fixed-bounds block entities,
     * invalidated automatically when {@link #RENDERER_EPOCH} advances.
     */
    public static AABB getOrCompute(BlockEntity be, Object renderer) {
        if (be == null) {
            return null;
        }
        BlockPos pos = be.getBlockPos();
        if (be instanceof Holder holder && renderer != null) {
            return getOrCompute(holder, pos, renderer.getClass());
        }
        return new AABB(pos);
    }

    /**
     * Pure helper usable without constructing a Minecraft {@link BlockEntity}.
     */
    public static AABB getOrCompute(Holder holder, BlockPos pos, Class<?> rendererClass) {
        if (pos == null) {
            return null;
        }
        if (holder == null || !isFixedBounds(rendererClass)) {
            return new AABB(pos);
        }
        int epoch = RENDERER_EPOCH.get();
        AABB cached = holder.dx12$getCachedCullBox();
        if (cached != null && holder.dx12$getCachedCullBoxEpoch() == epoch) {
            return cached;
        }
        AABB computed = new AABB(pos);
        holder.dx12$setCachedCullBox(computed, epoch);
        return computed;
    }

    private static boolean definesGetRenderBoundingBox(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if ("getRenderBoundingBox".equals(method.getName())
                        && method.getParameterCount() == 1
                        && method.getParameterTypes()[0].isAssignableFrom(BlockEntity.class)) {
                    return true;
                }
            }
        }
        return false;
    }
}
