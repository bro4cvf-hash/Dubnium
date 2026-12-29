#pragma once
// Internal state, constants, and cross-TU helpers for dx12_dev_*.cpp translation units.

#include "dx12_device.h"
#include "dx12_pso_cache.h"
#include "dx12_rt_scene.h"
#include "dx12_reflex.h"
#include "dx12_scene.h"
#include "ngx_dlss.h"
#include "ngx_dlss_render.h"

#include <dxgi.h>
#include <dxgi1_6.h>
#include <mmsystem.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>
#if defined(_M_X64) || defined(_M_IX86)
#include <immintrin.h>
#endif

namespace dx12mc::dev {

// --- Shared global device context & deferred-delete state ---
extern DeviceContext gCtx;

struct PendingDelete {
    Dx12Object* obj;
    UINT64 requiredFence;
};
extern std::vector<PendingDelete> gPendingDeletes;
extern std::atomic<size_t> gPendingDeleteCount;
extern std::atomic<int> gOpenListCount;
inline constexpr UINT64 kFenceBlockedByOpenList = UINT64_MAX;

extern Dx12Object* volatile gPdDeletingObj;
extern volatile long gPdDeletingIndex;
extern volatile long gPdDeletingTotal;
extern volatile long gPdInProgress;

extern std::vector<UINT> gFreeSrvSlots;
extern std::vector<UINT> gFreeSamplerSlots;
extern std::mutex gPendingMutex;
extern std::mutex gFreeSlotMutex;

// --- P60 buffer reuse pool ---
struct PooledBuffer {
    Dx12Object* obj;
    UINT64 capacity = 0;
    bool isUav = false;
    uint64_t lastRecycledFrame = 0;
};
inline constexpr int kPoolHeapCount = 3;
inline constexpr int kPoolUavCount = 2;
inline constexpr int kPoolSizeClassCount = 32;
extern std::vector<PooledBuffer> gFreeBuckets[kPoolHeapCount][kPoolUavCount][kPoolSizeClassCount];
extern size_t gFreeBufferBytes;
extern std::mutex gFreeBufferMutex;

inline constexpr size_t kMaxFreeBufferBytesDefault = 96ull * 1024 * 1024;
inline constexpr size_t kMaxFreeBufferBytesLowVram = 32ull * 1024 * 1024;
extern std::atomic<size_t> gBaseFreeBufferBytes;
extern std::atomic<size_t> gMaxFreeBufferBytes;
extern std::atomic<UINT64> gPresentedFramesAtomic;
extern heappool::Dx12HeapPool gHeapPool;
extern ComPtr<IDXGIAdapter3> gAdapter3;

// --- Background destroyer state ---
extern std::mutex gDestroyMutex;
extern std::condition_variable gDestroyCv;
extern std::vector<Dx12Object*> gDestroyQueue;
extern std::vector<ID3D12Heap*> gHeapDestroyQueue;
extern std::vector<ID3D12Resource*> gResourceDestroyQueue;
extern std::atomic<bool> gDestroyStop;
extern std::atomic<bool> gMaintTickPending;
extern std::atomic<bool> gPsoFlushPending;
extern std::atomic<bool> gDestroyProfPending;
inline constexpr size_t kP3ProfWindow = 300;
struct P3ProfSnapshot {
    double waitCmdMs = 0.0, idleWaitMs = 0.0, submitMs = 0.0;
    double presentMs = 0.0, totalMs = 0.0, beginWaitMs = 0.0;
    float waitBuf[kP3ProfWindow]{};
    float idleWaitBuf[kP3ProfWindow]{};
    float execBuf[kP3ProfWindow]{};
    float presentBuf[kP3ProfWindow]{};
    float totalBuf[kP3ProfWindow]{};
    float beginWaitBuf[kP3ProfWindow]{};
};
extern P3ProfSnapshot gP3ProfStaging;
extern std::atomic<bool> gP3ProfPending;
extern std::atomic<uint64_t> gMaintTickFrame;
extern std::atomic<double> gLastBeginCmdWaitMs;
extern std::mutex gDestroyLifecycleMutex;
extern std::thread gDestroyThread;

// --- Descriptor heap cursors & capacities ---
extern UINT gNextSrv;
extern UINT gNextRtv;
extern UINT gNextFrameRtv;
extern UINT gNextDsv;
extern UINT gNextSampler;

inline constexpr UINT kSrvHeapSize = 262144;
inline constexpr UINT kRtvHeapSize = 2048;
inline constexpr UINT kFrameRtvHeapSize = 256;
inline constexpr UINT kDsvHeapSize = 256;
inline constexpr UINT kSamplerHeapSize = 2048;
inline constexpr UINT kDrawHeapPerFrame = kAsyncSyncRingReserve + kAsyncWorkerSlotsPerSection;
inline constexpr UINT kDrawHeapSections = 4;
inline constexpr UINT kBlitSrvSlotsPerSection = 2;
inline constexpr UINT kBlitSrvHeapBase = kDrawHeapPerFrame * kDrawHeapSections;
inline constexpr UINT kDrawHeapSize = kBlitSrvHeapBase + kDrawHeapSections * kBlitSrvSlotsPerSection;
static_assert(kDrawHeapSize <= 1000000, "drawHeap exceeds D3D12 Tier-1 CBV_SRV_UAV limit");

// --- Wave 11A/12C lazy endRenderPass coalescing ---
struct LazyPassState {
    bool pendingEnd = false;
    int colorCount = 0;
    Dx12Object* colorViews[8]{};
    int colorMips[8]{};
    Dx12Object* depthView = nullptr;
    int depthMip = 0;
    int x = 0;
    int y = 0;
    int w = 0;
    int h = 0;
};
struct LazyPassSlot {
    CommandContext* ctx = nullptr;
    LazyPassState state{};
};
inline constexpr int kLazyPassSlotCount = 8;
extern std::mutex gLazyPassMu;
extern std::atomic<int> gPendingLazyEndCount;
extern LazyPassSlot gLazyPassSlots[kLazyPassSlotCount];
extern std::unordered_map<CommandContext*, LazyPassState> gLazyPassOverflow;

// --- Wave 13A blit SRV cache ---
struct BlitSrvCacheEntry {
    ID3D12Resource* res = nullptr;
    DXGI_FORMAT fmt = DXGI_FORMAT_UNKNOWN;
    D3D12_GPU_DESCRIPTOR_HANDLE gpuHandle{};
};
extern BlitSrvCacheEntry gBlitSrvCache[kDrawHeapSections][kBlitSrvSlotsPerSection];
extern uint64_t gBlitSrvLastFence[kDrawHeapSections];
extern UINT gBlitSrvNextSlot[kDrawHeapSections];

// --- Inline utility helpers ---
inline LONGLONG qpcNow() {
    LARGE_INTEGER c{};
    QueryPerformanceCounter(&c);
    return c.QuadPart;
}
inline LONGLONG usToQpcTicks(LONGLONG us) {
    static const LONGLONG freq = []() -> LONGLONG {
        LARGE_INTEGER f{};
        QueryPerformanceFrequency(&f);
        return f.QuadPart > 0 ? f.QuadPart : 10000000LL;
    }();
    return (freq * us) / 1000000LL;
}
inline LONGLONG readEnvClampedUs(const char* name, LONGLONG defaultUs,
                                 LONGLONG minUs = 0, LONGLONG maxUs = 2000) {
    const char* s = std::getenv(name);
    if (!s || !*s) return defaultUs;
    char* end = nullptr;
    long long v = std::strtoll(s, &end, 10);
    if (end == s) return defaultUs;
    if (v < minUs) return minUs;
    if (v > maxUs) return maxUs;
    return static_cast<LONGLONG>(v);
}
inline UINT syncRingCapacity() {
    return gCtx.syncRingReserve > 0 ? gCtx.syncRingReserve : kDrawHeapPerFrame;
}
inline int poolHeapIndex(D3D12_HEAP_TYPE heapType) {
    switch (heapType) {
        case D3D12_HEAP_TYPE_DEFAULT:  return 0;
        case D3D12_HEAP_TYPE_UPLOAD:   return 1;
        case D3D12_HEAP_TYPE_READBACK: return 2;
        default:                       return -1;
    }
}
inline int poolSizeClassFor(UINT64 capacity) {
    if (capacity <= 256ULL) return 0;
    UINT64 v = capacity - 1ULL;
    int log2Floor = 0;
    while (v >>= 1) ++log2Floor;
    int sc = (log2Floor + 1) - 8;
    if (sc < 0) sc = 0;
    if (sc >= kPoolSizeClassCount) sc = kPoolSizeClassCount - 1;
    return sc;
}

// --- Cross-TU internal helpers ---
void releaseDx12ObjectResources(Dx12Object* o, uint64_t currentFrame);
void enqueueDestroyResources(std::vector<ComPtr<ID3D12Resource>>& resources);
void enqueueDestroyObjects(std::vector<Dx12Object*>& objs);
void enqueueDestroyObject(Dx12Object* obj);
void ensureDestroyerStarted();
void stopAndJoinDestroyer();

void resolveBufferMeta(Dx12Object* o, UINT64& outCapacity, bool& outIsUav);
Dx12Object* takePooledBuffer(D3D12_HEAP_TYPE heapType, UINT64 capacity,
    D3D12_RESOURCE_FLAGS flags = D3D12_RESOURCE_FLAG_NONE);
void recyclePooledBuffer(Dx12Object* obj, std::vector<Dx12Object*>* outOverflow = nullptr);
void trimPooledBuffers(uint64_t currentFrame, uint64_t maxIdleFrames, bool aggressive,
    std::vector<Dx12Object*>* outEvicted = nullptr);

LazyPassState* findLazyPassStateLocked(CommandContext* ctx);
LazyPassState& getOrCreateLazyPassStateLocked(CommandContext* ctx);
void eraseLazyPassStateLocked(CommandContext* ctx);

void invalidateBlitSrvCacheFor(ID3D12Resource* res);
void resetBlitSrvCache();

size_t pendingDeletesCount();
int popFreeSrvSlot();
int popFreeSamplerSlot();
size_t freeSrvSlotCount();
size_t freeSamplerSlotCount();
int allocSrvSlot(std::string& err);
int allocSamplerSlot(std::string& err);
bool createHeap(ID3D12Device* dev, D3D12_DESCRIPTOR_HEAP_TYPE type,
    UINT count, D3D12_DESCRIPTOR_HEAP_FLAGS flags, ComPtr<ID3D12DescriptorHeap>& out);

std::string hrText(HRESULT hr);
std::string queryAdapterName(ID3D12Device* dev);
std::string deviceStatusText();
void dumpInfoQueueMessages();
void installCrashHandlerOnce();

bool hasDepthAspect(int fmt);
D3D12_HEAP_TYPE pickBufferHeapType(int usage);
D3D12_RESOURCE_STATES initialStateFor(D3D12_HEAP_TYPE heap);
D3D12_RESOURCE_FLAGS textureFlags(int usage, int format);

bool needTransition(D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to);
void resourceBarrier(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
    D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to);
UINT blockSizeFor(DXGI_FORMAT f);
bool flushAndWait(ID3D12CommandList* list, std::string& err);

D3D12_RENDER_TARGET_VIEW_DESC makeRtvDesc(Dx12Object* tex, int mip);
D3D12_DEPTH_STENCIL_VIEW_DESC makeDsvDesc(Dx12Object* tex, int mip);
bool frameRtvFor(CommandContext* ctx, Dx12Object* tex, int mip,
    D3D12_CPU_DESCRIPTOR_HANDLE& out, std::string& err);
bool frameDsvFor(CommandContext* ctx, Dx12Object* tex, int mip,
    D3D12_CPU_DESCRIPTOR_HANDLE& out, std::string& err);

extern DWORD gInfoQueueCookie;
void CALLBACK dx12DebugMessageCallback(D3D12_MESSAGE_CATEGORY category,
    D3D12_MESSAGE_SEVERITY severity, D3D12_MESSAGE_ID id, LPCSTR description, void* context);
extern std::atomic<bool> gTimerPeriodSet;
bool initCopyQueue(ID3D12Device* device);

inline void recordCopyB2TTrace(CommandContext* ctx, int heapType,
    long long srcOffset, UINT srcRowBytes, UINT dxgiFormat, UINT64 dstWidth, UINT dstHeight,
    int mip, int layer, int copyW, int copyH, int dstX, int dstY, int dstZ, int dstUsage,
    const void* dstRes, const void* srcRes, UINT64 srcResWidth, char mode) {
    if (!ctx) return;
    CommandContext::CopyB2TRecord& r = ctx->copyB2TTrace[ctx->copyB2TTraceCursor++ & (CommandContext::kCopyB2TTraceSize - 1u)];
    r.heapType = heapType;
    r.srcOffset = srcOffset;
    r.srcRowBytes = srcRowBytes;
    r.dxgiFormat = dxgiFormat;
    r.dstWidth = dstWidth;
    r.dstHeight = dstHeight;
    r.mip = mip;
    r.layer = layer;
    r.copyW = copyW;
    r.copyH = copyH;
    r.dstX = dstX;
    r.dstY = dstY;
    r.dstZ = dstZ;
    r.dstUsage = dstUsage;
    r.dstRes = dstRes;
    r.srcRes = srcRes;
    r.srcResWidth = srcResWidth;
    r.mode = mode;
}

inline void cpuSpinPause() {
#if defined(_M_X64) || defined(_M_IX86)
    _mm_pause();
#endif
}
bool resolveQuery(QueryPool* pool, int start, int count, long long* out, std::string& err);

D3D12_BLEND toD3d12BlendFactor(uint8_t f);
D3D12_BLEND_OP toD3d12BlendOp(uint8_t op);
D3D12_COMPARISON_FUNC toD3d12Compare(uint8_t c);
D3D12_PRIMITIVE_TOPOLOGY_TYPE toTopologyType(int t);
D3D12_PRIMITIVE_TOPOLOGY toPrimitiveTopology(int t);
bool compileShaderBytecode(const std::vector<uint8_t>& src, const char* stageName,
    const char* target, ComPtr<ID3DBlob>& out, std::string& err);
bool compileShaderDxil(const std::vector<uint8_t>& src, const char* stageName,
    const wchar_t* target, std::vector<uint8_t>& outDxil, std::string& err);

bool buildGraphicsRootSignature(const PipelineDesc& desc, std::string& outRsKey,
    ComPtr<ID3D12RootSignature>& outRootSig, std::string& err);
void buildGraphicsInputLayout(const PipelineDesc& desc,
    std::vector<D3D12_INPUT_ELEMENT_DESC>& inputLayout,
    std::vector<std::string>& semanticStore,
    UINT& correctedStride);

}  // namespace dx12mc::dev

#include "dx12_device_internal_rt.h"
