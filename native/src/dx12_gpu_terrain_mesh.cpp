// SM 6.5 Amplification + Mesh Shader (as_6_5 / ms_6_5 / ps_6_5) DispatchMesh
// fast-path backend for GPU-driven D3D12 terrain.

#include "dx12_gpu_terrain_mesh.h"

#include "dx12_pso_cache.h"
#include "gpu_terrain_mesh_dxil.h"

#include <wrl/client.h>

#include <atomic>
#include <climits>
#include <cstdio>
#include <mutex>
#include <string>

namespace dx12mc::gpu_terrain_mesh {

using Microsoft::WRL::ComPtr;

namespace {

template <typename T, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE Type>
struct alignas(void*) PssSubobject {
    D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = Type;
    T inner{};
};

// Manual aligned pipeline state stream (zero d3dx12.h dependency).
struct MeshPsoStream {
    PssSubobject<ID3D12RootSignature*, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_ROOT_SIGNATURE> rootSig;
    PssSubobject<D3D12_SHADER_BYTECODE, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_AS> as;
    PssSubobject<D3D12_SHADER_BYTECODE, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_MS> ms;
    PssSubobject<D3D12_SHADER_BYTECODE, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_PS> ps;
    PssSubobject<D3D12_BLEND_DESC, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_BLEND> blend;
    PssSubobject<UINT, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_SAMPLE_MASK> sampleMask;
    PssSubobject<D3D12_RASTERIZER_DESC, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_RASTERIZER> rasterizer;
    PssSubobject<D3D12_DEPTH_STENCIL_DESC, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL> depthStencil;
    PssSubobject<D3D12_RT_FORMAT_ARRAY, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_RENDER_TARGET_FORMATS> rtvFormats;
    PssSubobject<DXGI_FORMAT, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL_FORMAT> dsvFormat;
    PssSubobject<DXGI_SAMPLE_DESC, D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_SAMPLE_DESC> sampleDesc;
};

struct State {
    std::mutex mutex;
    std::atomic<bool> available{ false };
    ComPtr<ID3D12RootSignature> rootSig;
    // [pass: 0=solid, 1=cutout][hasDepth: 0..1][reverseZ: 0..1][flipY: 0..1]
    ComPtr<ID3D12PipelineState> pso[2][2][2][2];
    std::string lastError;
};

State gState;

void setErr(const std::string& msg) {
    gState.lastError = msg;
}

void setErrHr(const char* prefix, HRESULT hr) {
    char buf[160];
    std::snprintf(buf, sizeof(buf), "%s (hr=0x%08lX)", prefix, static_cast<unsigned long>(hr));
    gState.lastError = buf;
}

D3D12_BLEND_DESC defaultBlendDesc() {
    D3D12_BLEND_DESC desc{};
    desc.AlphaToCoverageEnable = FALSE;
    desc.IndependentBlendEnable = FALSE;
    desc.RenderTarget[0].BlendEnable = FALSE;
    desc.RenderTarget[0].LogicOpEnable = FALSE;
    desc.RenderTarget[0].RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
    return desc;
}

D3D12_RASTERIZER_DESC defaultRasterizerDesc(bool isCutout, bool flipY) {
    D3D12_RASTERIZER_DESC desc{};
    desc.FillMode = D3D12_FILL_MODE_SOLID;
    // MC 26.2 CUTOUT_TERRAIN and SOLID_TERRAIN both use BACK-face culling!
    // Models like flowerbed_1 (pink_petals/wildflowers) and cross (flowers/grass)
    // emit two coplanar opposite-facing quads (up+down, north+south, east+west) at
    // identical coordinates; CULL_MODE_NONE causes them to Z-fight and flicker!
    desc.CullMode = D3D12_CULL_MODE_BACK;
    desc.FrontCounterClockwise = flipY ? FALSE : TRUE;
    desc.DepthBias = D3D12_DEFAULT_DEPTH_BIAS;
    desc.DepthBiasClamp = D3D12_DEFAULT_DEPTH_BIAS_CLAMP;
    desc.SlopeScaledDepthBias = D3D12_DEFAULT_SLOPE_SCALED_DEPTH_BIAS;
    desc.DepthClipEnable = TRUE;
    desc.MultisampleEnable = FALSE;
    desc.AntialiasedLineEnable = FALSE;
    desc.ForcedSampleCount = 0;
    desc.ConservativeRaster = D3D12_CONSERVATIVE_RASTERIZATION_MODE_OFF;
    return desc;
}

bool createRootSignature(ID3D12Device* dev) {
    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = 5;  // t0=sections, t1=vertexArena, t2=hiz, t3=atlas, t4=lightmap
    srvRange.BaseShaderRegister = 0;
    srvRange.RegisterSpace = 0;
    srvRange.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;

    D3D12_ROOT_PARAMETER params[3] = {};

    // Slot 0: FrameCB (b0), visible to AS, MS, PS.
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    params[0].Descriptor.ShaderRegister = 0;
    params[0].Descriptor.RegisterSpace = 0;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    // Slot 1: PassCB (b1), 1 DWORD passFlag (0=solid, 1=cutout), visible to AS.
    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[1].Constants.ShaderRegister = 1;
    params[1].Constants.RegisterSpace = 0;
    params[1].Constants.Num32BitValues = 1;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_AMPLIFICATION;

    // Slot 2: SRV descriptor table (t0..t4), visible to AS, MS, PS.
    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[2].DescriptorTable.NumDescriptorRanges = 1;
    params[2].DescriptorTable.pDescriptorRanges = &srvRange;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;

    D3D12_STATIC_SAMPLER_DESC samplers[2] = {};
    // Linear min/mag is required by MC 26.2 sampleNearest() for flicker-free texel-edge transitions.
    samplers[0].Filter = D3D12_FILTER_MIN_MAG_LINEAR_MIP_POINT;
    samplers[0].AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].MipLODBias = 0.0f;
    samplers[0].MaxAnisotropy = 1;
    samplers[0].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[0].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[0].MinLOD = 0.0f;
    samplers[0].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[0].ShaderRegister = 0;
    samplers[0].RegisterSpace = 0;
    samplers[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    samplers[1].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[1].AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[1].MipLODBias = 0.0f;
    samplers[1].MaxAnisotropy = 1;
    samplers[1].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[1].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[1].MinLOD = 0.0f;
    samplers[1].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[1].ShaderRegister = 1;
    samplers[1].RegisterSpace = 0;
    samplers[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_ROOT_SIGNATURE_DESC rsd{};
    rsd.NumParameters = 3;
    rsd.pParameters = params;
    rsd.NumStaticSamplers = 2;
    rsd.pStaticSamplers = samplers;
    rsd.Flags = D3D12_ROOT_SIGNATURE_FLAG_DENY_VERTEX_SHADER_ROOT_ACCESS
        | D3D12_ROOT_SIGNATURE_FLAG_DENY_HULL_SHADER_ROOT_ACCESS
        | D3D12_ROOT_SIGNATURE_FLAG_DENY_DOMAIN_SHADER_ROOT_ACCESS
        | D3D12_ROOT_SIGNATURE_FLAG_DENY_GEOMETRY_SHADER_ROOT_ACCESS;

    ComPtr<ID3DBlob> sigBlob;
    ComPtr<ID3DBlob> errBlob;
    HRESULT hr = D3D12SerializeRootSignature(&rsd, D3D_ROOT_SIGNATURE_VERSION_1, &sigBlob, &errBlob);
    if (FAILED(hr)) {
        if (errBlob) {
            setErr(std::string(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize()));
        } else {
            setErrHr("D3D12SerializeRootSignature failed", hr);
        }
        return false;
    }

    hr = dev->CreateRootSignature(0, sigBlob->GetBufferPointer(), sigBlob->GetBufferSize(),
        IID_PPV_ARGS(&gState.rootSig));
    if (FAILED(hr)) {
        setErrHr("CreateRootSignature failed", hr);
        return false;
    }
    return true;
}

bool createPipelines(ID3D12Device2* dev2) {
    D3D12_SHADER_BYTECODE asCode{ dxil::gTerrainMeshAsDxil, sizeof(dxil::gTerrainMeshAsDxil) };
    D3D12_SHADER_BYTECODE msCode{ dxil::gTerrainMeshMsDxil, sizeof(dxil::gTerrainMeshMsDxil) };
    D3D12_SHADER_BYTECODE psSolidCode{ dxil::gTerrainMeshPsSolidDxil, sizeof(dxil::gTerrainMeshPsSolidDxil) };
    D3D12_SHADER_BYTECODE psCutoutCode{ dxil::gTerrainMeshPsCutoutDxil, sizeof(dxil::gTerrainMeshPsCutoutDxil) };

    for (int pass = 0; pass < 2; ++pass) {
        for (int hasDepth = 0; hasDepth < 2; ++hasDepth) {
            for (int revZ = 0; revZ < 2; ++revZ) {
                for (int flipY = 0; flipY < 2; ++flipY) {
                    MeshPsoStream stream{};
                    stream.rootSig.inner = gState.rootSig.Get();
                    stream.as.inner = asCode;
                    stream.ms.inner = msCode;
                    stream.ps.inner = (pass == 0) ? psSolidCode : psCutoutCode;
                    stream.blend.inner = defaultBlendDesc();
                    stream.sampleMask.inner = UINT_MAX;
                    stream.rasterizer.inner = defaultRasterizerDesc(pass != 0, flipY != 0);

                    D3D12_DEPTH_STENCIL_DESC ds{};
                    ds.StencilEnable = FALSE;
                    if (hasDepth) {
                        ds.DepthEnable = TRUE;
                        ds.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ALL;
                        ds.DepthFunc = revZ
                            ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                            : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                        stream.dsvFormat.inner = DXGI_FORMAT_D32_FLOAT;
                    } else {
                        ds.DepthEnable = FALSE;
                        ds.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                        ds.DepthFunc = D3D12_COMPARISON_FUNC_ALWAYS;
                        stream.dsvFormat.inner = DXGI_FORMAT_UNKNOWN;
                    }
                    stream.depthStencil.inner = ds;

                    D3D12_RT_FORMAT_ARRAY rtf{};
                    rtf.NumRenderTargets = 1;
                    rtf.RTFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
                    stream.rtvFormats.inner = rtf;

                    stream.sampleDesc.inner = { 1, 0 };

                    D3D12_PIPELINE_STATE_STREAM_DESC streamDesc{};
                    streamDesc.SizeInBytes = sizeof(stream);
                    streamDesc.pPipelineStateSubobjectStream = &stream;

                    static constexpr const char* kMeshRsId = "gpu_terrain_mesh_rs_v1";
                    const uint32_t variantTag = static_cast<uint32_t>(
                        (pass << 3) | (hasDepth << 2) | (revZ << 1) | flipY);
                    const psocache::Key128 psoKey = psocache::computePipelineStreamKey(
                        streamDesc, kMeshRsId, std::char_traits<char>::length(kMeshRsId), variantTag);

                    HRESULT hr = psocache::getOrCreatePipelineStream(
                        dev2, psoKey, streamDesc,
                        IID_PPV_ARGS(&gState.pso[pass][hasDepth][revZ][flipY]));
                    if (FAILED(hr)) {
                        setErrHr("CreatePipelineState (mesh stream) failed", hr);
                        return false;
                    }
                }
            }
        }
    }
    return true;
}

}  // namespace

bool init(ID3D12Device* device) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.available.store(false, std::memory_order_release);
    gState.rootSig.Reset();
    for (int p = 0; p < 2; ++p) {
        for (int d = 0; d < 2; ++d) {
            for (int r = 0; r < 2; ++r) {
                for (int f = 0; f < 2; ++f) {
                    gState.pso[p][d][r][f].Reset();
                }
            }
        }
    }
    gState.lastError.clear();

