// Pipeline setup, descriptor helpers, and GPU resource builders for dx12_gpu_particles.

#include "dx12_gpu_particles_internal.h"
#include "dx12_gpu_particles_shaders.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <cstring>

namespace dx12mc::gpu_particles {

void setErr(const std::string& msg) {
    gState.lastError = msg;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    return gpu_d3d::bindlessCpu(scene::kBindlessParticlesBase + index);
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    return gpu_d3d::bindlessGpu(scene::kBindlessParticlesBase + index);
}

D3D12_CPU_DESCRIPTOR_HANDLE cullDescCpu(UINT index) {
    return gpu_d3d::bindlessCpu(scene::kBindlessParticlesCullBase + index);
}

D3D12_GPU_DESCRIPTOR_HANDLE cullDescGpu(UINT index) {
    return gpu_d3d::bindlessGpu(scene::kBindlessParticlesCullBase + index);
}

UINT batchDescBase(UINT slot, UINT batchIdx) {
    return ((slot % kFrameSlots) * kMaxBatchesPerFrame + (batchIdx % kMaxBatchesPerFrame)) * kDescStride;
}

bool createRootSignatureLocked(ID3D12Device* /*dev*/) {
    ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
    if (!sRootSig) {
        setErr("dx12_scene universal root signature unavailable for gpu_particles");
        return false;
    }
    gState.rootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
    return true;
}

bool createPsosLocked(ID3D12Device* dev) {
    std::string err;
    ComPtr<ID3DBlob> vs = gpu_d3d::compileShader(kParticleShaderSrc, "VSMain", "vs_5_1", "gpu_particles_vs", nullptr, &err);
    if (!vs) { if (!err.empty()) setErr(err); return false; }
    ComPtr<ID3DBlob> psOpaque = gpu_d3d::compileShader(kParticleShaderSrc, "PSMainOpaque", "ps_5_1", "gpu_particles_ps_opaque", nullptr, &err);
    if (!psOpaque) { if (!err.empty()) setErr(err); return false; }
    ComPtr<ID3DBlob> psTrans = gpu_d3d::compileShader(kParticleShaderSrc, "PSMainTranslucent", "ps_5_1", "gpu_particles_ps_trans", nullptr, &err);
    if (!psTrans) { if (!err.empty()) setErr(err); return false; }

    for (int t = 0; t < 2; ++t) {
        const bool translucent = (t == 1);
        ID3DBlob* ps = translucent ? psTrans.Get() : psOpaque.Get();

        for (int hd = 0; hd < 2; ++hd) {
            const bool hasDepth = (hd == 1);
            for (int rz = 0; rz < 2; ++rz) {
                const bool revZ = (rz == 1);

                D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                gpsd.pRootSignature = gState.rootSig.Get();
                gpsd.VS = { vs->GetBufferPointer(), vs->GetBufferSize() };
                gpsd.PS = { ps->GetBufferPointer(), ps->GetBufferSize() };

                gpsd.SampleMask = UINT_MAX;
                gpsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
                gpsd.NumRenderTargets = 1;
                gpsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
                gpsd.SampleDesc.Count = 1;

                gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
                gpsd.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
                gpsd.RasterizerState.DepthClipEnable = TRUE;

                D3D12_RENDER_TARGET_BLEND_DESC& rt0 = gpsd.BlendState.RenderTarget[0];
                rt0.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
                if (translucent) {
                    rt0.BlendEnable = TRUE;
                    rt0.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                    rt0.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOp = D3D12_BLEND_OP_ADD;
                    rt0.SrcBlendAlpha = D3D12_BLEND_ONE;
                    rt0.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                    rt0.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                } else {
                    rt0.BlendEnable = FALSE;
                }

                if (hasDepth) {
                    gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                    gpsd.DepthStencilState.DepthEnable = TRUE;
                    gpsd.DepthStencilState.DepthWriteMask = translucent
                        ? D3D12_DEPTH_WRITE_MASK_ZERO
                        : D3D12_DEPTH_WRITE_MASK_ALL;
                    gpsd.DepthStencilState.DepthFunc = revZ
                        ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                        : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                } else {
                    gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                    gpsd.DepthStencilState.DepthEnable = FALSE;
                    gpsd.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
                }

                static const char kPartRsId[] = "gpu_particles_v3";
                const uint32_t partVariant = static_cast<uint32_t>((t << 2) | (hd << 1) | rz);
                const psocache::Key128 partKey = psocache::computeGraphicsPsoKey(
                    gpsd, kPartRsId, sizeof(kPartRsId) - 1, partVariant);
                HRESULT hr = psocache::getOrCreateGraphicsPso(
                    dev, partKey, gpsd, IID_PPV_ARGS(&gState.psos[t][hd][rz]));
                if (FAILED(hr)) {
                    setErr("CreateGraphicsPipelineState failed for gpu_particles");
                    return false;
                }
            }
        }
    }
    return true;
}

ComPtr<ID3D12Resource> createDefaultUavBuffer(ID3D12Device* dev, UINT64 byteSize) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = D3D12_HEAP_TYPE_DEFAULT;

    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = byteSize;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;

    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&res)))) {
        return nullptr;
    }
    return res;
}

