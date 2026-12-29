package com.xgdt.dx12.cull;

import com.xgdt.dx12.config.Dx12Config;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

/**
 * Lock-free asynchronous 3D DDA voxel occlusion culler for entities, block entities,
 * and fast camera-relative distance/behind-camera culling for quad particles.
 *
 * <p>Design guarantees:
 * <ul>
 *   <li>Conservative multi-point (center + 8 expanded AABB corners) raytracing against
 *       {@link BlockState#isSolidRender()} only.</li>
 *   <li>Never culls within 6 blocks, never culls players/camera/vehicle/passengers/glowing/crosshair targets,
 *       and fails open (VISIBLE) on never-traced, stale, or unloaded chunks.</li>
 *   <li>Single low-priority daemon thread ({@code dx12-occlusion-culler}) reads only immutable AABB snapshots
 *       and non-blocking chunk lookups ({@code ChunkStatus.FULL, false}).</li>
 *   <li>Zero locks on render-thread reads.</li>
 * </ul>
 */
public final class OcclusionCuller {
    private static final double MIN_CULL_DIST_SQ = 36.0;          // 6.0 blocks
    private static final double CAMERA_MOVE_DIST_SQ = parseMoveThresholdSq();
    private static final long RETRACE_VISIBLE_MS = 100L;
    private static final long RETRACE_OCCLUDED_MS = 30L;
    private static final long STALE_VISIBLE_MS = 600L;

    private static double parseMoveThresholdSq() {
        String raw = System.getProperty("dx12.occMoveThreshold");
        if (raw == null || raw.isEmpty()) {
            return 0.5625; // 0.75^2 blocks
        }
        try {
            double val = Double.parseDouble(raw);
            return val >= 0.0 && Double.isFinite(val) ? val * val : 0.5625;
        } catch (NumberFormatException ignored) {
            return 0.5625;
        }
    }

    // Particle culling (camera-relative coordinates from QuadParticleRenderState.add)
    private static final float PARTICLE_MAX_DIST_SQ = 4096.0f;    // 64^2 blocks
    private static final float PARTICLE_BEHIND_MIN_DIST_SQ = 16.0f; // 4^2 blocks
    private static final float PARTICLE_BEHIND_COS_SQ = 0.3025f;  // (-0.55)^2, wide margin for >110° FOV

    static volatile ClientLevel activeLevel;
    static volatile double camX;
    static volatile double camY;
    static volatile double camZ;
    private static volatile float fwdX;
    private static volatile float fwdY;
    private static volatile float fwdZ;
    private static volatile long lastCameraMoveMs;
    private static long frameNowMs;
    private static long lastFrameNowNs;
    private static long lastCamUpdateMs;
    private static long lastProfitFrameNs;
    private static int cameraCheckSkip;

    /** Opt-in self-disabling profit gate (gated by {@link Dx12Config#isOcclusionProfitGate()}). */
    private static final GpuWaitMeter PROFIT_GATE = new GpuWaitMeter();

    /** Lightweight O(1) epoch-stamped section-visited pre-filter (direct-mapped, zero alloc, lock-free). */
    private static final int VISITED_SLOTS = 1 << 14; // 16384 slots
    private static final int VISITED_MASK = VISITED_SLOTS - 1;
    private static final AtomicLongArray VISITED_KEYS = new AtomicLongArray(VISITED_SLOTS);
    private static final AtomicIntegerArray VISITED_EPOCHS = new AtomicIntegerArray(VISITED_SLOTS);
    private static volatile int visitedEpoch = 1;

    private OcclusionCuller() {}

