#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

bool copyTextureToBuffer(CommandContext* ctx, Dx12Object* srcTex, int mip, int layer,
    int srcX, int srcY, int w, int h, Dx12Object* dstBuf, long long dstOffset,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "copyTextureToBuffer: no open command list"; return false; }
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    if (!srcTex || srcTex->kind != Dx12Object::Kind::Texture ||
        !dstBuf || dstBuf->kind != Dx12Object::Kind::Buffer) {
        err = "copyTextureToBuffer: invalid handle"; return false;
    }
    if (w <= 0 || h <= 0) { err = "copyTextureToBuffer: non-positive size"; return false; }
    UINT block = blockSizeFor(srcTex->dxgiFormat);
    UINT rowBytes = (UINT)w * block;

    transitionTextureTo(ctx, srcTex, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionBufferTo(ctx, dstBuf, D3D12_RESOURCE_STATE_COPY_DEST);

    UINT subresource = (UINT)(mip + layer * srcTex->resource->GetDesc().MipLevels);
    // 客户端（Minecraft）按紧凑行距访问读回数据，且读回 buffer 只分配了
    // 紧凑大小（rowBytes*h）。D3D12 要求 footprint RowPitch 为 256 的倍数，
    // 因此行距未对齐时逐行紧凑拷贝（每行 Height=1）。
    constexpr UINT kPitchAlign = D3D12_TEXTURE_DATA_PITCH_ALIGNMENT;
    constexpr UINT kPlaceAlign = D3D12_TEXTURE_DATA_PLACEMENT_ALIGNMENT;
    const UINT64 copyBytes = (UINT64)rowBytes * (UINT64)h;
    if (dstOffset < 0 || (UINT64)dstOffset > (UINT64)dstBuf->size ||
        copyBytes > (UINT64)dstBuf->size - (UINT64)dstOffset) {
        err = "copyTextureToBuffer: destination buffer too small";
        return false;
    }
    // D3D12 requires BOTH PlacedFootprint.Offset % 512 == 0 AND RowPitch % 256 == 0
    // even when Height == 1. AMD's D3D12 driver rejects violations on Close() with E_INVALIDARG.
    const bool aligned = (rowBytes % kPitchAlign) == 0 && ((UINT64)dstOffset % kPlaceAlign) == 0;

    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = srcTex->resource.Get();
    src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    src.SubresourceIndex = subresource;
    D3D12_BOX srcBox{ (UINT)srcX, (UINT)srcY, 0, (UINT)(srcX + w), (UINT)(srcY + h), 1 };
    if (aligned) {
        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = dstBuf->resource.Get();
        dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        dst.PlacedFootprint.Offset = (UINT64)dstOffset;
        dst.PlacedFootprint.Footprint.Format = srcTex->dxgiFormat;
        dst.PlacedFootprint.Footprint.Width = (UINT)w;
        dst.PlacedFootprint.Footprint.Height = (UINT)h;
        dst.PlacedFootprint.Footprint.Depth = 1;
        dst.PlacedFootprint.Footprint.RowPitch = rowBytes;
        ctx->commandList->CopyTextureRegion(&dst, 0, 0, 0, &src, &srcBox);
        traceCmd(ctx, "copyT2B_a", (uint64_t)srcTex, (uint32_t)w, (uint32_t)h);
    } else {
        // GPU-side repack via a 512B/256B-aligned DEFAULT scratch buffer so every
        // CopyTextureRegion is spec-compliant while dstBuf stays tightly packed.
        const UINT alignedPitch = (rowBytes + kPitchAlign - 1u) & ~(kPitchAlign - 1u);
        const UINT64 bytesNeeded = (UINT64)alignedPitch * (UINT64)h;
        const UINT slot = ctx->currentListSlot;
        ID3D12Resource* scratchRes = nullptr;
        UINT64 scratchOff = 0;
        ComPtr<ID3D12Resource> oneShot;
        if (slot < kCommandRingSize) {
            const UINT64 alignedCursor = (ctx->scratchReadbackCursor[slot] + (kPlaceAlign - 1u))
                & ~(UINT64)(kPlaceAlign - 1u);
            if (!ctx->scratchReadbackSlab[slot] ||
                alignedCursor + bytesNeeded > ctx->scratchReadbackSize[slot]) {
                if (ctx->scratchReadbackSlab[slot]) {
                    ctx->scratchUploadRetired[slot].push_back(std::move(ctx->scratchReadbackSlab[slot]));
                }
                const UINT64 newCap = std::max<UINT64>(1024ull * 1024ull,
                    std::max<UINT64>(ctx->scratchReadbackSize[slot] * 2ull, bytesNeeded));
                D3D12_HEAP_PROPERTIES hp{};
                hp.Type = D3D12_HEAP_TYPE_DEFAULT;
                D3D12_RESOURCE_DESC rd{};
                rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
                rd.Width = newCap;
                rd.Height = 1;
                rd.DepthOrArraySize = 1;
                rd.MipLevels = 1;
                rd.SampleDesc.Count = 1;
                rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
                HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
                    &rd, D3D12_RESOURCE_STATE_COMMON, nullptr,
                    IID_PPV_ARGS(&ctx->scratchReadbackSlab[slot]));
                if (FAILED(hr)) {
                    err = "copyTextureToBuffer: scratchReadbackSlab alloc failed " + hrText(hr);
                    return false;
                }
                ctx->scratchReadbackSize[slot] = newCap;
                ctx->scratchReadbackCursor[slot] = 0;
            }
            scratchOff = (ctx->scratchReadbackCursor[slot] + (kPlaceAlign - 1u))
                & ~(UINT64)(kPlaceAlign - 1u);
            ctx->scratchReadbackCursor[slot] = scratchOff + bytesNeeded;
            scratchRes = ctx->scratchReadbackSlab[slot].Get();
        } else {
            D3D12_HEAP_PROPERTIES hp{};
            hp.Type = D3D12_HEAP_TYPE_DEFAULT;
            D3D12_RESOURCE_DESC rd{};
            rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
            rd.Width = bytesNeeded;
            rd.Height = 1;
            rd.DepthOrArraySize = 1;
            rd.MipLevels = 1;
            rd.SampleDesc.Count = 1;
            rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
            HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
                &rd, D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&oneShot));
            if (FAILED(hr)) {
                err = "copyTextureToBuffer: one-shot scratch alloc failed " + hrText(hr);
                return false;
            }
            scratchRes = oneShot.Get();
        }
        D3D12_RESOURCE_BARRIER b{};
        b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        b.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
        b.Transition.pResource = scratchRes;
        b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        b.Transition.StateBefore = D3D12_RESOURCE_STATE_COMMON;
        b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_DEST;
        ctx->commandList->ResourceBarrier(1, &b);

        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = scratchRes;
        dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        dst.PlacedFootprint.Offset = scratchOff;
        dst.PlacedFootprint.Footprint.Format = srcTex->dxgiFormat;
        dst.PlacedFootprint.Footprint.Width = (UINT)w;
        dst.PlacedFootprint.Footprint.Height = (UINT)h;
        dst.PlacedFootprint.Footprint.Depth = 1;
        dst.PlacedFootprint.Footprint.RowPitch = alignedPitch;
        ctx->commandList->CopyTextureRegion(&dst, 0, 0, 0, &src, &srcBox);

        b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_DEST;
        b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_SOURCE;
        ctx->commandList->ResourceBarrier(1, &b);
        for (int row = 0; row < h; ++row) {
            ctx->commandList->CopyBufferRegion(
                dstBuf->resource.Get(), (UINT64)dstOffset + (UINT64)row * rowBytes,
                scratchRes, scratchOff + (UINT64)row * alignedPitch, rowBytes);
        }
        b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_SOURCE;
        b.Transition.StateAfter = D3D12_RESOURCE_STATE_COMMON;
        ctx->commandList->ResourceBarrier(1, &b);
        if (oneShot) {
            std::vector<ComPtr<ID3D12Resource>> retired;
            retired.push_back(std::move(oneShot));
            enqueueDestroyResources(retired);
        }
        traceCmd(ctx, "copyT2B_s", (uint64_t)srcTex, (uint32_t)w, (uint32_t)h);
    }
    // Leave srcTex in COPY_SOURCE; endCommandList transitions all tracked resources back to COMMON.
    return true;
}

