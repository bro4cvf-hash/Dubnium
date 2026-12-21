#pragma once
// Frame-gen and async render-thread internals shared across dx12_dev_framegen*/render_thread*.cpp.
// Included by dx12_device_internal.h.

namespace dx12mc::dev {

struct FrameGenResources {
    bool ready = false;
    UINT width = 0;
    UINT height = 0;
    DXGI_FORMAT format = DXGI_FORMAT_R8G8B8A8_UNORM;
    ComPtr<ID3D12Resource> histTex[2];
    ComPtr<ID3D12Resource> dummyMv;
    ComPtr<ID3D12DescriptorHeap> srvHeap;
    D3D12_CPU_DESCRIPTOR_HANDLE srvCpu[2 + kCommandRingSize]{};
    D3D12_GPU_DESCRIPTOR_HANDLE srvGpu[2 + kCommandRingSize]{};
    ID3D12Resource* boundMvRes[kCommandRingSize]{};
    int writeIndex = 0;
    int filledIndex = 0;
    bool haveHistory = false;
    UINT64 realFrameCounter = 0;
    UINT64 histFrameCounter = 0;
    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12PipelineState> pso;
    CommandContext* ctx = nullptr;
};
extern FrameGenResources gFrameGen;
void fgReleaseHistory();
void destroyFrameGenResources();
bool fgCreatePipeline(DXGI_FORMAT rtFormat, std::string& err);
bool fgEnsure(Dx12Surface* s, std::string& err);
bool fgCapture(Dx12Surface* s, bool& canInterp, std::string& err, int imageIndex = -1);
bool fgUpdateMotionSrv(int slot, ID3D12Resource* mv, std::string& err);
bool fgDraw(Dx12Surface* s, float logicalT, const NgxDlssFrameMotion* motion,
    int motionSlot, int& presentedIdx, std::string& err);

extern const LONGLONG kAsyncEventSpinBudgetUs;
extern const LONGLONG kPresentSpinBudgetUs;
extern const LONGLONG kRenderWakeSpinBudgetUs;

enum class SubmitKind : uint8_t { Frame = 0, Flush = 1, Shutdown = 2 };
struct SubmitEntry {
    SubmitKind kind = SubmitKind::Frame;
    bool hasClosedList = false;
    uint16_t _pad = 0;
    UINT listSlot = 0;
    int backBufferIdx = -1;
    CommandContext* ctx = nullptr;
    Dx12Surface* surface = nullptr;
    UINT64 seq = 0;
};
struct SpscSubmitRing {
    static constexpr size_t kCap = 8;
    static constexpr size_t kMask = kCap - 1;
    alignas(64) std::atomic<uint64_t> head{0};
    alignas(64) std::atomic<uint64_t> tail{0};
    alignas(64) std::atomic<uint64_t> submittedSeq{0};
    alignas(64) std::atomic<uint64_t> presentedSeq{0};
    alignas(64) std::atomic<uint64_t> lastEnqueuedSeq{0};
    alignas(64) std::atomic<bool> consumerSleeping{false};
    alignas(64) std::atomic<bool> producerSleeping{false};
    alignas(64) SubmitEntry entries[kCap]{};
    HANDLE evtWork = nullptr;
    HANDLE evtSpace = nullptr;
    uint64_t nextSeq = 0;
    void reset();
    void notifyConsumer();
    void notifyProducer();
    bool tryPop(SubmitEntry& out);
    bool waitForSeq(const std::atomic<uint64_t>& seqAtom, uint64_t target,
        uint64_t timeoutMs, LONGLONG spinBudgetUs);
    bool push(SubmitEntry entry, uint64_t timeoutMs = 5000);
};
extern SpscSubmitRing gSpscRing;

struct MmcssGuard {
    using SetFn = HANDLE(WINAPI*)(LPCWSTR, LPDWORD);
    using RevertFn = BOOL(WINAPI*)(HANDLE);
    HANDLE handle = nullptr;
    RevertFn revertFn = nullptr;
    MmcssGuard();
    ~MmcssGuard();
};

extern std::mutex gPresentMtx;
extern std::condition_variable gPresentCv;
extern UINT64 gSubmittedFrames;
extern UINT64 gPresentedFrames;
extern std::atomic<UINT64> gSubmittedFramesAtomic;
extern std::atomic<uint32_t> gPresentWaiters;

void renderThreadFinishFrame(
    CommandContext* ctx, Dx12Surface* s, int bbIdx, int submitSlot, UINT64 value,
    bool sProf, double tProfWait0, double tProfWait1, double tProfSubmit1,
    double idleWaitMs = 0.0, bool spscMode = false);
DWORD WINAPI renderThreadFunc(LPVOID param);

}  // namespace dx12mc::dev
