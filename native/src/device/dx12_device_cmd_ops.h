#pragma once
// Async renderer, global queue fence, copy/clear/render pass, query pool, format API.
// Included via dx12_device.h umbrella header.

namespace dx12mc {

// ---------------------------------------------------------------------------
// P33 async：独立 C++ 渲染线程（渲染工作从主线程剥离）
// ---------------------------------------------------------------------------
//
// 架构：独立的 C++ 渲染线程负责 GPU 同步（acquire/present/fence wait），
// 主线程只负责 push 绘制命令，不阻塞等 GPU。
//
// 四阶段状态机（通过 Windows events 协调）：
//   1. BEGIN_FRAME      — 主线程发信号，请求开始新帧
//   2. RECORDING_READY  — 渲染线程发信号，告知 GPU 已就绪，可以 push 命令
//   3. COMMANDS_READY   — 主线程发信号，所有绘制命令已入队
//   4. SUBMIT_DONE      — 渲染线程发信号，命令已提交，回到步骤 1
// ---------------------------------------------------------------------------
bool initAsyncRenderer(UINT workerCount);
void destroyAsyncRenderer();
// 等待渲染线程完成当前帧（不销毁线程，仅同步到 gEvtSubmitDone 触发后）
void waitForRenderThreadSubmit();
// P48（多帧飞行）：等待所有已提交帧完成 Present。acquireSurface 在真正调用
// GetCurrentBackBufferIndex 之前必须调用它——Present 未完成时 index 不会轮转，
// 提前 acquire 会拿到同一个 back buffer（两帧写同一处 → 闪帧/撕裂）。
// 正常情况（主线程录制耗时 ≫ 渲染线程 Present 耗时）返回 0ms。
void waitForPendingPresents();
// Pipelined variant: allow up to maxInFlight presents in flight (clamped to swapchain buffer count).
void waitForPendingPresentsBounded(UINT maxInFlight);
// 在队列上信号一个新的全局 fence 并返回其值。DLSS-G 一次 Present 多帧后，
// 用同一个 fence 标记所有被使用的 back buffer（surfacePresentFences）。
UINT64 signalQueueFence();
// 非阻塞：请求渲染线程开始下一帧。返回 true 表示成功排队，false 表示正在处理上一帧。
bool asyncRenderBeginFrame(CommandContext* ctx, std::string& err);
// 阻塞：等到本帧提交完成（或超时 ms）。
bool asyncRenderWaitComplete(CommandContext* ctx, UINT64 timeoutMs, std::string& err);
// 非阻塞：查询渲染线程是否已到达 "recording ready" 阶段。
bool asyncRenderIsRecordingReady(CommandContext* ctx);
// 阻塞：等待渲染线程到达 "recording ready" 阶段（超时 ms）。
// 取代 Java 侧 Thread.sleep(1) 轮询：消除每帧 ~1ms 的调度器休眠开销。
bool asyncRenderWaitRecordingReady(CommandContext* ctx, UINT64 timeoutMs);
// 主线程通知渲染线程：所有命令已入队（设置 gEvtCommandsReady）。
void asyncSendCommandsReady(CommandContext* ctx);
// 主动清除 gAsyncRenderCtx（供 Java 侧超时降级时同步调用）。
void clearAsyncRenderCtx();
// Boost calling thread to THREAD_PRIORITY_ABOVE_NORMAL + dynamic MMCSS "Games" once per thread.
void boostCurrentThreadMmcss(const char* role);
// 查询命令列表是否已打开。
bool isListOpen(CommandContext* ctx);

// P33 async：当前帧使用的 drawHeap 段号（= fenceValue % kDrawHeapSections）。
// 与 beginCommandListWithWait 中 drawHeapSlotBase 的段号一致；Java 侧据此把
// worker 的 (frameSlot, worker) 描述符区域对齐到同一段，避免与同步 ring 重叠。
UINT currentDrawFrameSlot(CommandContext* ctx);
// P33 async: descriptor count for the 4 main frame sections of drawHeap
// (excludes blitSrv and GPU-native bindless heaps appended after the main sections).
UINT asyncDrawHeapSize();

// ---------------------------------------------------------------------------
// 全局队列 fence（P6 fence token；对应官方共享 encoder 的 submit index）
// ---------------------------------------------------------------------------
// 当前全局队列 fence 值（Java 侧 createFence 记录用：目标 = 当前值 + 1，
// 下一次任意 ctx 的提交完成后达成——官方语义"共享 encoder 的下一次 submit"）。
UINT64 currentQueueFenceValue();
// 等待全局队列 fence 达到 value（createFence token 的 awaitCompletion 用；
// 等待对象是设备级 queueFence，而非 per-ctx fence）。
bool waitForQueueFenceValue(UINT64 value, UINT64 timeoutNs, std::string& err);

// 立即读 GPU 时间戳（等价官方 getTimestampNow：临时 query + 提交 + 读回）。
long long getTimestampNow(CommandContext* ctx, std::string& err);

// ---------------------------------------------------------------------------
// 命令录制（P3）：copy / clear / render pass / timestamp
// ---------------------------------------------------------------------------
// buffer -> buffer 拷贝（CopyBufferRegion）。
bool copyBufferToBuffer(CommandContext* ctx, Dx12Object* src, long long srcOffset,
    Dx12Object* dst, long long dstOffset, long long size, std::string& err);

// 状态追踪的纹理过渡：把 tex 过渡到 to（以本 command list 已跟踪状态为准，
// 绝不回退 COMMON——decay 由命令列表完成时隐式处理）。blitSurface 也要用它
// 把渲染后的源纹理过渡到 COPY_SOURCE。
void transitionTextureTo(CommandContext* ctx, Dx12Object* tex,
    D3D12_RESOURCE_STATES to);

// 状态追踪的 buffer 过渡（同上，初始锚点 = initialStateFor(heapType)）。
// 异步路径在主列表上为 bundle 批量预过渡 CBV/SRV 资源时复用。
void transitionBufferTo(CommandContext* ctx, Dx12Object* buf,
    D3D12_RESOURCE_STATES to);

// 底层过渡：直接接受 ID3D12Resource*，用于 swapchain back buffer 等
// 不在 Dx12Object 包装中的资源。blitSurface 用它跟踪 back buffer 状态。
void transitionTo(CommandContext* ctx, ID3D12Resource* res,
    D3D12_RESOURCE_STATES fromInitial, D3D12_RESOURCE_STATES to);

// clear 颜色纹理（整纹理，RENDER_ATTACHMENT）。
bool clearColorTexture(CommandContext* ctx, Dx12Object* tex,
    float r, float g, float b, float a, std::string& err);
// clear 深度纹理（整纹理）。
bool clearDepthTexture(CommandContext* ctx, Dx12Object* tex, double depth,
    std::string& err);

// clear 颜色纹理矩形区域（P3b fix：GuiItemAtlas 槽位 STALE 重绘前只清该槽位。
// 原简化实现忽略 region 整图清空，滚动时会把其它槽位已烘好的物品图标一并抹掉，
// 翻页回来后这些区域不再触发重绘 → 物品消失）。
bool clearColorTextureRegion(CommandContext* ctx, Dx12Object* tex,
    float r, float g, float b, float a, int x, int y, int w, int h,
    std::string& err);
// clear 深度纹理矩形区域（同上）。
bool clearDepthTextureRegion(CommandContext* ctx, Dx12Object* tex, double depth,
    int x, int y, int w, int h, std::string& err);

// ---------------------------------------------------------------------------
// 纹理拷贝（P3）：CopyTextureRegion 系列
// ---------------------------------------------------------------------------
// staging/通用 buffer -> texture 子区域（writeToTexture / copyBufferToTexture）。
// srcWidth/srcHeight 为源 buffer 的行宽/行高（texel），用于 footprint 计算；
// w/h 为实际拷贝尺寸。
bool copyBufferToTexture(CommandContext* ctx, Dx12Object* srcBuf, long long srcOffset,
    int srcWidth, int srcHeight, Dx12Object* dstTex, int mip, int layer,
    int dstX, int dstY, int w, int h, std::string& err);

// texture 子区域 -> readback buffer（copyTextureToBuffer）。
bool copyTextureToBuffer(CommandContext* ctx, Dx12Object* srcTex, int mip, int layer,
    int srcX, int srcY, int w, int h, Dx12Object* dstBuf, long long dstOffset,
    std::string& err);

// texture -> texture 子区域（copyTextureToTexture）。
bool copyTextureToTexture(CommandContext* ctx, Dx12Object* srcTex, Dx12Object* dstTex,
    int mip, int layer, int srcX, int srcY, int dstX, int dstY, int w, int h,
    std::string& err);

// 设备 timestamp 频率（GetTimestampFrequency；0 = 未知/未初始化）。
unsigned long long getTimestampFrequency();

// 渲染 pass 生命周期（P3：OMSetRenderTargets + viewport/scissor + clear；
// draw 命令录制依赖 P4 pipeline）。
//   colorViews      ：颜色纹理数组（允许空指针占位，对应 withUnusedColorAttachment）
//   colorMips       ：每附件要绑定的 mip slice（长度 colorCount；可为 null=0。
//                     官方 TextureAtlas 对 mipViews[level] 逐级发起 render pass 写
//                     各 mip —— 原 RTV 恒绑 mip0 使 1+ 级图集内容从未写入：远处/大
//                     LOD 采样到未初始化 mip → 黑色方块、4px 模糊块等）
//   colorClearFlags ：0=保留(Load)，1=clear（对应 clearValue 存在）
//   clearColors     ：每附件 4 个 float（r,g,b,a），长度 colorCount*4
//   depthView       ：深度纹理（可为空）
//   depthMip        ：深度附件绑定的 mip slice（默认 0）
//   depthClearFlag  ：0=Load，1=clear
//   depthClearValue ：深度清除值
//   x/y/w/h         ：renderArea
bool beginRenderPass(CommandContext* ctx, Dx12Object* const* colorViews,
    int colorCount, const int* colorMips, const int* colorClearFlags,
    const float* clearColors,
    Dx12Object* depthView, int depthMip, int depthClearFlag, double depthClearValue,
    int x, int y, int w, int h, std::string& err);
bool endRenderPass(CommandContext* ctx, std::string& err);
bool flushPendingEndRenderPass(CommandContext* ctx, std::string& err);
void clearLazyPassState(CommandContext* ctx);

// ---------------------------------------------------------------------------
// Timestamp query pool（P3）
// ---------------------------------------------------------------------------
struct QueryPool {
    ComPtr<ID3D12QueryHeap> heap;
    int size = 0;
};

QueryPool* createQueryPool(int size, std::string& err);
void destroyQueryPool(QueryPool* pool);
// 录制 EndQuery(TIMESTAMP) 到 pool[index]。
bool writeTimestampToPool(CommandContext* ctx, QueryPool* pool, int index,
    std::string& err);
// 阻塞读回单个/多个 timestamp（等待 GPU 完成）。
bool readQueryValue(QueryPool* pool, int index, long long& out, std::string& err);
bool readQueryValues(QueryPool* pool, int start, int count, long long* out,
    std::string& err);

// ---------------------------------------------------------------------------
// 格式映射（官方 GpuFormat 枚举值 -> DXGI_FORMAT）
// ---------------------------------------------------------------------------
DXGI_FORMAT toDxgiFormat(int gpuFormat);
// 顶点输入布局专用：RGB32_* 用精确的三分量格式（R32G32B32_*，DXGI 合法
// 输入格式；纹理用的 toDxgiFormat 会把 RGB32 加宽成 RGBA32，输入布局不能加宽）。
DXGI_FORMAT toDxgiVertexFormat(int gpuFormat);

}  // namespace dx12mc
