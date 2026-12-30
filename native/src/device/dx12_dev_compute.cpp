#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

namespace {
constexpr UINT kComputeRing = Dx12ComputePipeline::kRingSlots;
constexpr UINT kComputeDispatchesPerSlot = Dx12ComputePipeline::kDispatchesPerSlot;
}

Dx12ComputePipeline* createComputePipeline(const void* csSource, int csLen,
    int srvCount, int uavCount, int constCount, std::string& err) {
    if (!ensureDevice(err)) return nullptr;
    if (!csSource || csLen <= 0) { err = "createComputePipeline: empty source"; return nullptr; }
    if (srvCount < 0 || uavCount < 0 || srvCount + uavCount > 60) {
        err = "createComputePipeline: bad binding counts"; return nullptr;
    }
    if (constCount < 0) constCount = 0;
    if (constCount > 64) { err = "createComputePipeline: constCount > 64"; return nullptr; }

    std::vector<uint8_t> src((const uint8_t*)csSource,
        (const uint8_t*)csSource + (size_t)csLen);
    ComPtr<ID3DBlob> csBlob;
    if (!dev::compileShaderBytecode(src, "compute", "cs_5_1", csBlob, err)) return nullptr;

    std::vector<D3D12_DESCRIPTOR_RANGE> ranges;
    ranges.reserve(2);
    if (srvCount > 0) {
        D3D12_DESCRIPTOR_RANGE r{};
        r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        r.NumDescriptors = (UINT)srvCount;
        r.BaseShaderRegister = 0;
        r.RegisterSpace = 0;
        r.OffsetInDescriptorsFromTableStart = 0;
        ranges.push_back(r);
    }
    if (uavCount > 0) {
        D3D12_DESCRIPTOR_RANGE r{};
        r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
        r.NumDescriptors = (UINT)uavCount;
        r.BaseShaderRegister = 0;
        r.RegisterSpace = 0;
        r.OffsetInDescriptorsFromTableStart = (UINT)srvCount;
        ranges.push_back(r);
    }

    std::vector<D3D12_ROOT_PARAMETER> params;
    params.reserve(2);
    if (constCount > 0) {
        // 必须最先填 b0，索引固定为 0（dispatchCompute 依赖该顺序）。
        // D3D12 has no COMPUTE-only visibility enum; compute root params use ALL.
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        p.Constants.ShaderRegister = 0;
        p.Constants.RegisterSpace = 0;
        p.Constants.Num32BitValues = (UINT)constCount;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    if (!ranges.empty()) {
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        p.DescriptorTable.NumDescriptorRanges = (UINT)ranges.size();
        p.DescriptorTable.pDescriptorRanges = ranges.data();
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = (UINT)params.size();
    rsDesc.pParameters = params.empty() ? nullptr : params.data();
    rsDesc.NumStaticSamplers = 0;
    rsDesc.pStaticSamplers = nullptr;
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;

    ComPtr<ID3DBlob> rsBlob, rsErr;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
        &rsBlob, &rsErr);
    if (FAILED(hr)) {
        err = "createComputePipeline: D3D12SerializeRootSignature hr=0x" + hrText(hr);
        return nullptr;
    }
    ComPtr<ID3D12RootSignature> rootSig;
    hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
        rsBlob->GetBufferSize(), IID_PPV_ARGS(&rootSig));
    if (FAILED(hr)) {
        err = "createComputePipeline: CreateRootSignature hr=0x" + hrText(hr);
        return nullptr;
    }

    D3D12_COMPUTE_PIPELINE_STATE_DESC psoDesc{};
    psoDesc.pRootSignature = rootSig.Get();
    psoDesc.CS = { csBlob->GetBufferPointer(), csBlob->GetBufferSize() };
    psoDesc.NodeMask = 0;
    psoDesc.Flags = D3D12_PIPELINE_STATE_FLAG_NONE;
    ComPtr<ID3D12PipelineState> pso;
    const psocache::Key128 csPsoKey = psocache::computeComputePsoKey(
        psoDesc, rsBlob->GetBufferPointer(), rsBlob->GetBufferSize(), 0u);
    hr = psocache::getOrCreateComputePso(
        gCtx.device.Get(), csPsoKey, psoDesc, IID_PPV_ARGS(&pso));
    if (FAILED(hr)) {
        err = "createComputePipeline: CreateComputePipelineState hr=0x" + hrText(hr);
        return nullptr;
    }

    auto pipeline = std::make_unique<Dx12ComputePipeline>();
    pipeline->rootSig = rootSig;
    pipeline->pso = pso;
    pipeline->srvCount = srvCount;
    pipeline->uavCount = uavCount;
    pipeline->constCount = constCount;
    pipeline->inc = gCtx.device->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    const UINT perSlot = (UINT)(srvCount + uavCount);
    if (perSlot > 0) {
        D3D12_DESCRIPTOR_HEAP_DESC hd{};
        hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
        hd.NumDescriptors = perSlot * kComputeRing * kComputeDispatchesPerSlot;
        hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
        hr = gCtx.device->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&pipeline->heap));
        if (FAILED(hr)) {
            err = "createComputePipeline: CreateDescriptorHeap hr=0x" + hrText(hr);
            return nullptr;
        }
    }
    dbgLogInfo("createComputePipeline: srv=%d uav=%d consts=%d pso=%p",
        srvCount, uavCount, constCount, (void*)pipeline->pso.Get());
    return pipeline.release();
}

