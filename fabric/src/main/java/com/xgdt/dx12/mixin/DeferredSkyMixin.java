package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.resource.ResourceHandle;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.dx12.SkyFarPlane;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.model.sprite.AtlasManager;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.FogType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Defers vanilla sky rendering until after solid terrain and solid features finish writing
 * reverse-Z depth inside {@code LevelRenderer#lambda$addMainPass$0} (Polydium MC 26.2 port).
 *
 * <p>Gated by:
 * <ul>
 *   <li>{@link SkyFarPlane#isPipelinePatchWired()} (backend must clamp sky {@code gl_Position.z}
 *       to the reverse-Z far plane and force {@link SkyFarPlane#DEFERRED_DEPTH_STATE})</li>
 *   <li>{@code Dx12Config.getInstance().isDeferredSky()}</li>
 *   <li>{@code !ShaderPackManager.getInstance().isEnabled()}</li>
 *   <li>{@code this.targets.translucent == null} (improved transparency disabled)</li>
 * </ul>
 *
 * <p>Before executing the deferred sky pass after {@code PreparedFrame#executeSolid()}, this
 * mixin flushes {@link Dx12StickyPass#flushIfOpen} so {@code SkyRenderer}'s render passes
 * never collide with an open sticky LOAD pass from {@code GpuTerrainManager} or
 * {@code GpuEntityManager}.
 */
@Mixin(LevelRenderer.class)
public abstract class DeferredSkyMixin {

    @Shadow @Final private GameRenderer gameRenderer;
    @Shadow @Final private TextureManager textureManager;
    @Shadow @Final private AtlasManager atlasManager;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private LevelTargetBundle targets;
    @Shadow private SkyRenderer skyRenderer;

    @Shadow(remap = false)
    private void lambda$addSkyPass$0(GpuBufferSlice fog, SkyRenderState skyState) {}

    @Unique private boolean dx12$hasDeferredSky;
    @Unique private GpuBufferSlice dx12$deferredFog;
    @Unique private SkyRenderState dx12$deferredSkyState;

    @Inject(method = "addSkyPass", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$deferSkyPass(
            FrameGraphBuilder frameGraph,
            CameraRenderState cameraState,
            GpuBufferSlice fog,
            CallbackInfo ci) {
        this.dx12$hasDeferredSky = false;
        this.dx12$deferredFog = null;
        this.dx12$deferredSkyState = null;

        boolean improvedTransparency = this.targets != null
                && (this.targets.accumulate != null
                        || (this.targets.transmittance != null && !this.targets.transmittance.isEmpty()));
        if (!SkyFarPlane.isPipelinePatchWired()
                || !SkyFarPlane.isDeferredSkyAllowed(improvedTransparency)) {
            return;
        }

        // Mirror vanilla addSkyPass early-out guards so we only defer a sky that will render.
        FogType fogType = cameraState.fogType;
        if (fogType == FogType.POWDER_SNOW
                || fogType == FogType.LAVA
                || cameraState.entityRenderState.doesMobEffectBlockSky) {
            return;
        }

        if (this.levelRenderState.shouldResetSkyRenderer || this.skyRenderer == null) {
            if (this.skyRenderer != null) {
                this.skyRenderer.close();
            }
            this.skyRenderer = new SkyRenderer(
                    this.textureManager,
                    this.atlasManager,
                    this.gameRenderer.mainRenderTarget());
        }

        SkyRenderState skyState = this.levelRenderState.skyRenderState;
        if (skyState.skybox == DimensionType.Skybox.NONE) {
            return;
        }

        this.dx12$deferredFog = fog;
        this.dx12$deferredSkyState = skyState;
        this.dx12$hasDeferredSky = true;
        ci.cancel();
    }

    // Note: in MC 26.3 executeSolid runs inside lambda$addMainPass$0's open RenderPass;
    // verify pass nesting before enabling deferredSky at runtime.
    @Inject(
            method = "lambda$addMainPass$0",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;executeSolid(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
                    shift = At.Shift.AFTER),
            remap = false)
    private void dx12$executeDeferredSky(
            GpuBufferSlice fog,
            boolean renderBlockOutline,
            ChunkSectionsToRender chunkSections,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            boolean shouldRenderSky,
            boolean isOit,
            CallbackInfo ci) {
        if (!this.dx12$hasDeferredSky) {
            return;
        }
        this.dx12$hasDeferredSky = false;
        GpuBufferSlice deferredFog = this.dx12$deferredFog;
        SkyRenderState deferredSkyState = this.dx12$deferredSkyState;
        this.dx12$deferredFog = null;
        this.dx12$deferredSkyState = null;

        if (this.skyRenderer == null || deferredFog == null || deferredSkyState == null) {
            return;
        }

        // GpuTerrainManager / GpuEntityManager may leave a sticky LOAD pass open.
        // Flush before SkyRenderer invokes CommandEncoder#createRenderPass.
        Dx12StickyPass.flushIfOpen(Dx12Device.sharedEncoder());

        SkyFarPlane.setSkyPassActive(true);
        try {
            this.lambda$addSkyPass$0(deferredFog, deferredSkyState);
        } finally {
            SkyFarPlane.setSkyPassActive(false);
        }
    }
}
