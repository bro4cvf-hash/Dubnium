// Real native D3D12 shadowtex0 sun shadow map for dx12_gpu_terrain.
// Reuses DEFAULT VRAM vertexArena, sectionBuffer, indexBuffer, sectionIdBuffer,
// and univRootSig via depth-only ExecuteIndirect with Iris distortion.

#include "dx12_gpu_terrain_internal.h"
#include "dx12_gpu_terrain_shaders_shadow.h"
#include "dx12_device_internal.h"

namespace dx12mc::gpu_terrain {

using namespace detail;

namespace {

constexpr UINT kDescShadowCullSrv = kDescSlotVisUav + 2;   // 154: t0=sections
constexpr UINT kDescShadowCullUav = kDescShadowCullSrv + 1; // 155..157: u0=solid, u1=cutout, u2=counts
constexpr UINT kDescShadowGfx     = kDescShadowCullUav + 3; // 158..159: t0=sections, t1=atlas
static_assert(kDescShadowGfx + 2 <= kDescriptorsPerSlot, "Shadow descriptors overflow kDescriptorsPerSlot");

struct ShadowState {
    ComPtr<ID3D12Resource> shadowTex;
    int res = 0;
    ComPtr<ID3D12DescriptorHeap> dsvHeap;
    ComPtr<ID3D12DescriptorHeap> clearCpuUavHeap;
    ComPtr<ID3D12Resource> solidArgBuf, cutoutArgBuf, countBuf;
    ComPtr<ID3D12Resource> cbBuf[kFrameSlots];
    uint8_t* cbPtr[kFrameSlots] = {};
    ComPtr<ID3D12PipelineState> cullPso, solidPso, cutoutPso;
    bool descValid[kFrameSlots] = {};
    uint64_t cachedAtlasCpuPtr[kFrameSlots] = {};
    ID3D12Resource* cachedAtlasRes[kFrameSlots] = {};
    D3D12_RESOURCE_STATES solidState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES cutoutState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES countState = D3D12_RESOURCE_STATE_COMMON;
    CommandContext* lastCtx = nullptr;
    uint64_t lastFence = UINT64_MAX;
    UINT lastSlot = UINT_MAX;
    int srvSlot = -1;
    Dx12Object texObj{};
    Dx12Object srvObj{};
    bool srvReady = false;
    bool bufReady = false;
    bool psoReady = false;
};

ShadowState gSh;

bool ensureShadowBuffersAndPsosLocked(ID3D12Device* dev) {
    if (!gState.univRootSig || !gState.cmdSig || gState.maxSolidArgs == 0 || gState.maxCutoutArgs == 0) return false;
    if (!gSh.bufReady) {
        const uint64_t sBytes = static_cast<uint64_t>(gState.maxSolidArgs) * sizeof(GpuTerrainDrawCmd);
        const uint64_t cBytes = static_cast<uint64_t>(gState.maxCutoutArgs) * sizeof(GpuTerrainDrawCmd);
        gSh.solidArgBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, sBytes,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON, "gpu_shadow_solid_args");
        gSh.cutoutArgBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, cBytes,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON, "gpu_shadow_cutout_args");
        gSh.countBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, 16,
            D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON, "gpu_shadow_counts");
        if (!gSh.solidArgBuf || !gSh.cutoutArgBuf || !gSh.countBuf) return false;

