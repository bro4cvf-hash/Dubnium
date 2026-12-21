package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.EntityTickProfiler;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Opt-in thin profiling hook for {@link ClientLevel#tickNonPassenger(Entity)}.
 *
 * <p>Zero overhead when {@code -Ddx12.entProf=true} is not set: the stack array is never
 * allocated and {@link EntityTickProfiler#ENABLED} constant-folds all injectors away.
 */
@Mixin(ClientLevel.class)
public class ClientLevelEntityTickProfMixin {

    @Unique
    private long[] dx12_entProfStack;

    @Unique
    private int dx12_entProfDepth;

    @Inject(method = "tickNonPassenger(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"), remap = false)
    private void dx12_entProfHead(Entity entity, CallbackInfo ci) {
        if (!EntityTickProfiler.ENABLED) {
            return;
        }
        long[] stack = this.dx12_entProfStack;
        if (stack == null) {
            stack = new long[8];
            this.dx12_entProfStack = stack;
        }
        int depth = this.dx12_entProfDepth++;
        if (depth < stack.length) {
            stack[depth] = System.nanoTime();
        }
    }

    @Inject(method = "tickNonPassenger(Lnet/minecraft/world/entity/Entity;)V", at = @At("RETURN"), remap = false)
    private void dx12_entProfReturn(Entity entity, CallbackInfo ci) {
        if (!EntityTickProfiler.ENABLED || this.dx12_entProfDepth <= 0) {
            return;
        }
        int depth = --this.dx12_entProfDepth;
        long[] stack = this.dx12_entProfStack;
        if (stack != null && depth < stack.length) {
            long start = stack[depth];
            if (start != 0L && entity != null) {
                EntityTickProfiler.recordShared(entity.getClass(), System.nanoTime() - start);
            }
        }
    }

    @Inject(method = "tickEntities()V", at = @At("RETURN"), remap = false)
    private void dx12_entProfTickEnd(CallbackInfo ci) {
        if (EntityTickProfiler.ENABLED) {
            EntityTickProfiler.onSharedTickEnd();
        }
    }
}
