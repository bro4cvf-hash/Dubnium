package com.xgdt.dx12.lod;

import java.io.DataInput;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.BitSet;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.TagType;

/**
 * 流式选择性区块 NBT 读取器。
 *
 * <p>仅保留 {@link LodRegionCache} 需要的最小子集：
 * <ul>
 *   <li>根级 {@code Heightmaps} 中的 {@code MOTION_BLOCKING_NO_LEAVES}、{@code OCEAN_FLOOR}、
 *       {@code WORLD_SURFACE}</li>
 *   <li>根级 {@code sections} 列表内每个 section 的 {@code Y} 与 {@code block_states}
 *       （{@code palette[*].Name}、{@code palette[*].Properties}、{@code data}）</li>
 * </ul>
 * 其余大块（{@code entities}、{@code block_entities}、{@code structures}、{@code block_ticks}、
 * {@code fluid_ticks}、{@code post_processing}、{@code BlockLight}、{@code SkyLight}、{@code biomes}、
 * {@code CarvingMasks} 等）在流式解析阶段直接跳过，避免分配无用的 NBT 对象。
 */
public final class SelectiveChunkNbtReader {
    private static final int REGION_CHUNK_COUNT = 1024;
    private static final int REGION_HEADER_BYTES = REGION_CHUNK_COUNT * 4;

    private static final String KEY_HEIGHTMAPS = "Heightmaps";
    private static final String KEY_HM_MOTION_BLOCKING_NO_LEAVES = "MOTION_BLOCKING_NO_LEAVES";
    private static final String KEY_HM_OCEAN_FLOOR = "OCEAN_FLOOR";
    private static final String KEY_HM_WORLD_SURFACE = "WORLD_SURFACE";
    private static final String KEY_SECTIONS = "sections";
    private static final String KEY_Y = "Y";
    private static final String KEY_BLOCK_STATES = "block_states";
    private static final String KEY_PALETTE = "palette";
    private static final String KEY_DATA = "data";
    private static final String KEY_NAME = "Name";
    private static final String KEY_PROPERTIES = "Properties";

    private SelectiveChunkNbtReader() {
    }

    /**
     * 解析 region 文件前 4096 字节位置表，返回 1024 位占位 {@link BitSet}。
     * 下标为 {@code (chunkX & 31) + (chunkZ & 31) * 32}；仅当 {@code sector >= 2 && count > 0}
     * 时置位。不修改传入 {@link ByteBuffer} 的 {@code position}/{@code limit}。
     */
    public static BitSet parseRegionHeaderOccupancy(ByteBuffer header4096) {
        BitSet occupancy = new BitSet(REGION_CHUNK_COUNT);
        if (header4096 == null || header4096.remaining() < REGION_HEADER_BYTES) {
            return occupancy;
        }
        int base = header4096.position();
        for (int i = 0; i < REGION_CHUNK_COUNT; i++) {
            int offset = header4096.getInt(base + i * 4);
            int sectorNumber = (offset >> 8) & 0xFFFFFF;
            int numSectors = offset & 0xFF;
            if (sectorNumber >= 2 && numSectors > 0) {
                occupancy.set(i);
            }
        }
        return occupancy;
    }

    /**
     * 从解压后的区块 NBT 流中按白名单选择性读取 {@link CompoundTag} 子集。
     * 若根标签不是复合标签或流结束前未产出结果，则返回 {@code null}。
     */
    public static CompoundTag readChunkSubset(DataInput in) throws IOException {
        ChunkSubsetVisitor visitor = new ChunkSubsetVisitor();
        NbtIo.parse(in, visitor, NbtAccounter.unlimitedHeap());
        return visitor.result;
    }

    private enum FrameKind {
        ROOT,
        HEIGHTMAPS,
        SECTIONS_LIST,
        SECTION,
        BLOCK_STATES,
        PALETTE_LIST,
        PALETTE_ENTRY,
        PROPERTIES
    }

    private static final class ChunkSubsetVisitor implements StreamTagVisitor {
        private final FrameKind[] stackKinds = new FrameKind[8];
        private final Object[] stackTags = new Object[8];
        private int depth = -1;
        private String pendingKey;
        private FrameKind pendingListKind;
        private CompoundTag result;

        private void push(FrameKind kind, Object tag) {
            int next = this.depth + 1;
            this.stackKinds[next] = kind;
            this.stackTags[next] = tag;
            this.depth = next;
        }

        private CompoundTag currentCompound() {
            return (CompoundTag) this.stackTags[this.depth];
        }

        private ListTag currentList() {
            return (ListTag) this.stackTags[this.depth];
        }

        @Override
        public ValueResult visitRootEntry(TagType<?> type) {
            if (type != CompoundTag.TYPE) {
                return ValueResult.HALT;
            }
            push(FrameKind.ROOT, new CompoundTag());
            return ValueResult.CONTINUE;
        }

        @Override
        public EntryResult visitEntry(TagType<?> type) {
            if (this.depth < 0) {
                return EntryResult.SKIP;
            }
            return switch (this.stackKinds[this.depth]) {
                case ROOT -> (type == CompoundTag.TYPE || type == ListTag.TYPE)
                    ? EntryResult.ENTER : EntryResult.SKIP;
                case HEIGHTMAPS -> (type == LongArrayTag.TYPE)
                    ? EntryResult.ENTER : EntryResult.SKIP;
                case SECTION -> (type == ByteTag.TYPE || type == CompoundTag.TYPE)
                    ? EntryResult.ENTER : EntryResult.SKIP;
                case BLOCK_STATES -> (type == ListTag.TYPE || type == LongArrayTag.TYPE)
                    ? EntryResult.ENTER : EntryResult.SKIP;
                case PALETTE_ENTRY -> (type == StringTag.TYPE || type == CompoundTag.TYPE)
                    ? EntryResult.ENTER : EntryResult.SKIP;
                case PROPERTIES -> (type == StringTag.TYPE)
                    ? EntryResult.ENTER : EntryResult.SKIP;
                default -> EntryResult.SKIP;
            };
        }