        D3D12_DESCRIPTOR_HEAP_DESC hd{ D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV, 1, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, 0 };
        if (FAILED(dev->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gSh.clearCpuUavHeap)))) return false;
        D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
        uav.Format = DXGI_FORMAT_R32_TYPELESS; uav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        uav.Buffer.NumElements = 2; uav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
        dev->CreateUnorderedAccessView(gSh.countBuf.Get(), nullptr, &uav, gSh.clearCpuUavHeap->GetCPUDescriptorHandleForHeapStart());
        hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_DSV;
        if (FAILED(dev->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gSh.dsvHeap)))) return false;
        D3D12_RANGE noRead{ 0, 0 };
        for (UINT i = 0; i < kFrameSlots; ++i) {
            gSh.cbBuf[i] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, 256,
                D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_shadow_cb");
            void* p = nullptr;
            if (!gSh.cbBuf[i] || FAILED(gSh.cbBuf[i]->Map(0, &noRead, &p))) return false;
            gSh.cbPtr[i] = static_cast<uint8_t*>(p);
        }
        gSh.bufReady = true;
    }
    if (!gSh.psoReady) {
        std::string csSrc = std::string(kShadowFrameCb) + kShadowCullCs;
        std::string vsSrc = std::string(kShadowFrameCb) + kShadowVsCommon + (gState.use20ByteVerts ? kShadowVs20 : kShadowVs16);
        auto cs = compileShader(csSrc.c_str(), "cs_5_1", nullptr, "gpu_shadow_cull");
        auto vs = compileShader(vsSrc.c_str(), "vs_5_1", nullptr, "gpu_shadow_vs");
        auto ps = compileShader(kShadowCutoutPs, "ps_5_1", nullptr, "gpu_shadow_cutout_ps");
        if (!cs || !vs || !ps) return false;
        static const char kCsId[] = "gpu_shadow_cull_v1", kGfxId[] = "gpu_shadow_gfx_v1";
        D3D12_COMPUTE_PIPELINE_STATE_DESC cpd{ gState.univRootSig.Get(), { cs->GetBufferPointer(), cs->GetBufferSize() } };
        if (FAILED(psocache::getOrCreateComputePso(dev, psocache::computeComputePsoKey(cpd, kCsId, sizeof(kCsId) - 1, 0u), cpd, IID_PPV_ARGS(&gSh.cullPso)))) return false;
        D3D12_INPUT_ELEMENT_DESC l16[] = {
            { "POSITION", 0, DXGI_FORMAT_R32G32B32A32_UINT, 0, 0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
            { "SECTION_IDX", 0, DXGI_FORMAT_R32_UINT, 1, 0, D3D12_INPUT_CLASSIFICATION_PER_INSTANCE_DATA, 1 },
        };
        D3D12_INPUT_ELEMENT_DESC l20[] = {
            { "TEXCOORD", 0, DXGI_FORMAT_R32G32B32_UINT, 0, 0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
            { "TEXCOORD", 1, DXGI_FORMAT_R32G32_FLOAT, 0, 12, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
            { "SECTION_IDX", 0, DXGI_FORMAT_R32_UINT, 1, 0, D3D12_INPUT_CLASSIFICATION_PER_INSTANCE_DATA, 1 },
        };
        D3D12_GRAPHICS_PIPELINE_STATE_DESC d{};
        d.pRootSignature = gState.univRootSig.Get(); d.VS = { vs->GetBufferPointer(), vs->GetBufferSize() };
        d.SampleMask = UINT_MAX; d.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
        d.RasterizerState = { D3D12_FILL_MODE_SOLID, D3D12_CULL_MODE_BACK, FALSE, 60, 0.0f, 2.0f, TRUE };
        d.DSVFormat = DXGI_FORMAT_D32_FLOAT; d.SampleDesc.Count = 1;
        d.InputLayout = gState.use20ByteVerts ? D3D12_INPUT_LAYOUT_DESC{ l20, 3 } : D3D12_INPUT_LAYOUT_DESC{ l16, 2 };
        d.DepthStencilState.DepthEnable = TRUE; d.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ALL;
        d.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_LESS_EQUAL;
        if (FAILED(psocache::getOrCreateGraphicsPso(dev, psocache::computeGraphicsPsoKey(d, kGfxId, sizeof(kGfxId) - 1, 0u), d, IID_PPV_ARGS(&gSh.solidPso)))) return false;
        d.PS = { ps->GetBufferPointer(), ps->GetBufferSize() }; d.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
        if (FAILED(psocache::getOrCreateGraphicsPso(dev, psocache::computeGraphicsPsoKey(d, kGfxId, sizeof(kGfxId) - 1, 1u), d, IID_PPV_ARGS(&gSh.cutoutPso)))) return false;
        gSh.psoReady = true;
    }
    return true;
}

bool ensureShadowResourcesLocked(ID3D12Device* dev, int res) {
    res = std::max(256, std::min(4096, res > 0 ? res : 1024));
    if (!ensureShadowBuffersAndPsosLocked(dev)) return false;
    if (gSh.shadowTex && gSh.res == res && gSh.srvReady) return true;
    D3D12_HEAP_PROPERTIES hp{ D3D12_HEAP_TYPE_DEFAULT };
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D; rd.Width = static_cast<UINT64>(res); rd.Height = static_cast<UINT>(res);
    rd.DepthOrArraySize = 1; rd.MipLevels = 1; rd.Format = DXGI_FORMAT_R32_TYPELESS; rd.SampleDesc.Count = 1;
    rd.Flags = D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL;
    D3D12_CLEAR_VALUE cv{}; cv.Format = DXGI_FORMAT_D32_FLOAT; cv.DepthStencil.Depth = 1.0f;
    ComPtr<ID3D12Resource> tex;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE, &cv, IID_PPV_ARGS(&tex)))) {
        setErr("Create shadowtex0 failed"); return false;
    }
    D3D12_DEPTH_STENCIL_VIEW_DESC dsv{}; dsv.Format = DXGI_FORMAT_D32_FLOAT; dsv.ViewDimension = D3D12_DSV_DIMENSION_TEXTURE2D;
    dev->CreateDepthStencilView(tex.Get(), &dsv, gSh.dsvHeap->GetCPUDescriptorHandleForHeapStart());
    DeviceContext& dc = deviceContextForJni();
    if (!dc.srvCpuHeap || !dc.srvHeap) return false;
    if (gSh.srvSlot < 0) {
        std::string err; gSh.srvSlot = dx12mc::dev::allocSrvSlot(err);
        if (gSh.srvSlot < 0) { setErr("shadowtex0 SRV slot alloc failed: " + err); return false; }
    }
    const SIZE_T off = static_cast<SIZE_T>(gSh.srvSlot) * dc.srvInc;
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{ dc.srvCpuHeap->GetCPUDescriptorHandleForHeapStart().ptr + off };
    D3D12_CPU_DESCRIPTOR_HANDLE gpuCpu{ dc.srvHeap->GetCPUDescriptorHandleForHeapStart().ptr + off };
    D3D12_GPU_DESCRIPTOR_HANDLE gpu{ dc.srvHeap->GetGPUDescriptorHandleForHeapStart().ptr + off };
    D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
    srv.Format = DXGI_FORMAT_R32_FLOAT; srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING; srv.Texture2D.MipLevels = 1;
    dev->CreateShaderResourceView(tex.Get(), &srv, cpu);
    dev->CreateShaderResourceView(tex.Get(), &srv, gpuCpu);
    gSh.shadowTex = std::move(tex); gSh.res = res;
    gSh.texObj = {}; gSh.texObj.kind = Dx12Object::Kind::Texture; gSh.texObj.resource = gSh.shadowTex;
    gSh.texObj.dxgiFormat = DXGI_FORMAT_D32_FLOAT; gSh.texObj.heapType = D3D12_HEAP_TYPE_DEFAULT; gSh.texObj.usage = 4 | 8;
    gSh.texObj.texWidth = gSh.texObj.texHeight = static_cast<UINT>(res);
    gSh.texObj.texMipLevels = gSh.texObj.texArraySize = gSh.texObj.texSampleCount = 1;
    gSh.srvObj = {}; gSh.srvObj.kind = Dx12Object::Kind::TextureView; gSh.srvObj.cpuHandle = cpu;
    gSh.srvObj.gpuHandle = gpu; gSh.srvObj.descSlot = gSh.srvSlot; gSh.srvObj.sourceTexture = &gSh.texObj;
    gSh.srvReady = true;
    return true;
}

