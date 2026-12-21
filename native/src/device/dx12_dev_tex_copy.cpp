#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

bool copyBufferToTexture(CommandContext* ctx, Dx12Object* srcBuf, long long srcOffset,
    int srcWidth, int srcHeight, Dx12Object* dstTex, int mip, int layer,
    int dstX, int dstY, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "copyBufferToTexture: no open command list"; return false; }
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    if (!srcBuf || srcBuf->kind != Dx12Object::Kind::Buffer || !srcBuf->resource ||
        !dstTex || dstTex->kind != Dx12Object::Kind::Texture || !dstTex->resource) {
        err = "copyBufferToTexture: invalid handle"; return false;
    }
    if (srcBuf->heapType == D3D12_HEAP_TYPE_READBACK) {
        dbgLog("copyBufferToTexture: REJECT readback srcBuf=%p dstTex=%p mip=%d layer=%d dst=(%d,%d) size=(%d,%d)",
            (void*)srcBuf, (void*)dstTex, mip, layer, dstX, dstY, w, h);
        err = "copyBufferToTexture: cannot copy from READBACK heap"; return false;
    }
    if (w <= 0 || h <= 0 || srcWidth <= 0 || srcHeight <= 0) {
        err = "copyBufferToTexture: non-positive size"; return false;
    }
    const D3D12_RESOURCE_DESC srcDesc = srcBuf->resource->GetDesc();
    const D3D12_RESOURCE_DESC dstDesc = dstTex->resource->GetDesc();
    const bool isVolume = dstDesc.Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE3D;
    if (mip < 0 || mip >= (int)dstDesc.MipLevels) {
        dbgLog("copyBufferToTexture: REJECT mip=%d out of range [0,%u) dstTex=%p dim=%d",
            mip, (UINT)dstDesc.MipLevels, (void*)dstTex, (int)dstDesc.Dimension);
        err = "copyBufferToTexture: mip out of range"; return false;
    }
    const UINT64 mipW = std::max<UINT64>(1ull, dstDesc.Width >> mip);
    const UINT64 mipH = std::max<UINT64>(1ull, (UINT64)dstDesc.Height >> mip);
    const UINT mipD = isVolume ? std::max<UINT>(1u, (UINT)dstDesc.DepthOrArraySize >> mip) : 1u;
    const UINT subresource = isVolume
        ? (UINT)mip
        : (UINT)(mip + layer * (int)dstDesc.MipLevels);
    const UINT dstZ = isVolume ? (UINT)std::max(0, layer) : 0u;
    const UINT totalSubresources = (UINT)dstDesc.MipLevels * (UINT)dstDesc.DepthOrArraySize;
    if (layer < 0 ||
        (isVolume ? (dstZ >= mipD) : (subresource >= totalSubresources)) ||
        dstX < 0 || dstY < 0 ||
        (UINT64)dstX + (UINT64)w > mipW ||
        (UINT64)dstY + (UINT64)h > mipH) {
        dbgLog("copyBufferToTexture: REJECT dst bounds dstTex=%p dim=%d mip=%d/%u layer=%d subres=%u/%u dst=(%d,%d,%u) size=(%d,%d) mipDim=(%llu,%llu,%u)",
            (void*)dstTex, (int)dstDesc.Dimension, mip, (UINT)dstDesc.MipLevels, layer,
            subresource, totalSubresources, dstX, dstY, dstZ, w, h,
            (unsigned long long)mipW, (unsigned long long)mipH, mipD);
        err = "copyBufferToTexture: destination region out of bounds"; return false;
    }
    UINT block = blockSizeFor(dstTex->dxgiFormat);
    UINT rowBytes = (UINT)w * block;
    UINT srcRowBytes = (UINT)srcWidth * block;  // 源 buffer 每行实际间距（texel*block）

    // D3D12 要求 footprint RowPitch 为 256 的倍数；Minecraft 的 CPU 侧数据是
    // 紧凑打包的，因此整块 RowPitch 未对齐时逐行拷贝以保证正确。
    constexpr UINT kPitchAlign = D3D12_TEXTURE_DATA_PITCH_ALIGNMENT;
    constexpr UINT kPlaceAlign = D3D12_TEXTURE_DATA_PLACEMENT_ALIGNMENT;
    bool aligned = srcOffset >= 0
        && ((UINT64)srcOffset % kPlaceAlign) == 0
        && (srcRowBytes % kPitchAlign) == 0
        && srcWidth == w;

    const UINT64 requiredBytes = (srcOffset >= 0)
        ? ((UINT64)srcOffset + (UINT64)(h - 1) * (UINT64)srcRowBytes + (UINT64)rowBytes)
        : 0ULL;
    const bool usesUploadScratch = !aligned && srcBuf->heapType == D3D12_HEAP_TYPE_UPLOAD;
    if (!usesUploadScratch && (srcOffset < 0 || requiredBytes > srcDesc.Width)) {
        static std::atomic<uint32_t> sRejectLogCount{ 0 };
        if (sRejectLogCount.fetch_add(1, std::memory_order_relaxed) < 32u) {
            dbgLog("copyBufferToTexture: REJECT src bounds srcBuf=%p dstTex=%p aligned=%d srcOff=%lld srcW=%d srcH=%d w=%d h=%d block=%u rowBytes=%u srcRowBytes=%u required=%llu srcWidth=%llu",
                (void*)srcBuf, (void*)dstTex, (int)aligned, (long long)srcOffset,
                srcWidth, srcHeight, w, h, block, rowBytes, srcRowBytes,
                (unsigned long long)requiredBytes, (unsigned long long)srcDesc.Width);
        }
        err = "copyBufferToTexture: source buffer range out of bounds"; return false;
    }

    transitionBufferTo(ctx, srcBuf, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionTextureTo(ctx, dstTex, D3D12_RESOURCE_STATE_COPY_DEST);

    if (dstTex->usage & 16) {  // CUBEMAP_COMPATIBLE：确认 6 个面是否逐一上传
        DBG_LOG_DEBUG("copyBufferToTexture: CUBE dst=%p mip=%d layer=%d subres=%u srcOff=%lld srcW=%d srcH=%d w=%d h=%d rowBytes=%u aligned=%d",
            (void*)dstTex, mip, layer, subresource, (long long)srcOffset,
            srcWidth, srcHeight, w, h, srcRowBytes, (int)aligned);
    }
    if (aligned) {
        recordCopyB2TTrace(ctx, (int)srcBuf->heapType, (long long)srcOffset, srcRowBytes,
            (UINT)dstTex->dxgiFormat, (UINT64)dstDesc.Width, (UINT)dstDesc.Height,
            mip, layer, w, h, dstX, dstY, (int)dstZ, dstTex->usage,
            dstTex->resource.Get(), srcBuf->resource.Get(), (UINT64)srcDesc.Width, 'a');
        D3D12_TEXTURE_COPY_LOCATION src{};
        src.pResource = srcBuf->resource.Get();
        src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        src.PlacedFootprint.Offset = (UINT64)srcOffset;
        src.PlacedFootprint.Footprint.Format = dstTex->dxgiFormat;
        src.PlacedFootprint.Footprint.Width = (UINT)w;
        src.PlacedFootprint.Footprint.Height = (UINT)h;
        src.PlacedFootprint.Footprint.Depth = 1;
        src.PlacedFootprint.Footprint.RowPitch = srcRowBytes;
        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = dstTex->resource.Get();
        dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
        dst.SubresourceIndex = subresource;
        ctx->commandList->CopyTextureRegion(&dst, dstX, dstY, dstZ, &src, nullptr);
        traceCmd(ctx, "copyB2T_a", (uint64_t)dstTex, (uint32_t)w, (uint32_t)h);
    } else if (srcBuf->heapType == D3D12_HEAP_TYPE_UPLOAD && srcBuf->resource) {
        recordCopyB2TTrace(ctx, (int)srcBuf->heapType, (long long)srcOffset, srcRowBytes,
            (UINT)dstTex->dxgiFormat, (UINT64)dstDesc.Width, (UINT)dstDesc.Height,
            mip, layer, w, h, dstX, dstY, (int)dstZ, dstTex->usage,
            dstTex->resource.Get(), srcBuf->resource.Get(), (UINT64)srcDesc.Width, 's');
        // D3D12 requires PlacedFootprint.Offset % 512 == 0 and RowPitch % 256 == 0 even when Height == 1.
        // Repack unaligned CPU-packed uploads (e.g. 16x16 / 18x18 / 32x32 sprites) into the
        // per-slot persistent UPLOAD slab so every CopyTextureRegion is 100% spec-compliant.
        const UINT dstPitch = (rowBytes + kPitchAlign - 1u) & ~(kPitchAlign - 1u);
        const UINT64 bytesNeeded = (UINT64)dstPitch * (UINT64)h;
        const UINT slot = ctx->currentListSlot;
        const UINT64 alignedCursor = (ctx->scratchUploadCursor[slot] + (kPlaceAlign - 1u))
            & ~(UINT64)(kPlaceAlign - 1u);
        if (!ctx->scratchUploadSlab[slot] || alignedCursor + bytesNeeded > ctx->scratchUploadSize[slot]) {
            if (ctx->scratchUploadSlab[slot]) {
                if (ctx->scratchUploadPtr[slot]) {
                    ctx->scratchUploadSlab[slot]->Unmap(0, nullptr);
                    ctx->scratchUploadPtr[slot] = nullptr;
                }
                ctx->scratchUploadRetired[slot].push_back(std::move(ctx->scratchUploadSlab[slot]));
            }
            const UINT64 newCap = std::max<UINT64>(16ull * 1024ull * 1024ull,
                std::max<UINT64>(ctx->scratchUploadSize[slot] * 2ull, bytesNeeded));
            ComPtr<ID3D12Resource> slab;
            void* mapped = nullptr;
            UINT64 actualCap = newCap;
            // Try reusing a non-placed pooled UPLOAD buffer of sufficient capacity
            // first to avoid mid-frame synchronous CreateCommittedResource spikes.
            // Placed allocations are returned to the pool so placedHandle is never leaked
            // when scratchUploadRetired enqueues only ID3D12Resource*.
            if (Dx12Object* pooled = takePooledBuffer(
                    D3D12_HEAP_TYPE_UPLOAD, newCap, D3D12_RESOURCE_FLAG_NONE)) {
                if (pooled->resource && !pooled->placedHandle.valid() &&
                    pooled->bufferCapacity >= newCap) {
                    slab = std::move(pooled->resource);
                    mapped = pooled->mappedPtr;
                    pooled->mappedPtr = nullptr;
                    actualCap = pooled->bufferCapacity;
                    delete pooled;
                } else {
                    recyclePooledBuffer(pooled);
                }
            }
            if (!slab) {
                D3D12_HEAP_PROPERTIES hp{};
                hp.Type = D3D12_HEAP_TYPE_UPLOAD;
                D3D12_RESOURCE_DESC rd{};
                rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
                rd.Width = newCap;
                rd.Height = 1;
                rd.DepthOrArraySize = 1;
                rd.MipLevels = 1;
                rd.SampleDesc.Count = 1;
                rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
                HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
                    &rd, D3D12_RESOURCE_STATE_GENERIC_READ, nullptr, IID_PPV_ARGS(&slab));
                if (FAILED(hr)) {
                    err = "copyBufferToTexture: scratchUploadSlab alloc failed " + hrText(hr);
                    return false;
                }
            }
            if (!mapped) {
                D3D12_RANGE zeroRead{ 0, 0 };
                HRESULT hr = slab->Map(0, &zeroRead, &mapped);
                if (FAILED(hr) || !mapped) {
                    err = "copyBufferToTexture: scratchUploadSlab Map failed " + hrText(hr);
                    return false;
                }
            }
            ctx->scratchUploadSlab[slot] = std::move(slab);
            ctx->scratchUploadPtr[slot] = static_cast<uint8_t*>(mapped);
            ctx->scratchUploadSize[slot] = actualCap;
            ctx->scratchUploadCursor[slot] = 0;
        }
        const UINT64 dstOff = (ctx->scratchUploadCursor[slot] + (kPlaceAlign - 1u))
            & ~(UINT64)(kPlaceAlign - 1u);
        void* srcMapped = srcBuf->mappedPtr;
        bool didMap = false;
        if (!srcMapped) {
            if (FAILED(srcBuf->resource->Map(0, nullptr, &srcMapped)) || !srcMapped) {
                err = "copyBufferToTexture: srcBuf Map failed";
                return false;
            }
            didMap = true;
        }
        const uint8_t* srcBase = static_cast<const uint8_t*>(srcMapped) + srcOffset;
        uint8_t* dstBase = ctx->scratchUploadPtr[slot] + dstOff;
        const UINT64 maxSrcBytes = (srcOffset >= 0 && (UINT64)srcOffset < (UINT64)srcBuf->size)
            ? (UINT64)srcBuf->size - (UINT64)srcOffset : 0ULL;
        for (int row = 0; row < h; ++row) {
            const UINT64 rowSrcOff = (UINT64)row * srcRowBytes;
            if (rowSrcOff + rowBytes > maxSrcBytes) break;
            std::memcpy(dstBase + (UINT64)row * dstPitch, srcBase + rowSrcOff, rowBytes);
        }
        if (didMap) {
            D3D12_RANGE zeroWrite{ 0, 0 };
            srcBuf->resource->Unmap(0, &zeroWrite);
        }
        ctx->scratchUploadCursor[slot] = dstOff + bytesNeeded;

        D3D12_TEXTURE_COPY_LOCATION src{};
        src.pResource = ctx->scratchUploadSlab[slot].Get();
        src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        src.PlacedFootprint.Offset = dstOff;
        src.PlacedFootprint.Footprint.Format = dstTex->dxgiFormat;
        src.PlacedFootprint.Footprint.Width = (UINT)w;
        src.PlacedFootprint.Footprint.Height = (UINT)h;
        src.PlacedFootprint.Footprint.Depth = 1;
        src.PlacedFootprint.Footprint.RowPitch = dstPitch;
        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = dstTex->resource.Get();
        dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
        dst.SubresourceIndex = subresource;
        ctx->commandList->CopyTextureRegion(&dst, dstX, dstY, dstZ, &src, nullptr);
        traceCmd(ctx, "copyB2T_s", (uint64_t)dstTex, (uint32_t)w, (uint32_t)h);
    } else {
        // D3D12 requires PlacedFootprint.Offset % 512 == 0 on every CopyTextureRegion.
        if (srcOffset < 0 ||
            ((UINT64)srcOffset % kPlaceAlign) != 0 ||
            (h > 1 && ((UINT64)srcRowBytes % kPlaceAlign) != 0)) {
            static std::atomic<uint32_t> sUnalignedNonUploadLogs{ 0 };
            if (sUnalignedNonUploadLogs.fetch_add(1, std::memory_order_relaxed) < 32u) {
                dbgLog("copyBufferToTexture: REJECT unaligned non-UPLOAD heap=%d srcOff=%lld srcRowBytes=%u fmt=%u dst=%llux%u mip=%d layer=%d size=%dx%d",
                    (int)srcBuf->heapType, (long long)srcOffset, srcRowBytes,
                    (UINT)dstTex->dxgiFormat, (unsigned long long)dstDesc.Width, (UINT)dstDesc.Height,
                    mip, layer, w, h);
            }
            err = "copyBufferToTexture: unaligned non-UPLOAD source offset/stride (requires 512B alignment)";
            return false;
        }
        recordCopyB2TTrace(ctx, (int)srcBuf->heapType, (long long)srcOffset, srcRowBytes,
            (UINT)dstTex->dxgiFormat, (UINT64)dstDesc.Width, (UINT)dstDesc.Height,
            mip, layer, w, h, dstX, dstY, (int)dstZ, dstTex->usage,
            dstTex->resource.Get(), srcBuf->resource.Get(), (UINT64)srcDesc.Width, 'r');
        for (int row = 0; row < h; ++row) {
            D3D12_TEXTURE_COPY_LOCATION src{};
            src.pResource = srcBuf->resource.Get();
            src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
            src.PlacedFootprint.Offset = (UINT64)srcOffset + (UINT64)row * srcRowBytes;
            src.PlacedFootprint.Footprint.Format = dstTex->dxgiFormat;
            src.PlacedFootprint.Footprint.Width = (UINT)w;
            src.PlacedFootprint.Footprint.Height = 1;
            src.PlacedFootprint.Footprint.Depth = 1;
            src.PlacedFootprint.Footprint.RowPitch = (rowBytes + kPitchAlign - 1u) & ~(kPitchAlign - 1u);
            D3D12_TEXTURE_COPY_LOCATION dst{};
            dst.pResource = dstTex->resource.Get();
            dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
            dst.SubresourceIndex = subresource;
            ctx->commandList->CopyTextureRegion(&dst, dstX, dstY + row, dstZ, &src, nullptr);
        }
        traceCmd(ctx, "copyB2T_r", (uint64_t)dstTex, (uint32_t)w, (uint32_t)h);
    }
    // Transition dstTex back to COMMON immediately after CopyTextureRegion so it is never
    // left in COPY_DEST across passes/endCommandList (fixes AMD Polaris + D3D12 Close()
    // E_INVALIDARG 0x80070057 and matches copyTextureToTexture in dx12_dev_tex_copy_extra.cpp).
    transitionTextureTo(ctx, dstTex, D3D12_RESOURCE_STATE_COMMON);
    return true;
}

}  // namespace dx12mc
