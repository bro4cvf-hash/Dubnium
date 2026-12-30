package com.xgdt.dx12.entity;

import com.xgdt.dx12.texture.mixinhelp.AtlasAnimVisibility;

import com.xgdt.dx12.dx12.Dx12GpuBlockEntitiesNative;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4fc;

/**
 * Pure, MC-free deduplicating palette and binary packer for the dedicated D3D12
 * static block-entity renderer ({@code GpuBeInstance} 32B + palettes + 256B uniforms).
 */
public final class GpuBePalette {
    public static final int INSTANCE_BYTES = 32;
    public static final int BASIS_BYTES = 48;
    public static final int MESH_BYTES = 16;
    public static final int SPRITE_BYTES = 16;
    public static final int FRAME_UNIFORMS_BYTES = 256;
    public static final int MAX_ENTRIES = 65535;
    public static final int PART_BYTES_64 = 64;

    // GpuBeInstance lightSkinFlags bits (offset 16)
    public static final int BE_FLAG_CUTOUT_DISCARD = 1 << 28;
    public static final int BE_FLAG_EMISSIVE = 1 << 29;
    public static final int BE_FLAG_SPRITE_UV = 1 << 30;
    public static final int BE_FLAG_SHULKER_LID_BIAS = 1 << 31;

    // GpuBeFrameUniforms flags bits (offset 220)
    public static final int UF_FLIP_Y = 1;
    public static final int UF_REVERSE_Z = 1 << 1;
    public static final int UF_ENABLE_FOG = 1 << 2;
    public static final int UF_ENABLE_HIZ = 1 << 3;
    public static final int UF_ENABLE_DIST_CULL = 1 << 4;

    private static final GpuBePalette INSTANCE = new GpuBePalette();
    public static GpuBePalette getInstance() { return INSTANCE; }

    private final GpuBeIntTable basisTable = new GpuBeIntTable(9, 128);
    private final GpuBeIntTable meshTable = new GpuBeIntTable(4, 128);
    private final GpuBeIntTable spriteTable = new GpuBeIntTable(4, 128);
    private final int[] tmp9 = new int[9];
    private final int[] tmp4 = new int[4];

