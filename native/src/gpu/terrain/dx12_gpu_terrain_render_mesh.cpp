// SM 6.5 Amplification + Mesh Shader render pass recording for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain::detail {

void recordMeshPassesLocked(CommandContext* ctx, const int* passes, int passCount,
    Dx12Object* atlasView, Dx12Object* lightmapView, ID3D12Resource* atlasRes, ID3D12Resource* lightmapRes,
    uint64_t atlasCpuPtr, uint64_t lightmapCpuPtr, UINT slot, UINT tableIdx, UINT baseOff,
    bool tableWrapped, bool hasDepth, int revZ, int flipYIdx, int width, int height,
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr, bool allowMesh,
    const int* meshPhases, const bool* meshRecordVis, bool uavBarrierCurVis,
    uint64_t nowMs, bool diagPeriodic, uint32_t& sDiagCount, uint64_t& sLastDiagMs,
    uint32_t& sEarlyRetMask) {
    auto logEarlyRet = [&](uint32_t bit, const char* reason) {
        if (diagPeriodic || !(sEarlyRetMask & bit)) {
            sEarlyRetMask |= bit;
            sLastDiagMs = nowMs;
            ++sDiagCount;
            dbgLogInfo("[gpu_terrain][diag] early-return=%s listOpen=%d inRP=%d allowMesh=%d ready=%d idxReady=%d cmdList6=%d hizTex=%d atlas=%d lightmap=%d active=%d lastSec=%u hizValid=%d",
                reason,
                (ctx && ctx->listOpen) ? 1 : 0,
                (ctx && ctx->inRenderPass) ? 1 : 0,
                allowMesh ? 1 : 0,
                gState.ready.load(std::memory_order_acquire) ? 1 : 0,
                gState.indexBufReady ? 1 : 0,
                (ctx && ctx->commandList6) ? 1 : 0,
                gState.hizTex ? 1 : 0,
                atlasView ? 1 : 0,
                lightmapView ? 1 : 0,
                gState.activeSections.load(std::memory_order_acquire),
                gState.lastSectionCount,
                gState.hizValid ? 1 : 0);
        }
    };

    DeviceContext& dc = deviceContextForJni();
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;

    // Ensure Hi-Z exists even before first buildHiZ so t2 SRV is always valid.
    // hizTex is kept in NON_PIXEL_SHADER_RESOURCE outside buildHiZ().
    if (!gState.hizTex) {
        if (!ensureHiZTexture(dev, 1, 1)) {
            logEarlyRet(1u << 8, "hiz_create_failed");
            return;
        }
    }
    if (!gState.hizTex) {
        logEarlyRet(1u << 9, "hiz_null");
        return;
    }

    ID3D12GraphicsCommandList6* cmdList6 = ctx->commandList6;
    if (!cmdList6) {
        logEarlyRet(1u << 10, "cmdList6_null");
        return;
    }

    transitionBuf(list, gState.vertexArena.Get(), gState.vertexState,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionBuf(list, gState.sectionBuffer.Get(), gState.sectionState,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);

    const uint32_t curParity = gState.visParity & 1u;
    const uint32_t prevParity = curParity ^ 1u;
    bool anyRecordVis = false;
    if (meshRecordVis) {
        for (int i = 0; i < passCount; ++i) {
            if (meshRecordVis[i]) { anyRecordVis = true; break; }
        }
    }
    if (gState.visBitsBuf[prevParity]) {
        transitionBuf(list, gState.visBitsBuf[prevParity].Get(), gState.visBitsState[prevParity],
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    }
    if (anyRecordVis && gState.visBitsBuf[curParity]) {
        transitionBuf(list, gState.visBitsBuf[curParity].Get(), gState.visBitsState[curParity],
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        if (uavBarrierCurVis) {
            uavBarrier(list, gState.visBitsBuf[curParity].Get());
        }
    }

    if (!gState.visUavDescValid[slot] && gState.visBitsBuf[0] && gState.visBitsBuf[1]) {
        uint32_t visWords = std::max(1u, static_cast<uint32_t>((gState.maxSections + 31) / 32));
        D3D12_UNORDERED_ACCESS_VIEW_DESC vuav{};
        vuav.Format = DXGI_FORMAT_UNKNOWN;
        vuav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        vuav.Buffer.NumElements = visWords;
        vuav.Buffer.StructureByteStride = sizeof(uint32_t);
        dev->CreateUnorderedAccessView(gState.visBitsBuf[0].Get(), nullptr, &vuav,
            descCpu(slot, kDescSlotVisUav + 0));
        dev->CreateUnorderedAccessView(gState.visBitsBuf[1].Get(), nullptr, &vuav,
            descCpu(slot, kDescSlotVisUav + 1));
        gState.visUavDescValid[slot] = true;
    }

    //   t0=sectionBuffer, t1=vertexArena, t2=hizTex, t3=atlasView, t4=lightmapView, t5=prevVis, t6=graphVis
    // Cached per (slot, tableIdx) so steady-state SOLID/CUTOUT passes skip
    // redundant CreateShaderResourceView / CopyDescriptorsSimple calls.
    auto& tc = gState.meshPassCache[slot][tableIdx];
    if (tableWrapped) {
        tc.meshAtlasCpuPtr = 0;
        tc.meshAtlasRes = nullptr;
        tc.meshLightmapCpuPtr = 0;
        tc.meshLightmapRes = nullptr;
    }
    if (tc.secRes != gState.sectionBuffer.Get()) {
        D3D12_SHADER_RESOURCE_VIEW_DESC secSrv{};
        secSrv.Format = DXGI_FORMAT_UNKNOWN;
        secSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        secSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        secSrv.Buffer.NumElements = static_cast<UINT>(gState.maxSections);
        secSrv.Buffer.StructureByteStride = sizeof(GpuSectionDesc);
        dev->CreateShaderResourceView(gState.sectionBuffer.Get(), &secSrv, descCpu(slot, baseOff + 0));
        tc.secRes = gState.sectionBuffer.Get();
    }
    if (tc.vertRes != gState.vertexArena.Get()) {
        D3D12_SHADER_RESOURCE_VIEW_DESC vertSrv{};
        vertSrv.Format = DXGI_FORMAT_UNKNOWN;
        vertSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        vertSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        vertSrv.Buffer.NumElements = static_cast<UINT>(gState.maxVertices);
        vertSrv.Buffer.StructureByteStride = 16;  // sizeof(uint4) == sizeof(GpuPackedVertex16)
        dev->CreateShaderResourceView(gState.vertexArena.Get(), &vertSrv, descCpu(slot, baseOff + 1));
        tc.vertRes = gState.vertexArena.Get();
        tc.indirectAtlasCpuPtr = 0;
        tc.indirectAtlasRes = nullptr;
    }
    if (tc.hizRes != gState.hizTex.Get() || tc.hizMips != gState.hizMipCount) {
        D3D12_SHADER_RESOURCE_VIEW_DESC hizSrv{};
        hizSrv.Format = DXGI_FORMAT_R32_FLOAT;
        hizSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
        hizSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        hizSrv.Texture2D.MipLevels = gState.hizMipCount;
        dev->CreateShaderResourceView(gState.hizTex.Get(), &hizSrv, descCpu(slot, baseOff + 2));
        tc.hizRes = gState.hizTex.Get();
        tc.hizMips = gState.hizMipCount;
        tc.indirectLightmapCpuPtr = 0;
        tc.indirectLightmapRes = nullptr;
    }
    if (atlasCpuPtr != 0 && (tc.meshAtlasCpuPtr != atlasCpuPtr || tc.meshAtlasRes != atlasRes)) {
        dev->CopyDescriptorsSimple(1, descCpu(slot, baseOff + 3), atlasView->cpuHandle,
            D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
        tc.meshAtlasCpuPtr = tableWrapped ? 0 : atlasCpuPtr;
        tc.meshAtlasRes = tableWrapped ? nullptr : atlasRes;
    }
    if (lightmapCpuPtr != 0 && (tc.meshLightmapCpuPtr != lightmapCpuPtr || tc.meshLightmapRes != lightmapRes)) {
        dev->CopyDescriptorsSimple(1, descCpu(slot, baseOff + 4), lightmapView->cpuHandle,
            D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
        tc.meshLightmapCpuPtr = tableWrapped ? 0 : lightmapCpuPtr;
        tc.meshLightmapRes = tableWrapped ? nullptr : lightmapRes;
    }
    ID3D12Resource* prevVisPtr = gState.visBitsBuf[prevParity].Get();
    if (prevVisPtr && tc.prevVisRes != prevVisPtr) {
        uint32_t visWords = std::max(1u, static_cast<uint32_t>((gState.maxSections + 31) / 32));
        D3D12_SHADER_RESOURCE_VIEW_DESC vsrv{};
        vsrv.Format = DXGI_FORMAT_UNKNOWN;
        vsrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        vsrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        vsrv.Buffer.NumElements = visWords;
        vsrv.Buffer.StructureByteStride = sizeof(uint32_t);
        dev->CreateShaderResourceView(prevVisPtr, &vsrv, descCpu(slot, baseOff + 5));
        tc.prevVisRes = tableWrapped ? nullptr : prevVisPtr;
    }
    ID3D12Resource* graphVisPtr = gState.graphVisBuf[slot].Get();
    if (graphVisPtr && tc.graphVisRes != graphVisPtr) {
        D3D12_SHADER_RESOURCE_VIEW_DESC gsrv{};
        gsrv.Format = DXGI_FORMAT_UNKNOWN;
        gsrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        gsrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        gsrv.Buffer.NumElements = std::max(1u, gState.graphVisWordCount);
        gsrv.Buffer.StructureByteStride = sizeof(uint32_t);
        dev->CreateShaderResourceView(graphVisPtr, &gsrv, descCpu(slot, baseOff + 6));
        tc.graphVisRes = tableWrapped ? nullptr : graphVisPtr;
    }

    if (!ensureTerrainHeapBound(ctx)) {
        logEarlyRet(1u << 11, "heap_bind_failed");
        return;
    }

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, width, height };
        if (!ctx->viewportCacheValid ||
            ctx->viewportCache.TopLeftX != vp.TopLeftX ||
            ctx->viewportCache.TopLeftY != vp.TopLeftY ||
            ctx->viewportCache.Width != vp.Width ||
            ctx->viewportCache.Height != vp.Height ||
            ctx->viewportCache.MinDepth != vp.MinDepth ||
            ctx->viewportCache.MaxDepth != vp.MaxDepth) {
            list->RSSetViewports(1, &vp);
            ctx->viewportCache = vp;
            ctx->viewportCacheValid = true;
        }
        if (!ctx->scissorCacheValid ||
            ctx->scissorCache.left != sc.left ||
            ctx->scissorCache.top != sc.top ||
            ctx->scissorCache.right != sc.right ||
            ctx->scissorCache.bottom != sc.bottom) {
            list->RSSetScissorRects(1, &sc);
            ctx->scissorCache = sc;
            ctx->scissorCacheValid = true;
        }
    }

    const int liveActive = gState.activeSections.load(std::memory_order_acquire);
    const uint32_t validHw = gState.validHighWater.load(std::memory_order_acquire);
    uint32_t dispatchSections = gState.lastSectionCount > 0
        ? gState.lastSectionCount
        : static_cast<uint32_t>(std::max(0, liveActive));
    if (validHw > 0u) {
        dispatchSections = std::min(dispatchSections, validHw);
    } else if (liveActive <= 0) {
        dispatchSections = 0u;
    }
    dispatchSections = std::min(dispatchSections, static_cast<uint32_t>(gState.maxSections));

    if (diagPeriodic || (dispatchSections == 0u && !(sEarlyRetMask & (1u << 12)))) {
        if (dispatchSections == 0u) sEarlyRetMask |= (1u << 12);
        sLastDiagMs = nowMs;
        ++sDiagCount;
        dbgLogInfo("[gpu_terrain][diag] listOpen=%d inRP=%d allowMesh=%d useMesh=1 cmdList6=%d slot=%u liveActive=%d lastSec=%u dispatchSec=%u hizValid=%d revZ=%d flipY=%d active=%d hizTex=%d atlasTex=%d lmTex=%d",
            ctx->listOpen ? 1 : 0,
            ctx->inRenderPass ? 1 : 0,
            allowMesh ? 1 : 0,
            cmdList6 ? 1 : 0,
            slot,
            liveActive,
            gState.lastSectionCount,
            dispatchSections,
            gState.hizValid ? 1 : 0,
            revZ,
            flipYIdx,
            liveActive,
            gState.hizTex ? 1 : 0,
            atlasRes ? 1 : 0,
            lightmapRes ? 1 : 0);
    }

    D3D12_GPU_DESCRIPTOR_HANDLE srvTable = descGpu(slot, baseOff);
    D3D12_GPU_DESCRIPTOR_HANDLE curVisUav = gState.visBitsBuf[curParity]
        ? descGpu(slot, kDescSlotVisUav + curParity)
        : D3D12_GPU_DESCRIPTOR_HANDLE{};
    for (int i = 0; i < passCount; ++i) {
        int ph = meshPhases ? meshPhases[i] : 0;
        bool recVis = meshRecordVis ? meshRecordVis[i] : false;
        gpu_terrain_mesh::dispatchPass(
            cmdList6,
            frameCbvAddr,
            srvTable,
            passes[i],
            dispatchSections,
            hasDepth,
            revZ != 0,
            flipYIdx != 0,
            i == 0,
            ph,
            recVis,
            curVisUav);
    }

    // Wave 5B: invalidate only state mutated by the mesh pass (root sig, PSO,
    // root CBV/SRV tables). Preserve OM targets, IA VB/IB/topology, and
    // viewport/scissor caches that we kept in sync above.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    for (int i = 0; i < 16; ++i) {
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    ctx->srvCacheCount = 0;
}

}  // namespace dx12mc::gpu_terrain::detail