        @Override
        public EntryResult visitEntry(TagType<?> type, String key) {
            if (this.depth < 0) {
                return EntryResult.SKIP;
            }
            switch (this.stackKinds[this.depth]) {
                case ROOT -> {
                    if (type == CompoundTag.TYPE && KEY_HEIGHTMAPS.equals(key)) {
                        CompoundTag child = new CompoundTag();
                        currentCompound().put(key, child);
                        push(FrameKind.HEIGHTMAPS, child);
                        return EntryResult.ENTER;
                    }
                    if (type == ListTag.TYPE && KEY_SECTIONS.equals(key)) {
                        this.pendingKey = key;
                        this.pendingListKind = FrameKind.SECTIONS_LIST;
                        return EntryResult.ENTER;
                    }
                    return EntryResult.SKIP;
                }
                case HEIGHTMAPS -> {
                    if (type == LongArrayTag.TYPE && (KEY_HM_MOTION_BLOCKING_NO_LEAVES.equals(key)
                        || KEY_HM_OCEAN_FLOOR.equals(key)
                        || KEY_HM_WORLD_SURFACE.equals(key))) {
                        this.pendingKey = key;
                        return EntryResult.ENTER;
                    }
                    return EntryResult.SKIP;
                }
                case SECTION -> {
                    if (type == ByteTag.TYPE && KEY_Y.equals(key)) {
                        this.pendingKey = key;
                        return EntryResult.ENTER;
                    }
                    if (type == CompoundTag.TYPE && KEY_BLOCK_STATES.equals(key)) {
                        CompoundTag child = new CompoundTag();
                        currentCompound().put(key, child);
                        push(FrameKind.BLOCK_STATES, child);
                        return EntryResult.ENTER;
                    }
                    return EntryResult.SKIP;
                }
                case BLOCK_STATES -> {
                    if (type == ListTag.TYPE && KEY_PALETTE.equals(key)) {
                        this.pendingKey = key;
                        this.pendingListKind = FrameKind.PALETTE_LIST;
                        return EntryResult.ENTER;
                    }
                    if (type == LongArrayTag.TYPE && KEY_DATA.equals(key)) {
                        this.pendingKey = key;
                        return EntryResult.ENTER;
                    }
                    return EntryResult.SKIP;
                }
                case PALETTE_ENTRY -> {
                    if (type == StringTag.TYPE && KEY_NAME.equals(key)) {
                        this.pendingKey = key;
                        return EntryResult.ENTER;
                    }
                    if (type == CompoundTag.TYPE && KEY_PROPERTIES.equals(key)) {
                        CompoundTag child = new CompoundTag();
                        currentCompound().put(key, child);
                        push(FrameKind.PROPERTIES, child);
                        return EntryResult.ENTER;
                    }
                    return EntryResult.SKIP;
                }
                case PROPERTIES -> {
                    if (type == StringTag.TYPE) {
                        this.pendingKey = key;
                        return EntryResult.ENTER;
                    }
                    return EntryResult.SKIP;
                }
                default -> {
                    return EntryResult.SKIP;
                }
            }
        }

        @Override
        public ValueResult visitList(TagType<?> elementType, int size) {
            FrameKind listKind = this.pendingListKind;
            String key = this.pendingKey;
            this.pendingListKind = null;
            this.pendingKey = null;
            if (listKind == null || key == null) {
                return ValueResult.BREAK;
            }
            ListTag list = new ListTag();
            currentCompound().put(key, list);
            push(listKind, list);
            return ValueResult.CONTINUE;
        }

        @Override
        public EntryResult visitElement(TagType<?> elementType, int index) {
            if (this.depth < 0 || elementType != CompoundTag.TYPE) {
                return EntryResult.SKIP;
            }
            FrameKind kind = this.stackKinds[this.depth];
            if (kind == FrameKind.SECTIONS_LIST) {
                CompoundTag entry = new CompoundTag();
                currentList().add(entry);
                push(FrameKind.SECTION, entry);
                return EntryResult.ENTER;
            }
            if (kind == FrameKind.PALETTE_LIST) {
                CompoundTag entry = new CompoundTag();
                currentList().add(entry);
                push(FrameKind.PALETTE_ENTRY, entry);
                return EntryResult.ENTER;
            }
            return EntryResult.SKIP;
        }

        @Override
        public ValueResult visitContainerEnd() {
            if (this.depth == 0) {
                this.result = (CompoundTag) this.stackTags[0];
            }
            if (this.depth >= 0) {
                this.stackTags[this.depth] = null;
                this.stackKinds[this.depth] = null;
                this.depth--;
            }
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(String value) {
            if (this.depth >= 0 && this.pendingKey != null) {
                currentCompound().putString(this.pendingKey, value);
                this.pendingKey = null;
            }
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(byte value) {
            if (this.depth >= 0 && this.pendingKey != null) {
                currentCompound().putByte(this.pendingKey, value);
                this.pendingKey = null;
            }
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(long[] value) {
            if (this.depth >= 0 && this.pendingKey != null) {
                currentCompound().putLongArray(this.pendingKey, value);
                this.pendingKey = null;
            }
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visitEnd() {
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(short value) {
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(int value) {
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(long value) {
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(float value) {
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(double value) {
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(byte[] value) {
            return ValueResult.CONTINUE;
        }

        @Override
        public ValueResult visit(int[] value) {
            return ValueResult.CONTINUE;
        }
    }
}
