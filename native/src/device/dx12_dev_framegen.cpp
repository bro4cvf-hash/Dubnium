#include "dx12_device_internal.h"
#include "dx12_device_shaders.h"

// ---------------------------------------------------------------------------
// 图形增强：帧生成（自研帧间线性插值，非 NVIDIA DLSS-G）
// ---------------------------------------------------------------------------
//
// 原理：显卡每渲染一帧真实画面并 present 之后，再额外 present 一张由
// 「上一真实帧」与「当前真实帧」按权重混合出的插值帧，使显示器收到的帧数翻倍。
// DLSS-G 需要引擎提供运动矢量 + jitter 并由光流网络做像素级重投影；本模组没有
// 这些输入，因此这里是纯屏幕空间的线性插值：快速运动时会出现轻微重影，
// 插值权重可在视频设置中调节。
//
// 全部历史帧状态都只在渲染线程内维护（避免跨线程索引竞争）：
//   1. CopyResource: 真实 backbuffer → hist[write]
//   2. 全屏 quad 绘制 lerp(hist[read], hist[write], weight) → 新 backbuffer
//   3. present 新 backbuffer

namespace dx12mc::dev {

FrameGenResources gFrameGen;

// 释放历史纹理与 SRV 堆（先等 GPU 完成上一笔帧生成提交，避免 use-after-free）。
void fgReleaseHistory() {
    if (gFrameGen.ctx && gFrameGen.ctx->lastSubmitQueueFence > 0) {
        std::string e;
        if (!waitForQueueFenceValue(gFrameGen.ctx->lastSubmitQueueFence,
                5'000'000'000ULL, e)) {
            dbgLog("frameGen: wait before release FAILED: %s", e.c_str());
        }
    }
    gFrameGen.histTex[0].Reset();
    gFrameGen.histTex[1].Reset();
    gFrameGen.dummyMv.Reset();
    gFrameGen.srvHeap.Reset();
    for (auto& r : gFrameGen.boundMvRes) r = nullptr;
    gFrameGen.width = 0;
    gFrameGen.height = 0;
    gFrameGen.ready = false;
    gFrameGen.haveHistory = false;
    gFrameGen.writeIndex = 0;
    gFrameGen.filledIndex = 0;
}

// 根签名：table(hist t0,t1) + table(motion t2) + b0(8 x 32bit) + static sampler s0。
bool fgCreatePipeline(DXGI_FORMAT rtFormat, std::string& err) {
    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = 2;                       // t0/t1 = hist0/hist1
    srvRange.BaseShaderRegister = 0;
    srvRange.RegisterSpace = 0;
    srvRange.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;

    D3D12_ROOT_DESCRIPTOR_TABLE table{};
    table.NumDescriptorRanges = 1;
    table.pDescriptorRanges = &srvRange;

    D3D12_DESCRIPTOR_RANGE mvRange{};
    mvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    mvRange.NumDescriptors = 1;                        // t2 = 当前帧运动矢量
    mvRange.BaseShaderRegister = 2;
    mvRange.RegisterSpace = 0;
    mvRange.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;

    D3D12_ROOT_DESCRIPTOR_TABLE mvTable{};
    mvTable.NumDescriptorRanges = 1;
    mvTable.pDescriptorRanges = &mvRange;

    D3D12_ROOT_PARAMETER params[3] = {};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[0].DescriptorTable = table;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;
    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[1].DescriptorTable = mvTable;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;
    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[2].Constants.ShaderRegister = 0;
    params[2].Constants.RegisterSpace = 0;
    params[2].Constants.Num32BitValues = 8;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_STATIC_SAMPLER_DESC staticSam{};
    staticSam.Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    staticSam.AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    staticSam.AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    staticSam.AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    staticSam.MipLODBias = 0.0f;
    staticSam.MaxAnisotropy = 1;
    staticSam.ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    staticSam.BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    staticSam.MinLOD = 0.0f;
    staticSam.MaxLOD = D3D12_FLOAT32_MAX;
    staticSam.ShaderRegister = 0;
    staticSam.RegisterSpace = 0;
    staticSam.ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = 3;
    rsDesc.pParameters = params;
    rsDesc.NumStaticSamplers = 1;
    rsDesc.pStaticSamplers = &staticSam;
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

    ComPtr<ID3DBlob> rsBlob, rsErr;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
        &rsBlob, &rsErr);
    if (FAILED(hr)) {
        err = "frameGen: SerializeRootSignature hr=0x" + hrText(hr);
        return false;
    }
    hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
        rsBlob->GetBufferSize(), IID_PPV_ARGS(&gFrameGen.rootSig));
    if (FAILED(hr)) {
        err = "frameGen: CreateRootSignature hr=0x" + hrText(hr);
        return false;
    }

