package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.BlockStateCacheBatch;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Defers {@link BlockState#initCache()} calls inside {@code Blocks#lambda$static$429()V}
 * (invoked via {@code SolidDebugger.runAndDump} from {@code Blocks.<clinit>} in MC 26.3)
 * and runs them in parallel at {@code TAIL} via {@link BlockStateCacheBatch}.
 *
 * <p>{@code Block.BLOCK_STATE_REGISTRY.add(state)} stays untouched on the main thread so
 * numeric block-state IDs preserve exact vanilla ordering.
 */
@Mixin(Blocks.class)
public abstract class BlockStateCacheBatchMixin {

    @Redirect(
        method = "lambda$static$429()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/state/BlockState;initCache()V"
        ),
        remap = false
    )
    private static void dx12$deferInitCache(BlockState state) {
        BlockStateCacheBatch.deferOrInit(state);
    }

    @Inject(method = "lambda$static$429()V", at = @At("TAIL"), remap = false)
    private static void dx12$flushInitCache(CallbackInfo ci) {
        BlockStateCacheBatch.flush();
    }
}
