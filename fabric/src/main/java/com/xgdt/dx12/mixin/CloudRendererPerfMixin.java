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
 */
@Mixin(CloudRenderer.class)
public class CloudRendererPerfMixin {

    @Inject(method = "render", at = @At("HEAD"), cancellable = true, remap = false)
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
