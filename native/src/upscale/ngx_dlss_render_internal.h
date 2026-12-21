// Internal state and helpers shared across ngx_dlss_render*.cpp translation units.
#pragma once

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <d3d11.h>
#include <d3d12.h>
#include <d3dcompiler.h>

#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "nvsdk_ngx.h"
#include "nvsdk_ngx_defs.h"
#include "nvsdk_ngx_defs_dlssg.h"
#include "nvsdk_ngx_helpers.h"
#include "nvsdk_ngx_helpers_d3d.h"
#include "nvsdk_ngx_helpers_dlssg_d3d.h"

#include "dx12_device.h"
#include "ngx_dlss.h"
#include "ngx_dlss_render.h"

namespace dx12mc {

// DLSS-G 单次最多生成的帧数（每真实帧额外 5 帧 = 6x，受驱动 MultiFrameCountMax 约束）。
constexpr int kMaxDlssFrames = 5;

struct DlssSlotResources {
    ComPtr<ID3D12Resource> depth;   // R32_FLOAT，渲染分辨率，SRV+UAV
    ComPtr<ID3D12Resource> mv;      // R16G16_FLOAT，渲染分辨率，UAV
    ComPtr<ID3D12Resource> srOut;   // RGBA8，输出分辨率，UAV
    ComPtr<ID3D12Resource> real;    // RGBA8，输出分辨率，COPY_DEST/SRV
    ComPtr<ID3D12Resource> gen[kMaxDlssFrames];  // RGBA8，输出分辨率，UAV/COPY_SOURCE
    UINT renderW = 0, renderH = 0;
    UINT outW = 0, outH = 0;

    // 捕获只需要深度/运动矢量；DLSS 输出纹理按需分配，避免 XeSS-only 时
    // 白白占用 5 张全分辨率纹理 × 3 个槽位。
    bool valid() const {
        return depth && mv;
    }

    bool dlssValid() const {
        if (!srOut || !real) return false;
        for (int i = 0; i < kMaxDlssFrames; ++i) {
            if (!gen[i]) return false;
        }
        return true;
    }
};

struct DlssFrameCapture {
    bool valid = false;
    int slot = -1;
    UINT64 frameId = 0;
    UINT renderW = 0, renderH = 0;
    UINT outW = 0, outH = 0;
    float viewProj[16] = {};
    float invViewProj[16] = {};
    float invViewProjJittered[16] = {};
    float proj[16] = {};
    float invProj[16] = {};
    float prevViewProj[16] = {};
    float prevInvViewProj[16] = {};
    float cameraPos[3] = {};
    float cameraUp[3] = {};
    float cameraRight[3] = {};
    float cameraFwd[3] = {};
    float cameraNear = 0.05f;
    float cameraFar = 512.0f;
    float cameraFov = 1.2f;
    float cameraAspect = 1.0f;
    float jitterPx = 0.0f;
    float jitterPy = 0.0f;
};

struct DlssComputePipeline {
    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12PipelineState> pso;
    ComPtr<ID3D12DescriptorHeap> heap;
    UINT inc = 0;
    bool ready = false;
};

struct DlssPendingFrame {
    UINT64 key = 0;
    Dx12Surface* surface = nullptr;
    int slot = -1;
    int count = 0;
    UINT64 frameId = 0;
};

extern NgxDlssConfig gDlssCfg;
extern std::atomic<bool> gDlssExternalCapture;
extern std::atomic<bool> gDlssSoftwareFgActive;

extern bool gDlssFrameActive;
extern bool gDlssNotRenderingGameFrames;
extern UINT64 gDlssFrameCounter;

extern bool gDlssSrNeedsReset;
extern bool gDlssFgNeedsReset;
extern bool gDlssMvReset;

extern int gDlssCaptureSlot;
extern UINT64 gDlssCaptureFrameId;

extern UINT gDlssPendingRenderW;
extern UINT gDlssPendingRenderH;
extern UINT gDlssPendingOutW;
extern UINT gDlssPendingOutH;
extern bool gDlssResourcesDirty;

extern bool gDlssHasPrev;
extern float gDlssPrevViewProj[16];
extern float gDlssPrevInvViewProj[16];

extern DlssSlotResources gDlssSlots[kCommandRingSize];
extern DlssFrameCapture gDlssCapture;
extern NgxDlssFrameMotion gDlssFgMotionBindings[kCommandRingSize];

extern NVSDK_NGX_Handle* gDlssSrFeature;
extern NVSDK_NGX_Parameter* gDlssSrParams;
extern int gDlssSrFeatureQuality;
extern int gDlssSrFeaturePreset;
extern UINT gDlssSrFeatureRenderW;
extern UINT gDlssSrFeatureRenderH;
extern UINT gDlssSrFeatureOutW;
extern UINT gDlssSrFeatureOutH;
extern bool gDlssSrProbeFailed;

extern NVSDK_NGX_Handle* gDlssFgFeature;
extern NVSDK_NGX_Parameter* gDlssFgParams;
extern UINT gDlssFgFeatureRenderW;
extern UINT gDlssFgFeatureRenderH;
extern UINT gDlssFgFeatureOutW;
extern UINT gDlssFgFeatureOutH;
extern UINT gDlssFgMaxFrames;
extern std::atomic<bool> gDlssFgFeatureActive;

extern DlssComputePipeline gDlssCompute;

extern std::mutex gDlssPendingMtx;
extern std::vector<DlssPendingFrame> gDlssPending;
extern std::atomic<bool> gDlssPendingNonEmpty;
extern CommandContext* gDlssPresentCtx;

const char* dlssNgxResultText(NVSDK_NGX_Result r);
std::string dlssHrTextLocal(HRESULT hr);
void dlssMulMat(const float* a, const float* b, float* out);
bool dlssEnsureComputePipeline(std::string& err);
D3D12_CPU_DESCRIPTOR_HANDLE dlssComputeCpuHandle(int slot, int index);
D3D12_GPU_DESCRIPTOR_HANDLE dlssComputeGpuHandle(int slot);
void dlssRestoreDrawHeap(CommandContext* ctx);
void dlssReleaseFeatures();
void dlssReleaseSlotResources();
bool dlssEnsureResources(CommandContext* ctx, Dx12Surface* surface, std::string& err);
bool dlssEnsureSrFeature(CommandContext* ctx, UINT renderW, UINT renderH,
    UINT outW, UINT outH, std::string& err);
bool dlssEnsureFgFeature(CommandContext* ctx, UINT renderW, UINT renderH,
    UINT outW, UINT outH, std::string& err);
bool dlssCaptureFrameImpl(CommandContext* ctx, Dx12Surface* s, Dx12Object* depthTex,
    const float* data, int count, std::string& err);
bool dlssEvaluateSrImpl(CommandContext* ctx, Dx12Surface* s, Dx12Object* colorTex,
    ID3D12Resource** outSrTex, std::string& err);
bool dlssAfterBlitImpl(CommandContext* ctx, Dx12Surface* s,
    ID3D12Resource* realSource, std::string& err);
bool dlssPresentGeneratedFramesImpl(Dx12Surface* s, CommandContext* mainCtx,
    std::vector<int>& presentedIndices, std::string& err);

}  // namespace dx12mc
