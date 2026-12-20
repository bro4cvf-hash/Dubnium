package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.gui.TextEffectRun;
import java.util.List;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.font.glyphs.EffectGlyph;
import net.minecraft.network.chat.Style;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 3A: Merges contiguous underline and strikethrough effect quads inside
 * {@code Font$PreparedTextBuilder} into a single {@link TextRenderable} per run.
 *
 * <p>Verified via MC 26.2 bytecode: {@code accept(int, Style, BakedGlyph)} emits
 * strikethrough at {@code EffectGlyph#createEffect} ordinal 0 and underline at ordinal 1.
 * Separate {@link TextEffectRun} trackers allow both effects to coalesce simultaneously
 * across multi-character runs.
 */
@Mixin(targets = "net.minecraft.client.gui.Font$PreparedTextBuilder")
public abstract class TextEffectMergeMixin {
    @Shadow
    private List<TextRenderable> effects;

    @Shadow
    private void markSize(float left, float top, float right, float bottom) {
        throw new AssertionError();
    }

    @Unique
    private final TextEffectRun dx12$strikeRun = new TextEffectRun();

    @Unique
    private final TextEffectRun dx12$underlineRun = new TextEffectRun();

    @Inject(
            method = "accept(ILnet/minecraft/network/chat/Style;Lnet/minecraft/client/gui/font/glyphs/BakedGlyph;)Z",
            at = @At("HEAD")
    )
    private void dx12$resetBrokenRuns(int index, Style style, BakedGlyph glyph, CallbackInfoReturnable<Boolean> cir) {
        if (!style.isStrikethrough()) {
            this.dx12$strikeRun.reset();
        }
        if (!style.isUnderlined()) {
            this.dx12$underlineRun.reset();
        }
    }

    @Redirect(
            method = "accept(ILnet/minecraft/network/chat/Style;Lnet/minecraft/client/gui/font/glyphs/BakedGlyph;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/font/glyphs/EffectGlyph;createEffect(FFFFFIIF)Lnet/minecraft/client/gui/font/TextRenderable;",
                    ordinal = 0
            )
    )
    private TextRenderable dx12$mergeStrikethrough(
            EffectGlyph glyph,
            float x0,
            float y0,
            float x1,
            float y1,
            float depth,
            int color,
            int shadowColor,
            float shadowOffset
    ) {
        return this.dx12$mergeOrCreate(this.dx12$strikeRun, glyph, x0, y0, x1, y1, depth, color, shadowColor, shadowOffset);
    }

    @Redirect(
            method = "accept(ILnet/minecraft/network/chat/Style;Lnet/minecraft/client/gui/font/glyphs/BakedGlyph;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/font/glyphs/EffectGlyph;createEffect(FFFFFIIF)Lnet/minecraft/client/gui/font/TextRenderable;",
                    ordinal = 1
            )
    )
    private TextRenderable dx12$mergeUnderline(
            EffectGlyph glyph,
            float x0,
            float y0,
            float x1,
            float y1,
            float depth,
            int color,
            int shadowColor,
            float shadowOffset
    ) {
        return this.dx12$mergeOrCreate(this.dx12$underlineRun, glyph, x0, y0, x1, y1, depth, color, shadowColor, shadowOffset);
    }

    @Inject(
            method = "addEffect(Lnet/minecraft/client/gui/font/TextRenderable;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dx12$skipMergedEffect(TextRenderable effect, CallbackInfo ci) {
        if (effect == null) {
            ci.cancel();
        }
    }

    @Inject(method = "discardEffects()V", at = @At("HEAD"))
    private void dx12$resetOnDiscard(CallbackInfo ci) {
        this.dx12$strikeRun.reset();
        this.dx12$underlineRun.reset();
    }

    @Unique
    private TextRenderable dx12$mergeOrCreate(
            TextEffectRun run,
            EffectGlyph glyph,
            float x0,
            float y0,
            float x1,
            float y1,
            float depth,
            int color,
            int shadowColor,
            float shadowOffset
    ) {
        if (!Dx12Config.getInstance().isTextEffectMerge()) {
            run.reset();
            return glyph.createEffect(x0, y0, x1, y1, depth, color, shadowColor, shadowOffset);
        }
        if (this.effects != null
                && run.index >= 0
                && run.index < this.effects.size()
                && run.canMerge(x0, y0, y1, depth, color, shadowColor, shadowOffset)) {
            TextRenderable merged = glyph.createEffect(run.x0, y0, x1, y1, depth, color, shadowColor, shadowOffset);
            this.effects.set(run.index, merged);
            run.extendTo(x1);
            this.markSize(merged.left(), merged.top(), merged.right(), merged.bottom());
            return null;
        }
        TextRenderable created = glyph.createEffect(x0, y0, x1, y1, depth, color, shadowColor, shadowOffset);
        int nextIndex = this.effects == null ? 0 : this.effects.size();
        run.set(nextIndex, x0, y0, x1, y1, depth, color, shadowColor, shadowOffset);
        return created;
    }
}
