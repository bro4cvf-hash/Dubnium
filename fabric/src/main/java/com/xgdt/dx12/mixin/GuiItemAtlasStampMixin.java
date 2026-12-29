package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.gui.GuiItemGlintOverlay;
import com.xgdt.dx12.gui.GuiItemStampCache;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Throttles redraws of animated items in {@link GuiItemAtlas} using {@link GuiItemStampCache}
 * and coordinates with {@link GuiItemGlintOverlay} for optional glint splitting.
 *
 * <p>Verified MC 26.2 bytecode contract ({@code DynamicAtlasAllocator}):
 * <ul>
 *   <li>Vanilla calls {@code allocator.getOrAllocate(state.getModelIdentity(), state.isAnimated())}.</li>
 *   <li>{@code endFrame()} calls {@code freeSlotIf((k, s) -> s.discardAfterFrame)}, so animated slots
 *       with {@code discardAfterFrame = true} are freed and can be recycled/overwritten next frame.</li>
 *   <li>For stampable animated items (no {@code SpecialModelRenderer}), we pass
 *       {@code discardAfterFrame = false} and redraw only when the bit-packed stamp changes:
 *       {@code FLAG_SPRITE} updates on sprite tick (20 Hz), {@code FLAG_FOIL} updates on
 *       {@link GuiItemStampCache#GLINT_STEP_MS} (~16.7 Hz) or {@code glintEpoch} change, and
 *       {@code FLAG_GLINT} keeps the atlas slot completely stable across glint frames while
 *       baking without standard foil.</li>
 *   <li>Cache automatically invalidates on resource reload (via {@code ReloadInvalidationHook}),
 *       atlas {@code close()}, and texture/slot size changes.</li>
 * </ul>
 * </p>
 */
@Mixin(GuiItemAtlas.class)
public abstract class GuiItemAtlasStampMixin {

    @Shadow @Final private DynamicAtlasAllocator<Object> allocator;
    @Shadow @Final private int textureSize;
    @Shadow @Final private int slotTextureSize;
    @Shadow @Final private GpuTextureView textureView;

    @Shadow
    protected abstract void drawToSlot(int x, int y, boolean clear, ItemStackRenderState state);

    @Unique
    private final GuiItemStampCache dx12$stampCache = new GuiItemStampCache();

    @Unique
    private int dx12$lastTextureSize = -1;

    @Unique
    private int dx12$lastSlotTextureSize = -1;

    @Inject(method = "getOrUpdate", at = @At("HEAD"), cancellable = true)
    private void dx12$getOrUpdateStamped(TrackingItemStackRenderState state,
                                         CallbackInfoReturnable<GuiItemAtlas.SlotView> cir) {
        if (!GuiItemGlintOverlay.handlesAvailable()
                || !state.isAnimated()
                || !Dx12Config.getInstance().isGuiItemStampThrottle()) {
            return;
        }

        if (this.textureSize != this.dx12$lastTextureSize
                || this.slotTextureSize != this.dx12$lastSlotTextureSize) {
            this.dx12$stampCache.clear();
            this.dx12$lastTextureSize = this.textureSize;
            this.dx12$lastSlotTextureSize = this.slotTextureSize;
        }

        int reasons = GuiItemGlintOverlay.classifyReasons(state);
        if (reasons <= 0) {
            // Unstamped animated item (special renderer, empty/unknown, or no classified reason):
            // fall through to vanilla so it gets discardAfterFrame = true and redraws every frame.
            return;
        }

        Object key = state.getModelIdentity();
        if (key == null) {
            return;
        }

        // Keep the slot alive across endFrame() (discardAfterFrame = false) so pixels remain intact.
        DynamicAtlasAllocator.Slot slot = this.allocator.getOrAllocate(key, false);
        if (slot == null) {
            cir.setReturnValue(null);
            return;
        }

        long spriteTick = (reasons & GuiItemStampCache.FLAG_SPRITE) != 0
                ? GuiItemGlintOverlay.currentSpriteTick()
                : 0L;
        long glintFrame = 0L;
        if ((reasons & GuiItemStampCache.FLAG_FOIL) != 0) {
            int glintEpoch = GuiItemStampCache.updateGlintStrength(GuiItemGlintOverlay.readGlintStrength());
            double glintSpeed = GuiItemGlintOverlay.readGlintSpeed();
            glintFrame = GuiItemStampCache.computeGlintFrame(
                    System.currentTimeMillis(), glintSpeed, glintEpoch);
        }

        long stamp = GuiItemStampCache.computePackedStamp(spriteTick, glintFrame, reasons);
        DynamicAtlasAllocator.SlotState slotState = slot.state();
        boolean stampDirty = this.dx12$stampCache.shouldRedraw(key, stamp);
        boolean stripFoil = (reasons & GuiItemStampCache.FLAG_GLINT) != 0;

        if (slotState == DynamicAtlasAllocator.SlotState.EMPTY) {
            dx12$drawSlot(slot.x(), slot.y(), false, state, stripFoil);
        } else if (slotState == DynamicAtlasAllocator.SlotState.STALE || stampDirty) {
            dx12$drawSlot(slot.x(), slot.y(), true, state, stripFoil);
        }

        float slotUv = (float) this.slotTextureSize / (float) this.textureSize;
        float u0 = (float) slot.x() * slotUv;
        float v0 = 1.0f - (float) slot.y() * slotUv;
        cir.setReturnValue(new GuiItemAtlas.SlotView(this.textureView, u0, v0, u0 + slotUv, v0 - slotUv));
    }

    @Unique
    private void dx12$drawSlot(int x, int y, boolean clear, ItemStackRenderState state, boolean stripFoil) {
        if (stripFoil) {
            GuiItemGlintOverlay.runWithoutStandardFoil(
                    state, () -> this.drawToSlot(x, y, clear, state));
        } else {
            this.drawToSlot(x, y, clear, state);
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void dx12$clearStampCacheOnClose(CallbackInfo ci) {
        this.dx12$stampCache.clear();
    }
}