void ensureShadowDescsLocked(ID3D12Device* dev, UINT slot, Dx12Object* atlasView) {
    if (!gSh.descValid[slot]) {
        D3D12_SHADER_RESOURCE_VIEW_DESC ss{};
        ss.ViewDimension = D3D12_SRV_DIMENSION_BUFFER; ss.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        ss.Buffer.NumElements = static_cast<UINT>(gState.maxSections); ss.Buffer.StructureByteStride = sizeof(GpuSectionDesc);
        dev->CreateShaderResourceView(gState.sectionBuffer.Get(), &ss, descCpu(slot, kDescShadowCullSrv));
        dev->CreateShaderResourceView(gState.sectionBuffer.Get(), &ss, descCpu(slot, kDescShadowGfx));
        D3D12_UNORDERED_ACCESS_VIEW_DESC au{};
        au.ViewDimension = D3D12_UAV_DIMENSION_BUFFER; au.Buffer.StructureByteStride = sizeof(GpuTerrainDrawCmd);
        au.Buffer.NumElements = gState.maxSolidArgs;
        dev->CreateUnorderedAccessView(gSh.solidArgBuf.Get(), nullptr, &au, descCpu(slot, kDescShadowCullUav + 0));
        au.Buffer.NumElements = gState.maxCutoutArgs;
        dev->CreateUnorderedAccessView(gSh.cutoutArgBuf.Get(), nullptr, &au, descCpu(slot, kDescShadowCullUav + 1));
        D3D12_UNORDERED_ACCESS_VIEW_DESC cu{};
        cu.Format = DXGI_FORMAT_R32_TYPELESS; cu.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        cu.Buffer.NumElements = 2; cu.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
        dev->CreateUnorderedAccessView(gSh.countBuf.Get(), nullptr, &cu, descCpu(slot, kDescShadowCullUav + 2));
        gSh.descValid[slot] = true;
    }
    if (atlasView && atlasView->cpuHandle.ptr != 0) {
        ID3D12Resource* aRes = (atlasView->sourceTexture && atlasView->sourceTexture->resource)
            ? atlasView->sourceTexture->resource.Get() : atlasView->resource.Get();
        if (gSh.cachedAtlasCpuPtr[slot] != atlasView->cpuHandle.ptr || gSh.cachedAtlasRes[slot] != aRes) {
            dev->CopyDescriptorsSimple(1, descCpu(slot, kDescShadowGfx + 1), atlasView->cpuHandle, D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            gSh.cachedAtlasCpuPtr[slot] = atlasView->cpuHandle.ptr; gSh.cachedAtlasRes[slot] = aRes;
        }
    }
}

}  // namespace

