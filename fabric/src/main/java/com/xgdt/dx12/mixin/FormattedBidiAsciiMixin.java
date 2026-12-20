package com.xgdt.dx12.mixin;

import java.util.ArrayList;
import net.minecraft.client.resources.language.FormattedBidiReorder;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Unit;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 13B: fast path for {@link FormattedBidiReorder#reorder(FormattedText, boolean)}.
 * <p>
 * Skips {@code SubStringSource.create}, {@code StringDecomposer.feedChar}, and ICU {@code Bidi}
 * when {@code defaultRightToLeft} is {@code false} and every character in the {@link FormattedText}
 * is pure ASCII ({@code < 0x80}). Legacy section-sign formatting codes ({@code §} = {@code 0xA7})
 * and all non-ASCII characters (RTL, Arabic, CJK, emoji, etc.) fall through untouched to vanilla.
 */
@Mixin(FormattedBidiReorder.class)
public class FormattedBidiAsciiMixin {
    @Unique
    private static final ThreadLocal<AsciiScanner> DX12_ASCII_SCANNER =
            ThreadLocal.withInitial(AsciiScanner::new);

    @Unique
    private static Thread dx12_primaryThread;

    @Unique
    private static AsciiScanner dx12_primaryScanner;

    @Inject(method = "reorder", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12_reorderAsciiFast(
            FormattedText text,
            boolean defaultRightToLeft,
            CallbackInfoReturnable<FormattedCharSequence> cir) {
        if (defaultRightToLeft || text == null) {
            return;
        }
        final Thread current = Thread.currentThread();
        Thread primary = dx12_primaryThread;
        final AsciiScanner scanner;
        if (primary == null) {
            dx12_primaryThread = current;
            scanner = new AsciiScanner();
            dx12_primaryScanner = scanner;
        } else if (current == primary) {
            scanner = dx12_primaryScanner;
        } else {
            scanner = DX12_ASCII_SCANNER.get();
        }
        scanner.reset();
        text.visit(scanner, Style.EMPTY);
        if (scanner.nonAscii) {
            scanner.clearRefs();
            return;
        }
        final int count = scanner.count;
        if (count == 0) {
            cir.setReturnValue(FormattedCharSequence.EMPTY);
            return;
        }
        if (count == 1) {
            final String s = scanner.firstText;
            final Style st = scanner.firstStyle;
            scanner.clearRefs();
            cir.setReturnValue(FormattedCharSequence.forward(s, st));
            return;
        }
        final ArrayList<FormattedCharSequence> list = scanner.multi;
        scanner.clearRefs();
        cir.setReturnValue(FormattedCharSequence.composite(list));
    }

    @Unique
    private static final class AsciiScanner implements FormattedText.StyledContentConsumer<Unit> {
        boolean nonAscii;
        int count;
        String firstText;
        Style firstStyle;
        ArrayList<FormattedCharSequence> multi;

        void reset() {
            this.nonAscii = false;
            this.count = 0;
            this.firstText = null;
            this.firstStyle = null;
            this.multi = null;
        }

        void clearRefs() {
            this.firstText = null;
            this.firstStyle = null;
            this.multi = null;
        }

        @Override
        public java.util.Optional<Unit> accept(Style style, String str) {
            final int len = str.length();
            if (len == 0) {
                return java.util.Optional.empty();
            }
            for (int i = 0; i < len; i++) {
                if (str.charAt(i) >= 0x80) {
                    this.nonAscii = true;
                    return FormattedText.STOP_ITERATION;
                }
            }
            final int c = this.count;
            if (c == 0) {
                this.firstStyle = style;
                this.firstText = str;
            } else if (c == 1) {
                final ArrayList<FormattedCharSequence> list = new ArrayList<>(4);
                list.add(FormattedCharSequence.forward(this.firstText, this.firstStyle));
                list.add(FormattedCharSequence.forward(str, style));
                this.multi = list;
                this.firstText = null;
                this.firstStyle = null;
            } else {
                this.multi.add(FormattedCharSequence.forward(str, style));
            }
            this.count = c + 1;
            return java.util.Optional.empty();
        }
    }
}
