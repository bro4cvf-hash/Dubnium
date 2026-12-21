package com.xgdt.dx12.lod;

import com.xgdt.dx12.lod.LodSectionStoreIo.Entry;
import com.xgdt.dx12.lod.LodSectionStoreIo.Shard;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.zip.CRC32;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Voxy 风格的 LOD 数据 KV 存储：分片 append-only 文件 + 内存偏移索引 + Deflate 压缩。
 *
 * <p>Voxy 用 LMDB/RocksDB 存 32³ section（调色板 + 16 位下标），这里不引原生依赖，
 * 用同样思路做一个纯 Java 的简化版：
 * <ul>
 *   <li>按 key 的 64 位混合哈希分到 {@link #SHARDS} 个文件，避免单文件无限增长；</li>
 *   <li>每条记录 = 固定头 + 压缩后的 {@link LodChunkCodec} 负载；</li>
 *   <li>启动时顺序扫一遍文件重建「key → 偏移」索引，崩溃留下的半截记录会被截掉；</li>
 *   <li>同一个 key 再次写入时追加新记录、索引指向新偏移，旧记录变成死字节；</li>
 *   <li>死字节超过文件一半时自动压实（只保留活记录，原子替换）。</li>
 * </ul>
 *
 * <p>这是一个<b>派生缓存</b>：真正的真源仍是存档里的 region 文件。记录里带
 * {@code regionSize/regionMtime}，读取时签名不符就当作 miss，让调用方重新解析 NBT。
 * 这样既能在远景区块上跳过昂贵的 NBT 解析，又不会把玩家改过的地形永久写死。
 *
 * <p>线程安全：读走读锁、写/压实走写锁；{@link FileChannel} 的位置读写本身也是线程安全的。
 */
public final class LodSectionStore implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("Dx12LodStore");

    /** 分片数，必须是 2 的幂。 */
    private static final int SHARDS = 16;
    /** 文件超过这个大小、且死字节过半时才压实。 */
    private static final long COMPACT_MIN_BYTES = 8L * 1024 * 1024;
    /** 整个缓存的软上限；超过后只读不写，避免把玩家磁盘塞满。 */
    private static final long MAX_STORE_BYTES = 8L * 1024 * 1024 * 1024L;

    private final Path directory;
    private final Shard[] shards = new Shard[SHARDS];
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    private long totalBytes;
    private boolean warnedFull;

    private LodSectionStore(Path directory) {
        this.directory = directory;
    }

    /** 打开（或创建）一个存储目录。目录打不开时抛 {@link IOException}。 */
    public static LodSectionStore open(Path directory) throws IOException {
        Files.createDirectories(directory);
        LodSectionStore store = new LodSectionStore(directory);
        try {
            store.load();
        } catch (IOException e) {
            store.closeQuietly();
            throw e;
        }
        return store;
    }

    private void load() throws IOException {
        for (int i = 0; i < SHARDS; i++) {
            Path path = this.directory.resolve("sections-" + i + ".bin");
            Shard shard = new Shard(path);
            shard.channel = FileChannel.open(path,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            shard.fileSize = shard.channel.size();
            LodSectionStoreIo.scan(shard, LOGGER);
            this.shards[i] = shard;
            this.totalBytes += shard.fileSize;
        }
    }

    /**
     * 读一条记录；不存在、region 大小变了或损坏时返回 {@code null}。
     *
     * <p><b>不再用 region 的 size/mtime 判 miss。</b>26.2 自动存档会刷新 mtime、
     * 追加新区块时还会改变 region 文件大小；按它们失效会让整个 region 的列/体素
     * 缓存作废，日志里出现过「列[命中=4 未命中=99743]、体素[未命中=126983]」，
     * 十万级 NBT 解析把帧数和加载都拖死。
     *
     * <p>原地改方块的正确失效由区块保存时的定点失效负责：保存钩子调用
     * {@link #remove(long)} 删掉那一个区块的记录，其它区块继续命中。
     */
    public byte[] read(long key, long regionSize, long regionMtime) {
        Shard shard = shardFor(key);
        this.lock.readLock().lock();
        try {
            if (shard.channel == null) {
                return null;
            }
            Entry entry = shard.index.get(key);
            if (entry == null) {
                return null;
            }
            ByteBuffer compressed = ByteBuffer.allocate(entry.compressedLength);
            if (LodSectionStoreIo.readFully(shard.channel, compressed,
                entry.offset + LodSectionStoreIo.HEADER) != entry.compressedLength) {
                return null;
            }
            byte[] bytes = compressed.array();
            CRC32 crc = new CRC32();
            crc.update(bytes);
            if ((int) crc.getValue() != entry.crc) {
                return null;
            }
            return LodSectionStoreIo.decompress(bytes, entry.rawLength);
        } catch (IOException e) {
            LOGGER.warn("[lod] Section store read failed: {}", e.toString());
            return null;
        } finally {
            this.lock.readLock().unlock();
        }
    }

    /** 定点删掉一个区块的记录（区块保存时由保存钩子调用）。 */
    public void remove(long key) {
        Shard shard = shardFor(key);
        this.lock.writeLock().lock();
        try {
            Entry previous = shard.index.remove(key);
            if (previous != null) {
                shard.deadBytes += previous.length;
            }
        } finally {
            this.lock.writeLock().unlock();
        }
    }

    /** 追加写一条记录；IO 失败时静默降级（缓存不是真源）。 */
    public void write(long key, byte[] payload, long regionSize, long regionMtime) {
        if (payload == null || payload.length == 0) {
            return;
        }
        byte[] compressed = LodSectionStoreIo.compress(payload);
        if (compressed.length == 0 || compressed.length > LodSectionStoreIo.MAX_RECORD) {
            return;
        }
        CRC32 crc = new CRC32();
        crc.update(compressed);
        int crcValue = (int) crc.getValue();
        ByteBuffer header = LodSectionStoreIo.buildHeader(
            key, regionSize, regionMtime, payload.length, compressed.length, crcValue);

        Shard shard = shardFor(key);
        this.lock.writeLock().lock();
        try {
            if (shard.channel == null) {
                return;
            }
            if (this.totalBytes > MAX_STORE_BYTES) {
                if (!this.warnedFull) {
                    this.warnedFull = true;
                    LOGGER.warn("[lod] Section store reached soft limit ({} MB); writes disabled",
                        MAX_STORE_BYTES / (1024 * 1024));
                }
                return;
            }
            long offset = shard.fileSize;
            LodSectionStoreIo.writeFully(shard.channel, header, offset);
            LodSectionStoreIo.writeFully(shard.channel, ByteBuffer.wrap(compressed),
                offset + LodSectionStoreIo.HEADER);
            int length = LodSectionStoreIo.HEADER + compressed.length;
            Entry previous = shard.index.put(key, new Entry(
                offset, length, payload.length, compressed.length, crcValue,
                regionSize, regionMtime));
            shard.fileSize += length;
            this.totalBytes += length;
            if (previous != null) {
                shard.deadBytes += previous.length;
            }
            if (shard.fileSize > COMPACT_MIN_BYTES && shard.deadBytes > shard.fileSize / 2) {
                this.totalBytes -= LodSectionStoreIo.compact(shard, LOGGER);
            }
        } catch (IOException e) {
            LOGGER.warn("[lod] Section store write failed: {}", e.toString());
        } finally {
            this.lock.writeLock().unlock();
        }
    }

    /** 把所有分片压实一次（测试/退出前可选调用）。 */
    void compactAll() {
        this.lock.writeLock().lock();
        try {
            for (Shard shard : this.shards) {
                if (shard != null && shard.channel != null && shard.deadBytes > 0) {
                    this.totalBytes -= LodSectionStoreIo.compact(shard, LOGGER);
                }
            }
        } catch (IOException e) {
            LOGGER.warn("[lod] Section store compaction failed: {}", e.toString());
        } finally {
            this.lock.writeLock().unlock();
        }
    }

    /** 已索引的记录数。 */
    public int entryCount() {
        this.lock.readLock().lock();
        try {
            int count = 0;
            for (Shard shard : this.shards) {
                if (shard != null) {
                    count += shard.index.size();
                }
            }
            return count;
        } finally {
            this.lock.readLock().unlock();
        }
    }

    /** 当前磁盘占用（含未压实的死字节）。 */
    public long sizeBytes() {
        this.lock.readLock().lock();
        try {
            return this.totalBytes;
        } finally {
            this.lock.readLock().unlock();
        }
    }

    /** 把页缓存刷到磁盘。 */
    public void flush() {
        this.lock.readLock().lock();
        try {
            for (Shard shard : this.shards) {
                if (shard != null && shard.channel != null) {
                    shard.channel.force(false);
                }
            }
        } catch (IOException e) {
            LOGGER.warn("[lod] Section store flush failed: {}", e.toString());
        } finally {
            this.lock.readLock().unlock();
        }
    }

    @Override
    public void close() {
        this.lock.writeLock().lock();
        try {
            for (Shard shard : this.shards) {
                if (shard != null && shard.channel != null) {
                    try {
                        shard.channel.force(false);
                    } catch (IOException ignored) {
                    }
                    try {
                        shard.channel.close();
                    } catch (IOException ignored) {
                    }
                    shard.channel = null;
                }
            }
        } finally {
            this.lock.writeLock().unlock();
        }
    }

    private void closeQuietly() {
        try {
            close();
        } catch (Throwable ignored) {
        }
    }

    private Shard shardFor(long key) {
        return this.shards[(int) (LodSectionStoreIo.mix64(key) & (SHARDS - 1))];
    }
}