    // VS 复用 blit 的顶点输入布局（POSITION + TEXCOORD，即 kBlitVS）。
    std::vector<uint8_t> vsBytes(kBlitVS, kBlitVS + sizeof(kBlitVS));
    std::vector<uint8_t> psBytes(kFrameGenPS, kFrameGenPS + sizeof(kFrameGenPS));
    ComPtr<ID3DBlob> vsBlob, psBlob;
    if (!compileShaderBytecode(vsBytes, "framegen_vs", "vs_5_1", vsBlob, err)) return false;
    if (!compileShaderBytecode(psBytes, "framegen_ps", "ps_5_1", psBlob, err)) return false;

    D3D12_INPUT_ELEMENT_DESC ie[2] = {};
    ie[0].SemanticName = "POSITION";
    ie[0].Format = DXGI_FORMAT_R32G32_FLOAT;
    ie[0].InputSlot = 0;
    ie[0].AlignedByteOffset = 0;
    ie[0].InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;
    ie[1].SemanticName = "TEXCOORD";
    ie[1].Format = DXGI_FORMAT_R32G32_FLOAT;
    ie[1].InputSlot = 0;
    ie[1].AlignedByteOffset = 8;
    ie[1].InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;

    D3D12_RENDER_TARGET_BLEND_DESC rtBlend{};
    rtBlend.BlendEnable = FALSE;
    rtBlend.LogicOpEnable = FALSE;
    rtBlend.SrcBlend = D3D12_BLEND_ONE;
    rtBlend.DestBlend = D3D12_BLEND_ZERO;
    rtBlend.BlendOp = D3D12_BLEND_OP_ADD;
    rtBlend.SrcBlendAlpha = D3D12_BLEND_ONE;
    rtBlend.DestBlendAlpha = D3D12_BLEND_ZERO;
    rtBlend.BlendOpAlpha = D3D12_BLEND_OP_ADD;
    rtBlend.LogicOp = D3D12_LOGIC_OP_NOOP;
    rtBlend.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;

    D3D12_BLEND_DESC blendDesc{};
    blendDesc.AlphaToCoverageEnable = FALSE;
    blendDesc.IndependentBlendEnable = FALSE;
    blendDesc.RenderTarget[0] = rtBlend;

    D3D12_RASTERIZER_DESC rasterDesc{};
    rasterDesc.FillMode = D3D12_FILL_MODE_SOLID;
    rasterDesc.CullMode = D3D12_CULL_MODE_NONE;
    rasterDesc.FrontCounterClockwise = FALSE;
    rasterDesc.DepthBias = D3D12_DEFAULT_DEPTH_BIAS;
    rasterDesc.DepthBiasClamp = D3D12_DEFAULT_DEPTH_BIAS_CLAMP;
    rasterDesc.SlopeScaledDepthBias = D3D12_DEFAULT_SLOPE_SCALED_DEPTH_BIAS;
    rasterDesc.DepthClipEnable = TRUE;
    rasterDesc.MultisampleEnable = FALSE;
    rasterDesc.AntialiasedLineEnable = FALSE;

    D3D12_DEPTH_STENCIL_DESC dsDesc{};
    dsDesc.DepthEnable = FALSE;
    dsDesc.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
    dsDesc.StencilEnable = FALSE;

    D3D12_GRAPHICS_PIPELINE_STATE_DESC psoDesc{};
    psoDesc.pRootSignature = gFrameGen.rootSig.Get();
    psoDesc.VS = { vsBlob->GetBufferPointer(), vsBlob->GetBufferSize() };
    psoDesc.PS = { psBlob->GetBufferPointer(), psBlob->GetBufferSize() };
    psoDesc.InputLayout = { ie, 2 };
    psoDesc.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
    psoDesc.NumRenderTargets = 1;
    psoDesc.RTVFormats[0] = rtFormat;
    psoDesc.DSVFormat = DXGI_FORMAT_UNKNOWN;
    psoDesc.SampleDesc.Count = 1;
    psoDesc.SampleMask = UINT_MAX;
    psoDesc.BlendState = blendDesc;
    psoDesc.RasterizerState = rasterDesc;
    psoDesc.DepthStencilState = dsDesc;
    static const char kFgRsId[] = "dx12_framegen_v2";
    const psocache::Key128 fgKey = psocache::computeGraphicsPsoKey(
        psoDesc, kFgRsId, sizeof(kFgRsId) - 1, 0u);
    hr = psocache::getOrCreateGraphicsPso(
        gCtx.device.Get(), fgKey, psoDesc, IID_PPV_ARGS(&gFrameGen.pso));
    if (FAILED(hr)) {
        err = "frameGen: CreateGraphicsPipelineState hr=0x" + hrText(hr);
        return false;
    }
    return true;
}

