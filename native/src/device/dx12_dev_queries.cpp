#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

DeviceContext& deviceContextForJni() {
    return gCtx;
}

int openListCount() {
    return gOpenListCount.load(std::memory_order_acquire);
}

std::string deviceCapabilities() {
    int fl = (int)gCtx.featureLevel;
    // MeshShaderTier: 0 / 10(Tier 1)；SamplerFeedbackTier: 0 / 90(0.9) / 100(1.0)。
    const char* meshText = gCtx.meshShaderTier > 0 ? "1" : "none";
    const char* sfText = gCtx.samplerFeedbackTier >= 100 ? "1.0"
                       : (gCtx.samplerFeedbackTier >= 90 ? "0.9" : "none");
    char buf[256];
    snprintf(buf, sizeof(buf),
        "featureLevel=%d_%d;raytracing=%d.%d;device5=%d;meshShader=%s;vrs=%d;samplerFeedback=%s;vramMB=%llu;bindingTier=%d;uma=%d",
        (fl >> 12) & 0xF, (fl >> 8) & 0xF,
        gCtx.raytracingTier / 10, gCtx.raytracingTier % 10,
        gCtx.device5 ? 1 : 0, meshText, gCtx.vrsTier, sfText,
        (unsigned long long)(gCtx.dedicatedVramBytes / (1024ull * 1024ull)),
        gCtx.resourceBindingTier,
        gCtx.isUma ? 1 : 0);
    return buf;
}

uintptr_t getDeviceHandle() {
    return reinterpret_cast<uintptr_t>(gCtx.device.Get());
}

uintptr_t getQueueHandle() {
    return reinterpret_cast<uintptr_t>(gCtx.queue.Get());
}

bool isCopyQueueEnabled() {
    return gCtx.copyQueueEnabled && gCtx.copyQueue && gCtx.copyCmdList && gCtx.copyFence;
}

UINT64 completedCopyFenceValue() {
    if (!gCtx.copyFence) return 0;
    return gCtx.copyFence->GetCompletedValue();
}

void directQueueWaitForCopy(UINT64 copyFenceVal) {
    if (copyFenceVal == 0 || !gCtx.queue || !gCtx.copyFence) return;
    UINT64 done = gCtx.copyFence->GetCompletedValue();
    if (done == UINT64_MAX || done >= copyFenceVal) return;
    gCtx.queue->Wait(gCtx.copyFence.Get(), copyFenceVal);
}

bool waitCopyQueueIdle(std::string& err) {
    std::lock_guard<std::mutex> lock(gCtx.copyQueueMutex);
    if (!gCtx.copyQueueEnabled || !gCtx.copyQueue || !gCtx.copyFence) return true;
    UINT64 target = gCtx.copyFenceValue.load(std::memory_order_acquire);
    if (target == 0) return true;
    UINT64 done = gCtx.copyFence->GetCompletedValue();
    if (done == UINT64_MAX) {
        err = "waitCopyQueueIdle: device removed";
        return false;
    }
    if (done >= target) return true;
    HANDLE evt = gCtx.copyFenceEvent ? gCtx.copyFenceEvent : CreateEventW(nullptr, FALSE, FALSE, nullptr);
    bool ownEvt = (evt != gCtx.copyFenceEvent);
    if (!evt) {
        err = "waitCopyQueueIdle: CreateEvent failed";
        return false;
    }
    bool ok = true;
    while (gCtx.copyFence->GetCompletedValue() < target) {
        if (FAILED(gCtx.copyFence->SetEventOnCompletion(target, evt))) {
            ok = false;
            break;
        }
        if (WaitForSingleObject(evt, 5000) != WAIT_OBJECT_0) {
            err = "waitCopyQueueIdle: timed out";
            dbgLog("waitCopyQueueIdle: TIMEOUT (copy queue stalled)");
            ok = false;
            break;
        }
    }
    if (ownEvt) CloseHandle(evt);
    return ok;
}