    /**
     * Updates cached camera pose and timestamp once per frame (or when {@link ClientLevel} changes).
     */
    public static void updateCamera(Minecraft mc) {
        if (mc == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long nowNs = System.nanoTime();
        frameNowMs = now;
        lastFrameNowNs = nowNs;
        advanceVisitedEpoch();
        if (Dx12Config.getInstance().isOcclusionProfitGate()) {
            long prev = lastProfitFrameNs;
            lastProfitFrameNs = nowNs;
            if (prev != 0L) {
                PROFIT_GATE.recordFrame(nowNs - prev, 0L, nowNs);
            }
        }
        updateCameraWithTime(mc, now);
        cameraCheckSkip = 63;
    }

    /**
     * Feeds a measured frame duration and GPU wait time into the optional occlusion profit gate.
     * Safe to ignore when {@link Dx12Config#isOcclusionProfitGate()} is disabled.
     */
    public static void recordGpuWait(long frameTimeNs, long gpuWaitNs) {
        if (Dx12Config.getInstance().isOcclusionProfitGate()) {
            PROFIT_GATE.recordFrame(frameTimeNs, gpuWaitNs, System.nanoTime());
        }
    }

    /**
     * O(1) lock-free hook for the terrain visibility graph to mark a chunk section as visited
     * in the current frame epoch as a fast pre-filter before raycasting.
     *
     * @param sectionKey packed section coordinate key
     * @return {@code true} if the slot was not already marked with {@code sectionKey} this epoch
     */
    public static boolean markSectionVisited(long sectionKey) {
        int epoch = visitedEpoch;
        int slot = mixSectionSlot(sectionKey);
        boolean wasNew = VISITED_EPOCHS.get(slot) != epoch || VISITED_KEYS.get(slot) != sectionKey;
        VISITED_KEYS.set(slot, sectionKey);
        VISITED_EPOCHS.set(slot, epoch);
        return wasNew;
    }

    /**
     * O(1) lock-free query for whether {@code sectionKey} was marked visited in the current epoch.
     */
    public static boolean isSectionVisited(long sectionKey) {
        int epoch = visitedEpoch;
        int slot = mixSectionSlot(sectionKey);
        return VISITED_EPOCHS.get(slot) == epoch && VISITED_KEYS.get(slot) == sectionKey;
    }

    private static int mixSectionSlot(long key) {
        long h = key ^ (key >>> 32);
        h *= 0x9E3779B97F4A7C15L;
        return (int) (h >>> 32) & VISITED_MASK;
    }

    private static void advanceVisitedEpoch() {
        int next = visitedEpoch + 1;
        if (next == 0) {
            for (int i = 0; i < VISITED_SLOTS; i++) {
                VISITED_EPOCHS.set(i, 0);
            }
            next = 1;
        }
        visitedEpoch = next;
    }

    private static void maybeUpdateCamera(Minecraft mc) {
        if (mc.level != activeLevel) {
            updateCamera(mc);
            return;
        }
        if (cameraCheckSkip > 0) {
            cameraCheckSkip--;
            return;
        }
        long ns = System.nanoTime();
        if ((ns - lastFrameNowNs) >= 4_000_000L) {
            lastFrameNowNs = ns;
            frameNowMs = System.currentTimeMillis();
        }
        long now = frameNowMs;
        if ((now - lastCamUpdateMs) >= 4L) {
            updateCameraWithTime(mc, now);
        }
        cameraCheckSkip = 63;
    }

    private static void updateCameraWithTime(Minecraft mc, long now) {
        lastCamUpdateMs = now;
        ClientLevel level = mc.level;
        if (level != activeLevel) {
            clearCaches(level);
        }
        if (level == null || mc.gameRenderer == null) {
            return;
        }
        Camera camera = mc.gameRenderer.mainCamera();
        if (camera == null || !camera.isInitialized()) {
            return;
        }
        Vec3 pos = camera.position();
        double nx = pos.x(), ny = pos.y(), nz = pos.z();
        double dx = nx - camX, dy = ny - camY, dz = nz - camZ;
        if ((dx * dx + dy * dy + dz * dz) > CAMERA_MOVE_DIST_SQ) {
            lastCameraMoveMs = now;
            OcclusionWorker.wakeWorker();
        }
        camX = nx; camY = ny; camZ = nz;
        Vector3fc fwd = camera.forwardVector();
        if (fwd != null) {
            fwdX = fwd.x(); fwdY = fwd.y(); fwdZ = fwd.z();
        }
    }

    /**
     * Fast lock-free check for whether an entity is occluded behind opaque full-cube blocks.
     * Always returns {@code false} (visible) for uncertain, near, special, or never-traced entities.
     */
    public static boolean isEntityCulled(Entity entity) {
        if (entity == null || entity.isRemoved()) return false;
        if (Dx12Config.getInstance().isOcclusionProfitGate() && !PROFIT_GATE.cullingPays()) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) return false;
        maybeUpdateCamera(mc);

        // Safety guards: never cull local player, camera entity, crosshair target, glowing, or vehicle/passengers
        if (entity == mc.player || entity == mc.getCameraEntity()
                || entity == mc.crosshairPickEntity || entity.isCurrentlyGlowing()
                || entity.getRootVehicle() == mc.player.getRootVehicle()) {
            return false;
        }
        double dx = entity.getX() - camX, dy = entity.getY() - camY, dz = entity.getZ() - camZ;
        if ((dx * dx + dy * dy + dz * dz) < MIN_CULL_DIST_SQ) return false;

        OcclusionWorker.ensureWorkerStarted();
        long now = frameNowMs;
        int id = entity.getId();
        long packed = OcclusionWorker.getEntityPacked(id);
        boolean occluded = packed != 0L && (packed & 1L) != 0L;
        long lastTraceMs = packed != 0L ? (packed >>> 1) : 0L;
        long retraceInterval = occluded ? RETRACE_OCCLUDED_MS : RETRACE_VISIBLE_MS;
        if (lastCameraMoveMs > lastTraceMs) retraceInterval = Math.min(retraceInterval, 50L);
        if ((packed == 0L || (now - lastTraceMs) >= retraceInterval)
                && OcclusionTargets.tryUpdateEntityTarget(id, entity.getBoundingBox(), now)) {
            OcclusionWorker.wakeWorker();
        }
        return packed != 0L && (now - lastTraceMs) <= STALE_VISIBLE_MS && occluded;
    }