void destroyComputePipeline(Dx12ComputePipeline* pipeline) {
    DBG_LOG_DEBUG("destroyComputePipeline: pso=%p", (void*)pipeline);
    delete pipeline;
}

bool dispatchCompute(CommandContext* ctx, Dx12ComputePipeline* pipeline,
    const int* constants, int constCount, const ComputeBinding* srvs, int srvCount,
    const ComputeBinding* uavs, int uavCount, int groupX, int groupY, int groupZ,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "dispatchCompute: no open command list"; return false; }
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    if (!pipeline || !pipeline->pso || !pipeline->rootSig) {
        err = "dispatchCompute: invalid pipeline"; return false;
    }
    if (srvCount != pipeline->srvCount || uavCount != pipeline->uavCount) {
        err = "dispatchCompute: binding count mismatch"; return false;
    }
    if (constCount < 0) constCount = 0;
    if (constCount > pipeline->constCount) constCount = pipeline->constCount;
    if (constCount > 0 && !constants) {
        err = "dispatchCompute: null constants"; return false;
    }
    const UINT perSlot = (UINT)(pipeline->srvCount + pipeline->uavCount);
    if (perSlot == 0 || !pipeline->heap) {
        err = "dispatchCompute: pipeline has no bindings"; return false;
    }

    const UINT slot = ctx->currentListSlot % kComputeRing;
    if (ctx->fenceValue != pipeline->slotLastFence[slot]) {
        pipeline->slotLastFence[slot] = ctx->fenceValue;
        pipeline->slotCursor[slot] = 0;
    }
    if (pipeline->slotCursor[slot] >= kComputeDispatchesPerSlot) {
        err = "dispatchCompute: per-slot descriptor ring exhausted";
        return false;
    }
    const UINT dispatchIdx = pipeline->slotCursor[slot]++;
    const UINT baseIndex = (slot * kComputeDispatchesPerSlot + dispatchIdx) * perSlot;
    D3D12_CPU_DESCRIPTOR_HANDLE cpu =
        pipeline->heap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)baseIndex * pipeline->inc;
    D3D12_GPU_DESCRIPTOR_HANDLE gpu =
        pipeline->heap->GetGPUDescriptorHandleForHeapStart();
    gpu.ptr += (UINT64)baseIndex * pipeline->inc;

    // 写本槽位描述符：先 SRV（t0..），再 UAV（u0..）。
    for (int i = 0; i < srvCount; ++i) {
        const ComputeBinding& b = srvs[i];
        D3D12_CPU_DESCRIPTOR_HANDLE dst = cpu;
        dst.ptr += (SIZE_T)i * pipeline->inc;
        if (b.view) {
            // 纹理 SRV：直接复制 view 已经建好的描述符（和图形管线同一套），
            // 再把源纹理切到非像素着色器可读状态——compute 里读深度/颜色图。
            if (b.view->kind != Dx12Object::Kind::TextureView
                || b.view->cpuHandle.ptr == 0 || !b.view->sourceTexture) {
                err = "dispatchCompute: invalid texture srv binding"; return false;
            }
            if (b.view->sourceTexture->heapType == D3D12_HEAP_TYPE_DEFAULT) {
                transitionTextureTo(ctx, b.view->sourceTexture,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
            }
            gCtx.device->CopyDescriptorsSimple(1, dst, b.view->cpuHandle,
                D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            continue;
        }
        if (!b.buffer || !b.buffer->resource || b.count <= 0 || b.stride <= 0) {
            err = "dispatchCompute: invalid srv binding"; return false;
        }
        // UPLOAD/READBACK 堆的资源必须常驻初始态（GENERIC_READ / COPY_DEST），
        // D3D12 不允许对它们发 state transition；只有 DEFAULT 堆才需要切到 SRV。
        if (b.buffer->heapType == D3D12_HEAP_TYPE_DEFAULT) {
            transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        }
        D3D12_SHADER_RESOURCE_VIEW_DESC sd{};
        sd.Format = DXGI_FORMAT_UNKNOWN;
        sd.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        sd.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        sd.Buffer.FirstElement = (UINT64)b.offset;
        sd.Buffer.NumElements = (UINT)b.count;
        sd.Buffer.StructureByteStride = (UINT)b.stride;
        sd.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_NONE;
        gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(), &sd, dst);
    }
    for (int i = 0; i < uavCount; ++i) {
        const ComputeBinding& b = uavs[i];
        D3D12_CPU_DESCRIPTOR_HANDLE dst = cpu;
        dst.ptr += (SIZE_T)(srvCount + i) * pipeline->inc;
        if (b.view) {
            if (b.view->kind != Dx12Object::Kind::TextureView
                || !b.view->sourceTexture || !b.view->sourceTexture->resource) {
                err = "dispatchCompute: invalid texture uav binding"; return false;
            }
            Dx12Object* tex = b.view->sourceTexture;
            const bool hasUavFlag = tex->isUav
                || (tex->resource->GetDesc().Flags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) != 0;
            if (!hasUavFlag) {
                dbgLogInfo("dispatchCompute: texture uav missing ALLOW_UNORDERED_ACCESS handle=%p usage=0x%x fmt=%d",
                    (void*)tex, tex->usage, (int)tex->dxgiFormat);
                err = "dispatchCompute: texture uav missing ALLOW_UNORDERED_ACCESS"; return false;
            }
            if (tex->heapType == D3D12_HEAP_TYPE_DEFAULT) {
                transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
            }
            DXGI_FORMAT uavFmt = tex->dxgiFormat;
            if (uavFmt == DXGI_FORMAT_UNKNOWN) {
                uavFmt = tex->resource->GetDesc().Format;
            }
            D3D12_UNORDERED_ACCESS_VIEW_DESC ud{};
            ud.Format = uavFmt;
            ud.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
            ud.Texture2D.MipSlice = (b.offset > 0 && b.offset < (long long)std::max<UINT16>(1, tex->texMipLevels))
                ? (UINT)b.offset : 0;
            ud.Texture2D.PlaneSlice = 0;
            gCtx.device->CreateUnorderedAccessView(tex->resource.Get(), nullptr, &ud, dst);
            continue;
        }
        if (!b.buffer || !b.buffer->resource || b.count <= 0 || b.stride <= 0) {
            err = "dispatchCompute: invalid uav binding"; return false;
        }
        transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        D3D12_UNORDERED_ACCESS_VIEW_DESC ud{};
        ud.Format = DXGI_FORMAT_UNKNOWN;
        ud.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        ud.Buffer.FirstElement = (UINT64)b.offset;
        ud.Buffer.NumElements = (UINT)b.count;
        ud.Buffer.StructureByteStride = (UINT)b.stride;
        ud.Buffer.CounterOffsetInBytes = 0;
        ud.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_NONE;
        gCtx.device->CreateUnorderedAccessView(b.buffer->resource.Get(), nullptr, &ud, dst);
    }

    bindSingleDescHeap(ctx, pipeline->heap.Get(), false);
    bindComputeRootSig(ctx, pipeline->rootSig.Get());
    ctx->commandList->SetPipelineState(pipeline->pso.Get());
    if (pipeline->constCount > 0) {
        ctx->commandList->SetComputeRoot32BitConstants(0, (UINT)constCount,
            constants, 0);
    }
    ctx->commandList->SetComputeRootDescriptorTable(
        pipeline->constCount > 0 ? 1 : 0, gpu);
    ctx->commandList->Dispatch(
        (UINT)std::max(0, groupX), (UINT)std::max(0, groupY), (UINT)std::max(0, groupZ));
    traceCmd(ctx, "dispatch", (uint64_t)pipeline, (uint32_t)groupX, (uint32_t)groupY);

    // UAV 写完之后立刻可能被当作顶点/索引缓冲读取（同一个命令列表内），
    // 显式插批量 UAV barrier 保证写入对后续读取可见。
    D3D12_RESOURCE_BARRIER uavBarriers[64];
    UINT uavBarrierCount = 0;
    for (int i = 0; i < uavCount; ++i) {
        ID3D12Resource* res = nullptr;
        if (uavs[i].view && uavs[i].view->sourceTexture && uavs[i].view->sourceTexture->resource) {
            res = uavs[i].view->sourceTexture->resource.Get();
        } else if (uavs[i].buffer && uavs[i].buffer->resource) {
            res = uavs[i].buffer->resource.Get();
        }
        if (!res) continue;
        if (uavBarrierCount == 64) {
            ctx->commandList->ResourceBarrier(uavBarrierCount, uavBarriers);
            uavBarrierCount = 0;
        }
        D3D12_RESOURCE_BARRIER& ub = uavBarriers[uavBarrierCount++];
        ub.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
        ub.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
        ub.UAV.pResource = res;
    }
    if (uavBarrierCount > 0) {
        ctx->commandList->ResourceBarrier(uavBarrierCount, uavBarriers);
    }

    // 恢复图形描述符堆并作废全部命令列表状态缓存（堆切换 + 根签名已换成 compute 的）。
    ID3D12DescriptorHeap* drawHeaps[2];
    UINT numDrawHeaps = 0;
    if (gCtx.drawHeap) drawHeaps[numDrawHeaps++] = gCtx.drawHeap.Get();
    if (gCtx.samplerHeap) drawHeaps[numDrawHeaps++] = gCtx.samplerHeap.Get();
    if (numDrawHeaps > 0) {
        ctx->commandList->SetDescriptorHeaps(numDrawHeaps, drawHeaps);
        ctx->drawHeapBound = (gCtx.drawHeap != nullptr);
        ctx->boundDescHeap = (numDrawHeaps == 1) ? drawHeaps[0] : nullptr;
    }
    invalidateCommandStateCaches(ctx);
    ctx->currentPipeline = nullptr;
    return true;
}

}  // namespace dx12mc
