#include "dx12_device_internal.h"

namespace dx12mc::dev {

// 是否有 depth 面（官方 GpuFormat.hasDepthAspect）
bool hasDepthAspect(int fmt) { return fmt == 51 || fmt == 52 || fmt == 53 || fmt == 54; }

D3D12_HEAP_TYPE pickBufferHeapType(int usage) {
    if (usage & 2) return D3D12_HEAP_TYPE_UPLOAD;     // MAP_WRITE → CPU 直接写入
    if (usage & 1) return D3D12_HEAP_TYPE_READBACK;   // MAP_READ（无 MAP_WRITE）→ CPU 直接读回
    return D3D12_HEAP_TYPE_DEFAULT;                   // uniform/vertex → GPU 专属，copy 上传
}

D3D12_RESOURCE_STATES initialStateFor(D3D12_HEAP_TYPE heap) {
    switch (heap) {
        case D3D12_HEAP_TYPE_UPLOAD:   return D3D12_RESOURCE_STATE_GENERIC_READ;
        case D3D12_HEAP_TYPE_READBACK: return D3D12_RESOURCE_STATE_COPY_DEST;
        default:                       return D3D12_RESOURCE_STATE_COMMON;
    }
}

D3D12_RESOURCE_FLAGS textureFlags(int usage, int format) {
    D3D12_RESOURCE_FLAGS flags = D3D12_RESOURCE_FLAG_NONE;
    if (usage & 8) {  // RENDER_ATTACHMENT
        flags |= hasDepthAspect(format) ? D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL
                                        : D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET;
    }
    // P68：光影包的自定义位 32 = UAV（光追 pass 的 RWTexture2D 输出目标）。
    // 原版 GpuTexture 没有 UAV 概念，这里复用其 usage 位域的空闲位。
    if (usage & 32) {
        flags |= D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;
    }
    return flags;
}

}  // namespace dx12mc::dev

