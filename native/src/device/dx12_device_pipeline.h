#pragma once
// Graphics/compute/blit pipeline structs and draw recording API.
// Included via dx12_device.h umbrella header.

namespace dx12mc {

// ---------------------------------------------------------------------------
// 图形管线（P4）：D3DCompile(vs_5_1/ps_5_1) + root signature + 双 PSO
// ---------------------------------------------------------------------------
struct Dx12Pipeline {
    ComPtr<ID3D12RootSignature> rootSignature;
    ComPtr<ID3D12PipelineState> withDepth;     // 总是创建；DSV=D32_FLOAT（镜像官方 depthAttachmentFormat=126）
    ComPtr<ID3D12PipelineState> withoutDepth;  // 仅 depthState==null 时创建；DSV=UNKNOWN
    int topology = 4;  // MC PrimitiveTopology ordinal（setPipeline 时 IASetPrimitiveTopology 用）
    // P6：per-slot 修正 stride（由 inputElements 实际格式推算，覆盖 Java 侧 getVertexSize() 的错误值）
    std::unordered_map<int, UINT> vertexStrides;
    // Wave 2B: flat array mirror for O(1) lookup without hashing on every setVertexBuffer.
    UINT vertexStrideFlat[16] = {};
    bool hasVertexStride[16] = {};
    // Wave 4A: per-pipeline lazy CommandSignature cache for per-draw root CBV + DrawIndexed.
    static constexpr UINT kMaxCbvIndirectRoots = 8;
    ComPtr<ID3D12CommandSignature> cmdSigIndexedCbv[kMaxCbvIndirectRoots];
};

// Java 侧 dx12CreateGraphicsPipeline 的 desc 解析产物（字段语义见 Dx12Native Javadoc）。
struct PipelineDesc {
    struct ColorTarget {
        int format = 0;            // GpuFormat ordinal；-1 = 未使用槽位
        uint8_t writeMask = 0;
        bool blendEnabled = false;
        uint8_t srcColor = 0, dstColor = 0, colorOp = 0;
        uint8_t srcAlpha = 0, dstAlpha = 0, alphaOp = 0;
    };
    struct InputElement {
        int location = 0, binding = 0, format = 0;
        int offset = 0, stride = 0, stepRate = 0;
        std::string semanticName;  // HLSL 声明的语义名（如 "POSITION"、"TEXCOORD0"）；空串则回退到 "TEXCOORD"
    };
    struct Binding {
        // 0=CBV，1=SRV+static sampler，2=SRV(texel)，3=SRV+linear/CLAMP，
        // 4=SRV+point/mip-linear，5=UAV（结构化缓冲 / SSBO）
        uint8_t type = 0;
        uint8_t reg = 0;
    };

