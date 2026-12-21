package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.TheEndGatewayRenderer;
import net.minecraft.client.renderer.blockentity.state.EndGatewayRenderState;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Native MoreCulling-style zero-allocation frustum culling for End Gateway blocks and beams.
 *
 * <p>Uses {@link FrustumAccessor#dx12$cubeInFrustum} against {@code cameraRenderState.cullFrustum}
 * so off-screen End Gateways and their vertical spawn/cooldown beams are skipped without allocating
 * {@link net.minecraft.world.phys.AABB} objects.
 */
@Mixin(TheEndGatewayRenderer.class)
public abstract class EndGatewayCullMixin {

    @Inject(
        method = "submit(Lnet/minecraft/client/renderer/blockentity/state/EndGatewayRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private void dx12$cullEndGateway(
        EndGatewayRenderState state,
        PoseStack poseStack,
        SubmitNodeCollector collector,
        CameraRenderState cameraRenderState,
        CallbackInfo ci
    ) {
        if (!Dx12Config.getInstance().isEndGatewayCull()
                || state == null
                || cameraRenderState == null
                || cameraRenderState.cullFrustum == null
                || state.blockPos == null) {
            return;
        }
        boolean hasCube = state.facesToShow != null && !state.facesToShow.isEmpty();
        boolean hasBeam = state.height > 0;
        if (!hasCube && !hasBeam) {
            ci.cancel();
            return;
        }
        BlockPos pos = state.blockPos;
        double minX = pos.getX();
        double maxX = minX + 1.0;
        double minY = pos.getY();
        double maxY = minY + 1.0;
        double minZ = pos.getZ();
        double maxZ = minZ + 1.0;
        if (hasBeam) {
            minX -= 0.25;
            maxX += 0.25;
            minZ -= 0.25;
            maxZ += 0.25;
            minY = Math.min(minY, pos.getY() - state.height);
            maxY = Math.max(maxY, pos.getY() + state.height);
        }
        Frustum frustum = cameraRenderState.cullFrustum;
        if (((FrustumAccessor) frustum).dx12$cubeInFrustum(minX, minY, minZ, maxX, maxY, maxZ) >= 0) {
            ci.cancel();
        }
    }
}
