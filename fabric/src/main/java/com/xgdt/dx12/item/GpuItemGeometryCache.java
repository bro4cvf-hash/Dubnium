package com.xgdt.dx12.item;

import com.xgdt.dx12.dx12.Dx12GpuItemsNative;
import com.xgdt.dx12.texture.mixinhelp.AtlasAnimVisibility;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import org.joml.Vector3fc;

/**
 * Caches baked item {@link BakedQuad} lists inside the persistent D3D12 item vertex/index arena.
 *
 * <p>Mirrors {@link com.xgdt.dx12.entity.GpuEntityGeometryCache}: each quad list is converted
 * once into packed 32-byte {@code GpuItemVertex} records and uploaded via
 * {@link Dx12GpuItemsNative}.
 */
public final class GpuItemGeometryCache {
    /**
     * Binary size of GpuItemVertex:
     * px, py, pz (12B) + u, v (8B) + nx, ny, nz, 0 (4B) + colorRGBA8 (4B) + reserved0 (4B) = 32B.
     */
    public static final int VERTEX_STRIDE = 32;
    public static final int INDEX_STRIDE = 4;
    public static final int DEFAULT_MAX_ENTRIES = 1024;

    private static final int WHITE_RGBA8 = 0xFFFFFFFF;

    /** Cached arena allocation and metadata for one {@link List} of {@link BakedQuad}s. */
    public static final class BakedItem {
        public final int baseVertex;
        public final int vertexCount;
        public final int baseIndex;
        public final int indexCount;
        public final boolean hasTranslucency;
        public final boolean hasGeometry;
        public final Identifier atlasLocation;

        BakedItem(int baseVertex,
                  int vertexCount,
                  int baseIndex,
                  int indexCount,
                  boolean hasTranslucency,
                  Identifier atlasLocation) {
            this.baseVertex = baseVertex;
            this.vertexCount = vertexCount;
            this.baseIndex = baseIndex;
            this.indexCount = indexCount;
            this.hasTranslucency = hasTranslucency;
            this.hasGeometry = indexCount > 0;
            this.atlasLocation = atlasLocation;
        }
    }

    private final int maxEntries;
    private final IdentityHashMap<List<BakedQuad>, BakedItem> cache;
    private final long[] allocOut = new long[2];
    private ByteBuffer vertScratch = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer idxScratch = ByteBuffer.allocateDirect(32 * 1024).order(ByteOrder.LITTLE_ENDIAN);
    private boolean dirtyUploads = false;

    public GpuItemGeometryCache() {
        this(DEFAULT_MAX_ENTRIES);
    }

    public GpuItemGeometryCache(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        this.cache = new IdentityHashMap<>(Math.min(256, this.maxEntries));
    }

