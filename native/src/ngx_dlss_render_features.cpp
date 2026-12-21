// NGX DLSS SR / DLSS-G feature 创建与释放。

#include "ngx_dlss_render_internal.h"

#include <algorithm>

namespace dx12mc {

void dlssReleaseFeatures() {
    if (gDlssSrFeature) {
        NVSDK_NGX_D3D12_ReleaseFeature(gDlssSrFeature);
        gDlssSrFeature = nullptr;
    }
    if (gDlssSrParams) {
        NVSDK_NGX_D3D12_DestroyParameters(gDlssSrParams);
        gDlssSrParams = nullptr;
    }
    gDlssSrFeatureQuality = -1;
    gDlssSrFeaturePreset = -1;
    gDlssSrFeatureRenderW = gDlssSrFeatureRenderH = 0;
    gDlssSrFeatureOutW = gDlssSrFeatureOutH = 0;

    gDlssFgFeatureActive.store(false);
    if (gDlssFgFeature) {
        NVSDK_NGX_D3D12_ReleaseFeature(gDlssFgFeature);
        gDlssFgFeature = nullptr;
    }
    if (gDlssFgParams) {
        NVSDK_NGX_D3D12_DestroyParameters(gDlssFgParams);
        gDlssFgParams = nullptr;
    }
    gDlssFgFeatureRenderW = gDlssFgFeatureRenderH = 0;
    gDlssFgFeatureOutW = gDlssFgFeatureOutH = 0;
    gDlssFgMaxFrames = 1;
}

static NVSDK_NGX_PerfQuality_Value mapQuality(int q) {
    switch (q) {
        case 0: return NVSDK_NGX_PerfQuality_Value_DLAA;             // DLAA
        case 1: return NVSDK_NGX_PerfQuality_Value_MaxQuality;       // Quality
        case 2: return NVSDK_NGX_PerfQuality_Value_Balanced;         // Balanced
        case 3: return NVSDK_NGX_PerfQuality_Value_MaxPerf;          // Performance
        case 4: return NVSDK_NGX_PerfQuality_Value_UltraPerformance; // Ultra Performance
        default: return NVSDK_NGX_PerfQuality_Value_MaxQuality;      // Custom
    }
}

static bool acquireCapabilityParams(NVSDK_NGX_Parameter** out, std::string& err) {
    *out = nullptr;
    NVSDK_NGX_Result r = NVSDK_NGX_D3D12_GetCapabilityParameters(out);
    if (NVSDK_NGX_FAILED(r) || !*out) {
        err = std::string("DLSS: GetCapabilityParameters failed ") + dlssNgxResultText(r);
        return false;
    }
    return true;
}

bool dlssEnsureSrFeature(CommandContext* ctx, UINT renderW, UINT renderH,
    UINT outW, UINT outH, std::string& err) {
    if (gDlssSrFeature && gDlssSrFeatureQuality == gDlssCfg.quality
        && gDlssSrFeaturePreset == gDlssCfg.preset
        && gDlssSrFeatureRenderW == renderW && gDlssSrFeatureRenderH == renderH
        && gDlssSrFeatureOutW == outW && gDlssSrFeatureOutH == outH) {
        return true;
    }

    std::string waitErr;
    if (!deviceWaitIdle(waitErr)) {
        err = "DLSS SR: deviceWaitIdle before feature recreate failed: " + waitErr;
        return false;
    }
    dlssReleaseFeatures();

    NVSDK_NGX_Parameter* params = nullptr;
    if (!acquireCapabilityParams(&params, err)) return false;

    // 渲染预设提示：五档全部设置，NGX 按实际使用的档位选取。
    params->Set(NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_DLAA, gDlssCfg.preset);
    params->Set(NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Quality, gDlssCfg.preset);
    params->Set(NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Balanced, gDlssCfg.preset);
    params->Set(NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Performance, gDlssCfg.preset);
    params->Set(NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraPerformance, gDlssCfg.preset);
    params->Set(NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraQuality, gDlssCfg.preset);

    NVSDK_NGX_DLSS_Create_Params cp{};
    cp.Feature.InWidth = renderW;
    cp.Feature.InHeight = renderH;
    cp.Feature.InTargetWidth = outW;
    cp.Feature.InTargetHeight = outH;
    cp.Feature.InPerfQualityValue = mapQuality(gDlssCfg.quality);
    cp.InFeatureCreateFlags = NVSDK_NGX_DLSS_Feature_Flags_MVLowRes
        | NVSDK_NGX_DLSS_Feature_Flags_DepthInverted;
    cp.InEnableOutputSubrects = false;

    NVSDK_NGX_Handle* handle = nullptr;
    NVSDK_NGX_Result r = NGX_D3D12_CREATE_DLSS_EXT(ctx->commandList, 1, 1,
        &handle, params, &cp);
    dlssRestoreDrawHeap(ctx);
    if (NVSDK_NGX_FAILED(r) || !handle) {
        err = std::string("DLSS SR: CreateFeature failed ") + dlssNgxResultText(r);
        gDlssSrProbeFailed = true;
        NVSDK_NGX_D3D12_DestroyParameters(params);
        return false;
    }

    gDlssSrFeature = handle;
    gDlssSrParams = params;
    gDlssSrFeatureQuality = gDlssCfg.quality;
    gDlssSrFeaturePreset = gDlssCfg.preset;
    gDlssSrFeatureRenderW = renderW;
    gDlssSrFeatureRenderH = renderH;
    gDlssSrFeatureOutW = outW;
    gDlssSrFeatureOutH = outH;
    gDlssSrNeedsReset = true;
    gDlssSrProbeFailed = false;
    // 初始化阶段 SuperSampling_Available 在 ProjectID + CUSTOM 组合下会误报不可用，
    // 因此以「能否真正创建 feature」作为最终判据回写状态。
    ngxSetSrAvailable(true);
    dbgLog("DLSS SR: feature created render=%ux%u out=%ux%u quality=%d preset=%d",
        renderW, renderH, outW, outH, gDlssCfg.quality, gDlssCfg.preset);
    return true;
}

bool dlssEnsureFgFeature(CommandContext* ctx, UINT renderW, UINT renderH,
    UINT outW, UINT outH, std::string& err) {
    if (gDlssFgFeature && gDlssFgFeatureRenderW == renderW && gDlssFgFeatureRenderH == renderH
        && gDlssFgFeatureOutW == outW && gDlssFgFeatureOutH == outH) {
        return true;
    }

    std::string waitErr;
    if (!deviceWaitIdle(waitErr)) {
        err = "DLSS-G: deviceWaitIdle before feature recreate failed: " + waitErr;
        return false;
    }
    gDlssFgFeatureActive.store(false);
    if (gDlssFgFeature) {
        NVSDK_NGX_D3D12_ReleaseFeature(gDlssFgFeature);
        gDlssFgFeature = nullptr;
    }
    if (gDlssFgParams) {
        NVSDK_NGX_D3D12_DestroyParameters(gDlssFgParams);
        gDlssFgParams = nullptr;
    }

    NVSDK_NGX_Parameter* params = nullptr;
    if (!acquireCapabilityParams(&params, err)) return false;

    NVSDK_NGX_DLSSG_Create_Params cp{};
    cp.Width = outW;
    cp.Height = outH;
    cp.NativeBackbufferFormat = DXGI_FORMAT_R8G8B8A8_UNORM;
    cp.RenderWidth = renderW;
    cp.RenderHeight = renderH;
    cp.DynamicResolutionScaling = false;

    NVSDK_NGX_Handle* handle = nullptr;
    NVSDK_NGX_Result r = NGX_D3D12_CREATE_DLSSG(ctx->commandList, 1, 1,
        &handle, params, &cp);
    dlssRestoreDrawHeap(ctx);
    if (NVSDK_NGX_FAILED(r) || !handle) {
        err = std::string("DLSS-G: CreateFeature failed ") + dlssNgxResultText(r);
        NVSDK_NGX_D3D12_DestroyParameters(params);
        return false;
    }

    unsigned int maxFrames = 0;
    if (!NVSDK_NGX_FAILED(params->Get(NVSDK_NGX_DLSSG_Parameter_MultiFrameCountMax,
            &maxFrames)) && maxFrames > 0) {
        gDlssFgMaxFrames = (UINT)std::min<unsigned int>(maxFrames, (unsigned int)kMaxDlssFrames);
    } else {
        gDlssFgMaxFrames = 1;
    }

    gDlssFgFeature = handle;
    gDlssFgParams = params;
    gDlssFgFeatureRenderW = renderW;
    gDlssFgFeatureRenderH = renderH;
    gDlssFgFeatureOutW = outW;
    gDlssFgFeatureOutH = outH;
    gDlssFgNeedsReset = true;
    gDlssFgFeatureActive.store(true);
    dbgLog("DLSS-G: feature created render=%ux%u out=%ux%u maxFrames=%u driverRawMax=%u",
        renderW, renderH, outW, outH, gDlssFgMaxFrames, maxFrames);
    return true;
}

}  // namespace dx12mc
