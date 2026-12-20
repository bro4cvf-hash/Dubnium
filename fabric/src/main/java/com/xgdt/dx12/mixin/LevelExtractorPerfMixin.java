package com.xgdt.dx12.mixin;

import java.util.List;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 8A: zero-visual-loss optimizations in {@link LevelExtractor}:
 * <ul>
 *   <li>Skips the entire entity outline target clear / pass / blit when no extracted entity glows.</li>
 *   <li>Caches {@link Util#getMillis()} once per frame inside {@code extractVisibleBlockEntities}.</li>
 * </ul>
 */
@Mixin(LevelExtractor.class)
public class LevelExtractorPerfMixin {
    @Shadow
    @Final
    private LevelRenderState levelRenderState;

    @Unique
    private long dx12_extractBlockEntityMillis;

    @Inject(method = "shouldShowEntityOutlines", at = @At("RETURN"), cancellable = true, remap = false)
    private void dx12_skipEmptyEntityOutlines(Camera camera, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            return;
        }
        final List<EntityRenderState> states = this.levelRenderState.entityRenderStates;
        for (int i = 0, n = states.size(); i < n; i++) {
            if (states.get(i).appearsGlowing()) {
                return;
            }
        }
        cir.setReturnValue(false);
    }

    @Inject(method = "extractVisibleBlockEntities", at = @At("HEAD"), remap = false)
    private void dx12_cacheBlockEntityMillis(
            Camera camera, float partialTick, LevelRenderState levelRenderState, CallbackInfo ci) {
        this.dx12_extractBlockEntityMillis = Util.getMillis();
    }

    @Redirect(
            method = "extractVisibleBlockEntities",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/Util;getMillis()J"),
            remap = false)
    private long dx12_getCachedBlockEntityMillis() {
        return this.dx12_extractBlockEntityMillis;
    }
}