    if (!device) {
        setErr("device is null");
        return false;
    }

    D3D12_FEATURE_DATA_D3D12_OPTIONS7 opts7{};
    if (FAILED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS7, &opts7, sizeof(opts7)))
        || opts7.MeshShaderTier < D3D12_MESH_SHADER_TIER_1) {
        setErr("Device does not support D3D12_MESH_SHADER_TIER_1");
        return false;
    }

    ComPtr<ID3D12Device2> dev2;
    HRESULT hr = device->QueryInterface(IID_PPV_ARGS(&dev2));
    if (FAILED(hr) || !dev2) {
        setErrHr("QueryInterface(ID3D12Device2) failed", hr);
        return false;
    }

    if (!createRootSignature(device)) {
        gState.rootSig.Reset();
        return false;
    }

    if (!createPipelines(dev2.Get())) {
        gState.rootSig.Reset();
        for (int p = 0; p < 2; ++p) {
            for (int d = 0; d < 2; ++d) {
                for (int r = 0; r < 2; ++r) {
                    for (int f = 0; f < 2; ++f) {
                        gState.pso[p][d][r][f].Reset();
                    }
                }
            }
        }
        return false;
    }

    gState.available.store(true, std::memory_order_release);
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.available.store(false, std::memory_order_release);
    for (int p = 0; p < 2; ++p) {
        for (int d = 0; d < 2; ++d) {
            for (int r = 0; r < 2; ++r) {
                for (int f = 0; f < 2; ++f) {
                    gState.pso[p][d][r][f].Reset();
                }
            }
        }
    }
    gState.rootSig.Reset();
    gState.lastError.clear();
}

