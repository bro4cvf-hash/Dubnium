#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

// ---------------------------------------------------------------------------
// P6 诊断：读回纹理/buffer 内容（纯色黑屏定位用）。
// 内部先等 GPU 空闲（已提交命令全部完成、资源隐式 decay 回初始状态），再用
// 一次性命令列表拷贝到 readback staging。调用点每 ~60 帧触发一次，同步开销可忽略。
// ---------------------------------------------------------------------------

void dbgReadbackTexturePixels(Dx12Object* tex, const char* tag) {
    // P33: 禁止在 ASYNC 管道活跃时执行读回——static command list 会竞争
    //      gCtx.queue 与 render thread 的 submitCommandList，触发
    //      "Command lists must be closed before execution" → device removed。
    if (gAsyncRenderCtx != nullptr) return;
    if (!tex || tex->kind != Dx12Object::Kind::Texture || !tex->resource) return;
    std::string err;
    if (!deviceWaitIdle(err)) return;
    ID3D12Resource* r = tex->resource.Get();
    D3D12_RESOURCE_DESC td = r->GetDesc();
    UINT w = (UINT)td.Width, h = td.Height;
    if (w == 0 || h == 0 || w > 16384 || h > 16384) return;

    // 根据纹理实际格式计算每像素字节数和读回足迹格式。
    // 硬编码 R8G8B8A8_UNORM（原代码）对 R16 类格式（fmt=28/30/31等）会导致
    // 字节偏移错位（*4 vs *8）和 staging buffer 容量不足（total 减半）。
    DXGI_FORMAT fmt = td.Format;
    UINT bpp = 4;
    DXGI_FORMAT fbFmt = DXGI_FORMAT_R8G8B8A8_UNORM;
    switch (fmt) {
        case DXGI_FORMAT_R8G8B8A8_UNORM:
        case DXGI_FORMAT_R8G8B8A8_UINT:
        case DXGI_FORMAT_B8G8R8A8_UNORM:
        case DXGI_FORMAT_R8G8B8A8_SNORM:
        case DXGI_FORMAT_R8G8B8A8_SINT:
            bpp = 4; fbFmt = DXGI_FORMAT_R8G8B8A8_UNORM; break;
        case DXGI_FORMAT_R16G16B16A16_UNORM:
        case DXGI_FORMAT_R16G16B16A16_SNORM:
        case DXGI_FORMAT_R16G16B16A16_UINT:
        case DXGI_FORMAT_R16G16B16A16_SINT:
        case DXGI_FORMAT_R16G16B16A16_FLOAT:
            bpp = 8; fbFmt = DXGI_FORMAT_R16G16B16A16_UNORM; break;
        case DXGI_FORMAT_R32G32B32A32_FLOAT:
        case DXGI_FORMAT_R32G32B32A32_UINT:
        case DXGI_FORMAT_R32G32B32A32_SINT:
            bpp = 16; fbFmt = DXGI_FORMAT_R32G32_FLOAT; break;
        case DXGI_FORMAT_R8_UNORM:
        case DXGI_FORMAT_R8_UINT:
        case DXGI_FORMAT_R8_SNORM:
        case DXGI_FORMAT_R8_SINT:
            bpp = 1; fbFmt = DXGI_FORMAT_R8_UNORM; break;
        default:
            // 未知格式：按4字节处理（多数常见格式兼容）
            bpp = 4; fbFmt = DXGI_FORMAT_R8G8B8A8_UNORM; break;
    }
    UINT64 rowBytes = (UINT64)w * bpp;
    UINT64 pitch = (rowBytes + D3D12_TEXTURE_DATA_PITCH_ALIGNMENT - 1)
        & ~(UINT64)(D3D12_TEXTURE_DATA_PITCH_ALIGNMENT - 1);
    UINT64 total = pitch * h;

    static ComPtr<ID3D12Resource> staging;
    if (!staging || staging->GetDesc().Width < total) {
        D3D12_RESOURCE_DESC desc{};
        desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        desc.Width = total;
        desc.Height = 1;
        desc.DepthOrArraySize = 1;
        desc.MipLevels = 1;
        desc.SampleDesc.Count = 1;
        desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        desc.Flags = D3D12_RESOURCE_FLAG_NONE;
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_READBACK;
        hp.CPUPageProperty = D3D12_CPU_PAGE_PROPERTY_UNKNOWN;
        hp.MemoryPoolPreference = D3D12_MEMORY_POOL_UNKNOWN;
        hp.CreationNodeMask = 0;
        hp.VisibleNodeMask = 0;
        if (FAILED(gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &desc, D3D12_RESOURCE_STATE_COPY_DEST, nullptr, IID_PPV_ARGS(&staging)))) return;
    }
    static ComPtr<ID3D12CommandAllocator> alloc;
    static ComPtr<ID3D12GraphicsCommandList> cl;
    if (!alloc && FAILED(gCtx.device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
            IID_PPV_ARGS(&alloc)))) return;
    if (!cl) {
        if (FAILED(gCtx.device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT,
                alloc.Get(), nullptr, IID_PPV_ARGS(&cl)))) return;
    } else {
        alloc->Reset();
        cl->Reset(alloc.Get(), nullptr);
    }
    // deviceWaitIdle 后未保持状态的纹理隐式 decay 回 COMMON。
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = r;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = D3D12_RESOURCE_STATE_COMMON;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_SOURCE;
    cl->ResourceBarrier(1, &b);

    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = r;
    src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    src.SubresourceIndex = 0;
    D3D12_TEXTURE_COPY_LOCATION dst{};
    dst.pResource = staging.Get();
    dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
    dst.PlacedFootprint.Offset = 0;
    dst.PlacedFootprint.Footprint.Format = fbFmt;
    dst.PlacedFootprint.Footprint.Width = w;
    dst.PlacedFootprint.Footprint.Height = h;
    dst.PlacedFootprint.Footprint.Depth = 1;
    dst.PlacedFootprint.Footprint.RowPitch = (UINT)pitch;
    cl->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);

    b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_SOURCE;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_COMMON;
    cl->ResourceBarrier(1, &b);
    cl->Close();

    ID3D12CommandList* lists[] = { cl.Get() };
    gCtx.queue->ExecuteCommandLists(1, lists);
    UINT64 fv = ++gCtx.queueFenceValue;
    if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), fv))) return;
    if (!waitForQueueFenceValue(fv, 5'000'000'000ULL, err)) return;

    void* ptr = nullptr;
    if (FAILED(staging->Map(0, nullptr, &ptr))) return;
    const uint8_t* base = (const uint8_t*)ptr;
    int xs[3] = { 0, (int)w / 2, (int)w - 1 };
    int ys[3] = { 0, (int)h / 2, (int)h - 1 };
    for (int yi = 0; yi < 3; ++yi) {
        for (int xi = 0; xi < 3; ++xi) {
            const uint8_t* p = base + (UINT64)ys[yi] * pitch + (UINT64)xs[xi] * bpp;
            dbgLog("rbTex[%s][%ux%u] (%d,%d) = RGBA(%3d,%3d,%3d,%3d)",
                tag, w, h, xs[xi], ys[yi], p[0], p[1], p[2], p[3]);
        }
    }
    if (getLogLevel() >= 3) dbgDumpPixelsToFile(base, w, h, pitch, tag);
    staging->Unmap(0, nullptr);
}

// P6 诊断：把 RGBA8 像素完整导出（BMP 文件 + 日志 ASCII 缩略图）。
// BMP：32bpp BGRA，bottom-up 行序，写到当前工作目录 dx12_dump_<tag>.bmp。
// ASCII：缩略到 <=96 列，亮度映射 .:-=+*#%@ 字符，高饱和度用色相字母标注
// （R/G/B/Y/M/C），用于快速识别画面内容（全景/按钮/文字）。
void dbgDumpPixelsToFile(const uint8_t* rgba, UINT w, UINT h, UINT64 pitch,
    const char* tag) {
    if (!rgba || w == 0 || h == 0 || w > 16384 || h > 16384) return;

    // ---- 1) 写 BMP 文件 ----
    {
        char path[256];
        snprintf(path, sizeof(path), "dx12_dump_%s.bmp", tag);
        FILE* f = fopen(path, "wb");
        if (f) {
            UINT64 rowBytes = (UINT64)w * 4;
            UINT64 padded = (rowBytes + 3) & ~3ULL;  // BMP 行 4 字节对齐（RGBA 已对齐）
            UINT64 imgSize = padded * h;
            uint32_t bfSize = (uint32_t)(54 + imgSize);
            // BITMAPFILEHEADER (14)
            uint8_t hdr[54] = {0};
            hdr[0] = 'B'; hdr[1] = 'M';
            hdr[2] = (uint8_t)(bfSize & 0xFF); hdr[3] = (uint8_t)((bfSize >> 8) & 0xFF);
            hdr[4] = (uint8_t)((bfSize >> 16) & 0xFF); hdr[5] = (uint8_t)((bfSize >> 24) & 0xFF);
            hdr[10] = 54;  // pixel data offset
            // BITMAPINFOHEADER (40)
            hdr[14] = 40;
            hdr[18] = (uint8_t)(w & 0xFF); hdr[19] = (uint8_t)((w >> 8) & 0xFF);
            hdr[20] = (uint8_t)((w >> 16) & 0xFF); hdr[21] = (uint8_t)((w >> 24) & 0xFF);
            uint32_t hh = h;
            hdr[22] = (uint8_t)(hh & 0xFF); hdr[23] = (uint8_t)((hh >> 8) & 0xFF);
            hdr[24] = (uint8_t)((hh >> 16) & 0xFF); hdr[25] = (uint8_t)((hh >> 24) & 0xFF);
            hdr[26] = 1;    // planes
            hdr[28] = 32;   // bpp
            hdr[34] = (uint8_t)(imgSize & 0xFF); hdr[35] = (uint8_t)((imgSize >> 8) & 0xFF);
            hdr[36] = (uint8_t)((imgSize >> 16) & 0xFF); hdr[37] = (uint8_t)((imgSize >> 24) & 0xFF);
            fwrite(hdr, 1, 54, f);
            // bottom-up：BMP 首行是图片最后一行
            for (UINT y = h; y > 0; --y) {
                const uint8_t* row = rgba + (UINT64)(y - 1) * pitch;
                for (UINT x = 0; x < w; ++x) {
                    uint8_t bgr[4];
                    bgr[0] = row[x * 4 + 2];  // B
                    bgr[1] = row[x * 4 + 1];  // G
                    bgr[2] = row[x * 4 + 0];  // R
                    bgr[3] = row[x * 4 + 3];  // A
                    fwrite(bgr, 1, 4, f);
                }
            }
            fclose(f);
            dbgLog("dump[%s] BMP saved %ux%u -> %s (rgba=%p)", tag, w, h, path,
                (const void*)rgba);
        } else {
            dbgLog("dump[%s] BMP open failed (%s)", tag, path);
        }
    }

    // ---- 2) 日志 ASCII 缩略图（亮度字符 + 色相字母）----
    const int cols = 96;
    const char* lumaChars = " .:-=+*#%@";
    int rows = (int)((UINT64)h * cols / w);
    if (rows < 1) rows = 1;
    if (rows > 64) rows = 64;
    std::string art;
    art.reserve((size_t)cols * rows + rows);
    for (int ry = 0; ry < rows; ++ry) {
        UINT y0 = (UINT)((UINT64)ry * h / rows);
        UINT y1 = (UINT)((UINT64)(ry + 1) * h / rows);
        if (y1 <= y0) y1 = y0 + 1;
        if (y1 > h) y1 = h;
        for (int rx = 0; rx < cols; ++rx) {
            UINT x0 = (UINT)((UINT64)rx * w / cols);
            UINT x1 = (UINT)((UINT64)(rx + 1) * w / cols);
            if (x1 <= x0) x1 = x0 + 1;
            if (x1 > w) x1 = w;
            unsigned r = 0, g = 0, b = 0, a = 0;
            UINT cnt = 0;
            for (UINT y = y0; y < y1; ++y) {
                const uint8_t* row = rgba + (UINT64)y * pitch;
                for (UINT x = x0; x < x1; ++x) {
                    r += row[x * 4 + 0];
                    g += row[x * 4 + 1];
                    b += row[x * 4 + 2];
                    a += row[x * 4 + 3];
                    ++cnt;
                }
            }
            if (cnt == 0) { art += ' '; continue; }
            r /= cnt; g /= cnt; b /= cnt; a /= cnt;
            // 亮度 + 饱和度（判断用亮度字符还是色相字母）
            int mx = (int)r, mn = (int)r;
            if ((int)g > mx) mx = g; if ((int)b > mx) mx = b;
            if ((int)g < mn) mn = g; if ((int)b < mn) mn = b;
            int luma = (r * 299 + g * 587 + b * 114) / 1000;
            int sat = (mx == 0) ? 0 : (mx - mn) * 255 / mx;
            if (sat > 90 && luma > 40) {
                // 高饱和度：用色相字母标出主色
                char hue = '?';
                if (r > g && r > b) hue = 'R';
                else if (g > r && g > b) hue = 'G';
                else if (b > r && b > g) hue = 'B';
                else if (r > 120 && g > 120 && b < 90) hue = 'Y';
                else if (r > 120 && b > 120 && g < 90) hue = 'M';
                else if (g > 120 && b > 120 && r < 90) hue = 'C';
                else if (r > 180 && g > 180 && b > 180) hue = 'W';
                art += hue;
            } else {
                int idx = luma * 9 / 255;
                if (idx > 9) idx = 9;
                art += lumaChars[idx];
            }
        }
        art += '\n';
    }
    dbgLog("dump[%s] ASCII %dx%d (grid %dx%d):\n%s", tag, w, h, cols, rows,
        art.c_str());
}

}  // namespace dx12mc
