package com.xgdt.dx12.shaderpack;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Map;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * {@code shaders/pipeline.json} 的解析结果。
 *
 * <p>结构借鉴 Iris/OptiFine 的 pass 链（composite → compositeN → final），
 * 但着色器是 HLSL，且用 JSON 显式声明输入 / 输出，不再依赖文件命名约定。
 *
 * <pre>
 * {
 *   "version": 1,
 *   "passes": [
 *     {
 *       "name": "composite",
 *       "vertex": "shaders/fullscreen.hlsl",   // 可选，缺省用内置全屏三角形 VS
 *       "fragment": "shaders/composite.hlsl",
 *       "inputs": ["scene_color", "scene_depth"],
 *       "output": "fx:0",                      // fx:N = 中间纹理；scene_color = 主目标
 *       "params": [1.0, 0.0, 0.0, 0.0],
 *       "enabled": true
 *     },
 *     {
 *       "name": "final",
 *       "fragment": "shaders/final.hlsl",
 *       "inputs": ["fx:0"],
 *       "output": "scene_color"
 *     },
 *     {
 *       "name": "simulate",                    // compute pass（cs_5_1）
 *       "type": "compute",
 *       "fragment": "shaders/simulate.hlsl",   // compute 里该字段承载 CS 源码
 *       "groups": [64, 1, 1],                  // 工作组数；缺省由 params/视口推导
 *       "buffers": [                           // SSBO 声明（结构化缓冲）
 *         { "name": "particles", "stride": 32, "count": 4096, "access": "uav" }
 *       ],
 *       "params": [1.0, 0.0, 0.0, 0.0]
 *     }
 *   ]
 * }
 * </pre>
 */
@Environment(EnvType.CLIENT)
public final class ShaderPackManifest {
    public static final int SUPPORTED_VERSION = 1;

    private final int version;
    private final List<Pass> passes;
    /** 包内自定义纹理（体积噪声卷 / 银河图等），由 pass 的 {@code texture:NAME} 输入引用。 */
    private final List<TextureDecl> textures;
    /** 包是否用程序化天空（含体积云）替换原版天空；为 true 时屏蔽原版方块云。 */
    private final boolean replacesVanillaSky;
    /** fx:N 缓冲格式 / 缩放 / 清屏配置（未配置的槽位使用 {@link BufferSpec#DEFAULT}）。 */
    private final Map<Integer, BufferSpec> fxBuffers;

    private ShaderPackManifest(int version, List<Pass> passes, List<TextureDecl> textures,
                               boolean replacesVanillaSky, Map<Integer, BufferSpec> fxBuffers) {
        this.version = version;
        this.passes = passes;
        this.textures = textures;
        this.replacesVanillaSky = replacesVanillaSky;
        this.fxBuffers = fxBuffers == null ? Map.of() : fxBuffers;
    }

    public int version() {
        return this.version;
    }

    public List<Pass> passes() {
        return this.passes;
    }

    public List<TextureDecl> textures() {
        return this.textures;
    }

    /** 按名字查找自定义纹理；未声明返回 {@code null}。 */
    public TextureDecl texture(String name) {
        for (TextureDecl decl : this.textures) {
            if (decl.name().equals(name)) {
                return decl;
            }
        }
        return null;
    }

    public boolean replacesVanillaSky() {
        return this.replacesVanillaSky;
    }

    public Map<Integer, BufferSpec> fxBuffers() {
        return this.fxBuffers;
    }

    public BufferSpec bufferSpec(int index) {
        return this.fxBuffers.getOrDefault(index, BufferSpec.DEFAULT);
    }

    /** 最大 fx 索引 + 1（用于分配中间纹理）。 */
    public int intermediateCount() {
        int max = -1;
        for (Integer key : this.fxBuffers.keySet()) {
            if (key != null && key >= 0) {
                max = Math.max(max, key);
            }
        }
        for (Pass pass : this.passes) {
            max = Math.max(max, pass.outputTargetIndex());
            for (String out : pass.outputs()) {
                max = Math.max(max, indexOf(out));
            }
            for (String input : pass.inputs()) {
                max = Math.max(max, indexOf(input));
            }
        }
        return max + 1;
    }

