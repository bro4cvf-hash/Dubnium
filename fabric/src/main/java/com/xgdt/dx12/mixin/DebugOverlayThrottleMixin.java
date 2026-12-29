package com.xgdt.dx12.mixin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.gui.components.debugchart.ProfilerPieChart;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 17A: Throttles F3 debug overlay text collection to 10 Hz (100 ms) while continuing to
 * render the cached left/right lines every frame with zero flicker.
 *
 * <p>Verified against MC 26.2 {@code DebugScreenOverlay.extractRenderState}: bypasses throttling
 * whenever any chart, lightmap preview, or chunk visualizer is active, and invalidates immediately
 * when the overlay hides, closes, resizes, switches world/dimension, or changes enabled entries.
 */
@Mixin(DebugScreenOverlay.class)
public abstract class DebugOverlayThrottleMixin {
    @Unique
    private static final long DX12_THROTTLE_INTERVAL_NANOS = 100_000_000L; // 10 Hz

    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private ProfilerPieChart profilerPieChart;

    @Shadow
    public abstract boolean showProfilerChart();

    @Shadow
    public abstract boolean showFpsCharts();

    @Shadow
    public abstract boolean showNetworkCharts();

    @Shadow
    public abstract boolean showLightmapTexture();

    @Shadow
    private void extractLines(GuiGraphicsExtractor graphics, List<String> lines, boolean isLeft, int guiWidth) {}

    @Unique
    private final List<String> dx12_cachedLeftLines = new ArrayList<>();

    @Unique
    private final List<String> dx12_cachedRightLines = new ArrayList<>();

    @Unique
    private final Set<Identifier> dx12_cachedEnabled = new HashSet<>();

    @Unique
    private Identifier[] dx12_cachedEnabledArr = new Identifier[0];

    @Unique
    private int dx12_cachedEnabledCount = 0;

    @Unique
    private boolean dx12_hasCache = false;

    @Unique
    private boolean dx12_capturing = false;

    @Unique
    private boolean dx12_replaying = false;

    @Unique
    private long dx12_lastCollectNanos = 0L;

    @Unique
    private int dx12_lastGuiWidth = -1;

    @Unique
    private int dx12_lastGuiHeight = -1;

    @Unique
    private boolean dx12_lastOverlayVisible = false;

    @Unique
    private ClientLevel dx12_lastLevel = null;

    @Unique
    private long dx12_pendingCollectNanos = 0L;

    @Unique
    private int dx12_pendingGuiWidth = -1;

    @Unique
    private int dx12_pendingGuiHeight = -1;

    @Unique
    private boolean dx12_pendingOverlayVisible = false;

    @Unique
    private ClientLevel dx12_pendingLevel = null;

    @Unique
    private final Set<Identifier> dx12_pendingEnabled = new HashSet<>();

    @Inject(
            method = "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_throttleExtractRenderState(GuiGraphicsExtractor graphics, CallbackInfo ci) {
        this.dx12_capturing = false;
        this.dx12_replaying = false;

        if (!this.minecraft.isGameLoadFinished()
                || (this.minecraft.gui.hud.isHidden() && this.minecraft.gui.screen() == null)) {
            this.dx12_invalidateCache();
            return;
        }

        Collection<Identifier> enabled = this.minecraft.debugEntries.getCurrentlyEnabled();
        if (enabled.isEmpty()) {
            this.dx12_invalidateCache();
            return;
        }

        if (this.showProfilerChart()
                || this.showFpsCharts()
                || this.showNetworkCharts()
                || this.showLightmapTexture()
                || this.minecraft.debugEntries.isCurrentlyEnabled(
                        DebugScreenEntries.VISUALIZE_CHUNKS_ON_SERVER)) {
            this.dx12_invalidateCache();
            return;
        }

        long now = System.nanoTime();
        int guiWidth = graphics.guiWidth();
        int guiHeight = graphics.guiHeight();
        boolean overlayVisible = this.minecraft.debugEntries.isOverlayVisible();
        ClientLevel level = this.minecraft.level;

        if (this.dx12_hasCache
                && (now - this.dx12_lastCollectNanos) < DX12_THROTTLE_INTERVAL_NANOS
                && guiWidth == this.dx12_lastGuiWidth
                && guiHeight == this.dx12_lastGuiHeight
                && overlayVisible == this.dx12_lastOverlayVisible
                && level == this.dx12_lastLevel
                && this.dx12_enabledMatches(enabled)) {
            graphics.nextStratum();
            this.dx12_replaying = true;
            try {
                this.extractLines(graphics, this.dx12_cachedLeftLines, true, guiWidth);
                this.extractLines(graphics, this.dx12_cachedRightLines, false, guiWidth);
            } finally {
                this.dx12_replaying = false;
            }
            graphics.nextStratum();
            this.profilerPieChart.setBottomOffset(10);
            this.profilerPieChart.extractRenderState(graphics, guiWidth, guiHeight);
            ci.cancel();
            return;
        }

        this.dx12_capturing = true;
        this.dx12_pendingCollectNanos = now;
        this.dx12_pendingGuiWidth = guiWidth;
        this.dx12_pendingGuiHeight = guiHeight;
        this.dx12_pendingOverlayVisible = overlayVisible;
        this.dx12_pendingLevel = level;
        this.dx12_pendingEnabled.clear();
        this.dx12_pendingEnabled.addAll(enabled);
    }

