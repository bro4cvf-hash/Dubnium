package com.xgdt.dx12.mixin;

import com.xgdt.dx12.text.mixinhelp.FontPrepareCacheSupport;
import net.minecraft.client.gui.Font;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 6: 2-way set-associative flat array cache for
 * {@link Font#prepareText(String, float, float, int, boolean, int)}.
 *
 * <p>Verified via MC 26.2 bytecode: {@code Font$PreparedTextBuilder.visit()} and {@code bounds()}
 * never mutate glyph, effect, emptyArea, or bounds state, so cached {@link Font.PreparedText}
 * instances are safely reusable across frames and produce 100% pixel-identical output.
 *
 * <p>Phase 2B: Lock-free per-thread cache in {@link FontPrepareCacheSupport} replaces the permanent
 * {@code dx12_singleThreaded = false} lock latch and nested {@code synchronized} blocks so
 * background text calls never force lock contention onto the render thread.
 */
@Mixin(Font.class)
public abstract class FontPrepareCacheMixin {

    @Unique
    private volatile int dx12_fontId;

    @Shadow
    public abstract boolean isBidirectional();

    @Unique
    private int dx12_getFontId() {
        int id = this.dx12_fontId;
        if (id == 0) {
            id = FontPrepareCacheSupport.nextFontId();
            this.dx12_fontId = id;
        }
        return id;
    }

    @Inject(
            method = "prepareText(Ljava/lang/String;FFIZI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_prepareTextCacheGet(
            String text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        Font.PreparedText cached = FontPrepareCacheSupport.strCacheGet(
                dx12_getFontId(), this.isBidirectional(), text, x, y, color, dropShadow, backgroundColor);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(
            method = "prepareText(Ljava/lang/String;FFIZI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("RETURN"),
            remap = false)
    private void dx12_prepareTextCachePut(
            String text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        FontPrepareCacheSupport.strCachePut(
                dx12_getFontId(), text, color, dropShadow, backgroundColor, cir.getReturnValue());
    }

    @Inject(
            method = "prepareText(Lnet/minecraft/util/FormattedCharSequence;FFIZZI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_prepareSeqCacheGet(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            boolean includeEmpty,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        byte flags = (byte) ((dropShadow ? FontPrepareCacheSupport.FLAG_DROP_SHADOW : 0)
                | (includeEmpty ? FontPrepareCacheSupport.FLAG_INCLUDE_EMPTY : 0));
        Font.PreparedText cached = FontPrepareCacheSupport.seqCacheGet(
                dx12_getFontId(), this.isBidirectional(), text, x, y, color, flags, backgroundColor);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(
            method = "prepareText(Lnet/minecraft/util/FormattedCharSequence;FFIZZI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("RETURN"),
            remap = false)
    private void dx12_prepareSeqCachePut(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            boolean includeEmpty,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        FontPrepareCacheSupport.seqCachePut(dx12_getFontId(), color, backgroundColor, cir.getReturnValue());
    }

    @Inject(
            method = "prepare8xTextOutline(Lnet/minecraft/util/FormattedCharSequence;FFI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_prepare8xTextOutlineCacheGet(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        Font.PreparedText cached = FontPrepareCacheSupport.seqCacheGet(
                dx12_getFontId(),
                this.isBidirectional(),
                text,
                x,
                y,
                color,
                FontPrepareCacheSupport.FLAG_OUTLINE,
                0);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(
            method = "prepare8xTextOutline(Lnet/minecraft/util/FormattedCharSequence;FFI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("RETURN"),
            remap = false)
    private void dx12_prepare8xTextOutlineCachePut(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        FontPrepareCacheSupport.seqCachePut(dx12_getFontId(), color, 0, cir.getReturnValue());
    }
}
