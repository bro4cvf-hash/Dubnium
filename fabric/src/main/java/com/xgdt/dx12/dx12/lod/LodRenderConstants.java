package com.xgdt.dx12.dx12.lod;

/**
 * Shared constants extracted from {@code Dx12LodRenderer}.
 * Single source of truth for vertex/uniform layouts, cull modes, and LOD radii.
 */
public final class LodRenderConstants {
    private LodRenderConstants() {
    }

    /** 顶点步长：position(float3, 12B) + color(RGBA8, 4B)。 */
    public static final int VERTEX_STRIDE = 16;
    /** 体素顶点步长：position(12B) + color(4B) + LOD 格空间 uv(8B) + 图集矩形 4×UNORM16(8B) = 32B。 */
    public static final int VOXEL_VERTEX_STRIDE = 28;
    /** R16G16_UNORM：uv 以 1/64 格为单位，着色器里乘回 64。 */
    public static final int FORMAT_UV16 = 10;
    /** 顶点格式 ordinal：46 = RGB32_FLOAT，6 = RGBA8_UNORM，45 = R32G32_FLOAT，14 = RGBA16_UNORM。 */
    public static final int FORMAT_POSITION = 46;
    public static final int FORMAT_COLOR = 6;
    public static final int FORMAT_UV = 45;
    public static final int FORMAT_RECT = 14;

    /** native 侧 kBufferUsageUav：DEFAULT 堆 + ALLOW_UNORDERED_ACCESS，compute 可写。 */
    public static final int BUFFER_USAGE_UAV = 1024;
    /** compute 线程组大小，必须与 HLSL 的 {@code [numthreads]} 一致。 */
    public static final int COMPUTE_GROUP_SIZE = 64;
    /** 建网根常量个数：N / 顶点容量 / 海平面 / 雪线 / Pass / 内圈半径 / 相机相对网格中心 x,z。 */
    public static final int COMPUTE_CONST_COUNT = 13;
    /** 角点输入布局：int height + int rgb。 */
    public static final int CORNER_STRIDE = 8;
    /** quad 模式的顶点缓冲硬上限（顶点数，约 101 MB）。 */
    public static final int MAX_QUAD_VERTS = 6_300_000;

    /** uniform 槽位大小（CBV 偏移需 256 对齐）与环大小。 */
    public static final int UNIFORM_SLOT = 256;
    public static final int UNIFORM_RING = 32;
    /** 实际写入字节数：float4x4 + CameraPos + FogParams + FogColor + LightTint + Params + PbrParams。 */
    public static final int UNIFORM_DATA_BYTES = 160;

    /** 几何环：与命令列表的帧在飞数一致，避免覆写 GPU 仍在读取的顶点缓冲。 */
    public static final int GEOMETRY_SLOTS = 3;

    /** 高度场总开关。 */
    public static final boolean HEIGHTFIELD_ENABLED = false;

    /** 最远 LOD 半径（方块）。 */
    public static final int MAX_RADIUS_BLOCKS = 16384;
    /** 无位移时的兜底重建冷却（毫秒）。 */
    public static final long REBUILD_COOLDOWN_MS = 250L;
    /** 高度场补洞重试间隔（纳秒）。 */
    public static final long HEIGHTFIELD_RETRY_NS = 30_000_000_000L;

    /** 近景补洞/重试判据的参考半径（方块）。 */
    public static final float LOD_FOG_FAR_BLOCKS = 720.0f;
    /** 高度场几何的实际铺开半径（方块）。 */
    public static final float LOD_GEOMETRY_RADIUS_BLOCKS = 2048.0f;

    /** 采样失败：高 32 位是 {@link Integer#MIN_VALUE}。 */
    public static final long UNKNOWN_SAMPLE = (long) Integer.MIN_VALUE << 32;
    public static final int UNKNOWN_HEIGHT = Integer.MIN_VALUE;
    /** 颜色未知时的兜底灰。 */
    public static final int FALLBACK_COLOR = 0x8A8A8A;

