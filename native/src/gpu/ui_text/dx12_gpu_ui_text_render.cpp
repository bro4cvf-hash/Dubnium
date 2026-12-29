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

        scene::ensureWhiteTexUploaded(list);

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

        // t0: StructuredBuffer<GpuGlyphInstance> (cached per slot/batch)
        if (gState.cachedGlyphOff[slot][batchIdx] != instOffset ||
            gState.cachedGlyphCnt[slot][batchIdx] != drawCount) {
            D3D12_SHADER_RESOURCE_VIEW_DESC instSrv{};
            instSrv.Format = DXGI_FORMAT_UNKNOWN;
            instSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
            instSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            instSrv.Buffer.FirstElement = instOffset;
            instSrv.Buffer.NumElements = drawCount;
            instSrv.Buffer.StructureByteStride = sizeof(GpuGlyphInstance);
            dev->CreateShaderResourceView(gState.glyphBuf[slot].Get(), &instSrv,
                descCpu(base + kDescGlyphs));
            gState.cachedGlyphOff[slot][batchIdx] = instOffset;
            gState.cachedGlyphCnt[slot][batchIdx] = drawCount;
        }

        // t1: font Texture2D, cached per slot/batch
        const uint64_t fontKey = (fontTex && fontTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(fontTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedFontCpu[slot][batchIdx] != fontKey) {
            if (fontKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescFont), fontTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(scene::getWhiteTex(), &gState.whiteSrvDesc,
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
                dev->CreateShaderResourceView(scene::getWhiteTex(), &gState.whiteSrvDesc,
                    descCpu(base + kDescLightmap));
            }
            gState.cachedLightmapCpu[slot][batchIdx] = lightmapKey;
        }

        int stIdx = seeThrough ? 1 : 0;
        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = (!seeThrough && (gState.lastFrameFlags & kFrameFlagReverseZ)) ? 1 : 0;

        rootSig = gState.rootSig.Get();
        bindlessHeap = scene::getBindlessHeap();
        pso = gState.glyphPsos[stIdx][hdIdx][rzIdx].Get();
        frameCbvAddr = gState.frameUniformGpuVa[slot] +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuUiTextFrameUniforms);
        batchDescGpu = descGpu(base);
    }

    bindSingleDescHeap(ctx, bindlessHeap, false);
    // Targeted invalidation: IA VB/IB and OM targets stay intact.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->rootCbvCacheValid[1] = false;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;

    bindGraphicsRootSig(ctx, rootSig);
    list->SetPipelineState(pso);
    bindTopology(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    bindViewportAndScissor(ctx, width, height);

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

        scene::ensureWhiteTexUploaded(list);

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
                if ((quads[i].flags & kUiFlagSolidNoTex) == 0u && quads[i].texSlot >= gState.uiTexCapacity) {
                    dst[i].texSlot = 0u;
                    dst[i].flags = quads[i].flags | kUiFlagSolidNoTex;
                }
            }
        }

        // Transition every sampled bindless UI texture (e.g. GuiItemAtlas, dynamic textures)
        // into PIXEL_SHADER_RESOURCE before DrawInstanced to avoid stale/undefined reads.
        // Read from cached CPU `quads` (never WC-mapped `dst`) to avoid ~100ns/quad WC read stalls.
        {
            static constexpr UINT kMaxUiBarriers = 16;
            uint64_t seen[(kMaxUiTextures + 63) / 64] = {};
            D3D12_RESOURCE_BARRIER barriers[kMaxUiBarriers];
            UINT bCount = 0;
            for (uint32_t i = 0; i < drawCount; ++i) {
                if ((quads[i].flags & kUiFlagSolidNoTex) != 0u) continue;
                uint32_t ts = quads[i].texSlot;
                if (ts >= gState.uiTexCapacity) continue;
                uint64_t bit = 1ull << (ts & 63u);
                if (seen[ts >> 6] & bit) continue;
                seen[ts >> 6] |= bit;
                ID3D12Resource* res = gState.uiTexRetained[ts].Get();
                if (!res) continue;
                bool isActiveTarget = (ctx->activeDepthTarget && ctx->activeDepthTarget->resource.Get() == res);
                for (size_t c = 0; !isActiveTarget && c < ctx->activeColorTargets.size(); ++c) {
                    if (ctx->activeColorTargets[c] && ctx->activeColorTargets[c]->resource.Get() == res) {
                        isActiveTarget = true;
                    }
                }
                if (isActiveTarget) continue;
                appendTransition(ctx, res, D3D12_RESOURCE_STATE_COMMON,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE, barriers, bCount, kMaxUiBarriers);
                if (bCount == kMaxUiBarriers) {
                    list->ResourceBarrier(bCount, barriers);
                    bCount = 0;
                }
            }
            if (bCount > 0) {
                list->ResourceBarrier(bCount, barriers);
            }
        }

        rootSig = gState.rootSig.Get();
        bindlessHeap = scene::getBindlessHeap();
        pso = gState.uiPsos[hasDepth ? 1 : 0].Get();
        frameCbvAddr = gState.frameUniformGpuVa[slot] +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuUiTextFrameUniforms);
        batchDescGpu = descGpu(uiBatchDescBase(slot, 0));
        bindlessGpu = descGpu(kUiBindlessBase);
        gState.lastDispatchFence = std::max(
            gState.lastDispatchFence,
            dc.queueFenceValue.load(std::memory_order_acquire) + 1);
    }

    bindSingleDescHeap(ctx, bindlessHeap, false);
    // Targeted invalidation: IA VB/IB and OM targets stay intact.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->rootCbvCacheValid[1] = false;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;

    bindGraphicsRootSig(ctx, rootSig);
    list->SetPipelineState(pso);
    bindTopology(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    bindViewportAndScissor(ctx, width, height);

    list->SetGraphicsRoot32BitConstant(0, instOffset, 0);
    list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(2, batchDescGpu);
    list->SetGraphicsRootDescriptorTable(4, bindlessGpu);
    list->DrawInstanced(6, drawCount, 0, 0);

    return true;
}

}  // namespace dx12mc::gpu_ui_text
