package com.xgdt.dx12.lod;

/**
 * 需要做与Voxy差不多的网格化，3D 体素 LOD 的核心。
 *
 * 把一块区块的完整方块数据网格化成「只有暴露面」的三角面片。
 *
 * <p>这是 3D 体素 LOD 的核心：不再像高度场那样「一列一个高度、整列涂一种颜色」，
 * 而是逐格判断六个方向有没有邻居，只画露在外面的面。于是房屋有屋顶和墙、树有树干和
 * 树冠、悬崖有真实的竖直岩壁，而不会塌成一块实心色块。
 *
 * <p><b>贪心合并</b>：同一层、同一方向、同一种方块（名字 + 颜色 + 水体标记都相同）
 * 的相邻面会合并成一个矩形 quad。Voxy 的远景之所以能铺得远，靠的就是这一步：
 * 一整片 16×16 的草地顶面只发 1 个 quad，而不是 256 个。合并只改变顶点数量，
 * 不改变几何形状；UV 按方块空间 0..格数 写入，像素着色器 {@code frac} 后仍然是
 * 每方块一张贴图。
 *
 * <p><b>降采样</b>：{@code shift > 0} 时把 {@code 2^shift} 见方的一团方块压成一格，
 * 只要团里有实心方块这一格就算实心，颜色取团里最上面那块。用于远处保持面数可控。
 *
 * <p><b>纹理</b>：顶点带「LOD 格空间 UV」+「图集矩形」。UV 按 LOD 格重复（一格是
 * {@code 2^shift} 个方块宽，UV 跨度就是格数，不是方块数），像素着色器里 {@code frac}
 * 回落到单格，再乘图集矩形。矩形取自 {@code LodRegionCache} 的每面 sprite；
 * 查不到时矩形为 0，着色器退回顶点色。
 *
 * <p>顶点格式：{@code float3 position + RGBA8 color + uv 2×UNORM16 + rect 4×UNORM16}，
 * 28 字节。每个面 4 个顶点，索引由渲染端按 {@code 0,1,2, 0,2,3} 静态生成。
 */
public final class LodVoxelMesher {

    /** 每顶点字节数：float3(12) + RGBA8(4) + uv 2×UNORM16(4) + rect 4×UNORM16(8) = 28。 */
    public static final int VERTEX_STRIDE = 28;
    /** 邻居区块数据不可用（不是空气）。边界格遇到它时保守当实心，避免刷一圈墙。 */
    public static final int UNKNOWN_COLOR = Integer.MIN_VALUE;

    /** 顶点 alpha 标记：128/255 = 玻璃（半透明），0 = 水体，255 = 不透明。 */
    public static final int GLASS_ALPHA = 128;
    /** 自发光方块（萤石/海晶灯/岩浆块…）：像素着色器据此跳过世界亮度。 */
    public static final int EMISSIVE_ALPHA = 192;

    // ---- 方块形状（只有 1 方块格才会生成真实几何）----
    /** 整格（普通方块，也用于 2/4 方块格的全部方块）。 */
    public static final byte SHAPE_CUBE = 0;
    /** 下半砖。 */
    public static final byte SHAPE_SLAB_BOTTOM = 1;
    /** 上半砖。 */
    public static final byte SHAPE_SLAB_TOP = 2;
    /** 楼梯：{@code SHAPE_STAIRS + facing*2 + (top ? 1 : 0)}，facing 0=N 1=S 2=W 3=E。 */
    public static final byte SHAPE_STAIRS = 3;
    /** 栅栏：中间立柱 + 按邻居连接方向伸出的两根横杆。 */
    public static final byte SHAPE_FENCE = 11;
    /** 墙（cobblestone_wall 一类）：中间立柱 + 按邻居连接方向伸出的矮墙臂。 */
    public static final byte SHAPE_WALL = 12;
    /** 门：{@code SHAPE_DOOR + facing*2 + (open ? 1 : 0)}，facing 0=N 1=S 2=W 3=E。 */
    public static final byte SHAPE_DOOR = 13;
    /** 活板门：+0 关(下半)、+1 关(上半)、+2..5 开(面朝 N/S/W/E)。 */
    public static final byte SHAPE_TRAPDOOR = 21;
    /** 栅栏门：{@code SHAPE_GATE + facing*2 + (open ? 1 : 0)}。 */
    public static final byte SHAPE_GATE = 27;

    /** 连接方向位：N=1 S=2 W=4 E=8。 */
    public static final int CONN_NORTH = 1;
    public static final int CONN_SOUTH = 2;
    public static final int CONN_WEST = 4;
    public static final int CONN_EAST = 8;

    private LodVoxelMesher() {
    }

    /**
     * 建网结果：顶点字节（4 顶点 × 28B / 面）、总面数与分段面数。
     *
     * <p>{@code minY}/{@code maxY} 是这批顶点在<b>世界 Y 轴</b>上的真实范围。
     * 顶点缓冲按「不透明面 → 水面 → 玻璃面 → 玻璃板面」排列。
     */
    public record Mesh(byte[] vertices, int faces, int opaqueFaces, int waterFaces,
                       int glassFaces, int paneFaces, int untexturedFaces,
                       float minY, float maxY) {
        public static final Mesh EMPTY = new Mesh(new byte[0], 0, 0, 0, 0, 0, 0, 0f, 0f);
        /** 区块数据不可用（未生成 / 未保存 / 读盘失败）。和「空气区块」不是一回事。 */
        public static final Mesh UNAVAILABLE = new Mesh(new byte[0], -1, -1, 0, 0, 0, 0, 0f, 0f);
    }

