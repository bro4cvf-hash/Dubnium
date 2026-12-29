#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

static bool buildGraphicsPsoVariant(
    const PipelineDesc& desc,
    ID3D12RootSignature* rootSig,
    const std::string& gfxRsKey,
    ID3DBlob* vsBlob,
    ID3DBlob* psBlob,
    const std::vector<uint8_t>& vsBytes,
    const std::vector<uint8_t>& psBytes,
    const std::vector<D3D12_INPUT_ELEMENT_DESC>& inputLayout,
    const D3D12_BLEND_DESC& blend,
    const D3D12_RASTERIZER_DESC& rs,
    int numRT,
    DXGI_FORMAT dsvFormat,
    bool depthEnable,
    D3D12_DEPTH_WRITE_MASK depthWrite,
    D3D12_COMPARISON_FUNC depthFunc,
    ComPtr<ID3D12PipelineState>& out,
    std::string& e) {
    // P19：DX12_DBG_DISABLE_DEPTH=1 时强制关闭深度测试，用于排查黑屏是否由深度配置错误导致。
    static bool forceNoDepth = []() -> bool {
        const char* v = std::getenv("DX12_DBG_DISABLE_DEPTH");
        return v && *v;
    }();
    D3D12_DEPTH_STENCIL_DESC ds{};
    ds.DepthEnable = depthEnable && !forceNoDepth;
    if (forceNoDepth && depthEnable) {
        dbgLog("buildPso: depth test forcibly DISABLED (DX12_DBG_DISABLE_DEPTH=1)");
    }
    ds.DepthWriteMask = depthWrite;
    ds.DepthFunc = depthFunc;
    ds.StencilEnable = FALSE;
    ds.StencilReadMask = D3D12_DEFAULT_STENCIL_READ_MASK;
    ds.StencilWriteMask = D3D12_DEFAULT_STENCIL_WRITE_MASK;

    D3D12_GRAPHICS_PIPELINE_STATE_DESC pso{};
    pso.pRootSignature = rootSig;
    pso.VS.pShaderBytecode = vsBlob->GetBufferPointer();
    pso.VS.BytecodeLength = vsBlob->GetBufferSize();
    pso.PS.pShaderBytecode = psBlob->GetBufferPointer();
    pso.PS.BytecodeLength = psBlob->GetBufferSize();
    pso.InputLayout.NumElements = (UINT)inputLayout.size();
    pso.InputLayout.pInputElementDescs =
        inputLayout.empty() ? nullptr : inputLayout.data();
    pso.BlendState = blend;
    pso.RasterizerState = rs;
    pso.DepthStencilState = ds;
    pso.PrimitiveTopologyType = toTopologyType(desc.topology);
    pso.NumRenderTargets = (UINT)numRT;
    for (int i = 0; i < desc.colorCount; ++i) {
        const PipelineDesc::ColorTarget& ct = desc.colorTargets[i];
        pso.RTVFormats[i] = ct.format < 0 ? DXGI_FORMAT_UNKNOWN
                                          : toDxgiFormat(ct.format);
    }
    pso.DSVFormat = dsvFormat;
    pso.SampleDesc.Count = 1;
    pso.SampleDesc.Quality = 0;
    pso.SampleMask = UINT_MAX;
    // 诊断：打印 PSO 关键字段（仅 DEBUG 级别输出，避免 PSO 创建时 stderr/disk fflush 停顿）
    if (getLogLevel() >= 3) {
        std::string descInfo =
            "inputElements=" + std::to_string(inputLayout.size()) +
            " numRT=" + std::to_string(numRT) +
            " colorCount=" + std::to_string(desc.colorCount) +
            " topology=" + std::to_string((int)desc.topology) +
            " hasDepth=" + std::to_string(desc.hasDepth) +
            " dsv=" + std::to_string((int)dsvFormat);
        for (int i = 0; i < desc.colorCount; ++i) {
            descInfo += " rt" + std::to_string(i) + "=" + std::to_string((int)pso.RTVFormats[i]);
        }
        dbgLog("createGraphicsPipeline: PSO=[%s]\n", descInfo.c_str());
        std::string vsStr((const char*)vsBytes.data(), vsBytes.size());
        std::string psStr((const char*)psBytes.data(), psBytes.size());
        int vsLen = std::min((int)vsStr.size(), 400);
        int psLen = std::min((int)psStr.size(), 400);
        dbgLog("createGraphicsPipeline: vs(%zuB)=[%.*s...]\nps(%zuB)=[%.*s...]",
            vsBytes.size(), vsLen, vsStr.c_str(), psBytes.size(), psLen, psStr.c_str());
        char buf[512];
        snprintf(buf, sizeof(buf),
            "  pso_fields: rootSig=%p vsPtr=%p vsSize=%u psPtr=%p psSize=%u "
            "inputElts=%u rtCount=%u dsvFmt=%d topType=%d "
            "blendIndep=%d depthEnable=%d depthWrite=%d depthFunc=%d",
            (void*)pso.pRootSignature,
            (void*)pso.VS.pShaderBytecode, (UINT)pso.VS.BytecodeLength,
            (void*)pso.PS.pShaderBytecode, (UINT)pso.PS.BytecodeLength,
            (UINT)pso.InputLayout.NumElements,
            (UINT)pso.NumRenderTargets, (int)pso.DSVFormat,
            (int)pso.PrimitiveTopologyType,
            (int)pso.BlendState.IndependentBlendEnable,
            (int)pso.DepthStencilState.DepthEnable,
            (int)pso.DepthStencilState.DepthWriteMask,
            (int)pso.DepthStencilState.DepthFunc);
        dbgLog(buf);
        // 打印每个输入元素的完整描述
        for (UINT i = 0; i < pso.InputLayout.NumElements; ++i) {
            const D3D12_INPUT_ELEMENT_DESC& ie = inputLayout[i];
            snprintf(buf, sizeof(buf),
                "  inputEl[%u]: fmt=%d slot=%u offset=%u class=%u step=%u semantic=%s",
                i, (int)ie.Format, ie.InputSlot, ie.AlignedByteOffset,
                ie.InputSlotClass, ie.InstanceDataStepRate,
                ie.SemanticName);
            dbgLog(buf);
        }
    }
    const uint32_t variantTag = (dsvFormat == DXGI_FORMAT_UNKNOWN) ? 1u : 0u;
    const psocache::Key128 psoKey = psocache::computeGraphicsPsoKey(
        pso, gfxRsKey.data(), gfxRsKey.size(), variantTag);
    HRESULT h = psocache::getOrCreateGraphicsPso(
        gCtx.device.Get(), psoKey, pso, IID_PPV_ARGS(&out));
    if (h == E_INVALIDARG && !vsBytes.empty() && !psBytes.empty()) {
        // Fallback to native SM 6.0 DXIL via dxcompiler.dll when FXC ps_5_1 emits DXBC rejected by the driver.
        std::vector<uint8_t> vsDxil, psDxil;
        std::string dxcErr;
        if (compileShaderDxil(vsBytes, "vertex", L"vs_6_0", vsDxil, dxcErr)
            && compileShaderDxil(psBytes, "fragment", L"ps_6_0", psDxil, dxcErr)) {
            D3D12_GRAPHICS_PIPELINE_STATE_DESC dxilDesc = pso;
            dxilDesc.VS.pShaderBytecode = vsDxil.data();
            dxilDesc.VS.BytecodeLength = vsDxil.size();
            dxilDesc.PS.pShaderBytecode = psDxil.data();
            dxilDesc.PS.BytecodeLength = psDxil.size();
            HRESULT dh = gCtx.device->CreateGraphicsPipelineState(&dxilDesc, IID_PPV_ARGS(&out));
            dbgLog("  CreateGraphicsPipelineState SM 6.0 DXIL fallback: vs=%zu ps=%zu hr=0x%08X",
                vsDxil.size(), psDxil.size(), (unsigned)dh);
            if (SUCCEEDED(dh)) {
                return true;
            }
            h = dh;
        }
    }
    if (FAILED(h)) {
        e = "createGraphicsPipeline: CreateGraphicsPipelineState hr=" + hrText(h);
        dbgLog("  CreateGraphicsPipelineState FAILED: %s (dsv=%d numRT=%d rt0=%d inputElts=%u)",
            e.c_str(), (int)pso.DSVFormat, (int)pso.NumRenderTargets,
            (int)pso.RTVFormats[0], (UINT)pso.InputLayout.NumElements);
        {
            std::string bStr;
            for (const auto& b : desc.bindings) {
                bStr += " (t=" + std::to_string((int)b.type) + ",r=" + std::to_string((int)b.reg) + ")";
            }
            dbgLog("  desc.bindings[%zu]:%s", desc.bindings.size(), bStr.c_str());
            for (const char* tag : { "VS", "PS" }) {
                const auto& bytes = (tag[0] == 'V') ? vsBytes : psBytes;
                std::string s(reinterpret_cast<const char*>(bytes.data()), bytes.size());
                size_t p = 0;
                int shown = 0;
                while (p < s.size() && shown < 48) {
                    size_t nl = s.find('\n', p);
                    if (nl == std::string::npos) nl = s.size();
                    std::string line = s.substr(p, nl - p);
                    if (line.find("register(") != std::string::npos
                        || line.find("SPIRV_Cross_Input") != std::string::npos
                        || line.find("SPIRV_Cross_Output") != std::string::npos) {
                        dbgLog("  %s: %s", tag, line.c_str());
                        ++shown;
                    }
                    p = nl + 1;
                }
            }
            for (UINT i = 0; i < pso.InputLayout.NumElements; ++i) {
                const auto& ie = inputLayout[i];
                dbgLog("  IL[%u]: %s%u fmt=%d slot=%u off=%u", i, ie.SemanticName, ie.SemanticIndex,
                    (int)ie.Format, ie.InputSlot, ie.AlignedByteOffset);
            }
            dbgLog("  pso: vsB=%zu psB=%zu top=%d fill=%d cull=%d dEn=%d dW=%d dFn=%d bias=%d slope=%.3f",
                (size_t)pso.VS.BytecodeLength, (size_t)pso.PS.BytecodeLength,
                (int)pso.PrimitiveTopologyType, (int)rs.FillMode, (int)rs.CullMode,
                (int)ds.DepthEnable, (int)ds.DepthWriteMask, (int)ds.DepthFunc,
                (int)rs.DepthBias, (double)rs.SlopeScaledDepthBias);
            dbgLog("  blend: en=%d src=%d dst=%d op=%d srcA=%d dstA=%d opA=%d mask=%u rawMask=%d",
                (int)blend.RenderTarget[0].BlendEnable, (int)blend.RenderTarget[0].SrcBlend,
                (int)blend.RenderTarget[0].DestBlend, (int)blend.RenderTarget[0].BlendOp,
                (int)blend.RenderTarget[0].SrcBlendAlpha, (int)blend.RenderTarget[0].DestBlendAlpha,
                (int)blend.RenderTarget[0].BlendOpAlpha, (unsigned)blend.RenderTarget[0].RenderTargetWriteMask,
                (int)desc.colorTargets[0].writeMask);
        }
        dbgLog("  === D3D12 validation messages ===");
        if (gCtx.infoQueue) {
            UINT64 count = gCtx.infoQueue->GetNumStoredMessages();
            dbgLog("  InfoQueue stored=%llu", (unsigned long long)count);
            UINT64 start = count > 64 ? count - 64 : 0;
            for (UINT64 i = start; i < count; ++i) {
                SIZE_T len = 0;
                if (FAILED(gCtx.infoQueue->GetMessage((UINT)i, nullptr, &len))) continue;
                std::vector<char> buf(len > 0 ? len : 1);
                D3D12_MESSAGE* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
                if (SUCCEEDED(gCtx.infoQueue->GetMessage((UINT)i, msg, &len))) {
                    const char* sev = "?";
                    switch (msg->Severity) {
                        case D3D12_MESSAGE_SEVERITY_CORRUPTION: sev = "CORRUPTION"; break;
                        case D3D12_MESSAGE_SEVERITY_ERROR: sev = "ERROR"; break;
                        case D3D12_MESSAGE_SEVERITY_WARNING: sev = "WARNING"; break;
                        default: break;
                    }
                    dbgLog("  InfoQueue[%s] %s", sev, msg->pDescription ? msg->pDescription : "");
                }
            }
        }
        return false;
    }
    return true;
}