namespace dx12mc {

using namespace dev;

// ---------------------------------------------------------------------------
// 资源创建
// ---------------------------------------------------------------------------

Dx12Object* createTexture(int usage, int format, int width, int height,
    int depthOrLayers, int mipLevels, std::string& err) {
    std::string e;
    if (!ensureDevice(e)) { err = e; return nullptr; }

    DXGI_FORMAT dxgi = toDxgiFormat(format);
    if (dxgi == DXGI_FORMAT_UNKNOWN) { err = "unsupported format ordinal " + std::to_string(format); return nullptr; }

    // usage 位 64 = 3D 体积纹理（光影包的 sampler3D 噪声卷）。原版 GpuTexture 的
    // 位域里没有这个语义，这里复用空闲位：Dimension 切 TEXTURE3D，depthOrLayers
    // 直接作为深度（不是数组层）。
    const bool isVolume = (usage & 64) != 0;
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = isVolume ? D3D12_RESOURCE_DIMENSION_TEXTURE3D
                              : D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    desc.Width = std::max(1u, (UINT)width);
    desc.Height = std::max(1u, (UINT)height);
    desc.DepthOrArraySize = std::max(1u, (UINT)depthOrLayers);
    desc.MipLevels = std::max(1u, (UINT)mipLevels);
    desc.Format = dxgi;
    desc.SampleDesc.Count = 1;
    desc.Flags = textureFlags(usage, format);

    D3D12_HEAP_PROPERTIES heap{};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;

    auto obj = std::make_unique<Dx12Object>();
    obj->kind = Dx12Object::Kind::Texture;
    obj->usage = usage;
    obj->size = (long long)desc.Width * desc.Height * (isVolume ? desc.DepthOrArraySize : 1);
    obj->dxgiFormat = dxgi;
    obj->texWidth = static_cast<UINT>(desc.Width);
    obj->texHeight = desc.Height;
    obj->texMipLevels = desc.MipLevels;
    obj->texArraySize = desc.DepthOrArraySize;
    obj->texSampleCount = static_cast<UINT16>(desc.SampleDesc.Count);
    obj->isUav = (desc.Flags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) != 0;
    HRESULT hr = gCtx.device->CreateCommittedResource(
        &heap, D3D12_HEAP_FLAG_NONE, &desc, D3D12_RESOURCE_STATE_COMMON,
        nullptr, IID_PPV_ARGS(&obj->resource));
    if (FAILED(hr)) {
        err = "CreateCommittedResource(texture): " + hrText(hr);
        if (hr == DXGI_ERROR_DEVICE_REMOVED || hr == DXGI_ERROR_DEVICE_RESET ||
            hr == DXGI_ERROR_DEVICE_HUNG) {
            err += " — " + deviceStatusText();
        }
        return nullptr;
    }
    // P6 诊断：只打印 RENDER_ATTACHMENT（usage & 8）纹理——GUI 中间渲染目标/
    // 主场景 RT 都带此标志，blit 源纹理也在其中（定位 54EE180 之类 handle）。
    if (usage & 8) {
        dbgLogInfo("createTexture: RTA handle=%p w=%d h=%d layers=%d mips=%d fmt=%d usage=0x%x",
            (void*)obj.get(), width, height, depthOrLayers, mipLevels, format, usage);
    }
    if (usage & 16) {  // CUBEMAP_COMPATIBLE
        dbgLog("createTexture: CUBE handle=%p w=%d h=%d layers=%d mips=%d fmt=%d usage=0x%x",
            (void*)obj.get(), width, height, depthOrLayers, mipLevels, format, usage);
    }
    return obj.release();
}

Dx12Object* createBuffer(int usage, long long size, std::string& err) {
    std::string e;
    if (!ensureDevice(e)) { err = e; return nullptr; }
    if (size <= 0) { err = "buffer size must be positive"; return nullptr; }

    D3D12_HEAP_TYPE heapType = pickBufferHeapType(usage);
    // P69：UAV buffer（compute 写入的顶点/计数缓冲）。DEFAULT 堆才允许 UAV。
    D3D12_RESOURCE_FLAGS bufferFlags =
        (usage & kBufferUsageUav) ? D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS
                                  : D3D12_RESOURCE_FLAG_NONE;

    // P60：优先复用池中 (heapType, 容量) 完全匹配的空闲 buffer，跳过
    // CreateCommittedResource（D3D12 最小分配粒度 64KB + DEFAULT 堆零初始化）。
    // 池内对象均为 fence 已覆盖（GPU 不再引用）者，复用安全。
    const UINT64 alignedSize = ((UINT64)size + 255ULL) & ~255ULL;
    if (Dx12Object* reused = takePooledBuffer(heapType, alignedSize, bufferFlags)) {
        reused->usage = usage;
        reused->size = size;
        // Preserve reused->mappedPtr so persistently mapped pooled buffers avoid re-Map().
        if (!reused->gpuVA && reused->resource) {
            reused->gpuVA = reused->resource->GetGPUVirtualAddress();
        }
        DBG_LOG_DEBUG("createBuffer: reused pooled buffer size=%lld usage=0x%x",
            (long long)size, usage);
        return reused;
    }

    D3D12_HEAP_PROPERTIES heap{};
    heap.Type = heapType;

    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    // P6：统一 256 对齐分配（D3D12 资源分配粒度本就 64KB，无额外浪费），
    // 保证任意 uniform 切片的 CBV（SizeInBytes 向上取整 256）不越界。
    desc.Width = alignedSize;
    desc.Height = 1;
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.SampleDesc.Count = 1;
    desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    desc.Flags = bufferFlags;

    auto obj = std::make_unique<Dx12Object>();
    obj->kind = Dx12Object::Kind::Buffer;
    obj->usage = usage;
    obj->size = size;
    obj->heapType = heapType;
    bool usedPlaced = false;
    heappool::PlacedHandle placedHandle{};
    HRESULT hr = gHeapPool.createPlacedBuffer(
        heap, D3D12_HEAP_FLAG_NONE, desc, initialStateFor(heapType),
        &obj->resource, placedHandle, usedPlaced);
    if (usedPlaced && SUCCEEDED(hr) && obj->resource) {
        obj->placedHandle = placedHandle;
    } else {
        static const double sQpcToMs = []() {
            LARGE_INTEGER f{};
            QueryPerformanceFrequency(&f);
            return f.QuadPart > 0 ? 1000.0 / static_cast<double>(f.QuadPart) : 0.0;
        }();
        LARGE_INTEGER qpcStart{}, qpcEnd{};
        QueryPerformanceCounter(&qpcStart);
        hr = gCtx.device->CreateCommittedResource(
            &heap, D3D12_HEAP_FLAG_NONE, &desc, initialStateFor(heapType),
            nullptr, IID_PPV_ARGS(&obj->resource));
        QueryPerformanceCounter(&qpcEnd);
        const double dtMs = static_cast<double>(qpcEnd.QuadPart - qpcStart.QuadPart) * sQpcToMs;
        if (dtMs >= 1.0) {
            static std::atomic<ULONGLONG> sLastLogMs{0};
            const ULONGLONG nowMs = GetTickCount64();
            ULONGLONG prevMs = sLastLogMs.load(std::memory_order_relaxed);
            if (nowMs - prevMs >= 250 &&
                sLastLogMs.compare_exchange_strong(prevMs, nowMs, std::memory_order_relaxed)) {
                size_t freeBufBytes = 0;
                {
                    std::lock_guard<std::mutex> lk(gFreeBufferMutex);
                    freeBufBytes = gFreeBufferBytes;
                }
                dbgLog("[AllocSlow] CreateCommittedResource dt=%.2fms heapType=%d size=%llu usedPlaced=%d freeBufferBytes=%zu",
                    dtMs,
                    static_cast<int>(heapType),
                    static_cast<unsigned long long>(desc.Width),
                    usedPlaced ? 1 : 0,
                    freeBufBytes);
            }
        }
    }
    if (FAILED(hr)) {
        err = "CreateCommittedResource(buffer): " + hrText(hr);
        if (hr == DXGI_ERROR_DEVICE_REMOVED || hr == DXGI_ERROR_DEVICE_RESET ||
            hr == DXGI_ERROR_DEVICE_HUNG) {
            err += " — " + deviceStatusText();
        }
        return nullptr;
    }
    obj->gpuVA = obj->resource->GetGPUVirtualAddress();
    obj->bufferCapacity = desc.Width;
    obj->isUav = (bufferFlags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) != 0;
    return obj.release();
}

}  // namespace dx12mc
