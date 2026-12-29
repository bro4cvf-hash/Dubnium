package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.resources.Identifier;

/**
 * Helper for Wave 4C deferred sky rendering (Polydium MC 26.2 port).
 *
 * <p>MC 26.2 renders the world with <strong>reverse-Z</strong> depth:
 * {@code LevelRenderer#lambda$render$0} clears depth to {@code 0.0} (far plane) and
 * {@link DepthStencilState#DEFAULT} tests {@link CompareOp#GREATER_THAN_OR_EQUAL} with
 * {@code writeDepth = true}. Because vanilla sky pipelines ({@code pipeline/sky},
 * {@code pipeline/end_sky}, {@code pipeline/sunrise_sunset}, {@code pipeline/stars},
 * {@code pipeline/celestial}) inherit {@code DEFAULT}, deferring sky after solid geometry
 * requires:
 * <ol>
 *   <li>Clamping vertex clip-space Z to the far plane ({@code 0.0} for D3D12
 *       {@code [0, 1]} reverse-Z; {@code -gl_Position.w} for OpenGL {@code [-1, 1]}
 *       reverse-Z).</li>
 *   <li>Using {@link #DEFERRED_DEPTH_STATE} ({@code GREATER_THAN_OR_EQUAL},
 *       {@code writeDepth = false}) so sky fragments behind opaque terrain are rejected
 *       by early-Z without overwriting depth.</li>
 * </ol>
 *
 * <p><strong>Safety invariant:</strong> {@code DeferredSkyMixin} only defers the sky pass
 * when {@link #isPipelinePatchWired()} is {@code true}. Shader/pipeline compilation hooks
 * ({@code Dx12ShaderCompiler} / {@code Dx12Device}) should call
 * {@link #markPipelinePatchWired(boolean) markPipelinePatchWired(true)} once wired so
 * unpatched {@code DEFAULT} sky pipelines can never draw over distant terrain.
 */
public final class SkyFarPlane {

    /** Marker comment appended to injected far-plane clamp statements for idempotence. */
    public static final String MARKER = "// dx12:sky_far_plane";

    /** Reverse-Z far-plane clamp for D3D12 zero-to-one NDC depth ({@code [0, 1]}). */
    public static final String CLAMP_ZERO_TO_ONE = "gl_Position.z = 0.0; " + MARKER;

    /** Reverse-Z far-plane clamp for OpenGL negative-one-to-one NDC depth ({@code [-1, 1]}). */
    public static final String CLAMP_NEG_ONE_TO_ONE = "gl_Position.z = -gl_Position.w; " + MARKER;