    /**
     * Returns true when a non-empty entity occlusion snapshot is currently published
     * with a valid frame timestamp.
     */
    public static boolean hasEntitySnapshot() {
        return frameNowMs != 0L && OcclusionWorker.hasEntitySnapshot();
    }

    /**
     * Pure lock-free read-only lookup for cached entity occlusion state.
     * Never updates camera state, enqueues targets, acquires locks, or wakes the worker.
     */
    public static boolean isEntityOccludedReadOnly(int entityId) {
        long now = frameNowMs;
        if (now == 0L || !OcclusionWorker.hasEntitySnapshot()) return false;
        if (Dx12Config.getInstance().isOcclusionProfitGate() && !PROFIT_GATE.cullingPays()) return false;
        long packed = OcclusionWorker.getEntityPacked(entityId);
        if (packed == 0L || (packed & 1L) == 0L) return false;
        return (now - (packed >>> 1)) <= STALE_VISIBLE_MS;
    }

    /**
     * Fast lock-free check for whether a block entity (chest, sign, banner, shulker, etc.)
     * is occluded behind opaque full-cube blocks or beyond its renderer view distance.
     */
    public static boolean isBlockEntityCulled(BlockEntity be, BlockEntityRenderer<?, ?> renderer) {
        if (be == null || renderer == null || be.isRemoved() || renderer.shouldRenderOffScreen()) return false;
        if (Dx12Config.getInstance().isOcclusionProfitGate() && !PROFIT_GATE.cullingPays()) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) return false;
        maybeUpdateCamera(mc);

        BlockPos pos = be.getBlockPos();
        double dx = (pos.getX() + 0.5) - camX, dy = (pos.getY() + 0.5) - camY, dz = (pos.getZ() + 0.5) - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq < MIN_CULL_DIST_SQ) return false;
        int viewDist = renderer.getViewDistance();
        if (viewDist > 0 && distSq > (double) viewDist * (double) viewDist) return true;

        OcclusionWorker.ensureWorkerStarted();
        long now = frameNowMs;
        long key = pos.asLong();
        long packed = OcclusionWorker.getBePacked(key);
        boolean occluded = packed != 0L && (packed & 1L) != 0L;
        long lastTraceMs = packed != 0L ? (packed >>> 1) : 0L;
        long retraceInterval = occluded ? RETRACE_OCCLUDED_MS : RETRACE_VISIBLE_MS;
        if (lastCameraMoveMs > lastTraceMs) retraceInterval = Math.min(retraceInterval, 50L);
        if ((packed == 0L || (now - lastTraceMs) >= retraceInterval)
                && OcclusionTargets.tryUpdateBeTarget(key, pos, now)) {
            OcclusionWorker.wakeWorker();
        }
        return packed != 0L && (now - lastTraceMs) <= STALE_VISIBLE_MS && occluded;
    }

    /**
     * Ultra-fast synchronous particle check for camera-relative coordinates
     * (matching {@code QuadParticleRenderState.add}).
     * Culls particles beyond 64 blocks or well behind the camera frustum.
     */
    public static boolean isParticleCulled(float rx, float ry, float rz) {
        float distSq = rx * rx + ry * ry + rz * rz;
        if (distSq > PARTICLE_MAX_DIST_SQ) return true;
        if (distSq > PARTICLE_BEHIND_MIN_DIST_SQ) {
            float dot = rx * fwdX + ry * fwdY + rz * fwdZ;
            if (dot < 0.0f && (dot * dot) > distSq * PARTICLE_BEHIND_COS_SQ) return true;
        }
        return false;
    }

    /**
     * Clears all occlusion state caches (called automatically on level change/disconnect).
     */
    public static void clearCaches(ClientLevel newLevel) {
        OcclusionWorker.clearSnapshots(newLevel, () -> {
            lastProfitFrameNs = 0L;
            PROFIT_GATE.reset();
            advanceVisitedEpoch();
        });
    }
}
