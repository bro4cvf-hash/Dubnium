// Batch rendering and optional GPU Hi-Z occlusion culling for dx12_gpu_particles.

#include "dx12_gpu_particles_internal.h"

#include "dx12_device.h"
#include "dx12_gpu_terrain.h"
#include "dx12_scene.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::gpu_particles {

static D3D12_SHADER_RESOURCE_VIEW_DESC whiteTexSrvDesc() {
    D3D12_SHADER_RESOURCE_VIEW_DESC d{};
    d.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    d.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    d.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    d.Texture2D.MipLevels = 1;
    return d;
}

bool renderBatch(CommandContext* ctx,
                 const GpuParticleInstance* instances,
                 uint32_t count,
                 Dx12Object* atlasTex,
                 Dx12Object* lightmapTex,
                 bool translucent,
                 bool hasDepth,
                 bool /*flipY*/,
                 uint32_t width,
                 uint32_t height) {
    if (!ctx || !ctx->commandList || !instances || count == 0) return false;

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    ID3D12PipelineState* pso = nullptr;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE batchDescGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE cullSrvGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE cullUavGpu{};
    ID3D12DescriptorHeap* bindlessHeap = nullptr;
    uint32_t drawCount = 0;

    bool doGpuCull = false;
    ID3D12RootSignature* cullRootSig = nullptr;
    ID3D12PipelineState* cullPso = nullptr;
    ID3D12CommandSignature* cullCmdSig = nullptr;
    ID3D12Resource* zeroArgsBuf = nullptr;
    ID3D12Resource* culledBuf = nullptr;
    D3D12_RESOURCE_STATES culledPrevState = D3D12_RESOURCE_STATE_COMMON;
    ID3D12Resource* indirectArgsBuf = nullptr;
    D3D12_RESOURCE_STATES indirectPrevState = D3D12_RESOURCE_STATE_COMMON;
    UINT64 argsByteOffset = 0;
    uint32_t cullConsts[8] = {};

    const gpu_terrain::HiZPyramidInfo hizInfo = gpu_terrain::getHiZPyramidInfo();

    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready) return false;

        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;
        ID3D12Device* dev = dc.device.Get();

        scene::ensureWhiteTexUploaded(ctx->commandList);

        UINT slot = gState.frameSlot % kFrameSlots;
        UINT batchIdx = gState.batchCursor[slot];
        if (batchIdx >= kMaxBatchesPerFrame) {
            setErr("gpu_particles batch descriptor pool exhausted for frame slot");
            return false;
        }
        uint32_t remaining = gState.maxParticlesPerFrame - gState.instanceCursor[slot];
        if (remaining == 0) {
            setErr("gpu_particles instance ring exhausted for frame slot");
            return false;
        }

        drawCount = std::min(count, remaining);
        if (drawCount < count) {
            setErr("gpu_particles instance ring partially clamped");
        }
        uint32_t instOffset = gState.instanceCursor[slot];
        gState.instanceCursor[slot] += drawCount;
        gState.batchCursor[slot] = batchIdx + 1;

        std::memcpy(gState.instancePtr[slot] + instOffset, instances,
            static_cast<size_t>(drawCount) * sizeof(GpuParticleInstance));

        if (atlasTex && atlasTex->sourceTexture) {
            transitionTextureTo(ctx, atlasTex->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }
        if (lightmapTex && lightmapTex->sourceTexture) {
            transitionTextureTo(ctx, lightmapTex->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }

        UINT base = batchDescBase(slot, batchIdx);

        const bool frameRevZ = (gState.lastFrameFlags & kFrameFlagReverseZ) != 0u;
        doGpuCull = !gState.cullEnvDisabled
            && gState.cullReady
            && gState.hasFrameUniforms
            && drawCount >= gState.gpuCullMinParticles
            && hizInfo.valid
            && hizInfo.texture != nullptr
            && hizInfo.width > 1
            && hizInfo.height > 1
            && hizInfo.mipCount > 0
            && (hizInfo.reverseZ == frameRevZ);

        // t0: StructuredBuffer<GpuParticleInstance> slice (culled output if Hi-Z active, raw upload otherwise)
        ID3D12Resource* drawInstRes = doGpuCull
            ? gState.culledInstanceBuf[slot].Get()
            : gState.instanceBuf[slot].Get();
        if (gState.cachedDrawInstRes[slot][batchIdx] != drawInstRes ||
            gState.cachedDrawInstOff[slot][batchIdx] != instOffset ||
            gState.cachedDrawInstCnt[slot][batchIdx] != drawCount) {
            D3D12_SHADER_RESOURCE_VIEW_DESC instSrv{};
            instSrv.Format = DXGI_FORMAT_UNKNOWN;
            instSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
            instSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            instSrv.Buffer.FirstElement = instOffset;
            instSrv.Buffer.NumElements = drawCount;
            instSrv.Buffer.StructureByteStride = sizeof(GpuParticleInstance);
            dev->CreateShaderResourceView(drawInstRes, &instSrv, descCpu(base + kDescInstances));
            gState.cachedDrawInstRes[slot][batchIdx] = drawInstRes;
            gState.cachedDrawInstOff[slot][batchIdx] = instOffset;
            gState.cachedDrawInstCnt[slot][batchIdx] = drawCount;
        }

        // t1: atlas Texture2D (cached per slot/batch to skip redundant CopyDescriptorsSimple)
        const uint64_t atlasKey = (atlasTex && atlasTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(atlasTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedAtlasCpu[slot][batchIdx] != atlasKey) {
            if (atlasKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescAtlas), atlasTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                const D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrv = whiteTexSrvDesc();
                dev->CreateShaderResourceView(scene::getWhiteTex(), &whiteSrv,
                    descCpu(base + kDescAtlas));
            }
            gState.cachedAtlasCpu[slot][batchIdx] = atlasKey;
        }

        // t2: lightmap Texture2D (cached per slot/batch to skip redundant CopyDescriptorsSimple)
        const uint64_t lightmapKey = (lightmapTex && lightmapTex->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(lightmapTex->cpuHandle.ptr)
            : 1ull;
        if (gState.cachedLightmapCpu[slot][batchIdx] != lightmapKey) {
            if (lightmapKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescLightmap), lightmapTex->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                const D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrv = whiteTexSrvDesc();
                dev->CreateShaderResourceView(scene::getWhiteTex(), &whiteSrv,
                    descCpu(base + kDescLightmap));
            }
            gState.cachedLightmapCpu[slot][batchIdx] = lightmapKey;
        }

        if (doGpuCull) {
            {
                // Dedicated cull descriptor block: +0=t0 inInst, +1=t1 gHiZ, +2=u0 outInst, +3=u1 drawArgs
                if (gState.cachedCullInOff[slot][batchIdx] != instOffset ||
                    gState.cachedCullInCnt[slot][batchIdx] != drawCount) {
                    D3D12_SHADER_RESOURCE_VIEW_DESC inSrv{};
                    inSrv.Format = DXGI_FORMAT_UNKNOWN;
                    inSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
                    inSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                    inSrv.Buffer.FirstElement = instOffset;
                    inSrv.Buffer.NumElements = drawCount;
                    inSrv.Buffer.StructureByteStride = sizeof(GpuParticleInstance);
                    dev->CreateShaderResourceView(gState.instanceBuf[slot].Get(), &inSrv, cullDescCpu(base + 0));
                    gState.cachedCullInOff[slot][batchIdx] = instOffset;
                    gState.cachedCullInCnt[slot][batchIdx] = drawCount;
                }

                if (gState.cachedHiZTex[slot][batchIdx] != hizInfo.texture ||
                    gState.cachedHiZMipCount[slot][batchIdx] != hizInfo.mipCount) {
                    D3D12_SHADER_RESOURCE_VIEW_DESC hizSrv{};
                    hizSrv.Format = DXGI_FORMAT_R32_FLOAT;
                    hizSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
                    hizSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                    hizSrv.Texture2D.MostDetailedMip = 0;
                    hizSrv.Texture2D.MipLevels = hizInfo.mipCount;
                    dev->CreateShaderResourceView(hizInfo.texture, &hizSrv, cullDescCpu(base + 1));
                    gState.cachedHiZTex[slot][batchIdx] = hizInfo.texture;
                    gState.cachedHiZMipCount[slot][batchIdx] = hizInfo.mipCount;
                }

                if (gState.cachedCullOutOff[slot][batchIdx] != instOffset ||
                    gState.cachedCullOutCnt[slot][batchIdx] != drawCount) {
                    D3D12_UNORDERED_ACCESS_VIEW_DESC outUav{};
                    outUav.Format = DXGI_FORMAT_UNKNOWN;
                    outUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                    outUav.Buffer.FirstElement = instOffset;
                    outUav.Buffer.NumElements = drawCount;
                    outUav.Buffer.StructureByteStride = sizeof(GpuParticleInstance);
                    dev->CreateUnorderedAccessView(gState.culledInstanceBuf[slot].Get(), nullptr, &outUav, cullDescCpu(base + 2));
                    gState.cachedCullOutOff[slot][batchIdx] = instOffset;
                    gState.cachedCullOutCnt[slot][batchIdx] = drawCount;
                }

                const UINT64 argsElemOff = (static_cast<UINT64>(batchIdx) * kIndirectArgsStride) / 4u;
                if (gState.cachedArgsElemOff[slot][batchIdx] != argsElemOff) {
                    D3D12_UNORDERED_ACCESS_VIEW_DESC argsUav{};
                    argsUav.Format = DXGI_FORMAT_R32_TYPELESS;
                    argsUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                    argsUav.Buffer.FirstElement = argsElemOff;
                    argsUav.Buffer.NumElements = 4;
                    argsUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
                    dev->CreateUnorderedAccessView(gState.indirectArgsBuf[slot].Get(), nullptr, &argsUav, cullDescCpu(base + 3));
                    gState.cachedArgsElemOff[slot][batchIdx] = argsElemOff;
                }

                cullSrvGpu = cullDescGpu(base + 0);
                cullUavGpu = cullDescGpu(base + 2);
            }

            cullRootSig = gState.cullRootSig.Get();
            cullPso = gState.cullPso.Get();
            cullCmdSig = gState.cullCmdSig.Get();
            zeroArgsBuf = gState.zeroArgsBuf.Get();
            culledBuf = gState.culledInstanceBuf[slot].Get();
            culledPrevState = gState.culledBufState[slot];
            indirectArgsBuf = gState.indirectArgsBuf[slot].Get();
            indirectPrevState = gState.indirectArgsState[slot];
            argsByteOffset = static_cast<UINT64>(batchIdx) * kIndirectArgsStride;

            cullConsts[0] = drawCount;
            cullConsts[1] = static_cast<uint32_t>(hizInfo.width);
            cullConsts[2] = static_cast<uint32_t>(hizInfo.height);
            cullConsts[3] = hizInfo.mipCount;
            cullConsts[4] = hizInfo.reverseZ ? 1u : 0u;
            cullConsts[5] = 0u;
            cullConsts[6] = 0u;
            cullConsts[7] = 0u;

            // Track indirect-args copy range per slot (cleared after post-dispatch transition).
            gState.pendingIndirectRanges[slot].add(
                reinterpret_cast<uintptr_t>(indirectArgsBuf),
                argsByteOffset,
                argsByteOffset + sizeof(D3D12_DRAW_ARGUMENTS));

            // After this batch records, buffers end in NON_PIXEL_SHADER_RESOURCE / INDIRECT_ARGUMENT.
            gState.culledBufState[slot] = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
            gState.indirectArgsState[slot] = D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT;
            gState.lastCullDispatchCount.fetch_add(1, std::memory_order_relaxed);
        }

        int tIdx = translucent ? 1 : 0;
        int hdIdx = hasDepth ? 1 : 0;
        int rzIdx = frameRevZ ? 1 : 0;

        rootSig = gState.rootSig.Get();
        bindlessHeap = scene::getBindlessHeap();
        pso = gState.psos[tIdx][hdIdx][rzIdx].Get();
        frameCbvAddr = gState.frameUniformGpuVa[slot] +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuParticleFrameUniforms);
        batchDescGpu = descGpu(base);
    }

    // Lock-free command recording: cached heap/rootSig/viewport/scissor/topology.
    bindSingleDescHeap(ctx, bindlessHeap, false);
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->rootCbvCacheValid[1] = false;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;

    if (doGpuCull) {
        // Prepare indirect args ({6, 0, 0, 0}) and compacted instance buffer UAV.
        // hizInfo.texture is already in NON_PIXEL_SHADER_RESOURCE outside buildHiZ() -> zero barrier!
        D3D12_RESOURCE_BARRIER preBarriers[2] = {};
        UINT preCount = 0;
        if (culledPrevState != D3D12_RESOURCE_STATE_UNORDERED_ACCESS) {
            preBarriers[preCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            preBarriers[preCount].Transition.pResource = culledBuf;
            preBarriers[preCount].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            preBarriers[preCount].Transition.StateBefore = culledPrevState;
            preBarriers[preCount].Transition.StateAfter = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
            ++preCount;
        }
        if (indirectPrevState != D3D12_RESOURCE_STATE_COPY_DEST) {
            preBarriers[preCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            preBarriers[preCount].Transition.pResource = indirectArgsBuf;
            preBarriers[preCount].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            preBarriers[preCount].Transition.StateBefore = indirectPrevState;
            preBarriers[preCount].Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_DEST;
            ++preCount;
        }
        if (preCount > 0) {
            list->ResourceBarrier(preCount, preBarriers);
        }

        list->CopyBufferRegion(indirectArgsBuf, argsByteOffset, zeroArgsBuf, 0, sizeof(D3D12_DRAW_ARGUMENTS));

        D3D12_RESOURCE_BARRIER argsToUav{};
        argsToUav.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        argsToUav.Transition.pResource = indirectArgsBuf;
        argsToUav.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        argsToUav.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_DEST;
        argsToUav.Transition.StateAfter = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        list->ResourceBarrier(1, &argsToUav);

        bindComputeRootSig(ctx, cullRootSig);
        list->SetPipelineState(cullPso);
        list->SetComputeRoot32BitConstants(0, 8, cullConsts, 0);
        list->SetComputeRootConstantBufferView(1, frameCbvAddr);
        list->SetComputeRootDescriptorTable(2, cullSrvGpu);
        list->SetComputeRootDescriptorTable(3, cullUavGpu);
        list->Dispatch((drawCount + 63u) / 64u, 1u, 1u);

        D3D12_RESOURCE_BARRIER postBarriers[2] = {};
        postBarriers[0].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        postBarriers[0].Transition.pResource = culledBuf;
        postBarriers[0].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        postBarriers[0].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        postBarriers[0].Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
        postBarriers[1].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        postBarriers[1].Transition.pResource = indirectArgsBuf;
        postBarriers[1].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        postBarriers[1].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        postBarriers[1].Transition.StateAfter = D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT;
        list->ResourceBarrier(2, postBarriers);
    }

    bindGraphicsRootSig(ctx, rootSig);
    list->SetPipelineState(pso);
    bindTopology(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    bindViewportAndScissor(ctx, width, height);

    list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(2, batchDescGpu);
    if (doGpuCull) {
        list->ExecuteIndirect(cullCmdSig, 1, indirectArgsBuf, argsByteOffset, nullptr, 0);
    } else {
        list->DrawInstanced(6, drawCount, 0, 0);
    }

    return true;
}

}  // namespace dx12mc::gpu_particles
