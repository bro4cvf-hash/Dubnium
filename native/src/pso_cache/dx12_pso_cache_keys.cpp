#include "dx12_pso_cache_internal.h"

namespace dx12mc::psocache {

namespace {

size_t alignUp(size_t value, size_t alignment) {
    return (value + (alignment - 1u)) & ~(alignment - 1u);
}

template <typename T>
bool readStreamSubobject(const uint8_t* base, size_t totalBytes, size_t& offset, T& outVal) {
    const size_t innerOff = alignUp(offset + sizeof(D3D12_PIPELINE_STATE_SUBOBJECT_TYPE), alignof(T));
    if (innerOff + sizeof(T) > totalBytes) {
        return false;
    }
    std::memcpy(&outVal, base + innerOff, sizeof(T));
    offset = alignUp(innerOff + sizeof(T), sizeof(void*));
    return true;
}

}  // namespace

// ---------------------------------------------------------------------------
// Pipeline Library Key 計算与获取/创建
// ---------------------------------------------------------------------------
Key128 computeGraphicsPsoKey(const D3D12_GRAPHICS_PIPELINE_STATE_DESC& desc,
                             const void* rootSigId,
                             size_t rootSigIdLen,
                             uint32_t variantTag) {
    Hasher128 h;
    h.feedCString("DX12MC_GPSO_V1");
    h.feedU32(variantTag);

    h.feedU64(static_cast<uint64_t>(rootSigIdLen));
    if (rootSigId && rootSigIdLen > 0) h.feed(rootSigId, rootSigIdLen);

    hashShaderBytecode(h, desc.VS);
    hashShaderBytecode(h, desc.PS);
    hashShaderBytecode(h, desc.DS);
    hashShaderBytecode(h, desc.HS);
    hashShaderBytecode(h, desc.GS);

    h.feedPod(desc.StreamOutput.NumEntries);
    h.feedPod(desc.StreamOutput.NumStrides);
    h.feedPod(desc.StreamOutput.RasterizedStream);
    for (UINT i = 0; i < desc.StreamOutput.NumEntries && desc.StreamOutput.pSODeclaration; ++i) {
        const auto& e = desc.StreamOutput.pSODeclaration[i];
        h.feedPod(e.Stream);
        h.feedCString(e.SemanticName);
        h.feedPod(e.SemanticIndex);
        h.feedPod(e.StartComponent);
        h.feedPod(e.ComponentCount);
        h.feedPod(e.OutputSlot);
    }
    for (UINT i = 0; i < desc.StreamOutput.NumStrides && desc.StreamOutput.pBufferStrides; ++i) {
        h.feedPod(desc.StreamOutput.pBufferStrides[i]);
    }

    hashBlendState(h, desc.BlendState);
    h.feedU32(desc.SampleMask);
    hashRasterizerState(h, desc.RasterizerState);
    hashDepthStencilState(h, desc.DepthStencilState);

    h.feedU32(desc.InputLayout.NumElements);
    if (desc.InputLayout.pInputElementDescs) {
        for (UINT i = 0; i < desc.InputLayout.NumElements; ++i) {
            const auto& el = desc.InputLayout.pInputElementDescs[i];
            h.feedCString(el.SemanticName);
            h.feedU32(el.SemanticIndex);
            h.feedPod(el.Format);
            h.feedU32(el.InputSlot);
            h.feedU32(el.AlignedByteOffset);
            h.feedPod(el.InputSlotClass);
            h.feedU32(el.InstanceDataStepRate);
        }
    }

    h.feedPod(desc.IBStripCutValue);
    h.feedPod(desc.PrimitiveTopologyType);
    h.feedU32(desc.NumRenderTargets);
    for (UINT i = 0; i < 8u; ++i) {
        h.feedPod(desc.RTVFormats[i]);
    }
    h.feedPod(desc.DSVFormat);
    h.feedPod(desc.SampleDesc);
    h.feedU32(desc.NodeMask);
    h.feedPod(desc.Flags);

    return h.finish();
}

Key128 computeComputePsoKey(const D3D12_COMPUTE_PIPELINE_STATE_DESC& desc,
                            const void* rootSigId,
                            size_t rootSigIdLen,
                            uint32_t variantTag) {
    Hasher128 h;
    h.feedCString("DX12MC_CPSO_V1");
    h.feedU32(variantTag);

    h.feedU64(static_cast<uint64_t>(rootSigIdLen));
    if (rootSigId && rootSigIdLen > 0) h.feed(rootSigId, rootSigIdLen);

    hashShaderBytecode(h, desc.CS);
    h.feedU32(desc.NodeMask);
    h.feedPod(desc.Flags);
    return h.finish();
}

Key128 computePipelineStreamKey(const D3D12_PIPELINE_STATE_STREAM_DESC& streamDesc,
                                const void* rootSigId,
                                size_t rootSigIdLen,
                                uint32_t variantTag) {
    Hasher128 h;
    h.feedCString("DX12MC_SPSO_V1");
    h.feedU32(variantTag);

    h.feedU64(static_cast<uint64_t>(rootSigIdLen));
    if (rootSigId && rootSigIdLen > 0) h.feed(rootSigId, rootSigIdLen);

    h.feedU64(static_cast<uint64_t>(streamDesc.SizeInBytes));
    if (!streamDesc.pPipelineStateSubobjectStream || streamDesc.SizeInBytes == 0) {
        return h.finish();
    }

    const uint8_t* base = static_cast<const uint8_t*>(streamDesc.pPipelineStateSubobjectStream);
    const size_t total = streamDesc.SizeInBytes;
    size_t offset = 0;

    while (offset + sizeof(D3D12_PIPELINE_STATE_SUBOBJECT_TYPE) <= total) {
        D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type{};
        std::memcpy(&type, base + offset, sizeof(type));
        h.feedU32(static_cast<uint32_t>(type));

        bool ok = false;
        switch (type) {
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_ROOT_SIGNATURE: {
                ID3D12RootSignature* rs = nullptr;
                ok = readStreamSubobject(base, total, offset, rs);
                // Pointer value is unstable across launches; rely on rootSigId instead.
                h.feedU32(rs ? 1u : 0u);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_VS:
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_PS:
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DS:
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_HS:
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_GS:
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_CS:
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_AS:
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_MS: {
                D3D12_SHADER_BYTECODE bc{};
                ok = readStreamSubobject(base, total, offset, bc);
                if (ok) hashShaderBytecode(h, bc);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_STREAM_OUTPUT: {
                D3D12_STREAM_OUTPUT_DESC so{};
                ok = readStreamSubobject(base, total, offset, so);
                if (ok) hashStreamOutputDesc(h, so);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_BLEND: {
                D3D12_BLEND_DESC b{};
                ok = readStreamSubobject(base, total, offset, b);
                if (ok) hashBlendState(h, b);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_SAMPLE_MASK: {
                UINT mask = 0;
                ok = readStreamSubobject(base, total, offset, mask);
                if (ok) h.feedU32(mask);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_RASTERIZER: {
                D3D12_RASTERIZER_DESC r{};
                ok = readStreamSubobject(base, total, offset, r);
                if (ok) hashRasterizerState(h, r);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL: {
                D3D12_DEPTH_STENCIL_DESC ds{};
                ok = readStreamSubobject(base, total, offset, ds);
                if (ok) hashDepthStencilState(h, ds);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL1: {
                D3D12_DEPTH_STENCIL_DESC1 ds1{};
                ok = readStreamSubobject(base, total, offset, ds1);
                if (ok) {
                    D3D12_DEPTH_STENCIL_DESC ds0{};
                    std::memcpy(&ds0, &ds1, sizeof(ds0));
                    hashDepthStencilState(h, ds0);
                    h.feedI32(static_cast<int32_t>(ds1.DepthBoundsTestEnable));
                }
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_INPUT_LAYOUT: {
                D3D12_INPUT_LAYOUT_DESC il{};
                ok = readStreamSubobject(base, total, offset, il);
                if (ok) hashInputLayoutDesc(h, il);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_IB_STRIP_CUT_VALUE: {
                D3D12_INDEX_BUFFER_STRIP_CUT_VALUE v{};
                ok = readStreamSubobject(base, total, offset, v);
                if (ok) h.feedPod(v);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_PRIMITIVE_TOPOLOGY: {
                D3D12_PRIMITIVE_TOPOLOGY_TYPE v{};
                ok = readStreamSubobject(base, total, offset, v);
                if (ok) h.feedPod(v);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_RENDER_TARGET_FORMATS: {
                D3D12_RT_FORMAT_ARRAY rtf{};
                ok = readStreamSubobject(base, total, offset, rtf);
                if (ok) {
                    h.feedU32(rtf.NumRenderTargets);
                    for (UINT i = 0; i < 8u; ++i) {
                        h.feedPod(rtf.RTFormats[i]);
                    }
                }
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL_FORMAT: {
                DXGI_FORMAT fmt{};
                ok = readStreamSubobject(base, total, offset, fmt);
                if (ok) h.feedPod(fmt);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_SAMPLE_DESC: {
                DXGI_SAMPLE_DESC sd{};
                ok = readStreamSubobject(base, total, offset, sd);
                if (ok) h.feedPod(sd);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_NODE_MASK: {
                UINT nodeMask = 0;
                ok = readStreamSubobject(base, total, offset, nodeMask);
                if (ok) h.feedU32(nodeMask);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_CACHED_PSO: {
                D3D12_CACHED_PIPELINE_STATE cached{};
                ok = readStreamSubobject(base, total, offset, cached);
                // Ignore cached blob pointer; PipelineLibrary owns caching.
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_FLAGS: {
                D3D12_PIPELINE_STATE_FLAGS flags{};
                ok = readStreamSubobject(base, total, offset, flags);
                if (ok) h.feedPod(flags);
                break;
            }
            case D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_VIEW_INSTANCING: {
                D3D12_VIEW_INSTANCING_DESC vi{};
                ok = readStreamSubobject(base, total, offset, vi);
                if (ok) {
                    h.feedU32(vi.ViewInstanceCount);
                    h.feedPod(vi.Flags);
                    if (vi.pViewInstanceLocations) {
                        for (UINT i = 0; i < vi.ViewInstanceCount; ++i) {
                            h.feedPod(vi.pViewInstanceLocations[i]);
                        }
                    }
                }
                break;
            }
            default:
                // Unknown subobject type: cannot determine stride safely.
                ok = false;
                break;
        }
        if (!ok) {
            break;
        }
    }

    return h.finish();
}

}  // namespace dx12mc::psocache
