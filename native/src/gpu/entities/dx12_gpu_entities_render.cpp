// Entity part batch classification, upload, and rendering for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::gpu_entities {

void renderParts(CommandContext* ctx, int passMode,
                 const GpuEntityPartInstance* instances, int instanceCount,
                 Dx12Object* lightmapView, bool hasDepth, bool /*flipY*/,
                 int width, int height) {
    if (!ctx || !ctx->commandList || !instances || instanceCount <= 0) return;
    if (passMode < kPassOpaque || passMode > kPassDecal) passMode = kPassOpaque;
    if (renderPartsTier1IfNeeded(ctx, passMode, instances, instanceCount, lightmapView, hasDepth, width, height)) return;
    renderPartsWindow(ctx, passMode, instances, instanceCount, lightmapView, hasDepth, width, height, 0u);
}

void renderPartsWindow(CommandContext* ctx, int passMode,
                       const GpuEntityPartInstance* instances, int instanceCount,
                       Dx12Object* lightmapView, bool hasDepth,
                       int width, int height, UINT skinWindowBase) {
    if (!ctx || !ctx->commandList || !instances || instanceCount <= 0) return;

    // Snapshots captured under gState.mutex so command recording executes lock-free.
    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    bool useUnivRootSig = false;
    ID3D12CommandSignature* cmdSig = nullptr;
    ID3D12PipelineState* pullPso = nullptr;
    ID3D12PipelineState* iaPso = nullptr;
    ID3D12Resource* vertexArena = nullptr;
    ID3D12Resource* indexArena = nullptr;
    ID3D12Resource* indirectRing = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS vbAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS ibAddr = 0;
    UINT vbSize = 0;
    UINT ibSize = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE frameDescGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE bindlessDescGpu{};

    int instBase = 0;
    int nSmall = 0, nMed0 = 0, nMed1 = 0, nMed2 = 0, nLarge = 0;
    uint32_t maxSmallIdx = 0, maxMed0Idx = 0, maxMed1Idx = 0, maxMed2Idx = 0;
    uint64_t indirectByteOffset = 0;

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return;
        ID3D12Device* dev = dc.device.Get();

        syncCommandListGeneration(ctx);
        ensureBootstrapUploadsLocked(ctx);

        UINT slot = ctx->currentListSlot % kFrameSlots;
        markSlotUsed(slot);

        // Safe fallback if a skin was registered after flushMeshUploads(ctx).
        if (!gState.pendingSkinTransitions.empty()) {
            D3D12_RESOURCE_BARRIER barriers[64];
            UINT bCount = 0;
            appendPendingSkinTransitionsLocked(ctx, barriers, bCount, 64);
            if (bCount > 0) {
                ctx->commandList->ResourceBarrier(bCount, barriers);
            }
        }

        if (lightmapView && lightmapView->sourceTexture) {
            transitionTextureTo(ctx, lightmapView->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }

        UINT passIdx = gState.frameDescCursor[slot];
        if (passIdx >= kMaxFramePasses) {
            setErr("gpu_entities frame descriptor passes exhausted for frame slot");
            return;
        }
        gState.frameDescCursor[slot] = passIdx + 1;

        int remaining = gState.maxInstances - gState.partInstanceCursor[slot];
        if (remaining <= 0) {
            setErr("partInstanceRing exhausted for frame slot");
            return;
        }
        int count = std::min(instanceCount, remaining);

        // 1. Classify into 5 buckets: small (<=36), med0 (<=64), med1 (<=128), med2 (<=256), large (>256).
        int nZero = 0;
        for (int i = 0; i < count; ++i) {
            uint32_t ic = instances[i].indexCount;
            if (ic == 0) {
                ++nZero;
            } else if (ic <= kPullCubeIndices) {
                ++nSmall;
                if (ic > maxSmallIdx) maxSmallIdx = ic;
            } else if (ic <= kPullMed0Indices) {
                ++nMed0;
                if (ic > maxMed0Idx) maxMed0Idx = ic;
            } else if (ic <= kPullMed1Indices) {
                ++nMed1;
                if (ic > maxMed1Idx) maxMed1Idx = ic;
            } else if (ic <= kPullMaxIndices) {
                ++nMed2;
                if (ic > maxMed2Idx) maxMed2Idx = ic;
            } else {
                ++nLarge;
            }
        }

        const int nPull = nSmall + nMed0 + nMed1 + nMed2;
        const int nTotal = nPull + nLarge;
        if (nTotal == 0) return;

        instBase = gState.partInstanceCursor[slot];
        gState.partInstanceCursor[slot] += nTotal;
        GpuEntityPartInstance* instDst = gState.partInstancePtr[slot] + instBase;

        // 2. Upload instances sequentially to write-combined UPLOAD memory.
        const bool isHomogeneous = (nZero == 0) && (
            nSmall == nTotal || nMed0 == nTotal || nMed1 == nTotal ||
            nMed2 == nTotal || nLarge == nTotal);

        if (isHomogeneous) {
            std::memcpy(instDst, instances, static_cast<size_t>(nTotal) * sizeof(GpuEntityPartInstance));
        } else {
            // Partition in cached CPU scratch memory first to avoid write-combined thrashing.
            gState.scratchInstances.resize(static_cast<size_t>(nTotal));
            GpuEntityPartInstance* scratch = gState.scratchInstances.data();

            int wSmall = 0;
            int wMed0  = nSmall;
            int wMed1  = wMed0 + nMed0;
            int wMed2  = wMed1 + nMed1;
            int wLarge = wMed2 + nMed2;

            for (int i = 0; i < count; ++i) {
                uint32_t ic = instances[i].indexCount;
                if (ic == 0) continue;
                if (ic <= kPullCubeIndices) {
                    scratch[wSmall++] = instances[i];
                } else if (ic <= kPullMed0Indices) {
                    scratch[wMed0++] = instances[i];
                } else if (ic <= kPullMed1Indices) {
                    scratch[wMed1++] = instances[i];
                } else if (ic <= kPullMaxIndices) {
                    scratch[wMed2++] = instances[i];
                } else {
                    scratch[wLarge++] = instances[i];
                }
            }
            std::memcpy(instDst, scratch, static_cast<size_t>(nTotal) * sizeof(GpuEntityPartInstance));
        }

        // 3. Populate a disjoint per-pass descriptor block so earlier passes keep their lightmap SRV.
        // Cache CPU handle per (slot, passIdx) to skip redundant CopyDescriptorsSimple.
        UINT base = frameDescBase(slot, passIdx);
        const uint64_t lightmapKey = (lightmapView && lightmapView->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(lightmapView->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedLightmapCpu[slot][passIdx] != lightmapKey) {
            if (lightmapKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescLightmap), lightmapView->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescLightmap));
            }
            gState.cachedLightmapCpu[slot][passIdx] = lightmapKey;
        }

        // 4. Transition arenas once to combined read states (batched; zero barriers between nPull and nLarge).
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

        // 5. Build ExecuteIndirect args sequentially if any large parts exist.
        if (nLarge > 0) {
            int cmdRemaining = gState.maxInstances - gState.indirectArgCursor[slot];
            if (cmdRemaining < nLarge) {
                nLarge = std::max(0, cmdRemaining);
            }
            if (nLarge > 0) {
                int cmdBase = gState.indirectArgCursor[slot];
                gState.indirectArgCursor[slot] += nLarge;
                indirectByteOffset = static_cast<uint64_t>(cmdBase) * sizeof(GpuEntityDrawCmd);

                GpuEntityDrawCmd* cmdDst = gState.indirectArgPtr[slot] + cmdBase;
                int largeLocalStart = nSmall + nMed0 + nMed1 + nMed2;
                const GpuEntityPartInstance* srcLarge = isHomogeneous
                    ? instances + largeLocalStart
                    : gState.scratchInstances.data() + largeLocalStart;
                for (int i = 0; i < nLarge; ++i) {
                    const GpuEntityPartInstance& inst = srcLarge[i];
                    GpuEntityDrawCmd& cmd = cmdDst[i];
                    cmd.instanceIdx = static_cast<uint32_t>(instBase + largeLocalStart + i);
                    cmd.draw.IndexCountPerInstance = inst.indexCount;
                    cmd.draw.InstanceCount = 1u;
                    cmd.draw.StartIndexLocation = inst.baseIndex;
                    cmd.draw.BaseVertexLocation = inst.baseVertex;
                    cmd.draw.StartInstanceLocation = 0u;
                }
            }
        }

        // Snapshot COM pointers & GPU handles before releasing mutex.
        int revZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;
        int depthIdx = hasDepth ? 1 : 0;
        rootSig = gState.rootSig.Get();
        useUnivRootSig = gState.useUnivRootSig;
        cmdSig = gState.cmdSig.Get();
        pullPso = gState.entityPullPso[passMode][depthIdx][revZ].Get();
        iaPso = gState.entityPso[passMode][depthIdx][revZ].Get();
        vertexArena = gState.vertexArena.Get();
        indexArena = gState.indexArena.Get();
        indirectRing = gState.indirectArgRing[slot].Get();
        frameCbvAddr = gState.frameUniformBuf[slot]->GetGPUVirtualAddress() +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuEntityFrameUniforms);
        vbAddr = vertexArena->GetGPUVirtualAddress();
        ibAddr = indexArena->GetGPUVirtualAddress();
        vbSize = static_cast<UINT>(static_cast<uint64_t>(gState.maxArenaVertices) * sizeof(GpuEntityVertex));
        ibSize = static_cast<UINT>(static_cast<uint64_t>(gState.maxArenaIndices) * sizeof(uint32_t));
        frameDescGpu = descGpu(base);
        bindlessDescGpu = descGpu(skinWindowBase);
    }

    // 6. Lock-free command recording.
    if (!ensureEntitiesHeapBound(ctx)) return;

    list->SetGraphicsRootSignature(rootSig);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, width, height };
        list->RSSetViewports(1, &vp);
        list->RSSetScissorRects(1, &sc);
    }

    const UINT constRootIdx = useUnivRootSig ? 0u : 1u;
    if (useUnivRootSig) {
        list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(4, bindlessDescGpu);
    } else {
        list->SetGraphicsRootConstantBufferView(0, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(3, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(4, bindlessDescGpu);
    }

    // Fast path: 1 DrawInstanced vertex-pulling call per sub-bucket (zero ExecuteIndirect!)
    if (nSmall > 0 || nMed0 > 0 || nMed1 > 0 || nMed2 > 0) {
        list->SetPipelineState(pullPso);
        UINT curBase = static_cast<UINT>(instBase);

        if (nSmall > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, curBase, 0);
            list->DrawInstanced(maxSmallIdx, static_cast<UINT>(nSmall), 0, 0);
            curBase += static_cast<UINT>(nSmall);
        }
        if (nMed0 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, curBase, 0);
            list->DrawInstanced(maxMed0Idx, static_cast<UINT>(nMed0), 0, 0);
            curBase += static_cast<UINT>(nMed0);
        }
        if (nMed1 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, curBase, 0);
            list->DrawInstanced(maxMed1Idx, static_cast<UINT>(nMed1), 0, 0);
            curBase += static_cast<UINT>(nMed1);
        }
        if (nMed2 > 0) {
            list->SetGraphicsRoot32BitConstant(constRootIdx, curBase, 0);
            list->DrawInstanced(maxMed2Idx, static_cast<UINT>(nMed2), 0, 0);
        }
    }

    // Fallback path: ExecuteIndirect ONLY for rare multi-cube parts (indexCount > kPullMaxIndices)
    if (nLarge > 0) {
        list->SetPipelineState(iaPso);

        D3D12_VERTEX_BUFFER_VIEW vbv{};
        vbv.BufferLocation = vbAddr;
        vbv.SizeInBytes = vbSize;
        vbv.StrideInBytes = sizeof(GpuEntityVertex);
        list->IASetVertexBuffers(0, 1, &vbv);

        D3D12_INDEX_BUFFER_VIEW ibv{};
        ibv.BufferLocation = ibAddr;
        ibv.SizeInBytes = ibSize;
        ibv.Format = DXGI_FORMAT_R32_UINT;
        list->IASetIndexBuffer(&ibv);

        list->ExecuteIndirect(cmdSig, static_cast<UINT>(nLarge),
            indirectRing, indirectByteOffset, nullptr, 0);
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
    if (nLarge > 0) {
        ctx->vbCacheValid[0] = false;
        ctx->ibCacheValid = false;
    }
}

}  // namespace dx12mc::gpu_entities
