#include "dx12_pso_cache_internal.h"

#include <algorithm>
#include <utility>

namespace dx12mc::psocache {

// ---------------------------------------------------------------------------
// 单个 DXBC 文件读写（供全局缓存与 selfTest 共用）
// ---------------------------------------------------------------------------
bool writeDxbcFile(const std::wstring& dxbcDir, const Key128& key, const void* bytes, size_t size) {
    if (dxbcDir.empty() || !bytes || size == 0) return false;
    DxbcEntryHeader hdr{};
    hdr.magic        = kDxbcEntryMagic;
    hdr.version      = kDxbcEntryVersion;
    hdr.keyLo        = key.lo;
    hdr.keyHi        = key.hi;
    hdr.payloadSize  = static_cast<uint64_t>(size);
    hdr.payloadCrc32 = crc32(bytes, size);
    hdr.reserved     = 0u;
    return writeFileAtomic(makeDxbcPath(dxbcDir, key), &hdr, sizeof(hdr), bytes, size);
}

bool readDxbcFile(const std::wstring& dxbcDir, const Key128& key, std::vector<uint8_t>& outBytes) {
    outBytes.clear();
    if (dxbcDir.empty()) return false;
    const std::wstring path = makeDxbcPath(dxbcDir, key);
    std::vector<uint8_t> raw;
    if (!readFileAll(path, raw)) return false;
    if (raw.size() < sizeof(DxbcEntryHeader)) {
        DeleteFileW(path.c_str());
        return false;
    }
    DxbcEntryHeader hdr{};
    std::memcpy(&hdr, raw.data(), sizeof(hdr));
    const size_t payloadLen = raw.size() - sizeof(DxbcEntryHeader);
    const uint8_t* payload = raw.data() + sizeof(DxbcEntryHeader);
    if (hdr.magic != kDxbcEntryMagic ||
        hdr.version != kDxbcEntryVersion ||
        hdr.keyLo != key.lo ||
        hdr.keyHi != key.hi ||
        hdr.payloadSize != static_cast<uint64_t>(payloadLen) ||
        crc32(payload, payloadLen) != hdr.payloadCrc32) {
        DeleteFileW(path.c_str());
        return false;
    }
    outBytes.assign(payload, payload + payloadLen);
    return true;
}

// ---------------------------------------------------------------------------
// Shader Bytecode Disk Cache
// ---------------------------------------------------------------------------
Key128 computeShaderKey(const char* source,
                        size_t sourceLen,
                        const D3D_SHADER_MACRO* defines,
                        const char* entryPoint,
                        const char* target,
                        UINT flags) {
    Hasher128 h;
    h.feedCString("DX12MC_DXBC_V1");
    h.feedCString(target);
    h.feedCString(entryPoint);
    h.feedU32(static_cast<uint32_t>(flags));

    // 归一化 defines：按键名+键值排序，确保顺序无关。
    std::vector<std::pair<std::string, std::string>> normDefines;
    if (defines) {
        for (const D3D_SHADER_MACRO* m = defines; m->Name != nullptr; ++m) {
            normDefines.emplace_back(m->Name, m->Definition ? m->Definition : "");
        }
        std::sort(normDefines.begin(), normDefines.end());
    }
    h.feedU64(static_cast<uint64_t>(normDefines.size()));
    for (const auto& kv : normDefines) {
        h.feedCString(kv.first.c_str());
        h.feedCString(kv.second.c_str());
    }

    h.feedU64(static_cast<uint64_t>(sourceLen));
    if (source && sourceLen > 0) {
        h.feed(source, sourceLen);
    }
    return h.finish();
}

bool loadShaderBytecode(const Key128& key, std::vector<uint8_t>& outBytes) {
    outBytes.clear();
    auto& st = state();
    std::wstring dxbcDir;
    {
        std::shared_lock<std::shared_mutex> lock(st.rwMutex);
        if (!st.initialized || !st.diskEnabled || st.dxbcDir.empty()) return false;
        dxbcDir = st.dxbcDir;
    }
    const bool ok = readDxbcFile(dxbcDir, key, outBytes);
    if (ok) {
        st.shaderHits.fetch_add(1, std::memory_order_relaxed);
    } else {
        st.shaderMisses.fetch_add(1, std::memory_order_relaxed);
    }
    return ok;
}

bool storeShaderBytecode(const Key128& key, const void* bytes, size_t size) {
    if (!bytes || size == 0) return false;
    auto& st = state();
    std::wstring dxbcDir;
    {
        std::shared_lock<std::shared_mutex> lock(st.rwMutex);
        if (!st.initialized || !st.diskEnabled || st.dxbcDir.empty()) return false;
        dxbcDir = st.dxbcDir;
    }
    return writeDxbcFile(dxbcDir, key, bytes, size);
}

HRESULT compileShaderCached(const char* source,
                            size_t sourceLen,
                            const char* sourceName,
                            const D3D_SHADER_MACRO* defines,
                            ID3DInclude* include,
                            const char* entryPoint,
                            const char* target,
                            UINT flags1,
                            UINT flags2,
                            ID3DBlob** ppCode,
                            ID3DBlob** ppErrorMsgs) {
    if (!ppCode) return E_INVALIDARG;
    *ppCode = nullptr;
    if (ppErrorMsgs) *ppErrorMsgs = nullptr;

    const UINT combinedFlags = (flags2 == 0) ? flags1 : (flags1 ^ (flags2 * 0x9e3779b9u));
    const bool cacheable = (include == nullptr) && source && sourceLen > 0;

    Key128 key{};
    if (cacheable) {
        key = computeShaderKey(source, sourceLen, defines, entryPoint, target, combinedFlags);
        std::vector<uint8_t> cachedBytes;
        if (loadShaderBytecode(key, cachedBytes) && !cachedBytes.empty()) {
            ComPtr<ID3DBlob> blob;
            if (SUCCEEDED(D3DCreateBlob(cachedBytes.size(), &blob)) && blob) {
                std::memcpy(blob->GetBufferPointer(), cachedBytes.data(), cachedBytes.size());
                *ppCode = blob.Detach();
                return S_OK;
            }
        }
    }

    ComPtr<ID3DBlob> code;
    ComPtr<ID3DBlob> errors;
    const HRESULT hr = D3DCompile(source, sourceLen, sourceName, defines, include,
                                  entryPoint, target, flags1, flags2, &code, &errors);
    if (errors && ppErrorMsgs) {
        *ppErrorMsgs = errors.Detach();
    }
    if (SUCCEEDED(hr) && code) {
        if (cacheable) {
            storeShaderBytecode(key, code->GetBufferPointer(), code->GetBufferSize());
        }
        *ppCode = code.Detach();
    }
    return hr;
}

}  // namespace dx12mc::psocache
