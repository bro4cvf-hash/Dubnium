package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.gui.ExtraTogglesPolicy;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import net.minecraft.client.renderer.blockentity.PistonHeadRenderer;
import net.minecraft.client.renderer.blockentity.state.BeaconRenderState;
import net.minecraft.client.renderer.blockentity.state.PistonHeadRenderState;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.ArmorStandRenderer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.ItemFrameRenderer;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.painting.Painting;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 7B: User-configurable entity, block-entity, beacon beam, and name tag toggles.
 *
 * <p>All toggles default to vanilla-faithful values in {@link Dx12Config}; zero visual
 * change unless the user explicitly disables an option.
 *
 * <p>Nested mixin classes (all must be registered in {@code gl4dx12.mixins.json}):
 * <ul>
 *   <li>{@code ExtraEntityTogglesMixin$EntityRenderDispatcherMixin}</li>
 *   <li>{@code ExtraEntityTogglesMixin$PistonHeadRendererMixin}</li>
 *   <li>{@code ExtraEntityTogglesMixin$BeaconRendererMixin}</li>
 *   <li>{@code ExtraEntityTogglesMixin$AvatarNameTagMixin}</li>
 *   <li>{@code ExtraEntityTogglesMixin$ArmorStandNameTagMixin}</li>
 *   <li>{@code ExtraEntityTogglesMixin$ItemFrameNameTagMixin}</li>
 * </ul>
 */
public final class ExtraEntityTogglesMixin {

    public static final int MIN_BEACON_BEAM_HEIGHT = 32;
    public static final int MAX_BEACON_BEAM_HEIGHT = 512;

    private ExtraEntityTogglesMixin() {
    }

    /** Clamps a user-configured beacon beam maximum height to {@code [32, 512]}. */
    public static int clampBeaconBeamHeight(int height) {
        if (height < MIN_BEACON_BEAM_HEIGHT) {
            return MIN_BEACON_BEAM_HEIGHT;
        }
        if (height > MAX_BEACON_BEAM_HEIGHT) {
            return MAX_BEACON_BEAM_HEIGHT;
        }
        return height;
    }

    /**
     * Computes the visible height for a beacon beam segment starting at {@code yOffset}
     * with nominal {@code segmentHeight} against a clamped {@code maxHeight}.
     * Returns {@code 0} when the segment is completely above {@code maxHeight} or empty.
     */
    public static int computeClampedSegmentHeight(int yOffset, int segmentHeight, int maxHeight) {
        int limit = clampBeaconBeamHeight(maxHeight);
        if (segmentHeight <= 0 || yOffset >= limit) {
            return 0;
        }
        int remaining = limit - Math.max(0, yOffset);
        return Math.min(segmentHeight, remaining);
    }

    /**
     * Injects at {@code HEAD} of {@link EntityRenderDispatcher#shouldRender} so it does not
     * conflict with {@link EntityCullingMixin} (which injects at {@code RETURN}).
     */
    @Mixin(EntityRenderDispatcher.class)
    public static class EntityRenderDispatcherMixin {

        @Inject(
            method = "shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDF)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private <E extends Entity> void dx12$applyExtraEntityToggles(
            E entity,
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            float partialTick,
            CallbackInfoReturnable<Boolean> cir
        ) {
            Dx12Config cfg = Dx12Config.getInstance();
            if (entity instanceof ItemFrame && !cfg.isRenderItemFrame()) {
                cir.setReturnValue(false);
            } else if (entity instanceof ArmorStand && !cfg.isRenderArmorStand()) {
                cir.setReturnValue(false);
            } else if (entity instanceof Painting && !cfg.isRenderPainting()) {
                cir.setReturnValue(false);
            }
        }
    }

    @Mixin(PistonHeadRenderer.class)
    public static class PistonHeadRendererMixin {

        @Inject(
            method = "submit(Lnet/minecraft/client/renderer/blockentity/state/PistonHeadRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$togglePistonRender(
            PistonHeadRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
        ) {
            if (!Dx12Config.getInstance().isRenderPiston()) {
                ci.cancel();
            }
        }
    }

    @Mixin(BeaconRenderer.class)
    public static class BeaconRendererMixin {

