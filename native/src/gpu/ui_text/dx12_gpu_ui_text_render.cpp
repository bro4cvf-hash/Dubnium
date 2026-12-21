// GPU-instanced D3D12 UI & Text draw recording implementation.

#include "dx12_gpu_ui_text_internal.h"

#include "dx12_device.h"
#include "dx12_pending_ranges.h"
#include "dx12_scene.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::gpu_ui_text {

bool renderGlyphs(CommandContext* ctx,
                  const GpuGlyphInstance* glyphs,
                  uint32_t count,
                  Dx12Object* fontTex,
                  Dx12Object* lightmapTex,
                  bool seeThrough,
                  bool hasDepth,
                  bool /*flipY*/,
                  uint32_t width,
                  uint32_t height) {
    if (!ctx || !ctx->commandList || !glyphs || count == 0) return false;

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
        UINT batchIdx = gState.glyphBatchCursor[slot];
        if (batchIdx >= kMaxGlyphBatchesPerFrame) {
            setErr("gpu_ui_text glyph batch descriptor pool exhausted");
            return false;
        }
        uint32_t remaining = gState.maxGlyphs - gState.glyphInstCursor[slot];
        if (remaining == 0) {
            setErr("gpu_ui_text glyph instance ring exhausted");
            return false;
        }

        drawCount = std::min(count, remaining);
        uint32_t instOffset = gState.glyphInstCursor[slot];
        gState.glyphInstCursor[slot] += drawCount;
        gState.glyphBatchCursor[slot] = batchIdx + 1;

        std::memcpy(gState.glyphPtr[slot] + instOffset, glyphs,
            static_cast<size_t>(drawCount) * sizeof(GpuGlyphInstance));

        D3D12_RESOURCE_BARRIER barriers[2];
        UINT bCount = 0;
        if (fontTex && fontTex->sourceTexture && fontTex->sourceTexture->resource) {
            appendTransition(ctx, fontTex->sourceTexture->resource.Get(),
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

        UINT base = glyphBatchDescBase(slot, batchIdx);

        // t0: StructuredBuffer<GpuGlyphInstance>
        D3D12_SHADER_RESOURCE_VIEW_DESC instSrv{};
        instSrv.Format = DXGI_FORMAT_UNKNOWN;
        instSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        instSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        instSrv.Buffer.FirstElement = instOffset;
        instSrv.Buffer.NumElements = drawCount;
        instSrv.Buffer.StructureByteStride = sizeof(GpuGlyphInstance);
        dev->CreateShaderResourceView(gState.glyphBuf[slot].Get(), &instSrv,
            descCpu(base + kDescGlyphs));

        // t1: font Texture2D, cached per slot/batch
        const uint64_t fontKey = (fontTex && fontTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(fontTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedFontCpu[slot][batchIdx] != fontKey) {
            if (fontKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescFont), fontTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescFont));
            }
            gState.cachedFontCpu[slot][batchIdx] = fontKey;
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

        int stIdx = seeThrough ? 1 : 0;
        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;

        rootSig = gState.glyphRootSig.Get();
        bindlessHeap = scene::getBindlessHeap();
        pso = gState.glyphPsos[stIdx][hdIdx][rzIdx].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuUiTextFrameUniforms);
        batchDescGpu = descGpu(base);
    }

    {
        ID3D12DescriptorHeap* heaps[] = { bindlessHeap };
        list->SetDescriptorHeaps(1, heaps);
        ctx->drawHeapBound = false;
    }
    // Targeted invalidation: IA VB/IB and OM targets stay intact.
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

bool renderUiQuads(CommandContext* ctx,
                   const GpuUiQuadInstance* quads,
                   uint32_t count,
                   uint32_t width,
                   uint32_t height,
                   bool hasDepth) {
    if (!ctx || !ctx->commandList || !quads || count == 0) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    ID3D12PipelineState* pso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE batchDescGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE bindlessGpu{};
    uint32_t drawCount = 0;
    uint32_t instOffset = 0;
    ID3D12DescriptorHeap* bindlessHeap = nullptr;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return false;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;

        ensureWhiteTexUploadedLocked(ctx);

        UINT slot = gState.frameSlot % kFrameSlots;
        uint32_t remaining = gState.maxUiQuads - gState.uiInstCursor[slot];
        if (remaining == 0) {
            setErr("gpu_ui_text UI quad instance ring exhausted");
            return false;
        }

        drawCount = std::min(count, remaining);
        instOffset = gState.uiInstCursor[slot];
        gState.uiInstCursor[slot] += drawCount;
        gState.uiBatchCursor[slot] += 1;

        GpuUiQuadInstance* dst = gState.uiPtr[slot] + instOffset;
        std::memcpy(dst, quads, static_cast<size_t>(drawCount) * sizeof(GpuUiQuadInstance));
        if (gState.tier1) {
            for (uint32_t i = 0; i < drawCount; ++i) {
                if ((dst[i].flags & kUiFlagSolidNoTex) == 0u && dst[i].texSlot >= gState.uiTexCapacity) {
                    dst[i].texSlot = 0u;
                    dst[i].flags |= kUiFlagSolidNoTex;
                }
            }
        }

        rootSig = gState.uiRootSig.Get();
        bindlessHeap = scene::getBindlessHeap();
        pso = gState.uiPsos[hasDepth ? 1 : 0].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuUiTextFrameUniforms);
        batchDescGpu = descGpu(uiBatchDescBase(slot, 0));
        bindlessGpu = descGpu(kUiBindlessBase);
        gState.lastDispatchFence = std::max(
            gState.lastDispatchFence,
            dc.queueFenceValue.load(std::memory_order_acquire) + 1);
    }

    {
        ID3D12DescriptorHeap* heaps[] = { bindlessHeap };
        list->SetDescriptorHeaps(1, heaps);
        ctx->drawHeapBound = false;
    }
    // Targeted invalidation: IA VB/IB and OM targets stay intact.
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

    list->SetGraphicsRoot32BitConstant(0, instOffset, 0);
    list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(2, batchDescGpu);
    list->SetGraphicsRootDescriptorTable(4, bindlessGpu);
    list->DrawInstanced(6, drawCount, 0, 0);

    return true;
}

}  // namespace dx12mc::gpu_ui_text