UINT64 submitCopyQueueBatch(const CopyBufferRegionOp* ops, size_t count) {
    if (!ops || count == 0) return 0;
    std::lock_guard<std::mutex> lock(gCtx.copyQueueMutex);
    if (!gCtx.copyQueueEnabled || !gCtx.copyQueue || !gCtx.copyCmdList || !gCtx.copyFence) {
        return 0;
    }

    const UINT slot = gCtx.copyNextSlot % DeviceContext::kCopyQueueRingSize;
    const UINT64 prevSlotFence = gCtx.copySlotFence[slot];
    if (prevSlotFence > 0) {
        UINT64 done = gCtx.copyFence->GetCompletedValue();
        if (done == UINT64_MAX) return 0;
        if (done < prevSlotFence) {
            if (FAILED(gCtx.copyFence->SetEventOnCompletion(prevSlotFence, gCtx.copyFenceEvent))) {
                return 0;
            }
            if (WaitForSingleObject(gCtx.copyFenceEvent, 5000) != WAIT_OBJECT_0) {
                dbgLog("submitCopyQueueBatch: TIMEOUT waiting for copy allocator slot %u", slot);
                return 0;
            }
        }
    }

    ID3D12CommandAllocator* alloc = gCtx.copyAllocators[slot].Get();
    if (!alloc || FAILED(alloc->Reset())) return 0;
    if (FAILED(gCtx.copyCmdList->Reset(alloc, nullptr))) return 0;

    size_t recorded = 0;
    for (size_t i = 0; i < count; ++i) {
        const CopyBufferRegionOp& op = ops[i];
        if (!op.src || !op.dst || op.size == 0) continue;
        gCtx.copyCmdList->CopyBufferRegion(op.dst, op.dstOffset, op.src, op.srcOffset, op.size);
        ++recorded;
    }
    if (FAILED(gCtx.copyCmdList->Close()) || recorded == 0) return 0;

    // GPU-side wait so COPY never overwrites a buffer still being read by an in-flight DIRECT list.
    const UINT64 prevDirectFence = gCtx.queueFenceValue.load(std::memory_order_acquire);
    if (prevDirectFence > 0 && gCtx.queueFence) {
        const UINT64 directDone = gCtx.queueFence->GetCompletedValue();
        if (directDone != UINT64_MAX && directDone < prevDirectFence) {
            gCtx.copyQueue->Wait(gCtx.queueFence.Get(), prevDirectFence);
        }
    }

    ID3D12CommandList* lists[] = { gCtx.copyCmdList.Get() };
    gCtx.copyQueue->ExecuteCommandLists(1, lists);
    const UINT64 fv = gCtx.copyFenceValue.fetch_add(1, std::memory_order_acq_rel) + 1;
    if (FAILED(gCtx.copyQueue->Signal(gCtx.copyFence.Get(), fv))) {
        return 0;
    }
    gCtx.copySlotFence[slot] = fv;
    gCtx.copyNextSlot = (slot + 1) % DeviceContext::kCopyQueueRingSize;
    return fv;
}

uintptr_t createHiddenWindow(int width, int height) {
    WNDCLASSW wc{};
    wc.lpfnWndProc   = DefWindowProcW;
    wc.hInstance      = GetModuleHandleW(nullptr);
    wc.lpszClassName  = L"Dx12HiddenTest";
    wc.hCursor = LoadCursorW(nullptr, (LPCWSTR)32512);  // IDC_ARROW
    if (!RegisterClassW(&wc)) return 0;
    HWND hwnd = CreateWindowExW(
        WS_EX_APPWINDOW,
        L"Dx12HiddenTest",
        L"DX12 Render Test",
        WS_POPUP,
        0, 0, width, height,
        nullptr, nullptr, GetModuleHandleW(nullptr), nullptr);
    if (!hwnd) { UnregisterClassW(L"Dx12HiddenTest", wc.hInstance); return 0; }
    ShowWindow(hwnd, SW_HIDE);
    UpdateWindow(hwnd);
    return reinterpret_cast<uintptr_t>(hwnd);
}

void destroyHiddenWindow(uintptr_t hwnd) {
    if (hwnd) {
        DestroyWindow(reinterpret_cast<HWND>(hwnd));
        UnregisterClassW(L"Dx12HiddenTest", GetModuleHandleW(nullptr));
    }
}