Dx12Pipeline* createGraphicsPipeline(const PipelineDesc& desc, std::string& err) {
    if (!ensureDevice(err)) return nullptr;

    std::vector<uint8_t> vsBytes = desc.vsBytes;
    std::vector<uint8_t> psBytes = desc.psBytes;
    // P7 诊断：打印前 2 个真实管线 HLSL（stderr 输出，帮助排查着色器数据流问题）
    {
        static int hlslDump = 0;
        if (hlslDump < 2) {
            ++hlslDump;
            std::string vsStr((const char*)vsBytes.data(), vsBytes.size());
            std::string psStr((const char*)psBytes.data(), psBytes.size());
            std::fprintf(stderr,
                "[dx12] === HLSL #%d vs (%zuB) ===\n%s\n"
                "[dx12] === HLSL #%d ps (%zuB) ===\n%s\n",
                hlslDump, vsBytes.size(), vsStr.c_str(),
                hlslDump, psBytes.size(), psStr.c_str());
        }
    }
    // 1) HLSL -> DXBC（vs_5_1 / ps_5_1，入口 main）
    ComPtr<ID3DBlob> vsBlob, psBlob;
    if (!compileShaderBytecode(vsBytes, "vertex", "vs_5_1", vsBlob, err)) return nullptr;
    if (!compileShaderBytecode(psBytes, "fragment", "ps_5_1", psBlob, err)) return nullptr;

    // 2) Root signature
    std::string gfxRsKey;
    ComPtr<ID3D12RootSignature> rootSig;
    if (!buildGraphicsRootSignature(desc, gfxRsKey, rootSig, err)) return nullptr;

    // 3) Input layout
    std::vector<D3D12_INPUT_ELEMENT_DESC> inputLayout;
    std::vector<std::string> semanticStore;
    UINT correctedStride = 0;
    buildGraphicsInputLayout(desc, inputLayout, semanticStore, correctedStride);

    // 4) PSO 共享状态：混合 + 光栅化
    D3D12_BLEND_DESC blend{};
    blend.AlphaToCoverageEnable = FALSE;
    blend.IndependentBlendEnable = TRUE;
    int numRT = 0;
    for (int i = 0; i < desc.colorCount; ++i) {
        const PipelineDesc::ColorTarget& ct = desc.colorTargets[i];
        if (ct.format < 0) continue;  // 未使用槽位
        numRT = i + 1;
        D3D12_RENDER_TARGET_BLEND_DESC& rt = blend.RenderTarget[i];
        rt.BlendEnable = ct.blendEnabled;
        rt.LogicOpEnable = FALSE;
        rt.SrcBlend = toD3d12BlendFactor(ct.srcColor);
        rt.DestBlend = toD3d12BlendFactor(ct.dstColor);
        rt.BlendOp = toD3d12BlendOp(ct.colorOp);
        rt.SrcBlendAlpha = toD3d12BlendFactor(ct.srcAlpha);
        rt.DestBlendAlpha = toD3d12BlendFactor(ct.dstAlpha);
        rt.BlendOpAlpha = toD3d12BlendOp(ct.alphaOp);
        rt.LogicOp = D3D12_LOGIC_OP_NOOP;
        rt.RenderTargetWriteMask = static_cast<UINT8>(ct.writeMask & 0x0F);  // D3D12 rejects bits > 0x0F (e.g. 0xFF) with E_INVALIDARG
    }

    D3D12_RASTERIZER_DESC rs{};
    rs.FillMode = (desc.polygonMode == 1) ? D3D12_FILL_MODE_WIREFRAME : D3D12_FILL_MODE_SOLID;
    rs.CullMode = desc.cullEnabled ? D3D12_CULL_MODE_BACK : D3D12_CULL_MODE_NONE;
    // MC 前端为逆时针（官方 Vulkan frontFace=CCW），D3D12 默认按顺时针判定，需翻转。
    rs.FrontCounterClockwise = TRUE;
    rs.DepthBias = static_cast<INT>(desc.depthBiasConstant);
    rs.DepthBiasClamp = 0.0f;
    rs.SlopeScaledDepthBias = desc.depthBiasScaleFactor;
    rs.DepthClipEnable = TRUE;
    rs.MultisampleEnable = FALSE;
    rs.AntialiasedLineEnable = FALSE;
    rs.ForcedSampleCount = 0;
    rs.ConservativeRaster = D3D12_CONSERVATIVE_RASTERIZATION_MODE_OFF;

    // 5) 双 PSO：withDepth 总是创建（DSV=D32_FLOAT，镜像官方 depthAttachmentFormat=126）；
    //    仅当管线无深度状态时再创建 withoutDepth（DSV=UNKNOWN，无深度附件）。
    auto pipeline = std::make_unique<Dx12Pipeline>();
    pipeline->rootSignature = rootSig;
    pipeline->topology = desc.topology;

    // 记录 per-slot 修正 stride，供 setVertexBuffer 覆盖 Java 传入的错误值。
    for (const auto& ie : inputLayout) {
        int slot = (int)ie.InputSlot;
        if (!pipeline->vertexStrides.count(slot) || correctedStride > pipeline->vertexStrides[slot])
            pipeline->vertexStrides[slot] = correctedStride;
        if (slot >= 0 && slot < 16) {
            if (!pipeline->hasVertexStride[slot] || correctedStride > pipeline->vertexStrideFlat[slot]) {
                pipeline->vertexStrideFlat[slot] = correctedStride;
                pipeline->hasVertexStride[slot] = true;
            }
        }
    }

    D3D12_DEPTH_WRITE_MASK depthWrite = (desc.hasDepth && desc.depthWrite)
        ? D3D12_DEPTH_WRITE_MASK_ALL : D3D12_DEPTH_WRITE_MASK_ZERO;

    // 始终同时创建两个 PSO：withDepth（DSV=D32_FLOAT）和
    // withoutDepth（DSV=UNKNOWN，depthEnable=false），以支持运行时 hasDepth 与
    // 编译时 desc.hasDepth 不一致的场景（如 pipeline/gui 编译时无深度，但渲染
    // pass 请求 hasDepth=true）。
    // 关键：withDepth 的 depthEnable/depthFunc 必须跟随 desc.hasDepth，
    // 否则无深度管线（如 GUI）会被强制开启深度测试并拿到无效 depthFunc（如 8）→ 全黑。
    bool wDepthEnable = desc.hasDepth;
    D3D12_COMPARISON_FUNC wDepthFunc = desc.hasDepth
        ? toD3d12Compare((uint8_t)desc.depthCompareOp) : D3D12_COMPARISON_FUNC_ALWAYS;
    if (!buildGraphicsPsoVariant(desc, rootSig.Get(), gfxRsKey, vsBlob.Get(), psBlob.Get(),
            vsBytes, psBytes, inputLayout, blend, rs, numRT,
            DXGI_FORMAT_D32_FLOAT, wDepthEnable, depthWrite, wDepthFunc,
            pipeline->withDepth, err)) {
        return nullptr;
    }
    if (!buildGraphicsPsoVariant(desc, rootSig.Get(), gfxRsKey, vsBlob.Get(), psBlob.Get(),
            vsBytes, psBytes, inputLayout, blend, rs, numRT,
            DXGI_FORMAT_UNKNOWN, false, D3D12_DEPTH_WRITE_MASK_ZERO,
            D3D12_COMPARISON_FUNC_ALWAYS, pipeline->withoutDepth, err)) {
        return nullptr;
    }
    return pipeline.release();
}

void destroyPipeline(Dx12Pipeline* pipeline) {
    DBG_LOG_DEBUG("destroyPipeline: pso=%p", (void*)pipeline);
    delete pipeline;
    DBG_LOG_DEBUG("destroyPipeline: done");
}

}  // namespace dx12mc
