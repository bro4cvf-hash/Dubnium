// GPU-instanced D3D12 UI & Text rendering engine implementation for DirectXmod (MC 26.2).

#include "dx12_gpu_ui_text_internal.h"

#include "dx12_device.h"
#include "dx12_scene.h"

#include <cstdio>
#include <cstring>

namespace dx12mc::gpu_ui_text {

State gState;

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxGlyphs, uint32_t maxUiQuads) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device is not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();
    const bool tier1 = (dc.resourceBindingTier == D3D12_RESOURCE_BINDING_TIER_1);
    gState.tier1 = tier1;
    gState.uiTexCapacity = tier1 ? kTier1UiTexCount : kMaxUiTextures;

    const bool lowVram = dc.dedicatedVramBytes > 0 && dc.dedicatedVramBytes <= (2560ull * 1024 * 1024);
    gState.maxGlyphs = (maxGlyphs > 0) ? maxGlyphs : (lowVram ? kDefaultMaxGlyphs / 2 : kDefaultMaxGlyphs);
    gState.maxUiQuads = (maxUiQuads > 0) ? maxUiQuads : (lowVram ? kDefaultMaxUiQuads / 2 : kDefaultMaxUiQuads);
    gState.lastError.clear();

    // 1. Require dx12_scene universal root signature, bindlessHeap, and shared whiteTex.
    // Lazily initialize ONLY the shared core so title-screen UI shares v1.1 root sig & heap.
    if (!scene::ensureSharedCore() || !scene::getBindlessHeap() ||
        !scene::getUniversalRootSignature() || !scene::getWhiteTex()) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-ui-text] dx12_scene shared core unavailable\n");
        }
        setErr("dx12_scene shared core unavailable for gpu_ui_text");
        return false;
    }

    // 2. Root signatures & PSOs
    if (!createGlyphRootSignatureLocked(dev) ||
        !createUiRootSignatureLocked(dev) ||
        !createPsosLocked(dev)) {
        shutdownLocked();
        return false;
    }

    // 3. Per-frame UPLOAD buffers
    const UINT64 glyphBytes = static_cast<UINT64>(gState.maxGlyphs) * sizeof(GpuGlyphInstance);
    const UINT64 uiBytes = static_cast<UINT64>(gState.maxUiQuads) * sizeof(GpuUiQuadInstance);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuUiTextFrameUniforms);
    D3D12_RANGE readRange{ 0, 0 };

    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.glyphBuf[s] = createUploadBuffer(dev, glyphBytes);
        if (!gState.glyphBuf[s]) {
            setErr("Failed to create gpu_ui_text glyph upload buffer");
            shutdownLocked();
            return false;
        }
        void* gMapped = nullptr;
        if (FAILED(gState.glyphBuf[s]->Map(0, &readRange, &gMapped)) || !gMapped) {
            setErr("Failed to map gpu_ui_text glyph upload buffer");
            shutdownLocked();
            return false;
        }
        gState.glyphPtr[s] = static_cast<GpuGlyphInstance*>(gMapped);

        gState.uiBuf[s] = createUploadBuffer(dev, uiBytes);
        if (!gState.uiBuf[s]) {
            setErr("Failed to create gpu_ui_text UI quad upload buffer");
            shutdownLocked();
            return false;
        }
        void* uMapped = nullptr;
        if (FAILED(gState.uiBuf[s]->Map(0, &readRange, &uMapped)) || !uMapped) {
            setErr("Failed to map gpu_ui_text UI quad upload buffer");
            shutdownLocked();
            return false;
        }
        gState.uiPtr[s] = static_cast<GpuUiQuadInstance*>(uMapped);

        // Persistent full-range SRV per frame slot; batches index via b1 root constant (no 16-batch cap).
        D3D12_SHADER_RESOURCE_VIEW_DESC uiSrv{};
        uiSrv.Format = DXGI_FORMAT_UNKNOWN;
        uiSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        uiSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        uiSrv.Buffer.FirstElement = 0;
        uiSrv.Buffer.NumElements = gState.maxUiQuads;
        uiSrv.Buffer.StructureByteStride = sizeof(GpuUiQuadInstance);
        dev->CreateShaderResourceView(gState.uiBuf[s].Get(), &uiSrv, descCpu(uiBatchDescBase(s, 0)));

        gState.frameUniformBuf[s] = createUploadBuffer(dev, cbvBytes);
        if (!gState.frameUniformBuf[s]) {
            setErr("Failed to create gpu_ui_text frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        void* cbvMapped = nullptr;
        if (FAILED(gState.frameUniformBuf[s]->Map(0, &readRange, &cbvMapped)) || !cbvMapped) {
            setErr("Failed to map gpu_ui_text frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        gState.frameUniformPtr[s] = static_cast<uint8_t*>(cbvMapped);
        gState.frameUniformGpuVa[s] = gState.frameUniformBuf[s]->GetGPUVirtualAddress();
        std::memset(gState.frameUniformPtr[s], 0, static_cast<size_t>(cbvBytes));
        for (UINT b = 0; b < kMaxGlyphBatchesPerFrame; ++b) {
            gState.cachedGlyphOff[s][b] = UINT32_MAX;
            gState.cachedGlyphCnt[s][b] = 0;
        }
    }

    // 4. 1x1 white fallback Texture2D (alias dx12_scene shared whiteTex)
    gState.whiteTex = scene::getWhiteTex();  // AddRef alias; dx12_scene retains ownership

    gState.whiteSrvDesc = {};
    gState.whiteSrvDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    gState.whiteSrvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    gState.whiteSrvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    gState.whiteSrvDesc.Texture2D.MipLevels = 1;

    fillUiBindlessWhiteLocked(dev);

    gState.ready = true;
    static bool sLoggedInit = false;
    if (!sLoggedInit) {
        sLoggedInit = true;
        std::fprintf(stderr,
            "[dx12-ui-text] initialized: univRootSig=1 bindlessHeap=1 sharedWhiteTex=1 tier1=%d texSlots=%u texBase=%u frameBase=%u\n",
            gState.tier1 ? 1 : 0,
            gState.uiTexCapacity,
            scene::kBindlessUiTexBase,
            scene::kBindlessUiFrameBase);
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
    maybeExecutePendingClearLocked();
    gState.frameSlot = (gState.frameSlot + 1) % kFrameSlots;
    UINT s = gState.frameSlot;
    gState.glyphBatchCursor[s] = 0;
    gState.glyphInstCursor[s] = 0;
    gState.uiBatchCursor[s] = 0;
    gState.uiInstCursor[s] = 0;
    gState.frameCbvCursor[s] = 0;
    gState.activeFrameCbvSlot[s] = 0;
}

uint32_t registerUiTex(Dx12Object* texView) {
    if (!texView || texView->cpuHandle.ptr == 0) {
        return UINT32_MAX;
    }

    ID3D12Resource* res = nullptr;
    if (texView->sourceTexture && texView->sourceTexture->resource) {
        res = texView->sourceTexture->resource.Get();
    } else if (texView->resource) {
        res = texView->resource.Get();
    }
    if (!res) {
        return UINT32_MAX;
    }

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) {
        return UINT32_MAX;
    }
    maybeExecutePendingClearLocked();

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        return UINT32_MAX;
    }

    auto it = gState.uiTexToSlot.find(res);
    if (it != gState.uiTexToSlot.end()) {
        return it->second;
    }

    if (gState.nextUiTexSlot >= gState.uiTexCapacity) {
        if (!gState.uiTexTableFullLogged) {
            gState.uiTexTableFullLogged = true;
            setErr(gState.tier1
                ? "gpu_ui_text bindless UI texture table full (Tier 1: 128 slots)"
                : "gpu_ui_text bindless UI texture table full (512 slots)");
        }
        return UINT32_MAX;
    }

    uint32_t slot = gState.nextUiTexSlot++;
    dc.device->CopyDescriptorsSimple(
        1,
        descCpu(kUiBindlessBase + slot),
        texView->cpuHandle,
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    gState.uiTexRetained[slot] = res;
    gState.uiTexToSlot.emplace(res, slot);
    return slot;
}

void clearUiTexCache() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) {
        gState.uiTexToSlot.clear();
        for (uint32_t i = 0; i < kMaxUiTextures; ++i) {
            gState.uiTexRetained[i].Reset();
        }
        gState.nextUiTexSlot = 0;
        gState.uiTexTableFullLogged = false;
        gState.pendingClear = false;
        gState.lastDispatchFence = 0;
        return;
    }

    // Defer clearing bindless UI texture slots until no command list is open
    // and all prior GPU draws referencing these slots have completed.
    gState.pendingClear = true;
    maybeExecutePendingClearLocked();
}

bool setFrameUniforms(CommandContext* /*ctx*/, const GpuUiTextFrameUniforms& u) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    UINT slot = gState.frameSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameCbvCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_ui_text frame CBV ring exhausted");
        return false;
    }
    gState.frameCbvCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuUiTextFrameUniforms);
    std::memcpy(dst, &u, sizeof(GpuUiTextFrameUniforms));
    gState.lastFrameFlags = u.flags;
    return true;
}

}  // namespace dx12mc::gpu_ui_text