    @Inject(
            method = "extractLines(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Ljava/util/List;ZI)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_captureLines(
            GuiGraphicsExtractor graphics, List<String> lines, boolean isLeft, int guiWidth, CallbackInfo ci) {
        if (!this.dx12_capturing || this.dx12_replaying) {
            return;
        }
        if (isLeft) {
            this.dx12_cachedLeftLines.clear();
            this.dx12_cachedLeftLines.addAll(lines);
        } else {
            this.dx12_cachedRightLines.clear();
            this.dx12_cachedRightLines.addAll(lines);
            this.dx12_lastCollectNanos = this.dx12_pendingCollectNanos;
            this.dx12_lastGuiWidth = this.dx12_pendingGuiWidth;
            this.dx12_lastGuiHeight = this.dx12_pendingGuiHeight;
            this.dx12_lastOverlayVisible = this.dx12_pendingOverlayVisible;
            this.dx12_lastLevel = this.dx12_pendingLevel;
            this.dx12_cachedEnabled.clear();
            this.dx12_cachedEnabled.addAll(this.dx12_pendingEnabled);
            this.dx12_cachedEnabledCount = this.dx12_cachedEnabled.size();
            this.dx12_cachedEnabledArr = this.dx12_cachedEnabled.toArray(
                    this.dx12_cachedEnabledArr.length >= this.dx12_cachedEnabledCount
                            ? this.dx12_cachedEnabledArr
                            : new Identifier[this.dx12_cachedEnabledCount]);
            this.dx12_pendingEnabled.clear();
            this.dx12_pendingLevel = null;
            this.dx12_hasCache = true;
            this.dx12_capturing = false;
        }
    }

    @Inject(
            method = "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V",
            at = @At("RETURN"),
            remap = false)
    private void dx12_finishExtractRenderState(GuiGraphicsExtractor graphics, CallbackInfo ci) {
        this.dx12_capturing = false;
        this.dx12_replaying = false;
    }

    @Inject(method = "reset()V", at = @At("HEAD"), remap = false)
    private void dx12_onReset(CallbackInfo ci) {
        this.dx12_invalidateCache();
    }

    @Unique
    private boolean dx12_enabledMatches(Collection<Identifier> enabled) {
        final int count = this.dx12_cachedEnabledCount;
        if (enabled.size() != count) {
            return false;
        }
        final Identifier[] arr = this.dx12_cachedEnabledArr;
        int idx = 0;
        for (Identifier id : enabled) {
            if (idx < arr.length && arr[idx] == id) {
                idx++;
                continue;
            }
            if (!this.dx12_cachedEnabled.contains(id)) {
                return false;
            }
            idx++;
        }
        return true;
    }

    @Unique
    private void dx12_invalidateCache() {
        if (!this.dx12_hasCache && !this.dx12_capturing && !this.dx12_replaying) {
            return;
        }
        this.dx12_hasCache = false;
        this.dx12_capturing = false;
        this.dx12_replaying = false;
        this.dx12_cachedLeftLines.clear();
        this.dx12_cachedRightLines.clear();
        this.dx12_cachedEnabled.clear();
        this.dx12_cachedEnabledCount = 0;
        this.dx12_pendingEnabled.clear();
        this.dx12_lastLevel = null;
        this.dx12_pendingLevel = null;
    }
}
