#include "dx12_device_internal.h"

namespace dx12mc {
using namespace dev;

static bool blitBindRawTextureSRVImpl(CommandContext* ctx, ID3D12Resource* res,
    DXGI_FORMAT knownFmt, ID3D12GraphicsCommandList* cmd, std::string& err) {
    if (!ctx || !res) {
        err = "blitBindRawTextureSRV: null ctx/resource";
        return false;
    }

    // Resolve view format without calling res->GetDesc() when the caller
    // already knows Dx12Object::dxgiFormat.
    // Wave 13A: reuse a dedicated persistent blit SRV slot per frame section
    // (outside sync ring and async worker partitions) so steady-state frames
    // skip CreateShaderResourceView (and GetDesc on raw DLSS/XeSS textures).
    const UINT section = (UINT)(ctx->fenceValue % kDrawHeapSections);
    if (gBlitSrvLastFence[section] != ctx->fenceValue) {
        gBlitSrvLastFence[section] = ctx->fenceValue;
        gBlitSrvNextSlot[section] = 0;
    }
    const UINT blitSlotIdx = gBlitSrvNextSlot[section];
    if (blitSlotIdx < kBlitSrvSlotsPerSection) {
        gBlitSrvNextSlot[section] = blitSlotIdx + 1;
        BlitSrvCacheEntry& entry = gBlitSrvCache[section][blitSlotIdx];
        if (entry.res == res && (knownFmt == DXGI_FORMAT_UNKNOWN || entry.fmt == knownFmt)) {
            cmd->SetGraphicsRootDescriptorTable(0, entry.gpuHandle);
            if (getLogLevel() >= 3) {
                dbgLogDebug("blitBindRawTextureSRV: cached sec=%u slot=%u srvGpu=%llx",
                    section, blitSlotIdx, (unsigned long long)entry.gpuHandle.ptr);
            }
            return true;
        }
    }

    DXGI_FORMAT viewFmt = knownFmt;
    if (viewFmt == DXGI_FORMAT_UNKNOWN) {
        viewFmt = res->GetDesc().Format;
    }
    switch (viewFmt) {
        case DXGI_FORMAT_D32_FLOAT:            viewFmt = DXGI_FORMAT_R32_FLOAT; break;
        case DXGI_FORMAT_D16_UNORM:            viewFmt = DXGI_FORMAT_R16_UNORM; break;
        default: break;
    }

    if (blitSlotIdx < kBlitSrvSlotsPerSection) {
        BlitSrvCacheEntry& entry = gBlitSrvCache[section][blitSlotIdx];
        if (entry.res != res || entry.fmt != viewFmt) {
            const UINT heapSlot = kBlitSrvHeapBase + section * kBlitSrvSlotsPerSection + blitSlotIdx;
            const SIZE_T offset = (SIZE_T)heapSlot * gCtx.drawInc;
            D3D12_CPU_DESCRIPTOR_HANDLE srvCpu = gCtx.drawHeapCpuStart;
            srvCpu.ptr += offset;
            D3D12_SHADER_RESOURCE_VIEW_DESC srvDesc{};
            srvDesc.Format = viewFmt;
            srvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            srvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
            srvDesc.Texture2D.MipLevels = 1;
            srvDesc.Texture2D.MostDetailedMip = 0;
            gCtx.device->CreateShaderResourceView(res, &srvDesc, srvCpu);

            D3D12_GPU_DESCRIPTOR_HANDLE srvGpu = gCtx.drawHeapGpuStart;
            srvGpu.ptr += offset;
            entry.res = res;
            entry.fmt = viewFmt;
            entry.gpuHandle = srvGpu;
        }
        cmd->SetGraphicsRootDescriptorTable(0, entry.gpuHandle);
        if (getLogLevel() >= 3) {
            dbgLogDebug("blitBindRawTextureSRV: cached sec=%u slot=%u srvGpu=%llx",
                section, blitSlotIdx, (unsigned long long)entry.gpuHandle.ptr);
        }
        return true;
    }

    // Fallback: transient slot in current frame's drawHeap section.
    if (ctx->nextDrawSlot + 1 > syncRingCapacity()) {
        err = "blitBindRawTextureSRV: draw descriptor heap exhausted for this frame";
        return false;
    }
    SIZE_T base = (SIZE_T)(ctx->drawHeapSlotBase + ctx->nextDrawSlot) * gCtx.drawInc;
    D3D12_CPU_DESCRIPTOR_HANDLE srvCpu = gCtx.drawHeapCpuStart;
    srvCpu.ptr += base;
    ctx->nextDrawSlot += 1;

    D3D12_SHADER_RESOURCE_VIEW_DESC srvDesc{};
    srvDesc.Format = viewFmt;
    srvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    srvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    srvDesc.Texture2D.MipLevels = 1;
    srvDesc.Texture2D.MostDetailedMip = 0;
    gCtx.device->CreateShaderResourceView(res, &srvDesc, srvCpu);

    // 绑定根描述符表（表 0 = blit 的 SRV；drawHeap 已是命令列表当前设置的堆）。
    D3D12_GPU_DESCRIPTOR_HANDLE srvGpu = gCtx.drawHeapGpuStart;
    srvGpu.ptr += base;
    cmd->SetGraphicsRootDescriptorTable(0, srvGpu);
    // 逐帧诊断（每帧 1 次 stderr+文件 flush）→ DEBUG，需 DX12_LOG_VERBOSE=1 才输出。
    dbgLogDebug("blitBindRawTextureSRV: drawHeapSlotBase=%u nextDrawSlot=%u srvGpu=%llx",
        ctx->drawHeapSlotBase, ctx->nextDrawSlot, (unsigned long long)srvGpu.ptr);
    return true;
}

bool blitBindSourceTexture(CommandContext* ctx, Dx12Object* srcTex,
    ID3D12GraphicsCommandList* cmd, std::string& err) {
    if (!srcTex || !srcTex->resource) {
        err = "blitBindSourceTexture: null or invalid srcTex";
        return false;
    }
    // 源纹理过渡到 PIXEL_SHADER_RESOURCE（PS-only 全屏 blit 采样必需）。
    transitionTextureTo(ctx, srcTex, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    return blitBindRawTextureSRVImpl(ctx, srcTex->resource.Get(), srcTex->dxgiFormat, cmd, err);
}

bool blitBindRawTextureSRV(CommandContext* ctx, ID3D12Resource* res,
    ID3D12GraphicsCommandList* cmd, std::string& err) {
    return blitBindRawTextureSRVImpl(ctx, res, DXGI_FORMAT_UNKNOWN, cmd, err);
}

}  // namespace dx12mc
