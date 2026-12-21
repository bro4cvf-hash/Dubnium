package com.xgdt.dx12.mixin;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.gui.components.debug.DebugScreenEntryList;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Caches {@link DebugScreenEntryList#getCurrentlyEnabled()} (eliminates per-frame {@code
 * List.copyOf} allocation) and backs {@link DebugScreenEntryList#isCurrentlyEnabled(Identifier)}
 * with a versioned {@link HashSet} (O(1) lookup instead of linear {@code List.contains}).
 *
 * <p>Verified against MC 26.2 bytecode: {@code currentlyEnabledVersion} is incremented whenever
 * {@code currentlyEnabled} is rebuilt. Complements {@code DebugOverlayThrottleMixin}, which calls
 * both methods every frame.
 */
@Mixin(value = DebugScreenEntryList.class, remap = false)
public abstract class DebugEntrySetCacheMixin {
    @Shadow
    @Final
    private List<Identifier> currentlyEnabled;

    @Shadow
    private long currentlyEnabledVersion;

    @Unique
    private List<Identifier> dx12$enabledCopy;

    @Unique
    private long dx12$enabledCopyVersion = Long.MIN_VALUE;

    @Unique
    private Set<Identifier> dx12$enabledSet;

    @Unique
    private long dx12$enabledSetVersion = Long.MIN_VALUE;

    @Inject(
            method = "getCurrentlyEnabled()Ljava/util/Collection;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12$reuseEnabledCopy(CallbackInfoReturnable<Collection<Identifier>> cir) {
        List<Identifier> copy = this.dx12$enabledCopy;
        long version = this.currentlyEnabledVersion;
        if (copy == null || this.dx12$enabledCopyVersion != version) {
            copy = List.copyOf(this.currentlyEnabled);
            this.dx12$enabledCopy = copy;
            this.dx12$enabledCopyVersion = version;
        }
        cir.setReturnValue(copy);
    }

    @Inject(
            method = "isCurrentlyEnabled(Lnet/minecraft/resources/Identifier;)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12$lookupEnabledInSet(
            Identifier location, CallbackInfoReturnable<Boolean> cir) {
        Set<Identifier> set = this.dx12$enabledSet;
        long version = this.currentlyEnabledVersion;
        if (set == null || this.dx12$enabledSetVersion != version) {
            set = new HashSet<>(this.currentlyEnabled);
            this.dx12$enabledSet = set;
            this.dx12$enabledSetVersion = version;
        }
        cir.setReturnValue(set.contains(location));
    }
}
