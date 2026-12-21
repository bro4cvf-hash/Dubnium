#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

void dbgReadbackBufferBytes(Dx12Object* buf, long long offset, int len, const char* tag) {
    // P33: 禁止在 ASYNC 管道活跃时执行读回——static command list 会竞争
    //      gCtx.queue 与 render thread 的 submitCommandList。
    if (gAsyncRenderCtx != nullptr) return;
    if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) return;
    if (offset < 0 || offset >= buf->size) return;
    long long avail = buf->size - offset;
    if (len <= 0) len = (int)std::min(avail, 128LL);
    len = (int)std::min((long long)len, avail);
    if (len <= 0) return;

    void* ptr = nullptr;
    ID3D12Resource* unmapRes = nullptr;
    if (buf->heapType == D3D12_HEAP_TYPE_UPLOAD) {
        // UPLOAD：CPU 已写可见，直接 Map 读。P26 fix：必须带 offset 的 D3D12_RANGE，
        // 否则 Map 返回的指针恒指向缓冲区基址，offset>0 时读到错误位置
        // （日志 rbBuf[ubo] off=256 读到 base 内容 → 误判 UBO 为垃圾）。
        D3D12_RANGE range{ (SIZE_T)offset, (SIZE_T)(offset + len) };
        if (FAILED(buf->resource->Map(0, &range, &ptr))) return;
        unmapRes = buf->resource.Get();
    } else {
        std::string err;
        if (!deviceWaitIdle(err)) return;
        UINT64 total = ((UINT64)len + 255) & ~255ULL;
        static ComPtr<ID3D12Resource> staging;
        if (!staging || staging->GetDesc().Width < total) {
            D3D12_RESOURCE_DESC desc{};
            desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
            desc.Width = total;
            desc.Height = 1;
            desc.DepthOrArraySize = 1;
            desc.MipLevels = 1;
            desc.SampleDesc.Count = 1;
            desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
            desc.Flags = D3D12_RESOURCE_FLAG_NONE;
            D3D12_HEAP_PROPERTIES hp{};
            hp.Type = D3D12_HEAP_TYPE_READBACK;
            hp.CPUPageProperty = D3D12_CPU_PAGE_PROPERTY_UNKNOWN;
            hp.MemoryPoolPreference = D3D12_MEMORY_POOL_UNKNOWN;
            hp.CreationNodeMask = 0;
            hp.VisibleNodeMask = 0;
            if (FAILED(gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
                &desc, D3D12_RESOURCE_STATE_COPY_DEST, nullptr, IID_PPV_ARGS(&staging)))) return;
        }
        static ComPtr<ID3D12CommandAllocator> alloc;
        static ComPtr<ID3D12GraphicsCommandList> cl;
        if (!alloc && FAILED(gCtx.device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
                IID_PPV_ARGS(&alloc)))) return;
        if (!cl) {
            if (FAILED(gCtx.device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT,
                    alloc.Get(), nullptr, IID_PPV_ARGS(&cl)))) return;
        } else {
            alloc->Reset();
            cl->Reset(alloc.Get(), nullptr);
        }
        D3D12_RESOURCE_BARRIER b{};
        b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        b.Transition.pResource = buf->resource.Get();
        b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        b.Transition.StateBefore = D3D12_RESOURCE_STATE_COMMON;
        b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_SOURCE;
        cl->ResourceBarrier(1, &b);
        cl->CopyBufferRegion(staging.Get(), 0, buf->resource.Get(), (UINT64)offset, (UINT64)len);
        b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_SOURCE;
        b.Transition.StateAfter = D3D12_RESOURCE_STATE_COMMON;
        cl->ResourceBarrier(1, &b);
        cl->Close();

        ID3D12CommandList* lists[] = { cl.Get() };
        gCtx.queue->ExecuteCommandLists(1, lists);
        UINT64 fv = ++gCtx.queueFenceValue;
        if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), fv))) return;
        if (!waitForQueueFenceValue(fv, 5'000'000'000ULL, err)) return;
        if (FAILED(staging->Map(0, nullptr, &ptr))) return;
        unmapRes = staging.Get();
    }

    const float* f = (const float*)ptr;
    const uint8_t* b8 = (const uint8_t*)ptr;
    std::string fs;
    int nf = std::min(len / 4, 12);
    for (int i = 0; i < nf; ++i) {
        char t[32];
        snprintf(t, sizeof(t), "%g ", (double)f[i]);
        fs += t;
    }
    std::string hs;
    int nh = std::min(len, 16);
    for (int i = 0; i < nh; ++i) {
        char t[8];
        snprintf(t, sizeof(t), "%02X ", b8[i]);
        hs += t;
    }
    dbgLog("rbBuf[%s] off=%lld len=%d heap=%d floats=[%s] hex=[%s]",
        tag, offset, len, (int)buf->heapType, fs.c_str(), hs.c_str());
    unmapRes->Unmap(0, nullptr);
}

// 枚举所有 D3D12 支持的适配器，返回 JSON 字符串
std::string enumerateAdaptersJson() {
    std::string result = "[";
    bool first = true;
    try {
        ComPtr<IDXGIFactory4> factory;
        if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) {
            return "[{\"error\":\"CreateDXGIFactory1 failed\"}]";
        }
        for (UINT i = 0; ; ++i) {
            ComPtr<IDXGIAdapter> adapter;
            if (FAILED(factory->EnumAdapters(i, &adapter))) break;
            DXGI_ADAPTER_DESC desc{};
            HRESULT hr = adapter->GetDesc(&desc);
            if (FAILED(hr)) continue;
            // 只返回支持 D3D12 的适配器（优先 FL 12_0，回退 FL 11_0 以兼容旧款 Radeon 520/530）
            ComPtr<ID3D12Device> probe;
            hr = D3D12CreateDevice(adapter.Get(), D3D_FEATURE_LEVEL_12_0,
                IID_PPV_ARGS(&probe));
            if (FAILED(hr)) {
                hr = D3D12CreateDevice(adapter.Get(), D3D_FEATURE_LEVEL_11_0,
                    IID_PPV_ARGS(&probe));
            }
            if (FAILED(hr)) continue;
            if (!first) result += ",";
            first = false;
            char nameBuf[256] = {};
            WideCharToMultiByte(CP_UTF8, 0, desc.Description, -1,
                nameBuf, sizeof(nameBuf), nullptr, nullptr);
            long long vramGb = (long long)(desc.DedicatedVideoMemory / (1024LL * 1024 * 1024));
            result += "{\"name\":\"";
            result += nameBuf;
            result += "\",\"luid\":\"";
            char luidBuf[32];
            snprintf(luidBuf, sizeof(luidBuf), "%08X%08X",
                desc.AdapterLuid.LowPart, desc.AdapterLuid.HighPart);
            result += luidBuf;
            result += "\",\"vid\":0x";
            char vidBuf[16];
            snprintf(vidBuf, sizeof(vidBuf), "%08X", desc.VendorId);
            result += vidBuf;
            result += "\",\"did\":0x";
            char didBuf[16];
            snprintf(didBuf, sizeof(didBuf), "%08X", desc.DeviceId);
            result += didBuf;
            result += "\",\"vram_gb\":";
            result += std::to_string(vramGb);
            result += "}";
        }
    } catch (...) {
        return "[{\"error\":\"exception during enumeration\"}]";
    }
    result += "]";
    return result;
}

}  // namespace dx12mc
