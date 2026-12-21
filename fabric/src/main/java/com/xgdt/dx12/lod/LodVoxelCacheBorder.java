package com.xgdt.dx12.lod;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

/**
 * {@link LodVoxelCache} 的缓存键与「邻居边界采样」包装源。
 *
 * <p>Voxy 的 mesher 在 <b>边界 32³ section 的外侧</b>会 acquire 相邻 section 的
 * 原始数据（{@code RenderDataFactory.acquireNeighborData}），只在邻居确实被实心
 * 方块遮住时才剔除边界面。这里把四条边的相邻区块读进来，交给 mesher 的
 * {@code borderColor/borderName}。读不到时返回 UNKNOWN，mesher 会保守当实心
 * （不刷墙），真正露出的洞由高度场兜底。
 */
final class LodVoxelCacheBorder {

    private static final Semaphore REGION_BUILD_PERMITS =
        new Semaphore(Math.max(1, Integer.getInteger("dx12.lodRegionBuildPermits", 2)));

    private LodVoxelCacheBorder() {
    }

    static void runRegionBuild(RegionKey key, AtomicInteger generation,
                               IntSupplier anchorX, IntSupplier anchorZ,
                               Map<RegionKey, LodVoxelMesher.Mesh> readyRegions,
                               Set<RegionKey> missingRegions, Set<RegionKey> pendingRegions,
                               AtomicInteger completed) {
        boolean acquired = false;
        try {
            REGION_BUILD_PERMITS.acquire();
            acquired = true;
            int gen = generation.get();
            int ax = anchorX.getAsInt();
            int az = anchorZ.getAsInt();
            LodRegionCache regionCache = LodRegionCache.getInstance();
            if (!regionCache.isSpriteUvReady()) {
                return;
            }
            LodVoxelMesher.Mesh mesh = buildRegionMesh(key, ax, az, regionCache);
            if (mesh == null) {
                if (gen == generation.get()) {
                    missingRegions.add(key);
                }
            } else if (gen == generation.get() && ax == anchorX.getAsInt() && az == anchorZ.getAsInt()) {
                readyRegions.put(key, mesh);
            }
            completed.incrementAndGet();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
            missingRegions.add(key);
        } finally {
            if (acquired) {
                REGION_BUILD_PERMITS.release();
            }
            pendingRegions.remove(key);
        }
    }

    static void runChunkBuild(Key key, AtomicInteger generation,
                              IntSupplier anchorX, IntSupplier anchorZ,
                              Map<Key, LodVoxelMesher.Mesh> ready,
                              Set<Key> missing, Set<Key> pending,
                              AtomicInteger completed) {
        try {
            int gen = generation.get();
            int ax = anchorX.getAsInt();
            int az = anchorZ.getAsInt();
            LodRegionCache regionCache = LodRegionCache.getInstance();
            if (!regionCache.isSpriteUvReady()) {
                return;
            }
            LodVoxelMesher.Mesh mesh = buildChunkMesh(key, ax, az, regionCache);
            if (mesh == null) {
                if (gen == generation.get()) {
                    missing.add(key);
                }
            } else if (gen == generation.get() && ax == anchorX.getAsInt() && az == anchorZ.getAsInt()) {
                ready.put(key, mesh);
            }
            completed.incrementAndGet();
        } catch (Throwable ignored) {
            missing.add(key);
        } finally {
            pending.remove(key);
        }
    }

    record Key(int x, int z, int shift) {
    }

    /** 远景超级块缓存键：x/z 以超级块为单位（一块 = size*16 方块）。 */
    record RegionKey(int x, int z, int shift, int size) {
    }

