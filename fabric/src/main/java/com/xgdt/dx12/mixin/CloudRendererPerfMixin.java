package com.xgdt.dx12.mixin;

import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.util.ARGB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 14B: fast-path early exits in {@link CloudRenderer#render}.
 *
 * <p>MC 26.2 already caches cloud mesh rebuilds by {@code (prevCellX, prevCellZ,
 * prevRelativeCameraPos, prevCloudStatus)}, so this mixin avoids redundant ring-buffer
 * checks, UBO mapping, {@code Vector4f} allocation, dynamic uniform writes, and render
 * pass creation when clouds are disabled, fully transparent, or strictly beyond the
 * configured cloud render distance.
 *
 * <p>Wave 4D inspection of MC 26.2 {@code CloudRenderer#render} bytecode:
 * <ul>
 *   <li>MC 26.2 issues a <em>single</em> {@code drawIndexed(6 * quadCount, 1, 0, 0, 0)} call
 *       into {@code cloudsTarget} (falling back to {@code mainRenderTarget} when null).</li>
 *   <li>{@code RenderPipelines.CLOUDS} (fancy) and {@code RenderPipelines.FLAT_CLOUDS} both
 *       derive from {@code CLOUDS_SNIPPET}, which pairs
 *       {@code ColorTargetState(BlendFunction.TRANSLUCENT)} with
 *       {@code DepthStencilState.DEFAULT} (depth test + depth write enabled). Fancy clouds
 *       keep back-face culling enabled; flat clouds set {@code withCull(false)}.</li>
 *   <li>MC 26.2 does <strong>not</strong> perform a depth-only prepass for fancy clouds.
 *       Issuing a second draw with {@code RenderPipelines.CLOUDS} would double-blend and
 *       corrupt transparency, so {@link com.xgdt.dx12.config.Dx12Config#isFancyCloudPrepass()}
 *       is intentionally not wired to a duplicate draw here; a true prepass requires a
 *       dedicated depth-only ({@code writeColor = false}) + color ({@code EQUAL} depth test,
 *       {@code writeDepth = false}) pipeline pair.</li>
 * </ul>
 */
@Mixin(CloudRenderer.class)
public class CloudRendererPerfMixin {

    @Inject(method = "prepare(ILnet/minecraft/client/CloudStatus;FILnet/minecraft/world/phys/Vec3;JF)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$skipInvisibleClouds(
        int color,
        CloudStatus cloudStatus,
        float cloudHeight,
        int cloudDistance,
        Vec3 camPos,
        long gameTime,
        float partialTick,
        CallbackInfo ci
    ) {
        if (cloudStatus == null || cloudStatus == CloudStatus.OFF || ARGB.alpha(color) == 0) {
            ci.cancel();
            return;
        }
        if (camPos != null) {
            double maxVerticalDist = (double) (cloudDistance * 16) + 64.0;
            if (Math.abs((double) cloudHeight - camPos.y) > maxVerticalDist) {
                ci.cancel();
            }
        }
    }
}
