package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.TextureSetup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Phase 6B: Small 8-slot reference-equality ring cache for immutable {@link TextureSetup}
 * records returned by {@link TextureSetup#singleTexture} and
 * {@link TextureSetup#singleTextureWithLightmap}.
 *
 * <p>Strictly guarded to the render thread so off-thread callers never race. Uses pure {@code ==}
 * checks (no {@code equals}/{@code hashCode}) and includes the live lightmap texture view and
 * linear sampler in the key for {@code singleTextureWithLightmap} so resizes/reloads stay exact.
 */
@Mixin(TextureSetup.class)
public class TextureSetupCacheMixin {
    @Unique
    private static final int DX12_CACHE_SIZE = 8;
    @Unique
    private static final int DX12_CACHE_MASK = DX12_CACHE_SIZE - 1;

    @Unique
    private static final GpuTextureView[] DX12_ST_TEX0 = new GpuTextureView[DX12_CACHE_SIZE];
    @Unique
    private static final GpuSampler[] DX12_ST_SAMP0 = new GpuSampler[DX12_CACHE_SIZE];
    @Unique
    private static final TextureSetup[] DX12_ST_VAL = new TextureSetup[DX12_CACHE_SIZE];
    @Unique
    private static int dx12_stCursor = 0;

    @Unique
    private static final GpuTextureView[] DX12_LM_TEX0 = new GpuTextureView[DX12_CACHE_SIZE];
    @Unique
    private static final GpuSampler[] DX12_LM_SAMP0 = new GpuSampler[DX12_CACHE_SIZE];
    @Unique
    private static final GpuTextureView[] DX12_LM_TEX2 = new GpuTextureView[DX12_CACHE_SIZE];
    @Unique
    private static final GpuSampler[] DX12_LM_SAMP2 = new GpuSampler[DX12_CACHE_SIZE];
    @Unique
    private static final TextureSetup[] DX12_LM_VAL = new TextureSetup[DX12_CACHE_SIZE];
    @Unique
    private static int dx12_lmCursor = 0;

    @Inject(
            method = "singleTexture(Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)Lnet/minecraft/client/gui/render/TextureSetup;",
            at = @At("HEAD"),
            cancellable = true
    )
    private static void dx12_lookupSingleTexture(
            GpuTextureView tex0,
            GpuSampler sampler0,
            CallbackInfoReturnable<TextureSetup> cir) {
        if (!RenderSystem.isOnRenderThread()) {
            return;
        }
        for (int i = 0; i < DX12_CACHE_SIZE; i++) {
            TextureSetup cached = DX12_ST_VAL[i];
            if (cached != null && DX12_ST_TEX0[i] == tex0 && DX12_ST_SAMP0[i] == sampler0) {
                cir.setReturnValue(cached);
                return;
            }
        }
    }

    @Inject(
            method = "singleTexture(Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)Lnet/minecraft/client/gui/render/TextureSetup;",
            at = @At("RETURN")
    )
    private static void dx12_storeSingleTexture(
            GpuTextureView tex0,
            GpuSampler sampler0,
            CallbackInfoReturnable<TextureSetup> cir) {
        if (!RenderSystem.isOnRenderThread()) {
            return;
        }
        TextureSetup result = cir.getReturnValue();
        if (result == null) {
            return;
        }
        int slot = dx12_stCursor++ & DX12_CACHE_MASK;
        DX12_ST_TEX0[slot] = tex0;
        DX12_ST_SAMP0[slot] = sampler0;
        DX12_ST_VAL[slot] = result;
    }

    @Inject(
            method = "singleTextureWithLightmap(Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)Lnet/minecraft/client/gui/render/TextureSetup;",
            at = @At("HEAD"),
            cancellable = true
    )
    private static void dx12_lookupSingleTextureWithLightmap(
            GpuTextureView tex0,
            GpuSampler sampler0,
            CallbackInfoReturnable<TextureSetup> cir) {
        if (!RenderSystem.isOnRenderThread()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            return;
        }
        GpuTextureView lightmap = mc.gameRenderer.lightmap();
        GpuSampler lmSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        for (int i = 0; i < DX12_CACHE_SIZE; i++) {
            TextureSetup cached = DX12_LM_VAL[i];
            if (cached != null
                    && DX12_LM_TEX0[i] == tex0
                    && DX12_LM_SAMP0[i] == sampler0
                    && DX12_LM_TEX2[i] == lightmap
                    && DX12_LM_SAMP2[i] == lmSampler) {
                cir.setReturnValue(cached);
                return;
            }
        }
    }

    @Inject(
            method = "singleTextureWithLightmap(Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)Lnet/minecraft/client/gui/render/TextureSetup;",
            at = @At("RETURN")
    )
    private static void dx12_storeSingleTextureWithLightmap(
            GpuTextureView tex0,
            GpuSampler sampler0,
            CallbackInfoReturnable<TextureSetup> cir) {
        if (!RenderSystem.isOnRenderThread()) {
            return;
        }
        TextureSetup result = cir.getReturnValue();
        if (result == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            return;
        }
        GpuTextureView lightmap = mc.gameRenderer.lightmap();
        GpuSampler lmSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        int slot = dx12_lmCursor++ & DX12_CACHE_MASK;
        DX12_LM_TEX0[slot] = tex0;
        DX12_LM_SAMP0[slot] = sampler0;
        DX12_LM_TEX2[slot] = lightmap;
        DX12_LM_SAMP2[slot] = lmSampler;
        DX12_LM_VAL[slot] = result;
    }
}