    /**
     * 给一个区块/超块源包上「邻居边界采样」。
     */
    static LodVoxelMesher.VoxelSource withBorder(LodVoxelMesher.VoxelSource inner,
                                                 LodRegionCache cache,
                                                 int baseWorldX, int baseWorldZ,
                                                 int widthBlocks) {
        int minChunkX = baseWorldX >> 4;
        int maxChunkX = (baseWorldX + widthBlocks - 1) >> 4;
        int minChunkZ = baseWorldZ >> 4;
        int maxChunkZ = (baseWorldZ + widthBlocks - 1) >> 4;
        Map<Long, LodRegionCache.VoxelChunk> border = new HashMap<>();
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            loadBorder(border, cache, minChunkX - 1, cz);
            loadBorder(border, cache, maxChunkX + 1, cz);
        }
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            loadBorder(border, cache, cx, minChunkZ - 1);
            loadBorder(border, cache, cx, maxChunkZ + 1);
        }
        return new BorderedSource(inner, baseWorldX, baseWorldZ, border);
    }

    static LodVoxelMesher.Mesh buildRegionMesh(RegionKey key, int ax, int az,
                                               LodRegionCache regionCache) {
        LodRegionCache.VoxelRegion region = regionCache.readVoxelRegion(
            key.x(), key.z(), key.size());
        if (region == null) {
            return null;
        }
        int width = key.size() * 16;
        LodVoxelMesher.VoxelSource source = withBorder(region, regionCache,
            key.x() * width, key.z() * width, width);
        return LodVoxelMesher.mesh(source, width,
            key.x() * key.size(), key.z() * key.size(), ax, az, key.shift(), regionCache, true);
    }

    static LodVoxelMesher.Mesh buildChunkMesh(Key key, int ax, int az,
                                              LodRegionCache regionCache) {
        LodRegionCache.VoxelChunk chunk = regionCache.readVoxelOrLive(key.x(), key.z());
        if (chunk == null) {
            return null;
        }
        // 顶点写成「世界坐标 − 锚点」：着色器里再用 CameraPos 做相机相对变换。
        // 传入 regionCache 让 mesher 查图集 UV 矩形；withBorder 再把四邻区块
        // 的真实方块数据读进来，区块边界上的面才能按邻居实际内容剔除。
        LodVoxelMesher.VoxelSource source = withBorder(chunk, regionCache,
            key.x() * 16, key.z() * 16, 16);
        boolean live = regionCache.liveVoxel(key.x(), key.z()) != null;
        // 近圈同档位区块之间不需要强制边界墙（边界数据是真实邻居，
        // 正常剔除即可）；只有 shift>0 的档位切换处保留，避免竖缝。
        return LodVoxelMesher.mesh(source, 16, key.x(), key.z(), ax, az,
            key.shift(), regionCache, !live, key.shift() != 0);
    }

    private static void loadBorder(Map<Long, LodRegionCache.VoxelChunk> map,
                                   LodRegionCache cache, int chunkX, int chunkZ) {
        long key = chunkKey(chunkX, chunkZ);
        if (map.containsKey(key)) {
            return;
        }
        map.put(key, cache.readVoxelOrLive(chunkX, chunkZ));
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    /** 委托本区块的 {@link LodVoxelMesher.VoxelSource}，越界 x/z 查相邻区块。 */
    private static final class BorderedSource implements LodVoxelMesher.VoxelSource {
        private final LodVoxelMesher.VoxelSource inner;
        private final int baseX;
        private final int baseZ;
        private final Map<Long, LodRegionCache.VoxelChunk> border;

        BorderedSource(LodVoxelMesher.VoxelSource inner, int baseX, int baseZ,
                       Map<Long, LodRegionCache.VoxelChunk> border) {
            this.inner = inner;
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.border = border;
        }

        @Override
        public int minY() {
            return this.inner.minY();
        }

        @Override
        public int height() {
            return this.inner.height();
        }

        @Override
        public int topY() {
            return this.inner.topY();
        }

        @Override
        public int color(int x, int y, int z) {
            return this.inner.color(x, y, z);
        }

        @Override
        public String blockName(int x, int y, int z) {
            return this.inner.blockName(x, y, z);
        }

        @Override
        public int borderColor(int x, int y, int z) {
            int wx = this.baseX + x;
            int wz = this.baseZ + z;
            LodRegionCache.VoxelChunk chunk = this.border.get(chunkKey(wx >> 4, wz >> 4));
            if (chunk == null) {
                return LodVoxelMesher.UNKNOWN_COLOR;
            }
            return chunk.color(wx & 15, y, wz & 15);
        }

        @Override
        public String borderName(int x, int y, int z) {
            int wx = this.baseX + x;
            int wz = this.baseZ + z;
            LodRegionCache.VoxelChunk chunk = this.border.get(chunkKey(wx >> 4, wz >> 4));
            if (chunk == null) {
                return null;
            }
            return chunk.blockName(wx & 15, y, wz & 15);
        }
    }
}
