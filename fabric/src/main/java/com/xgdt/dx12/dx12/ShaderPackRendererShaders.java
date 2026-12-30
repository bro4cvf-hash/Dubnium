package com.xgdt.dx12.dx12;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Shared constants and built-in HLSL shader templates for {@link Dx12ShaderPackRenderer}.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackRendererShaders {
    /** 每个 pass 的 uniform 槽位字节数（CBV 偏移需 256 对齐）。 */
    static final int UNIFORM_SLOT = 1024;
    /** 在飞帧数（与 native {@code kCommandRingSize = 4} 同步）：每帧一份槽位，避免 CPU 回头覆写 GPU 仍在读的数据。 */
    static final int UNIFORM_FRAMES = 4;
    /** 每帧最多缓存的 pass 数（超出部分复用最后一槽并打印限流警告）。 */
    static final int UNIFORM_PASSES = 16;
    static final int UNIFORM_RING = UNIFORM_FRAMES * UNIFORM_PASSES;
    /** 实际写入的 uniform 字节数（512 = 32 个 float4，见 {@link #UNIFORM_HEADER}）。 */
    static final int UNIFORM_DATA_BYTES = 512;
    static final int MAX_OPTIONS = 24;
    /** 自定义 buffer usage 位 1024 = UAV（与 native {@code kBufferUsageUav} 一致）。 */
    static final int BUFFER_USAGE_UAV = 1024;

    /**
     * 自定义 usage 位 32 = UAV（{@code GpuTexture} 的官方位只到 16）。
     * native 侧 {@code textureFlags()} 据此加上 {@code ALLOW_UNORDERED_ACCESS}，
     * 光追 pass 的 {@code RWTexture2D} 输出必须带这一位。
     */
    static final int USAGE_UNORDERED_ACCESS = 32;

    /** 自定义 usage 位 64 = 3D 体积纹理（{@code sampler3D} 噪声卷），与 native 一致。 */
    static final int USAGE_VOLUME_3D = 64;

    /**
     * 自动注入到每个光影着色器头部的 uniform 声明。
     *
     * <p>偏移：Viewport 0 / Time 16 / CameraPosition 32 / SunDirection 48 /
     * PassParams 64 / Sky 80 / SkyColor 96 / SunsetColor 112 / Misc 128 /
     * InvViewProj 144 / ViewRotation 208 / Options 272 /
     * ViewProj 368 / PrevViewProj 432 / PrevCameraPosition 496。
     *
     * <p>{@code ViewProj} + {@code PrevViewProj} + {@code PrevCameraPosition} 供
     * 运动模糊 / 时域重投影把当前像素映射回上一帧（相机相对世界坐标：
     * {@code prevRel = rel + CameraPosition.xyz - PrevCameraPosition.xyz}）。
     *
     * <p>{@code Options[0..5]} 按 {@code shaders.properties} 中 {@code option.*}
     * 的书写顺序填入（第 n 个设置 = {@code Options[n / 4][n % 4]}，最多 24 个）。
     */
    static final String UNIFORM_HEADER = """
        cbuffer ShaderPackUniforms : register(b0)
        {
            float4 Viewport;        // xy = 宽高, zw = 1/宽高
            float4 Time;            // x = 秒, y = 帧序号, z = 帧间隔秒, w = 世界时间秒
            float4 CameraPosition;  // xyz = 相机坐标, w = 1
            float4 SunDirection;    // xyz = 太阳方向（世界空间单位向量）, w = 太阳高度
            float4 PassParams;      // 来自 pipeline.json 的 params[0..3]
            float4 Sky;             // x = 太阳角(rad), y = 星光亮度, z = 晴空亮度, w = 天空类型 0/1/2
            float4 SkyColor;        // rgb = 原版天空颜色, a = 末地闪光强度
            float4 SunsetColor;     // rgb = 日出日落颜色, a = 1
            float4 Misc;            // x = 视距, y = 云层高度, z = 月亮角(rad), w = 星空角(rad)
            float4x4 InvViewProj;   // inverse(projection * viewRotation)：相机相对世界的反投影
            float4x4 ViewRotation;  // 世界 -> 相机（仅旋转）
            float4 Options[6];      // shaders.properties 的 option.* 值（最多 24 个）
            float4x4 ViewProj;      // projection * viewRotation（本帧）
            float4x4 PrevViewProj;  // 上一帧的 projection * viewRotation（首帧 = 本帧）
            float4 PrevCameraPosition; // 上一帧相机世界坐标
        };
        """;

    /**
     * 内置全屏三角形顶点着色器（无顶点缓冲）。
     *
     * <p>D3D 的 NDC y=-1 在屏幕**底部**，而经典全屏三角形写法假定 y=-1 在顶部
     * （Vulkan 习惯）。这里把 uv.y 取反，保证屏幕左上角采样 (0,0)、右下角 (1,1)，
     * 与原版渲染目标的 row 0 = 屏幕顶部一致，避免整幅画面上下颠倒。
     */
    static final String FULLSCREEN_VS = """
        struct VSOutput
        {
            float4 position : SV_POSITION;
            float2 uv : TEXCOORD0;
        };

        VSOutput main(uint vertexId : SV_VertexID)
        {
            VSOutput output;
            float2 corner = float2((vertexId << 1) & 2, vertexId & 2);
            output.position = float4(corner * 2.0 - 1.0, 0.0, 1.0);
            output.uv = float2(corner.x, 1.0 - corner.y);
            return output;
        }
        """;

    /** 链尾隐式拷贝 pass：最后一个 pass 未写主目标时把结果贴回去。 */
    static final String COPY_PS = """
        Texture2D<float4> InColor : register(t0);
        SamplerState InSampler : register(s0);

        float4 main(float4 position : SV_POSITION, float2 uv : TEXCOORD0) : SV_TARGET
        {
            return InColor.Sample(InSampler, uv);
        }
        """;

    /**
     * ITRP 风格离线渲染的累积 pass：把本帧与历史累积按 1/n 混合（乒乓 fx:6/fx:7）。
     * {@code PassParams.x = 1/n}，{@code PassParams.y = 1} 表示首帧（直接覆盖，
     * 避免读到未初始化的历史缓冲）。
     */
    static final String ACCUM_PS = """
        Texture2D<float4> InColor : register(t0);
        Texture2D<float4> InAccum : register(t1);
        SamplerState InSampler : register(s0);
        SamplerState AccumSampler : register(s1);

        float4 main(float4 position : SV_POSITION, float2 uv : TEXCOORD0) : SV_TARGET
        {
            float4 scene = InColor.SampleLevel(InSampler, uv, 0.0);
            float weight = PassParams.x;
            float reset = PassParams.y;
            float4 accum = InAccum.SampleLevel(AccumSampler, uv, 0.0);
            float4 result = reset > 0.5 ? scene : lerp(accum, scene, weight);
            return float4(result.rgb, 1.0);
        }
        """;

    private ShaderPackRendererShaders() {
    }
}