bool createCullPipelineLocked(ID3D12Device* dev) {
    gState.cullReady = false;
    if (gState.cullEnvDisabled) {
        return false;
    }

    ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
    if (!sRootSig) {
        return false;
    }
    gState.cullRootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership

    std::string err;
    ComPtr<ID3DBlob> cs = gpu_d3d::compileShader(kParticleCullCsSrc, "CSMain", "cs_5_1", "gpu_particles_cull_cs", nullptr, &err);
    if (!cs) {
        if (!err.empty()) setErr(err);
        gState.cullRootSig.Reset();
        return false;
    }

    D3D12_COMPUTE_PIPELINE_STATE_DESC cpsd{};
    cpsd.pRootSignature = gState.cullRootSig.Get();
    cpsd.CS = { cs->GetBufferPointer(), cs->GetBufferSize() };

    static const char kCullRsId[] = "gpu_particles_cull_v2";
    const psocache::Key128 cullKey = psocache::computeComputePsoKey(
        cpsd, kCullRsId, sizeof(kCullRsId) - 1, 0);
    HRESULT hr = psocache::getOrCreateComputePso(dev, cullKey, cpsd, IID_PPV_ARGS(&gState.cullPso));
    if (FAILED(hr)) {
        gState.cullRootSig.Reset();
        return false;
    }

    D3D12_INDIRECT_ARGUMENT_DESC argDesc{};
    argDesc.Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW;
    D3D12_COMMAND_SIGNATURE_DESC csd{};
    csd.ByteStride = sizeof(D3D12_DRAW_ARGUMENTS);
    csd.NumArgumentDescs = 1;
    csd.pArgumentDescs = &argDesc;
    hr = dev->CreateCommandSignature(&csd, nullptr, IID_PPV_ARGS(&gState.cullCmdSig));
    if (FAILED(hr)) {
        gState.cullPso.Reset();
        gState.cullRootSig.Reset();
        return false;
    }

    gState.zeroArgsBuf = gpu_d3d::createUploadBuffer(dev, sizeof(D3D12_DRAW_ARGUMENTS), "gpu_particles_zero_args");
    if (!gState.zeroArgsBuf) {
        gState.cullCmdSig.Reset();
        gState.cullPso.Reset();
        gState.cullRootSig.Reset();
        return false;
    }
    void* mapped = nullptr;
    D3D12_RANGE zeroRange{ 0, 0 };
    if (SUCCEEDED(gState.zeroArgsBuf->Map(0, &zeroRange, &mapped)) && mapped) {
        D3D12_DRAW_ARGUMENTS initArgs{};
        initArgs.VertexCountPerInstance = 6;
        initArgs.InstanceCount = 0;
        initArgs.StartVertexLocation = 0;
        initArgs.StartInstanceLocation = 0;
        std::memcpy(mapped, &initArgs, sizeof(initArgs));
        gState.zeroArgsBuf->Unmap(0, nullptr);
    } else {
        gState.zeroArgsBuf.Reset();
        gState.cullCmdSig.Reset();
        gState.cullPso.Reset();
        gState.cullRootSig.Reset();
        return false;
    }

    const UINT64 instBytes = static_cast<UINT64>(gState.maxParticlesPerFrame) * sizeof(GpuParticleInstance);
    const UINT64 argsBytes = static_cast<UINT64>(kMaxBatchesPerFrame) * kIndirectArgsStride;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.culledInstanceBuf[s] = createDefaultUavBuffer(dev, instBytes);
        gState.indirectArgsBuf[s] = createDefaultUavBuffer(dev, argsBytes);
        gState.culledBufState[s] = D3D12_RESOURCE_STATE_COMMON;
        gState.indirectArgsState[s] = D3D12_RESOURCE_STATE_COMMON;
        if (!gState.culledInstanceBuf[s] || !gState.indirectArgsBuf[s]) {
            for (UINT j = 0; j < kFrameSlots; ++j) {
                gState.culledInstanceBuf[j].Reset();
                gState.indirectArgsBuf[j].Reset();
                gState.culledBufState[j] = D3D12_RESOURCE_STATE_COMMON;
                gState.indirectArgsState[j] = D3D12_RESOURCE_STATE_COMMON;
            }
            gState.zeroArgsBuf.Reset();
            gState.cullCmdSig.Reset();
            gState.cullPso.Reset();
            gState.cullRootSig.Reset();
            return false;
        }
    }

    gState.cullReady = true;
    return true;
}

}  // namespace dx12mc::gpu_particles
