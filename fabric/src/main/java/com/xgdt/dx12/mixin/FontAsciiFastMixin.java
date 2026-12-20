package com.xgdt.dx12.mixin;

import net.minecraft.client.gui.Font;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 12B: Fast path for {@link Font#bidirectionalShaping(String)}.
 *
 * <p>Skips ICU {@code ArabicShaping} and {@code Bidi} layout/dir-prop analysis when the input
 * string is null, empty, or pure ASCII (all code units {@code < 0x80}). Non-ASCII strings fall
 * straight through to vanilla {@code bidirectionalShaping}.
 */
@Mixin(value = Font.class, remap = false)
public abstract class FontAsciiFastMixin {
    @Inject(
            method = "bidirectionalShaping(Ljava/lang/String;)Ljava/lang/String;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_fastAsciiBidirectionalShaping(String text, CallbackInfoReturnable<String> cir) {
        if (text == null || text.isEmpty() || dx12_isPureAscii(text)) {
            cir.setReturnValue(text);
        }
    }

    @Unique
    private static boolean dx12_isPureAscii(String text) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) >= 0x80) {
                return false;
            }
        }
        return true;
    }
}
