// Flush uploads, compute cull dispatch, and ExecuteIndirect rendering for dx12_gpu_block_entities.

#include "dx12_gpu_be_internal.h"

#include "dx12_device.h"
#include "dx12_gpu_entities.h"
#include "dx12_gpu_terrain.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace dx12mc::gpu_be {

namespace {

void writeBufSrv(ID3D12Device* dev, ID3D12Resource* res, UINT count, UINT stride,
                 D3D12_CPU_DESCRIPTOR_HANDLE dst) {
    D3D12_SHADER_RESOURCE_VIEW_DESC d{};
    d.Format = DXGI_FORMAT_UNKNOWN;
    d.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    d.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    d.Buffer.NumElements = count;
    d.Buffer.StructureByteStride = stride;
    dev->CreateShaderResourceView(res, &d, dst);
}

void ensureStaticDescriptorsLocked(ID3D12Device* dev, UINT slot, const gpu_entities::SharedArenaInfo& arena) {
    if (!gState.staticDescsWritten[slot]) {
        writeBufSrv(dev, gState.instanceBuf.Get(), (UINT)gState.maxInstances, sizeof(GpuBeInstance), descCpu(slot, kDescGfxInstances));
        writeBufSrv(dev, gState.basisBuf.Get(), (UINT)kMaxBases, sizeof(GpuBeBasis), descCpu(slot, kDescGfxBases));
        writeBufSrv(dev, gState.meshBuf.Get(), (UINT)kMaxMeshes, sizeof(GpuBeMeshDesc), descCpu(slot, kDescGfxMeshes));
        writeBufSrv(dev, gState.spriteBuf.Get(), (UINT)kMaxSprites, sizeof(GpuBeSprite), descCpu(slot, kDescGfxSprites));
        writeBufSrv(dev, gState.sectionBuf.Get(), (UINT)gState.maxDrawRanges, sizeof(GpuBeSectionDesc), descCpu(slot, kDescCullSections));

        D3D12_UNORDERED_ACCESS_VIEW_DESC argsUav{};
        argsUav.Format = DXGI_FORMAT_UNKNOWN;
        argsUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        argsUav.Buffer.NumElements = static_cast<UINT>(kBePassCount * gState.maxDrawRanges);
        argsUav.Buffer.StructureByteStride = sizeof(GpuBeDrawCmd);
        dev->CreateUnorderedAccessView(gState.indirectArgsBuf.Get(), nullptr, &argsUav, descCpu(slot, kDescCullArgsUav));

        D3D12_UNORDERED_ACCESS_VIEW_DESC cntUav{};
        cntUav.Format = DXGI_FORMAT_R32_TYPELESS;
        cntUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        cntUav.Buffer.NumElements = kCountBufferBytes / 4u;
        cntUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
        dev->CreateUnorderedAccessView(gState.countsBuf.Get(), nullptr, &cntUav, descCpu(slot, kDescCullCntUav));
        gState.staticDescsWritten[slot] = true;
    }
    if (arena.vertexArena && gState.cachedVertArena[slot] != arena.vertexArena) {
        writeBufSrv(dev, arena.vertexArena, (UINT)arena.maxVertices, sizeof(gpu_entities::GpuEntityVertex), descCpu(slot, kDescGfxVertArena));
        gState.cachedVertArena[slot] = arena.vertexArena;
    }
    if (arena.indexArena && gState.cachedIdxArena[slot] != arena.indexArena) {
        writeBufSrv(dev, arena.indexArena, (UINT)arena.maxIndices, sizeof(uint32_t), descCpu(slot, kDescGfxIdxArena));
        gState.cachedIdxArena[slot] = arena.indexArena;
    }
}

void rebuildFlatSectionsLocked() {
    if (!gState.sectionsDirty) return;
    gState.sectionsDirty = false;
    gState.flatSections.clear();
    std::memset(gState.passDrawCap, 0, sizeof(gState.passDrawCap));
    for (const auto& kv : gState.sections) {
        for (const auto& re : kv.second.ranges) {
            if (static_cast<int>(gState.flatSections.size()) >= gState.maxDrawRanges) break;
            gState.flatSections.push_back(re.desc);
            if (re.desc.passMode < kBePassCount) ++gState.passDrawCap[re.desc.passMode];
        }
    }
    if (!gState.flatSections.empty()) {
        size_t bytes = gState.flatSections.size() * sizeof(GpuBeSectionDesc);
        ID3D12Resource* src = nullptr;
        uint64_t srcOff = 0;
        if (stageBytesLocked(gState.flatSections.data(), bytes, 16, src, srcOff)) {
            gState.pendingCopies.push_back({
                src, srcOff, gState.sectionBuf.Get(), 0, static_cast<uint64_t>(bytes)
            });
            gState.hasPendingCopyFlag.store(true, std::memory_order_release);
        }
    }
}

}  // namespace

