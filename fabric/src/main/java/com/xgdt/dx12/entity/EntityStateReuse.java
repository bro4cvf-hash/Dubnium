package com.xgdt.dx12.entity;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.dx12.PerfClock;
import net.fabricmc.fabric.api.client.rendering.v1.FabricRenderState;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.client.renderer.entity.state.ArmorStandRenderState;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.BoatRenderState;
import net.minecraft.client.renderer.entity.state.ChickenRenderState;
import net.minecraft.client.renderer.entity.state.CowRenderState;
import net.minecraft.client.renderer.entity.state.CreeperRenderState;
import net.minecraft.client.renderer.entity.state.EndermanRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.EquineRenderState;
import net.minecraft.client.renderer.entity.state.ExperienceOrbRenderState;
import net.minecraft.client.renderer.entity.state.HoldingEntityRenderState;
import net.minecraft.client.renderer.entity.state.HorseRenderState;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import net.minecraft.client.renderer.entity.state.IronGolemRenderState;
import net.minecraft.client.renderer.entity.state.ItemEntityRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.entity.state.MinecartRenderState;
import net.minecraft.client.renderer.entity.state.PigRenderState;
import net.minecraft.client.renderer.entity.state.SheepRenderState;
import net.minecraft.client.renderer.entity.state.SkeletonRenderState;
import net.minecraft.client.renderer.entity.state.SlimeRenderState;
import net.minecraft.client.renderer.entity.state.SquidRenderState;
import net.minecraft.client.renderer.entity.state.VillagerRenderState;
import net.minecraft.client.renderer.entity.state.WitchRenderState;
import net.minecraft.client.renderer.entity.state.ZombieRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.equine.Markings;
import net.minecraft.world.entity.animal.equine.Variant;
import net.minecraft.world.item.ItemStack;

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

    /** Duck interface implemented on {@link EntityRenderState} by {@code EntityStateReuseMixin$EntityRenderStateIdMixin}. */
    public interface EntityIdHolder {
        int dx12_getDepthBiasBucket();

        void dx12_setDepthBiasBucket(int bucket);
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
        return cls == LivingEntityRenderState.class
                || cls == EntityRenderState.class
                || cls == SlimeRenderState.class
                || cls == SheepRenderState.class
                || cls == VillagerRenderState.class
                || cls == ItemEntityRenderState.class
                || cls == ArmorStandRenderState.class
                || cls == ZombieRenderState.class
                || cls == SkeletonRenderState.class
                || cls == CreeperRenderState.class
                || cls == AvatarRenderState.class
                || cls == PigRenderState.class
                || cls == CowRenderState.class
                || cls == ChickenRenderState.class
                || cls == BoatRenderState.class
                || cls == MinecartRenderState.class
                || cls == ExperienceOrbRenderState.class
                || cls == EndermanRenderState.class
                || cls == WitchRenderState.class
                || cls == IronGolemRenderState.class
                || cls == SquidRenderState.class
                || cls == HorseRenderState.class;
    }

    /** Resets transient per-extraction fields before a reused state is handed out. */
    public static void resetState(EntityRenderState state) {
        state.distanceToCameraSq = 0.0D;
        state.nameTag = null;
        state.nameTagAttachment = null;
        state.scoreText = null;
        state.leashStates = null;
        state.shadowPieces.clear();
        if (state instanceof LivingEntityRenderState living) {
            living.headItem.clear();
            living.wornHeadType = null;
            living.wornHeadProfile = null;
            living.bedOrientation = null;
            if (living instanceof ArmedEntityRenderState armed) {
                armed.rightHandItemState.clear();
                armed.leftHandItemState.clear();
                armed.rightHandItemStack = ItemStack.EMPTY;
                armed.leftHandItemStack = ItemStack.EMPTY;
                if (armed instanceof HumanoidRenderState hum) {
                    hum.headEquipment = ItemStack.EMPTY;
                    hum.chestEquipment = ItemStack.EMPTY;
                    hum.legsEquipment = ItemStack.EMPTY;
                    hum.feetEquipment = ItemStack.EMPTY;
                    if (hum instanceof AvatarRenderState avatar) {
                        avatar.parrotOnLeftShoulder = null;
                        avatar.parrotOnRightShoulder = null;
                        avatar.heldOnHead.clear();
                    } else if (hum instanceof EndermanRenderState enderman) {
                        enderman.carriedBlock.clear();
                    }
                }
            } else if (living instanceof HoldingEntityRenderState hold) {
                hold.heldItem.clear();
            } else if (living instanceof PigRenderState pig) {
                pig.saddle = ItemStack.EMPTY;
            } else if (living instanceof IronGolemRenderState golem) {
                golem.flowerBlock.clear();
            } else if (living instanceof EquineRenderState equine) {
                equine.saddle = ItemStack.EMPTY;
                equine.bodyArmorItem = ItemStack.EMPTY;
                equine.isRidden = false;
                equine.animateTail = false;
                equine.eatAnimation = 0.0F;
                equine.standAnimation = 0.0F;
                equine.feedingAnimation = 0.0F;
                if (equine instanceof HorseRenderState horse) {
                    horse.variant = Variant.WHITE;
                    horse.markings = Markings.NONE;
                }
            }
        } else if (state instanceof MinecartRenderState cart && cart.displayBlockModel != null) {
            cart.displayBlockModel.clear();
        }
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
