// Cull/sort descriptor table setup, empty-scene count clear, and bitonic sort dispatch.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain::detail {

void clearCountsForEmptySceneLocked(CommandContext* ctx) {
    if (gState.countsZeroed) return;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device || !gState.countBuffer || !gState.cpuUavHeap) return;
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;
    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    markSlotUsed(slot);
    if (!gState.cullStaticDescValid[slot]) {
        D3D12_UNORDERED_ACCESS_VIEW_DESC cntUav{};
        cntUav.Format = DXGI_FORMAT_R32_TYPELESS;
        cntUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        cntUav.Buffer.NumElements = 3;
        cntUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
        dev->CreateUnorderedAccessView(gState.countBuffer.Get(), nullptr, &cntUav,
            descCpu(slot, kDescSlotCountClear));
    }
    if (ensureTerrainHeapBound(ctx)) {
        transitionBuf(list, gState.countBuffer.Get(), gState.countState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        const UINT zeros[4] = { 0, 0, 0, 0 };
        list->ClearUnorderedAccessViewUint(
            descGpu(slot, kDescSlotCountClear),
            gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart(),
            gState.countBuffer.Get(),
            zeros, 0, nullptr);
        transitionBuf(list, gState.countBuffer.Get(), gState.countState,
            D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        gState.countsZeroed = true;
        gState.translucentSortValid = false;
        gState.indirectCullValid = false;
        gState.lastSortCamValid = false;
    }
}

bool initGraphVisBuffersLocked(ID3D12Device* dev, uint32_t visWords, uint64_t visBytes) {
    D3D12_RANGE noRead{ 0, 0 };
    for (UINT i = 0; i < kFrameSlots; ++i) {
        gState.graphVisBuf[i] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, visBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_graph_vis");
        if (!gState.graphVisBuf[i]) return false;
        void* gp = nullptr;
        if (FAILED(gState.graphVisBuf[i]->Map(0, &noRead, &gp))) return false;
        gState.graphVisPtr[i] = static_cast<uint32_t*>(gp);
        std::memset(gp, 0xFF, static_cast<size_t>(visBytes));
    }
    gState.graphVisWordCount = visWords;
    gState.graphVisHash = 0;
    gState.graphVisRevision = 0;
    gState.lastCullGraphVisRev = UINT64_MAX;
    std::memset(gState.graphVisSlotRev, 0, sizeof(gState.graphVisSlotRev));
    return true;
}

void ensureCullDescriptorsLocked(ID3D12Device* dev, UINT slot) {
    if (!gState.cullStaticDescValid[slot]) {
        D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = DXGI_FORMAT_UNKNOWN;
        srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srv.Buffer.NumElements = static_cast<UINT>(gState.maxSections);
        srv.Buffer.StructureByteStride = sizeof(GpuSectionDesc);
        dev->CreateShaderResourceView(gState.sectionBuffer.Get(), &srv, descCpu(slot, kDescBaseCull + 0));

        D3D12_UNORDERED_ACCESS_VIEW_DESC argUav{};
        argUav.Format = DXGI_FORMAT_UNKNOWN;
        argUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        argUav.Buffer.NumElements = gState.maxSolidArgs;
        argUav.Buffer.StructureByteStride = sizeof(GpuTerrainDrawCmd);
        dev->CreateUnorderedAccessView(gState.solidArgBuffer.Get(), nullptr, &argUav, descCpu(slot, kDescBaseCull + 3));

        argUav.Buffer.NumElements = gState.maxCutoutArgs;
        dev->CreateUnorderedAccessView(gState.cutoutArgBuffer.Get(), nullptr, &argUav, descCpu(slot, kDescBaseCull + 4));

        D3D12_UNORDERED_ACCESS_VIEW_DESC cntUav{};
        cntUav.Format = DXGI_FORMAT_R32_TYPELESS;
        cntUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        cntUav.Buffer.NumElements = 3;
        cntUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
        dev->CreateUnorderedAccessView(gState.countBuffer.Get(), nullptr, &cntUav, descCpu(slot, kDescBaseCull + 5));
        dev->CreateUnorderedAccessView(gState.countBuffer.Get(), nullptr, &cntUav, descCpu(slot, kDescSlotCountClear));

        argUav.Buffer.NumElements = gState.maxTranslucentArgs;
        dev->CreateUnorderedAccessView(gState.translucentArgBuffer.Get(), nullptr, &argUav, descCpu(slot, kDescBaseCull + 6));

        D3D12_UNORDERED_ACCESS_VIEW_DESC keyUav{};
        keyUav.Format = DXGI_FORMAT_UNKNOWN;
        keyUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        keyUav.Buffer.NumElements = gState.sortKeyCapacity;
        keyUav.Buffer.StructureByteStride = sizeof(uint32_t) * 2u;
        dev->CreateUnorderedAccessView(gState.translucentSortKeys.Get(), nullptr, &keyUav, descCpu(slot, kDescBaseCull + 7));

        // Translucent sort descriptor table [t0=rawArgs, t1=counts, u0=sortedArgs, u1=sortKeys]
        D3D12_SHADER_RESOURCE_VIEW_DESC rawArgSrv{};
        rawArgSrv.Format = DXGI_FORMAT_UNKNOWN;
        rawArgSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        rawArgSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        rawArgSrv.Buffer.NumElements = gState.maxTranslucentArgs;
        rawArgSrv.Buffer.StructureByteStride = sizeof(GpuTerrainDrawCmd);
        dev->CreateShaderResourceView(gState.translucentArgBuffer.Get(), &rawArgSrv, descCpu(slot, kDescBaseSort + 0));

        D3D12_SHADER_RESOURCE_VIEW_DESC cntSrv{};
        cntSrv.Format = DXGI_FORMAT_R32_TYPELESS;
        cntSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        cntSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        cntSrv.Buffer.NumElements = 3;
        cntSrv.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_RAW;
        dev->CreateShaderResourceView(gState.countBuffer.Get(), &cntSrv, descCpu(slot, kDescBaseSort + 1));

        dev->CreateUnorderedAccessView(gState.translucentSortedArgBuffer.Get(), nullptr, &argUav, descCpu(slot, kDescBaseSort + 2));
        dev->CreateUnorderedAccessView(gState.translucentSortKeys.Get(), nullptr, &keyUav, descCpu(slot, kDescBaseSort + 3));

        gState.cullStaticDescValid[slot] = true;
    }
    if (gState.cullCachedHizRes[slot] != gState.hizTex.Get()) {
        D3D12_SHADER_RESOURCE_VIEW_DESC hizSrv{};
        hizSrv.Format = DXGI_FORMAT_R32_FLOAT;
        hizSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
        hizSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        hizSrv.Texture2D.MipLevels = gState.hizMipCount;
        dev->CreateShaderResourceView(gState.hizTex.Get(), &hizSrv, descCpu(slot, kDescBaseCull + 1));
        gState.cullCachedHizRes[slot] = gState.hizTex.Get();
    }
    if (gState.graphVisBuf[slot] && gState.cullCachedGraphVisRes[slot] != gState.graphVisBuf[slot].Get()) {
        D3D12_SHADER_RESOURCE_VIEW_DESC gsrv{};
        gsrv.Format = DXGI_FORMAT_UNKNOWN;
        gsrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        gsrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        gsrv.Buffer.NumElements = std::max(1u, gState.graphVisWordCount);
        gsrv.Buffer.StructureByteStride = sizeof(uint32_t);
        dev->CreateShaderResourceView(gState.graphVisBuf[slot].Get(), &gsrv, descCpu(slot, kDescBaseCull + 2));
        gState.cullCachedGraphVisRes[slot] = gState.graphVisBuf[slot].Get();
    }
}

void dispatchTranslucentSortLocked(ID3D12GraphicsCommandList* list, UINT slot, int transUpperBound) {
    list->SetComputeRootSignature(gState.univRootSig.Get());
    list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseSort + 0));
    list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseSort + 2));

    const uint32_t sortUpper = static_cast<uint32_t>(transUpperBound);
    if (sortUpper <= kSortFastN) {
        uint32_t sortConsts[4] = { gState.maxTranslucentArgs, 0u, 0u, kSortFastN };
        list->SetPipelineState(gState.translucentSortPso.Get());
        list->SetComputeRoot32BitConstants(0, 4, sortConsts, 0);
        list->Dispatch(1, 1, 1);
        return;
    }

    const uint32_t sortN = std::min<uint32_t>(nextPow2(sortUpper), gState.sortKeyCapacity);
    const uint32_t numBlocks = sortN / kSortFastN;

    // 1. Local 2048-element LDS sort + sentinel padding
    {
        uint32_t sortConsts[4] = { gState.maxTranslucentArgs, kSortFastN, 0u, sortN };
        list->SetPipelineState(gState.translucentSortInitPso.Get());
        list->SetComputeRoot32BitConstants(0, 4, sortConsts, 0);
        list->Dispatch(numBlocks, 1, 1);
        uavBarrier(list, gState.translucentSortKeys.Get());
    }

    // 2. Global bitonic merge stages (k = 4096..sortN)
    const uint32_t stepGroups = ((sortN >> 1u) + 255u) / 256u;
    for (uint32_t k = kSortFastN << 1u; k <= sortN; k <<= 1u) {
        list->SetPipelineState(gState.translucentSortStepPso.Get());
        for (uint32_t j = k >> 1u; j >= kSortFastN; j >>= 1u) {
            uint32_t sortConsts[4] = { gState.maxTranslucentArgs, k, j, sortN };
            list->SetComputeRoot32BitConstants(0, 4, sortConsts, 0);
            list->Dispatch(stepGroups, 1, 1);
            uavBarrier(list, gState.translucentSortKeys.Get());
        }
        // Fuse remaining j = 1024..1 within each 2048-element block in LDS.
        uint32_t localConsts[4] = { gState.maxTranslucentArgs, k, 0u, sortN };
        list->SetPipelineState(gState.translucentSortLocalMergePso.Get());
        list->SetComputeRoot32BitConstants(0, 4, localConsts, 0);
        list->Dispatch(numBlocks, 1, 1);
        uavBarrier(list, gState.translucentSortKeys.Get());
    }

    // 3. Scatter sorted commands into translucentSortedArgBuffer
    {
        const uint32_t scatterCount = std::min<uint32_t>(
            std::max(sortN, sortUpper), gState.maxTranslucentArgs);
        uint32_t scatterConsts[4] = { gState.maxTranslucentArgs, 0u, 0u, sortN };
        list->SetPipelineState(gState.translucentSortScatterPso.Get());
        list->SetComputeRoot32BitConstants(0, 4, scatterConsts, 0);
        list->Dispatch((scatterCount + 255u) / 256u, 1, 1);
    }
}

}  // namespace dx12mc::gpu_terrain::detail