    /**
     * Deferred sky depth state matching MC 26.2 reverse-Z ({@code clearDepth = 0.0}):
     * pass only when fragment Z &gt;= buffer Z (so far-plane Z == 0.0 only fills untouched
     * background pixels) and never write depth.
     */
    public static final DepthStencilState DEFERRED_DEPTH_STATE =
            new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false);

    private static final Pattern GL_POSITION_ASSIGN_PATTERN =
            Pattern.compile("(?m)^([ \\t]*gl_Position\\s*=\\s*[^;]+;)$");

    private static final Set<String> VANILLA_SKY_PIPELINE_PATHS = Set.of(
            "pipeline/sky",
            "pipeline/end_sky",
            "pipeline/sunrise_sunset",
            "pipeline/stars",
            "pipeline/celestial"
    );

    private static final int MAX_CACHED_PIPELINE_KEYS = 64;
    private static final ConcurrentHashMap<Identifier, PipelineKey[]> PIPELINE_KEY_CACHE =
            new ConcurrentHashMap<>();

    private static volatile boolean pipelinePatchWired;
    private static volatile boolean skyPassActive;

    private SkyFarPlane() {}

    /**
     * Cache key isolating deferred sky pipeline variants from normal pipelines and depth modes.
     */
    public record PipelineKey(Identifier location, boolean zZeroToOne, boolean deferred) {}

    /**
     * Returns whether the shader/pipeline compiler hooks for far-plane clamping and
     * {@link #DEFERRED_DEPTH_STATE} have been wired into the active backend.
     */
    public static boolean isPipelinePatchWired() {
        return pipelinePatchWired;
    }

    /**
     * Marks whether the backend has wired far-plane vertex clamping and
     * {@link #DEFERRED_DEPTH_STATE} for deferred sky draws.
     */
    public static void markPipelinePatchWired(boolean wired) {
        pipelinePatchWired = wired;
    }

    /**
     * Returns {@code true} while {@code DeferredSkyMixin} is executing the deferred sky pass.
     */
    public static boolean isSkyPassActive() {
        return skyPassActive;
    }

    /**
     * Sets whether the deferred sky pass is currently executing on the render thread.
     */
    public static void setSkyPassActive(boolean active) {
        skyPassActive = active;
    }

    /**
     * Returns whether deferred sky is allowed by config, shader-pack state, and transparency mode.
     *
     * @param improvedTransparency {@code true} when {@code LevelTargetBundle#translucent != null}
     */
    public static boolean isDeferredSkyAllowed(boolean improvedTransparency) {
        if (improvedTransparency) {
            return false;
        }
        try {
            if (!Dx12Config.getInstance().isDeferredSky()) {
                return false;
            }
            if (ShaderPackManager.getInstance().isEnabled()) {
                return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Queries the active GPU device's NDC depth convention ({@code isZZeroToOne}).
     * Defaults to {@code true} (D3D12 {@code [0, 1]} depth range) if no device is active.
     */
    public static boolean isZeroToOneDepth() {
        try {
            return RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * Returns the far-plane clamp statement for the given NDC depth convention (reverse-Z).
     */
    public static String clampStatement(boolean zZeroToOne) {
        return zZeroToOne ? CLAMP_ZERO_TO_ONE : CLAMP_NEG_ONE_TO_ONE;
    }

    /**
     * Pure vertex shader transform that clamps every {@code gl_Position = ...;} assignment
     * to the reverse-Z far plane.
     *
     * <p>Idempotent: if {@link #MARKER} is already present, returns {@code source} unchanged.
     * Safe fallback: if {@code source} is {@code null}, blank, or contains no
     * {@code gl_Position = ...;} assignment, returns {@code source} unchanged.
     *
     * @param source GLSL or SPIRV-Cross HLSL vertex shader source
     * @param zZeroToOne {@code true} for D3D12 {@code [0, 1]} depth; {@code false} for
     *     OpenGL {@code [-1, 1]} depth
     * @return patched shader source, or the original {@code source} on fallback/no-op
     */
    public static String patchVertexShader(String source, boolean zZeroToOne) {
        if (source == null || source.isBlank() || source.contains(MARKER)) {
            return source;
        }
        String clamp = clampStatement(zZeroToOne);
        Matcher matcher = GL_POSITION_ASSIGN_PATTERN.matcher(source);
        StringBuilder sb = new StringBuilder(source.length() + clamp.length() + 16);
        int last = 0;
        int count = 0;
        while (matcher.find()) {
            String stmt = matcher.group(1);
            String indent = stmt.substring(0, stmt.length() - stmt.stripLeading().length());
            sb.append(source, last, matcher.start());
            sb.append(stmt).append('\n').append(indent).append(clamp);
            last = matcher.end();
            count++;
        }
        if (count == 0) {
            return source;
        }
        sb.append(source, last, source.length());
        return sb.toString();
    }

    /**
     * Returns the depth-stencil state required for deferred sky rendering
     * ({@link CompareOp#GREATER_THAN_OR_EQUAL}, {@code writeDepth = false}).
     */
    public static DepthStencilState patchDepthStencilState(DepthStencilState original) {
        return DEFERRED_DEPTH_STATE;
    }

    /**
     * Returns whether {@code pipeline} is one of the five vanilla pipelines used by
     * {@code SkyRenderer}.
     */
    public static boolean isSkyPipeline(RenderPipeline pipeline) {
        if (pipeline == null) {
            return false;
        }
        Identifier loc = pipeline.getLocation();
        if (loc == null) {
            return false;
        }
        return "minecraft".equals(loc.getNamespace())
                && VANILLA_SKY_PIPELINE_PATHS.contains(loc.getPath());
    }

    /**
     * Returns whether {@code location} matches a vanilla {@code minecraft:pipeline/*}
     * sky pipeline used by {@code SkyRenderer}.
     */
    public static boolean isSkyPipelineLocation(String location) {
        if (location == null || location.isEmpty()) {
            return false;
        }
        int colon = location.indexOf(':');
        int pathStart;
        if (colon >= 0) {
            if (colon != 9 || !location.startsWith("minecraft")) {
                return false;
            }
            pathStart = colon + 1;
        } else {
            pathStart = 0;
        }
        return isSkyPipelinePathRegion(location, pathStart);
    }

    private static boolean isSkyPipelinePathRegion(String location, int pathStart) {
        int remaining = location.length() - pathStart;
        return switch (remaining) {
            case 12 -> location.regionMatches(pathStart, "pipeline/sky", 0, 12);
            case 14 -> location.regionMatches(pathStart, "pipeline/stars", 0, 14);
            case 16 -> location.regionMatches(pathStart, "pipeline/end_sky", 0, 16);
            case 18 -> location.regionMatches(pathStart, "pipeline/celestial", 0, 18);
            case 23 -> location.regionMatches(pathStart, "pipeline/sunrise_sunset", 0, 23);
            default -> false;
        };
    }

    /**
     * Builds a safe cache key distinguishing deferred sky pipeline variants from normal
     * pipelines and between {@code [0, 1]} vs {@code [-1, 1]} depth modes.
     */
    public static PipelineKey pipelineCacheKey(
            RenderPipeline pipeline, boolean zZeroToOne, boolean deferred) {
        Identifier location = pipeline != null ? pipeline.getLocation() : null;
        if (location == null) {
            return new PipelineKey(null, zZeroToOne, deferred);
        }
        int modeIndex = (zZeroToOne ? 2 : 0) | (deferred ? 1 : 0);
        PipelineKey[] slots = PIPELINE_KEY_CACHE.get(location);
        if (slots != null) {
            PipelineKey cached = slots[modeIndex];
            if (cached != null) {
                return cached;
            }
            PipelineKey created = new PipelineKey(location, zZeroToOne, deferred);
            slots[modeIndex] = created;
            return created;
        }
        PipelineKey created = new PipelineKey(location, zZeroToOne, deferred);
        if (PIPELINE_KEY_CACHE.size() < MAX_CACHED_PIPELINE_KEYS) {
            PipelineKey[] newSlots = new PipelineKey[4];
            newSlots[modeIndex] = created;
            PipelineKey[] existing = PIPELINE_KEY_CACHE.putIfAbsent(location, newSlots);
            if (existing != null) {
                PipelineKey raceCached = existing[modeIndex];
                if (raceCached != null) {
                    return raceCached;
                }
                existing[modeIndex] = created;
            }
        }
        return created;
    }

    /**
     * Returns whether {@code pipeline} should resolve to the deferred sky variant on the
     * current draw call. Offscreen {@code flipY} passes never use the deferred sky variant.
     */
    public static boolean shouldUseDeferredPipeline(RenderPipeline pipeline, boolean flipY) {
        return !flipY && skyPassActive && isSkyPipeline(pipeline);
    }
}
