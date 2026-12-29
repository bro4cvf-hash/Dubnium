#pragma once

// Shared D3D12 resource, shader compilation, descriptor, and upload-staging helpers
// for all dx12_gpu_* modules. Header-only inline utilities; keeps every sub-engine
// on dx12_scene's universal root sig, bindless heap, and PSO shader cache.

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <d3dcompiler.h>
#include <wrl/client.h>

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "dx12_gpu_common.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

namespace dx12mc::gpu_d3d {

using Microsoft::WRL::ComPtr;

inline ComPtr<ID3D12Resource> createBufferRes(
    ID3D12Device* dev,
    D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes,
    D3D12_RESOURCE_FLAGS flags,
    D3D12_RESOURCE_STATES initState,
    const char* name = "gpu_buffer",
    std::string* outErr = nullptr) {
    if (!dev || sizeBytes == 0) {
        return nullptr;
    }
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = sizeBytes;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = flags;
    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            initState, nullptr, IID_PPV_ARGS(&res)))) {
        if (outErr) {
            *outErr = std::string("CreateCommittedResource failed: ") + (name ? name : "gpu_buffer");
        }
        return nullptr;
    }
    return res;
}

inline ComPtr<ID3D12Resource> createUploadBuffer(
    ID3D12Device* dev,
    uint64_t sizeBytes,
    const char* name = "gpu_upload",
    std::string* outErr = nullptr) {
    return createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, sizeBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, name, outErr);
}

inline ComPtr<ID3DBlob> compileShader(
    const char* src,
    const char* entry,
    const char* target,
    const char* label,
    const D3D_SHADER_MACRO* defines = nullptr,
    std::string* outErr = nullptr) {
    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    constexpr UINT flags = D3DCOMPILE_OPTIMIZATION_LEVEL3;
    HRESULT hr = psocache::compileShaderCached(
        src, std::strlen(src), label, defines, nullptr,
        entry, target, flags, 0, &blob, &errBlob);
    if (FAILED(hr)) {
        if (outErr) {
            std::string msg = std::string("D3DCompile failed (") + (label ? label : "") + "): ";
            if (errBlob && errBlob->GetBufferPointer()) {
                msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                    errBlob->GetBufferSize());
            }
            *outErr = std::move(msg);
        }
        return nullptr;
    }
    return blob;
}

inline D3D12_CPU_DESCRIPTOR_HANDLE bindlessCpu(uint32_t heapIndex) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
    h.ptr += static_cast<SIZE_T>(heapIndex) * scene::getSrvDescSize();
    return h;
}

inline D3D12_GPU_DESCRIPTOR_HANDLE bindlessGpu(uint32_t heapIndex) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
    h.ptr += static_cast<UINT64>(heapIndex) * scene::getSrvDescSize();
    return h;
}

inline void writeStructuredBufSrv(
    ID3D12Device* dev,
    ID3D12Resource* res,
    UINT count,
    UINT stride,
    D3D12_CPU_DESCRIPTOR_HANDLE dst) {
    D3D12_SHADER_RESOURCE_VIEW_DESC d{};
    d.Format = DXGI_FORMAT_UNKNOWN;
    d.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    d.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    d.Buffer.NumElements = count;
    d.Buffer.StructureByteStride = stride;
    dev->CreateShaderResourceView(res, &d, dst);
}

inline void writeStructuredBufUav(
    ID3D12Device* dev,
    ID3D12Resource* res,
    UINT count,
    UINT stride,
    D3D12_CPU_DESCRIPTOR_HANDLE dst) {
    D3D12_UNORDERED_ACCESS_VIEW_DESC d{};
    d.Format = DXGI_FORMAT_UNKNOWN;
    d.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
    d.Buffer.NumElements = count;
    d.Buffer.StructureByteStride = stride;
    dev->CreateUnorderedAccessView(res, nullptr, &d, dst);
}

inline void writeRawBufUav(
    ID3D12Device* dev,
    ID3D12Resource* res,
    UINT numUints,
    D3D12_CPU_DESCRIPTOR_HANDLE dst) {
    D3D12_UNORDERED_ACCESS_VIEW_DESC d{};
    d.Format = DXGI_FORMAT_R32_TYPELESS;
    d.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
    d.Buffer.NumElements = numUints;
    d.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
    dev->CreateUnorderedAccessView(res, nullptr, &d, dst);
}

// Reusable 4-slot mapped UPLOAD staging ring with best-fit capped overflow pooling.
// Shared across dx12_gpu_entities, dx12_gpu_be, and dx12_gpu_items.
struct OverflowBuf {
    ComPtr<ID3D12Resource> res;
    uint64_t size = 0;
    void* mapped = nullptr;
};

struct StagingRing {
    static constexpr UINT kSlots = scene::kSceneFrameSlots;
    ComPtr<ID3D12Resource> slotRes[kSlots];
    uint8_t* slotPtr[kSlots] = {};
    uint64_t slotCursor[kSlots] = {};
    uint64_t slotFence[kSlots] = {};
    std::vector<OverflowBuf> overflow[kSlots];
    std::vector<OverflowBuf> pool;
    uint64_t poolBytes = 0;