    /**
     * Returns a cached {@link BakedItem} for the given quad list, or bakes and uploads it.
     *
     * <p>Returns {@code null} when the native arena is not ready, the cache is at capacity,
     * any quad uses a tint index other than untinted ({@code -1}) or layer {@code 0},
     * or quads mix atlases / use an atlas other than {@link TextureAtlas#LOCATION_ITEMS} or
     * {@link TextureAtlas#LOCATION_BLOCKS}.
     */
    public BakedItem getOrBake(List<BakedQuad> quads) {
        if (quads == null || quads.isEmpty()) {
            return null;
        }
        BakedItem existing = this.cache.get(quads);
        if (existing != null) {
            return existing;
        }
        if (!Dx12GpuItemsNative.isReady() || this.cache.size() >= this.maxEntries) {
            return null;
        }

        int quadCount = quads.size();
        Identifier atlasLocation = null;
        boolean hasTranslucency = false;

        for (int qi = 0; qi < quadCount; qi++) {
            BakedQuad quad = quads.get(qi);
            if (quad == null) {
                return null;
            }
            BakedQuad.MaterialInfo mat = quad.materialInfo();
            if (mat == null) {
                return null;
            }
            // Only accept untinted quads or single-layer tint 0; skip multi-tint layers conservatively.
            if (mat.isTinted() && mat.tintIndex() != 0) {
                return null;
            }
            TextureAtlasSprite sprite = mat.sprite();
            if (sprite == null) {
                return null;
            }
            Identifier quadAtlas = sprite.atlasLocation();
            if (quadAtlas == null
                    || (!TextureAtlas.LOCATION_ITEMS.equals(quadAtlas)
                        && !TextureAtlas.LOCATION_BLOCKS.equals(quadAtlas))) {
                return null;
            }
            if (atlasLocation == null) {
                atlasLocation = quadAtlas;
            } else if (!atlasLocation.equals(quadAtlas)) {
                return null;
            }
            if (mat.layer() != null && mat.layer().translucent()) {
                hasTranslucency = true;
            }
            if (TextureAtlas.LOCATION_BLOCKS.equals(quadAtlas) && sprite.isAnimated()) {
                AtlasAnimVisibility.markBlockSpriteBuilt(sprite.contents());
            }
        }

        int vertCount = quadCount * BakedQuad.VERTEX_COUNT;
        int idxCount = quadCount * 6;
        if (vertCount == 0 || idxCount == 0 || atlasLocation == null) {
            return null;
        }

        ensureScratchCapacity(vertCount * VERTEX_STRIDE, idxCount * INDEX_STRIDE);
        ByteBuffer vb = this.vertScratch;
        ByteBuffer ib = this.idxScratch;
        vb.clear();
        ib.clear();

        int localBaseVert = 0;
        for (int qi = 0; qi < quadCount; qi++) {
            BakedQuad quad = quads.get(qi);
            byte nx;
            byte ny;
            byte nz;
            Direction dir = quad.direction();
            if (dir != null) {
                Vector3fc unit = dir.getUnitVec3f();
                nx = quantizeSnorm8(unit.x());
                ny = quantizeSnorm8(unit.y());
                nz = quantizeSnorm8(unit.z());
            } else {
                Vector3fc p0 = quad.position0();
                Vector3fc p1 = quad.position1();
                Vector3fc p2 = quad.position2();
                float e1x = p1.x() - p0.x();
                float e1y = p1.y() - p0.y();
                float e1z = p1.z() - p0.z();
                float e2x = p2.x() - p0.x();
                float e2y = p2.y() - p0.y();
                float e2z = p2.z() - p0.z();
                float cx = e1y * e2z - e1z * e2y;
                float cy = e1z * e2x - e1x * e2z;
                float cz = e1x * e2y - e1y * e2x;
                float lenSq = cx * cx + cy * cy + cz * cz;
                if (lenSq > 1e-12f) {
                    float invLen = (float) (1.0 / Math.sqrt(lenSq));
                    nx = quantizeSnorm8(cx * invLen);
                    ny = quantizeSnorm8(cy * invLen);
                    nz = quantizeSnorm8(cz * invLen);
                } else {
                    nx = 0;
                    ny = 127;
                    nz = 0;
                }
            }

            for (int vi = 0; vi < BakedQuad.VERTEX_COUNT; vi++) {
                Vector3fc pos = quad.position(vi);
                long packedUv = quad.packedUV(vi);
                vb.putFloat(pos.x());
                vb.putFloat(pos.y());
                vb.putFloat(pos.z());
                vb.putFloat(UVPair.unpackU(packedUv));
                vb.putFloat(UVPair.unpackV(packedUv));
                vb.put(nx);
                vb.put(ny);
                vb.put(nz);
                vb.put((byte) 0);
                vb.putInt(WHITE_RGBA8);
                vb.putInt(0);
            }

            ib.putInt(localBaseVert);
            ib.putInt(localBaseVert + 1);
            ib.putInt(localBaseVert + 2);
            ib.putInt(localBaseVert + 2);
            ib.putInt(localBaseVert + 3);
            ib.putInt(localBaseVert);
            localBaseVert += BakedQuad.VERTEX_COUNT;
        }
        vb.flip();
        ib.flip();

        int rc = Dx12GpuItemsNative.allocMesh(vertCount, idxCount, this.allocOut);
        if (rc < 0) {
            return null;
        }
        int baseVertex = (int) this.allocOut[0];
        int baseIndex = (int) this.allocOut[1];

        if (!Dx12GpuItemsNative.uploadMesh(vb, 0, baseVertex, vertCount, ib, 0, baseIndex, idxCount)) {
            Dx12GpuItemsNative.freeMesh(baseVertex, vertCount, baseIndex, idxCount);
            return null;
        }

        this.dirtyUploads = true;
        BakedItem baked = new BakedItem(baseVertex, vertCount, baseIndex, idxCount, hasTranslucency, atlasLocation);
        this.cache.put(quads, baked);
        return baked;
    }

    public boolean consumeDirtyUploads() {
        boolean was = this.dirtyUploads;
        this.dirtyUploads = false;
        return was;
    }

    public void clear() {
        if (Dx12GpuItemsNative.isReady()) {
            for (BakedItem item : this.cache.values()) {
                if (item.hasGeometry) {
                    Dx12GpuItemsNative.freeMesh(item.baseVertex, item.vertexCount, item.baseIndex, item.indexCount);
                }
            }
        }
        this.cache.clear();
        this.dirtyUploads = false;
    }

    public int cachedItemCount() {
        return this.cache.size();
    }

    private void ensureScratchCapacity(int vertBytes, int idxBytes) {
        if (this.vertScratch.capacity() < vertBytes) {
            int newCap = Math.max(vertBytes, this.vertScratch.capacity() * 2);
            this.vertScratch = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
        }
        if (this.idxScratch.capacity() < idxBytes) {
            int newCap = Math.max(idxBytes, this.idxScratch.capacity() * 2);
            this.idxScratch = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private static byte quantizeSnorm8(float n) {
        float clamped = Math.max(-1.0f, Math.min(1.0f, n));
        return (byte) Math.round(clamped * 127.0f);
    }
}
