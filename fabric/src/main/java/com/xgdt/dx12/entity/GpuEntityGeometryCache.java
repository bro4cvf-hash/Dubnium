package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12GpuEntitiesNative;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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

    private static final ModelPart[] EMPTY_CHILDREN = new ModelPart[0];
    private static final VarHandle CUBES_HANDLE;
    private static final VarHandle CHILDREN_HANDLE;
    private static final boolean HANDLES_OK;
    private static int DBG_BAKES = 0;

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
        public final ModelPart[] children;
        public final boolean hasGeometry;

        BakedPart(int baseVertex, int vertexCount, int baseIndex, int indexCount, ModelPart[] children) {
            this.baseVertex = baseVertex;
            this.vertexCount = vertexCount;
            this.baseIndex = baseIndex;
            this.indexCount = indexCount;
            this.children = children;
            this.hasGeometry = indexCount > 0;
        }
    }

    private final IdentityHashMap<ModelPart, BakedPart> cache = new IdentityHashMap<>(256);
    private final long[] allocOut = new long[2];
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
            BakedPart empty = new BakedPart(0, 0, 0, 0, children);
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
            BakedPart empty = new BakedPart(0, 0, 0, 0, children);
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

        long vh = 1469598103934665603L;
        for (int i = 0, n = vertCount * VERTEX_STRIDE; i < n; i++) {
            vh = (vh ^ (vb.get(i) & 0xFF)) * 1099511628211L;
        }
        long ih = 1469598103934665603L;
        for (int i = 0, n = idxCount * INDEX_STRIDE; i < n; i++) {
            ih = (ih ^ (ib.get(i) & 0xFF)) * 1099511628211L;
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

        if (DBG_BAKES < 200) {
            DBG_BAKES++;
            StringBuilder sb = new StringBuilder();
            sb.append("bake bv=").append(baseVertex).append(" bi=").append(baseIndex)
              .append(" vc=").append(vertCount).append(" ic=").append(idxCount)
              .append(" vh=").append(Long.toHexString(vh)).append(" ih=").append(Long.toHexString(ih))
              .append(" v0=").append(vb.getFloat(0)).append(',').append(vb.getFloat(4)).append(',').append(vb.getFloat(8))
              .append(" v1=").append(vb.getFloat(VERTEX_STRIDE)).append(',').append(vb.getFloat(VERTEX_STRIDE + 4)).append(',').append(vb.getFloat(VERTEX_STRIDE + 8))
              .append(" uv0=").append(vb.getFloat(12)).append(',').append(vb.getFloat(16)).append('\n');
            try {
                Files.writeString(Path.of("E:/Minecraft/perfomance/DirectXmod/fabric/run/geom_debug.txt"), sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Throwable ignored) {}
        }
        this.dirtyUploads = true;
        BakedPart baked = new BakedPart(baseVertex, vertCount, baseIndex, idxCount, children);
        this.cache.put(part, baked);
        return baked;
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