void flushCopiesLocked(CommandContext* ctx) {
    if (!ctx || !ctx->commandList || gState.pendingCopies.empty()) return;
    ID3D12GraphicsCommandList* list = ctx->commandList;

    D3D12_RESOURCE_BARRIER barriers[8] = {};
    UINT nb = 0;
    bool tInst = false, tBasis = false, tMesh = false, tSprite = false, tSec = false;
    for (const auto& c : gState.pendingCopies) {
        if (c.dst == gState.instanceBuf.Get()) tInst = true;
        else if (c.dst == gState.basisBuf.Get()) tBasis = true;
        else if (c.dst == gState.meshBuf.Get()) tMesh = true;
        else if (c.dst == gState.spriteBuf.Get()) tSprite = true;
        else if (c.dst == gState.sectionBuf.Get()) tSec = true;
    }
    if (tInst)   queueBarrier(barriers, nb, gState.instanceBuf.Get(), gState.instanceState, D3D12_RESOURCE_STATE_COPY_DEST);
    if (tBasis)  queueBarrier(barriers, nb, gState.basisBuf.Get(), gState.basisState, D3D12_RESOURCE_STATE_COPY_DEST);
    if (tMesh)   queueBarrier(barriers, nb, gState.meshBuf.Get(), gState.meshState, D3D12_RESOURCE_STATE_COPY_DEST);
    if (tSprite) queueBarrier(barriers, nb, gState.spriteBuf.Get(), gState.spriteState, D3D12_RESOURCE_STATE_COPY_DEST);
    if (tSec)    queueBarrier(barriers, nb, gState.sectionBuf.Get(), gState.sectionState, D3D12_RESOURCE_STATE_COPY_DEST);
    if (nb > 0) list->ResourceBarrier(nb, barriers);
    for (const auto& c : gState.pendingCopies) list->CopyBufferRegion(c.dst, c.dstOffset, c.src, c.srcOffset, c.size);
    gState.pendingCopies.clear();
    gState.hasPendingCopyFlag.store(false, std::memory_order_release);
    nb = 0;
    const auto srv = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
    if (tInst)   queueBarrier(barriers, nb, gState.instanceBuf.Get(), gState.instanceState, srv);
    if (tBasis)  queueBarrier(barriers, nb, gState.basisBuf.Get(), gState.basisState, srv);
    if (tMesh)   queueBarrier(barriers, nb, gState.meshBuf.Get(), gState.meshState, srv);
    if (tSprite) queueBarrier(barriers, nb, gState.spriteBuf.Get(), gState.spriteState, srv);
    if (tSec)    queueBarrier(barriers, nb, gState.sectionBuf.Get(), gState.sectionState, srv);
    if (nb > 0) list->ResourceBarrier(nb, barriers);

    UINT slot = ctx->currentListSlot % kFrameSlots;
    markSlotUsed(slot);
    gState.activeUploadSlot = (gState.activeUploadSlot + 1u) % kFrameSlots;
}

void flushUploads(CommandContext* ctx) {
    if (!ctx || !ctx->commandList || !gState.readyAtomic.load(std::memory_order_acquire)) return;
    TimedLockGuard lock(gState.mutex, kMtxBlockEntities);
    if (!gState.ready) return;
    syncCommandListGeneration(ctx);
    rebuildFlatSectionsLocked();
    flushCopiesLocked(ctx);
}

bool setFrameUniforms(CommandContext* ctx, const GpuBeFrameUniforms& uniforms) {
    if (!ctx || !gState.readyAtomic.load(std::memory_order_acquire)) return false;
    TimedLockGuard lock(gState.mutex, kMtxBlockEntities);
    if (!gState.ready) return false;
    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    GpuBeFrameUniforms u = uniforms;
    normalizeVec3(u.lightDir0);
    normalizeVec3(u.lightDir1);
    u.lightDir0[3] = 0.0f;
    u.lightDir1[3] = 0.0f;
    gState.lastUniforms = u;
    gState.hasUniforms = true;
    UINT cbvIdx = gState.frameUniformCursor[slot];
    if (cbvIdx >= kMaxFrameCbvSlots) cbvIdx = kMaxFrameCbvSlots - 1u;
    else gState.frameUniformCursor[slot] = cbvIdx + 1u;
    gState.activeFrameCbvSlot[slot] = cbvIdx;
    std::memcpy(gState.frameUniformPtr[slot] + static_cast<size_t>(cbvIdx) * sizeof(GpuBeFrameUniforms),
        &u, sizeof(GpuBeFrameUniforms));
    return true;
}

