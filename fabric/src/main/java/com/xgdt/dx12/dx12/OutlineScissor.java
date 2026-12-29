package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;

/**
 * Computes a conservative screen-space scissor rectangle for Minecraft's vanilla
 * {@code entity_outline} post-processing chain (sobel + horizontal/vertical box blur + blit).
 *
 * <p>All coordinates follow {@code RenderPass.enableScissor}'s OpenGL convention:
 * origin at the bottom-left corner, Y axis pointing up, clamped to {@code [0..fbW, 0..fbH]}.
 * {@code Dx12RenderPassBackend#enableScissor} performs the Y-flip to D3D12's top-left origin.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Returns {@code null} (fail open to full screen) when disabled, when a shader pack is
 *       active, when the outline post-chain uses a non-vanilla fragment shader, when any corner
 *       has {@code clip.w <= MIN_CLIP_W} (straddling the near plane / behind camera), or when
 *       projected coordinates are non-finite.</li>
 *   <li>Expands every projected AABB by {@link #MARGIN} pixels to cover rasterization, Sobel
 *       edge detection, and box-blur filter support.</li>
 * </ul>
 */
public final class OutlineScissor {

    /** Conservative margin in pixels: 2 (raster) + 2 (sobel) + 4 (blur). */
    public static final int MARGIN = 8;

    /** Minimum clip-space W allowed before failing open to full screen. */
    public static final float MIN_CLIP_W = 0.01f;

    private static final String VANILLA_SOBEL_FRAG = "minecraft:post/entity_sobel";
    private static final String VANILLA_BLUR_FRAG = "minecraft:post/entity_outline_box_blur";
    private static final String VANILLA_BLIT_FRAG = "minecraft:post/blit";

    /** Reusable empty sentinel representing a projected region completely outside the screen. */
    public static final Rect EMPTY = new Rect(0, 0, 0, 0);

    private static final VarHandle ENTITY_OUTLINE_TARGET_VH = findOutlineTargetHandle();

    private static VarHandle findOutlineTargetHandle() {
        try {
            return MethodHandles.privateLookupIn(LevelRenderer.class, MethodHandles.lookup())
                    .findVarHandle(LevelRenderer.class, "entityOutlineTarget", RenderTarget.class);
        } catch (Throwable ignored) { return null; }
    }

    private OutlineScissor() { }

    /**
     * Integer screen-space rectangle {@code [minX, minY, maxX, maxY]} with bottom-left origin.
     */
    public record Rect(int minX, int minY, int maxX, int maxY) {
        public int width() {
            return Math.max(0, maxX - minX);
        }

        public int height() {
            return Math.max(0, maxY - minY);
        }

        public boolean isEmpty() {
            return maxX <= minX || maxY <= minY;
        }
    }