// 确保历史纹理 / SRV / 管线与当前 surface 尺寸一致（尺寸变化时重建）。
bool fgEnsure(Dx12Surface* s, std::string& err) {
    if (!gCtx.device) { err = "frameGen: device not initialized"; return false; }
    if (gFrameGen.ready && gFrameGen.width == s->width &&
        gFrameGen.height == s->height && gFrameGen.format == s->format) {
        return true;
    }
    fgReleaseHistory();

    for (int i = 0; i < 2; ++i) {
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_DEFAULT;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        rd.Width = s->width;
        rd.Height = s->height;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.Format = s->format;
        rd.SampleDesc.Count = 1;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &rd, D3D12_RESOURCE_STATE_COMMON, nullptr,
            IID_PPV_ARGS(&gFrameGen.histTex[i]));
        if (FAILED(hr)) {
            err = "frameGen: create hist texture hr=0x" + hrText(hr);
            fgReleaseHistory();
            return false;
        }
    }

    {
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_DEFAULT;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        rd.Width = 1;
        rd.Height = 1;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.Format = DXGI_FORMAT_R16G16_FLOAT;
        rd.SampleDesc.Count = 1;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &rd, D3D12_RESOURCE_STATE_COMMON, nullptr,
            IID_PPV_ARGS(&gFrameGen.dummyMv));
        if (FAILED(hr)) {
            err = "frameGen: create dummy motion texture hr=0x" + hrText(hr);
            fgReleaseHistory();
            return false;
        }
    }

    D3D12_DESCRIPTOR_HEAP_DESC hd{};
    hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    hd.NumDescriptors = 2 + kCommandRingSize;  // hist0, hist1, per-slot MV
    hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
    HRESULT hr = gCtx.device->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gFrameGen.srvHeap));
    if (FAILED(hr)) {
        err = "frameGen: create srv heap hr=0x" + hrText(hr);
        fgReleaseHistory();
        return false;
    }
    const UINT inc = gCtx.device->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    D3D12_CPU_DESCRIPTOR_HANDLE cpu0 = gFrameGen.srvHeap->GetCPUDescriptorHandleForHeapStart();
    D3D12_GPU_DESCRIPTOR_HANDLE gpu0 = gFrameGen.srvHeap->GetGPUDescriptorHandleForHeapStart();
    for (UINT i = 0; i < 2 + kCommandRingSize; ++i) {
        gFrameGen.srvCpu[i] = cpu0;
        gFrameGen.srvCpu[i].ptr += (SIZE_T)i * inc;
        gFrameGen.srvGpu[i] = gpu0;
        gFrameGen.srvGpu[i].ptr += (UINT64)i * inc;
    }

    // 颜色 SRV 固定绑定 hist0→t0 / hist1→t1；运动矢量 SRV 按当前命令槽位取用，
    // 避免运行中覆盖 GPU 仍在读取的描述符。
    D3D12_SHADER_RESOURCE_VIEW_DESC sd{};
    sd.Format = s->format;
    sd.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    sd.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    sd.Texture2D.MipLevels = 1;
    gCtx.device->CreateShaderResourceView(gFrameGen.histTex[0].Get(), &sd, gFrameGen.srvCpu[0]);
    gCtx.device->CreateShaderResourceView(gFrameGen.histTex[1].Get(), &sd, gFrameGen.srvCpu[1]);

    D3D12_SHADER_RESOURCE_VIEW_DESC mvSd{};
    mvSd.Format = DXGI_FORMAT_R16G16_FLOAT;
    mvSd.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    mvSd.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    mvSd.Texture2D.MipLevels = 1;
    for (UINT i = 0; i < kCommandRingSize; ++i) {
        gCtx.device->CreateShaderResourceView(gFrameGen.dummyMv.Get(), &mvSd,
            gFrameGen.srvCpu[2 + i]);
        gFrameGen.boundMvRes[i] = gFrameGen.dummyMv.Get();
    }

    if (!gFrameGen.pso) {
        if (!fgCreatePipeline(s->format, err)) { fgReleaseHistory(); return false; }
    }
    if (!gFrameGen.ctx) {
        // 每真实帧最多 1 次捕获 + 5 张生成帧 + 1 张真实帧，用 16 路 ring 避免阻塞。
        gFrameGen.ctx = createCommandEncoderWithRing(kMaxCommandRing, err);
        if (!gFrameGen.ctx) { fgReleaseHistory(); return false; }
    }

    gFrameGen.width = s->width;
    gFrameGen.height = s->height;
    gFrameGen.format = s->format;
    gFrameGen.ready = true;
    gFrameGen.haveHistory = false;
    gFrameGen.writeIndex = 0;
    gFrameGen.filledIndex = 0;
    dbgLogInfo("frameGen: history ready %ux%u fmt=%d", s->width, s->height, (int)s->format);
    return true;
}

}  // namespace dx12mc::dev
