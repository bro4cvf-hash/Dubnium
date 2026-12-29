#include "dx12_device_internal.h"
#include "dx12_gpu_be.h"
#include "dx12_gpu_entities.h"
#include "dx12_gpu_items.h"

namespace dx12mc {
namespace dev {

// Defined in dx12_dev_init.cpp.
extern std::atomic<bool> gTimerPeriodSet;

// Dedicated D3D12 COPY command queue (default OFF — opt-in via DX12_COPY_QUEUE=1).
// Measured on RTX 5060 (dx12_bench 12. terrain_upload_16sec): inline DIRECT copies
// avg 132.0 us (p99 216.5 us) vs cross-queue COPY+fence ping-pong 626.6 us (p99 1415.2 us)
// due to WDDM cross-engine Wait/Signal bubble on small per-frame chunk uploads.
bool initCopyQueue(ID3D12Device* device) {
    const char* cqEnv = std::getenv("DX12_COPY_QUEUE");
    const bool wantCopyQueue = (cqEnv && cqEnv[0] == '1' && cqEnv[1] == '\0');
    gCtx.copyQueueEnabled = false;
    if (!wantCopyQueue) {
        dbgLog("device: dedicated COPY queue disabled via DX12_COPY_QUEUE=0");
        return false;
    }
    bool ok = true;
    D3D12_COMMAND_QUEUE_DESC cqd{};
    cqd.Type = D3D12_COMMAND_LIST_TYPE_COPY;
    cqd.Priority = D3D12_COMMAND_QUEUE_PRIORITY_NORMAL;
    cqd.Flags = D3D12_COMMAND_QUEUE_FLAG_NONE;
    if (FAILED(device->CreateCommandQueue(&cqd, IID_PPV_ARGS(&gCtx.copyQueue)))) {
        ok = false;
    }
    if (ok && gCtx.copyQueue) {
        gCtx.copyQueue->SetName(L"dx12mc_copy_queue");
    }
    for (UINT i = 0; ok && i < DeviceContext::kCopyQueueRingSize; ++i) {
        if (FAILED(device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_COPY,
                IID_PPV_ARGS(&gCtx.copyAllocators[i])))) {
            ok = false;
        }
        gCtx.copySlotFence[i] = 0;
    }
    if (ok && FAILED(device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_COPY,
            gCtx.copyAllocators[0].Get(), nullptr, IID_PPV_ARGS(&gCtx.copyCmdList)))) {
        ok = false;
    }
    if (ok && gCtx.copyCmdList) {
        gCtx.copyCmdList->SetName(L"dx12mc_copy_cmdlist");
        gCtx.copyCmdList->Close();
    }
    if (ok && FAILED(device->CreateFence(0, D3D12_FENCE_FLAG_NONE,
            IID_PPV_ARGS(&gCtx.copyFence)))) {
        ok = false;
    }
    if (ok) {
        gCtx.copyFenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!gCtx.copyFenceEvent) ok = false;
    }
    if (ok) {
        gCtx.copyQueueEnabled = true;
        gCtx.copyNextSlot = 0;
        gCtx.copyFenceValue.store(0, std::memory_order_release);
        dbgLog("device: dedicated COPY queue enabled (ring=%u)",
            DeviceContext::kCopyQueueRingSize);
        return true;
    }
    if (gCtx.copyFenceEvent) {
        CloseHandle(gCtx.copyFenceEvent);
        gCtx.copyFenceEvent = nullptr;
    }
    gCtx.copyFence.Reset();
    gCtx.copyCmdList.Reset();
    for (UINT i = 0; i < DeviceContext::kCopyQueueRingSize; ++i) {
        gCtx.copyAllocators[i].Reset();
        gCtx.copySlotFence[i] = 0;
    }
    gCtx.copyQueue.Reset();
    dbgLog("device: dedicated COPY queue init failed; falling back to DIRECT queue");
    return false;
}

}  // namespace dev

using namespace dev;

void destroyDevice() {
    dbgLog("destroyDevice: enter");
    if (gCtx.queueFenceEvent) {
        CloseHandle(gCtx.queueFenceEvent);
        gCtx.queueFenceEvent = nullptr;
    }
    // P46：进程退出时先尽力等 queue fence 追平（最多 1s），再强制释放全部。
    if (gCtx.queue && gCtx.queueFence) {
        UINT64 target = gCtx.queueFenceValue;
        if (gCtx.queueFence->GetCompletedValue() < target) {
            HANDLE evt = CreateEventW(nullptr, FALSE, FALSE, nullptr);
            if (evt) {
                if (SUCCEEDED(gCtx.queueFence->SetEventOnCompletion(target, evt))) {
                    WaitForSingleObject(evt, 1000);
                }
                CloseHandle(evt);
            }
        }
    }
    // Drain dedicated COPY queue before releasing resources / resetting device.
    {
        std::string copyErr;
        waitCopyQueueIdle(copyErr);
    }
    if (gCtx.copyFenceEvent) {
        CloseHandle(gCtx.copyFenceEvent);
        gCtx.copyFenceEvent = nullptr;
    }
    // 帧生成：历史纹理 / SRV 堆 / 独立 CommandContext 必须在设备销毁前释放。
    destroyFrameGenResources();
    // Reflex AntiLag: disable sleep mode and drop device ref before releasing device.
    reflexDetachDevice();
    // NGX：必须在 ID3D12Device 释放前关闭，否则 NGX 内部仍持有设备引用。
    ngxShutdown();
    // 进程退出前释放所有延迟删除对象。
    flushPendingDeletes(/*force=*/true);
    trimPooledBuffers(gPresentedFramesAtomic.load(std::memory_order_relaxed), 0, /*aggressive=*/true);
    stopAndJoinDestroyer();
    gHeapPool.shutdown();
    gpu_items::shutdown();
    gpu_be::shutdown();
    gpu_entities::shutdown();
    psocache::shutdown();
    scene::shutdown();
    gAdapter3.Reset();
    resetDxrDemo();
    rtResetAll();
    resetBlitSrvCache();
    gCtx.~DeviceContext();
    ::new (&gCtx) DeviceContext();
    // Unload NVAPI only after ID3D12Device has been fully released (prevents exit crash).
    reflexShutdown();
    if (gTimerPeriodSet.exchange(false, std::memory_order_acq_rel)) {
        timeEndPeriod(1);
    }
    dbgLog("destroyDevice: done");
}

}  // namespace dx12mc
