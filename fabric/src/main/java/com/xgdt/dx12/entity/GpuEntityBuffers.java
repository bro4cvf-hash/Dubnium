package com.xgdt.dx12.entity;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4fc;

/**
 * Direct pass/shadow staging buffers and scratch sort buffer for {@link GpuEntityManager}.
 */
final class GpuEntityBuffers {
    static final int INITIAL_PART_CAP = 4096;
    static final int INITIAL_SHADOW_CAP = 1024;

    final ByteBuffer[] passBuffers = new ByteBuffer[GpuEntityManager.PASS_COUNT];
    final int[] passCounts = new int[GpuEntityManager.PASS_COUNT];
    private final int maxPartCap;
    private final int maxShadowCap;
    ByteBuffer sortScratch;
    ByteBuffer shadowInstances;
    final ByteBuffer frameUniforms =
        ByteBuffer.allocateDirect(GpuEntityManager.FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    int[] sortIdx;
    int[] sortTmp;
    float[] sortDistSq;
    int shadowCount;

    GpuEntityBuffers(int maxPart, int maxShadow) {
        this.maxPartCap = Math.max(1, maxPart);
        this.maxShadowCap = Math.max(1, maxShadow);
        int initPart = Math.min(INITIAL_PART_CAP, this.maxPartCap);
        int initShadow = Math.min(INITIAL_SHADOW_CAP, this.maxShadowCap);
        int partBytes = GpuEntityManager.PART_INSTANCE_BYTES;
        for (int p = 0; p < GpuEntityManager.PASS_COUNT; p++) {
            this.passBuffers[p] = ByteBuffer.allocateDirect(initPart * partBytes)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
        this.sortScratch = ByteBuffer.allocateDirect(initPart * partBytes)
            .order(ByteOrder.LITTLE_ENDIAN);
        this.shadowInstances = ByteBuffer.allocateDirect(initShadow * GpuEntityManager.SHADOW_INSTANCE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
        this.sortIdx = new int[initPart];
        this.sortTmp = new int[initPart];
        this.sortDistSq = new float[initPart];
    }

    ByteBuffer ensurePassCapacity(int pass, int extraParts) {
        ByteBuffer buf = this.passBuffers[pass];
        int partBytes = GpuEntityManager.PART_INSTANCE_BYTES;
        int needBytes = extraParts * partBytes;
        if (buf.remaining() >= needBytes) return buf;
        int curCap = buf.capacity() / partBytes;
        int needed = this.passCounts[pass] + extraParts;
        if (needed > this.maxPartCap) return null;
        int newCap = curCap;
        while (newCap < needed) {
            newCap = (int) Math.min((long) this.maxPartCap, (long) newCap * 2L);
            if (newCap == curCap) break;
        }
        if (newCap < needed) return null;
        ByteBuffer grown = ByteBuffer.allocateDirect(newCap * partBytes).order(ByteOrder.LITTLE_ENDIAN);
        buf.flip();
        grown.put(buf);
        this.passBuffers[pass] = grown;
        return grown;
    }

    private ByteBuffer ensureShadowCapacity(int extraShadows) {
        int stride = GpuEntityManager.SHADOW_INSTANCE_BYTES;
        if (this.shadowInstances.remaining() >= extraShadows * stride) return this.shadowInstances;
        int needed = this.shadowCount + extraShadows;
        if (needed > this.maxShadowCap) return null;
        int newCap = this.shadowInstances.capacity() / stride;
        while (newCap < needed) {
            newCap = (int) Math.min((long) this.maxShadowCap, (long) newCap * 2L);
        }
        ByteBuffer grown = ByteBuffer.allocateDirect(newCap * stride).order(ByteOrder.LITTLE_ENDIAN);
        this.shadowInstances.flip();
        grown.put(this.shadowInstances);
        this.shadowInstances = grown;
        return grown;
    }

    void ensureSortCapacity(int count) {
        if (this.sortIdx.length < count) {
            int cap = Math.max(count, this.sortIdx.length * 2);
            this.sortIdx = new int[cap];
            this.sortTmp = new int[cap];
            this.sortDistSq = new float[cap];
        }
        int needBytes = count * GpuEntityManager.PART_INSTANCE_BYTES;
        if (this.sortScratch.capacity() < needBytes) {
            int capBytes = Math.max(needBytes, this.sortScratch.capacity() * 2);
            this.sortScratch = ByteBuffer.allocateDirect(capBytes).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    void reset() {
        for (int p = 0; p < GpuEntityManager.PASS_COUNT; p++) {
            this.passCounts[p] = 0;
            this.passBuffers[p].clear();
        }
        this.shadowCount = 0;
        this.sortScratch.clear();
        this.shadowInstances.clear();
    }

    boolean emitSectionUniform(byte[] packedRecords, float[] baseTx, float[] baseTy, float[] baseTz,
                               int pass, int partCount, float secDx, float secDy, float secDz) {
        if (pass < 0 || pass >= GpuEntityManager.PASS_COUNT || partCount <= 0) return false;
        ByteBuffer dst = ensurePassCapacity(pass, partCount);
        if (dst == null) return false;
        int partBytes = GpuEntityManager.PART_INSTANCE_BYTES;
        int totalBytes = partCount * partBytes;
        int startPos = dst.position();
        dst.put(packedRecords, 0, totalBytes);
        for (int i = 0; i < partCount; i++) {
            int outPos = startPos + i * partBytes;
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M03, baseTx[i] + secDx);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M13, baseTy[i] + secDy);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M23, baseTz[i] + secDz);
        }
        this.passCounts[pass] += partCount;
        return true;
    }

    boolean emitPrebakedUniform(byte[] records, float[] baseTx, float[] baseTy, float[] baseTz,
                                int pass, int partCount, float dx, float dy, float dz) {
        if (pass < 0 || pass >= GpuEntityManager.PASS_COUNT) return false;
        ByteBuffer dst = ensurePassCapacity(pass, partCount);
        if (dst == null) return false;
        int partBytes = GpuEntityManager.PART_INSTANCE_BYTES;
        for (int i = 0; i < partCount; i++) {
            int outPos = dst.position();
            dst.put(records, i * partBytes, partBytes);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M03, baseTx[i] + dx);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M13, baseTy[i] + dy);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M23, baseTz[i] + dz);
        }
        this.passCounts[pass] += partCount;
        return true;
    }

    boolean emitPrebakedInstance(byte[] records, int[] passes, int partCount, float dx, float dy, float dz) {
        int sC = this.passCounts[0], sP = this.passBuffers[0].position();
        int cC = this.passCounts[1], cP = this.passBuffers[1].position();
        int tC = this.passCounts[2], tP = this.passBuffers[2].position();
        int gC = this.passCounts[3], gP = this.passBuffers[3].position();
        int dC = this.passCounts[4], dP = this.passBuffers[4].position();
        int ccC = this.passCounts[5], ccP = this.passBuffers[5].position();
        int partBytes = GpuEntityManager.PART_INSTANCE_BYTES;
        for (int i = 0; i < partCount; i++) {
            int pass = passes[i];
            ByteBuffer dst = (pass >= 0 && pass < GpuEntityManager.PASS_COUNT) ? ensurePassCapacity(pass, 1) : null;
            if (dst == null) {
                this.passCounts[0] = sC; this.passBuffers[0].position(sP);
                this.passCounts[1] = cC; this.passBuffers[1].position(cP);
                this.passCounts[2] = tC; this.passBuffers[2].position(tP);
                this.passCounts[3] = gC; this.passBuffers[3].position(gP);
                this.passCounts[4] = dC; this.passBuffers[4].position(dP);
                this.passCounts[5] = ccC; this.passBuffers[5].position(ccP);
                return false;
            }
            int outPos = dst.position();
            dst.put(records, i * partBytes, partBytes);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M03, dst.getFloat(outPos + StaticBlockEntityCache.OFF_M03) + dx);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M13, dst.getFloat(outPos + StaticBlockEntityCache.OFF_M13) + dy);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M23, dst.getFloat(outPos + StaticBlockEntityCache.OFF_M23) + dz);
            this.passCounts[pass]++;
        }
        return true;
    }

    boolean writeShadow(Matrix4fc pose, float minX, float maxX, float y,
                        float minZ, float maxZ, float radius, float alpha) {
        ByteBuffer buf = ensureShadowCapacity(1);
        if (buf == null) {
            return false;
        }
        buf.putFloat(pose.m00()).putFloat(pose.m10()).putFloat(pose.m20()).putFloat(pose.m30());
        buf.putFloat(pose.m01()).putFloat(pose.m11()).putFloat(pose.m21()).putFloat(pose.m31());
        buf.putFloat(pose.m02()).putFloat(pose.m12()).putFloat(pose.m22()).putFloat(pose.m32());
        buf.putFloat(minX).putFloat(maxX).putFloat(y).putFloat(minZ);
        buf.putFloat(maxZ).putFloat(radius).putFloat(alpha).putFloat(0.0f);
        this.shadowCount++;
        return true;
    }

    void rollbackShadows(int savedCount) {
        if (savedCount >= 0 && savedCount < this.shadowCount) {
            this.shadowCount = savedCount;
            this.shadowInstances.position(savedCount * GpuEntityManager.SHADOW_INSTANCE_BYTES);
        }
    }

    ByteBuffer swapTranslucentScratch(ByteBuffer src, ByteBuffer dst) {
        this.passBuffers[GpuEntityManager.PASS_TRANSLUCENT] = dst;
        this.sortScratch = src;
        return dst;
    }
}
