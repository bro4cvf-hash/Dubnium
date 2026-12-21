package com.xgdt.dx12.lod;

import com.xgdt.dx12.lod.LodRegionCache.ChunkColumns;
import com.xgdt.dx12.lod.LodRegionCache.VoxelChunk;
import com.xgdt.dx12.lod.LodRegionCache.VoxelRegion;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

/**
 * {@link LodRegionCache} 的后台读盘调度器与列/体素内存缓存。
 */
final class LodRegionReader {

    /** 缓存区块数上限（每块 ~1.6KB，131072 块约 200MB）。 */
    private static final int MAX_CHUNKS = 131072;
    /** 无数据区块的登记上限。 */
    private static final int MAX_MISSING = 131072;
    /** 待读队列上限，超出后丢弃本次请求（下一次重建会重试）。 */
    private static final int QUEUE_LIMIT = 32768;
    /** 后台读盘线程数。 */
    private static final int WORKERS = 3;
    /** 「确认无数据」的 TTL（15 秒）。 */
    private static final long MISSING_TTL_NS = 15_000_000_000L;

    private final LodRegionStoreManager storeManager;
    private final LodRegionIo regionIo;

    private final ExecutorService worker = Executors.newFixedThreadPool(WORKERS, task -> {
        Thread thread = new Thread(task, "dx12-lod-region");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private final ArrayBlockingQueue<Long> queue = new ArrayBlockingQueue<>(QUEUE_LIMIT);
    private final Set<Long> pending = ConcurrentHashMap.newKeySet();
    private final AtomicInteger draining = new AtomicInteger();
    final AtomicLong columnVersion = new AtomicLong();

    private final Map<Long, ChunkColumns> columns = Collections.synchronizedMap(
        new LinkedHashMap<Long, ChunkColumns>(2048, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, ChunkColumns> eldest) {
                return size() > MAX_CHUNKS;
            }
        });

    private final Map<Long, VoxelChunk> decodedVoxels = Collections.synchronizedMap(
        new LinkedHashMap<Long, VoxelChunk>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, VoxelChunk> eldest) {
                return size() > 512;
            }
        });

    private final Map<Long, VoxelChunk> liveVoxels = Collections.synchronizedMap(
        new LinkedHashMap<Long, VoxelChunk>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, VoxelChunk> eldest) {
                return size() > 512;
            }
        });

    private final Map<Long, Long> missing = Collections.synchronizedMap(
        new LinkedHashMap<Long, Long>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Long> eldest) {
                return size() > MAX_MISSING;
            }
        });

    volatile Path regionDir;
    volatile ResourceKey<Level> dimension;
    volatile int minY;
    volatile int height;
    volatile int bits;

    LodRegionReader(LodRegionStoreManager storeManager, LodRegionIo regionIo) {
        this.storeManager = storeManager;
        this.regionIo = regionIo;
    }

    void clearCaches() {
        this.columns.clear();
        this.decodedVoxels.clear();
        this.liveVoxels.clear();
        this.missing.clear();
        this.pending.clear();
        this.queue.clear();
        this.regionIo.clear();
        this.columnVersion.incrementAndGet();
    }

    int cachedCount() {
        return this.columns.size();
    }

    int pendingCount() {
        return this.pending.size();
    }

    VoxelChunk liveVoxel(int chunkX, int chunkZ) {
        return this.liveVoxels.get(ChunkPos.pack(chunkX, chunkZ));
    }

    void putLive(int chunkX, int chunkZ, VoxelChunk chunk) {
        if (chunk == null) {
            return;
        }
        this.liveVoxels.put(ChunkPos.pack(chunkX, chunkZ), chunk);
        LodVoxelCache.getInstance().invalidateMesh(chunkX, chunkZ);
    }

    void invalidate(int chunkX, int chunkZ) {
        long key = ChunkPos.pack(chunkX, chunkZ);
        this.columns.remove(key);
        this.missing.remove(key);
        this.decodedVoxels.remove(key);
        this.liveVoxels.remove(key);
        this.storeManager.remove(key);
        this.columnVersion.incrementAndGet();
        this.regionIo.removeOccupancy(ChunkPos.pack(chunkX >> 5, chunkZ >> 5));
        LodVoxelCache.getInstance().invalidate(chunkX, chunkZ);
    }

    ChunkColumns lookup(int blockX, int blockZ) {
        if (this.regionDir == null) {
            return null;
        }
        long key = ChunkPos.pack(blockX >> 4, blockZ >> 4);
        ChunkColumns data = this.columns.get(key);
        if (data == null) {
            if (!isKnownMissing(key)) {
                request(key);
            }
            return null;
        }
        return data.heights().length == 0 ? null : data;
    }

    private boolean isKnownMissing(long key) {
        Long stamp = this.missing.get(key);
        if (stamp == null) {
            return false;
        }
        if (System.nanoTime() - stamp >= MISSING_TTL_NS) {
            this.missing.remove(key);
            return false;
        }
        return true;
    }

    private void request(long key) {
        if (!this.pending.add(key)) {
            return;
        }
        if (!this.queue.offer(key)) {
            this.pending.remove(key);
            return;
        }
        scheduleDrain();
    }

    private void scheduleDrain() {
        while (!this.queue.isEmpty()) {
            int active = this.draining.get();
            if (active >= WORKERS) {
                return;
            }
            if (!this.draining.compareAndSet(active, active + 1)) {
                continue;
            }
            this.worker.execute(this::drain);
            return;
        }
    }

    private void drain() {
        try {
            Path dir = this.regionDir;
            ResourceKey<Level> dimension = this.dimension;
            int minY = this.minY;
            int bits = this.bits;
            Long key;
            while (dir != null && dimension != null && (key = this.queue.poll()) != null) {
                ChunkColumns decoded;
                try {
                    decoded = readChunk(key, dir, minY, bits);
                } finally {
                    this.pending.remove(key);
                }
                if (decoded == null || !dir.equals(this.regionDir) || !dimension.equals(this.dimension)) {
                    continue;
                }
                if (decoded == LodChunkDecoder.MISSING) {
                    this.missing.put(key, System.nanoTime());
                } else {
                    this.columns.put(key, decoded);
                    this.missing.remove(key);
                }
                this.columnVersion.incrementAndGet();
            }
        } catch (Throwable ignored) {
            // 后台线程不允许抛出，否则后续请求全部失效
        } finally {
            this.draining.decrementAndGet();
        }
        scheduleDrain();
    }

    private ChunkColumns readChunk(long key, Path dir, int minY, int bits) {
        int chunkX = ChunkPos.getX(key);
        int chunkZ = ChunkPos.getZ(key);
        Path regionFile = LodRegionIo.regionFile(dir, chunkX, chunkZ);
        long[] stat = this.regionIo.regionStat(regionFile, ChunkPos.pack(chunkX >> 5, chunkZ >> 5));
        LodSectionStore columnsStore = this.storeManager.columnStore();
        if (columnsStore != null && stat != null) {
            byte[] payload = columnsStore.read(key, stat[0], stat[1]);
            ChunkColumns cached = LodChunkCodec.decodeColumns(payload);
            if (cached != null) {
                this.storeManager.recordColumnHit();
                return cached;
            }
            this.storeManager.recordColumnMiss();
        }
        CompoundTag tag = this.regionIo.readTag(key, dir);
        if (tag == null) {
            return null;
        }
        if (tag == LodRegionIo.MISSING_TAG) {
            return LodChunkDecoder.MISSING;
        }
        try {
            Optional<long[]> rawHeights = LodChunkDecoder.surfaceHeightmap(tag);
            ChunkColumns decoded;
            if (rawHeights.isEmpty()) {
                decoded = LodChunkDecoder.columnsFromVoxel(
                    LodChunkDecoder.voxelFromTag(tag, minY, this.height));
            } else {
                short[] heights = LodChunkDecoder.unpack(rawHeights.get(), minY, bits);
                if (heights == LodChunkDecoder.MISSING.heights()) {
                    decoded = LodChunkDecoder.columnsFromVoxel(
                        LodChunkDecoder.voxelFromTag(tag, minY, this.height));
                } else {
                    decoded = new ChunkColumns(heights,
                        LodChunkDecoder.decodeColumns(tag.getListOrEmpty("sections"), heights));
                }
            }
            if (columnsStore != null && stat != null) {
                byte[] payload = LodChunkCodec.encodeColumns(decoded);
                if (payload != null) {
                    columnsStore.write(key, payload, stat[0], stat[1]);
                }
            }
            return decoded;
        } catch (Throwable t) {
            return null;
        }
    }

    VoxelChunk readVoxel(int chunkX, int chunkZ) {
        Path dir = this.regionDir;
        if (dir == null) {
            return null;
        }
        long key = ChunkPos.pack(chunkX, chunkZ);
        VoxelChunk cachedVoxel = this.decodedVoxels.get(key);
        if (cachedVoxel != null) {
            return cachedVoxel;
        }
        Path regionFile = LodRegionIo.regionFile(dir, chunkX, chunkZ);
        long[] stat = this.regionIo.regionStat(regionFile, ChunkPos.pack(chunkX >> 5, chunkZ >> 5));
        LodSectionStore cache = this.storeManager.voxelStore();
        if (cache != null && stat != null) {
            byte[] payload = cache.read(key, stat[0], stat[1]);
            if (payload != null) {
                VoxelChunk cached = LodChunkCodec.decode(payload);
                if (cached != null) {
                    this.storeManager.recordVoxelHit();
                    this.decodedVoxels.put(key, cached);
                    return cached;
                }
            }
            this.storeManager.recordVoxelMiss();
        }
        CompoundTag tag = this.regionIo.readTag(key, dir);
        if (tag == null || tag == LodRegionIo.MISSING_TAG) {
            return null;
        }
        try {
            VoxelChunk chunk = LodChunkDecoder.voxelFromTag(tag, this.minY, this.height);
            if (cache != null && stat != null) {
                byte[] payload = LodChunkCodec.encode(chunk);
                if (payload != null) {
                    cache.write(key, payload, stat[0], stat[1]);
                }
            }
            this.decodedVoxels.put(key, chunk);
            return chunk;
        } catch (Throwable t) {
            return null;
        }
    }

    VoxelRegion readVoxelRegion(int superChunkX, int superChunkZ, int size) {
        VoxelChunk[] chunks = new VoxelChunk[size * size];
        int baseChunkX = superChunkX * size;
        int baseChunkZ = superChunkZ * size;
        int topY = this.minY;
        for (int z = 0; z < size; z++) {
            for (int x = 0; x < size; x++) {
                VoxelChunk chunk = readVoxel(baseChunkX + x, baseChunkZ + z);
                if (chunk == null) {
                    return null;
                }
                chunks[z * size + x] = chunk;
                topY = Math.max(topY, chunk.topY());
            }
        }
        return new VoxelRegion(this.minY, this.height, topY, size, chunks);
    }
}
