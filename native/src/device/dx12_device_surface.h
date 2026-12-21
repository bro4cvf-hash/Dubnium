#pragma once
// Swapchain surface, present, readback, adapter enumeration, and drawHeap API.
// Included via dx12_device.h umbrella header.

namespace dx12mc {

// ---------------------------------------------------------------------------
// Surface（P5）：DXGI swapchain（镜像官方 VulkanGpuSurface）。
// PresentMode 序数 = 官方枚举 ordinal：IMMEDIATE=0, MAILBOX=1, FIFO=2,
// FIFO_RELAXED=3。DXGI FLIP 模型支持 {0, 2, 3}（MAILBOX 无直接对应）。
// ---------------------------------------------------------------------------
// DLSS-G / 自研帧生成：每个真实帧最多额外生成 5 帧，加上真实帧共 6 次 Present，
// 因此 swapchain 至少需要 6 个 back buffer，避免同一真实帧内复用尚未上屏的 buffer。
constexpr UINT kSurfaceBufferCount = 6;  // 镜像官方 minImageCount max(3, min)

struct Dx12Surface {
    ComPtr<IDXGISwapChain3> swapChain;
    uintptr_t hwnd = 0;   // 重建 swapchain 时需要；ResizeBuffers 失败时销毁重建用
    UINT width = 1;
    UINT height = 1;
    DXGI_FORMAT format = DXGI_FORMAT_R8G8B8A8_UNORM;
    DXGI_FORMAT bbFormat = DXGI_FORMAT_UNKNOWN;
    UINT16 bbMipLevels = 0;
    UINT16 bbSampleCount = 0;
    int presentMode = 2;               // 默认 FIFO
    int currentImageIndex = -1;        // 最近 acquire 的 back buffer（主线程拥有）
    // asyncSendCommandsReady 在通知渲染线程前快照 currentImageIndex 到此处并清为 -1，
    // 使 DX12_MAX_PRESENT_INFLIGHT=1 下主线程与渲染线程不再竞争 currentImageIndex。
    std::atomic<int> pendingPresentIndex{-1};
    // Single-owner DXGI backbuffer index cache: updated ONLY by the swapchain owner
    // thread (configureSurface while drained, or immediately after Present() returns).
    // Main thread consumes this in acquireSurfaceImpl when async render thread is active
    // so IDXGISwapChain3::GetCurrentBackBufferIndex() never races with Present().
    std::atomic<int> cachedNextBackBufferIndex{-1};
    // Multi-present-in-flight (MPI > 1) prediction: main thread advances modulo
    // kSurfaceBufferCount so acquire never collapses back to waitForPendingPresents(0).
    // Render thread verifies actual GetCurrentBackBufferIndex() after every Present()
    // and raises bbIndexMismatch to force a one-frame drain + resync if needed.
    std::atomic<int> predictedBbIdx{-1};
    std::atomic<bool> bbIndexMismatch{false};
    // P6 诊断：最近一次 blit 写入的 back buffer 下标。present 后 currentImageIndex
    // 被重置为 -1（防 ResizeBuffers 误判），而 readback 需要读"本帧已 blit 的
    // buffer"才能看到真实画面——用 GetCurrentBackBufferIndex() 兜底会读到下一帧
    // 尚未写入的 buffer（全 0 假黑屏）。blit 成功时记录此处。
    int lastBlitIndex = -1;
    bool suboptimal = false;
    // P65：实际创建的 swapchain 是否带 DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING（tier1 成功）。
    // 仅当为 true 时才能在 Present 时传 DXGI_PRESENT_ALLOW_TEARING，否则 Present
    // 返回 DXGI_ERROR_INVALID_CALL。窗口/全屏切换可能重建 swapchain，故每次创建后更新。
    bool allowTearing = false;
    // Optional DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT (env DX12_WAITABLE_SWAPCHAIN=1).
    bool waitableObjectEnabled = false;
    HANDLE frameLatencyWaitableObject = nullptr;
    // P33 fallback：CreateSwapChainForHwnd 被拒（E_ACCESSDENIED 0x80070005，见
    // Issue #11）时改用 CreateSwapChainForComposition + DirectComposition 呈现。
    // compositionMode=true 时 swapChain 由 CreateSwapChainForComposition 创建，
    // 画面经 dcompVisual 合成到窗口；此时不支持 ALLOW_TEARING。
    // 声明顺序保证析构时先释放 visual/target/device 再释放 swapChain。
    bool compositionMode = false;
    ComPtr<IDCompositionDevice> dcompDevice;
    ComPtr<IDCompositionTarget> dcompTarget;
    ComPtr<IDCompositionVisual> dcompVisual;
    std::vector<ComPtr<ID3D12Resource>> backBuffers;
    std::vector<D3D12_CPU_DESCRIPTOR_HANDLE> rtvHandles;  // 由 rtvHeap 分配
    // P18：per-backbuffer fence 值。submitCommandList / renderThread 记录本帧写入的 fence 值，
    // acquireSurface 据此判断重用的 back buffer 是否仍被 GPU 使用。
    // 定长原子数组避免多线程懒 resize 产生数据竞争。
    std::array<std::atomic<UINT64>, kSurfaceBufferCount> surfaceFences{};
    // P33 fix：per-surface present fence。渲染线程每次 presentSurface() 后递增并
    // signal 此 fence，确保 Display Controller 完成 flip 后再销毁 surface。
    // IMMEDIATE 模式 + FLIP_DISCARD 下 deviceWaitIdle 不等待 display controller，
    // 此 fence 填补该空档，避免 backbuffer 被 DWM/显示器读取时释放导致 CORRUPTION。
    std::array<std::atomic<UINT64>, kSurfaceBufferCount> surfacePresentFences{};
};

// P18：当前 active surface（单例，渲染线程访问）。submit 时写入 per-backbuffer fence。
extern Dx12Surface* gActiveSurface;
inline void setActiveSurface(Dx12Surface* s) { gActiveSurface = s; }
inline Dx12Surface* getActiveSurface() { return gActiveSurface; }
// P33：async 渲染线程 handle（供 destroySurface 在关闭渲染线程后等待 GPU 空闲使用）
extern std::thread gRenderThread;
// P33：渲染线程运行标志（供 destroySurface 判断是否需要等待线程退出）
extern std::atomic<bool> gRenderRunning;
// P33：当前正在处理的 ctx（nullptr = 无活动帧），供诊断读回函数检测 ASYNC 管道活跃。
extern std::atomic<CommandContext*> gAsyncRenderCtx;
// P33：本帧的 Present 是否已由渲染线程执行（true = Java 侧 present() 必须跳过，
// 否则会重复 Present：一个渲染完成的帧 + 一个未渲染的 back buffer 交替显示，
// 表现为窗口闪烁各种颜色）。由渲染线程 present 后置位，Java present() 消费后清位。
extern std::atomic<bool> gAsyncOwnsPresent;

// 从 rtvHeap 分配一个 RTV CPU 句柄（surface 的 back buffer 用）。
D3D12_CPU_DESCRIPTOR_HANDLE allocRtvHandle(std::string& err);

// 创建 swapchain（FLIP_DISCARD + ALLOW_TEARING，1x1 占位，configure 时 ResizeBuffers）。
Dx12Surface* createSurface(uintptr_t hwnd, std::string& err);
// 取该 surface 支持的 present modes（官方枚举序数数组，MAILBOX 不支持）。
std::vector<int> surfacePresentModes();
// ResizeBuffers + 重新取 back buffers + 重建 RTV。
bool configureSurface(Dx12Surface* s, int width, int height, int presentMode,
    std::string& err);
// 获取当前 back buffer index（DXGI FLIP 模型下 Present 内部同步）。
bool acquireSurface(Dx12Surface* s, std::string& err);
// 帧生成内部使用：与 acquireSurface 相同，但跳过 waitForPendingPresents——
// 调用点位于渲染线程的 present 尾部，此时本帧尚未计入 gPresentedFrames，
// 若等待会自我阻塞到超时。
bool acquireSurfaceForFrameGen(Dx12Surface* s, std::string& err);
// 录制 blit（源纹理 -> back buffer）：在 command list 录制状态下调用；
// 源与目标格式须一致（RGBA8/BGRA8 族可直接拷贝）。返回 false 表示未录制。
bool blitSurface(CommandContext* ctx, Dx12Surface* s, Dx12Object* srcTex,
    std::string& err);
// Present(interval, flags)：FIFO=Present(1,0)；IMMEDIATE=Present(0,0)；
// FIFO_RELAXED=Present(1,ALLOW_TEARING)。
// overrideImageIndex >= 0 时由异步渲染线程传入 snapshotted 的 back buffer 下标，
// presentSurfaceInternal 不修改 s->currentImageIndex（由主线程独占）。
void presentSurface(Dx12Surface* s, int overrideImageIndex = -1);
// 帧生成专用：插值帧立刻上屏（syncInterval=0，允许 tearing 时带 ALLOW_TEARING），
// 避免每个真实帧占用两个垂直同步周期导致帧率减半。
void presentSurfaceInterpolated(Dx12Surface* s);
// 自研/DLSS-G 帧生成的 Present 节拍器：把本周期 totalPresents 张图均匀铺在
// 实测真实帧间隔内，避免所有中间帧在同一瞬间连续 Present 造成撕裂/闪烁。
void beginFrameGenPacing(int totalPresents);
void paceFrameGenPresent(int index);
// 实际上屏帧计数（包含真实帧与帧生成插值帧），供 F3 / Sodium 统计生成帧。
void getPresentedFrameStats(uint64_t& totalPresented, uint64_t& generatedPresented);
void destroySurface(Dx12Surface* s);
// 仅清理表面，不调用 deviceWaitIdle（供 C++ 内部调用，在 render thread 已停止后使用）
void destroySurfaceNoWaitIdle(Dx12Surface* s);
// P6 诊断：把当前 back buffer 读回 CPU 并打印 3x3 采样点 RGBA（每 ~60 帧调用
// 一次，内部先等 GPU 空闲；用于确认画面实际颜色/内容——纯色=渲染未生效）。
bool readbackSurfacePixels(Dx12Surface* s, std::string& err);
// 返回当前 acquire 的 back buffer 原始 ID3D12Resource 指针（uintptr_t），
// 供 Java 侧直接用于 blit 源或 readback（避免使用缓存的旧 lastColorTextureHandle）。
uintptr_t getBackBufferHandle(Dx12Surface* s);
// 返回当前 command context 的渲染 pass 中第一个活跃颜色附件的纹理句柄；
// 若不在渲染 pass 中则返回 0。用于替代缓存的 lastColorTextureHandle，
// 避免 resize 后句柄指向旧纹理的问题。
uintptr_t getActiveColorTextureHandle(CommandContext* ctx);
// P6 诊断：读回任意纹理 3x3 采样点 RGBA（tag 标注来源，如 blit 源=渲染目标，
// 用于区分 draw 未写入 vs blit 丢失）。
void dbgReadbackTexturePixels(Dx12Object* tex, const char* tag);
// P6 诊断：把 RGBA8 像素数据保存为 BMP 文件（32bpp，覆盖写当前工作目录
// dx12_dump_<tag>.bmp）并在日志打印 ASCII 缩略图（亮度字符 + 色相字母）。
// 用于把画面完整可视化，定位 GUI 元素绘制目标是否与 blit 源一致。
void dbgDumpPixelsToFile(const uint8_t* rgba, UINT w, UINT h, UINT64 pitch,
    const char* tag);
// P6 诊断：读回 buffer 内容（前若干 float + hex），UPLOAD 直接 Map、DEFAULT 经
// readback staging；用于确认顶点/UBO 数据是否真正写入 GPU 资源。
void dbgReadbackBufferBytes(Dx12Object* buf, long long offset, int len, const char* tag);

// 阻塞等待 GPU 队列上所有已提交命令执行完成（销毁 swapchain/设备前调用，
// 避免 backbuffer 等资源在被 GPU 使用时释放导致 DXGI_ERROR_DEVICE_REMOVED）。
bool deviceWaitIdle(std::string& err);

// 自检：创建 texture/buffer/sampler/view 各一，验证资源层可用后销毁。
// 返回描述字符串（成功/失败明细）。
std::string runResourceSelfTest();

// 枚举所有 D3D12 适配器，返回 JSON 数组字符串：
// [{"name":"...","luid":0x...,"vid":0x...,"did":0x...,"vram_gb":N,...},...]
std::string enumerateAdaptersJson();

// ---------------------------------------------------------------------------
// Note: Wave 2 GPU-native engine drawHeap partitions (kGpu*DescCount, 8,864
// descriptors) and gpu*DescBase() helpers have been reclaimed. All 7
// dx12_gpu_* engines now use dx12_scene's single global bindlessHeap.
// ---------------------------------------------------------------------------

D3D12_CPU_DESCRIPTOR_HANDLE drawHeapCpuAt(UINT absSlot);
D3D12_GPU_DESCRIPTOR_HANDLE drawHeapGpuAt(UINT absSlot);
// Binds gCtx.drawHeap only if not already bound on ctx->commandList.
bool ensureDrawHeapBound(CommandContext* ctx);

std::string deviceStatusTextForLog();

}  // namespace dx12mc
