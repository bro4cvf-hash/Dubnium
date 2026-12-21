package com.xgdt.dx12.lod;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 远视距 LOD 的地形数据源：直接读存档的 region 文件，取出每个区块
 * {@link net.minecraft.world.level.levelgen.Heightmap.Types#WORLD_SURFACE} 高度图（16 × 16 列）
 * 以及每一列表层方块的 {@link net.minecraft.world.level.material.MapColor}，供原版视距之外的 LOD 网格使用。
 *
 * <p>客户端 {@code ClientChunkCache} 只缓存 {@code renderDistance + 3} 区块，超出部分
 * 用 {@code getChunk(..., false)} 一律拿到 {@code null}；要做出 Voxy 级别的远景只能读盘。
 * 仅单人游戏可用，多人游戏下静默退化为不可用。
 */
@Environment(EnvType.CLIENT)
public final class LodRegionCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("Dx12LodCache");
    private static final LodRegionCache INSTANCE = new LodRegionCache();

    /** {@link #sample(int, int)} 的「无数据」返回值。 */
    public static final long NO_SAMPLE = (long) Integer.MIN_VALUE << 32;
    /** 地表颜色解析失败时的兜底色（中性灰）。 */
    public static final int FALLBACK_COLOR = 0x8A8A8A;
    /** 地表是水体的标记位（bit 24 起，与 RGB 不冲突）。 */
    public static final int FLAG_WATER = 0x0100_0000;

    /** 水体标记：地表方块是 water / flowing_water。负数是「未采样」哨兵，不能当水体。 */
    public static boolean isWater(int rgb) {
        return rgb >= 0 && (rgb & FLAG_WATER) != 0;
    }

    /** 去掉标记位后的纯 RGB。 */
    public static int stripFlags(int rgb) {
        return rgb & 0xFFFFFF;
    }

    /**
     * 一个区块的地表数据。{@code heights[i]} 是第 i 列最高方块的 y，{@code colors[i]} 是第 i 列地表方块的 RGB。
     */
    public record ChunkColumns(short[] heights, int[] colors) {
    }

    /**
     * 一个区块的完整方块数据（3D 体素 LOD 用）。
     */
    public record VoxelChunk(int minY, int height, int topY,
                             int[] palette, String[] paletteNames, byte[] paletteShapes,
                             short[] blocks)
        implements LodVoxelMesher.VoxelSource {
        /** 区块内坐标（x/z 为 0..15，y 为绝对世界坐标）是否有实心方块。 */
        public boolean solid(int x, int y, int z) {
            int ly = y - this.minY;
            if (ly < 0 || ly >= this.height || x < 0 || x > 15 || z < 0 || z > 15) {
                return false;
            }
            return this.palette[this.blocks[(ly * 16 + z) * 16 + x] & 0xFFFF] != -1;
        }

        /** 区块内坐标的方块颜色（{@code -1} = 空气）。 */
        public int color(int x, int y, int z) {
            int ly = y - this.minY;
            if (ly < 0 || ly >= this.height || x < 0 || x > 15 || z < 0 || z > 15) {
                return -1;
            }
            return this.palette[this.blocks[(ly * 16 + z) * 16 + x] & 0xFFFF];
        }

        /** 取某格方块的注册名（{@code null} = 空气/未解析），供纹理系统查 sprite。 */
        public String blockName(int x, int y, int z) {
            int ly = y - this.minY;
            if (ly < 0 || ly >= this.height || x < 0 || x > 15 || z < 0 || z > 15) {
                return null;
            }
            int idx = this.blocks[(ly * 16 + z) * 16 + x] & 0xFFFF;
            return idx >= this.paletteNames.length ? null : this.paletteNames[idx];
        }

        /** 非整格形状（半砖/楼梯）；整格和未知方块返回 {@link LodVoxelMesher#SHAPE_CUBE}。 */
        public byte shape(int x, int y, int z) {
            int ly = y - this.minY;
            if (ly < 0 || ly >= this.height || x < 0 || x > 15 || z < 0 || z > 15) {
                return LodVoxelMesher.SHAPE_CUBE;
            }
            int idx = this.blocks[(ly * 16 + z) * 16 + x] & 0xFFFF;
            return idx >= this.paletteShapes.length ? LodVoxelMesher.SHAPE_CUBE : this.paletteShapes[idx];
        }
    }

    /**
     * 多区块拼块（远景超级块）：{@code chunks} 按 {@code z * size + x} 排列。
     */
    public record VoxelRegion(int minY, int height, int topY, int size, VoxelChunk[] chunks)
        implements LodVoxelMesher.VoxelSource {
        private VoxelChunk chunk(int x, int z) {
            int cx = x >> 4;
            int cz = z >> 4;
            if (cx < 0 || cx >= this.size || cz < 0 || cz >= this.size) {
                return null;
            }
            return this.chunks[cz * this.size + cx];
        }

        @Override
        public int color(int x, int y, int z) {
            VoxelChunk chunk = chunk(x, z);
            return chunk == null ? -1 : chunk.color(x & 15, y, z & 15);
        }

        @Override
        public String blockName(int x, int y, int z) {
            VoxelChunk chunk = chunk(x, z);
            return chunk == null ? null : chunk.blockName(x & 15, y, z & 15);
        }

        @Override
        public byte shape(int x, int y, int z) {
            VoxelChunk chunk = chunk(x, z);
            return chunk == null ? LodVoxelMesher.SHAPE_CUBE : chunk.shape(x & 15, y, z & 15);
        }
    }

    private final LodSpriteUvCache spriteUv = new LodSpriteUvCache();
    private final LodRegionStoreManager storeManager = new LodRegionStoreManager();
    private final LodRegionReader reader = new LodRegionReader(this.storeManager, new LodRegionIo());

    private final AtomicLong statNoChunk = new AtomicLong();
    private final AtomicLong statNoHeight = new AtomicLong();
    private final AtomicLong statNoColor = new AtomicLong();
    private final AtomicLong statHit = new AtomicLong();

    /** 当前维度海平面。mesher 用它限定「水面」搜索的下界，避免扫穿整个地下。 */
    private volatile int seaLevel = 63;

    private LodRegionCache() {
    }

    public static LodRegionCache getInstance() {
        return INSTANCE;
    }

    /** 当前是否拿得到 region 文件（单人游戏且已绑定存档目录）。 */
    public boolean isAvailable() {
        return this.reader.regionDir != null;
    }

    /** 水面搜索下界（世界 y）。 */
    public int waterSurfaceFloorY() {
        return this.seaLevel - 2;
    }

    /** 每帧调用一次，绑定当前世界与维度。仅比较路径，不做 IO。 */
    public void prepare(ClientLevel level) {
        Minecraft minecraft = Minecraft.getInstance();
        MinecraftServer server = minecraft.getSingleplayerServer();
        if (server == null) {
            reset();
            return;
        }
        Path saveRoot;
        Path dir;
        try {
            saveRoot = server.getWorldPath(LevelResource.ROOT);
            dir = DimensionType.getStorageFolder(level.dimension(), saveRoot).resolve("region");
        } catch (Throwable t) {
            reset();
            return;
        }
        if (dir.equals(this.reader.regionDir) && level.dimension().equals(this.reader.dimension)) {
            if (!this.spriteUv.isReady()) {
                this.spriteUv.refreshIfDue(LOGGER);
            }
            return;
        }
        this.reader.regionDir = dir;
        this.reader.dimension = level.dimension();
        this.reader.minY = level.getMinY();
        this.reader.height = level.getHeight();
        this.reader.bits = Mth.ceillog2(level.getHeight() + 1);
        this.seaLevel = level.getSeaLevel();
        this.reader.clearCaches();
        this.storeManager.openStore(saveRoot, level.dimension().identifier(), dir, LOGGER);
        LodVoxelCache.getInstance().clear();
        this.spriteUv.refreshIfDue(LOGGER);
    }

    private void reset() {
        if (this.reader.regionDir == null) {
            return;
        }
        this.reader.regionDir = null;
        this.reader.dimension = null;
        this.reader.clearCaches();
        this.spriteUv.clear();
        this.storeManager.reset(LOGGER);
        LodVoxelCache.getInstance().clear();
    }

    public float[][] getSpriteUv(String blockName) {
        return this.spriteUv.getSpriteUv(blockName);
    }

    public int[] getSpriteTint(String blockName) {
        return this.spriteUv.getSpriteTint(blockName);
    }

    public boolean isSpriteUvReady() {
        return this.spriteUv.isReady();
    }

    public int heightAt(int blockX, int blockZ) {
        ChunkColumns data = this.reader.lookup(blockX, blockZ);
        if (data == null) {
            return Integer.MIN_VALUE;
        }
        short value = data.heights()[(blockX & 15) + (blockZ & 15) * 16];
        return value == LodChunkDecoder.UNAVAILABLE ? Integer.MIN_VALUE : value;
    }

    public int colorAt(int blockX, int blockZ) {
        ChunkColumns data = this.reader.lookup(blockX, blockZ);
        if (data == null) {
            return -1;
        }
        return data.colors()[(blockX & 15) + (blockZ & 15) * 16];
    }

    public long sample(int blockX, int blockZ) {
        ChunkColumns data = this.reader.lookup(blockX, blockZ);
        if (data == null) {
            this.statNoChunk.incrementAndGet();
            return NO_SAMPLE;
        }
        int index = (blockX & 15) + (blockZ & 15) * 16;
        short height = data.heights()[index];
        if (height == LodChunkDecoder.UNAVAILABLE) {
            this.statNoHeight.incrementAndGet();
            return NO_SAMPLE;
        }
        int rgb = data.colors()[index];
        if (rgb < 0) {
            this.statNoColor.incrementAndGet();
            rgb = FALLBACK_COLOR;
        } else {
            this.statHit.incrementAndGet();
        }
        return ((long) height << 32) | (rgb & 0xFFFFFFFFL);
    }

    public void resetSampleStats() {
        this.statNoChunk.set(0);
        this.statNoHeight.set(0);
        this.statNoColor.set(0);
        this.statHit.set(0);
    }

    public String sampleStats() {
        return "缺区块=" + this.statNoChunk.get()
            + " 无高度=" + this.statNoHeight.get()
            + " 缺颜色=" + this.statNoColor.get()
            + " 命中=" + this.statHit.get();
    }

    public String storeStats() {
        return this.storeManager.storeStats();
    }

    public int cachedCount() {
        return this.reader.cachedCount();
    }

    public long columnVersion() {
        return this.reader.columnVersion.get();
    }

    public int pendingCount() {
        return this.reader.pendingCount();
    }

    public VoxelChunk readVoxel(int chunkX, int chunkZ) {
        return this.reader.readVoxel(chunkX, chunkZ);
    }

    public void invalidate(int chunkX, int chunkZ) {
        this.reader.invalidate(chunkX, chunkZ);
    }

    public VoxelRegion readVoxelRegion(int superChunkX, int superChunkZ, int size) {
        return this.reader.readVoxelRegion(superChunkX, superChunkZ, size);
    }

    public VoxelChunk liveVoxel(int chunkX, int chunkZ) {
        return this.reader.liveVoxel(chunkX, chunkZ);
    }

    public void putLive(int chunkX, int chunkZ, VoxelChunk chunk) {
        this.reader.putLive(chunkX, chunkZ, chunk);
    }

    public VoxelChunk readVoxelOrLive(int chunkX, int chunkZ) {
        VoxelChunk live = liveVoxel(chunkX, chunkZ);
        return live != null ? live : readVoxel(chunkX, chunkZ);
    }

    public VoxelChunk buildLiveVoxel(LevelChunk chunk) {
        return LodLiveVoxelBuilder.buildLiveVoxel(chunk, this.reader.minY, this.reader.height);
    }

    /** 由真实 {@link BlockState} 得出体素 LOD 的形状编号。 */
    static byte shapeOf(BlockState state) {
        return LodBlockClassifier.shapeOf(state);
    }

    /** 校正几个不适合直接当渲染色的 {@link net.minecraft.world.level.material.MapColor}。 */
    public static int adjustMapColor(int rgb) {
        return LodBlockClassifier.adjustMapColor(rgb);
    }
}
