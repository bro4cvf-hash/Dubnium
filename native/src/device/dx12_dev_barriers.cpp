#include "dx12_device_internal.h"

namespace dx12mc::dev {

// initialStateFor 已在 P2 资源层定义。
// 注意：UPLOAD heap 的 staging buffer 初始态为 GENERIC_READ，但 CopyBuffer/CopyTexture
// 操作要求源资源必须显式处于 COPY_SOURCE。不能将 GENERIC_READ 视为 COPY_SOURCE 的等价
// 状态而跳过 barrier——D3D12 Debug Layer 会报 "Before state must be COPY_SOURCE" 错误。
// from==to 的冗余跳过由 transitionTo/resourceBarrier 内部保护。
bool needTransition(D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to) {
    if (from == to) return false;
    return true;
}

// 将 D3D12_RESOURCE_STATES 转为可读名称，用于诊断日志。
// 注意：D3D12_RESOURCE_STATE_PRESENT 和 D3D12_RESOURCE_STATE_COMMON 在此 SDK
// 版本中均为 0（flip model 下等价），不可同时作为独立 case。
static const char* stateNameFor(D3D12_RESOURCE_STATES s) {
    switch (s) {
        case D3D12_RESOURCE_STATE_COMMON:                         return "COMMON";
        case D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER:     return "VB_CB";
        case D3D12_RESOURCE_STATE_INDEX_BUFFER:                   return "IB";
        case D3D12_RESOURCE_STATE_RENDER_TARGET:                  return "RT";
        case D3D12_RESOURCE_STATE_UNORDERED_ACCESS:               return "UA";
        case D3D12_RESOURCE_STATE_DEPTH_WRITE:                    return "DEPTH_W";
        case D3D12_RESOURCE_STATE_DEPTH_READ:                     return "DEPTH_R";
        case D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE:      return "NPSR";
        case D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE:          return "PSR";
        case D3D12_RESOURCE_STATE_STREAM_OUT:                     return "SO";
        case D3D12_RESOURCE_STATE_COPY_DEST:                      return "COPY_D";
        case D3D12_RESOURCE_STATE_COPY_SOURCE:                    return "COPY_S";
        case D3D12_RESOURCE_STATE_RESOLVE_DEST:                   return "RESOLVE_D";
        case D3D12_RESOURCE_STATE_RESOLVE_SOURCE:                 return "RESOLVE_S";
        case D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT:              return "INDIRECT";
        default: return "???";
    }
}

void resourceBarrier(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
    D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to) {
    // D3D12 要求 StateBefore != StateAfter；相同状态发出 barrier 会触发
    // ID3D12CommandList::ResourceBarrier 验证 ERROR（0x80004005）。
    // 此处做保护性跳过，并记录诊断日志。
    if (from == to) {
        DBG_LOG_DEBUG("resourceBarrier: SKIP (from==to=%s) res=%p", stateNameFor(from), (void*)res);
        return;
    }
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = from;
    b.Transition.StateAfter = to;
    // P27：resourceBarrier 在加载期可被调用数万次（上传纹理回切 COMMON），
    // 逐条 dbgLog 写文件曾拖死主线程（加载条冻结 4.7s+、窗口未响应）。
    // 降级为 DBG_LOG_DEBUG（DX12_LOG_VERBOSE=1 才输出）。
    DBG_LOG_DEBUG("resourceBarrier: %p %s -> %s", (void*)res, stateNameFor(from), stateNameFor(to));
    list->ResourceBarrier(1, &b);
}

// DXGI_FORMAT -> 每 texel 字节数（仅非压缩格式；压缩格式返回 16 = 4x4 块）。
// 用于 CopyTextureRegion 的 footprint 行距计算。
UINT blockSizeFor(DXGI_FORMAT f) {
    switch (f) {
        case DXGI_FORMAT_R32G32B32A32_TYPELESS:
        case DXGI_FORMAT_R32G32B32A32_FLOAT:
        case DXGI_FORMAT_R32G32B32A32_UINT:
        case DXGI_FORMAT_R32G32B32A32_SINT: return 16;
        case DXGI_FORMAT_R32G32B32_TYPELESS:
        case DXGI_FORMAT_R32G32B32_FLOAT:
        case DXGI_FORMAT_R32G32B32_UINT:
        case DXGI_FORMAT_R32G32B32_SINT: return 12;
        case DXGI_FORMAT_R16G16B16A16_TYPELESS:
        case DXGI_FORMAT_R16G16B16A16_FLOAT:
        case DXGI_FORMAT_R16G16B16A16_UNORM:
        case DXGI_FORMAT_R16G16B16A16_UINT:
        case DXGI_FORMAT_R16G16B16A16_SNORM:
        case DXGI_FORMAT_R16G16B16A16_SINT:
        case DXGI_FORMAT_R32G32_TYPELESS:
        case DXGI_FORMAT_R32G32_FLOAT:
        case DXGI_FORMAT_R32G32_UINT:
        case DXGI_FORMAT_R32G32_SINT: return 8;
        case DXGI_FORMAT_D32_FLOAT_S8X24_UINT: return 8;
        case DXGI_FORMAT_R32_FLOAT:
        case DXGI_FORMAT_R32_UINT:
        case DXGI_FORMAT_R32_SINT:
        case DXGI_FORMAT_D32_FLOAT: return 4;
        case DXGI_FORMAT_R8G8B8A8_TYPELESS:
        case DXGI_FORMAT_R8G8B8A8_UNORM:
        case DXGI_FORMAT_R8G8B8A8_UNORM_SRGB:
        case DXGI_FORMAT_R8G8B8A8_UINT:
        case DXGI_FORMAT_R8G8B8A8_SNORM:
        case DXGI_FORMAT_R8G8B8A8_SINT:
        case DXGI_FORMAT_B8G8R8A8_UNORM:
        case DXGI_FORMAT_B8G8R8A8_UNORM_SRGB:
        case DXGI_FORMAT_R16G16_TYPELESS:
        case DXGI_FORMAT_R16G16_FLOAT:
        case DXGI_FORMAT_R16G16_UNORM:
        case DXGI_FORMAT_R16G16_UINT:
        case DXGI_FORMAT_R16G16_SNORM:
        case DXGI_FORMAT_R16G16_SINT:
        case DXGI_FORMAT_D24_UNORM_S8_UINT:
        case DXGI_FORMAT_R10G10B10A2_UNORM:
        case DXGI_FORMAT_R11G11B10_FLOAT: return 4;
        case DXGI_FORMAT_R16_FLOAT:
        case DXGI_FORMAT_R16_UNORM:
        case DXGI_FORMAT_R16_UINT:
        case DXGI_FORMAT_R16_SNORM:
        case DXGI_FORMAT_R16_SINT:
        case DXGI_FORMAT_R8G8_TYPELESS:
        case DXGI_FORMAT_R8G8_UNORM:
        case DXGI_FORMAT_R8G8_UINT:
        case DXGI_FORMAT_R8G8_SNORM:
        case DXGI_FORMAT_R8G8_SINT: return 2;
        case DXGI_FORMAT_R8_UNORM:
        case DXGI_FORMAT_R8_UINT:
        case DXGI_FORMAT_R8_SNORM:
        case DXGI_FORMAT_R8_SINT:
        case DXGI_FORMAT_A8_UNORM: return 1;
        case DXGI_FORMAT_BC1_TYPELESS:
        case DXGI_FORMAT_BC1_UNORM:
        case DXGI_FORMAT_BC1_UNORM_SRGB:
        case DXGI_FORMAT_BC4_TYPELESS:
        case DXGI_FORMAT_BC4_UNORM:
        case DXGI_FORMAT_BC4_SNORM: return 8;   // 4x4 块
        case DXGI_FORMAT_BC2_TYPELESS:
        case DXGI_FORMAT_BC2_UNORM:
        case DXGI_FORMAT_BC2_UNORM_SRGB:
        case DXGI_FORMAT_BC3_TYPELESS:
        case DXGI_FORMAT_BC3_UNORM:
        case DXGI_FORMAT_BC3_UNORM_SRGB:
        case DXGI_FORMAT_BC5_TYPELESS:
        case DXGI_FORMAT_BC5_UNORM:
        case DXGI_FORMAT_BC5_SNORM:
        case DXGI_FORMAT_BC6H_TYPELESS:
        case DXGI_FORMAT_BC6H_UF16:
        case DXGI_FORMAT_BC6H_SF16:
        case DXGI_FORMAT_BC7_TYPELESS:
        case DXGI_FORMAT_BC7_UNORM:
        case DXGI_FORMAT_BC7_UNORM_SRGB: return 16;  // 4x4 块
        default: return 4;
    }
}

// 在指定队列上执行瞬时提交并等待完成（query 读回 / getTimestampNow 用）。
// 复用持久 fence 与线程局部 event，避免每次调用 CreateFence/CreateEventW/CloseHandle。
// 等待有界（5s）：GPU 队列卡住时返回错误而不是无限挂起（黑屏无响应根因嫌疑）。
bool flushAndWait(ID3D12CommandList* list, std::string& err) {
    static std::mutex sFlushMtx;
    static ComPtr<ID3D12Fence> sFlushFence;
    static ID3D12Device* sFlushDevice = nullptr;
    static UINT64 sFlushValue = 0;
    thread_local HANDLE tFlushEvt = nullptr;

    dbgLog("flushAndWait: enter");
    ID3D12CommandList* lists[] = { list };
    gCtx.queue->ExecuteCommandLists(1, lists);

    UINT64 fv = 0;
    ComPtr<ID3D12Fence> fence;
    {
        std::lock_guard<std::mutex> lk(sFlushMtx);
        if (!sFlushFence || sFlushDevice != gCtx.device.Get()) {
            sFlushFence.Reset();
            sFlushDevice = gCtx.device.Get();
            sFlushValue = 0;
            if (FAILED(gCtx.device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&sFlushFence)))) {
                err = "flushAndWait: CreateFence failed"; return false;
            }
        }
        fence = sFlushFence;
        fv = ++sFlushValue;
        if (FAILED(gCtx.queue->Signal(fence.Get(), fv))) {
            err = "flushAndWait: Signal failed"; return false;
        }
    }
    if (!tFlushEvt) {
        tFlushEvt = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!tFlushEvt) { err = "flushAndWait: CreateEvent failed"; return false; }
    }
    while (fence->GetCompletedValue() < fv) {
        fence->SetEventOnCompletion(fv, tFlushEvt);
        if (WaitForSingleObject(tFlushEvt, 5000) != WAIT_OBJECT_0) {
            err = "flushAndWait: timed out waiting for queue completion";
            dbgLog("flushAndWait: TIMEOUT (queue stalled)");
            return false;
        }
    }
    dbgLog("flushAndWait: done");
    return true;
}

}  // namespace dx12mc::dev

