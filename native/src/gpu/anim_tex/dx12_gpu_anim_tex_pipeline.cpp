// Helper routines for GPU compute animated-texture atlas updates.

#include "dx12_gpu_anim_tex_internal.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <d3dcompiler.h>

#include <cstring>

namespace dx12mc::gpu_anim_tex {

void setErr(const std::string& msg) {
    if (gState.lastError != msg) {
        dbgLog("[dx12-gpu-anim-tex] %s", msg.c_str());
    }
    gState.lastError = msg;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
    const uint32_t slot = (index < kBindlessCount)
        ? (scene::kBindlessAnimTexBase + index)
        : (scene::kBindlessAnimTexFrameBase + (index - kDynDescBase));
    h.ptr += static_cast<SIZE_T>(slot) * scene::getSrvDescSize();
    return h;
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
    const uint32_t slot = (index < kBindlessCount)
        ? (scene::kBindlessAnimTexBase + index)
        : (scene::kBindlessAnimTexFrameBase + (index - kDynDescBase));
    h.ptr += static_cast<UINT64>(slot) * scene::getSrvDescSize();
    return h;
}

UINT dynDescIndex(UINT slot, UINT dispatchIdx, UINT offset) {
    return kDynDescBase + ((slot % kFrameSlots) * kMaxDispatchesPerFrame + dispatchIdx) * kDynDescStride + offset;
}

ComPtr<ID3D12Resource> createUploadBuffer(ID3D12Device* dev, UINT64 byteSize) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = D3D12_HEAP_TYPE_UPLOAD;

    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = byteSize;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;

    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_GENERIC_READ, nullptr, IID_PPV_ARGS(&res)))) {
        return nullptr;
    }
    return res;
}

ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label, const D3D_SHADER_MACRO* defines) {
    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    UINT flags = D3DCOMPILE_OPTIMIZATION_LEVEL3;
    HRESULT hr = psocache::compileShaderCached(src, std::strlen(src), label, defines, nullptr,
        entry, target, flags, 0, &blob, &errBlob);
    if (FAILED(hr)) {
        std::string msg = std::string("D3DCompile failed (") + label + "): ";
        if (errBlob && errBlob->GetBufferPointer()) {
            msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        setErr(msg);
        return nullptr;
    }
    return blob;
}

DXGI_FORMAT uavFormatFor(DXGI_FORMAT fmt) {
    switch (fmt) {
        case DXGI_FORMAT_R8G8B8A8_UNORM_SRGB:
        case DXGI_FORMAT_R8G8B8A8_TYPELESS:
            return DXGI_FORMAT_R8G8B8A8_UNORM;
        case DXGI_FORMAT_B8G8R8A8_UNORM_SRGB:
        case DXGI_FORMAT_B8G8R8A8_TYPELESS:
            return DXGI_FORMAT_B8G8R8A8_UNORM;
        case DXGI_FORMAT_R16G16B16A16_TYPELESS:
            return DXGI_FORMAT_R16G16B16A16_FLOAT;
        case DXGI_FORMAT_R32G32B32A32_TYPELESS:
            return DXGI_FORMAT_R32G32B32A32_FLOAT;
        default:
            return fmt;
    }
}

bool isSrgbFormat(DXGI_FORMAT fmt) {
    switch (fmt) {
        case DXGI_FORMAT_R8G8B8A8_UNORM_SRGB:
        case DXGI_FORMAT_B8G8R8A8_UNORM_SRGB:
        case DXGI_FORMAT_B8G8R8X8_UNORM_SRGB:
        case DXGI_FORMAT_BC1_UNORM_SRGB:
        case DXGI_FORMAT_BC2_UNORM_SRGB:
        case DXGI_FORMAT_BC3_UNORM_SRGB:
        case DXGI_FORMAT_BC7_UNORM_SRGB:
            return true;
        default:
            return false;
    }
}

void writeNullBindlessDescriptorsLocked(ID3D12Device* dev) {
    D3D12_SHADER_RESOURCE_VIEW_DESC nullSrv{};
    nullSrv.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    nullSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    nullSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    nullSrv.Texture2D.MipLevels = 1;
    for (UINT i = 0; i < gState.bindlessCapacity; ++i) {
        dev->CreateShaderResourceView(nullptr, &nullSrv, descCpu(kBindlessBase + i));
    }
}

void reclaimDeferredFreesLocked() {
    if (gState.deferredFrees.empty()) return;
    DeviceContext& dc = deviceContextForJni();
    uint64_t completed = dc.queueFence ? dc.queueFence->GetCompletedValue() : UINT64_MAX;
    size_t write = 0;
    for (size_t i = 0; i < gState.deferredFrees.size(); ++i) {
        if (gState.deferredFrees[i].fenceValue <= completed) {
            gState.deferredFrees[i].resource.Reset();
        } else {
            if (write != i) {
                gState.deferredFrees[write] = std::move(gState.deferredFrees[i]);
            }
            ++write;
        }
    }
    gState.deferredFrees.resize(write);
}

void maybeExecutePendingClearLocked() {
    if (!gState.pendingClear) {
        return;
    }
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        return;
    }
    if (openListCount() > 0) {
        return;
    }
    uint64_t completed = dc.queueFence ? dc.queueFence->GetCompletedValue() : UINT64_MAX;
    if (completed < gState.lastDispatchFence) {
        return;
    }

    uint64_t targetFence = dc.queueFenceValue + 1;
    for (auto& entry : gState.frames) {
        if (entry.retainedResource) {
            DeferredFree df{};
            df.fenceValue = targetFence;
            df.resource = std::move(entry.retainedResource);
            gState.deferredFrees.push_back(std::move(df));
        }
        entry.resource = nullptr;
        entry.inUse = false;
    }
    gState.resToSlot.clear();
    gState.nextFreeSlot = 0;
    gState.pendingClear = false;
    gState.cacheGen++;
    std::memset(gState.uavDescCache, 0, sizeof(gState.uavDescCache));

    if (scene::getBindlessHeap() != nullptr) {
        writeNullBindlessDescriptorsLocked(dc.device.Get());
    }
    reclaimDeferredFreesLocked();
}

