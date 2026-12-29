package com.xgdt.dx12.mixin;

import com.xgdt.dx12.compat.XaeroMinimapHudCache;
import com.xgdt.dx12.compat.XaeroRadarIconCache;
import com.xgdt.dx12.compat.XaeroRegionScanGate;
import com.xgdt.dx12.config.Dx12Config;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Xaero's Minimap / WorldMap 可选兼容节流 mixin（Wave 6B）。
 *
 * <p>{@code @Pseudo} + {@code require = 0} 保证未安装 Xaero 或目标签名变化时静默跳过；
 * 运行时由 {@link Dx12Config#isModCompatXaero()} 总开关控制。
 */
@Pseudo
@Mixin(targets = "xaero.common.minimap.render.MinimapRenderer")
public abstract class XaeroCompatMixin {
    @Inject(method = "renderMinimap", at = @At("HEAD"), remap = false, require = 0)
    private void gl4dx12$onRenderMinimapHead(
        @Coerce Object session,
        @Coerce Object processor,
        int x, int y, int width, int height,
        double scale, float alpha, int radarLimit, float partialTicks,
        @Coerce Object bufferProvider,
        CallbackInfo ci
    ) {
        if (!Dx12Config.getInstance().isModCompatXaero()) {
            return;
        }
        long nowNs = System.nanoTime();
        XaeroRadarIconCache.getInstance().maybeRefresh(nowNs);
        XaeroRegionScanGate.getInstance().beginPass();
    }

    @Inject(method = "renderMinimap", at = @At("RETURN"), remap = false, require = 0)
    private void gl4dx12$onRenderMinimapReturn(
        @Coerce Object session,
        @Coerce Object processor,
        int x, int y, int width, int height,
        double scale, float alpha, int radarLimit, float partialTicks,
        @Coerce Object bufferProvider,
        CallbackInfo ci
    ) {
        if (!Dx12Config.getInstance().isModCompatXaero()) {
            return;
        }
        XaeroMinimapHudCache.getInstance().shouldRedraw(System.nanoTime(), 0.0, 0.0, 0.0, 0.0f, 1.0);
    }
}