namespace detail {
void shutdownShadowResourcesLocked() {
    for (UINT i = 0; i < kFrameSlots; ++i) {
        if (gSh.cbBuf[i] && gSh.cbPtr[i]) gSh.cbBuf[i]->Unmap(0, nullptr);
        gSh.cbPtr[i] = nullptr; gSh.cbBuf[i].Reset();
        gSh.descValid[i] = false; gSh.cachedAtlasCpuPtr[i] = 0; gSh.cachedAtlasRes[i] = nullptr;
    }
    gSh.cutoutPso.Reset(); gSh.solidPso.Reset(); gSh.cullPso.Reset();
    gSh.countBuf.Reset(); gSh.cutoutArgBuf.Reset(); gSh.solidArgBuf.Reset();
    gSh.clearCpuUavHeap.Reset(); gSh.dsvHeap.Reset();
    gSh.srvObj = {}; gSh.texObj = {}; gSh.shadowTex.Reset();
    gSh.res = 0; gSh.srvReady = false; gSh.bufReady = false; gSh.psoReady = false;
    gSh.lastCtx = nullptr; gSh.lastFence = UINT64_MAX; gSh.lastSlot = UINT_MAX;
}
}  // namespace detail

int64_t getShadowViewHandle() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gSh.srvReady ? static_cast<int64_t>(reinterpret_cast<uintptr_t>(&gSh.srvObj)) : 0;
}

