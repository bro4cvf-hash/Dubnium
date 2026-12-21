package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.entity.EntityStateReuse;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 2E: redirects {@link EntityRenderer#createRenderState()} inside
 * {@code EntityRenderer#createRenderState(Entity, float)} through
 * {@link EntityStateReuse#acquireOrCreate}.
 *
 * <p>Also declares {@link EntityHolderMixin} to attach the per-{@link Entity}
 * {@link EntityStateReuse.Holder} fields directly on {@link Entity}.
 */
@Mixin(EntityRenderer.class)
public abstract class EntityStateReuseMixin {

    @Redirect(
            method = "createRenderState(Lnet/minecraft/world/entity/Entity;F)Lnet/minecraft/client/renderer/entity/state/EntityRenderState;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/EntityRenderer;createRenderState()Lnet/minecraft/client/renderer/entity/state/EntityRenderState;"),
            remap = false)
    private EntityRenderState dx12_reuseEntityRenderState(
            EntityRenderer<Entity, EntityRenderState> instance,
            Entity entity,
            float partialTick) {
        if (!Dx12Config.getInstance().isEntityStateReuse()) {
            return instance.createRenderState();
        }
        return EntityStateReuse.acquireOrCreate(instance, entity);
    }

    @Inject(
            method = "createRenderState(Lnet/minecraft/world/entity/Entity;F)Lnet/minecraft/client/renderer/entity/state/EntityRenderState;",
            at = @At("RETURN"),
            remap = false)
    private void dx12_stampDepthBiasBucket(
            Entity entity,
            float partialTick,
            CallbackInfoReturnable<EntityRenderState> cir) {
        EntityRenderState state = cir.getReturnValue();
        if (entity != null && state instanceof EntityStateReuse.EntityIdHolder holder) {
            // Map stable entity.getId() to 1..127 (0 reserved for block entities / untagged).
            holder.dx12_setDepthBiasBucket(Math.floorMod(entity.getId(), 127) + 1);
        }
    }

    @Mixin(EntityRenderState.class)
    public abstract static class EntityRenderStateIdMixin implements EntityStateReuse.EntityIdHolder {
        @Unique
        private int dx12_depthBiasBucket;

        @Override
        public int dx12_getDepthBiasBucket() {
            return this.dx12_depthBiasBucket;
        }

        @Override
        public void dx12_setDepthBiasBucket(int bucket) {
            this.dx12_depthBiasBucket = bucket;
        }
    }

    @Mixin(Entity.class)
    public abstract static class EntityHolderMixin implements EntityStateReuse.Holder {
        @Unique
        private EntityRenderState dx12_reusedState;

        @Unique
        private Object dx12_reusedStateOwner;

        @Unique
        private long dx12_reusedStatePass = Long.MIN_VALUE;

        @Override
        public EntityRenderState dx12_getReusedState() {
            return this.dx12_reusedState;
        }

        @Override
        public void dx12_setReusedState(EntityRenderState state) {
            this.dx12_reusedState = state;
        }

        @Override
        public Object dx12_getReusedStateOwner() {
            return this.dx12_reusedStateOwner;
        }

        @Override
        public void dx12_setReusedStateOwner(Object owner) {
            this.dx12_reusedStateOwner = owner;
        }

        @Override
        public long dx12_getReusedStatePass() {
            return this.dx12_reusedStatePass;
        }

        @Override
        public void dx12_setReusedStatePass(long pass) {
            this.dx12_reusedStatePass = pass;
        }
    }
}
