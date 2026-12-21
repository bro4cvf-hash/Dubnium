#include "dx12_device_internal.h"

namespace {
static int gFrameGenMode = 0;
static float gFrameGenWeight = 0.5f;
static int gFrameGenFrames = 1;
}  // namespace

namespace dx12mc::dev {

// 捕获本真实帧到 hist[write]。**必须在 present 之前调用**：Present 之后
// backbuffer 归 DXGI 所有，再读属于未定义行为。
// canInterp 输出「上一帧的历史是否仍然有效」——若帧生成刚被关闭过若干帧，
// 历史帧会过期，此时不插值（否则会出现跨越大段时间的诡异混合）。
bool fgCapture(Dx12Surface* s, bool& canInterp, std::string& err, int imageIndex) {
    canInterp = false;
    CommandContext* ctx = gFrameGen.ctx;
    if (!ctx || !gFrameGen.ready) { err = "frameGen: not ready"; return false; }
    const int imgIdx = (imageIndex >= 0) ? imageIndex : (s ? s->currentImageIndex : -1);
    if (!s || imgIdx < 0 ||
        imgIdx >= (int)s->backBuffers.size()) {
        err = "frameGen: no acquired back buffer";
        return false;
    }
    ID3D12Resource* bb = s->backBuffers[(size_t)imgIdx].Get();
    ID3D12Resource* dst = gFrameGen.histTex[gFrameGen.writeIndex].Get();
    if (!bb || !dst) { err = "frameGen: null resource"; return false; }

    canInterp = gFrameGen.haveHistory &&
        (gFrameGen.realFrameCounter - gFrameGen.histFrameCounter == 1);

    if (!beginCommandList(ctx, err)) return false;
    ID3D12GraphicsCommandList* cmd = ctx->commandList;
    // PRESENT 与 COMMON 同为 0，backbuffer 的锚点统一用 COMMON。
    transitionTo(ctx, bb, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionTo(ctx, dst, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_DEST);
    cmd->CopyResource(dst, bb);
    transitionTo(ctx, dst, D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_COMMON);
    transitionTo(ctx, bb, D3D12_RESOURCE_STATE_COPY_SOURCE, D3D12_RESOURCE_STATE_COMMON);
    if (submitCommandList(ctx, err) == 0) return false;

    gFrameGen.haveHistory = true;
    gFrameGen.histFrameCounter = gFrameGen.realFrameCounter;
    // 记录本帧落在哪个槽位，并翻转下一帧的写入槽位（无论插值帧是否绘制成功，
    // 历史槽位必须轮转，否则下一帧会把刚捕获的帧覆盖掉）。
    gFrameGen.filledIndex = gFrameGen.writeIndex;
    gFrameGen.writeIndex ^= 1;
    return true;
}

bool fgUpdateMotionSrv(int slot, ID3D12Resource* mv, std::string& err) {
    if (!gFrameGen.ready || slot < 0 || slot >= (int)kCommandRingSize) return false;
    ID3D12Resource* res = (mv && mv != gFrameGen.dummyMv.Get())
        ? mv : gFrameGen.dummyMv.Get();
    if (!res) { err = "frameGen: no motion resource"; return false; }
    if (gFrameGen.boundMvRes[slot] == res) return true;
    D3D12_SHADER_RESOURCE_VIEW_DESC sd{};
    sd.Format = DXGI_FORMAT_R16G16_FLOAT;
    sd.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    sd.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    sd.Texture2D.MipLevels = 1;
    gCtx.device->CreateShaderResourceView(res, &sd, gFrameGen.srvCpu[2 + slot]);
    gFrameGen.boundMvRes[slot] = res;
    return true;
}

// 用新 acquire 的 backbuffer 绘制 prev/cur 之间 phase=logicalT(0..1) 的帧。
// motion 非空时使用该槽位捕获的当前帧深度/MV 做运动补偿重投影；否则回退到
// 静态/屏幕空间混合。调用方负责在返回成功后 present 并处理 present fence。
bool fgDraw(Dx12Surface* s, float logicalT, const NgxDlssFrameMotion* motion,
    int motionSlot, int& presentedIdx, std::string& err) {
    presentedIdx = -1;
    CommandContext* ctx = gFrameGen.ctx;
    if (!ctx || !gFrameGen.ready) { err = "frameGen: not ready"; return false; }

    // 复用 blit 管线的顶点/索引缓冲（全屏四边形）。
    initBlitPipeline(err);
    const BlitPipeline* bp = getBlitPipeline();
    if (!bp) { err = "frameGen: blit pipeline not ready"; return false; }

    if (!acquireSurfaceForFrameGen(s, err)) return false;
    const int idx = s->currentImageIndex;
    if (idx < 0 || idx >= (int)s->rtvHandles.size()) {
        err = "frameGen: bad back buffer index";
        return false;
    }
    ID3D12Resource* dst = s->backBuffers[(size_t)idx].Get();
    ID3D12Resource* prev = gFrameGen.histTex[gFrameGen.filledIndex ^ 1].Get();
    ID3D12Resource* cur = gFrameGen.histTex[gFrameGen.filledIndex].Get();
    const UINT w = s->width;
    const UINT h = s->height;

    const bool hasMotion = motion && motion->valid && motion->mv
        && motion->renderW > 0 && motion->renderH > 0
        && motionSlot >= 0 && motionSlot < (int)kCommandRingSize;
    if (hasMotion && !fgUpdateMotionSrv(motionSlot, motion->mv, err)) return false;
    ID3D12Resource* mvRes = hasMotion ? motion->mv : nullptr;

    if (!beginCommandList(ctx, err)) return false;
    ID3D12GraphicsCommandList* cmd = ctx->commandList;

    transitionTo(ctx, dst, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_RENDER_TARGET);
    transitionTo(ctx, prev, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, cur, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    if (mvRes) {
        transitionTo(ctx, mvRes, D3D12_RESOURCE_STATE_COMMON,
            D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    }

    // 帧生成使用独立描述符堆，块结束前不切回 drawHeap。
    ID3D12DescriptorHeap* heaps[] = { gFrameGen.srvHeap.Get() };
    cmd->SetDescriptorHeaps(1, heaps);
    cmd->SetGraphicsRootSignature(gFrameGen.rootSig.Get());
    cmd->SetPipelineState(gFrameGen.pso.Get());
    cmd->SetGraphicsRootDescriptorTable(0, gFrameGen.srvGpu[0]);
    cmd->SetGraphicsRootDescriptorTable(1,
        gFrameGen.srvGpu[2 + (hasMotion ? motionSlot : 0)]);
    // cbuffer: weight, hist0IsPrev, hasMotion, pad, outSize, mvSize
    const float t = std::max(0.0f, std::min(1.0f, logicalT));
    const float params[8] = {
        t,
        (gFrameGen.filledIndex == 1) ? 1.0f : 0.0f,
        hasMotion ? 1.0f : 0.0f,
        0.0f,
        (float)w, (float)h,
        hasMotion ? (float)motion->renderW : 1.0f,
        hasMotion ? (float)motion->renderH : 1.0f
    };
    cmd->SetGraphicsRoot32BitConstants(2, 8, params, 0);

    D3D12_CPU_DESCRIPTOR_HANDLE rtv = s->rtvHandles[(size_t)idx];
    cmd->OMSetRenderTargets(1, &rtv, FALSE, nullptr);
    D3D12_VIEWPORT vp{ 0.0f, 0.0f, (FLOAT)w, (FLOAT)h, 0.0f, 1.0f };
    D3D12_RECT rect{ 0, 0, (LONG)w, (LONG)h };
    cmd->RSSetViewports(1, &vp);
    cmd->RSSetScissorRects(1, &rect);
    cmd->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    cmd->IASetVertexBuffers(0, 1, &bp->vbView);
    cmd->IASetIndexBuffer(&bp->ibView);
    cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);

    transitionTo(ctx, dst, D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_COMMON);
    if (mvRes) {
        transitionTo(ctx, mvRes, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
            D3D12_RESOURCE_STATE_COMMON);
    }

    if (submitCommandList(ctx, err) == 0) return false;
    presentedIdx = idx;
    return true;
}

void destroyFrameGenResources() {
    fgReleaseHistory();
    if (gFrameGen.ctx) {
        destroyCommandEncoder(gFrameGen.ctx);
        gFrameGen.ctx = nullptr;
    }
    gFrameGen.rootSig.Reset();
    gFrameGen.pso.Reset();
    gFrameGen.realFrameCounter = 0;
    gFrameGen.histFrameCounter = 0;
    gFrameGenMode = 0;
}

}  // namespace dx12mc::dev

namespace dx12mc {

void setFrameGenParams(int mode, float weight, int frames) {
    gFrameGenMode = mode == 1 ? 1 : 0;
    gFrameGenWeight = weight < 0.0f ? 0.0f : (weight > 1.0f ? 1.0f : weight);
    gFrameGenFrames = std::max(1, std::min(5, frames));
}

void getFrameGenParams(int& mode, float& weight, int& frames) {
    mode = gFrameGenMode;
    weight = gFrameGenWeight;
    frames = gFrameGenFrames;
}

// Present 节拍：把一帧生成的 N 张图按真实帧周期均匀铺开。实测周期用 EMA
// 平滑；周期异常（加载/暂停/切场景）时忽略并重置。只影响呈现时刻，不改
// F3/Sodium 的生成帧计数。
namespace {
std::chrono::steady_clock::time_point gPaceLastStart{};
bool gPaceHaveLast = false;
uint64_t gPaceEmaNs = 0;
uint64_t gPaceStartNs = 0;
uint64_t gPaceSlotNs = 0;

inline uint64_t steadyNowNs() {
    return (uint64_t)std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}
}  // namespace

void beginFrameGenPacing(int totalPresents) {
    uint64_t now = steadyNowNs();
    if (gPaceHaveLast) {
        uint64_t dt = now - gPaceStartNs;
        // 只接受正常游戏帧间隔；周期上限压在 40ms（6x 时最长铺开 33ms），
        // 远低于主线程 100ms waitForPendingPresents 超时阈值。
        if (dt > 500'000ULL && dt < 50'000'000ULL) {
            gPaceEmaNs = gPaceEmaNs == 0
                ? dt
                : (gPaceEmaNs * 7ULL + dt * 3ULL) / 10ULL;
            if (gPaceEmaNs > 40'000'000ULL) gPaceEmaNs = 40'000'000ULL;
        } else if (dt >= 50'000'000ULL) {
            gPaceEmaNs = 0;
        }
    }
    gPaceLastStart = std::chrono::steady_clock::now();
    gPaceHaveLast = true;
    gPaceStartNs = now;
    int slots = std::max(1, totalPresents);
    gPaceSlotNs = gPaceEmaNs > 0 ? gPaceEmaNs / (uint64_t)slots : 0;
}

void paceFrameGenPresent(int index) {
    if (index <= 0 || gPaceSlotNs == 0) return;
    uint64_t target = gPaceStartNs + (uint64_t)index * gPaceSlotNs;
    for (;;) {
        if (!gRenderRunning) return;
        uint64_t now = steadyNowNs();
        if (now >= target) return;
        uint64_t rem = target - now;
        if (rem > 2'000'000ULL) {
            std::this_thread::sleep_for(std::chrono::microseconds((rem - 1'000'000ULL) / 1000ULL));
        } else if (rem > 120'000ULL) {
            std::this_thread::yield();
        }
        // 最后 ~120us 自旋，保持亚毫秒级均匀间隔。
    }
}

}  // namespace dx12mc
