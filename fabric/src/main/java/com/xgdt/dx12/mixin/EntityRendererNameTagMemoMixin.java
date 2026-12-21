package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.NameTagReuse;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Reuses memoized static {@link Component} instances for entity name tags and below-name score
 * displays inside {@code EntityRenderer.extractNameTags}.
 *
 * <p>Verified against MC 26.2 bytecode: {@code
 * extractNameTags(Entity, EntityRenderState, float, double, double)V} invokes {@code
 * EntityRenderer.getNameTag(Entity)} and {@code Entity.belowNameDisplay()}.
 */
@Mixin(value = EntityRenderer.class, remap = false)
public abstract class EntityRendererNameTagMemoMixin<T extends Entity, S extends EntityRenderState> {
    @Shadow
    protected abstract Component getNameTag(T entity);

    @Redirect(
            method = "extractNameTags(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/entity/state/EntityRenderState;FDD)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/EntityRenderer;getNameTag(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/network/chat/Component;"),
            remap = false)
    private Component dx12$reuseNameTag(EntityRenderer<T, S> self, T entity) {
        Component fresh = this.getNameTag(entity);
        return ((NameTagReuse.Memo) entity).dx12$reuseNameTag(fresh);
    }

    @Redirect(
            method = "extractNameTags(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/entity/state/EntityRenderState;FDD)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;belowNameDisplay()Lnet/minecraft/network/chat/Component;"),
            remap = false)
    private Component dx12$reuseScoreText(Entity entity) {
        Component fresh = entity.belowNameDisplay();
        return ((NameTagReuse.Memo) entity).dx12$reuseScoreText(fresh);
    }
}
