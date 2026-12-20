package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.BitSet;
import java.util.Set;

/**
 * Replaces the {@link BitSet} backing of {@link VisibilitySet} with a single 64-bit
 * {@code long} ({@code 1L << ((d1.ordinal() << 3) + d2.ordinal())}), eliminating
 * {@code BitSet} + {@code long[]} heap allocations per compiled chunk section.
 *
 * <p>Unlike VulkanMod's {@code set(d1, d2, ignored)}, this implementation properly
 * honors {@code boolean value} (OR to set, AND-NOT to clear) and preserves symmetry.
 * When {@link Dx12Config#isVisSetLong()} is {@code false} at construction time,
 * {@link #data} is allocated normally and all methods fall through to vanilla.
 */
@Mixin(VisibilitySet.class)
public abstract class VisibilitySetLongMixin {

    @Unique
    private static final BitSet DX12_SENTINEL = new BitSet(0);

    @Shadow
    @Final
    private BitSet data;

    @Unique
    private long dx12$vis;

    @Redirect(
            method = "<init>",
            at = @At(value = "NEW", target = "(I)Ljava/util/BitSet;"),
            remap = false
    )
    private BitSet dx12$skipBitSet(int nbits) {
        return Dx12Config.getInstance().isVisSetLong() ? DX12_SENTINEL : new BitSet(nbits);
    }

    @Inject(method = "add", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$add(Set<Direction> directions, CallbackInfo ci) {
        if (this.data != DX12_SENTINEL) {
            return;
        }
        long rowMask = 0L;
        for (Direction d : directions) {
            rowMask |= 1L << d.ordinal();
        }
        if (rowMask != 0L) {
            long bits = this.dx12$vis;
            for (int o = 0; o < 6; o++) {
                if ((rowMask & (1L << o)) != 0L) {
                    bits |= rowMask << (o << 3);
                }
            }
            this.dx12$vis = bits;
        }
        ci.cancel();
    }

    @Inject(method = "set", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$set(Direction d1, Direction d2, boolean value, CallbackInfo ci) {
        if (this.data != DX12_SENTINEL) {
            return;
        }
        int o1 = d1.ordinal();
        int o2 = d2.ordinal();
        long mask = (1L << ((o1 << 3) + o2)) | (1L << ((o2 << 3) + o1));
        if (value) {
            this.dx12$vis |= mask;
        } else {
            this.dx12$vis &= ~mask;
        }
        ci.cancel();
    }

    @Inject(method = "setAll", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$setAll(boolean value, CallbackInfo ci) {
        if (this.data != DX12_SENTINEL) {
            return;
        }
        this.dx12$vis = value ? ~0L : 0L;
        ci.cancel();
    }

    @Inject(method = "visibilityBetween", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$visibilityBetween(Direction d1, Direction d2, CallbackInfoReturnable<Boolean> cir) {
        if (this.data != DX12_SENTINEL) {
            return;
        }
        cir.setReturnValue((this.dx12$vis & (1L << ((d1.ordinal() << 3) + d2.ordinal()))) != 0L);
    }
}