bool isAvailable() {
    return gState.available.load(std::memory_order_acquire);
}

ID3D12RootSignature* getRootSignature() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.rootSig.Get();
}

void dispatchPass(
    ID3D12GraphicsCommandList6* cmdList6,
    D3D12_GPU_VIRTUAL_ADDRESS frameCbv,
    D3D12_GPU_DESCRIPTOR_HANDLE srvTableGpu,
    int pass,
    uint32_t sectionCount,
    bool hasDepth,
    bool reverseZ,
    bool flipY,
    bool bindSharedState)
{
    if (!cmdList6 || sectionCount == 0u) return;
    if (!gState.available.load(std::memory_order_acquire)) return;

    if (pass != 0 && pass != 1) return;
    int p = pass;
    int d = hasDepth ? 1 : 0;
    int r = reverseZ ? 1 : 0;
    int f = flipY ? 1 : 0;
    ID3D12PipelineState* pso = nullptr;
    ID3D12RootSignature* rs = nullptr;
    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.available.load(std::memory_order_relaxed)) return;
        pso = gState.pso[p][d][r][f].Get();
        rs = gState.rootSig.Get();
    }
    if (!pso || !rs) return;

    if (bindSharedState) {
        cmdList6->SetGraphicsRootSignature(rs);
        cmdList6->SetGraphicsRootConstantBufferView(0, frameCbv);
        cmdList6->SetGraphicsRootDescriptorTable(2, srvTableGpu);
    }
    cmdList6->SetPipelineState(pso);
    UINT passFlag = static_cast<UINT>(p);
    cmdList6->SetGraphicsRoot32BitConstant(1, passFlag, 0);

    // 32 sections per AS group (1 full warp) -> zero cross-section truncation.
    uint32_t groupCount = (sectionCount + 31u) / 32u;
    UINT groups = (groupCount > 65535u) ? 65535u : groupCount;
    cmdList6->DispatchMesh(groups, 1u, 1u);
}

const std::string& getLastError() {
    return gState.lastError;
}

}  // namespace dx12mc::gpu_terrain_mesh