D3D12_CPU_DESCRIPTOR_HANDLE allocRtvHandle(std::string& err) {
    if (gNextRtv >= kRtvHeapSize) {
        err = "RTV descriptor heap exhausted";
        return D3D12_CPU_DESCRIPTOR_HANDLE{};
    }
    D3D12_CPU_DESCRIPTOR_HANDLE h = gCtx.rtvHeap->GetCPUDescriptorHandleForHeapStart();
    h.ptr += (SIZE_T)gNextRtv * gCtx.rtvInc;
    ++gNextRtv;
    return h;
}

// ---------------------------------------------------------------------------
// 格式映射：官方 GpuFormat ordinal -> DXGI_FORMAT
// 注意：DXGI 无 RGB/RGB16/RGB32 三通道格式，近似为 RGBA（同位数）。
// ---------------------------------------------------------------------------

DXGI_FORMAT toDxgiFormat(int gpuFormat) {
    switch (gpuFormat) {
        case 0:  return DXGI_FORMAT_R8_UNORM;              // R8_UNORM
        case 1:  return DXGI_FORMAT_R8_SNORM;              // R8_SNORM
        case 2:  return DXGI_FORMAT_R8G8_UNORM;            // RG8_UNORM
        case 3:  return DXGI_FORMAT_R8G8_SNORM;            // RG8_SNORM
        case 4:  return DXGI_FORMAT_R8G8B8A8_UNORM;        // RGB8_UNORM (近似)
        case 5:  return DXGI_FORMAT_R8G8B8A8_SNORM;        // RGB8_SNORM (近似)
        case 6:  return DXGI_FORMAT_R8G8B8A8_UNORM;        // RGBA8_UNORM
        case 7:  return DXGI_FORMAT_R8G8B8A8_SNORM;        // RGBA8_SNORM
        case 8:  return DXGI_FORMAT_R16_UNORM;             // R16_UNORM
        case 9:  return DXGI_FORMAT_R16_SNORM;             // R16_SNORM
        case 10: return DXGI_FORMAT_R16G16_UNORM;          // RG16_UNORM
        case 11: return DXGI_FORMAT_R16G16_SNORM;          // RG16_SNORM
        case 12: return DXGI_FORMAT_R16G16B16A16_UNORM;    // RGB16_UNORM (近似)
        case 13: return DXGI_FORMAT_R16G16B16A16_SNORM;    // RGB16_SNORM (近似)
        case 14: return DXGI_FORMAT_R16G16B16A16_UNORM;    // RGBA16_UNORM
        case 15: return DXGI_FORMAT_R16G16B16A16_SNORM;    // RGBA16_SNORM
        case 16: return DXGI_FORMAT_R8_UINT;               // R8_UINT
        case 17: return DXGI_FORMAT_R8_SINT;               // R8_SINT
        case 18: return DXGI_FORMAT_R8G8_UINT;             // RG8_UINT
        case 19: return DXGI_FORMAT_R8G8_SINT;             // RG8_SINT
        case 20: return DXGI_FORMAT_R8G8B8A8_UINT;         // RGB8_UINT (近似)
        case 21: return DXGI_FORMAT_R8G8B8A8_SINT;         // RGB8_SINT (近似)
        case 22: return DXGI_FORMAT_R8G8B8A8_UINT;         // RGBA8_UINT
        case 23: return DXGI_FORMAT_R8G8B8A8_SINT;         // RGBA8_SINT
        case 24: return DXGI_FORMAT_R16_UINT;              // R16_UINT
        case 25: return DXGI_FORMAT_R16_SINT;              // R16_SINT
        case 26: return DXGI_FORMAT_R16G16_UINT;           // RG16_UINT
        case 27: return DXGI_FORMAT_R16G16_SINT;           // RG16_SINT
        case 28: return DXGI_FORMAT_R16G16B16A16_UINT;     // RGB16_UINT (近似)
        case 29: return DXGI_FORMAT_R16G16B16A16_SINT;     // RGB16_SINT (近似)
        case 30: return DXGI_FORMAT_R16G16B16A16_UINT;     // RGBA16_UINT
        case 31: return DXGI_FORMAT_R16G16B16A16_SINT;     // RGBA16_SINT
        case 32: return DXGI_FORMAT_R32_UINT;              // R32_UINT
        case 33: return DXGI_FORMAT_R32_SINT;              // R32_SINT
        case 34: return DXGI_FORMAT_R32G32_UINT;           // RG32_UINT
        case 35: return DXGI_FORMAT_R32G32_SINT;           // RG32_SINT
        case 36: return DXGI_FORMAT_R32G32B32A32_UINT;     // RGB32_UINT (近似)
        case 37: return DXGI_FORMAT_R32G32B32A32_SINT;     // RGB32_SINT (近似)
        case 38: return DXGI_FORMAT_R32G32B32A32_UINT;     // RGBA32_UINT
        case 39: return DXGI_FORMAT_R32G32B32A32_SINT;     // RGBA32_SINT
        case 40: return DXGI_FORMAT_R16_FLOAT;             // R16_FLOAT
        case 41: return DXGI_FORMAT_R16G16_FLOAT;          // RG16_FLOAT
        case 42: return DXGI_FORMAT_R16G16B16A16_FLOAT;    // RGB16_FLOAT (近似)
        case 43: return DXGI_FORMAT_R16G16B16A16_FLOAT;    // RGBA16_FLOAT
        case 44: return DXGI_FORMAT_R32_FLOAT;             // R32_FLOAT
        case 45: return DXGI_FORMAT_R32G32_FLOAT;          // RG32_FLOAT
        case 46: return DXGI_FORMAT_R32G32B32_FLOAT;    // RGB32_FLOAT (12B)
        case 47: return DXGI_FORMAT_R32G32B32A32_FLOAT; // RGBA32_FLOAT (16B)
        case 48: return DXGI_FORMAT_R10G10B10A2_UNORM;     // RGB10A2_UNORM
        case 49: return DXGI_FORMAT_R10G10B10A2_UINT;      // RGB10A2_UINT
        case 50: return DXGI_FORMAT_R11G11B10_FLOAT;       // RG11B10_FLOAT
        case 51: return DXGI_FORMAT_D32_FLOAT;             // D32_FLOAT
        case 52: return DXGI_FORMAT_D32_FLOAT_S8X24_UINT;  // D32_FLOAT_S8_UINT
        case 53: return DXGI_FORMAT_D24_UNORM_S8_UINT;     // D24_UNORM_S8_UINT
        case 54: return DXGI_FORMAT_D16_UNORM;             // D16_UNORM
        case 55: return DXGI_FORMAT_UNKNOWN;               // S8_UINT (无独立格式)
        default: return DXGI_FORMAT_UNKNOWN;
    }
}

