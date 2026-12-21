// Stateless GPU-driven D3D12 weather (rain & snow columns) implementation for DirectXmod (MC 26.2).

#include "dx12_gpu_weather_internal.h"

#include "dx12_device.h"
#include "dx12_pending_ranges.h"
#include "dx12_scene.h"

#include <algorithm>
#include <cstdio>
#include <cstring>

namespace dx12mc::gpu_weather {

State gState;

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxColumns) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device is not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    gState.maxColumns = (maxColumns > 0) ? maxColumns : kDefaultMaxColumns;
    gState.lastError.clear();

    // 1. Require dx12_scene universal root signature, bindlessHeap, and shared whiteTex.
    if (!scene::ensureSharedCore() || !scene::getBindlessHeap() ||
        !scene::getUniversalRootSignature() || !scene::getWhiteTex()) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-weather] dx12_scene shared core unavailable\n");
        }
        setErr("dx12_scene shared core unavailable for gpu_weather");
        return false;
    }

    // 2. Root signature & PSO matrix
    if (!createRootSignatureLocked(dev) || !createPsosLocked(dev)) {
        shutdownLocked();
        return false;
    }

    // 3. Per-frame UPLOAD buffers (column ring + frame CBV ring)
    const UINT64 colBytes = static_cast<UINT64>(gState.maxColumns) * sizeof(GpuWeatherColumn);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuWeatherFrameUniforms);

    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.columnBuf[s] = createUploadBuffer(dev, colBytes);
        if (!gState.columnBuf[s]) {
            setErr("Failed to create gpu_weather column upload buffer");
            shutdownLocked();
            return false;
        }
        void* mapped = nullptr;
        D3D12_RANGE readRange{ 0, 0 };
        if (FAILED(gState.columnBuf[s]->Map(0, &readRange, &mapped)) || !mapped) {
            setErr("Failed to map gpu_weather column upload buffer");
            shutdownLocked();
            return false;
        }
        gState.columnPtr[s] = static_cast<GpuWeatherColumn*>(mapped);

        gState.frameUniformBuf[s] = createUploadBuffer(dev, cbvBytes);
        if (!gState.frameUniformBuf[s]) {
            setErr("Failed to create gpu_weather frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        void* cbvMapped = nullptr;
        if (FAILED(gState.frameUniformBuf[s]->Map(0, &readRange, &cbvMapped)) || !cbvMapped) {
            setErr("Failed to map gpu_weather frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        gState.frameUniformPtr[s] = static_cast<uint8_t*>(cbvMapped);
        std::memset(gState.frameUniformPtr[s], 0, static_cast<size_t>(cbvBytes));
    }

    // 4. 1x1 white fallback Texture2D (alias dx12_scene shared whiteTex)
    gState.whiteTex = scene::getWhiteTex();  // AddRef alias; dx12_scene retains ownership

    gState.whiteSrvDesc = {};
    gState.whiteSrvDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    gState.whiteSrvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    gState.whiteSrvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    gState.whiteSrvDesc.Texture2D.MipLevels = 1;

    gState.ready = true;
    static bool sLoggedInit = false;
    if (!sLoggedInit) {
        sLoggedInit = true;
        std::fprintf(stderr,
            "[dx12-weather] initialized: univRootSig=1 bindlessHeap=1 sharedWhiteTex=1 base=%u\n",
            scene::kBindlessWeatherBase);
    }
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    shutdownLocked();
}

bool isReady() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.ready;
}

void beginFrame() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.frameSlot = (gState.frameSlot + 1) % kFrameSlots;
    UINT s = gState.frameSlot;
    gState.batchCursor[s] = 0;
    gState.columnCursor[s] = 0;
    gState.frameCbvCursor[s] = 0;
    gState.activeFrameCbvSlot[s] = 0;
}

bool setFrameUniforms(CommandContext* /*ctx*/, const GpuWeatherFrameUniforms& u) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    UINT slot = gState.frameSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameCbvCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_weather frame CBV ring exhausted");
        return false;
    }
    gState.frameCbvCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuWeatherFrameUniforms);
    std::memcpy(dst, &u, sizeof(GpuWeatherFrameUniforms));
    gState.lastFrameFlags = u.flags;
    return true;
}

