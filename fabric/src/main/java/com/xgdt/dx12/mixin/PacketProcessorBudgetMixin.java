package com.xgdt.dx12.mixin;

import com.xgdt.dx12.network.PacketBudget;
import java.util.Queue;
import net.minecraft.network.PacketProcessor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Time-budgets {@link PacketProcessor#processQueuedPackets()} strictly FIFO on the client
 * {@code "Render thread"} only, leaving the integrated server thread untouched.
 */
@Mixin(value = PacketProcessor.class, remap = false)
public abstract class PacketProcessorBudgetMixin {

    @Shadow
    @Final
    private Thread runningThread;

    @Unique
    private PacketBudget dx12_budget;

    @Unique
    private int dx12_pktCounter;

    @Inject(method = "processQueuedPackets()V", at = @At("HEAD"), remap = false)
    private void dx12_beginPacketBudget(CallbackInfo ci) {
        if (!PacketBudget.ENABLED || PacketBudget.DEFAULT_BUDGET_NS <= 0L) {
            return;
        }
        PacketBudget budget = this.dx12_budget;
        if (budget == null) {
            if (this.runningThread == null || !"Render thread".equals(this.runningThread.getName())) {
                return;
            }
            budget = new PacketBudget();
            this.dx12_budget = budget;
        }
        this.dx12_pktCounter = 0;
        budget.beginDrain(System.nanoTime());
    }

    @Redirect(
            method = "processQueuedPackets()V",
            at = @At(value = "INVOKE", target = "Ljava/util/Queue;isEmpty()Z"),
            remap = false)
    private boolean dx12_isEmptyOrBudgeted(Queue<?> queue) {
        boolean empty = queue.isEmpty();
        PacketBudget budget = this.dx12_budget;
        if (budget == null) {
            return empty;
        }
        if (empty) {
            budget.onQueueEmpty();
            return true;
        }
        int count = this.dx12_pktCounter++;
        if (count != 0 && (count & 7) != 0) {
            return false;
        }
        return budget.shouldStop(false, System.nanoTime());
    }
}
