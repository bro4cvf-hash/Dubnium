// DLSS-G 生成帧复制与节奏呈现队列。

#include "ngx_dlss_render_internal.h"

namespace dx12mc {

// 把 src 复制到当前已 acquire 的 backbuffer（acquire=false）或新 acquire 的
// backbuffer（acquire=true）。不执行 Present。
static bool copyToBackbuffer(Dx12Surface* s, ID3D12Resource* src, bool acquire,
    int& copiedIdx, std::string& err) {
    copiedIdx = -1;
    if (!gDlssPresentCtx) {
        // DLSS-G 每个真实帧提交 生成帧 copy + 真实帧 copy（最多可达 2x6 次），
        // 用大 ring 避免 copy 命令列表被自身 in-flight fence 阻塞。
        gDlssPresentCtx = createCommandEncoderWithRing(kMaxCommandRing, err);
        if (!gDlssPresentCtx) return false;
    }
    if (acquire) {
        if (!acquireSurfaceForFrameGen(s, err)) return false;
    } else if (s->currentImageIndex < 0) {
        err = "DLSS-G present: no acquired back buffer";
        return false;
    }
    const int idx = s->currentImageIndex;
    if (idx < 0 || idx >= (int)s->backBuffers.size()) {
        err = "DLSS-G present: bad back buffer index";
        return false;
    }
    ID3D12Resource* dst = s->backBuffers[(size_t)idx].Get();

    if (!beginCommandList(gDlssPresentCtx, err)) return false;
    transitionTo(gDlssPresentCtx, dst, D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_COPY_DEST);
    transitionTo(gDlssPresentCtx, src, D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_COPY_SOURCE);
    gDlssPresentCtx->commandList->CopyResource(dst, src);
    transitionTo(gDlssPresentCtx, src, D3D12_RESOURCE_STATE_COPY_SOURCE,
        D3D12_RESOURCE_STATE_COMMON);
    transitionTo(gDlssPresentCtx, dst, D3D12_RESOURCE_STATE_COPY_DEST,
        D3D12_RESOURCE_STATE_COMMON);
    if (submitCommandList(gDlssPresentCtx, err) == 0) return false;

    copiedIdx = idx;
    return true;
}

bool dlssPresentGeneratedFramesImpl(Dx12Surface* s, CommandContext* mainCtx,
    std::vector<int>& presentedIndices, std::string& err) {
    presentedIndices.clear();
    if (!s || !mainCtx) return false;

    if (!gDlssPendingNonEmpty.load(std::memory_order_relaxed)) return false;

    DlssPendingFrame pending;
    bool found = false;
    {
        std::lock_guard<std::mutex> lk(gDlssPendingMtx);
        for (auto it = gDlssPending.begin(); it != gDlssPending.end();) {
            if (it->key == mainCtx->fenceValue && it->surface == s) {
                pending = *it;
                it = gDlssPending.erase(it);
                found = true;
                break;
            }
            if (it->key < mainCtx->fenceValue) {
                // 过期条目（对应帧已提交但未消费）：丢弃。
                it = gDlssPending.erase(it);
            } else {
                ++it;
            }
        }
        gDlssPendingNonEmpty.store(!gDlssPending.empty(), std::memory_order_release);
    }
    if (!found) return false;
    if (pending.count <= 0 || pending.count > kMaxDlssFrames
        || pending.slot < 0 || pending.slot >= (int)kCommandRingSize) return false;

    DlssSlotResources& sr = gDlssSlots[pending.slot];
    if (!sr.dlssValid()) return false;

    // 第一张生成帧写入「本帧已经 acquire 的真实 backbuffer」。真实内容此前已在
    // blitSurface 中复制到 sr.real，因此直接覆盖是安全的。后续每一张都需要
    // acquire 下一个 backbuffer（Present 会同步轮转 DXGI 索引）。
    bool presentedAny = false;
    beginFrameGenPacing(pending.count + 1);
    for (int i = 0; i < pending.count; ++i) {
        paceFrameGenPresent(i);
        int idx = -1;
        std::string e;
        if (!copyToBackbuffer(s, sr.gen[i].Get(), (i > 0) || (s->currentImageIndex < 0), idx, e)) {
            if (!e.empty()) err = e;
            return presentedAny;  // 已 present 过则调用方不要再 present
        }
        presentSurfaceInterpolated(s);
        presentedIndices.push_back(idx);
        presentedAny = true;
    }

    // 最后呈现保留的真实帧（生成帧在前，真实帧在最后，符合 DLSS-G 指南）。
    paceFrameGenPresent(pending.count);
    int idx = -1;
    std::string e;
    if (!copyToBackbuffer(s, sr.real.Get(), true, idx, e)) {
        if (!e.empty()) err = e;
        return presentedAny;
    }
    presentSurface(s, idx);
    presentedIndices.push_back(idx);
    return true;
}

}  // namespace dx12mc
