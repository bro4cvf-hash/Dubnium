// DLSS / XeSS 共享捕获管线资源生命周期与 compute 管线。

#include "ngx_dlss_render_internal.h"
#include "ngx_dlss_render_shaders.h"
#include "dx12_pso_cache.h"

#include <algorithm>
#include <cstdio>
#include <cstring>

namespace dx12mc {

// ---------------------------------------------------------------------------
// 共享状态定义
// ---------------------------------------------------------------------------

NgxDlssConfig gDlssCfg;
std::atomic<bool> gDlssExternalCapture{false};
std::atomic<bool> gDlssSoftwareFgActive{false};

bool gDlssFrameActive = false;
bool gDlssNotRenderingGameFrames = false;
UINT64 gDlssFrameCounter = 0;

bool gDlssSrNeedsReset = true;
bool gDlssFgNeedsReset = true;
bool gDlssMvReset = true;

int gDlssCaptureSlot = -1;
UINT64 gDlssCaptureFrameId = 0;

UINT gDlssPendingRenderW = 0, gDlssPendingRenderH = 0;
UINT gDlssPendingOutW = 0, gDlssPendingOutH = 0;
bool gDlssResourcesDirty = true;

bool gDlssHasPrev = false;
float gDlssPrevViewProj[16] = {};
float gDlssPrevInvViewProj[16] = {};

DlssSlotResources gDlssSlots[kCommandRingSize];
DlssFrameCapture gDlssCapture;
NgxDlssFrameMotion gDlssFgMotionBindings[kCommandRingSize];

NVSDK_NGX_Handle* gDlssSrFeature = nullptr;
NVSDK_NGX_Parameter* gDlssSrParams = nullptr;
int gDlssSrFeatureQuality = -1;
int gDlssSrFeaturePreset = -1;
UINT gDlssSrFeatureRenderW = 0, gDlssSrFeatureRenderH = 0;
UINT gDlssSrFeatureOutW = 0, gDlssSrFeatureOutH = 0;
bool gDlssSrProbeFailed = false;

NVSDK_NGX_Handle* gDlssFgFeature = nullptr;
NVSDK_NGX_Parameter* gDlssFgParams = nullptr;
UINT gDlssFgFeatureRenderW = 0, gDlssFgFeatureRenderH = 0;
UINT gDlssFgFeatureOutW = 0, gDlssFgFeatureOutH = 0;
UINT gDlssFgMaxFrames = 1;
std::atomic<bool> gDlssFgFeatureActive{false};

DlssComputePipeline gDlssCompute;

std::mutex gDlssPendingMtx;
std::vector<DlssPendingFrame> gDlssPending;
std::atomic<bool> gDlssPendingNonEmpty{false};
CommandContext* gDlssPresentCtx = nullptr;

// ---------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------

const char* dlssNgxResultText(NVSDK_NGX_Result r) {
    static char buf[32];
    std::snprintf(buf, sizeof(buf), "0x%08x", (unsigned)r);
    return buf;
}

std::string dlssHrTextLocal(HRESULT hr) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "0x%08x", (unsigned)hr);
    return std::string(buf);
}

static bool compileCs(const char* src, const char* name, ComPtr<ID3DBlob>& out,
    std::string& err) {
    ComPtr<ID3DBlob> errBlob;
    HRESULT hr = dx12mc::psocache::compileShaderCached(src, std::strlen(src), name, nullptr, nullptr,
        "main", "cs_5_1", 0, 0, &out, &errBlob);
    if (FAILED(hr)) {
        std::string msg;
        if (errBlob && errBlob->GetBufferSize() > 0) {
            const char* m = static_cast<const char*>(errBlob->GetBufferPointer());
            msg.assign(m, errBlob->GetBufferSize());
        }
        err = std::string("D3DCompile(cs_5_1) hr=") + dlssHrTextLocal(hr)
            + (msg.empty() ? "" : "\n" + msg);
        return false;
    }
    return true;
}

// 行主序、行向量约定：C = A * B（C[i][j] = sum_k A[i][k] * B[k][j]）。
void dlssMulMat(const float* a, const float* b, float* out) {
    float r[16];
    for (int i = 0; i < 4; ++i) {
        for (int j = 0; j < 4; ++j) {
            float s = 0.0f;
            for (int k = 0; k < 4; ++k) {
                s += a[i * 4 + k] * b[k * 4 + j];
            }
            r[i * 4 + j] = s;
        }
    }
    std::memcpy(out, r, sizeof(r));
}

