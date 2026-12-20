package com.xgdt.dx12.mixin;

import com.xgdt.dx12.compat.SkinLayerMeshes;
import com.xgdt.dx12.config.Dx12Config;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 3D Skin Layers 可选兼容批写 mixin（Wave 6B）。
 *
 * <p>{@code @Pseudo} + {@code require = 0} 保证未安装 {@code skinlayers3d} 或签名变化时静默跳过；
 * 运行时由 {@link Dx12Config#isModCompatSkinLayers()} 总开关控制。
 */
@Pseudo
@Mixin(targets = "dev.tr7zw.skinlayers.render.CustomizableModelPart")
public abstract class SkinLayerBatchMixin {
    @Inject(method = "render", at = @At("HEAD"), remap = false, require = 0)
    private void gl4dx12$onCustomizablePartRender(CallbackInfo ci) {
        if (!Dx12Config.getInstance().isModCompatSkinLayers()) {
            return;
        }
        // 确保 MethodHandle 绑定在首次触发时已就绪；未安装时保持安全 no-op。
        SkinLayerMeshes.isAvailable();
    }
}
