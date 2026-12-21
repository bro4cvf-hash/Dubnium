#pragma once
// Core D3D12 types, logging, DeviceContext, Dx12Object, and device lifecycle API.
// Included via dx12_device.h umbrella header.

namespace dx12mc {

using Microsoft::WRL::ComPtr;

// P15: 日志分级 - ERROR/WARNING 始终输出；INFO/DEBUG 默认关闭，需 DX12_LOG_VERBOSE=1

enum class DbgLogLevel : int {
    ERR  = 0,
    WARN = 1,
    INFO = 2,
    DEBUG = 3,
};

// 毫秒时间戳（QPC），供诊断插桩打印精确阻塞点（渲染线程卡死排查用）。
double nowMs();

// 错误/警告（始终输出）
void dbgLog(const char* fmt, ...);
// 信息级别（默认关闭）
void dbgLogInfo(const char* fmt, ...);
// 调试级别（默认关闭）
void dbgLogDebug(const char* fmt, ...);
// 设置日志级别（0=ERR 1=WARN 2=INFO 3=DEBUG）
void setLogLevel(int level);
int getLogLevel();

// 高频调试宏：默认静默，DX12_LOG_VERBOSE=1 或编译时 DX12_DEBUG_VERBOSE 宏开启
#ifdef DX12_DEBUG_VERBOSE
#define DBG_LOG_DEBUG(...) dbgLogDebug(__VA_ARGS__)
#else
#define DBG_LOG_DEBUG(...) ((void)0)
#endif

// ---------------------------------------------------------------------------
// P22: 前向声明（DeviceContext 使用 std::unique_ptr<BlitPipeline>，需完整类型）
// ---------------------------------------------------------------------------
struct BlitPipeline;

// ---------------------------------------------------------------------------
// 设备上下文（进程内单例，Java 侧首次调用 dx12CreateDevice 时创建）
// ---------------------------------------------------------------------------
struct DeviceContext {
    ComPtr<ID3D12Device> device;

    ComPtr<ID3D12DescriptorHeap> srvHeap;      // SRV（SHADER_VISIBLE）
    // P6：SRV 的 CPU-only 镜像堆（非 SHADER_VISIBLE）。CopyDescriptorsSimple
    // 的源必须是 CPU-only 堆——texture view 的 cpuHandle 指向这里（供
    // pushDescriptors 复制到 drawHeap），srvHeap 的 GPU 句柄仍供直接绑定用。
    ComPtr<ID3D12DescriptorHeap> srvCpuHeap;
    ComPtr<ID3D12DescriptorHeap> rtvHeap;      // RTV（持久：surface backbuffer RTV）
    // P24 fix：帧级瞬态 RTV 专用堆。beginRenderPass/clearColorTexture 每帧从
    // 0 号槽复用，避免覆盖 rtvHeap 上持久化的 backbuffer RTV——曾致 blit 把
    // 颜色纹理当 RT 绑定（资源状态 0xC0 不是 RENDER_TARGET）→ 全程黑屏。
    ComPtr<ID3D12DescriptorHeap> frameRtvHeap; // 帧级瞬态 RTV（每帧从 0 复用）
    ComPtr<ID3D12DescriptorHeap> dsvHeap;      // DSV
    ComPtr<ID3D12DescriptorHeap> samplerHeap;  // Sampler（SHADER_VISIBLE）
    ComPtr<ID3D12DescriptorHeap> drawHeap;     // P6：每帧瞬时 CBV/SRV 描述符（SHADER_VISIBLE，ring x2）

    // P33 async：开启异步分区后，drawHeap 的每个帧段被划出一部分给 worker 分区，
    // 同步 ring 只允许使用每段起始的 syncRingReserve 个槽位。0 = 未开启异步分区
    // （同步 ring 可用整段 kDrawHeapPerFrame）。由 dx12AsyncDescriptorCreate 设置。
    UINT syncRingReserve = 0;

    // P6：ExecuteIndirect 用 command signature（DrawIndexedInstanced / DrawInstanced）
    ComPtr<ID3D12CommandSignature> cmdSigIndexed;
    ComPtr<ID3D12CommandSignature> cmdSigNonIndexed;