static ID3D12Resource* createTex2D(DXGI_FORMAT fmt, UINT w, UINT h,
    D3D12_RESOURCE_FLAGS flags, std::string& err) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        err = "DLSS: device not initialized";
        return nullptr;
    }
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    desc.Width = std::max(1u, w);
    desc.Height = std::max(1u, h);
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.Format = fmt;
    desc.SampleDesc.Count = 1;
    desc.Flags = flags;

    D3D12_HEAP_PROPERTIES heap{};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;

    ID3D12Resource* res = nullptr;
    HRESULT hr = dc.device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE,
        &desc, D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&res));
    if (FAILED(hr)) {
        err = "DLSS: CreateCommittedResource failed " + dlssHrTextLocal(hr);
        return nullptr;
    }
    return res;
}

// ---------------------------------------------------------------------------
// 运动矢量 / 深度拷贝 compute 管线
// ---------------------------------------------------------------------------

bool dlssEnsureComputePipeline(std::string& err) {
    if (gDlssCompute.ready) return true;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        err = "DLSS compute: device not initialized";
        return false;
    }

    D3D12_DESCRIPTOR_RANGE ranges[2]{};
    ranges[0].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    ranges[0].NumDescriptors = 1;
    ranges[0].BaseShaderRegister = 0;
    ranges[0].OffsetInDescriptorsFromTableStart = 0;
    ranges[1].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
    ranges[1].NumDescriptors = 2;
    ranges[1].BaseShaderRegister = 0;
    ranges[1].OffsetInDescriptorsFromTableStart = 1;

    D3D12_ROOT_PARAMETER params[2]{};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[0].Constants.ShaderRegister = 0;
    params[0].Constants.Num32BitValues = 52;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[1].DescriptorTable.NumDescriptorRanges = 2;
    params[1].DescriptorTable.pDescriptorRanges = ranges;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = 2;
    rsDesc.pParameters = params;

    ComPtr<ID3DBlob> sigBlob, sigErr;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1,
        &sigBlob, &sigErr);
    if (FAILED(hr)) {
        err = "DLSS compute: serialize root signature failed " + dlssHrTextLocal(hr);
        return false;
    }
    hr = dc.device->CreateRootSignature(0, sigBlob->GetBufferPointer(),
        sigBlob->GetBufferSize(), IID_PPV_ARGS(&gDlssCompute.rootSig));
    if (FAILED(hr)) {
        err = "DLSS compute: CreateRootSignature failed " + dlssHrTextLocal(hr);
        return false;
    }

    ComPtr<ID3DBlob> csBlob;
    if (!compileCs(kDlssMvShader, "dlss_mv_cs", csBlob, err)) return false;

    D3D12_COMPUTE_PIPELINE_STATE_DESC psoDesc{};
    psoDesc.pRootSignature = gDlssCompute.rootSig.Get();
    psoDesc.CS.pShaderBytecode = csBlob->GetBufferPointer();
    psoDesc.CS.BytecodeLength = csBlob->GetBufferSize();
    static const char kDlssMvRsId[] = "ngx_dlss_mv_v1";
    const dx12mc::psocache::Key128 mvKey = dx12mc::psocache::computeComputePsoKey(
        psoDesc, kDlssMvRsId, sizeof(kDlssMvRsId) - 1, 0u);
    hr = dx12mc::psocache::getOrCreateComputePso(
        dc.device.Get(), mvKey, psoDesc, IID_PPV_ARGS(&gDlssCompute.pso));
    if (FAILED(hr)) {
        err = "DLSS compute: CreateComputePipelineState failed " + dlssHrTextLocal(hr);
        return false;
    }

    D3D12_DESCRIPTOR_HEAP_DESC heapDesc{};
    heapDesc.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    heapDesc.NumDescriptors = 3 * 3;  // 3 个槽位 × [depth SRV, depth UAV, mv UAV]
    heapDesc.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
    hr = dc.device->CreateDescriptorHeap(&heapDesc, IID_PPV_ARGS(&gDlssCompute.heap));
    if (FAILED(hr)) {
        err = "DLSS compute: CreateDescriptorHeap failed " + dlssHrTextLocal(hr);
        return false;
    }
    gDlssCompute.inc = dc.device->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    gDlssCompute.ready = true;
    dbgLog("DLSS compute: pipeline ready");
    return true;
}

