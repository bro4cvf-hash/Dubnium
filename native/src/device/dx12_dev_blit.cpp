#include "dx12_device_internal.h"
#include "dx12_device_shaders.h"
#include "dx12_blit_fsr1_shader.h"

namespace dx12mc {
using namespace dev;

// ---------------------------------------------------------------------------
// P22: Blit 管线（全屏四边形，绕过 CopyTextureRegion 格式不兼容）
// ---------------------------------------------------------------------------
namespace {

// 上采样全局配置（由 Java 侧 dx12SetUpscaleParams 写入，渲染线程读取）。
static int gBlitUpscaleMode = 0;
static float gBlitUpscaleSharpness = 0.0f;

}  // namespace

void setBlitUpscaleParams(int mode, float sharpness) {
    gBlitUpscaleMode = mode == 2 ? 2 : (mode == 1 ? 1 : 0);
    gBlitUpscaleSharpness = sharpness < 0.0f ? 0.0f : (sharpness > 1.0f ? 1.0f : sharpness);
}

void getBlitUpscaleParams(int& mode, float& sharpness) {
    mode = gBlitUpscaleMode;
    sharpness = gBlitUpscaleSharpness;
}

void initBlitPipeline(std::string& err) {
    if (!ensureDevice(err)) return;
    if (gCtx.blitPipeline) return;  // 已初始化

    auto bp = std::make_unique<BlitPipeline>();

    ComPtr<ID3D12RootSignature> rootSig;
    {
        // 单个 descriptor table：SRV(t0) + static sampler(s0)
        D3D12_DESCRIPTOR_RANGE srvRange{};
        srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        srvRange.NumDescriptors = 1;
        srvRange.BaseShaderRegister = 0;
        srvRange.RegisterSpace = 0;
        srvRange.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;

        D3D12_DESCRIPTOR_RANGE ranges[] = { srvRange };

        D3D12_ROOT_DESCRIPTOR_TABLE table{};
        table.NumDescriptorRanges = 1;
        table.pDescriptorRanges = ranges;

        D3D12_ROOT_PARAMETER params[2] = {};
        params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[0].DescriptorTable = table;
        params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

        // b0：上采样参数（sharpness, invSrcW, invSrcH, invDstW, invDstH, srcW, srcH, dstW）
        params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        params[1].Constants.ShaderRegister = 0;
        params[1].Constants.RegisterSpace = 0;
        params[1].Constants.Num32BitValues = 8;
        params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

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
        rsDesc.NumParameters = 2;
        rsDesc.pParameters = params;
        rsDesc.NumStaticSamplers = 1;
        rsDesc.pStaticSamplers = &staticSam;
        rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

        ComPtr<ID3DBlob> rsBlob, rsErr;
        HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
            &rsBlob, &rsErr);
        if (FAILED(hr)) {
            err = "initBlitPipeline: SerializeRootSignature hr=0x" + hrText(hr);
            return;
        }
        hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
            rsBlob->GetBufferSize(), IID_PPV_ARGS(&rootSig));
        if (FAILED(hr)) {
            err = "initBlitPipeline: CreateRootSignature hr=0x" + hrText(hr);
            return;
        }
    }

    // 编译 VS / PS（双线性 + CAS 锐化 + FSR 1.0 EASU/RCAS）
    ComPtr<ID3DBlob> vsBlob, psBlob, sharpenBlob, easuBlob, rcasBlob;
    std::vector<uint8_t> vsBytes(kBlitVS, kBlitVS + sizeof(kBlitVS));
    std::vector<uint8_t> psBytes(kBlitPS, kBlitPS + sizeof(kBlitPS));
    std::vector<uint8_t> sharpenBytes(kBlitSharpenPS, kBlitSharpenPS + sizeof(kBlitSharpenPS));
    std::vector<uint8_t> easuBytes(kBlitFsrEasuPS, kBlitFsrEasuPS + sizeof(kBlitFsrEasuPS));
    std::vector<uint8_t> rcasBytes(kBlitFsrRcasPS, kBlitFsrRcasPS + sizeof(kBlitFsrRcasPS));
    if (!dev::compileShaderBytecode(vsBytes, "blit_vs", "vs_5_1", vsBlob, err)) return;
    if (!dev::compileShaderBytecode(psBytes, "blit_ps", "ps_5_1", psBlob, err)) return;
    if (!dev::compileShaderBytecode(sharpenBytes, "blit_sharpen_ps", "ps_5_1", sharpenBlob, err)) return;
    if (!dev::compileShaderBytecode(easuBytes, "blit_fsr1_easu_ps", "ps_5_1", easuBlob, err)) return;
    if (!dev::compileShaderBytecode(rcasBytes, "blit_fsr1_rcas_ps", "ps_5_1", rcasBlob, err)) return;

    // 创建 PSO（同一份状态，仅 PS 不同）
    ComPtr<ID3D12PipelineState> pso, psoSharpen, psoFsrEasu, psoFsrRcas;
    auto createBlitPso = [&](ID3DBlob* ps, const char* label,
                             ComPtr<ID3D12PipelineState>& out) -> bool {
        D3D12_INPUT_ELEMENT_DESC ie[2] = {};
        ie[0].SemanticName = "POSITION";
        ie[0].SemanticIndex = 0;
        ie[0].Format = DXGI_FORMAT_R32G32_FLOAT;
        ie[0].InputSlot = 0;
        ie[0].AlignedByteOffset = 0;
        ie[0].InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;
        ie[0].InstanceDataStepRate = 0;

        ie[1].SemanticName = "TEXCOORD";
        ie[1].SemanticIndex = 0;
        ie[1].Format = DXGI_FORMAT_R32G32_FLOAT;
        ie[1].InputSlot = 0;
        ie[1].AlignedByteOffset = 8;
        ie[1].InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;
        ie[1].InstanceDataStepRate = 0;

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
        rasterDesc.CullMode = D3D12_CULL_MODE_NONE;   // 全屏 quad，无背面剔除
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
        psoDesc.pRootSignature = rootSig.Get();
        psoDesc.VS = { vsBlob->GetBufferPointer(), vsBlob->GetBufferSize() };
        psoDesc.PS = { ps->GetBufferPointer(), ps->GetBufferSize() };
        psoDesc.InputLayout = { ie, 2 };
        psoDesc.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
        psoDesc.NumRenderTargets = 1;
        psoDesc.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;  // 匹配 backbuffer
        psoDesc.DSVFormat = DXGI_FORMAT_UNKNOWN;
        psoDesc.SampleDesc.Count = 1;
        psoDesc.SampleMask = UINT_MAX;   // P25 fix：漏设 SampleMask → 0 → sample-mask 测试
                                          // 丢弃所有片元（dx12-native.log 632 行 WARNING）
        psoDesc.BlendState = blendDesc;
        psoDesc.RasterizerState = rasterDesc;
        psoDesc.DepthStencilState = dsDesc;
        psoDesc.Flags = D3D12_PIPELINE_STATE_FLAGS(0);

        uint32_t blitVariant = 0u;
        if (std::strcmp(label, "sharpen") == 0) blitVariant = 1u;
        else if (std::strcmp(label, "fsr1_easu") == 0) blitVariant = 2u;
        else if (std::strcmp(label, "fsr1_rcas") == 0) blitVariant = 3u;
        static const char kBlitRsId[] = "dx12_blit_v2";
        const psocache::Key128 blitKey = psocache::computeGraphicsPsoKey(
            psoDesc, kBlitRsId, sizeof(kBlitRsId) - 1, blitVariant);
        HRESULT hr = psocache::getOrCreateGraphicsPso(
            gCtx.device.Get(), blitKey, psoDesc, IID_PPV_ARGS(&out));
        if (FAILED(hr)) {
            err = std::string("initBlitPipeline: CreateGraphicsPipelineState(") + label
                + ") hr=0x" + hrText(hr);
            return false;
        }
        return true;
    };
    if (!createBlitPso(psBlob.Get(), "linear", pso)) return;
    if (!createBlitPso(sharpenBlob.Get(), "sharpen", psoSharpen)) return;
    if (!createBlitPso(easuBlob.Get(), "fsr1_easu", psoFsrEasu)) return;
    if (!createBlitPso(rcasBlob.Get(), "fsr1_rcas", psoFsrRcas)) return;

    // 顶点缓冲：4 顶点，R32G32(position) + R32G32(texcoord)，upload heap
    {
        struct Vertex { float x, y; float u, v; };
        Vertex verts[4] = {
            {-1.0f, -1.0f, 0.0f, 1.0f},   // bottom-left
            { 1.0f, -1.0f, 1.0f, 1.0f},   // bottom-right
            {-1.0f,  1.0f, 0.0f, 0.0f},   // top-left
            { 1.0f,  1.0f, 1.0f, 0.0f},   // top-right
        };
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_UPLOAD;
        hp.CPUPageProperty = D3D12_CPU_PAGE_PROPERTY_UNKNOWN;
        hp.MemoryPoolPreference = D3D12_MEMORY_POOL_UNKNOWN;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        rd.Width = sizeof(verts);
        rd.Height = 1;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.SampleDesc.Count = 1;
        rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &rd, D3D12_RESOURCE_STATE_GENERIC_READ, nullptr,
            IID_PPV_ARGS(&bp->vertBuf));
        if (FAILED(hr)) { err = "initBlitPipeline: vertBuf create hr=0x" + hrText(hr); return; }
        void* p = nullptr;
        hr = bp->vertBuf->Map(0, nullptr, &p);
        if (SUCCEEDED(hr) && p) {
            std::memcpy(p, verts, sizeof(verts));
            bp->vertBuf->Unmap(0, nullptr);
        }
        bp->vbView.BufferLocation = bp->vertBuf->GetGPUVirtualAddress();
        bp->vbView.SizeInBytes = sizeof(verts);
        bp->vbView.StrideInBytes = sizeof(Vertex);
    }

    // 索引缓冲：2 个三角形（顺时针，CullMode=NONE，顺序无关）
    {
        uint16_t idxs[6] = {0, 1, 2, 1, 3, 2};
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_UPLOAD;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        rd.Width = sizeof(idxs);
        rd.Height = 1; rd.DepthOrArraySize = 1; rd.MipLevels = 1;
        rd.SampleDesc.Count = 1; rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &rd, D3D12_RESOURCE_STATE_GENERIC_READ, nullptr,
            IID_PPV_ARGS(&bp->idxBuf));
        if (FAILED(hr)) { err = "initBlitPipeline: idxBuf create hr=0x" + hrText(hr); return; }
        void* p = nullptr;
        hr = bp->idxBuf->Map(0, nullptr, &p);
        if (SUCCEEDED(hr) && p) {
            std::memcpy(p, idxs, sizeof(idxs));
            bp->idxBuf->Unmap(0, nullptr);
        }
        bp->ibView.BufferLocation = bp->idxBuf->GetGPUVirtualAddress();
        bp->ibView.SizeInBytes = sizeof(idxs);
        bp->ibView.Format = DXGI_FORMAT_R16_UINT;
    }

    bp->rootSig = rootSig;
    bp->pso = pso;
    bp->psoSharpen = psoSharpen;
    bp->psoFsrEasu = psoFsrEasu;
    bp->psoFsrRcas = psoFsrRcas;
    gCtx.blitPipeline = std::move(bp);
    dbgLog("initBlitPipeline: done rootSig=%p pso=%p psoSharpen=%p easu=%p rcas=%p",
        (void*)rootSig.Get(), (void*)pso.Get(), (void*)psoSharpen.Get(),
        (void*)psoFsrEasu.Get(), (void*)psoFsrRcas.Get());
}

const BlitPipeline* getBlitPipeline() {
    return gCtx.blitPipeline.get();
}

bool blitDrawUpscale(CommandContext* ctx, const BlitPipeline* bp,
    ID3D12GraphicsCommandList* cmd, Dx12Object* srcTex, ID3D12Resource* rawSrc,
    D3D12_CPU_DESCRIPTOR_HANDLE dstRtv, UINT dstW, UINT dstH,
    bool allowCustomUpscale, int upscaleMode, float upscaleSharpness,
    std::string& err) {
    return blitDrawUpscaleImpl(ctx, gCtx.device.Get(), bp, cmd, srcTex, rawSrc,
        dstRtv, dstW, dstH, allowCustomUpscale, upscaleMode, upscaleSharpness, err);
}

}  // namespace dx12mc
