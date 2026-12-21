// DLSS / XeSS 每帧深度捕获与相机运动矢量 compute dispatch。

#include "ngx_dlss_render_internal.h"

#include <cstring>

namespace dx12mc {

bool dlssCaptureFrameImpl(CommandContext* ctx, Dx12Surface* s, Dx12Object* depthTex,
    const float* data, int count, std::string& err) {
    if (!ctx || !ctx->listOpen || !ctx->commandList) {
        err = "DLSS capture: command list not open";
        return false;
    }
    if (!s || !depthTex || !depthTex->resource) {
        err = "DLSS capture: invalid surface/depth";
        return false;
    }
    if (count < 98) {
        err = "DLSS capture: data buffer too small";
        return false;
    }
    const bool dlssWanted = gDlssCfg.srEnabled || gDlssCfg.fgEnabled;
    if (!dlssWanted && !gDlssExternalCapture.load() && !gDlssFrameActive) {
        return false;
    }
    // 外部后端（XeSS/自研帧生成）不依赖 NGX；只有 DLSS 本身需要 NGX 初始化成功。
    if (dlssWanted && !ngxIsInitialized()) {
        err = "DLSS capture: NGX not initialized";
        return false;
    }

    const D3D12_RESOURCE_DESC dd = depthTex->resource->GetDesc();
    const UINT renderW = (UINT)dd.Width;
    const UINT renderH = (UINT)dd.Height;
    const UINT outW = s->width;
    const UINT outH = s->height;
    if (renderW == 0 || renderH == 0 || outW == 0 || outH == 0) {
        err = "DLSS capture: zero dimensions";
        return false;
    }

    gDlssPendingRenderW = renderW;
    gDlssPendingRenderH = renderH;
    gDlssPendingOutW = outW;
    gDlssPendingOutH = outH;

    const int slot = (int)ctx->currentListSlot;
    if (slot < 0 || slot >= (int)kCommandRingSize) {
        err = "DLSS capture: bad list slot";
        return false;
    }
    DlssSlotResources& sr = gDlssSlots[slot];
    if (gDlssResourcesDirty || !sr.valid() || sr.renderW != renderW
        || sr.renderH != renderH || sr.outW != outW || sr.outH != outH) {
        // 自研帧生成路径不经过 blit 的 DLSS afterBlit，首次/尺寸变化时在
        // capture 内触发一次资源重建（deviceWaitIdle 等待此前队列完成）。
        if (!dlssEnsureResources(ctx, s, err)) {
            if (err.empty()) err = "DLSS capture: ensureResources failed";
            return false;
        }
    }

    if (!dlssEnsureComputePipeline(err)) return false;

    // 输入/输出状态。
    transitionTextureTo(ctx, depthTex,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, sr.depth.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    transitionTo(ctx, sr.mv.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_UNORDERED_ACCESS);

    // 每个槽位固定 3 个描述符；同一槽位上一帧（N-3）已由 beginCommandList 等待完成。
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = dlssComputeCpuHandle(slot, 0);
    DeviceContext& dc = deviceContextForJni();

    D3D12_SHADER_RESOURCE_VIEW_DESC srvDesc{};
    srvDesc.Format = DXGI_FORMAT_R32_FLOAT;
    srvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    srvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    srvDesc.Texture2D.MipLevels = 1;
    dc.device->CreateShaderResourceView(depthTex->resource.Get(), &srvDesc, cpu);

    D3D12_UNORDERED_ACCESS_VIEW_DESC uavDesc{};
    uavDesc.Format = DXGI_FORMAT_R32_FLOAT;
    uavDesc.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
    D3D12_CPU_DESCRIPTOR_HANDLE depthUav = dlssComputeCpuHandle(slot, 1);
    dc.device->CreateUnorderedAccessView(sr.depth.Get(), nullptr, &uavDesc, depthUav);

    uavDesc.Format = DXGI_FORMAT_R16G16_FLOAT;
    D3D12_CPU_DESCRIPTOR_HANDLE mvUav = dlssComputeCpuHandle(slot, 2);
    dc.device->CreateUnorderedAccessView(sr.mv.Get(), nullptr, &uavDesc, mvUav);

    // 常量：curVP、invVPJittered、prevVP、renderSize、pad。
    float constants[52] = {};
    std::memcpy(constants + 0, data + 0, 16 * sizeof(float));
    std::memcpy(constants + 16, data + 32, 16 * sizeof(float));
    const bool usePrev = gDlssHasPrev && !gDlssMvReset;
    if (usePrev) {
        std::memcpy(constants + 32, gDlssPrevViewProj, 16 * sizeof(float));
    } else {
        std::memcpy(constants + 32, data + 0, 16 * sizeof(float));
    }
    constants[48] = (float)renderW;
    constants[49] = (float)renderH;

    ID3D12GraphicsCommandList* cmd = ctx->commandList;
    ID3D12DescriptorHeap* heaps[] = { gDlssCompute.heap.Get() };
    cmd->SetDescriptorHeaps(1, heaps);
    cmd->SetComputeRootSignature(gDlssCompute.rootSig.Get());
    cmd->SetPipelineState(gDlssCompute.pso.Get());
    cmd->SetComputeRoot32BitConstants(0, 52, constants, 0);
    cmd->SetComputeRootDescriptorTable(1, dlssComputeGpuHandle(slot));
    cmd->Dispatch((renderW + 7) / 8, (renderH + 7) / 8, 1);
    dlssRestoreDrawHeap(ctx);

    // 保存本帧数据。
    gDlssCapture.valid = true;
    gDlssCapture.slot = slot;
    gDlssCapture.frameId = gDlssFrameCounter;
    gDlssCapture.renderW = renderW;
    gDlssCapture.renderH = renderH;
    gDlssCapture.outW = outW;
    gDlssCapture.outH = outH;
    std::memcpy(gDlssCapture.viewProj, data + 0, 16 * sizeof(float));
    std::memcpy(gDlssCapture.invViewProj, data + 16, 16 * sizeof(float));
    std::memcpy(gDlssCapture.invViewProjJittered, data + 32, 16 * sizeof(float));
    std::memcpy(gDlssCapture.proj, data + 48, 16 * sizeof(float));
    std::memcpy(gDlssCapture.invProj, data + 64, 16 * sizeof(float));
    std::memcpy(gDlssCapture.cameraPos, data + 80, 3 * sizeof(float));
    std::memcpy(gDlssCapture.cameraUp, data + 83, 3 * sizeof(float));
    std::memcpy(gDlssCapture.cameraRight, data + 86, 3 * sizeof(float));
    std::memcpy(gDlssCapture.cameraFwd, data + 89, 3 * sizeof(float));
    gDlssCapture.cameraNear = data[92];
    gDlssCapture.cameraFar = data[93];
    gDlssCapture.cameraFov = data[94];
    gDlssCapture.cameraAspect = data[95];
    gDlssCapture.jitterPx = data[96];
    gDlssCapture.jitterPy = data[97];

    if (usePrev) {
        std::memcpy(gDlssCapture.prevViewProj, gDlssPrevViewProj, 16 * sizeof(float));
        std::memcpy(gDlssCapture.prevInvViewProj, gDlssPrevInvViewProj, 16 * sizeof(float));
    } else {
        std::memcpy(gDlssCapture.prevViewProj, gDlssCapture.viewProj, 16 * sizeof(float));
        std::memcpy(gDlssCapture.prevInvViewProj, gDlssCapture.invViewProj, 16 * sizeof(float));
    }

    std::memcpy(gDlssPrevViewProj, gDlssCapture.viewProj, 16 * sizeof(float));
    std::memcpy(gDlssPrevInvViewProj, gDlssCapture.invViewProj, 16 * sizeof(float));
    gDlssHasPrev = true;
    gDlssMvReset = false;

    gDlssCaptureSlot = slot;
    gDlssCaptureFrameId = gDlssFrameCounter;

    static bool logged = false;
    if (!logged) {
        logged = true;
        dbgLog("DLSS capture: ok render=%ux%u out=%ux%u slot=%d",
            renderW, renderH, outW, outH, slot);
    }
    return true;
}

}  // namespace dx12mc