    std::vector<uint8_t> vsBytes;  // HLSL 源码（vs_5_1 编译）
    std::vector<uint8_t> psBytes;  // HLSL 源码（ps_5_1 编译）
    int colorCount = 0;
    std::vector<ColorTarget> colorTargets;
    bool hasDepth = false;
    int depthFormat = 0;
    bool depthWrite = false;
    int depthCompareOp = 0;
    float depthBiasScaleFactor = 0.0f;
    float depthBiasConstant = 0.0f;
    int topology = 0;       // PrimitiveTopology ordinal
    bool cullEnabled = false;
    int polygonMode = 0;    // PolygonMode ordinal（0=FILL, 1=WIREFRAME）
    std::vector<InputElement> inputElements;
    std::vector<Binding> bindings;  // 按 shader 声明顺序（register = 序号）
};

// 创建管线（D3DCompile + root signature + 双 PSO）；失败返回 nullptr + err。
Dx12Pipeline* createGraphicsPipeline(const PipelineDesc& desc, std::string& err);
void destroyPipeline(Dx12Pipeline* pipeline);

// ---------------------------------------------------------------------------
// P69: compute 管线（供 LOD 网格在 GPU 侧生成）
//
// 根签名固定为两个参数：
//   b0  = 32bit root constants（constCount 个 DWORD，constCount == 0 时省略）
//   t0..t{srvCount-1} / u0..u{uavCount-1} 合并在同一张描述符表里
// 描述符堆按命令列表在飞槽位（3 路 ring）划分，每次 dispatch 覆写自己那段，
// 不会与另外两帧在飞行中的描述符冲突。
// ---------------------------------------------------------------------------
// Java 侧未占用的 GpuBuffer.USAGE_* 位：buffer 需带
// D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS 才能作 UAV。
constexpr int kBufferUsageUav = 1024;

struct Dx12ComputePipeline {
    static constexpr UINT kRingSlots = 3;
    static constexpr UINT kDispatchesPerSlot = 32;
    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12PipelineState> pso;
    ComPtr<ID3D12DescriptorHeap> heap;  // SHADER_VISIBLE，kRingSlots * kDispatchesPerSlot 段
    UINT inc = 0;
    int srvCount = 0;
    int uavCount = 0;
    int constCount = 0;
    UINT64 slotLastFence[kRingSlots] = {0, 0, 0};
    UINT slotCursor[kRingSlots] = {0, 0, 0};
};

// csSource：完整 HLSL 源码（entry = main，target = cs_5_1）。
Dx12ComputePipeline* createComputePipeline(const void* csSource, int csLen,
    int srvCount, int uavCount, int constCount, std::string& err);
void destroyComputePipeline(Dx12ComputePipeline* pipeline);

// buffer 视图（结构化缓冲）。offset/count 以元素为单位，stride = 元素字节数。
// view 非空时：SRV 槽位改为纹理 SRV（复制已有 view 的描述符并切到 SRV 状态），
// UAV 槽位改为 RWTexture2D UAV（对 sourceTexture 建 UAV 并切到 UAV 状态）；
// 此时 buffer/count/stride 忽略，UAV 纹理的 offset 用作 MipSlice。
struct ComputeBinding {
    Dx12Object* buffer = nullptr;
    long long offset = 0;
    long long count = 0;
    int stride = 0;
    Dx12Object* view = nullptr;
};

// 一次 compute dispatch：写本帧 ring 段的描述符 → 状态过渡 → 设置根签名/PSO/
// 常量/描述符表 → Dispatch → 恢复图形描述符堆（避免污染后续 draw）。
bool dispatchCompute(CommandContext* ctx, Dx12ComputePipeline* pipeline,
    const int* constants, int constCount, const ComputeBinding* srvs, int srvCount,
    const ComputeBinding* uavs, int uavCount, int groupX, int groupY, int groupZ,
    std::string& err);

// ---------------------------------------------------------------------------
// P22: Blit 管线（全屏四边形绘制，绕过 CopyTextureRegion 格式不兼容问题）
// 源纹理（R32G32B32A32_FLOAT 等）→ backbuffer（R8G8B8A8_UNORM），由 GPU
// 光栅器自动做格式转换，无需手动 resolve。
// ---------------------------------------------------------------------------
struct BlitPipeline {
    ComPtr<ID3D12RootSignature> rootSig;       // SRV(t0) + sampler(s0) + 根常量 b0(8 floats)
    ComPtr<ID3D12PipelineState> pso;           // 纯双线性采样（noDepth, noBlend, noCull）
    ComPtr<ID3D12PipelineState> psoSharpen;    // CAS 锐化上采样
    ComPtr<ID3D12PipelineState> psoFsrEasu;    // FSR 1.0 EASU 边缘自适应空间上采样
    ComPtr<ID3D12PipelineState> psoFsrRcas;    // FSR 1.0 RCAS 鲁棒对比度自适应锐化
    ComPtr<ID3D12Resource> vertBuf;            // 4 vertices, R32G32 + R32G32
    ComPtr<ID3D12Resource> idxBuf;             // 6 indices, R16_UINT
    D3D12_VERTEX_BUFFER_VIEW vbView{};
    D3D12_INDEX_BUFFER_VIEW ibView{};
    // FSR 1.0 双通道中间纹理（EASU -> fsrTemp -> RCAS -> backbuffer），随 BlitPipeline 自动释放
    mutable ComPtr<ID3D12Resource> fsrTemp;
    mutable ComPtr<ID3D12DescriptorHeap> fsrTempRtvHeap;
    mutable D3D12_CPU_DESCRIPTOR_HANDLE fsrTempRtv{};
    mutable UINT fsrTempW = 0;
    mutable UINT fsrTempH = 0;
    mutable DXGI_FORMAT fsrTempFmt = DXGI_FORMAT_UNKNOWN;
};

// 上采样配置（渲染缩放后的 blit 使用）：
//   mode      0 = 双线性（默认）, 1 = CAS 锐化, 2 = FSR 1.0 (EASU + RCAS)
//   sharpness 0..1 锐化强度（mode=1 或 mode=2 生效）
void setBlitUpscaleParams(int mode, float sharpness);
void getBlitUpscaleParams(int& mode, float& sharpness);

// 帧生成配置（自研帧间插值：真实帧前先 present N 张 prev/cur 的混合帧）：
//   mode   0 = 关闭（默认）, 1 = 开启
//   weight 0..1 混合权重（越大越靠近当前真实帧）
//   frames 每个真实帧额外生成的帧数（1..5，即 2x..6x）
void setFrameGenParams(int mode, float weight, int frames);
void getFrameGenParams(int& mode, float& weight, int& frames);

// 懒初始化 blit 管线（线程安全：第一次调用创建，后续直接返回）。
void initBlitPipeline(std::string& err);
const BlitPipeline* getBlitPipeline();
// P22: 在 srvHeap 为 srcTex 分配 SRV 槽位并设置根描述符表（srvGpu 已绑定）。
// 调用方无需关心 srvHeap 内部细节。
bool blitBindSourceTexture(CommandContext* ctx, Dx12Object* srcTex,
    ID3D12GraphicsCommandList* cmd, std::string& err);
// P67：把裸 ID3D12Resource（如 DXR 输出纹理）绑定到 blit 管线的 t0。
// 与 blitBindSourceTexture 的区别：不做状态过渡（调用方保证已是 SRV 状态）。
bool blitBindRawTextureSRV(CommandContext* ctx, ID3D12Resource* res,
    ID3D12GraphicsCommandList* cmd, std::string& err);
// 执行 blit 全屏四边形绘制（双线性 / CAS / FSR 1.0 EASU+RCAS）。
// 调用方保证 dst 已处于 RENDER_TARGET，且 srcTex/rawSrc 已处于 PIXEL_SHADER_RESOURCE。
bool blitDrawUpscale(CommandContext* ctx, const BlitPipeline* bp,
    ID3D12GraphicsCommandList* cmd, Dx12Object* srcTex, ID3D12Resource* rawSrc,
    D3D12_CPU_DESCRIPTOR_HANDLE dstRtv, UINT dstW, UINT dstH,
    bool allowCustomUpscale, int upscaleMode, float upscaleSharpness,
    std::string& err);

// ---------------------------------------------------------------------------
// Draw 命令录制（P6）：渲染 pass 内的 draw 全链路。
// 对应官方 VulkanRenderPass：setPipeline / bindTexture / setUniform /
// enableScissor / setVertexBuffer / setIndexBuffer / drawIndexed / draw /
// multiDraw* / drawIndexedIndirect / drawIndirect。
// ---------------------------------------------------------------------------
// 绑定图形管线（hasDepth 决定用 withDepth / withoutDepth PSO）。
bool setPipeline(CommandContext* ctx, Dx12Pipeline* pipeline, bool hasDepth,
    std::string& err);
// RSSetScissorRects(1)（x,y,w,h）。
bool setScissor(CommandContext* ctx, int x, int y, int w, int h, std::string& err);
// IASetVertexBuffers：slot 0..15；stride 来自管线的 vertex format。
bool setVertexBuffer(CommandContext* ctx, int slot, Dx12Object* buffer,
    long long offset, int stride, std::string& err);
// IASetIndexBuffer（indexType：0=SHORT(R16_UINT)，1=INT(R32_UINT)）。
bool setIndexBuffer(CommandContext* ctx, Dx12Object* buffer, int indexType,
    std::string& err);
// 瞬时描述符绑定（对应官方 pushDescriptors）：
//   type 0 = CBV（buffer + offset + length，offset 须 256 对齐）
//   type 1 = SRV（复制 texture view 的现有描述符）
//   type 2 = SRV（texel buffer，按 texelFormat 建 Buffer SRV）
//   type 5 = UAV（结构化缓冲 SSBO，texelFormat = 元素字节数，length = 字节数）
//   type 6 = SRV（结构化缓冲 SSBO 只读，texelFormat = 元素字节数，length = 字节数）
struct DrawBinding {
    uint8_t type = 0;
    Dx12Object* buffer = nullptr;   // CBV / TEXEL / SSBO 的 buffer
    long long offset = 0;           // CBV offset / SSBO 起始字节
    long long length = 0;           // CBV length（内部向上取整 256）/ SSBO 总字节
    int texelFormat = 0;            // TEXEL SRV 的 GpuFormat ordinal / SSBO 元素字节数
    Dx12Object* view = nullptr;     // SAMPLED_IMAGE 的 texture view
};
// B（拆根签名）：CBV 走 root descriptor（SetGraphicsRootConstantBufferView，不占堆
// 槽位），SRV 与 UAV 分别写入本帧 drawHeap 瞬时槽位并
// SetGraphicsRootDescriptorTable(cbvCount) / (cbvCount + (srvCount > 0 ? 1 : 0))。
bool pushDescriptors(CommandContext* ctx, const std::vector<DrawBinding>& bindings,
    std::string& err);

bool drawIndexedInstanced(CommandContext* ctx, UINT indexCount, UINT instanceCount,
    INT startIndexLocation, INT baseVertexLocation, UINT startInstanceLocation,
    std::string& err);
// Combined fast-path: binds VB slot 0 + IB (with offset) + DrawIndexedInstanced in one call.
bool setDrawBuffersAndDrawIndexed(CommandContext* ctx,
    Dx12Object* vb, long long vbOffset, int vbStride,
    Dx12Object* ib, long long ibOffset, int indexType,
    UINT indexCount, INT firstIndex, INT baseVertex,
    UINT instanceCount, UINT firstInstance, std::string& err);
bool drawInstanced(CommandContext* ctx, UINT vertexCount, UINT instanceCount,
    UINT firstVertex, UINT startInstanceLocation, std::string& err);
// ExecuteIndirect（DrawIndexedInstanced / DrawInstanced command signature）。
bool drawIndexedIndirect(CommandContext* ctx, Dx12Object* commands, long long offset,
    UINT drawCount, std::string& err);
// 与 drawIndexedIndirect 相同，但实际绘制条数由 countBuffer 里的 uint 决定
// （GPU 可见性剔除后压实参数，主线程不回读）。对应 Vulkan 的
// vkCmdDrawIndexedIndirectCount / OpenGL 的 glMultiDrawElementsIndirectCount。
bool drawIndexedIndirectCount(CommandContext* ctx, Dx12Object* commands, long long offset,
    Dx12Object* countBuffer, long long countOffset, UINT maxCommandCount,
    std::string& err);
bool drawIndirect(CommandContext* ctx, Dx12Object* commands, long long offset,
    UINT drawCount, std::string& err);
// Wave 3A: ExecuteIndirect batch using persistent mapped UPLOAD ring (no barriers needed).
bool drawIndexedIndirectBatch(CommandContext* ctx,
    const int* indexCounts, const int* firstIndices, const int* baseVertices,
    int drawCount, int instanceCount, int firstInstance, std::string& err);
// Wave 3A: MultiDrawIndexed direct buffer (stride 3 ints: firstIndex, indexCount, baseVertex).
bool drawMultiIndexedDirect(CommandContext* ctx,
    const int* params3, int drawCount, int instanceCount, int firstInstance, std::string& err);
// Wave 4A: ExecuteIndirect batch with per-draw root CBV + DrawIndexed.
bool drawIndexedIndirectCbvBatch(CommandContext* ctx, UINT cbvRootIdx,
    Dx12Object* const* cbvBuffers, const long long* cbvOffsets,
    const int* indexCounts, const int* firstIndices, const int* baseVertices,
    int drawCount, int instanceCount, int firstInstance, std::string& err);

}  // namespace dx12mc