    UINT srvInc = 0, rtvInc = 0, dsvInc = 0, samplerInc = 0;
    UINT drawInc = 0;  // == srvInc（同属 CBV_SRV_UAV 堆类型）
    // Wave 2B: cached drawHeap start handles & capacity (avoid GetDesc/Get*Start per draw).
    D3D12_CPU_DESCRIPTOR_HANDLE drawHeapCpuStart{};
    D3D12_GPU_DESCRIPTOR_HANDLE drawHeapGpuStart{};
    UINT drawHeapCapacity = 0;

    std::string adapterName;
    ComPtr<IDXGIAdapter> adapter;  // 与 device 绑定的 DXGI adapter（用于 CreateDXGIFactoryForAdapter）
    LUID adapterLuid{};
    D3D_FEATURE_LEVEL featureLevel = D3D_FEATURE_LEVEL_11_0;
    UINT64 dedicatedVramBytes = 0;  // 专用显存字节数（核显/UMA 可能为 0 或较小）
    int resourceBindingTier = 0;    // D3D12_RESOURCE_BINDING_TIER (1/2/3)
    D3D12_RESOURCE_HEAP_TIER resourceHeapTier = D3D12_RESOURCE_HEAP_TIER_1;
    bool isUma = false;             // 统一内存架构（如核显）
    bool isHybridAdapter = false;   // MUXless 混合双显卡 dGPU（无直连 DXGI Output）
    // P66：DX12 Ultimate（FL 12_2）能力探测结果。仅用于诊断与后续光线追踪实验，
    // 现有渲染路径不依赖这些字段。
    ComPtr<ID3D12Device5> device5;  // DXR 入口（RaytracingTier >= 1.0 时非空）
    int raytracingTier = 0;         // 0=不支持, 10=DXR 1.0, 11=DXR 1.1
    int meshShaderTier = 0;         // 0=不支持, 1=Tier 1
    int vrsTier = 0;                // 0/1/2
    int samplerFeedbackTier = 0;    // 0/1
    UINT64 timestampFrequency = 0;  // 从 GetTimestampFrequency 获取（DeviceInfo.timestampPeriod 用）
    ComPtr<ID3D12CommandQueue> queue;   // 图形队列（提交命令用）

    // 全局队列 fence（P6 fence token）：官方 createCommandEncoder() 返回共享
    // encoder，createFence() 的语义是"下一次提交完成后完成"。vanilla 在一次性
    // encoder 上创建 fence token（queueFencedTask / StagedVertexBuffer endFrame /
    // MappableRingBuffer rotate），该 encoder 从不 submit——若用 per-ctx fence 则
    // 永不完成 → 渲染线程永久等待（waitFence: value=1 completed=0 黑屏冻结）。
    // 故用设备级队列 fence 复现官方语义：每次 ExecuteCommandLists 后 Signal
    // (queueFence, ++queueFenceValue)，createFence 目标 = 当前值 + 1。
    ComPtr<ID3D12Fence> queueFence;
    HANDLE queueFenceEvent = nullptr;   // waitForQueueFenceValue 用（每调用新建 event，不共享）
    std::atomic<UINT64> queueFenceValue{0}; // 每次 ExecuteCommandLists 后递增

    // Dedicated D3D12 COPY command queue for async staging->DEFAULT buffer uploads
    // (VulkanMod TransferQueue/UploadManager parity; toggle via DX12_COPY_QUEUE=0/1).
    static constexpr UINT kCopyQueueRingSize = 4;
    bool copyQueueEnabled = false;
    ComPtr<ID3D12CommandQueue> copyQueue;
    ComPtr<ID3D12CommandAllocator> copyAllocators[kCopyQueueRingSize];
    ComPtr<ID3D12GraphicsCommandList> copyCmdList;
    ComPtr<ID3D12Fence> copyFence;
    HANDLE copyFenceEvent = nullptr;
    std::atomic<UINT64> copyFenceValue{0};
    UINT64 copySlotFence[kCopyQueueRingSize] = {};
    UINT copyNextSlot = 0;
    std::mutex copyQueueMutex;