bool copyTextureToTexture(CommandContext* ctx, Dx12Object* srcTex, Dx12Object* dstTex,
    int mip, int layer, int srcX, int srcY, int dstX, int dstY, int w, int h,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "copyTextureToTexture: no open command list"; return false; }
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    if (!srcTex || srcTex->kind != Dx12Object::Kind::Texture ||
        !dstTex || dstTex->kind != Dx12Object::Kind::Texture) {
        err = "copyTextureToTexture: invalid handle"; return false;
    }
    if (w <= 0 || h <= 0) { err = "copyTextureToTexture: non-positive size"; return false; }
    if (srcTex->dxgiFormat != dstTex->dxgiFormat) {
        err = "copyTextureToTexture: format mismatch"; return false;
    }
    transitionTextureTo(ctx, srcTex, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionTextureTo(ctx, dstTex, D3D12_RESOURCE_STATE_COPY_DEST);

    UINT srcSub = (UINT)(mip + layer * srcTex->resource->GetDesc().MipLevels);
    UINT dstSub = (UINT)(mip + layer * dstTex->resource->GetDesc().MipLevels);
    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = srcTex->resource.Get();
    src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    src.SubresourceIndex = srcSub;
    D3D12_TEXTURE_COPY_LOCATION dst{};
    dst.pResource = dstTex->resource.Get();
    dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    dst.SubresourceIndex = dstSub;
    D3D12_BOX srcBox{ (UINT)srcX, (UINT)srcY, 0, (UINT)(srcX + w), (UINT)(srcY + h), 1 };
    ctx->commandList->CopyTextureRegion(&dst, dstX, dstY, 0, &src, &srcBox);
    traceCmd(ctx, "copyT2T", (uint64_t)dstTex, (uint32_t)w, (uint32_t)h);
    // P11：src/dst 显式回切 COMMON（显式进入的 COPY_SOURCE/COPY_DEST 不会随
    // 命令列表完成 decay；回切后下一 command list 的 Before=COMMON 假设才成立）。
    transitionTextureTo(ctx, srcTex, D3D12_RESOURCE_STATE_COMMON);
    transitionTextureTo(ctx, dstTex, D3D12_RESOURCE_STATE_COMMON);
    return true;
}

}  // namespace dx12mc
