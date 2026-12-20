package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.AbstractSignRenderer;
import net.minecraft.client.renderer.blockentity.state.SignRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 8B (MoreCulling-style): Culls sign text submission beyond 32 blocks or when the text
 * plane clearly faces away from the camera.
 *
 * <p>Verified via MC 26.2 bytecode: {@code AbstractSignRenderer.submit} only submits front and
 * back text quads (never the wooden sign block itself), and {@code submitSignText} runs with the
 * sign face transform already applied to {@code poseStack.last().pose()}, where local {@code +Z}
 * is the outward face normal and the camera is at the origin in camera-relative coordinates.
 */
@Mixin(value = AbstractSignRenderer.class, remap = false)
public abstract class SignTextCullingMixin {
    @Unique
    private static final double DX12_SIGN_TEXT_MAX_DIST_SQ = 1024.0; // 32^2

    @Unique
    private static final double DX12_SIGN_BACKFACE_COS_SQ = 0.0025; // (-0.05)^2

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/blockentity/state/SignRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_cullDistantSignText(
            SignRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState camera,
            CallbackInfo ci) {
        if (state == null || camera == null) {
            return;
        }
        BlockPos pos = state.blockPos;
        Vec3 camPos = camera.pos;
        if (pos == null || camPos == null) {
            return;
        }
        double dx = (pos.getX() + 0.5) - camPos.x;
        double dy = (pos.getY() + 0.5) - camPos.y;
        double dz = (pos.getZ() + 0.5) - camPos.z;
        if (dx * dx + dy * dy + dz * dz > DX12_SIGN_TEXT_MAX_DIST_SQ) {
            ci.cancel();
        }
    }

    @Inject(
            method = "submitSignText",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_cullBackfaceSignText(
            SignRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            SignText signText,
            CallbackInfo ci) {
        if (signText == null || poseStack == null) {
            return;
        }
        Matrix4f pose = poseStack.last().pose();
        // Column 2 is M * (0, 0, 1): outward face normal in camera-relative space.
        float nx = pose.m20();
        float ny = pose.m21();
        float nz = pose.m22();
        // Column 3 is the face origin relative to the camera; vector to camera is (-tx, -ty, -tz).
        float tx = pose.m30();
        float ty = pose.m31();
        float tz = pose.m32();
        double dot = -((double) nx * tx + (double) ny * ty + (double) nz * tz);
        if (dot >= 0.0) {
            return;
        }
        double lenNSq = (double) nx * nx + (double) ny * ny + (double) nz * nz;
        double lenTSq = (double) tx * tx + (double) ty * ty + (double) tz * tz;
        if (lenNSq > 1.0e-12 && lenTSq > 1.0e-12 && dot * dot > DX12_SIGN_BACKFACE_COS_SQ * lenNSq * lenTSq) {
            ci.cancel();
        }
    }
}