int64_t renderShadowMap(CommandContext* ctx, const void* frameCb256,
    Dx12Object* atlasView, int res, int distortMode, float distortBias, float zScale) {
    if (!ctx || !ctx->commandList || !frameCb256) return 0;
    { std::string err; flushPendingEndRenderPass(ctx, err); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire) || !gState.indexBufReady || !gState.sectionIdBufReady) return 0;
    const uint32_t validHw = gState.validHighWater.load(std::memory_order_acquire);
    if (gState.activeSections.load(std::memory_order_acquire) <= 0 || validHw == 0u) return 0;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return 0;
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;

    syncCommandListGeneration(ctx);
    if (gSh.lastCtx != ctx || gSh.lastFence != ctx->fenceValue || gSh.lastSlot != ctx->currentListSlot) {
        gSh.lastCtx = ctx; gSh.lastFence = ctx->fenceValue; gSh.lastSlot = ctx->currentListSlot;
        gSh.solidState = gSh.cutoutState = gSh.countState = D3D12_RESOURCE_STATE_COMMON;
    }
    if (!ensureShadowResourcesLocked(dev, res)) return 0;
    const UINT slot = ctx->currentListSlot % kFrameSlots;
    markSlotUsed(slot);
    ensureShadowDescsLocked(dev, slot, atlasView);
    if (!ensureTerrainHeapBound(ctx)) return 0;

    GpuFrameUniforms u{};
    std::memcpy(&u, frameCb256, sizeof(u));
    const UINT clampedCount = std::min<UINT>(u.sectionCount > 0 ? u.sectionCount : validHw,
        std::min<UINT>(validHw, static_cast<UINT>(gState.maxSections)));
    if (clampedCount == 0u) return 0;
    u.sectionCount = clampedCount; u.maxSolidArgs = gState.maxSolidArgs; u.maxCutoutArgs = gState.maxCutoutArgs;
    std::memcpy(gSh.cbPtr[slot], &u, sizeof(u));
    const D3D12_GPU_VIRTUAL_ADDRESS cbVa = gSh.cbBuf[slot]->GetGPUVirtualAddress();

    transitionBuf(list, gState.sectionBuffer.Get(), gState.sectionState, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionBuf(list, gSh.solidArgBuf.Get(), gSh.solidState, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    transitionBuf(list, gSh.cutoutArgBuf.Get(), gSh.cutoutState, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    transitionBuf(list, gSh.countBuf.Get(), gSh.countState, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);

    const UINT zeros[4] = { 0, 0, 0, 0 };
    list->ClearUnorderedAccessViewUint(descGpu(slot, kDescShadowCullUav + 2),
        gSh.clearCpuUavHeap->GetCPUDescriptorHandleForHeapStart(), gSh.countBuf.Get(), zeros, 0, nullptr);
    uavBarrier(list, gSh.countBuf.Get());
    bindComputeRootSig(ctx, gState.univRootSig.Get());
    list->SetPipelineState(gSh.cullPso.Get());
    list->SetComputeRootConstantBufferView(1, cbVa);
    list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescShadowCullSrv));
    list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescShadowCullUav));
    list->Dispatch((clampedCount + 63u) / 64u, 1, 1);

    transitionBuf(list, gSh.solidArgBuf.Get(), gSh.solidState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    transitionBuf(list, gSh.cutoutArgBuf.Get(), gSh.cutoutState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    transitionBuf(list, gSh.countBuf.Get(), gSh.countState, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    transitionBuf(list, gState.vertexArena.Get(), gState.vertexState, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    transitionBuf(list, gState.sectionIdBuffer.Get(), gState.sectionIdState, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    transitionBuf(list, gState.indexBuffer.Get(), gState.indexState, D3D12_RESOURCE_STATE_INDEX_BUFFER);

    D3D12_RESOURCE_BARRIER tb{};
    tb.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    tb.Transition = { gSh.shadowTex.Get(), D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE, D3D12_RESOURCE_STATE_DEPTH_WRITE };
    list->ResourceBarrier(1, &tb);

    D3D12_CPU_DESCRIPTOR_HANDLE dsv = gSh.dsvHeap->GetCPUDescriptorHandleForHeapStart();
    list->OMSetRenderTargets(0, nullptr, FALSE, &dsv);
    list->ClearDepthStencilView(dsv, D3D12_CLEAR_FLAG_DEPTH, 1.0f, 0, 0, nullptr);
    bindGraphicsRootSig(ctx, gState.univRootSig.Get());
    bindTopology(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    bindViewportAndScissor(ctx, static_cast<UINT>(gSh.res), static_cast<UINT>(gSh.res));

    D3D12_VERTEX_BUFFER_VIEW vbvs[2]{
        { gState.vertexArena->GetGPUVirtualAddress(), static_cast<UINT>(static_cast<uint64_t>(gState.maxVertices) * gState.vertexStride), gState.vertexStride },
        { gState.sectionIdBuffer->GetGPUVirtualAddress(), static_cast<UINT>(static_cast<uint64_t>(gState.maxSections) * sizeof(uint32_t)), sizeof(uint32_t) }
    };
    list->IASetVertexBuffers(0, 2, vbvs);
    D3D12_INDEX_BUFFER_VIEW ibv{ gState.indexBuffer->GetGPUVirtualAddress(), static_cast<UINT>(static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t)), DXGI_FORMAT_R32_UINT };
    list->IASetIndexBuffer(&ibv);

    uint32_t rc[4] = { static_cast<uint32_t>(std::max(0, distortMode)), 0u, 0u, 0u };
    std::memcpy(&rc[1], &distortBias, 4); std::memcpy(&rc[2], &zScale, 4);
    list->SetGraphicsRoot32BitConstants(0, 4, rc, 0);
    list->SetGraphicsRootConstantBufferView(1, cbVa);
    list->SetGraphicsRootDescriptorTable(2, descGpu(slot, kDescShadowGfx));

    const UINT maxArgsS = static_cast<UINT>(std::min<uint64_t>(gState.maxSolidArgs, static_cast<uint64_t>(clampedCount) * kMaxArgsFactor));
    list->SetPipelineState(gSh.solidPso.Get());
    list->ExecuteIndirect(gState.cmdSig.Get(), maxArgsS, gSh.solidArgBuf.Get(), 0, gSh.countBuf.Get(), 0);
    if (atlasView && atlasView->cpuHandle.ptr != 0) {
        const UINT maxArgsC = static_cast<UINT>(std::min<uint64_t>(gState.maxCutoutArgs, static_cast<uint64_t>(clampedCount) * kMaxArgsFactor));
        list->SetPipelineState(gSh.cutoutPso.Get());
        list->ExecuteIndirect(gState.cmdSig.Get(), maxArgsC, gSh.cutoutArgBuf.Get(), 0, gSh.countBuf.Get(), 4);
    }

    std::swap(tb.Transition.StateBefore, tb.Transition.StateAfter);
    list->ResourceBarrier(1, &tb);

    ctx->cachedPso = nullptr; ctx->currentPipeline = nullptr;
    for (int i = 0; i < 16; ++i) ctx->rootCbvCacheValid[i] = false;
    ctx->srvTableCacheValid = false; ctx->srvTableRootIndex = UINT_MAX; ctx->srvCacheCount = 0;
    ctx->vbCacheValid[0] = ctx->vbCacheValid[1] = false; ctx->ibCacheValid = false;
    ctx->viewportCacheValid = ctx->scissorCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST; ctx->topologyCacheValid = true;
    return static_cast<int64_t>(reinterpret_cast<uintptr_t>(&gSh.srvObj));
}

}  // namespace dx12mc::gpu_terrain
