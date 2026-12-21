// Render pass bucketing and command recording for dx12_gpu_items.

#include "dx12_gpu_items_internal.h"

#include "dx12_device.h"

#include <algorithm>
#include <cstring>
#include <vector>

namespace dx12mc::gpu_items {

bool renderPass(CommandContext* ctx, int pass,
                const GpuItemInstance* instances, uint32_t count,
                Dx12Object* atlasTex, Dx12Object* lightmapTex,
                bool hasDepth, bool /*flipY*/,
                uint32_t width, uint32_t height) {
    if (!ctx || !ctx->commandList || !instances || count == 0) return false;
    if (pass < 0 || pass >= kPassCount) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    ID3D12PipelineState* pullPso = nullptr;
    ID3D12PipelineState* megaPso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE batchDescGpu{};
    D3D12_VERTEX_BUFFER_VIEW vbView{};
    D3D12_INDEX_BUFFER_VIEW ibView{};

    uint32_t c36 = 0, c96 = 0, c256 = 0, cMega = 0;
    uint32_t max36 = 0, max96 = 0, max256 = 0;
    uint32_t off36 = 0, off96 = 0, off256 = 0, offMega = 0;
    uint32_t baseInstOffset = 0;
    thread_local std::vector<GpuItemInstance> localMega;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return false;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;
        ID3D12Device* dev = dc.device.Get();

        ensureWhiteTexUploadedLocked(ctx);

        // Ensure arena buffers are in combined read state (batched; zero-cost if already transitioned).
        {
            D3D12_RESOURCE_BARRIER arenaBarriers[2] = {};
            UINT abCount = 0;
            if (gState.vertexArena && gState.vertexState != kVertexArenaReadState) {
                arenaBarriers[abCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                arenaBarriers[abCount].Transition.pResource = gState.vertexArena.Get();
                arenaBarriers[abCount].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
                arenaBarriers[abCount].Transition.StateBefore = gState.vertexState;
                arenaBarriers[abCount].Transition.StateAfter = kVertexArenaReadState;
                gState.vertexState = kVertexArenaReadState;
                ++abCount;
            }
            if (gState.indexArena && gState.indexState != kIndexArenaReadState) {
                arenaBarriers[abCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                arenaBarriers[abCount].Transition.pResource = gState.indexArena.Get();
                arenaBarriers[abCount].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
                arenaBarriers[abCount].Transition.StateBefore = gState.indexState;
                arenaBarriers[abCount].Transition.StateAfter = kIndexArenaReadState;
                gState.indexState = kIndexArenaReadState;
                ++abCount;
            }
            if (abCount > 0) {
                list->ResourceBarrier(abCount, arenaBarriers);
            }
        }

        UINT slot = gState.frameSlot % kFrameSlots;
        UINT batchIdx = gState.batchCursor[slot];
        if (batchIdx >= kMaxBatchesPerFrame) {
            setErr("gpu_items batch descriptor pool exhausted for frame slot");
            return false;
        }
        uint32_t remaining = gState.maxInstances - gState.instanceCursor[slot];
        if (remaining == 0) {
            setErr("gpu_items instance ring exhausted for frame slot");
            return false;
        }

        uint32_t clampedCount = std::min(count, remaining);
        if (clampedCount < count) {
            setErr("gpu_items instance ring partially clamped");
        }

        // Count buckets and track max index count per vertex-pulling tier.
        uint32_t nZero = 0;
        for (uint32_t i = 0; i < clampedCount; ++i) {
            uint32_t ic = instances[i].indexCount;
            if (ic == 0) {
                ++nZero;
            } else if (ic <= kPullBucket36) {
                ++c36;
                if (ic > max36) max36 = ic;
            } else if (ic <= kPullBucket96) {
                ++c96;
                if (ic > max96) max96 = ic;
            } else if (ic <= kPullBucket256) {
                ++c256;
                if (ic > max256) max256 = ic;
            } else {
                ++cMega;
            }
        }

        uint32_t totalValid = c36 + c96 + c256 + cMega;
        if (totalValid == 0) return true;

        baseInstOffset = gState.instanceCursor[slot];
        gState.instanceCursor[slot] += totalValid;
        gState.batchCursor[slot] = batchIdx + 1;

        GpuItemInstance* dst = gState.instancePtr[slot] + baseInstOffset;
        const bool isHomogeneous = (nZero == 0) && (
            c36 == totalValid || c96 == totalValid || c256 == totalValid || cMega == totalValid);

        if (isHomogeneous) {
            std::memcpy(dst, instances, static_cast<size_t>(totalValid) * sizeof(GpuItemInstance));
            if (cMega > 0) {
                localMega.assign(instances, instances + cMega);
            }
        } else {
            // Partition in CPU scratch vectors first to avoid write-combined thrashing.
            gState.bucket36.clear();
            gState.bucket96.clear();
            gState.bucket256.clear();
            gState.bucketMega.clear();

            for (uint32_t i = 0; i < clampedCount; ++i) {
                const GpuItemInstance& inst = instances[i];
                if (inst.indexCount == 0) continue;
                if (inst.indexCount <= kPullBucket36) {
                    gState.bucket36.push_back(inst);
                } else if (inst.indexCount <= kPullBucket96) {
                    gState.bucket96.push_back(inst);
                } else if (inst.indexCount <= kPullBucket256) {
                    gState.bucket256.push_back(inst);
                } else {
                    gState.bucketMega.push_back(inst);
                }
            }

            uint32_t cursor = 0;
            if (c36 > 0) {
                off36 = cursor;
                std::memcpy(dst + cursor, gState.bucket36.data(), c36 * sizeof(GpuItemInstance));
                cursor += c36;
            }
            if (c96 > 0) {
                off96 = cursor;
                std::memcpy(dst + cursor, gState.bucket96.data(), c96 * sizeof(GpuItemInstance));
                cursor += c96;
            }
            if (c256 > 0) {
                off256 = cursor;
                std::memcpy(dst + cursor, gState.bucket256.data(), c256 * sizeof(GpuItemInstance));
                cursor += c256;
            }
            if (cMega > 0) {
                offMega = cursor;
                std::memcpy(dst + cursor, gState.bucketMega.data(), cMega * sizeof(GpuItemInstance));
                localMega = gState.bucketMega;
                cursor += cMega;
            }
        }

        if (atlasTex && atlasTex->sourceTexture) {
            transitionTextureTo(ctx, atlasTex->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }
        if (lightmapTex && lightmapTex->sourceTexture) {
            transitionTextureTo(ctx, lightmapTex->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }

        UINT base = batchDescBase(slot, batchIdx);
        writeBatchDescriptorsLocked(dev, slot, batchIdx, base, gState.instanceBuf[slot].Get(),
            baseInstOffset, totalValid, atlasTex, lightmapTex);

        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;

        rootSig = gState.rootSig.Get();
        pullPso = gState.psos[pass][hdIdx][rzIdx][0].Get();
        megaPso = gState.psos[pass][hdIdx][rzIdx][1].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuItemFrameUniforms);
        batchDescGpu = descGpu(base);

        vbView.BufferLocation = gState.vertexArena->GetGPUVirtualAddress();
        vbView.SizeInBytes = static_cast<UINT>(static_cast<UINT64>(gState.maxVerts) * sizeof(GpuItemVertex));
        vbView.StrideInBytes = sizeof(GpuItemVertex);

        ibView.BufferLocation = gState.indexArena->GetGPUVirtualAddress();
        ibView.SizeInBytes = static_cast<UINT>(static_cast<UINT64>(gState.maxIndices) * sizeof(uint32_t));
        ibView.Format = DXGI_FORMAT_R32_UINT;
    }

    // Lock-free command recording
    if (!ensureItemsHeapBound(ctx)) return false;

    list->SetGraphicsRootSignature(rootSig);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, static_cast<LONG>(width), static_cast<LONG>(height) };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    const UINT constRootIdx = 0u;
    list->SetGraphicsRootConstantBufferView(1u, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(2, batchDescGpu);

    // 1. Vertex-pulling buckets (<=36, <=96, <=256 indices)
    if (c36 > 0 || c96 > 0 || c256 > 0) {
        list->SetPipelineState(pullPso);
        if (c36 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, off36, 0);
            list->DrawInstanced(max36, c36, 0, 0);
        }
        if (c96 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, off96, 0);
            list->DrawInstanced(max96, c96, 0, 0);
        }
        if (c256 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, off256, 0);
            list->DrawInstanced(max256, c256, 0, 0);
        }
    }

    // 2. Mega-item fallback (>256 indices) via IA DrawIndexedInstanced
    if (cMega > 0) {
        list->SetPipelineState(megaPso);
        list->IASetVertexBuffers(0, 1, &vbView);
        list->IASetIndexBuffer(&ibView);
        for (uint32_t i = 0; i < cMega; ++i) {
            const GpuItemInstance& inst = localMega[i];
            list->SetGraphicsRoot32BitConstant(constRootIdx, offMega + i, 0);
            list->DrawIndexedInstanced(inst.indexCount, 1, inst.baseIndex, inst.baseVertex, 0);
        }
    }

    // Targeted invalidation: shared drawHeap, OM targets, and unused VB slots stay intact.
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
    if (cMega > 0) {
        ctx->vbCacheValid[0] = false;
        ctx->ibCacheValid = false;
    }
    return true;
}

}  // namespace dx12mc::gpu_items