// 顶点输入布局格式：RGB32_* 使用精确三分量格式。
// R32G32B32_FLOAT/UINT/SINT 在 D3D11/D3D12 中都是合法的顶点输入格式
// （仅不能用于纹理/RT 采样）。P25 fix：此前把 RGB32_FLOAT 加宽成 RGBA32_FLOAT，
// 导致 POSITION 元素吃掉 16 字节（offset0-15），与 offset=12 的 TEXCOORD 重叠，
// position.w 读到 TEXCOORD/未初始化内存 → NaN → 齐次裁剪丢弃全部三角形 → 黑屏。
// 用精确三分量后 D3D12 自动为 HLSL float4 语义补 w=1.0。
DXGI_FORMAT toDxgiVertexFormat(int gpuFormat) {
    switch (gpuFormat) {
        case 36: return DXGI_FORMAT_R32G32B32_UINT;     // RGB32_UINT (12B)
        case 37: return DXGI_FORMAT_R32G32B32_SINT;     // RGB32_SINT (12B)
        case 45: return DXGI_FORMAT_R32G32_FLOAT;     // RG32_FLOAT (8B)
        case 46: return DXGI_FORMAT_R32G32B32_FLOAT;  // RGB32_FLOAT (12B)
        default: return toDxgiFormat(gpuFormat);
    }
}

}  // namespace dx12mc
