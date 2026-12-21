#include "dx12_device_internal.h"

namespace dx12mc::dev {

D3D12_RENDER_TARGET_VIEW_DESC makeRtvDesc(Dx12Object* tex, int mip) {
    D3D12_RENDER_TARGET_VIEW_DESC d{};
    d.Format = tex->dxgiFormat;
    auto rd = tex->resource->GetDesc();
    int mips = (int)rd.MipLevels;
    UINT mipU = (UINT)std::max(0, std::min(mip, mips - 1));
    if (rd.Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE2D && rd.DepthOrArraySize > 1) {
        d.ViewDimension = D3D12_RTV_DIMENSION_TEXTURE2DARRAY;
        d.Texture2DArray.MipSlice = mipU;
        d.Texture2DArray.FirstArraySlice = 0;
        d.Texture2DArray.ArraySize = rd.DepthOrArraySize;
        d.Texture2DArray.PlaneSlice = 0;
    } else {
        d.ViewDimension = D3D12_RTV_DIMENSION_TEXTURE2D;
        d.Texture2D.MipSlice = mipU;
        d.Texture2D.PlaneSlice = 0;
    }
    return d;
}

// 构建绑定到指定 mip slice 的 DSV 描述符（用途同 makeRtvDesc）。
D3D12_DEPTH_STENCIL_VIEW_DESC makeDsvDesc(Dx12Object* tex, int mip) {
    D3D12_DEPTH_STENCIL_VIEW_DESC d{};
    d.Format = tex->dxgiFormat;
    auto rd = tex->resource->GetDesc();
    int mips = (int)rd.MipLevels;
    UINT mipU = (UINT)std::max(0, std::min(mip, mips - 1));
    if (rd.Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE2D && rd.DepthOrArraySize > 1) {
        d.ViewDimension = D3D12_DSV_DIMENSION_TEXTURE2DARRAY;
        d.Texture2DArray.MipSlice = mipU;
        d.Texture2DArray.FirstArraySlice = 0;
        d.Texture2DArray.ArraySize = rd.DepthOrArraySize;
    } else {
        d.ViewDimension = D3D12_DSV_DIMENSION_TEXTURE2D;
        d.Texture2D.MipSlice = mipU;
    }
    return d;
}

// P64：取（或创建）(资源, mip) 对应的帧级瞬态 RTV。同一命令列表内复用同一 CPU 句柄，
// 免去重复的 CreateRenderTargetView 驱动调用。句柄有效性由 beginCommandList 中
// gNextFrameRtv 清零 + rtvCache.clear() 同步保证（两者必须同点发生）。
bool frameRtvFor(CommandContext* ctx, Dx12Object* tex, int mip,
    D3D12_CPU_DESCRIPTOR_HANDLE& out, std::string& err) {
    RtvDsvKey key{ tex->resource.Get(), (UINT)mip };
    auto it = ctx->rtvCache.find(key);
    if (it != ctx->rtvCache.end()) { out = it->second; return true; }
    if (gNextFrameRtv >= kFrameRtvHeapSize) {
        err = "frameRtvFor: frame rtv heap exhausted";
        return false;
    }
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.frameRtvHeap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)gNextFrameRtv * gCtx.rtvInc;
    ++gNextFrameRtv;
    D3D12_RENDER_TARGET_VIEW_DESC desc = makeRtvDesc(tex, mip);
    gCtx.device->CreateRenderTargetView(tex->resource.Get(), &desc, cpu);
    ctx->rtvCache.emplace(key, cpu);
    out = cpu;
    return true;
}

// P64：DSV 版（语义同上，句柄来自 dsvHeap）。
bool frameDsvFor(CommandContext* ctx, Dx12Object* tex, int mip,
    D3D12_CPU_DESCRIPTOR_HANDLE& out, std::string& err) {
    RtvDsvKey key{ tex->resource.Get(), (UINT)mip };
    auto it = ctx->dsvCache.find(key);
    if (it != ctx->dsvCache.end()) { out = it->second; return true; }
    if (gNextDsv >= kDsvHeapSize) {
        err = "frameDsvFor: dsv heap exhausted";
        return false;
    }
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.dsvHeap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)gNextDsv * gCtx.dsvInc;
    ++gNextDsv;
    D3D12_DEPTH_STENCIL_VIEW_DESC desc = makeDsvDesc(tex, mip);
    gCtx.device->CreateDepthStencilView(tex->resource.Get(), &desc, cpu);
    ctx->dsvCache.emplace(key, cpu);
    out = cpu;
    return true;
}

}  // namespace dx12mc::dev

