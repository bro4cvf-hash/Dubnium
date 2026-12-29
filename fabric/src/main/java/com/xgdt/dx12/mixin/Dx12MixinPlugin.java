package com.xgdt.dx12.mixin;

import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Compatibility mixin plugin for DirectXmod.
 *
 * <p>Skips specific optional optimization mixins when a third-party mod that replaces or
 * conflicts with the same target bytecode is installed, preventing startup
 * {@code MixinTransformerError} crashes while preserving full functionality.
 */
public final class Dx12MixinPlugin implements IMixinConfigPlugin {

    private boolean hasImmediatelyFast;
    private boolean hasMoreCulling;
    private boolean hasScalableLux;
    private boolean hasLambDynLights;
    private boolean hasParticleCore;
    private boolean hasXaeroMinimap;
    private boolean hasSkinLayers3d;
    private boolean hasKonkrete;
    private boolean hasSodium;
    private boolean hasAsyncParticles;
    private boolean hasLithium;
    private boolean hasC2meOptsWorldgenVanilla;
    private boolean hasResourcefulLib;
    private boolean hasPhysicsMod;

    @Override
    public void onLoad(String mixinPackage) {
        FabricLoader loader = FabricLoader.getInstance();
        this.hasImmediatelyFast = loader.isModLoaded("immediatelyfast");
        this.hasMoreCulling = loader.isModLoaded("moreculling");
        this.hasScalableLux = loader.isModLoaded("scalablelux");
        this.hasLambDynLights = loader.isModLoaded("lambdynlights");
        this.hasParticleCore = loader.isModLoaded("particle_core");
        this.hasXaeroMinimap = loader.isModLoaded("xaerominimap");
        this.hasSkinLayers3d = loader.isModLoaded("skinlayers3d");
        this.hasKonkrete = loader.isModLoaded("konkrete");
        this.hasSodium = loader.isModLoaded("sodium");
        this.hasAsyncParticles = loader.isModLoaded("asyncparticles");
        this.hasLithium = loader.isModLoaded("lithium");
        this.hasC2meOptsWorldgenVanilla = loader.isModLoaded("c2me-opts-worldgen-vanilla");
        this.hasResourcefulLib = loader.isModLoaded("resourcefullib");
        this.hasPhysicsMod = loader.isModLoaded("physicsmod");
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        int dot = mixinClassName.lastIndexOf('.');
        String simple = dot >= 0 ? mixinClassName.substring(dot + 1) : mixinClassName;
        return switch (simple) {
            // ImmediatelyFast replaces GuiRenderState$Node ArrayList construction with its own list.
            case "GuiRenderStateNodePresizeMixin" -> !this.hasImmediatelyFast;
            // Gate @Pseudo third-party compat mixins on actual mod presence to avoid CNFE warning spam.
            case "MoreCullingDisableMixin" -> this.hasMoreCulling;
            case "ScalableLuxCompatMixin" -> this.hasScalableLux;
            case "LambDynLightsCompatMixin" -> this.hasLambDynLights;
            case "ParticleCoreCompatMixin" -> false; // PcClient removed in 0.3.3; tick-slicer gated below.
            case "XaeroCompatMixin" -> this.hasXaeroMinimap;
            case "SkinLayerBatchMixin" -> this.hasSkinLayers3d;
            case "KonkreteRenderUtilsMixin" -> this.hasKonkrete;
            case "SodiumDrawBackendCompatMixin" -> this.hasSodium;
            case "ResourcefulLibSysInfoCompatMixin" -> this.hasResourcefulLib;
            case "PhysicsRenderUtilCompatMixin",
                 "LiquidComputeSupportCompatMixin",
                 "SmokeVolumeRendererCompatMixin" -> this.hasPhysicsMod;
            // When Sodium is loaded, give Sodium single clean ownership of chunk meshing/culling/submission
            // through RenderPearl -> Dx12RenderPassBackend instead of double-replacing LevelRenderer.
            case "SectionRenderDispatcherGpuTerrainMixin",
                 "SectionRenderDispatcherGpuTerrainMixin$CompileTaskMixin",
                 "SectionRenderDispatcherRtGeometryMixin",
                 "ChunkSectionsToRenderGpuTerrainMixin",
                 "LevelRendererPrepareChunkPerfMixin",
                 "SectionOcclusionGraphPerfMixin",
                 "SectionOcclusionGraphVerticalMixin",
                 "SectionBufferBuilderPoolSkipMixin",
                 "DeferredSkyMixin" -> !this.hasSodium;
            // AsyncParticles @Overwrites ParticleEngine.tick() and wraps QuadParticleGroup queues/locks.
            // Particle Core wraps Map.forEach inside ParticleEngine.tick() for async ticking.
            case "ParticlePerfMixin" -> !this.hasAsyncParticles;
            case "ParticleEngineTickSlicerMixin",
                 "ParticleGroupTickSlicerMixin",
                 "ParticleGroupTickIteratorMixin",
                 "ParticleParallelExtractMixin",
                 "MinecraftParticleTickProfMixin" -> !this.hasAsyncParticles && !this.hasParticleCore;
            // Lithium @Overwrites Direction.getOpposite() and Block.isShapeFullBlock().
            // c2me-opts-worldgen-vanilla @Overwrites Block.isShapeFullBlock().
            case "DirectionOppositeMixin" -> !this.hasLithium;
            case "FullCubeShapeMixin" -> !this.hasLithium && !this.hasC2meOptsWorldgenVanilla;
            default -> true;
        };
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
