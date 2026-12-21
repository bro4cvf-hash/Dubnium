// ExecuteIndirect terrain render pass recording for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain::detail {

void recordIndirectPassesLocked(CommandContext* ctx, const int* passes, int passCount,
    Dx12Object* atlasView, Dx12Object* lightmapView, ID3D12Resource* atlasRes, ID3D12Resource* lightmapRes,
    uint64_t atlasCpuPtr, uint64_t lightmapCpuPtr, UINT slot, UINT tableIdx, UINT baseOff,
    bool tableWrapped, bool hasDepth, int revZ, int flipYIdx, int width, int height,
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr) {
    if (!gState.indexBuffer || !gState.sectionIdBuffer || !gState.countBuffer || !gState.cmdSig || !gState.univRootSig) return;
    if (gState.vertexStride == 0) return;

    DeviceContext& dc = deviceContextForJni();
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;

    transitionBuf(list, gState.vertexArena.Get(), gState.vertexState,
        D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    if (gState.sectionIdBuffer) {
        transitionBuf(list, gState.sectionIdBuffer.Get(), gState.sectionIdState,
            D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    }
    transitionBuf(list, gState.indexBuffer.Get(), gState.indexState,
        D3D12_RESOURCE_STATE_INDEX_BUFFER);
    transitionBuf(list, gState.sectionBuffer.Get(), gState.sectionState,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);

    // Only rewrite indirect SRVs when they change; invalidate the overlapping mesh
    // slots (t1=vertexArena, t2=hizTex) so switching back to mesh rebinds them.
    auto& tc = gState.meshPassCache[slot][tableIdx];
    if (tableWrapped) {
        tc.indirectAtlasCpuPtr = 0;
        tc.indirectAtlasRes = nullptr;
        tc.indirectLightmapCpuPtr = 0;
        tc.indirectLightmapRes = nullptr;
    }
    if (tc.secRes != gState.sectionBuffer.Get()) {
        D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = DXGI_FORMAT_UNKNOWN;
        srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srv.Buffer.NumElements = static_cast<UINT>(gState.maxSections);
        srv.Buffer.StructureByteStride = sizeof(GpuSectionDesc);
        dev->CreateShaderResourceView(gState.sectionBuffer.Get(), &srv, descCpu(slot, baseOff + 0));
        tc.secRes = gState.sectionBuffer.Get();
    }
    if (atlasCpuPtr != 0 && (tc.indirectAtlasCpuPtr != atlasCpuPtr || tc.indirectAtlasRes != atlasRes)) {
        dev->CopyDescriptorsSimple(1, descCpu(slot, baseOff + 1), atlasView->cpuHandle,
            D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
        tc.indirectAtlasCpuPtr = tableWrapped ? 0 : atlasCpuPtr;
        tc.indirectAtlasRes = tableWrapped ? nullptr : atlasRes;
        tc.vertRes = nullptr;
    }
    if (lightmapCpuPtr != 0 && (tc.indirectLightmapCpuPtr != lightmapCpuPtr || tc.indirectLightmapRes != lightmapRes)) {
        dev->CopyDescriptorsSimple(1, descCpu(slot, baseOff + 2), lightmapView->cpuHandle,
            D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
        tc.indirectLightmapCpuPtr = tableWrapped ? 0 : lightmapCpuPtr;
        tc.indirectLightmapRes = tableWrapped ? nullptr : lightmapRes;
        tc.hizRes = nullptr;
        tc.hizMips = 0;
    }

    if (!ensureTerrainHeapBound(ctx)) return;

    bindGraphicsRootSig(ctx, gState.univRootSig.Get());
    bindTopology(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    if (width > 0 && height > 0) {
        bindViewportAndScissor(ctx, static_cast<UINT>(width), static_cast<UINT>(height));
    }

    D3D12_VERTEX_BUFFER_VIEW vbvs[2]{};
    vbvs[0].BufferLocation = gState.vertexArena->GetGPUVirtualAddress();
    vbvs[0].SizeInBytes = static_cast<UINT>(static_cast<uint64_t>(gState.maxVertices) * gState.vertexStride);
    vbvs[0].StrideInBytes = gState.vertexStride;
    vbvs[1].BufferLocation = gState.sectionIdBuffer->GetGPUVirtualAddress();
    vbvs[1].SizeInBytes = static_cast<UINT>(static_cast<uint64_t>(gState.maxSections) * sizeof(uint32_t));
    vbvs[1].StrideInBytes = sizeof(uint32_t);
    list->IASetVertexBuffers(0, 2, vbvs);

    D3D12_INDEX_BUFFER_VIEW ibv{};
    ibv.BufferLocation = gState.indexBuffer->GetGPUVirtualAddress();
    ibv.SizeInBytes = static_cast<UINT>(static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t));
    ibv.Format = DXGI_FORMAT_R32_UINT;
    list->IASetIndexBuffer(&ibv);

    list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(2, descGpu(slot, baseOff + 0));

    for (int i = 0; i < passCount; ++i) {
        int pass = passes[i];
        if (pass != kPassSolid && pass != kPassCutout && pass != kPassTranslucent) continue;
        ID3D12PipelineState* pso = gState.gfxPso[pass][hasDepth ? 1 : 0][revZ][flipYIdx].Get();
        if (!pso) continue;
        ID3D12Resource* argBuf = gState.solidArgBuffer.Get();
        UINT maxArgs = gState.maxSolidArgs;
        UINT64 countOffset = 0u;
        if (pass == kPassCutout) {
            argBuf = gState.cutoutArgBuffer.Get();
            maxArgs = gState.maxCutoutArgs;
            countOffset = 4u;
        } else if (pass == kPassTranslucent) {
            argBuf = gState.translucentSortedArgBuffer.Get();
            maxArgs = gState.maxTranslucentArgs;
            countOffset = 8u;
        }
        if (!argBuf || maxArgs == 0u || gState.lastSectionCount == 0u) continue;
        UINT tightMaxArgs = maxArgs;
        if (pass == kPassTranslucent) {
            const UINT transCap = (gState.flushedTranslucentSections > 0)
                ? static_cast<UINT>(gState.flushedTranslucentSections)
                : gState.lastSectionCount;
            tightMaxArgs = std::min(maxArgs, std::min(gState.lastSectionCount, transCap));
        } else {
            const uint64_t bound = static_cast<uint64_t>(gState.lastSectionCount) * kMaxArgsFactor;
            tightMaxArgs = static_cast<UINT>(std::min<uint64_t>(maxArgs, bound));
        }
        if (tightMaxArgs == 0u) continue;
        list->SetPipelineState(pso);
        list->ExecuteIndirect(gState.cmdSig.Get(), tightMaxArgs, argBuf, 0,
            gState.countBuffer.Get(), countOffset);
        if (pass == kPassTranslucent && hasDepth) {
            if (ID3D12PipelineState* depthPso = gState.gfxPsoTransDepth[revZ][flipYIdx].Get()) {
                list->SetPipelineState(depthPso);
                list->ExecuteIndirect(gState.cmdSig.Get(), tightMaxArgs, argBuf, 0,
                    gState.countBuffer.Get(), countOffset);
            }
        }
    }

    // Wave 5B: invalidate only state mutated by the indirect pass (root sig, PSO,
    // root CBV/SRV tables, IA VB slot 0, IB). Preserve OM targets, VB slots 1..15,
    // and viewport/scissor/topology caches that match what we just bound.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    for (int i = 0; i < 16; ++i) {
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    ctx->srvCacheCount = 0;
    ctx->vbCacheValid[0] = false;
    ctx->vbCacheValid[1] = false;
    ctx->ibCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST;
    ctx->topologyCacheValid = true;
}

}  // namespace dx12mc::gpu_terrain::detail
