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

    @Unique
    private long dx12_lastCheckNs;

    @Unique
    private boolean dx12_slowMode;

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
        this.dx12_slowMode = false;
        long now = System.nanoTime();
        this.dx12_lastCheckNs = now;
        budget.beginDrain(now);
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
        if (!this.dx12_slowMode && count != 0 && (count & PacketBudget.CHECK_MASK) != 0) {
            return false;
        }
        long now = System.nanoTime();
        if (!this.dx12_slowMode && count != 0) {
            long elapsed = now - this.dx12_lastCheckNs;
            if (PacketBudget.isSlowPacket(elapsed >> PacketBudget.CHECK_SHIFT) || elapsed >= (budget.budgetNs() >> 2)) {
                this.dx12_slowMode = true;
            }
        }
        this.dx12_lastCheckNs = now;
        return budget.shouldStop(false, now);
    }
}
