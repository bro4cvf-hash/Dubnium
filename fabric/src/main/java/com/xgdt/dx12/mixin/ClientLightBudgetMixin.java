package com.xgdt.dx12.mixin;

import com.xgdt.dx12.compat.ClientLightBudget;
import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 6A: Budgets {@code ClientLevel#update()} (which invokes {@code pollLightUpdates()} and
 * {@code LevelLightEngine#runLightUpdates()} in MC 26.2) using {@link ClientLightBudget}.
 *
 * <p>Verified via MC 26.2 bytecode on {@code net.minecraft.client.multiplayer.ClientLevel}:
 * {@code public void update()V} calls {@code pollLightUpdates()V} followed by
 * {@code ClientChunkCache.getLightEngine().runLightUpdates()I}.
 */
@Mixin(value = ClientLevel.class, remap = false)
public abstract class ClientLightBudgetMixin {

    @Unique
    private long dx12$lightStartNs;

    @Inject(method = "update()V", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$budgetLightUpdatesHead(CallbackInfo ci) {
        if (!Dx12Config.getInstance().isClientLightBudget()) {
            this.dx12$lightStartNs = 0L;
            return;
        }
        if (!ClientLightBudget.shouldRunCurrentFrame()) {
            this.dx12$lightStartNs = 0L;
            ci.cancel();
            return;
        }
        this.dx12$lightStartNs = System.nanoTime();
    }

    @Inject(method = "update()V", at = @At("RETURN"), remap = false)
    private void dx12$budgetLightUpdatesReturn(CallbackInfo ci) {
        long startNs = this.dx12$lightStartNs;
        if (startNs != 0L) {
            this.dx12$lightStartNs = 0L;
            ClientLightBudget.recordCurrentSpend(startNs);
        }
    }
}
