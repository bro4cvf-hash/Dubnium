#include "dx12_device_internal.h"

namespace dx12mc::dev {

bool buildGraphicsRootSignature(const PipelineDesc& desc, std::string& outRsKey,
    ComPtr<ID3D12RootSignature>& outRootSig, std::string& err) {
    // 2) root signature：CBV 走 root descriptor（每 draw 直接
    //    SetGraphicsRootConstantBufferView，地址烘焙进命令列表，零描述符堆写入）；
    //    SRV 汇入单个 descriptor table（每批只写一次 + 一次
    //    SetGraphicsRootDescriptorTable）+ static sampler（仅 SAMPLED_IMAGE 条目）。
    //    root 参数索引：第 k 个 CBV -> k（按 binding 顺序稠密编号），SRV 表 -> cbvCount。
    //    shader register 仍取 binding 的 reg（= 条目序号），与 HLSL 声明一一对应。
    std::vector<uint8_t> cbvRegs;
    std::vector<D3D12_DESCRIPTOR_RANGE> srvRanges;
    std::vector<D3D12_DESCRIPTOR_RANGE> uavRanges;
    std::vector<D3D12_STATIC_SAMPLER_DESC> staticSamplers;
    cbvRegs.reserve(desc.bindings.size());
    srvRanges.reserve(desc.bindings.size());
    uavRanges.reserve(4);
    for (const PipelineDesc::Binding& b : desc.bindings) {
        if (b.type == 0) {
            cbvRegs.push_back(b.reg);
            continue;
        }
        if (b.type == 5) {
            // UAV（SSBO）：单独一张描述符表，root 参数排在 SRV 表之后。
            D3D12_DESCRIPTOR_RANGE r{};
            r.NumDescriptors = 1;
            r.RegisterSpace = 0;
            r.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;
            r.BaseShaderRegister = b.reg;
            r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
            uavRanges.push_back(r);
            continue;
        }
        D3D12_DESCRIPTOR_RANGE r{};
        r.NumDescriptors = 1;
        r.RegisterSpace = 0;
        r.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;
        r.BaseShaderRegister = b.reg;
        r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        srvRanges.push_back(r);
        if (b.type == 1 || b.type == 3 || b.type == 4 || b.type == 7
            || b.type == 8 || b.type == 9 || b.type == 10) {
            D3D12_STATIC_SAMPLER_DESC s{};
            // type=1：原版渲染路径（point + WRAP），对齐 MC 默认采样器；
            // type=3：光影包后处理（linear + CLAMP），供全屏 pass 采样输入纹理；
            // type=4：体素 LOD（min linear + mag point + mip linear + CLAMP）。
            //         放大仍用 point：近处 LOD 保持方块像素感（linear 放大正是
            //         “近处发软”的原因）；缩小改用 linear：之前 min 也是 point，
            //         每像素在 mip 里只挑最近的一个 texel，斜视的地面/树冠会随相机
            //         移动“跳 texel”，远景呈整片雪花噪点——这是混叠的主因。
            //         mip 仍线性过渡；覆盖遮罩 t1 也走这个采样器，但它的采样点正好
            //         落在像素中心，linear 与 point 结果一致，不影响 0/1 判定。
            // type=7：光影包 3D 噪声卷（linear + WRAP），对应 .mcmeta 的 clamp=false。
            // type=8：shadow 线性比较采样器（COMPARISON_LINEAR + BORDER_WHITE + LESS_EQUAL）；
            // type=9：shadow 最近邻比较采样器（COMPARISON_POINT + BORDER_WHITE + LESS_EQUAL）；
            // type=10：depth/GBuffer 最近邻采样器（POINT + CLAMP）。
            s.MipLODBias = 0.0f;
            s.MaxAnisotropy = 1;
            s.ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
            s.BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
            s.MinLOD = 0.0f;
            s.MaxLOD = D3D12_FLOAT32_MAX;
            if (b.type == 8 || b.type == 9) {
                s.Filter = (b.type == 8)
                    ? D3D12_FILTER_COMPARISON_MIN_MAG_MIP_LINEAR
                    : D3D12_FILTER_COMPARISON_MIN_MAG_MIP_POINT;
                s.AddressU = D3D12_TEXTURE_ADDRESS_MODE_BORDER;
                s.AddressV = D3D12_TEXTURE_ADDRESS_MODE_BORDER;
                s.AddressW = D3D12_TEXTURE_ADDRESS_MODE_BORDER;
                s.ComparisonFunc = D3D12_COMPARISON_FUNC_LESS_EQUAL;
                s.BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_WHITE;
            } else {
                s.Filter = (b.type == 3 || b.type == 7)
                    ? D3D12_FILTER_MIN_MAG_MIP_LINEAR
                    : (b.type == 4 ? D3D12_FILTER_MIN_LINEAR_MAG_POINT_MIP_LINEAR
                                   : D3D12_FILTER_MIN_MAG_MIP_POINT);
                if (b.type == 3 || b.type == 4 || b.type == 10) {
                    s.AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
                    s.AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
                    s.AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
                } else {
                    // 地址模式用 WRAP 对齐 MC 的默认采样器（AbstractTexture 为 REPEAT/REPEAT）。
                    // 此前用 CLAMP 会让任何 UV 超出 [0,1] 的纹理采样退化到边缘像素：天气粒子
                    // (rain/snow) 的 v = y*0.25 + offset 可达 16~40，被 CLAMP 后整根雨柱都取
                    // 边缘行 → 渲染成贯穿屏幕的实心竖条（BUG：雨一条一条）。改为 WRAP 后 v 正常
                    // 平铺，恢复短虚线雨滴。对 UV 已在 [0,1] 内的纹理（图集/字体/lightmap）
                    // WRAP 与 CLAMP 等价，无副作用。
                    s.AddressU = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
                    s.AddressV = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
                    s.AddressW = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
                }
            }
            s.ShaderRegister = b.reg;
            s.RegisterSpace = 0;
            // Keep ALL visibility: PipelineDesc::Binding has no stage mask, and MC 26.2
            // terrain/entity vertex shaders sample Sampler2 (lightmap) in VS.
            s.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
            staticSamplers.push_back(s);
        }
    }
    // srvRanges 必须先填满再取 data()（否则 params 内的指针会因扩容而悬空）。
    std::vector<D3D12_ROOT_PARAMETER> params;
    params.reserve(cbvRegs.size() + 1);
    for (uint8_t reg : cbvRegs) {
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
        p.Descriptor.ShaderRegister = reg;
        p.Descriptor.RegisterSpace = 0;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    if (!srvRanges.empty()) {
        D3D12_ROOT_DESCRIPTOR_TABLE table{};
        table.NumDescriptorRanges = (UINT)srvRanges.size();
        table.pDescriptorRanges = srvRanges.data();
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        p.DescriptorTable = table;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    if (!uavRanges.empty()) {
        D3D12_ROOT_DESCRIPTOR_TABLE table{};
        table.NumDescriptorRanges = (UINT)uavRanges.size();
        table.pDescriptorRanges = uavRanges.data();
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        p.DescriptorTable = table;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = (UINT)params.size();
    rsDesc.pParameters = params.empty() ? nullptr : params.data();
    rsDesc.NumStaticSamplers = (UINT)staticSamplers.size();
    rsDesc.pStaticSamplers = staticSamplers.empty() ? nullptr : staticSamplers.data();
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

    ComPtr<ID3DBlob> rsBlob, rsErr;
    HRESULT hr = E_FAIL;
    D3D12_FEATURE_DATA_ROOT_SIGNATURE rsFeature{};
    rsFeature.HighestVersion = D3D_ROOT_SIGNATURE_VERSION_1_1;
    const bool supportsV11 = SUCCEEDED(gCtx.device->CheckFeatureSupport(
        D3D12_FEATURE_ROOT_SIGNATURE, &rsFeature, sizeof(rsFeature)))
        && rsFeature.HighestVersion >= D3D_ROOT_SIGNATURE_VERSION_1_1;
    if (supportsV11) {
        std::vector<D3D12_DESCRIPTOR_RANGE1> srvRanges1;
        srvRanges1.reserve(srvRanges.size());
        for (const auto& r : srvRanges) {
            D3D12_DESCRIPTOR_RANGE1 r1{};
            r1.RangeType = r.RangeType;
            r1.NumDescriptors = r.NumDescriptors;
            r1.BaseShaderRegister = r.BaseShaderRegister;
            r1.RegisterSpace = r.RegisterSpace;
            r1.Flags = D3D12_DESCRIPTOR_RANGE_FLAG_DATA_STATIC_WHILE_SET_AT_EXECUTE;
            r1.OffsetInDescriptorsFromTableStart = r.OffsetInDescriptorsFromTableStart;
            srvRanges1.push_back(r1);
        }
        std::vector<D3D12_DESCRIPTOR_RANGE1> uavRanges1;
        uavRanges1.reserve(uavRanges.size());
        for (const auto& r : uavRanges) {
            D3D12_DESCRIPTOR_RANGE1 r1{};
            r1.RangeType = r.RangeType;
            r1.NumDescriptors = r.NumDescriptors;
            r1.BaseShaderRegister = r.BaseShaderRegister;
            r1.RegisterSpace = r.RegisterSpace;
            r1.Flags = D3D12_DESCRIPTOR_RANGE_FLAG_DATA_VOLATILE;
            r1.OffsetInDescriptorsFromTableStart = r.OffsetInDescriptorsFromTableStart;
            uavRanges1.push_back(r1);
        }
        std::vector<D3D12_ROOT_PARAMETER1> params1;
        params1.reserve(cbvRegs.size() + 2);
        for (uint8_t reg : cbvRegs) {
            D3D12_ROOT_PARAMETER1 p{};
            p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
            p.Descriptor.ShaderRegister = reg;
            p.Descriptor.RegisterSpace = 0;
            p.Descriptor.Flags = D3D12_ROOT_DESCRIPTOR_FLAG_DATA_STATIC_WHILE_SET_AT_EXECUTE;
            p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
            params1.push_back(p);
        }
        if (!srvRanges1.empty()) {
            D3D12_ROOT_PARAMETER1 p{};
            p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
            p.DescriptorTable.NumDescriptorRanges = (UINT)srvRanges1.size();
            p.DescriptorTable.pDescriptorRanges = srvRanges1.data();
            p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
            params1.push_back(p);
        }
        if (!uavRanges1.empty()) {
            D3D12_ROOT_PARAMETER1 p{};
            p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
            p.DescriptorTable.NumDescriptorRanges = (UINT)uavRanges1.size();
            p.DescriptorTable.pDescriptorRanges = uavRanges1.data();
            p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
            params1.push_back(p);
        }
        D3D12_VERSIONED_ROOT_SIGNATURE_DESC vrs{};
        vrs.Version = D3D_ROOT_SIGNATURE_VERSION_1_1;
        vrs.Desc_1_1.NumParameters = (UINT)params1.size();
        vrs.Desc_1_1.pParameters = params1.empty() ? nullptr : params1.data();
        vrs.Desc_1_1.NumStaticSamplers = (UINT)staticSamplers.size();
        vrs.Desc_1_1.pStaticSamplers = staticSamplers.empty() ? nullptr : staticSamplers.data();
        vrs.Desc_1_1.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;
        hr = D3D12SerializeVersionedRootSignature(&vrs, &rsBlob, &rsErr);
    }
    if (FAILED(hr)) {
        rsBlob.Reset();
        rsErr.Reset();
        hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
            &rsBlob, &rsErr);
    }
    if (FAILED(hr)) {
        err = "createGraphicsPipeline: D3D12SerializeRootSignature hr=0x" + hrText(hr);
        return false;
    }
    outRsKey.assign(
        reinterpret_cast<const char*>(rsBlob->GetBufferPointer()),
        rsBlob->GetBufferSize());
    ComPtr<ID3D12RootSignature> rootSig;
    {
        static std::mutex sRsCacheMu;
        static ID3D12Device* sRsCacheDevice = nullptr;
        static std::unordered_map<std::string, ComPtr<ID3D12RootSignature>> sRsCache;
        const std::string& rsKey = outRsKey;
        {
            std::lock_guard<std::mutex> lk(sRsCacheMu);
            if (sRsCacheDevice != gCtx.device.Get()) {
                sRsCache.clear();
                sRsCacheDevice = gCtx.device.Get();
            }
            auto it = sRsCache.find(rsKey);
            if (it != sRsCache.end()) {
                rootSig = it->second;
            }
        }
        if (!rootSig) {
            hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
                rsBlob->GetBufferSize(), IID_PPV_ARGS(&rootSig));
            if (FAILED(hr)) {
                err = "createGraphicsPipeline: CreateRootSignature hr=0x" + hrText(hr);
                return false;
            }
            std::lock_guard<std::mutex> lk(sRsCacheMu);
            if (sRsCacheDevice == gCtx.device.Get()) {
                sRsCache.emplace(rsKey, rootSig);
            }
        }
    }
    outRootSig = std::move(rootSig);
    return true;
}

}  // namespace dx12mc::dev