bool renderColumns(CommandContext* ctx,
                   const GpuWeatherColumn* cols,
                   uint32_t count,
                   Dx12Object* weatherTex,
                   Dx12Object* lightmapTex,
                   bool hasDepth,
                   bool /*flipY*/,
                   uint32_t width,
                   uint32_t height) {
    if (!ctx || !ctx->commandList || !cols || count == 0) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    ID3D12PipelineState* pso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE batchDescGpu{};
    uint32_t drawCount = 0;
    ID3D12DescriptorHeap* bindlessHeap = nullptr;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return false;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;
        ID3D12Device* dev = dc.device.Get();

        ensureWhiteTexUploadedLocked(ctx);

        UINT slot = gState.frameSlot % kFrameSlots;
        UINT batchIdx = gState.batchCursor[slot];
        if (batchIdx >= kMaxBatchesPerFrame) {
            setErr("gpu_weather batch descriptor pool exhausted for frame slot");
            return false;
        }
        uint32_t remaining = gState.maxColumns - gState.columnCursor[slot];
        if (remaining == 0) {
            setErr("gpu_weather column ring exhausted for frame slot");
            return false;
        }

        drawCount = std::min(count, remaining);
        uint32_t colOffset = gState.columnCursor[slot];
        gState.columnCursor[slot] += drawCount;
        gState.batchCursor[slot] = batchIdx + 1;

        std::memcpy(gState.columnPtr[slot] + colOffset, cols,
            static_cast<size_t>(drawCount) * sizeof(GpuWeatherColumn));

        D3D12_RESOURCE_BARRIER barriers[2];
        UINT bCount = 0;
        if (weatherTex && weatherTex->sourceTexture && weatherTex->sourceTexture->resource) {
            appendTransition(ctx, weatherTex->sourceTexture->resource.Get(),
                D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                barriers, bCount, 2);
        }
        if (lightmapTex && lightmapTex->sourceTexture && lightmapTex->sourceTexture->resource) {
            appendTransition(ctx, lightmapTex->sourceTexture->resource.Get(),
                D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                barriers, bCount, 2);
        }
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
        }

        UINT base = batchDescBase(slot, batchIdx);

        // t0: StructuredBuffer<GpuWeatherColumn> slice for this batch
        D3D12_SHADER_RESOURCE_VIEW_DESC colSrv{};
        colSrv.Format = DXGI_FORMAT_UNKNOWN;
        colSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        colSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        colSrv.Buffer.FirstElement = colOffset;
        colSrv.Buffer.NumElements = drawCount;
        colSrv.Buffer.StructureByteStride = sizeof(GpuWeatherColumn);
        dev->CreateShaderResourceView(gState.columnBuf[slot].Get(), &colSrv,
            descCpu(base + kDescColumns));

        // t1: weather Texture2D (rain.png / snow.png), cached per slot/batch
        const uint64_t weatherKey = (weatherTex && weatherTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(weatherTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedWeatherCpu[slot][batchIdx] != weatherKey) {
            if (weatherKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescWeatherTex), weatherTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescWeatherTex));
            }
            gState.cachedWeatherCpu[slot][batchIdx] = weatherKey;
        }

        // t2: lightmap Texture2D, cached per slot/batch
        const uint64_t lightmapKey = (lightmapTex && lightmapTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(lightmapTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedLightmapCpu[slot][batchIdx] != lightmapKey) {
            if (lightmapKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescLightmap), lightmapTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescLightmap));
            }
            gState.cachedLightmapCpu[slot][batchIdx] = lightmapKey;
        }

        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;

        rootSig = gState.rootSig.Get();
        bindlessHeap = scene::getBindlessHeap();
        pso = gState.psos[hdIdx][rzIdx].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuWeatherFrameUniforms);
        batchDescGpu = descGpu(base);
    }

    // Lock-free command recording: targeted invalidation.
    {
        ID3D12DescriptorHeap* heaps[] = { bindlessHeap };
        list->SetDescriptorHeaps(1, heaps);
        ctx->drawHeapBound = false;
    }
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->topologyCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    for (int i = 0; i < 16; ++i) {
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    if (width > 0 && height > 0) {
        ctx->viewportCacheValid = false;
        ctx->scissorCacheValid = false;
    }

    list->SetGraphicsRootSignature(rootSig);
    list->SetPipelineState(pso);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, static_cast<LONG>(width), static_cast<LONG>(height) };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(2, batchDescGpu);
    list->DrawInstanced(6, drawCount, 0, 0);

    return true;
}

}  // namespace dx12mc::gpu_weather
