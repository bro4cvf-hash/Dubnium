// Compute frustum/Hi-Z/bucket cull dispatch for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain {

using namespace detail;

namespace {

float translucentSortEps() {
    static const float sEps = []() {
        char* env = nullptr;
        size_t len = 0;
        if (_dupenv_s(&env, &len, "DX12_TRANS_SORT_EPS") == 0 && env) {
            const float v = static_cast<float>(std::strtod(env, nullptr));
            std::free(env);
            if (v >= 0.0f && std::isfinite(v)) return v;
        }
        return 0.25f;
    }();
    return sEps;
}

double camPosDistSq(int32_t ax, int32_t ay, int32_t az,
    float afx, float afy, float afz,
    const int32_t bSec[3], const float bFrac[3]) {
    const double dx = static_cast<double>(ax - bSec[0]) * 16.0 + static_cast<double>(afx - bFrac[0]);
    const double dy = static_cast<double>(ay - bSec[1]) * 16.0 + static_cast<double>(afy - bFrac[1]);
    const double dz = static_cast<double>(az - bSec[2]) * 16.0 + static_cast<double>(afz - bFrac[2]);
    return dx * dx + dy * dy + dz * dz;
}

}  // namespace

void dispatchCull(CommandContext* ctx, int maxSectionCount) {
    if (!ctx || !ctx->commandList || maxSectionCount <= 0) return;
    { std::string flushErr; flushPendingEndRenderPass(ctx, flushErr); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    const bool useMesh = isMeshShaderActiveLocked();
    const int liveActive = gState.activeSections.load(std::memory_order_acquire);
    const int liveTrans = gState.activeTranslucentSections.load(std::memory_order_acquire);
    const int transUpperBound = std::max(liveTrans, gState.flushedTranslucentSections);
    const bool hasTranslucent = (transUpperBound > 0);

    // Sky-only / empty scene early-out: skip cullPso and sort dispatches when nothing
    // is active. Keep countBuffer zeroed once so ExecuteIndirect never reads stale counts.
    if (liveActive <= 0 && !hasTranslucent) {
        gState.lastSectionCount = 0;
        clearCountsForEmptySceneLocked(ctx);
        return;
    }

    UINT clampedCount = static_cast<UINT>(std::min(maxSectionCount, gState.maxSections));
    const uint32_t validHw = gState.validHighWater.load(std::memory_order_acquire);
    if (validHw > 0u) {
        clampedCount = std::min(clampedCount, validHw);
    }
    gState.lastSectionCount = clampedCount;

    if (useMesh && !hasTranslucent) {
        return;
    }

    const uint64_t transRevSnapshot = gState.translucentRevision.load(std::memory_order_acquire);
    const double sortEps = static_cast<double>(translucentSortEps());
    const bool transPosMatch = gState.hasLastFrameCamera
        && gState.lastSortCamValid
        && gState.lastSortTransRev == transRevSnapshot
        && gState.lastSortSectionCount == clampedCount
        && camPosDistSq(gState.lastFrameCamSecX, gState.lastFrameCamSecY, gState.lastFrameCamSecZ,
               gState.lastFrameCamFracX, gState.lastFrameCamFracY, gState.lastFrameCamFracZ,
               gState.lastSortPosSec, gState.lastSortPosFrac) <= sortEps * sortEps;
    const bool transSortDirty = !transPosMatch;
    // Frustum / Hi-Z culling stays strictly tied to exact viewProj so turning the camera never misses geometry.
    const bool frustumAndHizMatch = gState.hasLastFrameCamera
        && gState.lastSortTransRev == transRevSnapshot
        && gState.lastSortSectionCount == clampedCount
        && gState.lastSortFlags == gState.lastFrameFlags
        && std::abs(gState.lastCullFogEnd - gState.lastFrameFogEnd) <= 1e-3f
        && gState.lastSortTransSortedRes == gState.translucentSortedArgBuffer.Get()
        && gState.lastSortCountRes == gState.countBuffer.Get()
        && gState.lastSortHizRes == gState.hizTex.Get()
        && gState.lastSortHizRev == gState.hizBuiltGeometryRevision
        && gState.lastCullGraphVisRev == gState.graphVisRevision
        && std::memcmp(gState.lastSortViewProj, gState.lastFrameViewProj, sizeof(gState.lastSortViewProj)) == 0;
    if (useMesh && hasTranslucent && gState.translucentSortValid && frustumAndHizMatch && !transSortDirty) {
        syncCommandListGeneration(ctx);
        transitionBuf(ctx->commandList, gState.translucentSortedArgBuffer.Get(),
            gState.translucentSortedArgState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        transitionBuf(ctx->commandList, gState.countBuffer.Get(),
            gState.countState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        return;
    }
    if (!useMesh && gState.indirectCullValid && frustumAndHizMatch
        && (!hasTranslucent || !transSortDirty)
        && gState.lastCullGeomRev == gState.geometryRevision
        && gState.lastCullHasTranslucent == hasTranslucent
        && gState.lastCullSolidRes == gState.solidArgBuffer.Get()
        && gState.lastCullCutoutRes == gState.cutoutArgBuffer.Get()) {
        syncCommandListGeneration(ctx);
        transitionBuf(ctx->commandList, gState.solidArgBuffer.Get(),
            gState.solidArgState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        transitionBuf(ctx->commandList, gState.cutoutArgBuffer.Get(),
            gState.cutoutArgState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        if (hasTranslucent) {
            transitionBuf(ctx->commandList, gState.translucentSortedArgBuffer.Get(),
                gState.translucentSortedArgState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        }
        transitionBuf(ctx->commandList, gState.countBuffer.Get(),
            gState.countState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        return;
    }
    if (!useMesh) {
        gState.translucentSortValid = false;
    } else {
        gState.indirectCullValid = false;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return;
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    markSlotUsed(slot);

    // Ensure Hi-Z exists even before first buildHiZ so t1 SRV is always valid
    if (!gState.hizTex) {
        if (!ensureHiZTexture(dev, 1, 1)) return;
    }

    D3D12_RESOURCE_BARRIER barriers[8];
    UINT bCount = 0;
    auto queueTransition = [&](ID3D12Resource* res,
        D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
        if (!res || cur == dst) return;
        D3D12_RESOURCE_BARRIER& b = barriers[bCount++];
        b = {};
        b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        b.Transition.pResource = res;
        b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        b.Transition.StateBefore = cur;
        b.Transition.StateAfter = dst;
        cur = dst;
    };
    auto flushBarriers = [&]() {
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
            bCount = 0;
        }
    };

    queueTransition(gState.sectionBuffer.Get(), gState.sectionState,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    if (!useMesh) {
        queueTransition(gState.solidArgBuffer.Get(), gState.solidArgState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        queueTransition(gState.cutoutArgBuffer.Get(), gState.cutoutArgState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    }
    if (hasTranslucent) {
        queueTransition(gState.translucentArgBuffer.Get(), gState.translucentArgState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        queueTransition(gState.translucentSortKeys.Get(), gState.translucentSortKeysState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    }
    queueTransition(gState.countBuffer.Get(), gState.countState,
        D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    flushBarriers();

    // Cache static cull & sort descriptors; refresh t1 (Hi-Z) only when hizTex changes.
    ensureCullDescriptorsLocked(dev, slot);

    if (!ensureTerrainHeapBound(ctx)) return;

    // Zero count buffer (solid=0, cutout=0, translucent=0) via ClearUnorderedAccessViewUint
    const UINT zeros[4] = { 0, 0, 0, 0 };
    list->ClearUnorderedAccessViewUint(
        descGpu(slot, kDescSlotCountClear),
        gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart(),
        gState.countBuffer.Get(),
        zeros, 0, nullptr);
    uavBarrier(list, gState.countBuffer.Get());

    // When SM 6.5 AS+MS is active for solid/cutout, still run the lightweight
    // translucent-only cull + GPU bitonic sort so translucent stays sorted.
    bindComputeRootSig(ctx, gState.univRootSig.Get());
    list->SetPipelineState(useMesh ? gState.cullTranslucentOnlyPso.Get() : gState.cullPso.Get());
    list->SetComputeRootConstantBufferView(1,
        gState.frameUniformBuf[slot]->GetGPUVirtualAddress() + gState.frameUniformActiveOffset[slot]);
    list->SetComputeRoot32BitConstant(0, gState.maxTranslucentArgs, 0);
    list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseCull + 0));
    list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseCull + 3));

    UINT groups = (clampedCount + 63u) / 64u;
    if (groups > 0) {
        list->Dispatch(groups, 1, 1);
        gState.countsZeroed = false;
    } else {
        gState.countsZeroed = true;
    }

    // Sort translucent draw commands back-to-front.
    // Whenever cull ran (groups > 0), translucentArgBuffer & translucentSortKeys
    // were rewritten unsorted, so we must run the sort even if camera only rotated.
    const bool cullRan = (groups > 0);
    if (hasTranslucent && (transSortDirty || cullRan)) {
        queueTransition(gState.translucentArgBuffer.Get(), gState.translucentArgState,
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        queueTransition(gState.countBuffer.Get(), gState.countState,
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        queueTransition(gState.translucentSortedArgBuffer.Get(), gState.translucentSortedArgState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        // translucentSortKeys stays in UNORDERED_ACCESS; synchronize cull writes with sort reads/writes.
        {
            D3D12_RESOURCE_BARRIER& ub = barriers[bCount++];
            ub = {};
            ub.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
            ub.UAV.pResource = gState.translucentSortKeys.Get();
        }
        flushBarriers();

        dispatchTranslucentSortLocked(list, slot, transUpperBound);
        if (gState.hasLastFrameCamera) {
            gState.lastSortCamValid = true;
            gState.lastSortPosSec[0] = gState.lastFrameCamSecX;
            gState.lastSortPosSec[1] = gState.lastFrameCamSecY;
            gState.lastSortPosSec[2] = gState.lastFrameCamSecZ;
            gState.lastSortPosFrac[0] = gState.lastFrameCamFracX;
            gState.lastSortPosFrac[1] = gState.lastFrameCamFracY;
            gState.lastSortPosFrac[2] = gState.lastFrameCamFracZ;
        }
    }

    // Transition outputs to INDIRECT_ARGUMENT for ExecuteIndirect
    if (!useMesh) {
        queueTransition(gState.solidArgBuffer.Get(), gState.solidArgState,
            D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        queueTransition(gState.cutoutArgBuffer.Get(), gState.cutoutArgState,
            D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    }
    if (hasTranslucent) {
        queueTransition(gState.translucentSortedArgBuffer.Get(), gState.translucentSortedArgState,
            D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    }
    queueTransition(gState.countBuffer.Get(), gState.countState,
        D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    flushBarriers();

    const bool cacheCull = (groups > 0 && gState.hasLastFrameCamera)
        && ((useMesh && hasTranslucent) || !useMesh);
    if (cacheCull) {
        gState.translucentSortValid = (useMesh && hasTranslucent);
        gState.indirectCullValid = !useMesh;
        gState.lastCullGeomRev = gState.geometryRevision;
        gState.lastCullHasTranslucent = hasTranslucent;
        gState.lastSortTransRev = transRevSnapshot;
        gState.lastSortSectionCount = clampedCount;
        gState.lastSortFlags = gState.lastFrameFlags;
        gState.lastCullFogEnd = gState.lastFrameFogEnd;
        std::memcpy(gState.lastSortViewProj, gState.lastFrameViewProj, sizeof(gState.lastSortViewProj));
        gState.lastCullSolidRes = gState.solidArgBuffer.Get();
        gState.lastCullCutoutRes = gState.cutoutArgBuffer.Get();
        gState.lastSortTransSortedRes = gState.translucentSortedArgBuffer.Get();
        gState.lastSortCountRes = gState.countBuffer.Get();
        gState.lastSortHizRes = gState.hizTex.Get();
        gState.lastSortHizRev = gState.hizBuiltGeometryRevision;
        gState.lastCullGraphVisRev = gState.graphVisRevision;
    } else if ((useMesh && hasTranslucent) || !useMesh) {
        gState.translucentSortValid = false;
        gState.indirectCullValid = false;
        gState.lastSortCamValid = false;
    }

    ctx->currentPipeline = nullptr;
}

}  // namespace dx12mc::gpu_terrain