namespace dx12mc {

using namespace dev;

// 按本 command list 已跟踪状态把资源过渡到 to。fromInitial 为资源创建时的
// 初始状态（texture=COMMON，buffer=initialStateFor(heapType)）；若本 list 内
// 已跟踪过该资源则以跟踪状态为准。绝不在 list 内回退到 COMMON（D3D12 禁止
// 从已提升状态显式回 COMMON；decay 由命令列表执行完成时隐式处理）。
// beginCommandList 无条件清空 tracking（submit 阻塞等待 GPU 完成，资源已
// 隐式 decay 回 COMMON；此处按初始态开始录制是正确且保守的）。
// 定义在匿名 namespace 之外：transitionTextureTo 供 dx12_surface.cpp 使用。
static inline bool transitionToImpl(CommandContext* ctx, ID3D12Resource* res,
    D3D12_RESOURCE_STATES fromInitial, D3D12_RESOURCE_STATES to, bool isBuffer = false) {
    if (!ctx || !res) return false;
    const uintptr_t rp = reinterpret_cast<uintptr_t>(res);
    const UINT scIdx = static_cast<UINT>(
        ((rp >> 6) ^ (rp >> 12)) & (CommandContext::kStateCacheSize - 1));
    const uint32_t scGen = ctx->stateCacheGen;
    if (ctx->stateCache[scIdx].gen == scGen &&
        ctx->stateCache[scIdx].res == res &&
        ctx->stateCache[scIdx].state == to) {
        return false;
    }
    CommandContext::TrackedResourceEntry* entry = findTrackedResState(ctx, res);
    D3D12_RESOURCE_STATES from;
    if (entry) {
        from = entry->state;
        if (from == to) {
            ctx->stateCache[scIdx] = { res, to, scGen };
            return false;
        }
        entry->state = to;
        entry->isBuffer = entry->isBuffer || isBuffer;
    } else {
        from = fromInitial;
        if (!needTransition(from, to)) {
            ctx->stateCache[scIdx] = { res, to, scGen };
            return false;
        }
        insertTrackedResState(ctx, res, to, isBuffer);
    }
    ctx->stateCache[scIdx] = { res, to, scGen };
    resourceBarrier(ctx->commandList, res, from, to);
    return true;
}

void transitionTo(CommandContext* ctx, ID3D12Resource* res,
    D3D12_RESOURCE_STATES fromInitial, D3D12_RESOURCE_STATES to) {
    transitionToImpl(ctx, res, fromInitial, to, false);
}

// buffer 按跟踪状态过渡（不回落初始状态）。
// D3D12 要求 UPLOAD heap 资源永远处于 GENERIC_READ、READBACK heap 资源永远处于
// COPY_DEST，对它们发出 ResourceBarrier 属非法调用，此处直接早退。
void transitionBufferTo(CommandContext* ctx, Dx12Object* buf,
    D3D12_RESOURCE_STATES to) {
    if (!buf || !buf->resource) return;
    if (buf->heapType == D3D12_HEAP_TYPE_UPLOAD ||
        buf->heapType == D3D12_HEAP_TYPE_READBACK) {
        return;
    }
    ID3D12Resource* res = buf->resource.Get();
    transitionToImpl(ctx, res, initialStateFor(buf->heapType), to, true);
}

// texture 按跟踪状态过渡（初始锚点 COMMON；不回落 COMMON）。
void transitionTextureTo(CommandContext* ctx, Dx12Object* tex,
    D3D12_RESOURCE_STATES to) {
    if (!tex || !tex->resource) return;
    transitionTo(ctx, tex->resource.Get(), D3D12_RESOURCE_STATE_COMMON, to);
}

// 阻塞等待 GPU 队列空闲：Signal 新 fence 并等待其完成。
// 用于销毁 swapchain/设备前，确保 backbuffer 等资源不再被 GPU 使用。
// 等待有界（5s）：队列卡住时返回错误，避免销毁路径无限挂起。
bool deviceWaitIdle(std::string& err) {
    if (!gCtx.device || !gCtx.queue) {
        err = "deviceWaitIdle: device not initialized";
        return false;
    }
    dbgLogDebug("deviceWaitIdle: enter");
    // 关键：先读当前已完成值，再信号一个绝对高于它的值。
    // 原逻辑 fv = ++gCtx.queueFenceValue 存在竞态——若 GPU 已处理到更高的 fence
    // 值（Java 线程在 awaitCompletion 后提交更多帧），fv 会低于已完成值，
    // GetCompletedValue() >= fv 导致 while 循环立即退出，后续 ResizeBuffers
    // 看到 DWM 仍持有 backbuffer 引用而失败（DXGI_ERROR_INVALID_CALL）。
    UINT64 cv = gCtx.queueFence->GetCompletedValue();
    UINT64 fv = cv + 1;
    // 防御：若 fv 未超过 queueFenceValue（说明有并发提交更新了计数器），
    // 继续递增直到 fv > queueFenceValue，保证我们等待的值是尚未被 GPU 处理过的。
    UINT64 curQv = gCtx.queueFenceValue.load(std::memory_order_acquire);
    if (fv <= curQv) fv = curQv + 1;
    if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), fv))) {
        err = "deviceWaitIdle: Signal failed";
        return false;
    }
    thread_local HANDLE tWaitIdleEvt = nullptr;
    if (!tWaitIdleEvt) {
        tWaitIdleEvt = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!tWaitIdleEvt) {
            err = "deviceWaitIdle: CreateEvent failed";
            return false;
        }
    }
    while (gCtx.queueFence->GetCompletedValue() < fv) {
        gCtx.queueFence->SetEventOnCompletion(fv, tWaitIdleEvt);
        if (WaitForSingleObject(tWaitIdleEvt, 5000) != WAIT_OBJECT_0) {
            err = "deviceWaitIdle: timed out waiting for queue completion";
            dbgLog("deviceWaitIdle: TIMEOUT (queue stalled)");
            return false;
        }
    }
    // 关键：把全局计数器推进到刚等待过的值（CAS 避免覆盖并发更高值）。
    UINT64 expected = gCtx.queueFenceValue.load(std::memory_order_relaxed);
    while (fv > expected && !gCtx.queueFenceValue.compare_exchange_weak(
               expected, fv, std::memory_order_release, std::memory_order_relaxed)) {
    }
    dbgLogDebug("deviceWaitIdle: done (waited for fv=%llu)", (unsigned long long)fv);
    if (gCtx.copyQueueEnabled) {
        std::string copyErr;
        waitCopyQueueIdle(copyErr);
    }
    return true;
}

}  // namespace dx12mc
