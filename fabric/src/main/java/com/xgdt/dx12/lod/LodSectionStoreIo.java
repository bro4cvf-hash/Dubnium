package com.xgdt.dx12.lod;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.slf4j.Logger;

/**
 * {@link LodSectionStore} 的分片文件 IO、索引扫描、压实与 Deflate 编解码辅助类。
 */
final class LodSectionStoreIo {

    /** 'LODS'。 */
    static final int MAGIC = 0x4C4F4453;
    static final int VERSION = 1;
    /** 固定头：magic(4) + version(2) + flags(2) + key(8) + regionSize(8) + regionMtime(8) + rawLen(4) + compLen(4) + crc(4)。 */
    static final int HEADER = 44;
    /** 单条记录压缩后长度的合理上限，防止损坏的头把扫描带飞。 */
    static final int MAX_RECORD = 64 * 1024 * 1024;

    private static final ThreadLocal<Deflater> DEFLATER =
        ThreadLocal.withInitial(() -> new Deflater(Deflater.DEFAULT_COMPRESSION, false));
    private static final ThreadLocal<Inflater> INFLATER =
        ThreadLocal.withInitial(Inflater::new);

    private LodSectionStoreIo() {
    }

    /** 一条索引项。{@code offset} 在压实时会变，所以是可变类而不是 record。 */
    static final class Entry {
        long offset;
        final int length;
        final int rawLength;
        final int compressedLength;
        final int crc;
        final long regionSize;
        final long regionMtime;

        Entry(long offset, int length, int rawLength, int compressedLength, int crc,
              long regionSize, long regionMtime) {
            this.offset = offset;
            this.length = length;
            this.rawLength = rawLength;
            this.compressedLength = compressedLength;
            this.crc = crc;
            this.regionSize = regionSize;
            this.regionMtime = regionMtime;
        }
    }

    /** 一个分片：一个文件 + 内存索引 + 死字节统计。 */
    static final class Shard {
        final Path path;
        FileChannel channel;
        long fileSize;
        long deadBytes;
        final Map<Long, Entry> index = new HashMap<>();

        Shard(Path path) {
            this.path = path;
        }
    }

    static ByteBuffer buildHeader(long key, long regionSize, long regionMtime,
                                  int rawLength, int compressedLength, int crcValue) {
        ByteBuffer header = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(MAGIC);
        header.putShort((short) VERSION);
        header.putShort((short) 0);
        header.putLong(key);
        header.putLong(regionSize);
        header.putLong(regionMtime);
        header.putInt(rawLength);
        header.putInt(compressedLength);
        header.putInt(crcValue);
        header.flip();
        return header;
    }

