package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12GpuEntitiesNative;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.player.PlayerCapeModel;
import net.minecraft.client.model.player.PlayerModel;
import org.joml.Vector3fc;

/**
 * Caches baked {@link ModelPart} geometry inside the persistent D3D12 vertex/index arena.
 *
 * <p>Uses {@link VarHandle} (resolved once in static init) instead of per-frame reflection
 * to read {@code ModelPart.cubes} and {@code ModelPart.children}. Also caches a flat
 * {@code ModelPart[]} children array per node so recursive frame walks allocate zero objects.
 */
public final class GpuEntityGeometryCache {
    /** Binary size of GpuEntityVertex: px,py,pz (12) + u,v (8) + nx,ny,nz,_padN (4) + _r0,_r1 (8) = 32B. */
    public static final int VERTEX_STRIDE = 32;
    public static final int INDEX_STRIDE = 4;
    public static final int MESH_DESC_BYTES = 16;
    public static final int MAX_MESHES = 4096;

    private static final ModelPart[] EMPTY_CHILDREN = new ModelPart[0];
    private static final VarHandle CUBES_HANDLE;
    private static final VarHandle CHILDREN_HANDLE;
    private static final boolean HANDLES_OK;

    static {
        VarHandle cubes = null;
        VarHandle children = null;
        boolean ok = false;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(ModelPart.class, MethodHandles.lookup());
            cubes = lookup.findVarHandle(ModelPart.class, "cubes", List.class);
            children = lookup.findVarHandle(ModelPart.class, "children", Map.class);
            ok = true;
        } catch (Throwable t) {
            System.err.println("[dx12-gpu-entity] Failed to resolve ModelPart VarHandles: " + t);
        }
        CUBES_HANDLE = cubes;
        CHILDREN_HANDLE = children;
        HANDLES_OK = ok;
    }

    /** Cached arena allocation + immutable child snapshot for one {@link ModelPart}. */
    public static final class BakedPart {
        public final int baseVertex;
        public final int vertexCount;
        public final int baseIndex;
        public final int indexCount;
        public final int meshId;
        public final ModelPart[] children;
        public final boolean hasGeometry;

        BakedPart(int baseVertex, int vertexCount, int baseIndex, int indexCount, int meshId, ModelPart[] children) {
            this.baseVertex = baseVertex;
            this.vertexCount = vertexCount;
            this.baseIndex = baseIndex;
            this.indexCount = indexCount;
            this.meshId = meshId;
            this.children = children;
            this.hasGeometry = indexCount > 0;
        }
    }

    private final IdentityHashMap<ModelPart, BakedPart> cache = new IdentityHashMap<>(256);
    private final long[] allocOut = new long[2];
    private final ByteBuffer meshBuf = ByteBuffer.allocateDirect(MAX_MESHES * MESH_DESC_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final int[] meshIndexCounts = new int[MAX_MESHES];
    private int meshCount = 0;
    private int syncedMeshCount = 0;
    private ByteBuffer vertScratch = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
    private ByteBuffer idxScratch = ByteBuffer.allocateDirect(32 * 1024).order(ByteOrder.LITTLE_ENDIAN);
    private boolean dirtyUploads = false;

    public static boolean isModelEligible(Model<?> model) {
        if (!HANDLES_OK || model == null || model.root() == null) {
            return false;
        }
        if (model instanceof PlayerModel || model instanceof PlayerCapeModel || model instanceof HumanoidModel<?>) {
            return true;
        }
        // In MC 26.2, Model.renderToBuffer is final and always delegates to root().render(...).
        return true;
    }

    @SuppressWarnings("unchecked")
    public BakedPart getOrBake(ModelPart part) {
        BakedPart existing = this.cache.get(part);
        if (existing != null) {
            return existing;
        }
        if (!HANDLES_OK || !Dx12GpuEntitiesNative.isReady()) {
            return null;
        }

        Map<String, ModelPart> childMap = (Map<String, ModelPart>) CHILDREN_HANDLE.get(part);
        ModelPart[] children;
        if (childMap == null || childMap.isEmpty()) {
            children = EMPTY_CHILDREN;
        } else {
            children = childMap.values().toArray(EMPTY_CHILDREN);
        }

        List<ModelPart.Cube> cubes = (List<ModelPart.Cube>) CUBES_HANDLE.get(part);
        if (cubes == null || cubes.isEmpty()) {
            BakedPart empty = new BakedPart(0, 0, 0, 0, 0, children);
            this.cache.put(part, empty);
            return empty;
        }

        int vertCount = 0;
        int idxCount = 0;
        for (int ci = 0, cn = cubes.size(); ci < cn; ci++) {
            ModelPart.Polygon[] polygons = cubes.get(ci).polygons;
            for (int pi = 0; pi < polygons.length; pi++) {
                ModelPart.Vertex[] verts = polygons[pi].vertices();
                int vn = verts.length;
                if (vn < 3) {
                    continue;
                }
                vertCount += vn;
                idxCount += (vn == 4) ? 6 : (vn - 2) * 3;
            }
        }

        if (vertCount == 0 || idxCount == 0) {
            BakedPart empty = new BakedPart(0, 0, 0, 0, 0, children);
            this.cache.put(part, empty);
            return empty;
        }

        ensureScratchCapacity(vertCount * VERTEX_STRIDE, idxCount * INDEX_STRIDE);
        ByteBuffer vb = this.vertScratch;
        ByteBuffer ib = this.idxScratch;
        vb.clear();
        ib.clear();

        int localBaseVert = 0;
        for (int ci = 0, cn = cubes.size(); ci < cn; ci++) {
            ModelPart.Polygon[] polygons = cubes.get(ci).polygons;
            for (int pi = 0; pi < polygons.length; pi++) {
                ModelPart.Polygon poly = polygons[pi];
                ModelPart.Vertex[] verts = poly.vertices();
                int vn = verts.length;
                if (vn < 3) {
                    continue;
                }

                Vector3fc normal = poly.normal();
                byte nx = quantizeSnorm8(normal.x());
                byte ny = quantizeSnorm8(normal.y());
                byte nz = quantizeSnorm8(normal.z());

                for (int vi = 0; vi < vn; vi++) {
                    ModelPart.Vertex v = verts[vi];
                    vb.putFloat(v.worldX());
                    vb.putFloat(v.worldY());
                    vb.putFloat(v.worldZ());
                    vb.putFloat(v.u());
                    vb.putFloat(v.v());
                    vb.put(nx);
                    vb.put(ny);
                    vb.put(nz);
                    vb.put((byte) 0);
                    vb.putInt(0);
                    vb.putInt(0);
                }

                if (vn == 4) {
                    ib.putInt(localBaseVert);
                    ib.putInt(localBaseVert + 1);
                    ib.putInt(localBaseVert + 2);
                    ib.putInt(localBaseVert + 2);
                    ib.putInt(localBaseVert + 3);
                    ib.putInt(localBaseVert);
                } else {
                    for (int k = 1; k < vn - 1; k++) {
                        ib.putInt(localBaseVert);
                        ib.putInt(localBaseVert + k);
                        ib.putInt(localBaseVert + k + 1);
                    }
                }
                localBaseVert += vn;
            }
        }
        vb.flip();
        ib.flip();

        if (this.meshCount >= MAX_MESHES) {
            return null;
        }
        int rc = Dx12GpuEntitiesNative.allocMesh(vertCount, idxCount, this.allocOut);
        if (rc < 0) {
            return null;
        }
        int baseVertex = (int) this.allocOut[0];
        int baseIndex = (int) this.allocOut[1];

        if (!Dx12GpuEntitiesNative.uploadMesh(vb, 0, baseVertex, vertCount, ib, 0, baseIndex, idxCount)) {
            Dx12GpuEntitiesNative.freeMesh(baseVertex, vertCount, baseIndex, idxCount);
            return null;
        }

        int meshId = this.meshCount++;
        int mOff = meshId * MESH_DESC_BYTES;
        this.meshBuf.putInt(mOff, baseIndex);
        this.meshBuf.putInt(mOff + 4, idxCount);
        this.meshBuf.putInt(mOff + 8, baseVertex);
        this.meshBuf.putInt(mOff + 12, 0);
        this.meshIndexCounts[meshId] = idxCount;

        this.dirtyUploads = true;
        BakedPart baked = new BakedPart(baseVertex, vertCount, baseIndex, idxCount, meshId, children);
        this.cache.put(part, baked);
        return baked;
    }

    public int getMeshIndexCount(int meshId) {
        return (meshId >= 0 && meshId < this.meshCount) ? this.meshIndexCounts[meshId] : 0;
    }

    public boolean syncMeshesToNative() {
        if (this.meshCount <= this.syncedMeshCount) return true;
        int start = this.syncedMeshCount;
        int count = this.meshCount - start;
        if (!Dx12GpuEntitiesNative.syncMeshesRange(this.meshBuf, start * MESH_DESC_BYTES, start, count)) {
            return false;
        }
        this.syncedMeshCount = this.meshCount;
        return true;
    }

    public boolean consumeDirtyUploads() {
        boolean was = this.dirtyUploads;
        this.dirtyUploads = false;
        return was;
    }

    public void clear() {
        if (Dx12GpuEntitiesNative.isReady()) {
            for (BakedPart part : this.cache.values()) {
                if (part.hasGeometry) {
                    Dx12GpuEntitiesNative.freeMesh(part.baseVertex, part.vertexCount, part.baseIndex, part.indexCount);
                }
            }
        }
        this.cache.clear();
        this.meshCount = 0;
        this.syncedMeshCount = 0;
        this.dirtyUploads = false;
    }

    public int cachedPartCount() {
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