    // 诊断（调试层）：设备移除时 GetDeviceRemovedReason + InfoQueue 消息定位根因
    ComPtr<ID3D12InfoQueue> infoQueue;

    // P22: blit 全屏四边形管线（懒初始化，device 级单例）
    std::unique_ptr<BlitPipeline> blitPipeline;
};

// ---------------------------------------------------------------------------
// 资源对象（Java long 句柄 = Dx12Object*）
// ---------------------------------------------------------------------------
struct Dx12Object {
    enum class Kind { Texture, Buffer, Sampler, TextureView };

    Kind kind = Kind::Buffer;
    ComPtr<ID3D12Resource> resource;  // Texture / Buffer
    D3D12_CPU_DESCRIPTOR_HANDLE cpuHandle{};  // View / Sampler 的 CPU 句柄
    D3D12_GPU_DESCRIPTOR_HANDLE gpuHandle{};  // View / Sampler 的 GPU 句柄
    D3D12_HEAP_TYPE heapType = D3D12_HEAP_TYPE_DEFAULT;
    DXGI_FORMAT dxgiFormat = DXGI_FORMAT_UNKNOWN;  // Texture 的格式（copy 计算行距用）
    void* mappedPtr = nullptr;  // map 后的指针
    int usage = 0;
    long long size = 0;
    // P6：描述符堆槽位索引（TextureView → SRV 槽位；Sampler → sampler 槽位；
    // -1 = 未占用）。销毁时归还 free-list 复用，防止长会话 SRV 堆耗尽。
    int descSlot = -1;
    // TextureView 指向的底层 Texture（采样前需 transition 到
    // PIXEL_SHADER_RESOURCE；Texture/Buffer 恒为 nullptr）。
    Dx12Object* sourceTexture = nullptr;
    // Wave 2B: cached GPU virtual address for buffers (populated on creation).
    D3D12_GPU_VIRTUAL_ADDRESS gpuVA = 0;
    // Wave 2-INT: placed-resource pool handle (invalid for committed resources / textures).
    dx12mc::heappool::PlacedHandle placedHandle{};
    // W7-A: cached buffer resource capacity & UAV flag (avoids GetDesc() COM calls on recycle).
    UINT64 bufferCapacity = 0;
    bool isUav = false;
    // Phase 1: cached texture desc fields (avoids per-frame GetDesc() on blit CopyResource fast path).
    UINT texWidth = 0;
    UINT texHeight = 0;
    UINT16 texMipLevels = 0;
    UINT16 texArraySize = 0;
    UINT16 texSampleCount = 0;
};

// ---------------------------------------------------------------------------
// 设备生命周期
// ---------------------------------------------------------------------------
// 创建/复用全局设备上下文；失败时填充 errorOut 并返回 false。
bool ensureDevice(std::string& errorOut);
void destroyDevice();

// JNI 层访问设备上下文（读 adapterName/featureLevel）。
DeviceContext& deviceContextForJni();
// 当前打开（已 begin 未提交）的命令列表数。
int openListCount();
// P66：设备能力摘要（feature level / DXR / mesh shader / VRS / sampler feedback）。
std::string deviceCapabilities();
// P67：DXR 冒烟测试（BLAS + TLAS + RTPSO + DispatchRays + readback）。
// 返回一行结果摘要（PASS / MISMATCH / FAIL ...），不改动既有渲染状态。
std::string runDxrSmokeTest();
// P67：可见光追演示（棋盘 + 彩盒场景）。ensureDxrDemo 幂等初始化；
// dxrDemoDispatch 在给定命令列表上执行 DispatchRays（会临时切换描述符堆，
// 调用方随后必须恢复自己的堆），输出纹理最终处于 PIXEL_SHADER_RESOURCE。
bool ensureDxrDemo(std::string& err);
bool dxrDemoDispatch(ID3D12GraphicsCommandList* list, double timeSec, std::string& err);
ID3D12Resource* dxrDemoOutputTexture();
// 设备销毁时释放演示资源（下次 ensureDxrDemo 会在新设备上重建）。
void resetDxrDemo();
// P33 fix：flush 延迟删除对象，在 destroySurface 等 present fence 后调用，
// 确保 GPU 工作完成后再释放资源。
// P46：默认只释放 queue fence 已确认完成的条目（不阻塞）；force=true 时
// 忽略 fence 门槛全部释放（仅用于进程退出等 GPU 已空闲的场景）。
void flushPendingDeletes(bool force = false, bool timeBudgeted = false);

// ---------------------------------------------------------------------------
// P33 async：把瞬时描述符直接写到 drawHeap 的「绝对槽位」（供 worker 线程在
// 自己的分区区域内写 CBV / 纹理 SRV / texel buffer SRV）。
//
// 与 pushDescriptors 的区别：不做 transition（bundle 内禁止 ResourceBarrier），
// 调用方须先用 transitionBufferTo / transitionTextureTo 在主列表上完成过渡；
// 槽位由 PartitionedDescriptorAllocator 分配，保证与其他 worker 互不重叠。
// ---------------------------------------------------------------------------
// buffer[offset, offset+size) 写为 CBV（size 向上取整 256 对齐）。
bool writeCBVToDrawHeap(UINT slot, Dx12Object* buf, long long offset, long long size,
    std::string& err);
// 复制纹理视图已有的 SRV 描述符到 slot。
bool writeTextureSRVToDrawHeap(UINT slot, Dx12Object* view, std::string& err);
// buffer[offset, offset+length) 写为 texel buffer SRV（texelFormat = GpuFormat ordinal）。
bool writeBufferSRVToDrawHeap(UINT slot, Dx12Object* buf, long long offset,
    long long length, int texelFormat, std::string& err);

// 返回设备/队列的原始 COM 指针（用于 Java 侧持有句柄）。
uintptr_t getDeviceHandle();
uintptr_t getQueueHandle();

// Dedicated D3D12 COPY command queue upload API (DX12_COPY_QUEUE=0 default, opt-in =1).
struct CopyBufferRegionOp {
    ID3D12Resource* src = nullptr;
    UINT64 srcOffset = 0;
    ID3D12Resource* dst = nullptr;
    UINT64 dstOffset = 0;
    UINT64 size = 0;
};
bool isCopyQueueEnabled();
UINT64 submitCopyQueueBatch(const CopyBufferRegionOp* ops, size_t count);
void directQueueWaitForCopy(UINT64 copyFenceVal);
UINT64 completedCopyFenceValue();
bool waitCopyQueueIdle(std::string& err);

// 创建一个隐藏的 Win32 窗口（用于测试渲染循环）；返回 HWND (uintptr_t)。
uintptr_t createHiddenWindow(int width, int height);
// 销毁隐藏的 Win32 窗口。
void destroyHiddenWindow(uintptr_t hwnd);

// ---------------------------------------------------------------------------
// 资源创建（返回 new 的 Dx12Object*，句柄 = 指针；失败返回 nullptr + err）
// ---------------------------------------------------------------------------
Dx12Object* createTexture(int usage, int format, int width, int height,
    int depthOrLayers, int mipLevels, std::string& err);
Dx12Object* createBuffer(int usage, long long size, std::string& err);
Dx12Object* createSampler(int addressU, int addressV, int minFilter,
    int magFilter, int maxAnisotropy, float maxLod, std::string& err);
Dx12Object* createTextureView(Dx12Object* texture, int baseMipLevel,
    int mipLevels, std::string& err);
void destroyObject(Dx12Object* obj);

// ---------------------------------------------------------------------------
// Buffer 映射
// ---------------------------------------------------------------------------
// 对应官方 GpuBuffer.map(offset, length, read, write)：校验 usage 位后
// ID3D12Resource::Map，返回连续指针（供 NewDirectByteBuffer 使用）。
void* mapBuffer(Dx12Object* buffer, long long offset, long long length,
    bool read, bool write, std::string& err);
void unmapBuffer(Dx12Object* buffer);

}  // namespace dx12mc