    /**
     * 顺序扫描一个分片，重建索引。遇到损坏/半截的尾部就截断，保证下次追加从干净位置开始。
     */
    static void scan(Shard shard, Logger logger) throws IOException {
        long position = 0;
        long size = shard.fileSize;
        ByteBuffer header = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN);
        while (position + HEADER <= size) {
            header.clear();
            if (readFully(shard.channel, header, position) != HEADER) {
                break;
            }
            header.flip();
            int magic = header.getInt();
            int version = header.getShort() & 0xFFFF;
            header.getShort(); // flags
            long key = header.getLong();
            long regionSize = header.getLong();
            long regionMtime = header.getLong();
            int rawLength = header.getInt();
            int compressedLength = header.getInt();
            int crc = header.getInt();
            if (magic != MAGIC || version != VERSION
                || compressedLength < 0 || compressedLength > MAX_RECORD
                || rawLength <= 0 || rawLength > MAX_RECORD) {
                break;
            }
            long end = position + HEADER + compressedLength;
            if (end > size) {
                break;
            }
            Entry previous = shard.index.put(key, new Entry(
                position, HEADER + compressedLength, rawLength, compressedLength, crc,
                regionSize, regionMtime));
            if (previous != null) {
                shard.deadBytes += previous.length;
            }
            position = end;
        }
        if (position < size) {
            // 崩溃时可能留下半截记录；截掉它，避免后续追加落在坏数据后面。
            logger.warn("[lod] Truncating corrupt tail in {}: {} -> {} bytes",
                shard.path.getFileName(), size, position);
            shard.channel.truncate(position);
            shard.fileSize = position;
        }
    }

    /**
     * 把 {@code shard} 里的活记录重写到临时文件，然后原子替换。调用方必须持有写锁。
     *
     * @return 压实释放的字节数（{@code oldSize - newSize}）
     */
    static long compact(Shard shard, Logger logger) throws IOException {
        long oldSize = shard.fileSize;
        Path temp = shard.path.resolveSibling(shard.path.getFileName() + ".tmp");
        long newSize;
        try {
            try (FileChannel out = FileChannel.open(temp,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                long position = 0;
                for (Entry entry : shard.index.values()) {
                    ByteBuffer record = ByteBuffer.allocate(entry.length);
                    if (readFully(shard.channel, record, entry.offset) != entry.length) {
                        throw new IOException("short read while compacting " + shard.path.getFileName());
                    }
                    record.flip();
                    writeFully(out, record, position);
                    entry.offset = position;
                    position += entry.length;
                }
                out.force(false);
                newSize = position;
            }
            shard.channel.close();
            try {
                Files.move(temp, shard.path,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(temp, shard.path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failure) {
            // 失败时 index 里的 offset 可能已经改成临时文件的布局，必须按旧文件重建，
            // 否则后续读写会落到错误位置。
            if (!shard.channel.isOpen()) {
                shard.channel = FileChannel.open(shard.path,
                    StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            }
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
            try {
                shard.index.clear();
                shard.deadBytes = 0;
                shard.fileSize = shard.channel.size();
                scan(shard, logger);
            } catch (IOException rescanFailed) {
                failure.addSuppressed(rescanFailed);
            }
            throw failure;
        }
        shard.channel = FileChannel.open(shard.path,
            StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        shard.fileSize = Files.size(shard.path);
        shard.deadBytes = 0;
        logger.info("[lod] Compacted {}: {} -> {} bytes", shard.path.getFileName(), oldSize, newSize);
        return oldSize - newSize;
    }

    static long mix64(long value) {
        long z = value;
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return z ^ (z >>> 33);
    }

    static int readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        int total = 0;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, position + total);
            if (read <= 0) {
                break;
            }
            total += read;
        }
        return total;
    }

    static void writeFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        long offset = position;
        while (buffer.hasRemaining()) {
            int written = channel.write(buffer, offset);
            if (written <= 0) {
                throw new IOException("short write");
            }
            offset += written;
        }
    }

    static byte[] compress(byte[] raw) {
        Deflater deflater = DEFLATER.get();
        deflater.reset();
        deflater.setInput(raw);
        deflater.finish();
        byte[] out = new byte[Math.max(64, raw.length / 4)];
        int length = 0;
        while (!deflater.finished()) {
            if (length == out.length) {
                out = Arrays.copyOf(out, out.length * 2);
            }
            length += deflater.deflate(out, length, out.length - length);
        }
        return length == out.length ? out : Arrays.copyOf(out, length);
    }

    static byte[] decompress(byte[] compressed, int rawLength) {
        if (rawLength <= 0 || rawLength > MAX_RECORD) {
            return null;
        }
        Inflater inflater = INFLATER.get();
        inflater.reset();
        inflater.setInput(compressed);
        byte[] out = new byte[rawLength];
        int length = 0;
        try {
            while (length < rawLength && !inflater.finished()) {
                int produced = inflater.inflate(out, length, rawLength - length);
                if (produced == 0) {
                    // 没有产出就说明数据不完整（或需要字典）；继续循环只会空转
                    break;
                }
                length += produced;
            }
        } catch (java.util.zip.DataFormatException e) {
            return null;
        }
        return length == rawLength ? out : null;
    }
}
