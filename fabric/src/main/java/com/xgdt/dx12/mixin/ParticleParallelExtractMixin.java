package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.particle.GpuParticleConfig;
import com.xgdt.dx12.particle.ParticleParallelExtract;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleGroup;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.QuadParticleGroup;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Parallelizes {@link QuadParticleGroup#extractRenderState} across daemon workers for large
 * vanilla-only particle groups when the sequential GPU particle capture path is inactive.
 *
 * <p>Each chunk writes into an isolated {@link RecordingQuadState} buffer and merges into
 * {@link #particleTypeRenderState} sequentially on the render thread, preserving deterministic
 * order and vanilla crash reporting.
 */
@Mixin(QuadParticleGroup.class)
public abstract class ParticleParallelExtractMixin extends ParticleGroup<SingleQuadParticle> {

    @Shadow
    @Final
    private ParticleRenderType particleType;

    @Shadow
    @Final
    private QuadParticleRenderState particleTypeRenderState;

    @Unique
    private Object[] dx12$snapshotScratch = new Object[0];

    @Unique
    private int dx12$lastSnapshotCount;

    @Unique
    private RecordingQuadState[] dx12$statePool = new RecordingQuadState[0];

    protected ParticleParallelExtractMixin(ParticleEngine engine) {
        super(engine);
    }

    @Inject(method = "extractRenderState", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$parallelExtract(
            Frustum frustum,
            Camera camera,
            float partialTick,
            CallbackInfoReturnable<ParticleGroupRenderState> cir) {
        if (!Dx12Config.getInstance().isParticleParallelExtract()) {
            return;
        }
        // Avoid racing with SingleQuadParticleFastExtractMixin / GpuParticleManager on render thread.
        if (GpuParticleConfig.shouldUseGpuParticles()) {
            return;
        }
        if (ParticleParallelExtract.WORKERS <= 0) {
            return;
        }

        int size = this.particles.size();
        if (size < ParticleParallelExtract.MIN_PER_TASK) {
            return;
        }

        Object[] scratch = this.dx12$snapshotScratch;
        if (scratch.length < size) {
            int newCap = Math.max(size, scratch.length << 1);
            scratch = new Object[newCap];
            this.dx12$snapshotScratch = scratch;
            this.dx12$lastSnapshotCount = 0;
        }
        Object[] snapshot = this.particles.toArray(scratch);
        int count;
        if (snapshot != scratch) {
            this.dx12$snapshotScratch = snapshot;
            count = snapshot.length;
            this.dx12$lastSnapshotCount = count;
        } else {
            count = size;
            while (count > 0 && snapshot[count - 1] == null) {
                count--;
            }
            if (count < this.dx12$lastSnapshotCount) {
                Arrays.fill(snapshot, count, this.dx12$lastSnapshotCount, null);
            }
            this.dx12$lastSnapshotCount = count;
        }
        if (count < ParticleParallelExtract.MIN_PER_TASK) {
            return;
        }
        if (!dx12$vanillaOnly(snapshot, count)) {
            return;
        }

        int chunkSize = ParticleParallelExtract.computeChunkSize(count);
        int chunkCount = ParticleParallelExtract.computeChunkCount(count, chunkSize);
        RecordingQuadState[] results = this.dx12$statePool;
        if (results.length < chunkCount) {
            results = Arrays.copyOf(results, chunkCount);
            this.dx12$statePool = results;
        }
        for (int c = 0; c < chunkCount; c++) {
            RecordingQuadState local = results[c];
            if (local == null) {
                local = new RecordingQuadState();
                results[c] = local;
            } else {
                local.reset();
            }
        }

        final Object[] finalSnapshot = snapshot;
        final int finalCount = count;
        final RecordingQuadState[] finalResults = results;
        ParticleParallelExtract.executeWorkStealing(chunkCount, chunkIdx -> {
            int start = chunkIdx * chunkSize;
            int end = Math.min(start + chunkSize, finalCount);
            RecordingQuadState local = finalResults[chunkIdx];
            for (int i = start; i < end; i++) {
                SingleQuadParticle particle = (SingleQuadParticle) finalSnapshot[i];
                AABB bb = particle.getBoundingBox();
                double px = (bb.minX + bb.maxX) * 0.5;
                double py = (bb.minY + bb.maxY) * 0.5;
                double pz = (bb.minZ + bb.maxZ) * 0.5;
                if (frustum.pointInFrustum(px, py, pz)) {
                    try {
                        particle.extract(local, camera, partialTick);
                    } catch (Throwable t) {
                        local.error = t;
                        local.errorParticle = particle;
                        break;
                    }
                }
            }
        });

        // Merge deterministically on the render thread and reset pooled buffers to drop references.
        QuadParticleRenderState target = this.particleTypeRenderState;
        Throwable deferredError = null;
        SingleQuadParticle deferredParticle = null;
        for (int c = 0; c < chunkCount; c++) {
            RecordingQuadState local = results[c];
            if (local == null) {
                continue;
            }
            if (deferredError == null && local.error != null) {
                deferredError = local.error;
                deferredParticle = local.errorParticle;
            } else if (deferredError == null) {
                local.flushInto(target);
            }
            local.reset();
        }
        if (deferredError != null) {
            CrashReport report = CrashReport.forThrowable(deferredError, "Rendering Particle");
            CrashReportCategory category = report.addCategory("Particle being rendered");
            SingleQuadParticle failed = deferredParticle;
            Objects.requireNonNull(failed);
            category.setDetail("Particle", failed::toString);
            ParticleRenderType type = this.particleType;
            Objects.requireNonNull(type);
            category.setDetail("Particle Type", type::toString);
            throw new ReportedException(report);
        }

        cir.setReturnValue(target);
    }

    @Unique
    private static boolean dx12$vanillaOnly(Object[] particles, int count) {
        for (int i = 0; i < count; i++) {
            Object p = particles[i];
            if (p == null || !ParticleParallelExtract.vanillaOnlyClassName(p.getClass().getName())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Thread-isolated flat primitive buffer implementing {@link QuadParticleRenderState#add}
     * without allocating per-layer maps during parallel worker execution.
     */
    @Unique
    private static final class RecordingQuadState extends QuadParticleRenderState {
        private static final int INITIAL_CAPACITY = 64;
        private static final int FLOATS_PER_QUAD = 12;
        private static final int INTS_PER_QUAD = 2;

        private SingleQuadParticle.Layer[] layers = new SingleQuadParticle.Layer[INITIAL_CAPACITY];
        private float[] floats = new float[INITIAL_CAPACITY * FLOATS_PER_QUAD];
        private int[] ints = new int[INITIAL_CAPACITY * INTS_PER_QUAD];
        private int count;
        Throwable error;
        SingleQuadParticle errorParticle;

        @Override
        public void add(
                SingleQuadParticle.Layer layer,
                float x, float y, float z,
                float qx, float qy, float qz, float qw,
                float size,
                float u0, float u1, float v0, float v1,
                int color,
                int light) {
            int idx = this.count;
            if (idx >= this.layers.length) {
                int newCap = this.layers.length << 1;
                this.layers = Arrays.copyOf(this.layers, newCap);
                this.floats = Arrays.copyOf(this.floats, newCap * FLOATS_PER_QUAD);
                this.ints = Arrays.copyOf(this.ints, newCap * INTS_PER_QUAD);
            }
            this.layers[idx] = layer;
            int f = idx * FLOATS_PER_QUAD;
            float[] fd = this.floats;
            fd[f] = x;
            fd[f + 1] = y;
            fd[f + 2] = z;
            fd[f + 3] = qx;
            fd[f + 4] = qy;
            fd[f + 5] = qz;
            fd[f + 6] = qw;
            fd[f + 7] = size;
            fd[f + 8] = u0;
            fd[f + 9] = u1;
            fd[f + 10] = v0;
            fd[f + 11] = v1;
            int k = idx * INTS_PER_QUAD;
            int[] id = this.ints;
            id[k] = color;
            id[k + 1] = light;
            this.count = idx + 1;
        }

        void flushInto(QuadParticleRenderState target) {
            int n = this.count;
            SingleQuadParticle.Layer[] ls = this.layers;
            float[] fd = this.floats;
            int[] id = this.ints;
            for (int i = 0; i < n; i++) {
                int f = i * FLOATS_PER_QUAD;
                int k = i * INTS_PER_QUAD;
                target.add(
                    ls[i],
                    fd[f], fd[f + 1], fd[f + 2],
                    fd[f + 3], fd[f + 4], fd[f + 5], fd[f + 6],
                    fd[f + 7],
                    fd[f + 8], fd[f + 9], fd[f + 10], fd[f + 11],
                    id[k],
                    id[k + 1]
                );
            }
        }

        void reset() {
            int n = this.count;
            if (n > 0) {
                Arrays.fill(this.layers, 0, n, null);
                this.count = 0;
            }
            this.error = null;
            this.errorParticle = null;
        }
    }
}
