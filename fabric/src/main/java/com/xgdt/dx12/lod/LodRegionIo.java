package com.xgdt.dx12.lod;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.BitSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

/**
 * {@link LodRegionCache} 的 region 文件（.mca）读取、stat 缓存与占用位图管理。
 */
final class LodRegionIo {

    /** 区块确定没有 NBT 数据（region/区块不存在）。用独立实例区分「临时失败」。 */
    static final CompoundTag MISSING_TAG = new CompoundTag();

    /** region 文件 (size, mtime) 的短期缓存，避免每个区块都 stat 一次。 */
    private static final long REGION_STAT_TTL_NS = 1_000_000_000L;
    private static final int MAX_OCCUPANCY_REGIONS = 8192;
    private static final BitSet EMPTY_REGION = new BitSet(0);
    private static final Semaphore DISK_NBT_PERMITS =
        new Semaphore(Math.max(1, Integer.getInteger("dx12.lodDiskPermits", 3)));

    private final Map<Long, long[]> regionStats = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, BitSet> regionOccupancy = new ConcurrentHashMap<>();

    void clear() {
        this.regionStats.clear();
        this.regionOccupancy.clear();
    }

    void removeOccupancy(long regionKey) {
        this.regionOccupancy.remove(regionKey);
    }

    static Path regionFile(Path dir, int chunkX, int chunkZ) {
        return dir.resolve("r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".mca");
    }

    long[] regionStat(Path file, long regionKey) {
        long now = System.nanoTime();
        long[] cached = this.regionStats.get(regionKey);
        if (cached != null && now - cached[2] < REGION_STAT_TTL_NS) {
            return cached;
        }
        try {
            long[] value = {Files.size(file), Files.getLastModifiedTime(file).toMillis(), now};
            this.regionStats.put(regionKey, value);
            return value;
        } catch (IOException e) {
            return null;
        }
    }

    private void putRegionOccupancy(long regionKey, BitSet occupancy) {
        if (this.regionOccupancy.size() >= MAX_OCCUPANCY_REGIONS) {
            this.regionOccupancy.clear();
        }
        this.regionOccupancy.put(regionKey, occupancy);
    }

    /** 读一个区块的 NBT；{@link #MISSING_TAG} 表示确定没有数据，{@code null} 表示临时失败。 */
    CompoundTag readTag(long key, Path dir) {
        int chunkX = ChunkPos.getX(key);
        int chunkZ = ChunkPos.getZ(key);
        long regionKey = ChunkPos.pack(chunkX >> 5, chunkZ >> 5);
        int index = (chunkX & 31) + (chunkZ & 31) * 32;
        BitSet cachedOccupancy = this.regionOccupancy.get(regionKey);
        if (cachedOccupancy != null && !cachedOccupancy.get(index)) {
            return MISSING_TAG;
        }
        Path file = regionFile(dir, chunkX, chunkZ);
        boolean acquired = false;
        try {
            DISK_NBT_PERMITS.acquire();
            acquired = true;
            cachedOccupancy = this.regionOccupancy.get(regionKey);
            if (cachedOccupancy != null && !cachedOccupancy.get(index)) {
                return MISSING_TAG;
            }
            if (!Files.isRegularFile(file)) {
                putRegionOccupancy(regionKey, EMPTY_REGION);
                return MISSING_TAG;
            }
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                int offset;
                if (cachedOccupancy == null) {
                    ByteBuffer header = ByteBuffer.allocate(4096);
                    int totalRead = 0;
                    while (totalRead < 4096) {
                        int n = channel.read(header, totalRead);
                        if (n <= 0) {
                            break;
                        }
                        totalRead += n;
                    }
                    if (totalRead < 4096) {
                        return MISSING_TAG;
                    }
                    header.flip();
                    BitSet occupancy = SelectiveChunkNbtReader.parseRegionHeaderOccupancy(header);
                    putRegionOccupancy(regionKey, occupancy);
                    if (!occupancy.get(index)) {
                        return MISSING_TAG;
                    }
                    offset = header.getInt(index * 4);
                } else {
                    ByteBuffer offsetBytes = ByteBuffer.allocate(4);
                    if (channel.read(offsetBytes, (long) index * 4L) != 4) {
                        return MISSING_TAG;
                    }
                    offset = offsetBytes.flip().getInt();
                }
                int sectorNumber = offset >> 8 & 0xFFFFFF;
                int numSectors = offset & 0xFF;
                if (sectorNumber < 2 || numSectors == 0) {
                    return MISSING_TAG;
                }
                ByteBuffer data = ByteBuffer.allocate(numSectors * 4096);
                if (channel.read(data, (long) sectorNumber * 4096L) <= 0) {
                    return MISSING_TAG;
                }
                data.flip();
                if (data.remaining() < 5) {
                    return MISSING_TAG;
                }
                int length = data.getInt();
                byte versionId = data.get();
                int streamLength = length - 1;
                if (streamLength < 0) {
                    return MISSING_TAG;
                }
                boolean external = (versionId & 0x80) != 0;
                RegionFileVersion compression =
                    RegionFileVersion.fromId(external ? versionId & 0x7F : versionId);
                if (compression == null || compression == RegionFileVersion.VERSION_CUSTOM) {
                    return MISSING_TAG;
                }
                InputStream raw;
                if (external) {
                    Path externalFile = dir.resolve("c." + chunkX + "." + chunkZ + ".mcc");
                    if (!Files.isRegularFile(externalFile)) {
                        return MISSING_TAG;
                    }
                    raw = Files.newInputStream(externalFile);
                } else {
                    if (streamLength > data.remaining()) {
                        return MISSING_TAG;
                    }
                    byte[] payload = new byte[streamLength];
                    data.get(payload);
                    raw = new ByteArrayInputStream(payload);
                }
                try (DataInputStream in = new DataInputStream(compression.wrap(raw))) {
                    CompoundTag tag = SelectiveChunkNbtReader.readChunkSubset(in);
                    return tag == null ? MISSING_TAG : tag;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (acquired) {
                DISK_NBT_PERMITS.release();
            }
        }
    }
}
