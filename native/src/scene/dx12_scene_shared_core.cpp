// Shared core (bindless heap, universal root signature, 1x1 white texture) for dx12_scene.

#include "dx12_scene_internal.h"

#include "dx12_device.h"

#include <cstring>

namespace dx12mc::scene {

bool ensureSharedCoreLocked(ID3D12Device* dev, int resourceBindingTier) {
    if (gScene.sharedCoreInitialized.load(std::memory_order_acquire)) {
        return true;
    }
    if (!dev) {
        setError("DeviceContext.device is null");
        return false;
    }

    // 1. Global bindless descriptor heap + universal root signature
    if (!gScene.bindlessHeap && !createGlobalBindlessHeap(dev)) {
        return false;
    }
    if (!gScene.rootSignature && !createUniversalRootSignature(dev, resourceBindingTier)) {
        return false;
    }

    // 2. Shared 1x1 white RGBA8 DEFAULT texture + tiny 256B staging buffer
    if (!gScene.whiteTex) {
        D3D12_HEAP_PROPERTIES defHp{};
        defHp.Type = D3D12_HEAP_TYPE_DEFAULT;
        defHp.CreationNodeMask = 1;
        defHp.VisibleNodeMask = 1;

        D3D12_RESOURCE_DESC texDesc{};
        texDesc.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        texDesc.Width = 1;
        texDesc.Height = 1;
        texDesc.DepthOrArraySize = 1;
        texDesc.MipLevels = 1;
        texDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        texDesc.SampleDesc.Count = 1;
        texDesc.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN;
        texDesc.Flags = D3D12_RESOURCE_FLAG_NONE;

        gScene.whiteTex.Reset();
        gScene.whiteTexStaging.Reset();
        gScene.whiteTexUploaded.store(false, std::memory_order_relaxed);
        HRESULT hr = dev->CreateCommittedResource(
            &defHp, D3D12_HEAP_FLAG_NONE, &texDesc,
            D3D12_RESOURCE_STATE_COMMON, nullptr,
            IID_PPV_ARGS(gScene.whiteTex.GetAddressOf()));
        if (FAILED(hr) || !gScene.whiteTex) {
            gScene.whiteTex.Reset();
            setError("Failed to create shared whiteTex");
            return false;
        }
        D3D12_RANGE noRead{0, 0};
        if (!createCommittedBuffer(dev, D3D12_HEAP_TYPE_UPLOAD,
                                   D3D12_TEXTURE_DATA_PITCH_ALIGNMENT,
                                   D3D12_RESOURCE_STATE_GENERIC_READ,
                                   D3D12_RESOURCE_FLAG_NONE,
                                   gScene.whiteTexStaging, &hr) || !gScene.whiteTexStaging) {
            gScene.whiteTex.Reset();
            gScene.whiteTexStaging.Reset();
            setError("Failed to create shared whiteTexStaging");
            return false;
        }
        void* wp = nullptr;
        if (FAILED(gScene.whiteTexStaging->Map(0, &noRead, &wp)) || !wp) {
            gScene.whiteTex.Reset();
            gScene.whiteTexStaging.Reset();
            setError("Failed to map shared whiteTexStaging");
            return false;
        }
        const uint32_t whitePixel = 0xFFFFFFFFu;
        std::memcpy(wp, &whitePixel, sizeof(whitePixel));
        D3D12_RANGE empty{};
        gScene.whiteTexStaging->Unmap(0, &empty);
    }

    gScene.sharedCoreInitialized.store(true, std::memory_order_release);
    return true;
}

bool ensureSharedCore() {
    if (gScene.sharedCoreInitialized.load(std::memory_order_acquire)) {
        return true;
    }
    std::lock_guard<std::mutex> lock(gSharedCoreMutex);
    if (gScene.sharedCoreInitialized.load(std::memory_order_acquire)) {
        return true;
    }
    std::string devErr;
    if (!ensureDevice(devErr)) {
        setError("ensureDevice failed: " + devErr);
        return false;
    }
    DeviceContext& dc = deviceContextForJni();
    return ensureSharedCoreLocked(dc.device.Get(), dc.resourceBindingTier);
}

bool isSharedCoreReady() {
    return gScene.sharedCoreInitialized.load(std::memory_order_acquire);
}

ID3D12DescriptorHeap* getBindlessHeap() {
    return gScene.sharedCoreInitialized.load(std::memory_order_acquire) ? gScene.bindlessHeap.Get() : nullptr;
}

ID3D12RootSignature* getUniversalRootSignature() {
    return gScene.sharedCoreInitialized.load(std::memory_order_acquire) ? gScene.rootSignature.Get() : nullptr;
}

ID3D12Resource* getWhiteTex() {
    return gScene.sharedCoreInitialized.load(std::memory_order_acquire) ? gScene.whiteTex.Get() : nullptr;
}

uint32_t getSrvDescSize() {
    return gScene.sharedCoreInitialized.load(std::memory_order_acquire) ? static_cast<uint32_t>(gScene.bindlessInc) : 0u;
}

D3D12_CPU_DESCRIPTOR_HANDLE getBindlessHeapStartCpu() {
    return gScene.sharedCoreInitialized.load(std::memory_order_acquire) ? gScene.bindlessCpuStart : D3D12_CPU_DESCRIPTOR_HANDLE{};
}

D3D12_GPU_DESCRIPTOR_HANDLE getBindlessHeapStartGpu() {
    return gScene.sharedCoreInitialized.load(std::memory_order_acquire) ? gScene.bindlessGpuStart : D3D12_GPU_DESCRIPTOR_HANDLE{};
}

void ensureWhiteTexUploaded(ID3D12GraphicsCommandList* list) {
    if (!gScene.sharedCoreInitialized.load(std::memory_order_acquire) || !list || !gScene.whiteTex || !gScene.whiteTexStaging) return;
    if (gScene.whiteTexUploaded.load(std::memory_order_acquire)) return;
    bool expected = false;
    if (!gScene.whiteTexUploaded.compare_exchange_strong(expected, true, std::memory_order_acq_rel)) {
        return;
    }

    D3D12_RESOURCE_BARRIER toCopy{};
    toCopy.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    toCopy.Transition.pResource = gScene.whiteTex.Get();
    toCopy.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    toCopy.Transition.StateBefore = D3D12_RESOURCE_STATE_COMMON;
    toCopy.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_DEST;
    list->ResourceBarrier(1, &toCopy);

    D3D12_TEXTURE_COPY_LOCATION dst{};
    dst.pResource = gScene.whiteTex.Get();
    dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    dst.SubresourceIndex = 0;

    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = gScene.whiteTexStaging.Get();
    src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
    src.PlacedFootprint.Offset = 0;
    src.PlacedFootprint.Footprint.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    src.PlacedFootprint.Footprint.Width = 1;
    src.PlacedFootprint.Footprint.Height = 1;
    src.PlacedFootprint.Footprint.Depth = 1;
    src.PlacedFootprint.Footprint.RowPitch = D3D12_TEXTURE_DATA_PITCH_ALIGNMENT;

    list->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);

    D3D12_RESOURCE_BARRIER toSrv{};
    toSrv.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    toSrv.Transition.pResource = gScene.whiteTex.Get();
    toSrv.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    toSrv.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_DEST;
    toSrv.Transition.StateAfter = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE
        | D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
    list->ResourceBarrier(1, &toSrv);
}

}  // namespace dx12mc::scene