    /**
     * 网格化一个「区域」：从一块区块推广到 {@code regionWidth} 方块见方的多区块拼块。
     */
    public interface VoxelSource {
        int minY();
        int height();
        int topY();
        int color(int x, int y, int z);
        String blockName(int x, int y, int z);

        /** 方块形状（非整格模型）。默认整格。 */
        default byte shape(int x, int y, int z) {
            return SHAPE_CUBE;
        }

        /** 边界采样：坐标可以落在本区块/超块之外。 */
        default int borderColor(int x, int y, int z) {
            return 0x808080;
        }

        default String borderName(int x, int y, int z) {
            return null;
        }
    }

    public static byte doorShape(int facing, boolean open) {
        return (byte) (SHAPE_DOOR + (facing & 3) * 2 + (open ? 1 : 0));
    }

    public static byte trapdoorShape(boolean top, boolean open, int facing) {
        if (!open) {
            return (byte) (SHAPE_TRAPDOOR + (top ? 1 : 0));
        }
        return (byte) (SHAPE_TRAPDOOR + 2 + (facing & 3));
    }

    public static byte gateShape(int facing, boolean open) {
        return (byte) (SHAPE_GATE + (facing & 3) * 2 + (open ? 1 : 0));
    }

    /** 形状值是否是栅栏/墙（需要按邻居算连接方向）。 */
    public static boolean isConnectedShape(byte shape) {
        return shape == SHAPE_FENCE || shape == SHAPE_WALL;
    }

    /** 楼梯形状值（facing 0=N 1=S 2=W 3=E）。 */
    public static byte stairsShape(int facing, boolean top) {
        return (byte) (SHAPE_STAIRS + (facing & 3) * 2 + (top ? 1 : 0));
    }

    /** 网格化一块区块（无纹理，方块内 0..1 UV，兼容旧测试）。 */
    public static Mesh mesh(LodRegionCache.VoxelChunk chunk, int chunkX, int chunkZ,
                            int centerX, int centerZ, int shift) {
        return mesh(chunk, chunkX, chunkZ, centerX, centerZ, shift, null);
    }

    /** 网格化一块区块，UV 映射到图集坐标。 */
    public static Mesh mesh(LodRegionCache.VoxelChunk chunk, int chunkX, int chunkZ,
                            int centerX, int centerZ, int shift, LodRegionCache cache) {
        return mesh((VoxelSource) chunk, 16, chunkX, chunkZ, centerX, centerZ, shift, cache, true);
    }

    /** 网格化一个多区块区域。{@code regionWidth} 是区域边长（方块）。 */
    public static Mesh mesh(VoxelSource chunk, int regionWidth, int baseChunkX, int baseChunkZ,
                            int centerX, int centerZ, int shift, LodRegionCache cache) {
        return mesh(chunk, regionWidth, baseChunkX, baseChunkZ, centerX, centerZ, shift, cache, true);
    }

    /**
     * @param prune 是否做地下格剪枝。内圈实时区块必须传 {@code false}。
     */
    public static Mesh mesh(VoxelSource chunk, int regionWidth, int baseChunkX, int baseChunkZ,
                            int centerX, int centerZ, int shift, LodRegionCache cache,
                            boolean prune) {
        return mesh(chunk, regionWidth, baseChunkX, baseChunkZ, centerX, centerZ, shift,
            cache, prune, true);
    }

    /**
     * @param forceBoundary 是否强制发方块/超块最外圈的侧壁。
     */
    public static Mesh mesh(VoxelSource chunk, int regionWidth, int baseChunkX, int baseChunkZ,
                            int centerX, int centerZ, int shift, LodRegionCache cache,
                            boolean prune, boolean forceBoundary) {
        return LodVoxelMeshBuilder.build(chunk, regionWidth, baseChunkX, baseChunkZ,
            centerX, centerZ, shift, cache, prune, forceBoundary);
    }

    /** 玻璃/玻璃板：和 {@link LodRegionCache} 的实心分类保持一致。 */
    static boolean isGlassName(String name) {
        return name != null && (name.endsWith("glass") || name.endsWith("glass_pane"));
    }

    /** 玻璃板（薄片模型）：远景里按整格处理，但原版方阵内不画，避免和薄片错位。 */
    static boolean isGlassPaneName(String name) {
        return name != null && name.endsWith("glass_pane");
    }

    /**
     * 该方块是否自发光（在 LOD 里直接按自身颜色发光，不随夜晚变暗）。
     */
    static boolean isEmissiveBlock(String name) {
        if (name == null) {
            return false;
        }
        return name.endsWith("glowstone") || name.endsWith("sea_lantern")
            || name.endsWith("shroomlight") || name.endsWith("jack_o_lantern")
            || name.endsWith("froglight") || name.endsWith("magma_block")
            || name.endsWith("lantern") && !name.endsWith("sea_pickle")
            || name.endsWith("campfire") || name.endsWith("redstone_lamp")
            || name.endsWith("beacon") || name.endsWith("end_rod")
            || name.endsWith("glow_lichen") || name.endsWith("crying_obsidian")
            || name.endsWith("respawn_anchor") || name.endsWith("amethyst_cluster");
    }
}
