#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

bool beginRenderPass(CommandContext* ctx, Dx12Object* const* colorViews,
    int colorCount, const int* colorMips, const int* colorClearFlags,
    const float* clearColors,
    Dx12Object* depthView, int depthMip, int depthClearFlag, double depthClearValue,
    int x, int y, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "beginRenderPass: no open command list"; return false; }
    if (colorCount < 0) { err = "beginRenderPass: negative color count"; return false; }

    // Wave 11A: If a lazy endRenderPass is pending and the new pass targets the exact
    // same attachments, mips, and render area with no clears, coalesce it in place.
    // Even if viewport/scissor changed (same attachments, no clears), reuse the open pass
    // and only update the changed viewport/scissor instead of flushing COMMON exit barriers.
    if (ctx->inRenderPass) {
        bool coalesced = false;
        bool areaChanged = false;
        if (gPendingLazyEndCount.load(std::memory_order_acquire) > 0) {
            std::lock_guard<std::mutex> lk(gLazyPassMu);
            LazyPassState* stPtr = findLazyPassStateLocked(ctx);
            if (stPtr && stPtr->pendingEnd) {
                LazyPassState& st = *stPtr;
                if (colorCount <= 8 && st.colorCount == colorCount
                    && st.depthView == depthView
                    && st.depthMip == (depthView ? depthMip : 0)
                    && !depthClearFlag) {
                    bool match = true;
                    for (int i = 0; i < colorCount; ++i) {
                        Dx12Object* tv = colorViews[i];
                        int mip = (colorMips && tv) ? colorMips[i] : 0;
                        bool hasClear = colorClearFlags && tv && colorClearFlags[i];
                        if (hasClear || st.colorViews[i] != tv || st.colorMips[i] != mip) {
                            match = false;
                            break;
                        }
                    }
                    if (match) {
                        areaChanged = (st.x != x || st.y != y || st.w != w || st.h != h);
                        if (areaChanged) {
                            st.x = x;
                            st.y = y;
                            st.w = w;
                            st.h = h;
                        }
                        st.pendingEnd = false;
                        gPendingLazyEndCount.fetch_sub(1, std::memory_order_release);
                        coalesced = true;
                    }
                }
            }
        }
        if (coalesced) {
            if (areaChanged) {
                // Coalesced pass shares identical attachments/mips, so keep the
                // full-target mip-slice viewport and only update the scissor rect.
                D3D12_RECT scissor{ x, y, x + w, y + h };
                if (!ctx->scissorCacheValid
                    || ctx->scissorCache.left != scissor.left
                    || ctx->scissorCache.top != scissor.top
                    || ctx->scissorCache.right != scissor.right
                    || ctx->scissorCache.bottom != scissor.bottom) {
                    ctx->commandList->RSSetScissorRects(1, &scissor);
                    ctx->scissorCache = scissor;
                    ctx->scissorCacheValid = true;
                }
            }
            DBG_LOG_DEBUG("beginRenderPass: coalesced lazy pass ctx=%p area=%d,%d %dx%d",
                (void*)ctx, x, y, w, h);
            return true;
        }
        if (!flushPendingEndRenderPass(ctx, err)) return false;
        if (ctx->inRenderPass) { err = "beginRenderPass: render pass already open"; return false; }
    }

    // P11：本 pass 的附件在 endRenderPass 时需显式回切 COMMON（见 endRenderPass），
    // 先清空上次记录（防御：上次 pass 未正常 end）。
    ctx->activeColorTargets.clear();
    ctx->activeColorTargetsTouched.clear();
    ctx->activeDepthTarget = nullptr;

    D3D12_CPU_DESCRIPTOR_HANDLE rtvStack[8];
    std::vector<D3D12_CPU_DESCRIPTOR_HANDLE> rtvHeap;
    D3D12_CPU_DESCRIPTOR_HANDLE* rtvPtr = rtvStack;
    if (colorCount > 8) {
        rtvHeap.resize((size_t)colorCount);
        rtvPtr = rtvHeap.data();
    }
    UINT rtvCount = 0;
    // Wave 2B: batch all color + depth attachment transitions into one ResourceBarrier.
    D3D12_RESOURCE_BARRIER passBarriers[64];
    UINT passBarrierCount = 0;
    for (int i = 0; i < colorCount; ++i) {
        Dx12Object* tex = colorViews[i];
        if (!tex) continue;  // withUnusedColorAttachment 占位
        if (tex->kind != Dx12Object::Kind::Texture || !(tex->usage & 8)) {
            err = "beginRenderPass: invalid color attachment (needs RENDER_ATTACHMENT)"; return false;
        }
        int mip = colorMips ? colorMips[i] : 0;
        D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
        if (!frameRtvFor(ctx, tex, mip, cpu, err)) return false;
        rtvPtr[rtvCount++] = cpu;
        ctx->activeColorTargets.push_back(tex);
        if (getLogLevel() >= 3) {
            DBG_LOG_DEBUG("beginRenderPass color[%d] tex=%p rtv=%p mip=%d dims=%ux%u fmt=%d",
                i, (void*)tex, (void*)cpu.ptr, mip, (UINT)tex->resource->GetDesc().Width,
                (UINT)tex->resource->GetDesc().Height, (int)tex->dxgiFormat);
        }
        appendTransition(ctx, tex->resource.Get(), D3D12_RESOURCE_STATE_COMMON,
            D3D12_RESOURCE_STATE_RENDER_TARGET, passBarriers, passBarrierCount, 64);
    }

    D3D12_CPU_DESCRIPTOR_HANDLE dsv{};
    bool hasDsv = false;
    if (depthView) {
        if (depthView->kind != Dx12Object::Kind::Texture) {
            err = "beginRenderPass: invalid depth attachment"; return false;
        }
        if (!frameDsvFor(ctx, depthView, depthMip, dsv, err)) return false;
        hasDsv = true;
        ctx->activeDepthTarget = depthView;
        appendTransition(ctx, depthView->resource.Get(), D3D12_RESOURCE_STATE_COMMON,
            D3D12_RESOURCE_STATE_DEPTH_WRITE, passBarriers, passBarrierCount, 64);
    }

    if (passBarrierCount > 0) {
        ctx->commandList->ResourceBarrier(passBarrierCount, passBarriers);
    }

    size_t rtvIdx = 0;
    for (int i = 0; i < colorCount; ++i) {
        Dx12Object* tex = colorViews[i];
        if (!tex) continue;
        const D3D12_CPU_DESCRIPTOR_HANDLE cpu = rtvPtr[rtvIdx++];
        if (colorClearFlags && colorClearFlags[i] && clearColors) {
            const float* c = clearColors + i * 4;
            ctx->commandList->ClearRenderTargetView(cpu, c, 0, nullptr);
            DBG_LOG_DEBUG("beginRenderPass clear[%d] = (%.3f, %.3f, %.3f, %.3f)",
                i, (double)c[0], (double)c[1], (double)c[2], (double)c[3]);
        }
    }

    if (hasDsv) {
        if (depthClearFlag) {
            ctx->commandList->ClearDepthStencilView(dsv,
                D3D12_CLEAR_FLAG_DEPTH | D3D12_CLEAR_FLAG_STENCIL,
                (FLOAT)depthClearValue, 0, 0, nullptr);
            DBG_LOG_DEBUG("beginRenderPass depth clear=explicit val=%.3f", (FLOAT)depthClearValue);
        } else {
            DBG_LOG_DEBUG("beginRenderPass depth load (no clear)");
        }
    }

    bool omMatch = ctx->omTargetsCacheValid
        && rtvCount <= 8
        && ctx->omRtvCountCache == rtvCount
        && ctx->omHasDsvCache == hasDsv
        && (!hasDsv || ctx->omDsvCache.ptr == dsv.ptr);
    if (omMatch) {
        for (UINT i = 0; i < rtvCount; ++i) {
            if (ctx->omRtvCache[i].ptr != rtvPtr[i].ptr) {
                omMatch = false;
                break;
            }
        }
    }
    if (!omMatch) {
        ctx->commandList->OMSetRenderTargets(rtvCount,
            rtvCount == 0 ? nullptr : rtvPtr, false, hasDsv ? &dsv : nullptr);
        if (rtvCount <= 8) {
            ctx->omRtvCountCache = rtvCount;
            for (UINT i = 0; i < rtvCount; ++i) ctx->omRtvCache[i] = rtvPtr[i];
            ctx->omHasDsvCache = hasDsv;
            ctx->omDsvCache = hasDsv ? dsv : D3D12_CPU_DESCRIPTOR_HANDLE{};
            ctx->omTargetsCacheValid = true;
        } else {
            ctx->omTargetsCacheValid = false;
        }
    }
    // viewport 始终覆盖整张附件纹理的真实 mip slice；RenderArea 只作为裁剪区域。
    // 之前把 viewport 设为 RenderArea 子矩形，GuiItemAtlas 的槽位 pass 会把按整张
    // 图集投影的物品再压进 32x32 子区域 → 物品图标空白；用 mip0 尺寸则会让 mip1+
    // 渲染到错误子区域导致贴图串图。
    UINT targetW = 0, targetH = 0;
    for (int i = 0; i < colorCount; ++i) {
        if (colorViews[i] && colorViews[i]->resource) {
            auto rd = colorViews[i]->resource->GetDesc();
            int mip = colorMips ? colorMips[i] : 0;
            if (mip < 0) mip = 0;
            targetW = std::max(1u, (UINT)rd.Width >> mip);
            targetH = std::max(1u, (UINT)rd.Height >> mip);
            break;
        }
    }
    if ((targetW == 0 || targetH == 0) && depthView && depthView->resource) {
        auto rd = depthView->resource->GetDesc();
        int mip = depthMip < 0 ? 0 : depthMip;
        targetW = std::max(1u, (UINT)rd.Width >> mip);
        targetH = std::max(1u, (UINT)rd.Height >> mip);
    }
    if (targetW == 0) targetW = (UINT)std::max(1, w);
    if (targetH == 0) targetH = (UINT)std::max(1, h);
    D3D12_VIEWPORT vp{ 0.0f, 0.0f, (FLOAT)targetW, (FLOAT)targetH, 0.0f, 1.0f };
    if (!ctx->viewportCacheValid
        || ctx->viewportCache.TopLeftX != vp.TopLeftX
        || ctx->viewportCache.TopLeftY != vp.TopLeftY
        || ctx->viewportCache.Width != vp.Width
        || ctx->viewportCache.Height != vp.Height
        || ctx->viewportCache.MinDepth != vp.MinDepth
        || ctx->viewportCache.MaxDepth != vp.MaxDepth) {
        ctx->commandList->RSSetViewports(1, &vp);
        ctx->viewportCache = vp;
        ctx->viewportCacheValid = true;
    }
    D3D12_RECT scissor{ x, y, x + w, y + h };
    if (!ctx->scissorCacheValid
        || ctx->scissorCache.left != scissor.left
        || ctx->scissorCache.top != scissor.top
        || ctx->scissorCache.right != scissor.right
        || ctx->scissorCache.bottom != scissor.bottom) {
        ctx->commandList->RSSetScissorRects(1, &scissor);
        ctx->scissorCache = scissor;
        ctx->scissorCacheValid = true;
    }
    ctx->inRenderPass = 1;
    traceCmd(ctx, "beginPass", (uint64_t)(colorCount > 0 ? colorViews[0] : nullptr), (uint32_t)((colorCount << 8) | (hasDsv ? 1 : 0)), (uint32_t)((w << 16) | (h & 0xFFFF)));
    // Wave 11A: record attachment/area metadata for lazy endRenderPass coalescing.
    {
        std::lock_guard<std::mutex> lk(gLazyPassMu);
        if (colorCount <= 8) {
            LazyPassState& st = getOrCreateLazyPassStateLocked(ctx);
            if (st.pendingEnd) {
                st.pendingEnd = false;
                gPendingLazyEndCount.fetch_sub(1, std::memory_order_release);
            }
            st.colorCount = colorCount;
            for (int i = 0; i < colorCount; ++i) {
                st.colorViews[i] = colorViews[i];
                st.colorMips[i] = (colorMips && colorViews[i]) ? colorMips[i] : 0;
            }
            for (int i = colorCount; i < 8; ++i) {
                st.colorViews[i] = nullptr;
                st.colorMips[i] = 0;
            }
            st.depthView = depthView;
            st.depthMip = depthView ? depthMip : 0;
            st.x = x;
            st.y = y;
            st.w = w;
            st.h = h;
        } else {
            eraseLazyPassStateLocked(ctx);
        }
    }
    // P6 诊断：确认渲染 pass 绑定的附件（blit 源纹理应出现在 color[0]）。
    // P27：降级为 DBG_LOG_DEBUG（数千次 pass 调用 × 高频写文件拖死主线程）。
    if (getLogLevel() >= 3) {
        DBG_LOG_DEBUG("beginRenderPass: ctx=%p colorCount=%d area=%d,%d %dx%d depth=%s",
            (void*)ctx, colorCount, x, y, w, h, depthView ? "yes" : "no");
        for (int i = 0; i < colorCount; ++i) {
            if (colorViews[i]) {
                auto* tex = colorViews[i];
                auto desc = tex->resource->GetDesc();
                const float* cc = clearColors ? (clearColors + i * 4) : nullptr;
                DBG_LOG_DEBUG("beginRenderPass color[%d] tex=%p dims=%ux%u fmt=%d clear=(%.3f,%.3f,%.3f,%.3f)",
                    i, (void*)tex, (UINT)desc.Width, (UINT)desc.Height,
                    (int)tex->dxgiFormat,
                    cc ? (double)cc[0] : 0.0, cc ? (double)cc[1] : 0.0,
                    cc ? (double)cc[2] : 0.0, cc ? (double)cc[3] : 0.0);
                // BUG-01 fix：diag loop 只打印日志，不再重复 push_back（主循环 L1701 已添加）。
            }
        }
    }
    return true;
}

}  // namespace dx12mc