    private ByteBuffer basisBuf = ByteBuffer.allocateDirect(64 * BASIS_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer meshBuf = ByteBuffer.allocateDirect(64 * MESH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer spriteBuf = ByteBuffer.allocateDirect(64 * SPRITE_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private int basisCount, meshCount, spriteCount;
    private int syncedBasisCount, syncedMeshCount, syncedSpriteCount;

    public GpuBePalette() {
        // Reserve sprite slot 0 as identity rect (0, 0, 1, 1) matching native gSprites[0].
        internSprite(0.0f, 0.0f, 1.0f, 1.0f);
    }

    public int getBasisCount() { return this.basisCount; }
    public int getMeshCount() { return this.meshCount; }
    public int getSpriteCount() { return this.spriteCount; }
    public int getSyncedBasisCount() { return this.syncedBasisCount; }
    public int getSyncedMeshCount() { return this.syncedMeshCount; }
    public int getSyncedSpriteCount() { return this.syncedSpriteCount; }
    public ByteBuffer getBasisBuffer() { return this.basisBuf; }
    public ByteBuffer getMeshBuffer() { return this.meshBuf; }
    public ByteBuffer getSpriteBuffer() { return this.spriteBuf; }

    public int internBasis(float m00, float m01, float m02,
                           float m10, float m11, float m12,
                           float m20, float m21, float m22) {
        int[] k = this.tmp9;
        k[0] = canonFloatBits(m00); k[1] = canonFloatBits(m01); k[2] = canonFloatBits(m02);
        k[3] = canonFloatBits(m10); k[4] = canonFloatBits(m11); k[5] = canonFloatBits(m12);
        k[6] = canonFloatBits(m20); k[7] = canonFloatBits(m21); k[8] = canonFloatBits(m22);
        int existing = this.basisTable.find(k);
        if (existing >= 0) return existing;
        int id = this.basisCount;
        if (id >= MAX_ENTRIES) return -1;
        this.basisBuf = ensureCap(this.basisBuf, (id + 1) * BASIS_BYTES);
        int off = id * BASIS_BYTES;
        this.basisBuf.putInt(off,      k[0]); this.basisBuf.putInt(off + 4,  k[1]); this.basisBuf.putInt(off + 8,  k[2]); this.basisBuf.putInt(off + 12, 0);
        this.basisBuf.putInt(off + 16, k[3]); this.basisBuf.putInt(off + 20, k[4]); this.basisBuf.putInt(off + 24, k[5]); this.basisBuf.putInt(off + 28, 0);
        this.basisBuf.putInt(off + 32, k[6]); this.basisBuf.putInt(off + 36, k[7]); this.basisBuf.putInt(off + 40, k[8]); this.basisBuf.putInt(off + 44, 0);
        this.basisTable.insert(k, id);
        this.basisCount = id + 1;
        return id;
    }

    public int internMesh(int baseIndex, int indexCount, int baseVertex, int flags) {
        int[] k = this.tmp4;
        k[0] = baseIndex; k[1] = indexCount; k[2] = baseVertex; k[3] = flags;
        int existing = this.meshTable.find(k);
        if (existing >= 0) return existing;
        int id = this.meshCount;
        if (id >= MAX_ENTRIES) return -1;
        this.meshBuf = ensureCap(this.meshBuf, (id + 1) * MESH_BYTES);
        int off = id * MESH_BYTES;
        this.meshBuf.putInt(off,      baseIndex);
        this.meshBuf.putInt(off + 4,  indexCount);
        this.meshBuf.putInt(off + 8,  baseVertex);
        this.meshBuf.putInt(off + 12, flags);
        this.meshTable.insert(k, id);
        this.meshCount = id + 1;
        return id;
    }

    public int internSprite(float u0, float v0, float u1, float v1) {
        int[] k = this.tmp4;
        k[0] = canonFloatBits(u0); k[1] = canonFloatBits(v0);
        k[2] = canonFloatBits(u1); k[3] = canonFloatBits(v1);
        int existing = this.spriteTable.find(k);
        if (existing >= 0) return existing;
        int id = this.spriteCount;
        if (id >= MAX_ENTRIES) return -1;
        this.spriteBuf = ensureCap(this.spriteBuf, (id + 1) * SPRITE_BYTES);
        int off = id * SPRITE_BYTES;
        this.spriteBuf.putInt(off,      k[0]);
        this.spriteBuf.putInt(off + 4,  k[1]);
        this.spriteBuf.putInt(off + 8,  k[2]);
        this.spriteBuf.putInt(off + 12, k[3]);
        this.spriteTable.insert(k, id);
        this.spriteCount = id + 1;
        AtlasAnimVisibility.markBlockUvBuilt(u0, v0, u1, v1);
        return id;
    }

    /**
     * Converts {@code partCount} 96-byte {@code GpuEntityPartInstance} records into
     * 32-byte {@code GpuBeInstance} records inside {@code out32B} (little-endian).
     * Returns {@code false} if any palette overflows {@value #MAX_ENTRIES} or {@code out32B} is too small.
     */
    public boolean packFrom64B(byte[] records64, int partCount, ByteBuffer out32B,
                               GpuEntityGeometryCache geomCache) {
        if (partCount <= 0 || records64 == null || out32B == null
                || records64.length < partCount * PART_BYTES_64
                || out32B.capacity() < partCount * INSTANCE_BYTES) {
            return false;
        }
        out32B.clear();
        for (int i = 0; i < partCount; i++) {
            int s = i * PART_BYTES_64;
            float m00 = getFloatLE(records64, s);
            float m01 = getFloatLE(records64, s + 4);
            float m02 = getFloatLE(records64, s + 8);
            float tx  = getFloatLE(records64, s + 12);
            float m10 = getFloatLE(records64, s + 16);
            float m11 = getFloatLE(records64, s + 20);
            float m12 = getFloatLE(records64, s + 24);
            float ty  = getFloatLE(records64, s + 28);
            float m20 = getFloatLE(records64, s + 32);
            float m21 = getFloatLE(records64, s + 36);
            float m22 = getFloatLE(records64, s + 40);
            float tz  = getFloatLE(records64, s + 44);

            int tintColor     = getIntLE(records64, s + 48);
            int lightOverlay  = getIntLE(records64, s + 52);
            int skinFlagsBias = getIntLE(records64, s + 56);
            int meshAndSprite = getIntLE(records64, s + 60);

            int skinIndex  = skinFlagsBias & 0xFFF;
            int flags      = (skinFlagsBias >>> 12) & 0xFFF;
            int biasBucket = (skinFlagsBias >>> 24) & 0x7F;
            int meshId     = meshAndSprite & 0xFFFF;
            int spriteId   = (meshAndSprite >>> 16) & 0xFFFF;
            int indexCount = (geomCache != null) ? geomCache.getMeshIndexCount(meshId) : 0;

            if (meshId >= MAX_ENTRIES || spriteId >= MAX_ENTRIES || indexCount < 0 || indexCount > 0xFFFF) {
                return false;
            }
            int basisId = internBasis(m00, m01, m02, m10, m11, m12, m20, m21, m22);
            if (basisId < 0) return false;

            int lightSkinFlags = (lightOverlay & 0xFFFF) | ((skinIndex & 0xFFF) << 16);
            if ((flags & GpuEntityPassRouter.FLAG_CUTOUT_DISCARD) != 0) lightSkinFlags |= BE_FLAG_CUTOUT_DISCARD;
            if ((flags & GpuEntityPassRouter.FLAG_EMISSIVE) != 0)       lightSkinFlags |= BE_FLAG_EMISSIVE;
            if ((flags & GpuEntityPassRouter.FLAG_SPRITE_UV) != 0)      lightSkinFlags |= BE_FLAG_SPRITE_UV;
            if (biasBucket == 16)                                       lightSkinFlags |= BE_FLAG_SHULKER_LID_BIAS;

            int d = i * INSTANCE_BYTES;
            out32B.putFloat(d,      tx);
            out32B.putFloat(d + 4,  ty);
            out32B.putFloat(d + 8,  tz);
            out32B.putInt(d + 12,   tintColor);
            out32B.putInt(d + 16,   lightSkinFlags);
            out32B.putInt(d + 20,   (basisId & 0xFFFF) | ((meshId & 0xFFFF) << 16));
            out32B.putInt(d + 24,   (spriteId & 0xFFFF) | ((indexCount & 0xFFFF) << 16));
            out32B.putInt(d + 28,   biasBucket);
        }
        out32B.position(0).limit(partCount * INSTANCE_BYTES);
        return true;
    }

    public boolean syncSpritesToNative() {
        if (this.spriteCount <= this.syncedSpriteCount) return true;
        int start = this.syncedSpriteCount;
        int count = this.spriteCount - start;
        if (!com.xgdt.dx12.dx12.Dx12GpuEntitiesNative.syncSpritesRange(this.spriteBuf, start * SPRITE_BYTES, start, count)) {
            return false;
        }
        this.syncedSpriteCount = this.spriteCount;
        return true;
    }

    /** Uploads only newly added palette ranges to the native D3D12 BE engine. */
    public boolean syncToNative() {
        if (this.basisCount > this.syncedBasisCount) {
            int start = this.syncedBasisCount;
            int count = this.basisCount - start;
            if (!Dx12GpuBlockEntitiesNative.syncBasesRange(this.basisBuf, start * BASIS_BYTES, start, count)) {
                return false;
            }
            this.syncedBasisCount = this.basisCount;
        }
        if (this.meshCount > this.syncedMeshCount) {
            int start = this.syncedMeshCount;
            int count = this.meshCount - start;
            if (!Dx12GpuBlockEntitiesNative.syncMeshesRange(this.meshBuf, start * MESH_BYTES, start, count)) {
                return false;
            }
            this.syncedMeshCount = this.meshCount;
        }
        if (this.spriteCount > this.syncedSpriteCount) {
            int start = this.syncedSpriteCount;
            int count = this.spriteCount - start;
            if (!Dx12GpuBlockEntitiesNative.syncSpritesRange(this.spriteBuf, start * SPRITE_BYTES, start, count)) {
                return false;
            }
            this.syncedSpriteCount = this.spriteCount;
        }
        return true;
    }

    public void clear() {
        this.basisTable.clear();
        this.meshTable.clear();
        this.spriteTable.clear();
        this.basisCount = 0;
        this.meshCount = 0;
        this.spriteCount = 0;
        this.syncedBasisCount = 0;
        this.syncedMeshCount = 0;
        this.syncedSpriteCount = 0;
        internSprite(0.0f, 0.0f, 1.0f, 1.0f);
    }

    /**
     * Writes the 256B {@code GpuBeFrameUniforms} struct matching native HLSL layout.
     * Extracts 6 inward-facing normalized Gribb-Hartmann frustum planes for D3D12 Reverse-Z {@code [0..1]}.
     */
    public static void writeFrameUniforms(
            ByteBuffer buf, Matrix4fc m,
            double camX, double camY, double camZ,
            float l0x, float l0y, float l0z,
            float l1x, float l1y, float l1z,
            float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd, float alphaCutoff,
            int flags, float maxDistBlocks) {
        buf.clear();
        // 0..63: column-major viewProj
        m.get(0, buf);

        // 64..159: 6 normalized inward-facing frustum planes (Reverse-Z [0, 1])
        float r0x = m.m00(), r0y = m.m10(), r0z = m.m20(), r0w = m.m30();
        float r1x = m.m01(), r1y = m.m11(), r1z = m.m21(), r1w = m.m31();
        float r2x = m.m02(), r2y = m.m12(), r2z = m.m22(), r2w = m.m32();
        float r3x = m.m03(), r3y = m.m13(), r3z = m.m23(), r3w = m.m33();
        writePlane(buf, 64,  r3x + r0x, r3y + r0y, r3z + r0z, r3w + r0w); // Left
        writePlane(buf, 80,  r3x - r0x, r3y - r0y, r3z - r0z, r3w - r0w); // Right
        writePlane(buf, 96,  r3x + r1x, r3y + r1y, r3z + r1z, r3w + r1w); // Bottom
        writePlane(buf, 112, r3x - r1x, r3y - r1y, r3z - r1z, r3w - r1w); // Top
        writePlane(buf, 128, r3x - r2x, r3y - r2y, r3z - r2z, r3w - r2w); // Near (z <= w)
        writePlane(buf, 144, r2x,       r2y,       r2z,       r2w);       // Far  (z >= 0)

        // 160..175: lightDir0[4]
        buf.putFloat(160, l0x).putFloat(164, l0y).putFloat(168, l0z).putFloat(172, 0.0f);
        // 176..191: lightDir1[4]
        buf.putFloat(176, l1x).putFloat(180, l1y).putFloat(184, l1z).putFloat(188, 0.0f);
        // 192..207: fogColor[4]
        buf.putFloat(192, fogR).putFloat(196, fogG).putFloat(200, fogB).putFloat(204, fogA);
        // 208..223: fogStart, fogEnd, alphaCutoff, flags
        buf.putFloat(208, fogStart).putFloat(212, fogEnd).putFloat(216, alphaCutoff).putInt(220, flags);

        // 224..247: camera split coordinates
        int camBlockX = (int) Math.floor(camX);
        int camBlockY = (int) Math.floor(camY);
        int camBlockZ = (int) Math.floor(camZ);
        buf.putInt(224, camBlockX).putInt(228, camBlockY).putInt(232, camBlockZ);
        buf.putFloat(236, (float) (camX - camBlockX));
        buf.putFloat(240, (float) (camY - camBlockY));
        buf.putFloat(244, (float) (camZ - camBlockZ));

        // 248..255: maxDistSq, sectionCount (0, filled by native)
        float maxDistSq = maxDistBlocks > 0.0f ? maxDistBlocks * maxDistBlocks : 0.0f;
        buf.putFloat(248, maxDistSq).putInt(252, 0);
        buf.position(0).limit(FRAME_UNIFORMS_BYTES);
    }

    private static void writePlane(ByteBuffer buf, int off, float nx, float ny, float nz, float d) {
        float lenSq = nx * nx + ny * ny + nz * nz;
        if (lenSq > 1e-12f && Float.isFinite(lenSq)) {
            float inv = (float) (1.0 / Math.sqrt(lenSq));
            buf.putFloat(off, nx * inv).putFloat(off + 4, ny * inv).putFloat(off + 8, nz * inv).putFloat(off + 12, d * inv);
        } else {
            buf.putFloat(off, 0.0f).putFloat(off + 4, 0.0f).putFloat(off + 8, 0.0f).putFloat(off + 12, 1.0f);
        }
    }

    private static int canonFloatBits(float v) {
        return v == 0.0f ? 0 : Float.floatToRawIntBits(v);
    }

    private static ByteBuffer ensureCap(ByteBuffer buf, int needed) {
        if (buf.capacity() >= needed) return buf;
        int newCap = Math.max(needed, buf.capacity() * 2);
        ByteBuffer grown = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(0).limit(buf.capacity());
        grown.put(buf);
        return grown;
    }

    private static int getIntLE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static float getFloatLE(byte[] b, int off) {
        return Float.intBitsToFloat(getIntLE(b, off));
    }
}
