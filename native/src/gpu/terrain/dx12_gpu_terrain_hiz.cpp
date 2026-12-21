// Conservative MIN/MAX Hi-Z depth pyramid builder for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain {

using namespace detail;

void buildHiZ(CommandContext* ctx, Dx12Object* depthTex, int depthWidth, int depthHeight) {
    if (!ctx || !ctx->commandList || !depthTex || !depthTex->resource) return;
    { std::string flushErr; flushPendingEndRenderPass(ctx, flushErr); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    // Hi-Z only culls terrain; skip texture ensure/rebuild on empty (sky-only) scenes.
    if (gState.activeSections.load(std::memory_order_acquire) <= 0) {
        gState.hizValid = false;
        return;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return;
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;

    if (!ensureHiZTexture(dev, depthWidth, depthHeight)) return;
    syncCommandListGeneration(ctx);

    uint32_t isReverseZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1u : 0u;

    // Hi-Z only culls terrain. When the camera pose, viewport, reverse-Z flag, depth
    // resource, and uploaded terrain geometry are all unchanged, the previous pyramid
    // remains valid in NON_PIXEL_SHADER_RESOURCE (D3D12 preserves read-only contents
    // across command lists), so skip the entire compute rebuild + heap switch.
    if (gState.hizValid
        && gState.hasLastFrameCamera
        && gState.hizBuiltGeometryRevision == gState.geometryRevision
        && gState.hizLastReverseZ == isReverseZ
        && gState.hizLastDepthRes == depthTex->resource.Get()
        && gState.hizLastCamSecX == gState.lastFrameCamSecX
        && gState.hizLastCamSecY == gState.lastFrameCamSecY
        && gState.hizLastCamSecZ == gState.lastFrameCamSecZ
        && gState.hizLastCamFracX == gState.lastFrameCamFracX
        && gState.hizLastCamFracY == gState.lastFrameCamFracY
        && gState.hizLastCamFracZ == gState.lastFrameCamFracZ
        && std::memcmp(gState.hizLastViewProj, gState.lastFrameViewProj, sizeof(gState.lastFrameViewProj)) == 0) {
        return;
    }

    UINT slot = ctx->currentListSlot % kFrameSlots;
    markSlotUsed(slot);

    // Transition source depth texture to NON_PIXEL_SHADER_RESOURCE
    transitionTextureTo(ctx, depthTex, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);

    // Transition entire Hi-Z texture to UNORDERED_ACCESS for mip generation
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = gState.hizTex.Get();
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
    list->ResourceBarrier(1, &b);

    if (!ensureTerrainHeapBound(ctx)) return;
    list->SetComputeRootSignature(gState.univRootSig.Get());

    int curW = gState.hizWidth;
    int curH = gState.hizHeight;

    // Refresh source depth SRV for Pass 1 only when resource/format changes.
    DXGI_FORMAT fmt = depthSrvFormat(depthTex->dxgiFormat);
    if (gState.hizCachedDepthRes[slot] != depthTex->resource.Get()
        || gState.hizCachedDepthFmt[slot] != fmt) {
        D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = fmt;
        srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
        srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srv.Texture2D.MipLevels = 1;
        dev->CreateShaderResourceView(depthTex->resource.Get(), &srv, descCpu(slot, kDescBaseHiZPass1));
        gState.hizCachedDepthRes[slot] = depthTex->resource.Get();
        gState.hizCachedDepthFmt[slot] = fmt;
    }

    // Pass 1: copy depth -> mip 0 and LDS-reduce mips 1..5 in a single dispatch.
    const UINT p1Mips = std::min<UINT>(6u, gState.hizMipCount);
    {
        uint32_t consts[6] = {
            static_cast<uint32_t>(std::max(1, depthWidth)),
            static_cast<uint32_t>(std::max(1, depthHeight)),
            static_cast<uint32_t>(curW),
            static_cast<uint32_t>(curH),
            isReverseZ,
            p1Mips
        };
        list->SetPipelineState(gState.hizPass1Pso.Get());
        list->SetComputeRoot32BitConstants(0, 6, consts, 0);
        list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseHiZPass1 + 0));
        list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseHiZPass1 + 1));
        list->Dispatch((curW + 31) / 32, (curH + 31) / 32, 1);
    }

    if (gState.hizMipCount <= p1Mips) {
        // Tiny texture (<= 32x32): all mips completed in Pass 1.
        D3D12_RESOURCE_BARRIER allDone{};
        allDone.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        allDone.Transition.pResource = gState.hizTex.Get();
        allDone.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        allDone.Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        allDone.Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
        list->ResourceBarrier(1, &allDone);
    } else {
        int m5W = std::max(1, curW >> 5);
        int m5H = std::max(1, curH >> 5);
        int m6W = std::max(1, m5W >> 1);
        int m6H = std::max(1, m5H >> 1);

        // Transition mip 5 UAV -> NON_PIXEL_SHADER_RESOURCE so Pass 2 can read it.
        D3D12_RESOURCE_BARRIER m5b{};
        m5b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        m5b.Transition.pResource = gState.hizTex.Get();
        m5b.Transition.Subresource = 5u;
        m5b.Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        m5b.Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
        list->ResourceBarrier(1, &m5b);

        if (m6W <= 64 && m6H <= 64) {
            // Pass 2 (all resolutions up to 4096x4096): single-group LDS reduction mips 6..N-1.
            UINT p2Mips = gState.hizMipCount - p1Mips;
            uint32_t consts[6] = {
                static_cast<uint32_t>(m5W),
                static_cast<uint32_t>(m5H),
                static_cast<uint32_t>(m6W),
                static_cast<uint32_t>(m6H),
                isReverseZ,
                p2Mips
            };
            list->SetPipelineState(gState.hizPass2Pso.Get());
            list->SetComputeRoot32BitConstants(0, 6, consts, 0);
            list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseHiZPass2 + 0));
            list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseHiZPass2 + 1));
            list->Dispatch(1, 1, 1);

            // Batch transition all remaining UAV mips (0..4, 6..N-1) -> NON_PIXEL_SHADER_RESOURCE.
            D3D12_RESOURCE_BARRIER rem[kHiZMipMax] = {};
            UINT remCount = 0;
            for (UINT mip = 0; mip < gState.hizMipCount; ++mip) {
                if (mip == 5u) continue;
                rem[remCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                rem[remCount].Transition.pResource = gState.hizTex.Get();
                rem[remCount].Transition.Subresource = mip;
                rem[remCount].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
                rem[remCount].Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
                ++remCount;
            }
            if (remCount > 0) {
                list->ResourceBarrier(remCount, rem);
            }
        } else {
            // Fallback for >4096x4096: per-mip conservative downsample using kDescBaseHiZFallback.
            list->SetPipelineState(gState.hizDownsamplePso.Get());
            int pw = m5W;
            int ph = m5H;
            for (UINT mip = 6u; mip < gState.hizMipCount; ++mip) {
                int nw = std::max(1, pw >> 1);
                int nh = std::max(1, ph >> 1);

                D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
                srv.Format = DXGI_FORMAT_R32_FLOAT;
                srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
                srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                srv.Texture2D.MostDetailedMip = mip - 1;
                srv.Texture2D.MipLevels = 1;
                dev->CreateShaderResourceView(gState.hizTex.Get(), &srv, descCpu(slot, kDescBaseHiZFallback));

                D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
                uav.Format = DXGI_FORMAT_R32_FLOAT;
                uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
                uav.Texture2D.MipSlice = mip;
                dev->CreateUnorderedAccessView(gState.hizTex.Get(), nullptr, &uav, descCpu(slot, kDescBaseHiZFallback + 1));

                uint32_t consts[6] = {
                    static_cast<uint32_t>(pw),
                    static_cast<uint32_t>(ph),
                    static_cast<uint32_t>(nw),
                    static_cast<uint32_t>(nh),
                    isReverseZ,
                    1u
                };
                list->SetComputeRoot32BitConstants(0, 6, consts, 0);
                list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseHiZFallback + 0));
                list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseHiZFallback + 1));
                list->Dispatch((nw + 7) / 8, (nh + 7) / 8, 1);

                D3D12_RESOURCE_BARRIER tb{};
                tb.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                tb.Transition.pResource = gState.hizTex.Get();
                tb.Transition.Subresource = mip;
                tb.Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
                tb.Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
                list->ResourceBarrier(1, &tb);

                pw = nw;
                ph = nh;
            }
            // Transition mips 0..4 UAV -> NON_PIXEL_SHADER_RESOURCE.
            D3D12_RESOURCE_BARRIER rem[5] = {};
            for (UINT mip = 0; mip < 5u; ++mip) {
                rem[mip].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                rem[mip].Transition.pResource = gState.hizTex.Get();
                rem[mip].Transition.Subresource = mip;
                rem[mip].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
                rem[mip].Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
            }
            list->ResourceBarrier(5, rem);
        }
    }

    gState.hizValid = true;
    gState.hizLastReverseZ = isReverseZ;
    gState.hizLastDepthRes = depthTex->resource.Get();
    gState.hizBuiltGeometryRevision = gState.geometryRevision;
    if (gState.hasLastFrameCamera) {
        std::memcpy(gState.hizLastViewProj, gState.lastFrameViewProj, sizeof(gState.lastFrameViewProj));
        gState.hizLastCamSecX = gState.lastFrameCamSecX;
        gState.hizLastCamSecY = gState.lastFrameCamSecY;
        gState.hizLastCamSecZ = gState.lastFrameCamSecZ;
        gState.hizLastCamFracX = gState.lastFrameCamFracX;
        gState.hizLastCamFracY = gState.lastFrameCamFracY;
        gState.hizLastCamFracZ = gState.lastFrameCamFracZ;
    }
    ctx->currentPipeline = nullptr;
}

}  // namespace dx12mc::gpu_terrain