    static ShaderPackManifest of(int version, List<Pass> passes, List<TextureDecl> textures,
                                 boolean replacesVanillaSky) {
        return new ShaderPackManifest(version, passes, textures, replacesVanillaSky, Map.of());
    }

    static ShaderPackManifest of(int version, List<Pass> passes, List<TextureDecl> textures,
                                 boolean replacesVanillaSky, Map<Integer, BufferSpec> fxBuffers) {
        return new ShaderPackManifest(version, passes, textures, replacesVanillaSky, fxBuffers);
    }

    private static int indexOf(String target) {
        return ShaderPackManifestParser.indexOf(target);
    }

    public static ShaderPackManifest parse(String json) {
        return ShaderPackManifestParser.parse(json);
    }

    /**
     * 包内自定义纹理声明。
     *
     * <p>{@code depth > 1} 时创建为 3D 体积纹理（HLSL {@code Texture3D} /
     * {@code sampler3D}），否则为普通 2D 纹理。{@code format} 是
     * {@code GpuFormat} 的 ordinal（6 = RGBA8_UNORM、41 = RG16_FLOAT、
     * 43 = RGBA16_FLOAT）。数据按行优先紧凑排列，逐切片上传。
     */
    @Environment(EnvType.CLIENT)
    public record TextureDecl(String name, String path, int format, int width, int height,
                              int depth, boolean linear, boolean wrap) {
        static TextureDecl parse(JsonObject json) {
            return ShaderPackManifestParser.parseTextureDecl(json);
        }

        public boolean volume() {
            return this.depth > 1;
        }
    }

    /** 单个后处理 pass（或 compute pass）。 */
    @Environment(EnvType.CLIENT)
    public static final class Pass {
        private final String name;
        private final String type;
        private final String vertex;
        private final String fragment;
        private final List<String> inputs;
        private final List<BufferDecl> buffers;
        private final int[] groups;
        private final String output;
        private final List<String> outputs;
        private final BlendSpec blend;
        private final boolean flipOutputs;
        private final float[] params;
        private final boolean enabled;

        private Pass(String name, String type, String vertex, String fragment, List<String> inputs,
                     List<BufferDecl> buffers, int[] groups, String output, List<String> outputs,
                     BlendSpec blend, boolean flipOutputs, float[] params, boolean enabled) {
            this.name = name;
            this.type = type;
            this.vertex = vertex;
            this.fragment = fragment;
            this.inputs = inputs;
            this.buffers = buffers;
            this.groups = groups;
            this.output = output;
            this.outputs = outputs;
            this.blend = blend == null ? BlendSpec.DISABLED : blend;
            this.flipOutputs = flipOutputs;
            this.params = params;
            this.enabled = enabled;
        }

        public String name() {
            return this.name;
        }

        /**
         * pass 类型：{@code composite}（默认，全屏三角形 + HLSL 片元）、
         * {@code raytrace}（native DXR：深度重建世界位置 → 太阳阴影可见性）
         * 或 {@code compute}（cs_5_1 计算着色器，只能读写结构化缓冲 SSBO）。
         */
        public String type() {
            return this.type;
        }

        public boolean isRaytrace() {
            return "raytrace".equals(this.type);
        }

        public boolean isCompute() {
            return "compute".equals(this.type);
        }

        /** SSBO 声明（按声明顺序：SRV 先占 t0..，UAV 先占 u0..）。 */
        public List<BufferDecl> buffers() {
            return this.buffers;
        }

        /** compute pass 的工作组数；全 0 表示由渲染器按视口 / params 推导。 */
        public int[] groups() {
            return this.groups.clone();
        }

        public int srvBufferCount() {
            int count = 0;
            for (BufferDecl decl : this.buffers) {
                if (!decl.unordered()) {
                    count++;
                }
            }
            return count;
        }

