#include "dx12_pso_cache_internal.h"

namespace dx12mc::psocache {

namespace {

// ---------------------------------------------------------------------------
// IEEE 802.3 CRC32 查表（线程安全懒初始化）
// ---------------------------------------------------------------------------
const uint32_t* getCrc32Table() {
    static uint32_t s_table[256];
    static std::once_flag s_once;
    std::call_once(s_once, []() {
        for (uint32_t i = 0; i < 256u; ++i) {
            uint32_t c = i;
            for (int bit = 0; bit < 8; ++bit) {
                if (c & 1u) {
                    c = 0xEDB88320u ^ (c >> 1);
                } else {
                    c >>= 1;
                }
            }
            s_table[i] = c;
        }
    });
    return s_table;
}

}  // namespace

void Hasher128::feed(const void* data, size_t len) {
    if (!data || len == 0) {
        feedU64(0u);
        return;
    }
    const uint8_t* p = static_cast<const uint8_t*>(data);
    lo_ = hashBytes64(p, len, lo_);
    // 第二通道使用不同乘数与混合，避免仅依赖单个 FNV-1a。
    uint64_t h = hi_;
    for (size_t i = 0; i < len; ++i) {
        h ^= static_cast<uint64_t>(p[i]);
        h *= 0xff51afd7ed558ccdull;
        h ^= h >> 32;
    }
    hi_ = h;
}

void Hasher128::feedCString(const char* s) {
    if (!s) {
        const uint32_t sentinel = 0xFFFFFFFFu;
        feedU32(sentinel);
        return;
    }
    const size_t len = std::strlen(s);
    feedU64(static_cast<uint64_t>(len));
    if (len > 0) feed(s, len);
}

Key128 Hasher128::finish() const noexcept {
    uint64_t a = lo_;
    uint64_t b = hi_;
    a ^= b >> 17;
    a *= 0xbf58476d1ce4e5b9ull;
    a ^= a >> 31;
    b ^= a >> 23;
    b *= 0x94d049bb133111ebull;
    b ^= b >> 32;
    return Key128{a, b};
}

void hashShaderBytecode(Hasher128& h, const D3D12_SHADER_BYTECODE& bc) {
    h.feedU64(static_cast<uint64_t>(bc.BytecodeLength));
    if (bc.pShaderBytecode && bc.BytecodeLength > 0) {
        h.feed(bc.pShaderBytecode, bc.BytecodeLength);
    }
}

void hashBlendState(Hasher128& h, const D3D12_BLEND_DESC& b) {
    h.feedI32(static_cast<int32_t>(b.AlphaToCoverageEnable));
    h.feedI32(static_cast<int32_t>(b.IndependentBlendEnable));
    for (UINT i = 0; i < 8u; ++i) {
        const auto& rt = b.RenderTarget[i];
        h.feedI32(static_cast<int32_t>(rt.BlendEnable));
        h.feedI32(static_cast<int32_t>(rt.LogicOpEnable));
        h.feedU32(static_cast<uint32_t>(rt.SrcBlend));
        h.feedU32(static_cast<uint32_t>(rt.DestBlend));
        h.feedU32(static_cast<uint32_t>(rt.BlendOp));
        h.feedU32(static_cast<uint32_t>(rt.SrcBlendAlpha));
        h.feedU32(static_cast<uint32_t>(rt.DestBlendAlpha));
        h.feedU32(static_cast<uint32_t>(rt.BlendOpAlpha));
        h.feedU32(static_cast<uint32_t>(rt.LogicOp));
        h.feedU32(static_cast<uint32_t>(rt.RenderTargetWriteMask));
    }
}

void hashRasterizerState(Hasher128& h, const D3D12_RASTERIZER_DESC& r) {
    h.feedU32(static_cast<uint32_t>(r.FillMode));
    h.feedU32(static_cast<uint32_t>(r.CullMode));
    h.feedI32(static_cast<int32_t>(r.FrontCounterClockwise));
    h.feedI32(static_cast<int32_t>(r.DepthBias));
    h.feedPod(r.DepthBiasClamp);
    h.feedPod(r.SlopeScaledDepthBias);
    h.feedI32(static_cast<int32_t>(r.DepthClipEnable));
    h.feedI32(static_cast<int32_t>(r.MultisampleEnable));
    h.feedI32(static_cast<int32_t>(r.AntialiasedLineEnable));
    h.feedU32(static_cast<uint32_t>(r.ForcedSampleCount));
    h.feedU32(static_cast<uint32_t>(r.ConservativeRaster));
}

void hashDepthStencilOp(Hasher128& h, const D3D12_DEPTH_STENCILOP_DESC& op) {
    h.feedU32(static_cast<uint32_t>(op.StencilFailOp));
    h.feedU32(static_cast<uint32_t>(op.StencilDepthFailOp));
    h.feedU32(static_cast<uint32_t>(op.StencilPassOp));
    h.feedU32(static_cast<uint32_t>(op.StencilFunc));
}

void hashDepthStencilState(Hasher128& h, const D3D12_DEPTH_STENCIL_DESC& d) {
    h.feedI32(static_cast<int32_t>(d.DepthEnable));
    h.feedU32(static_cast<uint32_t>(d.DepthWriteMask));
    h.feedU32(static_cast<uint32_t>(d.DepthFunc));
    h.feedI32(static_cast<int32_t>(d.StencilEnable));
    h.feedU32(static_cast<uint32_t>(d.StencilReadMask));
    h.feedU32(static_cast<uint32_t>(d.StencilWriteMask));
    hashDepthStencilOp(h, d.FrontFace);
    hashDepthStencilOp(h, d.BackFace);
}

void hashStreamOutputDesc(Hasher128& h, const D3D12_STREAM_OUTPUT_DESC& so) {
    h.feedPod(so.NumEntries);
    h.feedPod(so.NumStrides);
    h.feedPod(so.RasterizedStream);
    for (UINT i = 0; i < so.NumEntries && so.pSODeclaration; ++i) {
        const auto& e = so.pSODeclaration[i];
        h.feedPod(e.Stream);
        h.feedCString(e.SemanticName);
        h.feedPod(e.SemanticIndex);
        h.feedPod(e.StartComponent);
        h.feedPod(e.ComponentCount);
        h.feedPod(e.OutputSlot);
    }
    for (UINT i = 0; i < so.NumStrides && so.pBufferStrides; ++i) {
        h.feedPod(so.pBufferStrides[i]);
    }
}

void hashInputLayoutDesc(Hasher128& h, const D3D12_INPUT_LAYOUT_DESC& il) {
    h.feedU32(il.NumElements);
    if (il.pInputElementDescs) {
        for (UINT i = 0; i < il.NumElements; ++i) {
            const auto& el = il.pInputElementDescs[i];
            h.feedCString(el.SemanticName);
            h.feedU32(el.SemanticIndex);
            h.feedPod(el.Format);
            h.feedU32(el.InputSlot);
            h.feedU32(el.AlignedByteOffset);
            h.feedPod(el.InputSlotClass);
            h.feedU32(el.InstanceDataStepRate);
        }
    }
}

// ---------------------------------------------------------------------------
// 哈希与校验工具
// ---------------------------------------------------------------------------
uint64_t hashBytes64(const void* data, size_t len, uint64_t seed) {
    if (!data || len == 0) return seed;
    const uint8_t* p = static_cast<const uint8_t*>(data);
    uint64_t h = seed;
    for (size_t i = 0; i < len; ++i) {
        h ^= static_cast<uint64_t>(p[i]);
        h *= kFnvPrime64;
    }
    return h;
}

uint32_t crc32(const void* data, size_t len, uint32_t initial) {
    if (!data || len == 0) return initial;
    const uint32_t* table = getCrc32Table();
    const uint8_t* p = static_cast<const uint8_t*>(data);
    uint32_t c = initial ^ 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        c = table[(c ^ p[i]) & 0xFFu] ^ (c >> 8);
    }
    return c ^ 0xFFFFFFFFu;
}

