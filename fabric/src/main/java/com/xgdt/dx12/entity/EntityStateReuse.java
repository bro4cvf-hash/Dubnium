package com.xgdt.dx12.entity;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.dx12.PerfClock;
import net.fabricmc.fabric.api.client.rendering.v1.FabricRenderState;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.ArmorStandRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.ItemEntityRenderState;
import net.minecraft.client.renderer.entity.state.SheepRenderState;
import net.minecraft.client.renderer.entity.state.SlimeRenderState;
import net.minecraft.client.renderer.entity.state.VillagerRenderState;
import net.minecraft.world.entity.Entity;

/**
 * Wave 2E (Polydium MC 26.2 port): pass-scoped {@link EntityRenderState} reuse
 * for a strict exact-class whitelist of high-churn entity render states.
 *
 * <p>Each {@link Entity} implementing {@link Holder} retains its last reusable
 * state, its owning {@link EntityRenderer}, and the monotonic pass id on which
 * it was last handed out. Reusing across passes avoids per-frame allocations
 * while allocating fresh on same-pass double extraction prevents aliasing.
 */
public final class EntityStateReuse {

    /** Duck interface implemented on {@link Entity} by {@code EntityStateReuseMixin$EntityHolderMixin}. */
    public interface Holder {
        EntityRenderState dx12_getReusedState();

        void dx12_setReusedState(EntityRenderState state);

        Object dx12_getReusedStateOwner();

        void dx12_setReusedStateOwner(Object owner);

        long dx12_getReusedStatePass();

        void dx12_setReusedStatePass(long pass);
    }

    private static long currentPass;
    private static long lastObservedFrame = Long.MIN_VALUE;

    private EntityStateReuse() {}

    /**
     * Returns the current monotonic pass counter, automatically advancing
     * whenever {@link PerfClock#frame} changes.
     */
    public static long currentPass() {
        long frame = PerfClock.frame;
        if (frame != lastObservedFrame) {
            lastObservedFrame = frame;
            currentPass++;
        }
        return currentPass;
    }

    /** Explicitly starts a new reuse pass (e.g. for sub-passes within one frame). */
    public static long advancePass() {
        lastObservedFrame = PerfClock.frame;
        return ++currentPass;
    }

    /**
     * Strict exact-class whitelist. Subclasses are intentionally excluded so
     * no unreset subclass fields can leak across passes.
     */
    public static boolean isReusableClass(Class<?> cls) {
        return cls == SlimeRenderState.class
                || cls == SheepRenderState.class
                || cls == VillagerRenderState.class
                || cls == ItemEntityRenderState.class
                || cls == ArmorStandRenderState.class;
    }

    /** Resets transient per-extraction fields before a reused state is handed out. */
    public static void resetState(EntityRenderState state) {
        state.distanceToCameraSq = 0.0D;
        state.nameTag = null;
        state.nameTagAttachment = null;
        state.scoreText = null;
        if (state instanceof FabricRenderState fabricState) {
            fabricState.clearExtraData();
        }
    }

    /**
     * Reuses the entity's cached {@link EntityRenderState} when safe, or
     * delegates to {@link EntityRenderer#createRenderState()}.
     */
    public static EntityRenderState acquireOrCreate(
            EntityRenderer<Entity, EntityRenderState> renderer, Entity entity) {
        if (entity == null || !RenderSystem.isOnRenderThread() || !(entity instanceof Holder holder)) {
            return renderer.createRenderState();
        }

        long pass = currentPass();
        EntityRenderState cached = holder.dx12_getReusedState();
        if (cached != null
                && holder.dx12_getReusedStateOwner() == renderer
                && isReusableClass(cached.getClass())) {
            if (holder.dx12_getReusedStatePass() != pass) {
                holder.dx12_setReusedStatePass(pass);
                resetState(cached);
                return cached;
            }
            // Already handed out during this pass; allocate fresh to avoid aliasing.
            return renderer.createRenderState();
        }

        EntityRenderState created = renderer.createRenderState();
        if (created != null && isReusableClass(created.getClass())) {
            holder.dx12_setReusedState(created);
            holder.dx12_setReusedStateOwner(renderer);
            holder.dx12_setReusedStatePass(pass);
        }
        return created;
    }

    /** Resets pass tracking (for unit tests). */
    public static void resetForTest() {
        currentPass = 0L;
        lastObservedFrame = Long.MIN_VALUE;
    }
}