    bool ensureSlot(ID3D12Device* dev, UINT slot, uint64_t slotBytes,
                    const char* name, std::string* outErr = nullptr) {
        if (!dev || slot >= kSlots) return false;
        if (slotRes[slot] && slotPtr[slot]) return true;
        slotRes[slot] = createUploadBuffer(dev, slotBytes, name, outErr);
        if (!slotRes[slot]) return false;
        D3D12_RANGE noRead{ 0, 0 };
        if (FAILED(slotRes[slot]->Map(0, &noRead, reinterpret_cast<void**>(&slotPtr[slot])))
            || !slotPtr[slot]) {
            slotRes[slot].Reset();
            slotPtr[slot] = nullptr;
            if (outErr) *outErr = std::string("Map UPLOAD staging ring failed: ") + (name ? name : "");
            return false;
        }
        slotCursor[slot] = 0;
        return true;
    }

    template <typename IsPendingFn>
    void recycleSlot(UINT slot, uint64_t completedFence, uint64_t poolMaxBytes, IsPendingFn&& isPending) {
        if (slot >= kSlots || completedFence < slotFence[slot]) return;
        if (slotRes[slot] && isPending(slotRes[slot].Get())) return;
        for (const auto& ob : overflow[slot]) {
            if (ob.res && isPending(ob.res.Get())) return;
        }
        slotCursor[slot] = 0;
        for (auto& ob : overflow[slot]) {
            if (ob.res && ob.mapped && ob.size > 0 && poolBytes + ob.size <= poolMaxBytes) {
                poolBytes += ob.size;
                pool.push_back(std::move(ob));
            } else if (ob.res && ob.mapped) {
                ob.res->Unmap(0, nullptr);
            }
        }
        overflow[slot].clear();
    }

    bool stage(ID3D12Device* dev, UINT slot, uint64_t slotBytes,
               const void* data, size_t size, uint64_t align,
               const char* slotName, const char* overflowName,
               ID3D12Resource*& outRes, uint64_t& outOffset,
               std::string* outErr = nullptr) {
        if (!data || size == 0 || slot >= kSlots) return false;
        if (size <= slotBytes && !slotPtr[slot]) {
            ensureSlot(dev, slot, slotBytes, slotName, outErr);
        }
        uint64_t cur = gpu_common::alignUp(slotCursor[slot], align);
        if (cur + size <= slotBytes && slotPtr[slot]) {
            std::memcpy(slotPtr[slot] + cur, data, size);
            slotCursor[slot] = cur + size;
            outRes = slotRes[slot].Get();
            outOffset = cur;
            return true;
        }

        // Best-fit reuse from pooled overflow buffers.
        uint64_t allocSize = gpu_common::alignUp(static_cast<uint64_t>(size), 65536u);
        size_t bestIdx = SIZE_MAX;
        uint64_t bestSize = UINT64_MAX;
        for (size_t i = 0; i < pool.size(); ++i) {
            const auto& cand = pool[i];
            if (cand.res && cand.mapped && cand.size >= allocSize && cand.size < bestSize) {
                bestIdx = i;
                bestSize = cand.size;
            }
        }
        if (bestIdx != SIZE_MAX) {
            OverflowBuf reused = std::move(pool[bestIdx]);
            if (bestIdx + 1 < pool.size()) {
                pool[bestIdx] = std::move(pool.back());
            }
            pool.pop_back();
            poolBytes -= reused.size;
            std::memcpy(reused.mapped, data, size);
            outRes = reused.res.Get();
            outOffset = 0;
            overflow[slot].push_back(std::move(reused));
            return true;
        }

        ComPtr<ID3D12Resource> ov = createUploadBuffer(dev, allocSize, overflowName, outErr);
        if (!ov) return false;
        void* mapped = nullptr;
        D3D12_RANGE noRead{ 0, 0 };
        if (FAILED(ov->Map(0, &noRead, &mapped)) || !mapped) {
            if (outErr) *outErr = std::string("Map overflow staging failed: ") + (overflowName ? overflowName : "");
            return false;
        }
        std::memcpy(mapped, data, size);
        outRes = ov.Get();
        outOffset = 0;
        overflow[slot].push_back({ std::move(ov), allocSize, mapped });
        return true;
    }

    void reset() {
        for (UINT s = 0; s < kSlots; ++s) {
            if (slotRes[s] && slotPtr[s]) slotRes[s]->Unmap(0, nullptr);
            slotPtr[s] = nullptr;
            slotRes[s].Reset();
            slotCursor[s] = 0;
            slotFence[s] = 0;
            for (auto& ob : overflow[s]) {
                if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
            }
            overflow[s].clear();
        }
        for (auto& ob : pool) {
            if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
        }
        pool.clear();
        poolBytes = 0;
    }
};

}  // namespace dx12mc::gpu_d3d