        @Inject(
            method = "submit(Lnet/minecraft/client/renderer/blockentity/state/BeaconRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleBeaconBeamSubmit(
            BeaconRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
        ) {
            Dx12Config cfg = Dx12Config.getInstance();
            if (!cfg.isRenderBeaconBeam() || state == null || state.sections == null || state.sections.isEmpty()) {
                ci.cancel();
                return;
            }
            if (cfg.isBeaconFrustumCull()
                    && cameraRenderState != null
                    && cameraRenderState.cullFrustum != null
                    && state.blockPos != null) {
                BlockPos pos = state.blockPos;
                int totalHeight = 0;
                for (int i = 0, n = state.sections.size(); i < n; i++) {
                    BeaconRenderState.Section sec = state.sections.get(i);
                    totalHeight += sec != null ? sec.height() : 0;
                }
                int maxH = ExtraTogglesPolicy.clampBeaconBeamHeight(cfg.getBeaconBeamMaxHeight());
                double topY = pos.getY() + Math.min(Math.max(1, totalHeight), maxH);
                double pad = BeaconRenderer.BEAM_GLOW_RADIUS;
                int res = ((FrustumAccessor) cameraRenderState.cullFrustum).dx12$cubeInFrustum(
                    pos.getX() - pad,
                    pos.getY(),
                    pos.getZ() - pad,
                    pos.getX() + 1.0 + pad,
                    topY,
                    pos.getZ() + 1.0 + pad
                );
                if (res >= 0) {
                    ci.cancel();
                }
            }
        }

        @Inject(
            method = "submitBeaconBeam(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/resources/Identifier;FFIIIFF)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private static void dx12$toggleBeaconBeamSegment(
            PoseStack poseStack,
            SubmitNodeCollector collector,
            Identifier beamLocation,
            float textureScale,
            float animationTime,
            int yOffset,
            int height,
            int color,
            float beamRadius,
            float glowRadius,
            CallbackInfo ci
        ) {
            Dx12Config cfg = Dx12Config.getInstance();
            if (!cfg.isRenderBeaconBeam()) {
                ci.cancel();
                return;
            }
            if (ExtraTogglesPolicy.computeClampedSegmentHeight(yOffset, height, cfg.getBeaconBeamMaxHeight()) <= 0) {
                ci.cancel();
            }
        }

        @ModifyVariable(
            method = "submitBeaconBeam(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/resources/Identifier;FFIIIFF)V",
            at = @At("HEAD"),
            argsOnly = true,
            index = 6,
            remap = false
        )
        private static int dx12$clampBeaconBeamHeightArg(int height) {
            int maxHeight = ExtraTogglesPolicy.clampBeaconBeamHeight(Dx12Config.getInstance().getBeaconBeamMaxHeight());
            return Math.min(height, maxHeight);
        }
    }

    @Mixin(AvatarRenderer.class)
    public static class AvatarNameTagMixin {

        @Inject(
            method = "shouldShowName(Lnet/minecraft/world/entity/Avatar;D)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$togglePlayerNameTag(
            Avatar entity,
            double distanceToCameraSq,
            CallbackInfoReturnable<Boolean> cir
        ) {
            if (!Dx12Config.getInstance().isRenderPlayerNameTag()) {
                cir.setReturnValue(false);
            }
        }
    }

    @Mixin(ArmorStandRenderer.class)
    public static class ArmorStandNameTagMixin {

        @Inject(
            method = "shouldShowName(Lnet/minecraft/world/entity/decoration/ArmorStand;D)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleArmorStandNameTag(
            ArmorStand entity,
            double distanceToCameraSq,
            CallbackInfoReturnable<Boolean> cir
        ) {
            if (!Dx12Config.getInstance().isRenderArmorStandNameTag()) {
                cir.setReturnValue(false);
            }
        }
    }

    /**
     * Injects into {@link ItemFrameRenderer#shouldShowName}, avoiding any overlap with
     * {@link ItemFrameCacheMixin} (which hooks {@code extractRenderState} and {@code submit}).
     */
    @Mixin(ItemFrameRenderer.class)
    public static class ItemFrameNameTagMixin {

        @Inject(
            method = "shouldShowName(Lnet/minecraft/world/entity/decoration/ItemFrame;D)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleItemFrameNameTag(
            ItemFrame entity,
            double distanceToCameraSq,
            CallbackInfoReturnable<Boolean> cir
        ) {
            if (!Dx12Config.getInstance().isRenderItemFrameNameTag()) {
                cir.setReturnValue(false);
            }
        }
    }
}