void syncCommandListGenerationLocked(CommandContext* ctx) {
    if (!ctx) return;
    if (gState.lastCmdCtx != ctx ||
        gState.lastCmdFence != ctx->fenceValue ||
        gState.lastCmdSlot != ctx->currentListSlot) {
        gState.lastCmdCtx = ctx;
        gState.lastCmdFence = ctx->fenceValue;
        gState.lastCmdSlot = ctx->currentListSlot;

        UINT slot = ctx->currentListSlot % kFrameSlots;
        gState.dispatchCursor[slot] = 0;
        gState.updateCursor[slot] = 0;
    }
}

UploadBatchStats inspectAndUploadUpdatesLocked(UINT slot, const AnimSpriteUpdate* updates,
    uint32_t count) {
    UploadBatchStats st{};
    bool seenStep = false;

    for (uint32_t i = 0; i < count; ++i) {
        const AnimSpriteUpdate& u = updates[i];
        uint32_t paddedW = u.width + 2u * u.padding;
        uint32_t paddedH = u.height + 2u * u.padding;
        if (paddedW > st.maxTileW) st.maxTileW = paddedW;
        if (paddedH > st.maxTileH) st.maxTileH = paddedH;
        if (paddedW <= 16u && paddedH <= 16u) {
            ++st.smallCount;
            if (paddedW > st.smallMaxW) st.smallMaxW = paddedW;
            if (paddedH > st.smallMaxH) st.smallMaxH = paddedH;
        } else {
            ++st.largeCount;
            if (paddedW > st.largeMaxW) st.largeMaxW = paddedW;
            if (paddedH > st.largeMaxH) st.largeMaxH = paddedH;
        }
        const bool isInterp = (u.flags & kFlagInterpolate) != 0u;
        if (isInterp) {
            ++st.interpCount;
            if (seenStep) {
                st.interpPrefixContiguous = false;
            }
        } else {
            seenStep = true;
        }
    }

    st.splitTileSizes = (st.smallCount > 0 && st.largeCount > 0);
    st.baseUpdate = gState.updateCursor[slot];
    AnimSpriteUpdate* dstPtr = gState.updatePtr[slot] + st.baseUpdate;
    if (st.splitTileSizes) {
        if (gState.scratchUpdates.size() < count) {
            gState.scratchUpdates.resize(count);
        }
        uint32_t wSmall = 0;
        uint32_t wLarge = st.smallCount;
        for (uint32_t i = 0; i < count; ++i) {
            const AnimSpriteUpdate& u = updates[i];
            uint32_t paddedW = u.width + 2u * u.padding;
            uint32_t paddedH = u.height + 2u * u.padding;
            if (paddedW <= 16u && paddedH <= 16u) {
                gState.scratchUpdates[wSmall++] = u;
            } else {
                gState.scratchUpdates[wLarge++] = u;
            }
        }
        std::memcpy(dstPtr, gState.scratchUpdates.data(),
            static_cast<size_t>(count) * sizeof(AnimSpriteUpdate));
    } else {
        std::memcpy(dstPtr, updates,
            static_cast<size_t>(count) * sizeof(AnimSpriteUpdate));
    }
    gState.updateCursor[slot] += count;
    return st;
}

void emitAtlasFinalizeBarrierLocked(CommandContext* ctx, ID3D12Resource* atlasRes) {
    // Transitioning out of UNORDERED_ACCESS already performs a full UAV
    // execution/memory flush in D3D12, so no separate TYPE_UAV barrier is needed.
    D3D12_RESOURCE_BARRIER post[1];
    UINT postCount = 0;
    appendTransition(ctx, atlasRes,
        D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_COMMON,
        post, postCount, 1);
    if (postCount > 0) {
        ctx->commandList->ResourceBarrier(postCount, post);
    }

    // Compute dispatch only clobbers the bound PSO, not graphics IA/OM/RS/table state.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
}

}  // namespace dx12mc::gpu_anim_tex
