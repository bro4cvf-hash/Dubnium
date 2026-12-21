package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.cull.OcclusionCuller;
import com.xgdt.dx12.entity.GpuEntityManager;
import com.xgdt.dx12.entity.StaticBlockEntityCache;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Skips extraction and submission of block entities (chests, signs, banners, shulker boxes, etc.)
 * that are fully occluded behind opaque full-cube walls or beyond their view distance.
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityCullingMixin {

    @Shadow
    private Vec3 cameraPos;

    @Shadow
    public abstract <E extends BlockEntity, S extends BlockEntityRenderState> BlockEntityRenderer<E, S> getRenderer(E blockEntity);

    @Inject(method = "tryExtractRenderState", at = @At("HEAD"), cancellable = true, remap = false)
    private <E extends BlockEntity, S extends BlockEntityRenderState> void dx12$cullOccludedBlockEntity(
        E blockEntity,
        float partialTick,
        ModelFeatureRenderer.CrumblingOverlay crumblingOverlay,
        boolean isGlobal,
        CallbackInfoReturnable<S> cir
    ) {
        if (blockEntity == null || crumblingOverlay != null || blockEntity.isRemoved()) {
            return;
        }
        BlockEntityRenderer<E, S> renderer = this.getRenderer(blockEntity);
        if (renderer == null || renderer.shouldRenderOffScreen()) {
            return;
        }
        if (!blockEntity.hasLevel() || !blockEntity.getType().isValid(blockEntity.getBlockState())) {
            cir.setReturnValue(null);
            return;
        }
        Vec3 cam = this.cameraPos;
        if (cam != null) {
            int vd = renderer.getViewDistance();
            if (vd > 0) {
                var pos = blockEntity.getBlockPos();
                double dx = (pos.getX() + 0.5) - cam.x;
                double dy = (pos.getY() + 0.5) - cam.y;
                double dz = (pos.getZ() + 0.5) - cam.z;
                if (dx * dx + dy * dy + dz * dz > (double) vd * (double) vd) {
                    cir.setReturnValue(null);
                    return;
                }
            }
        }
        if (OcclusionCuller.isBlockEntityCulled(blockEntity, renderer)) {
            cir.setReturnValue(null);
            return;
        }
        if (StaticBlockEntityCache.getInstance().tryEmitOrPrepare(
                blockEntity, partialTick, crumblingOverlay, isGlobal,
                cam, GpuEntityManager.getInstance())) {
            cir.setReturnValue(null);
        }
    }

    @Inject(method = "submit", at = @At("HEAD"), remap = false)
    private <S extends BlockEntityRenderState> void dx12$trackStaticBeSubmit(
        S state,
        PoseStack poseStack,
        SubmitNodeCollector collector,
        CameraRenderState cameraRenderState,
        CallbackInfo ci
    ) {
        if (state == null || poseStack == null || !StaticBlockEntityCache.hasPendingPos()) {
            return;
        }
        StaticBlockEntityCache.getInstance().onBlockEntitySubmit(state, poseStack, this.cameraPos);
    }
}