namespace dx12mc {

using namespace dev;

bool clearColorTexture(CommandContext* ctx, Dx12Object* tex,
    float r, float g, float b, float a, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearColorTexture: no open command list"; return false; }
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    if (!tex || tex->kind != Dx12Object::Kind::Texture) {
        err = "clearColorTexture: invalid texture"; return false;
    }
    if (!(tex->usage & 8)) {  // RENDER_ATTACHMENT
        err = "clearColorTexture: texture lacks RENDER_ATTACHMENT"; return false;
    }
    // P24：帧级瞬态 RTV（frameRtvHeap），每帧从 0 复用，不与 backbuffer RTV 冲突。
    // P64：同一命令列表内 (资源, mip=0) 的 RTV 走缓存，只创建一次。
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
    if (!frameRtvFor(ctx, tex, 0, cpu, err)) return false;
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_RENDER_TARGET);
    const float color[4] = { r, g, b, a };
    ctx->commandList->ClearRenderTargetView(cpu, color, 0, nullptr);
    // P64：不再回切 COMMON。若随后 beginRenderPass 以同一纹理为附件，可省去
    // COMMON→RENDER_TARGET 的重复 barrier；否则由 endCommandList 的收尾循环统一
    // 回切（该循环已覆盖 RENDER_TARGET/DEPTH_WRITE 等非提升状态）。
    return true;
}

bool clearDepthTexture(CommandContext* ctx, Dx12Object* tex, double depth,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearDepthTexture: no open command list"; return false; }
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    if (!tex || tex->kind != Dx12Object::Kind::Texture) {
        err = "clearDepthTexture: invalid texture"; return false;
    }
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
    if (!frameDsvFor(ctx, tex, 0, cpu, err)) return false;
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_DEPTH_WRITE);
    ctx->commandList->ClearDepthStencilView(cpu,
        D3D12_CLEAR_FLAG_DEPTH | D3D12_CLEAR_FLAG_STENCIL, (FLOAT)depth, 0, 0, nullptr);
    // P64：不再回切 COMMON（同 clearColorTexture：后续 beginRenderPass 复用 DEPTH_WRITE，
    // 彻底未用的由 endCommandList 收尾回切）。
    return true;
}

bool clearColorTextureRegion(CommandContext* ctx, Dx12Object* tex,
    float r, float g, float b, float a, int x, int y, int w, int h,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearColorTextureRegion: no open command list"; return false; }
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    if (!tex || tex->kind != Dx12Object::Kind::Texture) {
        err = "clearColorTextureRegion: invalid texture"; return false;
    }
    if (!(tex->usage & 8)) {  // RENDER_ATTACHMENT
        err = "clearColorTextureRegion: texture lacks RENDER_ATTACHMENT"; return false;
    }
    if (w <= 0 || h <= 0) return true;  // 空区域：无事可做
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
    if (!frameRtvFor(ctx, tex, 0, cpu, err)) return false;
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_RENDER_TARGET);
    const float color[4] = { r, g, b, a };
    D3D12_RECT rc{ x, y, x + w, y + h };
    ctx->commandList->ClearRenderTargetView(cpu, color, 1, &rc);
    // P64：不回切 COMMON（与 clearColorTexture 一致，交由 endCommandList 收尾）。
    return true;
}

bool clearDepthTextureRegion(CommandContext* ctx, Dx12Object* tex, double depth,
    int x, int y, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearDepthTextureRegion: no open command list"; return false; }
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    if (!tex || tex->kind != Dx12Object::Kind::Texture) {
        err = "clearDepthTextureRegion: invalid texture"; return false;
    }
    if (w <= 0 || h <= 0) return true;  // 空区域：无事可做
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
    if (!frameDsvFor(ctx, tex, 0, cpu, err)) return false;
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_DEPTH_WRITE);
    D3D12_RECT rc{ x, y, x + w, y + h };
    ctx->commandList->ClearDepthStencilView(cpu,
        D3D12_CLEAR_FLAG_DEPTH | D3D12_CLEAR_FLAG_STENCIL, (FLOAT)depth, 0, 1, &rc);
    // P64：不回切 COMMON（与 clearDepthTexture 一致，交由 endCommandList 收尾）。
    return true;
}

}  // namespace dx12mc