bool prepareAndCull(CommandContext* ctx,
                    double camX, double camY, double camZ,
                    Dx12Object* lightmapView,
                    bool hasDepth, bool flipY, bool enableHiZ,
                    float maxDistBlocks) {
    if (!ctx || !ctx->commandList || ctx->inRenderPass || !gState.readyAtomic.load(std::memory_order_acquire)) return false;
    gpu_entities::SharedArenaInfo arena = gpu_entities::getSharedArenaInfo();
    if (!arena.ready || !arena.vertexArena || !arena.indexArena) return false;
    gpu_entities::prepareExternalRead(ctx);

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = scene::getUniversalRootSignature();
    ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
    if (!rootSig || !bh) return false;

    UINT slot = 0;
    uint32_t secCount = 0;
    uint32_t maxRanges = 0;
    D3D12_GPU_VIRTUAL_ADDRESS cbvAddr = 0;
    ID3D12PipelineState* cullPso = nullptr;
    ID3D12Resource* argsBuf = nullptr;
    ID3D12Resource* cntBuf = nullptr;
    gpu_terrain::HiZPyramidInfo hiz = gpu_terrain::getHiZPyramidInfo();
    bool useHiZ = false;

    {
        TimedLockGuard lock(gState.mutex, kMtxBlockEntities);
        gState.preparedValid = false;
        if (!gState.ready || !gState.hasUniforms) return false;
        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return false;
        ID3D12Device* dev = dc.device.Get();

        syncCommandListGeneration(ctx);
        rebuildFlatSectionsLocked();
        flushCopiesLocked(ctx);

        secCount = static_cast<uint32_t>(gState.flatSections.size());
        if (secCount == 0u) return false;

        slot = ctx->currentListSlot % kFrameSlots;
        markSlotUsed(slot);
        ensureStaticDescriptorsLocked(dev, slot, arena);

        if (lightmapView && lightmapView->sourceTexture) {
            transitionTextureTo(ctx, lightmapView->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        }
        const uint64_t lmKey = (lightmapView && lightmapView->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(lightmapView->cpuHandle.ptr) : 1ull;
        if (gState.cachedLightmapCpu[slot] != lmKey) {
            if (lmKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(slot, kDescGfxLightmap), lightmapView->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                D3D12_SHADER_RESOURCE_VIEW_DESC ws{};
                ws.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
                ws.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
                ws.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                ws.Texture2D.MipLevels = 1;
                dev->CreateShaderResourceView(scene::getWhiteTex(), &ws, descCpu(slot, kDescGfxLightmap));
            }
            gState.cachedLightmapCpu[slot] = lmKey;
        }

        useHiZ = enableHiZ && hiz.valid && hiz.texture != nullptr;
        ID3D12Resource* hizRes = useHiZ ? hiz.texture : scene::getWhiteTex();
        if (gState.cachedHizRes[slot] != hizRes) {
            D3D12_SHADER_RESOURCE_VIEW_DESC hs{};
            hs.Format = useHiZ ? DXGI_FORMAT_R32_FLOAT : DXGI_FORMAT_R8G8B8A8_UNORM;
            hs.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
            hs.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            hs.Texture2D.MipLevels = useHiZ ? hiz.mipCount : 1u;
            dev->CreateShaderResourceView(hizRes, &hs, descCpu(slot, kDescCullHiZ));
            gState.cachedHizRes[slot] = hizRes;
        }

        GpuBeFrameUniforms u = gState.lastUniforms;
        if (flipY) u.flags |= kBeFrameFlipY; else u.flags &= ~kBeFrameFlipY;
        if (useHiZ) u.flags |= kBeFrameEnableHiZ; else u.flags &= ~kBeFrameEnableHiZ;
        if (maxDistBlocks > 0.0f) { u.flags |= kBeFrameEnableDistCull; u.maxDistSq = maxDistBlocks * maxDistBlocks; }
        else { u.flags &= ~kBeFrameEnableDistCull; u.maxDistSq = 0.0f; }
        u.camBlockX = (int32_t)std::floor(camX); u.camBlockY = (int32_t)std::floor(camY); u.camBlockZ = (int32_t)std::floor(camZ);
        u.camFracX = (float)(camX - (double)u.camBlockX); u.camFracY = (float)(camY - (double)u.camBlockY); u.camFracZ = (float)(camZ - (double)u.camBlockZ);
        u.sectionCount = secCount;
        UINT cbvIdx = gState.frameUniformCursor[slot];
        if (cbvIdx >= kMaxFrameCbvSlots) cbvIdx = kMaxFrameCbvSlots - 1u; else gState.frameUniformCursor[slot] = cbvIdx + 1u;
        gState.activeFrameCbvSlot[slot] = cbvIdx;
        std::memcpy(gState.frameUniformPtr[slot] + (size_t)cbvIdx * sizeof(GpuBeFrameUniforms), &u, sizeof(GpuBeFrameUniforms));
        cbvAddr = gState.frameUniformGpuVa[slot] + (UINT64)cbvIdx * sizeof(GpuBeFrameUniforms);

        D3D12_RESOURCE_BARRIER br[8] = {};
        UINT nb = 0;
        const auto srv = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
        const auto uav = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        queueBarrier(br, nb, gState.instanceBuf.Get(), gState.instanceState, srv);
        queueBarrier(br, nb, gState.basisBuf.Get(), gState.basisState, srv);
        queueBarrier(br, nb, gState.meshBuf.Get(), gState.meshState, srv);
        queueBarrier(br, nb, gState.spriteBuf.Get(), gState.spriteState, srv);
        queueBarrier(br, nb, gState.sectionBuf.Get(), gState.sectionState, srv);
        queueBarrier(br, nb, gState.indirectArgsBuf.Get(), gState.indirectArgsState, uav);
        queueBarrier(br, nb, gState.countsBuf.Get(), gState.countsState, uav);
        if (nb > 0) list->ResourceBarrier(nb, br);

        bindSingleDescHeap(ctx, bh, false);

        const UINT zeros[4] = { 0, 0, 0, 0 };
        list->ClearUnorderedAccessViewUint(descGpu(slot, kDescCullCntUav),
            gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart(),
            gState.countsBuf.Get(), zeros, 0, nullptr);
        D3D12_RESOURCE_BARRIER ub = {};
        ub.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
        ub.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
        ub.UAV.pResource = gState.countsBuf.Get();
        list->ResourceBarrier(1, &ub);

        maxRanges = static_cast<uint32_t>(gState.maxDrawRanges);
        cullPso = gState.cullPso.Get();
        argsBuf = gState.indirectArgsBuf.Get();
        cntBuf = gState.countsBuf.Get();
        const int revZ = (u.flags & kBeFrameReverseZ) ? 1 : 0;
        gState.indirectArgsState = D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT;
        gState.countsState = D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT;

        gState.preparedValid = true;
        gState.preparedCtx = ctx;
        gState.preparedFence = ctx->fenceValue;
        gState.preparedListSlot = ctx->currentListSlot;
        gState.preparedDescSlot = slot;
        gState.preparedMaxRanges = maxRanges;
        gState.preparedCbvAddr = cbvAddr;
        gState.preparedRevZ = revZ;
        for (int p = 0; p < kBePassCount; ++p) {
            gState.preparedPassCaps[p] = gState.passDrawCap[p];
        }
        (void)hasDepth;
    }

    // Dispatch compute cull
    bindComputeRootSig(ctx, rootSig);
    list->SetPipelineState(cullPso);
    list->SetComputeRootConstantBufferView(1, cbvAddr);
    uint32_t cullRc[6];
    cullRc[0] = maxRanges;
    cullRc[1] = useHiZ ? hiz.mipCount : 0u;
    float hw = useHiZ ? (float)hiz.width : 1.0f, hh = useHiZ ? (float)hiz.height : 1.0f, np = 0.05f;
    std::memcpy(&cullRc[2], &hw, 4); std::memcpy(&cullRc[3], &hh, 4); std::memcpy(&cullRc[4], &np, 4);
    cullRc[5] = useHiZ ? 1u : 0u;
    list->SetComputeRoot32BitConstants(0, 6, cullRc, 0);
    list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescCullSections));
    list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescCullArgsUav));
    list->Dispatch((secCount + 63u) / 64u, 1, 1);

    D3D12_RESOURCE_BARRIER postCull[2] = {};
    ID3D12Resource* pcRes[2] = { argsBuf, cntBuf };
    for (int i = 0; i < 2; ++i) {
        postCull[i].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        postCull[i].Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
        postCull[i].Transition.pResource = pcRes[i];
        postCull[i].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        postCull[i].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        postCull[i].Transition.StateAfter = D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT;
    }
    list->ResourceBarrier(2, postCull);
    return true;
}

}  // namespace dx12mc::gpu_be