D3D12_CPU_DESCRIPTOR_HANDLE dlssComputeCpuHandle(int slot, int index) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = gDlssCompute.heap->GetCPUDescriptorHandleForHeapStart();
    h.ptr += (SIZE_T)(slot * 3 + index) * gDlssCompute.inc;
    return h;
}

D3D12_GPU_DESCRIPTOR_HANDLE dlssComputeGpuHandle(int slot) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = gDlssCompute.heap->GetGPUDescriptorHandleForHeapStart();
    h.ptr += (SIZE_T)(slot * 3) * gDlssCompute.inc;
    return h;
}

void dlssRestoreDrawHeap(CommandContext* ctx) {
    if (!ctx) return;
    DeviceContext& dc = deviceContextForJni();
    if (dc.drawHeap) {
        ID3D12DescriptorHeap* heaps[] = { dc.drawHeap.Get() };
        ctx->commandList->SetDescriptorHeaps(1, heaps);
    }
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
}

// ---------------------------------------------------------------------------
// 资源生命周期
// ---------------------------------------------------------------------------

void dlssReleaseSlotResources() {
    for (auto& s : gDlssSlots) {
        s.depth.Reset();
        s.mv.Reset();
        s.srOut.Reset();
        s.real.Reset();
        for (auto& g : s.gen) g.Reset();
        s.renderW = s.renderH = s.outW = s.outH = 0;
    }
    for (auto& b : gDlssFgMotionBindings) b = NgxDlssFrameMotion{};
}

static bool createSlotResources(UINT renderW, UINT renderH, UINT outW, UINT outH,
    std::string& err) {
    dlssReleaseSlotResources();
    // DLSS SR / DLSS-G 关闭时只分配捕获用的深度与运动矢量纹理。
    const bool needDlss = gDlssCfg.srEnabled || gDlssCfg.fgEnabled;
    for (int i = 0; i < (int)kCommandRingSize; ++i) {
        DlssSlotResources& s = gDlssSlots[i];
        s.depth.Attach(createTex2D(DXGI_FORMAT_R32_FLOAT, renderW, renderH,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, err));
        if (!s.depth) return false;
        s.mv.Attach(createTex2D(DXGI_FORMAT_R16G16_FLOAT, renderW, renderH,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, err));
        if (!s.mv) return false;
        if (needDlss) {
            s.srOut.Attach(createTex2D(DXGI_FORMAT_R8G8B8A8_UNORM, outW, outH,
                D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, err));
            if (!s.srOut) return false;
            s.real.Attach(createTex2D(DXGI_FORMAT_R8G8B8A8_UNORM, outW, outH,
                D3D12_RESOURCE_FLAG_NONE, err));
            if (!s.real) return false;
            for (int k = 0; k < kMaxDlssFrames; ++k) {
                s.gen[k].Attach(createTex2D(DXGI_FORMAT_R8G8B8A8_UNORM, outW, outH,
                    D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, err));
                if (!s.gen[k]) return false;
            }
        }
        s.renderW = renderW;
        s.renderH = renderH;
        s.outW = outW;
        s.outH = outH;
    }
    dbgLog("DLSS: resources created render=%ux%u out=%ux%u dlss=%d", renderW, renderH,
        outW, outH, (int)needDlss);
    return true;
}

bool dlssEnsureResources(CommandContext* ctx, Dx12Surface* surface, std::string& err) {
    (void)ctx;
    (void)surface;
    if (!gDlssResourcesDirty && gDlssSlots[0].valid()) return true;
    if (gDlssPendingRenderW == 0 || gDlssPendingRenderH == 0 ||
        gDlssPendingOutW == 0 || gDlssPendingOutH == 0) {
        err = "DLSS: resource size unknown";
        return false;
    }
    std::string waitErr;
    if (!deviceWaitIdle(waitErr)) {
        err = "DLSS: deviceWaitIdle before resource recreate failed: " + waitErr;
        return false;
    }
    dlssReleaseFeatures();
    if (!createSlotResources(gDlssPendingRenderW, gDlssPendingRenderH,
            gDlssPendingOutW, gDlssPendingOutH, err)) {
        return false;
    }
    gDlssResourcesDirty = false;
    gDlssSrNeedsReset = true;
    gDlssFgNeedsReset = true;
    gDlssMvReset = true;
    gDlssHasPrev = false;
    return true;
}

}  // namespace dx12mc
