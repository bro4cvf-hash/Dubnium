package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.entity.NameTagReuse;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.MutableComponent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Identity-caches {@link Font#width(FormattedText)} for memoized name-tag {@link MutableComponent}
 * instances in {@link SubmitNodeCollection#submitNameTag}.
 *
 * <p>Verified against MC 26.2 bytecode. Complements {@code StringWidthCacheMixin}, which
 * intentionally skips {@code Font.width(FormattedText)}.
 */
@Mixin(value = SubmitNodeCollection.class, priority = 900, remap = false)
public abstract class NameTagWidthCacheMixin {
    @Redirect(
            method = "submitNameTag(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/world/phys/Vec3;ILnet/minecraft/network/chat/Component;ZILnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/Font;width(Lnet/minecraft/network/chat/FormattedText;)I"),
            remap = false)
    private int dx12$cachedNameWidth(Font font, FormattedText text) {
        if (!(text instanceof MutableComponent component) || !RenderSystem.isOnRenderThread()) {
            return font.width(text);
        }
        int width = NameTagReuse.width(font, component);
        if (width == NameTagReuse.NO_WIDTH) {
            width = font.width(text);
            NameTagReuse.putWidth(font, component, width);
        }
        return width;
    }
}