    /** 远景降噪参数。 */
    public static final float SMOOTH_START = 6.0f;
    public static final float SMOOTH_SPAN = 24.0f;
    public static final float SMOOTH_MAX = 0.6f;
    public static final float SMOOTH_LIMIT_MIN = 6.0f;
    public static final float SMOOTH_LIMIT_SCALE = 0.5f;

    /** 孤立尖刺判据。 */
    public static final int PEAK_TOLERANCE = 3;

    /** 世界亮度下限与天空光染色强度。 */
    public static final float MIN_BRIGHTNESS = 0.45f;
    public static final float SKY_TINT_STRENGTH = 0.15f;

    /** 原版视距圈之外、保持最小格宽的那一段长度（方块）。 */
    public static final int NEAR_DETAIL_BAND = 64;
    /** 坐标轴单侧环数。 */
    public static final int AXIS_RINGS = 320;

    /** 分层配色：陡坡露岩、水边显沙、高处积雪。 */
    public static final float ROCK_SLOPE = 2.0f;
    public static final float ROCK_SPAN = 3.0f;
    public static final float ROCK_MAX = 0.35f;
    public static final int ROCK_COLOR = 0x8C8C8C;
    public static final int SAND_COLOR = 0xE2D6A8;
    public static final int SNOW_COLOR = 0xE8EEF4;
    public static final int WATER_DEEP_COLOR = 0x2B5C86;
    public static final int SNOW_ABOVE_SEA = 75;

    /** 一条 GPU 剔除条目：AABB(24B) + 不透明/玻璃的顶点基址与索引数(16B) + 8B 对齐。 */
    public static final int VOXEL_CULL_ENTRY_STRIDE = 48;
    /** GPU 剔除的 AABB 外扩（方块）。 */
    public static final double CULL_MARGIN = 2.0;
    /** GPU 剔除根常量个数。 */
    public static final int VOXEL_CULL_CONST_COUNT = 28;
    /** DrawIndexed 参数：5 个 uint。 */
    public static final int VOXEL_DRAW_ARG_INTS = 5;
    /** 剔除模式，对应 HLSL 里的 Counts.y。 */
    public static final int VOXEL_CULL_MODE_CLEAR = 0;
    public static final int VOXEL_CULL_MODE_ALL = 1;
    public static final int VOXEL_CULL_MODE_INNER = 2;
    public static final int VOXEL_CULL_MODE_OUTER = 3;
    public static final int VOXEL_CULL_MODE_OUTER_HZB = 4;
    public static final int VOXEL_CULL_MODE_FAR = 5;
    public static final int VOXEL_CULL_MODE_FAR_HZB = 6;
    /** 内圈半径（方块）。 */
    public static final float VOXEL_INNER_RADIUS = 192.0f;
    /** 深度网格边长（格子数）。 */
    public static final int HZB_GRID = 128;

    /** 体素 LOD 半径与精度分界。 */
    public static final int VOXEL_RADIUS_BLOCKS = 768;
    public static final int VOXEL_NEAR_RADIUS_HQ = 640;
    public static final int VOXEL_FULL_DETAIL_RADIUS = 224;
    public static final int VOXEL_TRANSITION_WIDTH = 64;
    public static final int VOXEL_MEDIUM_DETAIL_RADIUS = 448;
    public static final int VOXEL_COARSE_DETAIL_RADIUS = 576;

    /** 体素顶点缓冲硬上限与槽位数。 */
    public static final int VOXEL_MAX_VERTICES = 72_000_000;
    public static final int VOXEL_REBUILD_INTERVAL = 8;
    public static final int VOXEL_CENTER_SNAP_CHUNKS = 4;
    public static final long VOXEL_RETRY_INTERVAL_NS = 60_000_000_000L;
    public static final int VOXEL_VERTEX_SLOTS = 2;
    public static final int VOXEL_INDEX_CAPACITY = 2_000_000;
    public static final int VOXEL_ARGS_SLOTS = 12;
    public static final int VOXEL_CULL_ENTRY_SLOTS = 4;
    public static final long VOXEL_RELAYOUT_BYTES_PER_FRAME = 64L * 1024 * 1024;
    public static final long VOXEL_FOG_HOLD_NS = 12_000_000_000L;
}