    /**
     * Returns whether outline scissoring is currently allowed by config and shader-pack state.
     */
    public static boolean isEnabled() {
        try {
            if (!Dx12Config.getInstance().isOutlineScissor()) {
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
     * Returns {@code true} iff the given pass belongs to the vanilla {@code entity_outline}
     * post-processing chain and uses one of the known vanilla fragment shaders.
     */
    public static boolean isVanillaOutlinePass(String passName, String fragmentShaderId) {
        if (passName == null || !passName.contains("entity_outline")) {
            return false;
        }
        return isVanillaOutlineFragment(fragmentShaderId);
    }

    /**
     * Returns {@code true} iff {@code fragmentShaderId} matches one of the three fragment
     * shaders in vanilla {@code assets/minecraft/post_effect/entity_outline.json}.
     */
    public static boolean isVanillaOutlineFragment(String fragmentShaderId) {
        if (fragmentShaderId == null) {
            return false;
        }
        return VANILLA_SOBEL_FRAG.equals(fragmentShaderId)
            || VANILLA_BLUR_FRAG.equals(fragmentShaderId)
            || VANILLA_BLIT_FRAG.equals(fragmentShaderId);
    }

    /**
     * Projects a camera-relative AABB {@code [minX..maxX, minY..maxY, minZ..maxZ]} through
     * {@code viewProj} into a screen-space pixel rect clamped to {@code [0..fbW, 0..fbH]} and
     * expanded by {@link #MARGIN}.
     *
     * @return clamped pixel rect, {@link #EMPTY} if fully off-screen after margin expansion,
     *         or {@code null} to fail open (near-plane straddle, behind camera, or invalid input)
     */
    public static Rect projectAabb(
            Matrix4f viewProj,
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            int fbW, int fbH) {
        if (viewProj == null || fbW <= 0 || fbH <= 0) {
            return null;
        }
        if (!Double.isFinite(minX) || !Double.isFinite(minY) || !Double.isFinite(minZ)
                || !Double.isFinite(maxX) || !Double.isFinite(maxY) || !Double.isFinite(maxZ)) {
            return null;
        }

        double m00 = viewProj.m00(), m10 = viewProj.m10(), m20 = viewProj.m20(), m30 = viewProj.m30();
        double m01 = viewProj.m01(), m11 = viewProj.m11(), m21 = viewProj.m21(), m31 = viewProj.m31();
        double m03 = viewProj.m03(), m13 = viewProj.m13(), m23 = viewProj.m23(), m33 = viewProj.m33();

        double minSx = Double.POSITIVE_INFINITY;
        double minSy = Double.POSITIVE_INFINITY;
        double maxSx = Double.NEGATIVE_INFINITY;
        double maxSy = Double.NEGATIVE_INFINITY;

        for (int i = 0; i < 8; i++) {
            double cx = (i & 1) == 0 ? minX : maxX;
            double cy = (i & 2) == 0 ? minY : maxY;
            double cz = (i & 4) == 0 ? minZ : maxZ;

            double clipX = m00 * cx + m10 * cy + m20 * cz + m30;
            double clipY = m01 * cx + m11 * cy + m21 * cz + m31;
            double clipW = m03 * cx + m13 * cy + m23 * cz + m33;

            if (!Double.isFinite(clipX) || !Double.isFinite(clipY) || !Double.isFinite(clipW)
                    || clipW <= MIN_CLIP_W) {
                return null;
            }

            double invW = 1.0 / clipW;
            double sx = (clipX * invW * 0.5 + 0.5) * fbW;
            double sy = (clipY * invW * 0.5 + 0.5) * fbH;

            if (sx < minSx) minSx = sx;
            if (sx > maxSx) maxSx = sx;
            if (sy < minSy) minSy = sy;
            if (sy > maxSy) maxSy = sy;
        }

        int rMinX = clamp((int) Math.floor(minSx) - MARGIN, 0, fbW);
        int rMinY = clamp((int) Math.floor(minSy) - MARGIN, 0, fbH);
        int rMaxX = clamp((int) Math.ceil(maxSx) + MARGIN, 0, fbW);
        int rMaxY = clamp((int) Math.ceil(maxSy) + MARGIN, 0, fbH);

        if (rMaxX <= rMinX || rMaxY <= rMinY) {
            return EMPTY;
        }
        return new Rect(rMinX, rMinY, rMaxX, rMaxY);
    }

    /**
     * Projects {@code count} camera-relative AABBs packed as
     * {@code [minX, minY, minZ, maxX, maxY, maxZ, ...]} and returns their clamped union rect.
     *
     * @return {@link #EMPTY} when {@code count == 0} or all AABBs lie completely off-screen;
     *         {@code null} when any AABB fails open (near-plane straddle / invalid input) or
     *         when the union already covers the full framebuffer.
     */
    public static Rect computeUnionRect(Matrix4f viewProj, double[] packedAabbs, int count, int fbW, int fbH) {
        if (count <= 0) {
            return EMPTY;
        }
        if (viewProj == null || packedAabbs == null || packedAabbs.length < count * 6
                || fbW <= 0 || fbH <= 0) {
            return null;
        }

        int uMinX = fbW;
        int uMinY = fbH;
        int uMaxX = 0;
        int uMaxY = 0;
        boolean anyVisible = false;

        for (int i = 0; i < count; i++) {
            int base = i * 6;
            Rect r = projectAabb(
                viewProj,
                packedAabbs[base], packedAabbs[base + 1], packedAabbs[base + 2],
                packedAabbs[base + 3], packedAabbs[base + 4], packedAabbs[base + 5],
                fbW, fbH
            );
            if (r == null) {
                return null;
            }
            if (r.isEmpty()) {
                continue;
            }
            anyVisible = true;
            if (r.minX < uMinX) uMinX = r.minX;
            if (r.minY < uMinY) uMinY = r.minY;
            if (r.maxX > uMaxX) uMaxX = r.maxX;
            if (r.maxY > uMaxY) uMaxY = r.maxY;
            if (uMinX == 0 && uMinY == 0 && uMaxX == fbW && uMaxY == fbH) {
                return null;
            }
        }

        if (!anyVisible) {
            return EMPTY;
        }
        return new Rect(uMinX, uMinY, uMaxX, uMaxY);
    }

    /**
     * Resolves the conservative scissor rectangle for an executing {@code PostPass}.
     *
     * @return tightened {@link Rect}, {@link #EMPTY} if all glowing entities are off-screen,
     *         or {@code null} to render full-screen without scissoring.
     */
    public static Rect acquireForPostPass(String passName, RenderPipeline pipeline) {
        if (!isEnabled() || pipeline == null) {
            return null;
        }
        Identifier fragId = pipeline.getShaders().get(ShaderType.FRAGMENT);
        if (!isVanillaOutlinePass(passName, fragId != null ? fragId.toString() : null)) {
            return null;
        }

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null || minecraft.levelRenderer == null) {
            return null;
        }

        RenderTarget target = ENTITY_OUTLINE_TARGET_VH != null
            ? (RenderTarget) ENTITY_OUTLINE_TARGET_VH.get(minecraft.levelRenderer)
            : null;
        if (target == null || target.width <= 0 || target.height <= 0) {
            return null;
        }

        LevelRenderState levelState = minecraft.gameRenderer.gameRenderState().levelRenderState;
        if (levelState == null) {
            return null;
        }
        CameraRenderState camera = levelState.cameraRenderState;
        if (camera == null || camera.projectionMatrix == null || camera.viewRotationMatrix == null
                || camera.pos == null) {
            return null;
        }

        List<EntityRenderState> entities = levelState.entityRenderStates;
        if (entities == null || entities.isEmpty()) {
            // Fail open: PostPass was scheduled by hasAnyOutline() without matching EntityRenderStates.
            return null;
        }

        Matrix4f viewProj = new Matrix4f(camera.projectionMatrix).mul(camera.viewRotationMatrix);
        Vec3 camPos = camera.pos;
        int fbW = target.width;
        int fbH = target.height;

        int uMinX = fbW;
        int uMinY = fbH;
        int uMaxX = 0;
        int uMaxY = 0;
        int glowingCount = 0;
        boolean anyVisible = false;

        for (int i = 0, n = entities.size(); i < n; i++) {
            EntityRenderState e = entities.get(i);
            if (e == null || !e.appearsGlowing()) {
                continue;
            }
            glowingCount++;
            if (!Float.isFinite(e.boundingBoxWidth) || !Float.isFinite(e.boundingBoxHeight)
                    || e.boundingBoxWidth <= 0.0f || e.boundingBoxHeight <= 0.0f) {
                return null;
            }

            double halfW = e.boundingBoxWidth * 0.5;
            double relX = e.x - camPos.x;
            double relY = e.y - camPos.y;
            double relZ = e.z - camPos.z;

            Rect r = projectAabb(
                viewProj,
                relX - halfW, relY, relZ - halfW,
                relX + halfW, relY + e.boundingBoxHeight, relZ + halfW,
                fbW, fbH
            );
            if (r == null) {
                return null;
            }
            if (r.isEmpty()) {
                continue;
            }
            anyVisible = true;
            if (r.minX < uMinX) uMinX = r.minX;
            if (r.minY < uMinY) uMinY = r.minY;
            if (r.maxX > uMaxX) uMaxX = r.maxX;
            if (r.maxY > uMaxY) uMaxY = r.maxY;
            if (uMinX == 0 && uMinY == 0 && uMaxX == fbW && uMaxY == fbH) {
                return null;
            }
        }

        if (glowingCount == 0) {
            // Fail open: outline content came from a source outside entityRenderStates.
            return null;
        }
        if (!anyVisible) {
            return EMPTY;
        }
        return new Rect(uMinX, uMinY, uMaxX, uMaxY);
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }
}