bool validateCacheHeader(const CacheHeader& actual,
                         const CacheHeader& expectedIdentity,
                         const void* payload,
                         size_t actualPayloadSize,
                         std::string* outReason) {
    auto fail = [outReason](const char* msg) {
        if (outReason) *outReason = msg;
        return false;
    };

    if (actual.magic != kCacheMagic)                return fail("magic mismatch");
    if (actual.version != kCacheVersion)            return fail("version mismatch");
    if (actual.headerSize != sizeof(CacheHeader))   return fail("headerSize mismatch");
    if (actual.adapterLuidLow != expectedIdentity.adapterLuidLow ||
        actual.adapterLuidHigh != expectedIdentity.adapterLuidHigh)
                                                    return fail("adapter LUID mismatch");
    if (actual.vendorId != expectedIdentity.vendorId ||
        actual.deviceId != expectedIdentity.deviceId ||
        actual.subSysId != expectedIdentity.subSysId ||
        actual.revision != expectedIdentity.revision)
                                                    return fail("adapter PCI ID mismatch");
    if (actual.umdDriverVersion != expectedIdentity.umdDriverVersion)
                                                    return fail("UMD driver version mismatch");
    if (actual.featureLevel != expectedIdentity.featureLevel)
                                                    return fail("feature level mismatch");
    if (actual.debugFlags != expectedIdentity.debugFlags)
                                                    return fail("debugFlags mismatch");
    if (actual.payloadSize != static_cast<uint64_t>(actualPayloadSize))
                                                    return fail("payloadSize mismatch");
    if (actualPayloadSize > 0) {
        if (!payload)                               return fail("null payload");
        const uint32_t computed = crc32(payload, actualPayloadSize);
        if (computed != actual.payloadCrc32)        return fail("payload CRC32 mismatch");
    } else if (actual.payloadCrc32 != 0u) {
        return fail("non-zero CRC32 for empty payload");
    }
    return true;
}

}  // namespace dx12mc::psocache