        public int uavBufferCount() {
            return this.buffers.size() - srvBufferCount();
        }

        /** 自定义顶点着色器路径；{@code null} = 使用内置全屏三角形 VS。 */
        public String vertex() {
            return this.vertex;
        }

        public String fragment() {
            return this.fragment;
        }

        public List<String> inputs() {
            return this.inputs;
        }

        public String output() {
            return this.output;
        }

        public List<String> outputs() {
            return this.outputs;
        }

        public BlendSpec blend() {
            return this.blend;
        }

        public boolean flipOutputs() {
            return this.flipOutputs;
        }

        public float[] params() {
            return this.params.clone();
        }

        public boolean enabled() {
            return this.enabled;
        }

        public boolean writesSceneColor() {
            return "scene_color".equals(this.output);
        }

        public int outputTargetIndex() {
            return indexOf(this.output);
        }

        static Pass of(String name, String type, String vertex, String fragment, List<String> inputs,
                       List<BufferDecl> buffers, int[] groups, String output, float[] params,
                       boolean enabled) {
            List<String> outs = (output != null && !output.isBlank()) ? List.of(output) : List.of();
            return new Pass(name, type, vertex, fragment, inputs, buffers, groups, output,
                outs, BlendSpec.DISABLED, true, params, enabled);
        }

        static Pass of(String name, String type, String vertex, String fragment, List<String> inputs,
                       List<BufferDecl> buffers, int[] groups, String output, List<String> outputs,
                       BlendSpec blend, boolean flipOutputs, float[] params, boolean enabled) {
            return new Pass(name, type, vertex, fragment, inputs, buffers, groups, output,
                outputs, blend, flipOutputs, params, enabled);
        }
    }

    /** fx:N 中间缓冲的格式、分辨率缩放与帧首清屏配置。 */
    @Environment(EnvType.CLIENT)
    public record BufferSpec(String format, float scaleX, float scaleY, boolean clear,
                             float[] clearColor) {
        public static final BufferSpec DEFAULT =
            new BufferSpec("RGBA16F", 1.0f, 1.0f, false, new float[]{0.0f, 0.0f, 0.0f, 0.0f});

        public BufferSpec {
            format = (format == null || format.isBlank()) ? "RGBA16F" : format;
            scaleX = scaleX > 0.0f ? scaleX : 1.0f;
            scaleY = scaleY > 0.0f ? scaleY : 1.0f;
            clearColor = (clearColor != null && clearColor.length >= 4)
                ? clearColor.clone()
                : new float[]{0.0f, 0.0f, 0.0f, 0.0f};
        }
    }

    /** 可选混合状态（对应 D3D12 BlendFactor / BlendOp ordinal）。 */
    @Environment(EnvType.CLIENT)
    public record BlendSpec(boolean enabled, int srcColor, int dstColor, int colorOp,
                            int srcAlpha, int dstAlpha, int alphaOp) {
        public static final BlendSpec DISABLED = new BlendSpec(false, 0, 0, 0, 0, 0, 0);
    }

    /**
     * 结构化缓冲（SSBO）声明。
     *
     * <p>渲染器按 {@code stride × count} 分配一块 {@code Dx12GpuBuffer}；
     * {@code access = "srv"} 对应 HLSL 的 {@code StructuredBuffer<T>}，
     * {@code access = "uav"} 对应 {@code RWStructuredBuffer<T>}。
     * 每类按声明顺序从 {@code t0} / {@code u0} 起编号。
     */
    @Environment(EnvType.CLIENT)
    public record BufferDecl(String name, int stride, int count, boolean unordered) {
        static BufferDecl parse(JsonObject json) {
            return ShaderPackManifestParser.parseBufferDecl(json);
        }

        /** 字节数（不低于 4，D3D12 结构化缓冲 stride 必须 4 字节对齐）。 */
        public long byteSize() {
            return (long) this.stride * this.count;
        }
    }
}
