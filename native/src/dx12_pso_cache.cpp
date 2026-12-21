#include "dx12_pso_cache.h"

#include "dx12_device.h"

#include <windows.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

namespace dx12mc::psocache {

namespace {

using Microsoft::WRL::ComPtr;

// ---------------------------------------------------------------------------
// 常量
// ---------------------------------------------------------------------------
static constexpr uint32_t kDxbcEntryMagic   = 0x43445844u; // "DXDC"
static constexpr uint32_t kDxbcEntryVersion = 1u;

static constexpr uint64_t kFnvOffsetBasis64 = 0xcbf29ce484222325ull;
static constexpr uint64_t kFnvPrime64       = 0x100000001b3ull;
static constexpr uint64_t kAltSeed64        = 0x9e3779b97f4a7c15ull;

struct DxbcEntryHeader {
    uint32_t magic;        // kDxbcEntryMagic
    uint32_t version;      // kDxbcEntryVersion
    uint64_t keyLo;
    uint64_t keyHi;
    uint64_t payloadSize;
    uint32_t payloadCrc32;
    uint32_t reserved;     // 0
};
static_assert(sizeof(DxbcEntryHeader) == 40, "DxbcEntryHeader must be 40 bytes");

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

// ---------------------------------------------------------------------------
// 128-bit 哈希构造器（双独立通道：FNV-1a + Sip-like mix）
// ---------------------------------------------------------------------------
class Hasher128 {
public:
    Hasher128() : lo_(kFnvOffsetBasis64), hi_(kAltSeed64) {}

    void feed(const void* data, size_t len) {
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

    template <typename T>
    void feedPod(const T& v) {
        feed(&v, sizeof(T));
    }

    void feedU32(uint32_t v) { feedPod(v); }
    void feedU64(uint64_t v) { feedPod(v); }
    void feedI32(int32_t v)  { feedPod(v); }

    void feedCString(const char* s) {
        if (!s) {
            const uint32_t sentinel = 0xFFFFFFFFu;
            feedU32(sentinel);
            return;
        }
        const size_t len = std::strlen(s);
        feedU64(static_cast<uint64_t>(len));
        if (len > 0) feed(s, len);
    }

    Key128 finish() const noexcept {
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

private:
    uint64_t lo_;
    uint64_t hi_;
};

// ---------------------------------------------------------------------------
// 字符编码与路径工具
// ---------------------------------------------------------------------------
std::string wideToUtf8(const std::wstring& w) {
    if (w.empty()) return {};
    const int needed = WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()),
                                           nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()),
                        out.data(), needed, nullptr, nullptr);
    return out;
}

std::wstring ensureTrailingBackslash(std::wstring path) {
    if (!path.empty() && path.back() != L'\\' && path.back() != L'/') {
        path.push_back(L'\\');
    }
    return path;
}

std::wstring joinPath(const std::wstring& dir, const std::wstring& leaf) {
    return ensureTrailingBackslash(dir) + leaf;
}

bool createDirectoriesRecursive(const std::wstring& dirPath) {
    if (dirPath.empty()) return false;
    std::wstring path = dirPath;
    // 归一化分隔符
    for (wchar_t& ch : path) {
        if (ch == L'/') ch = L'\\';
    }
    // 去除末尾分隔符（保留盘符根 "C:\\"）
    while (path.size() > 3 && path.back() == L'\\') {
        path.pop_back();
    }

    DWORD attr = GetFileAttributesW(path.c_str());
    if (attr != INVALID_FILE_ATTRIBUTES) {
        return (attr & FILE_ATTRIBUTE_DIRECTORY) != 0;
    }

    // 从盘符或 UNC 前缀之后逐级创建
    size_t start = 0;
    if (path.size() >= 2 && path[1] == L':') {
        start = 3;
    } else if (path.size() >= 2 && path[0] == L'\\' && path[1] == L'\\') {
        // Skip \\server\share
        size_t s1 = path.find(L'\\', 2);
        if (s1 == std::wstring::npos) return false;
        size_t s2 = path.find(L'\\', s1 + 1);
        start = (s2 == std::wstring::npos) ? path.size() : (s2 + 1);
    }

    for (size_t i = start; i <= path.size(); ++i) {
        if (i == path.size() || path[i] == L'\\') {
            std::wstring sub = path.substr(0, i);
            if (!sub.empty()) {
                if (!CreateDirectoryW(sub.c_str(), nullptr)) {
                    const DWORD err = GetLastError();
                    if (err != ERROR_ALREADY_EXISTS) {
                        return false;
                    }
                }
            }
        }
    }
    attr = GetFileAttributesW(path.c_str());
    return attr != INVALID_FILE_ATTRIBUTES && (attr & FILE_ATTRIBUTE_DIRECTORY) != 0;
}

bool getEnvVarW(const wchar_t* name, std::wstring& out) {
    out.clear();
    const DWORD needed = GetEnvironmentVariableW(name, nullptr, 0);
    if (needed == 0) return false;
    std::wstring buf(needed, L'\0');
    const DWORD written = GetEnvironmentVariableW(name, buf.data(), needed);
    if (written == 0 || written >= needed) return false;
    buf.resize(written);
    out = std::move(buf);
    return !out.empty();
}

bool isDirectoryWritable(const std::wstring& dir) {
    if (!createDirectoriesRecursive(dir)) return false;
    const DWORD pid = GetCurrentProcessId();
    const DWORD tid = GetCurrentThreadId();
    wchar_t probeName[96];
    swprintf_s(probeName, L".write_probe.%lu.%lu", static_cast<unsigned long>(pid),
               static_cast<unsigned long>(tid));
    const std::wstring probePath = joinPath(dir, probeName);
    HANDLE h = CreateFileW(probePath.c_str(), GENERIC_WRITE, 0, nullptr,
                           CREATE_ALWAYS, FILE_ATTRIBUTE_TEMPORARY, nullptr);
    if (h == INVALID_HANDLE_VALUE) {
        return false;
    }
    CloseHandle(h);
    DeleteFileW(probePath.c_str());
    return true;
}

std::wstring resolveCacheDir(const wchar_t* overrideDir) {
    if (overrideDir && overrideDir[0] != L'\0') {
        std::wstring d(overrideDir);
        if (isDirectoryWritable(d)) return ensureTrailingBackslash(d);
    }
    std::wstring envDir;
    if (getEnvVarW(L"DX12_CACHE_DIR", envDir)) {
        if (isDirectoryWritable(envDir)) return ensureTrailingBackslash(envDir);
    }
    std::wstring localAppData;
    if (getEnvVarW(L"LOCALAPPDATA", localAppData)) {
        std::wstring d = joinPath(joinPath(localAppData, L"DirectXmod"), L"cache");
        if (isDirectoryWritable(d)) return ensureTrailingBackslash(d);
    }
    return {};
}

// ---------------------------------------------------------------------------
// 原子崩溃安全文件读写
// ---------------------------------------------------------------------------
bool writeFileAtomic(const std::wstring& dstPath,
                     const void* header,
                     size_t headerSize,
                     const void* payload,
                     size_t payloadSize) {
    const DWORD pid = GetCurrentProcessId();
    const DWORD tid = GetCurrentThreadId();
    wchar_t suffix[64];
    swprintf_s(suffix, L".tmp.%lu.%lu", static_cast<unsigned long>(pid),
               static_cast<unsigned long>(tid));
    const std::wstring tmpPath = dstPath + suffix;

    HANDLE hFile = CreateFileW(tmpPath.c_str(), GENERIC_WRITE, 0, nullptr,
                               CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) {
        return false;
    }

    auto writeAll = [hFile](const void* data, size_t size) -> bool {
        const uint8_t* p = static_cast<const uint8_t*>(data);
        size_t remaining = size;
        while (remaining > 0) {
            const DWORD chunk = static_cast<DWORD>(
                std::min<size_t>(remaining, 64u * 1024u * 1024u));
            DWORD written = 0;
            if (!WriteFile(hFile, p, chunk, &written, nullptr) || written != chunk) {
                return false;
            }
            p += written;
            remaining -= written;
        }
        return true;
    };

    bool ok = true;
    if (header && headerSize > 0) ok = writeAll(header, headerSize);
    if (ok && payload && payloadSize > 0) ok = writeAll(payload, payloadSize);
    if (ok) ok = (FlushFileBuffers(hFile) != FALSE);

    CloseHandle(hFile);

    if (!ok) {
        DeleteFileW(tmpPath.c_str());
        return false;
    }

    if (!MoveFileExW(tmpPath.c_str(), dstPath.c_str(),
                     MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        DeleteFileW(tmpPath.c_str());
        return false;
    }
    return true;
}

bool readFileAll(const std::wstring& path, std::vector<uint8_t>& outBytes) {
    outBytes.clear();
    HANDLE hFile = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr,
                               OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) {
        return false;
    }
    LARGE_INTEGER fileSize{};
    if (!GetFileSizeEx(hFile, &fileSize) || fileSize.QuadPart < 0 ||
        fileSize.QuadPart > static_cast<LONGLONG>(512ull * 1024ull * 1024ull)) {
        CloseHandle(hFile);
        return false;
    }
    const size_t total = static_cast<size_t>(fileSize.QuadPart);
    outBytes.resize(total);
    size_t offset = 0;
    while (offset < total) {
        const DWORD chunk = static_cast<DWORD>(
            std::min<size_t>(total - offset, 64u * 1024u * 1024u));
        DWORD readBytes = 0;
        if (!ReadFile(hFile, outBytes.data() + offset, chunk, &readBytes, nullptr) ||
            readBytes == 0) {
            CloseHandle(hFile);
            outBytes.clear();
            return false;
        }
        offset += readBytes;
    }
    CloseHandle(hFile);
    return true;
}

void deleteDxbcFilesInDir(const std::wstring& dxbcDir) {
    const std::wstring pattern = joinPath(dxbcDir, L"*.dxbc");
    WIN32_FIND_DATAW fd{};
    HANDLE hFind = FindFirstFileW(pattern.c_str(), &fd);
    if (hFind == INVALID_HANDLE_VALUE) return;
    do {
        if (!(fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY)) {
            DeleteFileW(joinPath(dxbcDir, fd.cFileName).c_str());
        }
    } while (FindNextFileW(hFind, &fd));
    FindClose(hFind);
}

void deleteDirectoryRecursive(const std::wstring& dir) {
    if (dir.empty()) return;
    const std::wstring pattern = joinPath(dir, L"*");
    WIN32_FIND_DATAW fd{};
    HANDLE hFind = FindFirstFileW(pattern.c_str(), &fd);
    if (hFind != INVALID_HANDLE_VALUE) {
        do {
            if (std::wcscmp(fd.cFileName, L".") == 0 || std::wcscmp(fd.cFileName, L"..") == 0) {
                continue;
            }
            const std::wstring full = joinPath(dir, fd.cFileName);
            if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
                deleteDirectoryRecursive(full);
            } else {
                DeleteFileW(full.c_str());
            }
        } while (FindNextFileW(hFind, &fd));
        FindClose(hFind);
    }
    RemoveDirectoryW(dir.c_str());
}

std::wstring formatKeyHexW(const Key128& key) {
    wchar_t buf[33];
    swprintf_s(buf, L"%016llx%016llx",
               static_cast<unsigned long long>(key.hi),
               static_cast<unsigned long long>(key.lo));
    return buf;
}

std::wstring makeDxbcPath(const std::wstring& dxbcDir, const Key128& key) {
    return joinPath(dxbcDir, formatKeyHexW(key) + L".dxbc");
}

// ---------------------------------------------------------------------------
// 探测设备最高 Feature Level
// ---------------------------------------------------------------------------
uint32_t probeMaxFeatureLevel(ID3D12Device* device) {
    if (!device) return static_cast<uint32_t>(D3D_FEATURE_LEVEL_11_0);
    static const D3D_FEATURE_LEVEL kLevels[] = {
        D3D_FEATURE_LEVEL_12_2,
        D3D_FEATURE_LEVEL_12_1,
        D3D_FEATURE_LEVEL_12_0,
        D3D_FEATURE_LEVEL_11_1,
        D3D_FEATURE_LEVEL_11_0,
    };
    D3D12_FEATURE_DATA_FEATURE_LEVELS data{};
    data.NumFeatureLevels = static_cast<UINT>(sizeof(kLevels) / sizeof(kLevels[0]));
    data.pFeatureLevelsRequested = kLevels;
    if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_FEATURE_LEVELS, &data, sizeof(data)))) {
        return static_cast<uint32_t>(data.MaxSupportedFeatureLevel);
    }
    return static_cast<uint32_t>(D3D_FEATURE_LEVEL_11_0);
}

CacheHeader buildDeviceIdentity(ID3D12Device* device, IDXGIAdapter* adapter, bool debugShaders) {
    CacheHeader h{};
    h.magic      = kCacheMagic;
    h.version    = kCacheVersion;
    h.headerSize = sizeof(CacheHeader);
    h.debugFlags = debugShaders ? 1u : 0u;
    h.featureLevel = probeMaxFeatureLevel(device);

    if (adapter) {
        DXGI_ADAPTER_DESC desc{};
        if (SUCCEEDED(adapter->GetDesc(&desc))) {
            h.adapterLuidLow  = static_cast<uint32_t>(desc.AdapterLuid.LowPart);
            h.adapterLuidHigh = static_cast<int32_t>(desc.AdapterLuid.HighPart);
            h.vendorId        = desc.VendorId;
            h.deviceId        = desc.DeviceId;
            h.subSysId        = desc.SubSysId;
            h.revision        = desc.Revision;
        }
        LARGE_INTEGER umdVer{};
        if (SUCCEEDED(adapter->CheckInterfaceSupport(__uuidof(IDXGIDevice), &umdVer))) {
            h.umdDriverVersion = static_cast<int64_t>(umdVer.QuadPart);
        } else {
            h.umdDriverVersion = 0;
        }
    }
    return h;
}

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
// 全局状态
// ---------------------------------------------------------------------------
struct CacheState {
    // 锁顺序（严格无环）：lifecycleMutex -> rwMutex -> writeMutex；flushMutex 不得在持有期间获取以上锁。
    std::mutex lifecycleMutex;
    std::shared_mutex rwMutex;
    std::mutex writeMutex;
    bool initialized = false;
    bool diskEnabled = false;
    bool pipelineLibAvailable = false;
    std::atomic<bool> dirty{false};
    std::atomic<uint64_t> lastFlushTickMs{0};
    bool loggedMismatchOnce = false;

    // 后台低优先级刷盘线程状态（仅在 diskEnabled 时于 init() 启动，shutdown() 先停线程再释放资源）
    std::mutex flushMutex;
    std::condition_variable flushCv;
    std::atomic<bool> flushRequested{false};
    std::atomic<bool> stopFlushThread{false};
    std::thread flushThread;

    std::wstring cacheDir;
    std::wstring dxbcDir;
    std::wstring dxbcIdentityPath;
    std::wstring psoLibPath;

    CacheHeader identity{};
    ComPtr<ID3D12Device1> device1;
    ComPtr<ID3D12PipelineLibrary1> pipelineLib;
    // D3D12 requires the blob passed to CreatePipelineLibrary to stay valid and immutable
    // for the entire lifetime of the returned ID3D12PipelineLibrary.
    std::vector<uint8_t> pipelineLibBlob;

    std::atomic<uint64_t> shaderHits{0};
    std::atomic<uint64_t> shaderMisses{0};
    std::atomic<uint64_t> psoHits{0};
    std::atomic<uint64_t> psoMisses{0};

    ~CacheState() {
        // 若进程退出前未显式调用 shutdown()，避免在 DLL loader lock 下 join 死锁或 terminate。
        stopFlushThread.store(true, std::memory_order_release);
        flushCv.notify_all();
        if (flushThread.joinable()) {
            flushThread.detach();
        }
    }
};

CacheState& state() {
    static CacheState s;
    return s;
}

void logMismatchOnce(CacheState& st, const char* what, const char* reason) {
    if (!st.loggedMismatchOnce) {
        st.loggedMismatchOnce = true;
        dbgLog("[PSOCache] invalidated %s: %s (rebuilding empty cache)", what, reason ? reason : "unknown");
    } else {
        dbgLogInfo("[PSOCache] invalidated %s: %s", what, reason ? reason : "unknown");
    }
}

void ensureDxbcIdentityLocked(CacheState& st) {
    if (!st.diskEnabled) return;
    if (!createDirectoriesRecursive(st.dxbcDir)) {
        dbgLog("[PSOCache] failed to create dxbc dir, disabling disk shader cache");
        return;
    }
    std::vector<uint8_t> raw;
    bool valid = false;
    if (readFileAll(st.dxbcIdentityPath, raw) && raw.size() == sizeof(CacheHeader)) {
        CacheHeader actual{};
        std::memcpy(&actual, raw.data(), sizeof(actual));
        std::string reason;
        if (validateCacheHeader(actual, st.identity, nullptr, 0, &reason)) {
            valid = true;
        } else {
            logMismatchOnce(st, "dxbc/identity.bin", reason.c_str());
        }
    }
    if (!valid) {
        deleteDxbcFilesInDir(st.dxbcDir);
        CacheHeader stamp = st.identity;
        stamp.payloadSize = 0;
        stamp.payloadCrc32 = 0;
        writeFileAtomic(st.dxbcIdentityPath, &stamp, sizeof(stamp), nullptr, 0);
    }
}

void loadOrCreatePipelineLibraryLocked(CacheState& st) {
    st.pipelineLib.Reset();
    st.pipelineLibBlob.clear();
    st.pipelineLibAvailable = false;
    st.dirty.store(false, std::memory_order_relaxed);

    if (!st.device1) {
        dbgLogInfo("[PSOCache] ID3D12Device1 unavailable; pipeline library bypassed");
        return;
    }

    std::vector<uint8_t> payloadBuf;
    bool haveValidPayload = false;

    if (st.diskEnabled) {
        std::vector<uint8_t> raw;
        if (readFileAll(st.psoLibPath, raw)) {
            if (raw.size() >= sizeof(CacheHeader)) {
                CacheHeader actual{};
                std::memcpy(&actual, raw.data(), sizeof(actual));
                const size_t pSize = raw.size() - sizeof(CacheHeader);
                const uint8_t* pPtr = raw.data() + sizeof(CacheHeader);
                std::string reason;
                if (validateCacheHeader(actual, st.identity, pPtr, pSize, &reason)) {
                    payloadBuf.assign(pPtr, pPtr + pSize);
                    haveValidPayload = (pSize > 0);
                } else {
                    DeleteFileW(st.psoLibPath.c_str());
                    logMismatchOnce(st, "pso_library.bin", reason.c_str());
                }
            } else {
                DeleteFileW(st.psoLibPath.c_str());
                logMismatchOnce(st, "pso_library.bin", "file smaller than CacheHeader");
            }
        }
    }

    if (haveValidPayload) {
        st.pipelineLibBlob = std::move(payloadBuf);
        ComPtr<ID3D12PipelineLibrary1> lib;
        const HRESULT hr = st.device1->CreatePipelineLibrary(
            st.pipelineLibBlob.data(), st.pipelineLibBlob.size(), IID_PPV_ARGS(&lib));
        if (SUCCEEDED(hr) && lib) {
            st.pipelineLib = std::move(lib);
            st.pipelineLibAvailable = true;
            dbgLogInfo("[PSOCache] loaded pso_library.bin (%zu bytes)", st.pipelineLibBlob.size());
            return;
        }
        st.pipelineLibBlob.clear();
        // 常见失效错误码：删除磁盘文件，记录一次，重建空库。
        if (hr == D3D12_ERROR_DRIVER_VERSION_MISMATCH ||
            hr == D3D12_ERROR_ADAPTER_NOT_FOUND ||
            hr == E_INVALIDARG ||
            hr == DXGI_ERROR_UNSUPPORTED) {
            if (st.diskEnabled) {
                DeleteFileW(st.psoLibPath.c_str());
            }
            char reasonBuf[64];
            snprintf(reasonBuf, sizeof(reasonBuf), "CreatePipelineLibrary hr=0x%08X",
                     static_cast<unsigned>(hr));
            logMismatchOnce(st, "pso_library.bin", reasonBuf);
        } else {
            dbgLog("[PSOCache] CreatePipelineLibrary failed hr=0x%08X", static_cast<unsigned>(hr));
        }
    }

    // 创建空库
    ComPtr<ID3D12PipelineLibrary1> emptyLib;
    const HRESULT hr = st.device1->CreatePipelineLibrary(nullptr, 0, IID_PPV_ARGS(&emptyLib));
    if (SUCCEEDED(hr) && emptyLib) {
        st.pipelineLib = std::move(emptyLib);
        st.pipelineLibAvailable = true;
        dbgLogInfo("[PSOCache] created empty ID3D12PipelineLibrary1");
    } else {
        dbgLogInfo("[PSOCache] CreatePipelineLibrary(empty) unsupported hr=0x%08X; bypassing",
                   static_cast<unsigned>(hr));
    }
}

bool shouldFlushNow(const std::atomic<bool>& dirty,
                    const std::atomic<uint64_t>& lastFlushTickMs,
                    uint64_t nowTickMs,
                    uint64_t minIntervalMs) {
    if (!dirty.load(std::memory_order_relaxed)) return false;
    const uint64_t last = lastFlushTickMs.load(std::memory_order_relaxed);
    return last == 0 || (nowTickMs - last) >= minIntervalMs;
}

// D3D12Core.dll can throw 0xC0000005 inside ID3D12PipelineLibrary::Serialize() when
// serializing a loaded library that grew via StorePipeline (observed with stale/large
// pso_library.bin on RTX 5060). Keep this C-POD helper free of C++ unwindables for /EHsc.
HRESULT safeSerializePipelineLibrary(ID3D12PipelineLibrary1* lib,
                                     void* dst,
                                     SIZE_T size,
                                     DWORD* outExceptionCode) {
    if (outExceptionCode) *outExceptionCode = 0;
    if (!lib || !dst || size == 0) return E_INVALIDARG;
    __try {
        return lib->Serialize(dst, size);
    } __except (EXCEPTION_EXECUTE_HANDLER) {
        if (outExceptionCode) *outExceptionCode = GetExceptionCode();
        return E_FAIL;
    }
}

bool serializePipelineLibrarySnapshot(CacheState& st,
                                      std::vector<uint8_t>& outBuf,
                                      CacheHeader& outIdentity,
                                      std::wstring& outPsoLibPath) {
    // 后台线程仅短暂尝试独占锁执行 GetSerializedSize + Serialize，随后立刻解锁再做 CRC32 / 磁盘 I/O。
    std::unique_lock<std::shared_mutex> lock(st.rwMutex, std::try_to_lock);
    if (!lock.owns_lock()) {
        return false;
    }
    if (!st.initialized || !st.dirty.load(std::memory_order_relaxed) ||
        !st.diskEnabled || !st.pipelineLibAvailable || !st.pipelineLib) {
        return false;
    }

    const SIZE_T serializedSize = st.pipelineLib->GetSerializedSize();
    if (serializedSize == 0) {
        st.dirty.store(false, std::memory_order_release);
        st.lastFlushTickMs.store(GetTickCount64(), std::memory_order_relaxed);
        return false;
    }

    outBuf.resize(serializedSize);
    DWORD sehCode = 0;
    const HRESULT hr = safeSerializePipelineLibrary(st.pipelineLib.Get(), outBuf.data(), serializedSize, &sehCode);
    if (sehCode != 0) {
        dbgLog("[PSOCache] PipelineLibrary::Serialize crashed (SEH 0x%08lX); removing stale pso_library.bin",
               static_cast<unsigned long>(sehCode));
        outBuf.clear();
        if (st.diskEnabled && !st.psoLibPath.empty()) {
            DeleteFileW(st.psoLibPath.c_str());
        }
        st.pipelineLibAvailable = false;
        st.dirty.store(false, std::memory_order_release);
        return false;
    }
    if (FAILED(hr)) {
        dbgLog("[PSOCache] PipelineLibrary::Serialize failed hr=0x%08X", static_cast<unsigned>(hr));
        outBuf.clear();
        return false;
    }

    outIdentity = st.identity;
    outPsoLibPath = st.psoLibPath;
    // 解锁前清除 dirty，确保 CRC32/落盘期间的新 StorePipeline 会重新置脏并在下次周期刷盘。
    st.dirty.store(false, std::memory_order_release);
    st.lastFlushTickMs.store(GetTickCount64(), std::memory_order_relaxed);
    return true;
}

void flushWorkerLoop(CacheState& st) {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_BELOW_NORMAL);

    for (;;) {
        {
            std::unique_lock<std::mutex> fLock(st.flushMutex);
            st.flushCv.wait_for(fLock, std::chrono::milliseconds(250), [&st]() {
                return st.stopFlushThread.load(std::memory_order_acquire) ||
                       st.flushRequested.load(std::memory_order_acquire);
            });
            if (st.stopFlushThread.load(std::memory_order_acquire)) {
                break;
            }
            if (!st.flushRequested.exchange(false, std::memory_order_acq_rel)) {
                continue;
            }
        }

        if (!st.dirty.load(std::memory_order_acquire)) {
            continue;
        }

        std::vector<uint8_t> buf;
        CacheHeader hdr{};
        std::wstring psoLibPath;
        if (!serializePipelineLibrarySnapshot(st, buf, hdr, psoLibPath)) {
            continue;
        }

        // 以下 CRC32 与原子落盘（含 FlushFileBuffers / MoveFileExW）完全在 rwMutex 之外执行。
        const size_t serializedSize = buf.size();
        hdr.payloadSize = static_cast<uint64_t>(serializedSize);
        hdr.payloadCrc32 = crc32(buf.data(), serializedSize);
        hdr.reserved = 0u;

        bool wrote = false;
        {
            std::lock_guard<std::mutex> wLock(st.writeMutex);
            wrote = writeFileAtomic(psoLibPath, &hdr, sizeof(hdr), buf.data(), serializedSize);
        }
        if (!wrote) {
            dbgLog("[PSOCache] async atomic write failed for pso_library.bin");
            st.dirty.store(true, std::memory_order_release);
            continue;
        }

        dbgLogInfo("[PSOCache] async flushed pso_library.bin (%zu bytes)", serializedSize);
    }
}

void startFlushWorker(CacheState& st) {
    if (st.flushThread.joinable()) {
        return;
    }
    st.stopFlushThread.store(false, std::memory_order_release);
    st.flushRequested.store(false, std::memory_order_release);
    st.flushThread = std::thread([&st]() { flushWorkerLoop(st); });
}

void stopFlushWorker(CacheState& st) {
    {
        std::lock_guard<std::mutex> fLock(st.flushMutex);
        st.stopFlushThread.store(true, std::memory_order_release);
        st.flushRequested.store(false, std::memory_order_release);
    }
    st.flushCv.notify_all();
    if (st.flushThread.joinable()) {
        if (st.flushThread.get_id() != std::this_thread::get_id()) {
            st.flushThread.join();
        }
    }
}

bool flushLocked(CacheState& st) {
    if (!st.initialized || !st.dirty.load(std::memory_order_relaxed)) return true;
    if (!st.diskEnabled || !st.pipelineLibAvailable || !st.pipelineLib) return true;

    const SIZE_T serializedSize = st.pipelineLib->GetSerializedSize();
    if (serializedSize == 0) {
        st.dirty.store(false, std::memory_order_release);
        st.lastFlushTickMs.store(GetTickCount64(), std::memory_order_relaxed);
        return true;
    }

    std::vector<uint8_t> buf(serializedSize);
    DWORD sehCode = 0;
    const HRESULT hr = safeSerializePipelineLibrary(st.pipelineLib.Get(), buf.data(), serializedSize, &sehCode);
    if (sehCode != 0) {
        dbgLog("[PSOCache] PipelineLibrary::Serialize crashed (SEH 0x%08lX); removing stale pso_library.bin",
               static_cast<unsigned long>(sehCode));
        if (st.diskEnabled && !st.psoLibPath.empty()) {
            DeleteFileW(st.psoLibPath.c_str());
        }
        st.pipelineLibAvailable = false;
        st.dirty.store(false, std::memory_order_release);
        return false;
    }
    if (FAILED(hr)) {
        dbgLog("[PSOCache] PipelineLibrary::Serialize failed hr=0x%08X", static_cast<unsigned>(hr));
        return false;
    }

    CacheHeader hdr = st.identity;
    hdr.payloadSize = static_cast<uint64_t>(serializedSize);
    hdr.payloadCrc32 = crc32(buf.data(), serializedSize);
    hdr.reserved = 0u;

    bool wrote = false;
    {
        std::lock_guard<std::mutex> wLock(st.writeMutex);
        wrote = writeFileAtomic(st.psoLibPath, &hdr, sizeof(hdr), buf.data(), serializedSize);
    }
    if (!wrote) {
        dbgLog("[PSOCache] atomic write failed for pso_library.bin");
        return false;
    }

    st.dirty.store(false, std::memory_order_release);
    st.lastFlushTickMs.store(GetTickCount64(), std::memory_order_relaxed);
    dbgLogInfo("[PSOCache] flushed pso_library.bin (%zu bytes)", static_cast<size_t>(serializedSize));
    return true;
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

} // namespace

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

// ---------------------------------------------------------------------------
// 生命周期
// ---------------------------------------------------------------------------
bool init(ID3D12Device* device,
          IDXGIAdapter* adapter,
          const wchar_t* cacheDirOverride,
          bool debugShaders) {
    auto& st = state();
    std::lock_guard<std::mutex> lifeLock(st.lifecycleMutex);
    // 先在 rwMutex 之外停止旧后台刷盘线程，避免与 Serialize 的 try_to_lock 产生任何死锁。
    stopFlushWorker(st);

    std::unique_lock<std::shared_mutex> lock(st.rwMutex);

    if (st.initialized) {
        // 幂等双初始化：先刷盘再重建，避免泄漏或崩溃。
        flushLocked(st);
        st.pipelineLib.Reset();
        st.pipelineLibBlob.clear();
        st.device1.Reset();
        st.initialized = false;
        st.diskEnabled = false;
        st.pipelineLibAvailable = false;
        st.dirty.store(false, std::memory_order_relaxed);
        st.lastFlushTickMs.store(0, std::memory_order_relaxed);
    }

    st.shaderHits.store(0, std::memory_order_relaxed);
    st.shaderMisses.store(0, std::memory_order_relaxed);
    st.psoHits.store(0, std::memory_order_relaxed);
    st.psoMisses.store(0, std::memory_order_relaxed);
    st.lastFlushTickMs.store(0, std::memory_order_relaxed);
    st.loggedMismatchOnce = false;

    st.cacheDir = resolveCacheDir(cacheDirOverride);
    st.diskEnabled = !st.cacheDir.empty();
    if (st.diskEnabled) {
        st.dxbcDir = joinPath(st.cacheDir, L"dxbc");
        st.dxbcIdentityPath = joinPath(st.dxbcDir, L"identity.bin");
        st.psoLibPath = joinPath(st.cacheDir, L"pso_library.bin");
        dbgLogInfo("[PSOCache] dir=%s", wideToUtf8(st.cacheDir).c_str());
    } else {
        st.dxbcDir.clear();
        st.dxbcIdentityPath.clear();
        st.psoLibPath.clear();
        dbgLog("[PSOCache] no writable cache directory found; running without disk persistence");
    }

    st.identity = buildDeviceIdentity(device, adapter, debugShaders);

    if (device) {
        ComPtr<ID3D12Device1> dev1;
        if (SUCCEEDED(device->QueryInterface(IID_PPV_ARGS(&dev1))) && dev1) {
            st.device1 = std::move(dev1);
        }
    }

    ensureDxbcIdentityLocked(st);
    loadOrCreatePipelineLibraryLocked(st);

    st.initialized = true;
    if (st.diskEnabled) {
        startFlushWorker(st);
    }
    return true;
}

bool flush() {
    auto& st = state();
    std::unique_lock<std::shared_mutex> lock(st.rwMutex);
    return flushLocked(st);
}

bool flushIfDirty(uint64_t minIntervalMs) {
    auto& st = state();
    if (!shouldFlushNow(st.dirty, st.lastFlushTickMs, GetTickCount64(), minIntervalMs)) {
        return false;
    }
    // 绝不在渲染/调用线程执行 Serialize、CRC32 或磁盘 I/O：仅无锁唤醒后台刷盘线程。
    if (!st.flushRequested.exchange(true, std::memory_order_acq_rel)) {
        st.flushCv.notify_one();
    }
    return true;
}

void shutdown() {
    auto& st = state();
    std::lock_guard<std::mutex> lifeLock(st.lifecycleMutex);
    // 必须在持有 rwMutex 之前且释放 pipelineLib/pipelineLibBlob 之前，干净停止并 join 后台线程。
    stopFlushWorker(st);

    std::unique_lock<std::shared_mutex> lock(st.rwMutex);
    if (!st.initialized) return;
    flushLocked(st);
    dbgLogInfo("[PSOCache] shutdown stats: shaderHits=%llu shaderMisses=%llu psoHits=%llu psoMisses=%llu",
               static_cast<unsigned long long>(st.shaderHits.load(std::memory_order_relaxed)),
               static_cast<unsigned long long>(st.shaderMisses.load(std::memory_order_relaxed)),
               static_cast<unsigned long long>(st.psoHits.load(std::memory_order_relaxed)),
               static_cast<unsigned long long>(st.psoMisses.load(std::memory_order_relaxed)));
    st.pipelineLib.Reset();
    st.pipelineLibBlob.clear();
    st.device1.Reset();
    st.initialized = false;
    st.diskEnabled = false;
    st.pipelineLibAvailable = false;
    st.dirty.store(false, std::memory_order_relaxed);
    st.lastFlushTickMs.store(0, std::memory_order_relaxed);
}

bool isInitialized() {
    auto& st = state();
    std::shared_lock<std::shared_mutex> lock(st.rwMutex);
    return st.initialized;
}

std::wstring getCacheDir() {
    auto& st = state();
    std::shared_lock<std::shared_mutex> lock(st.rwMutex);
    return st.cacheDir;
}

CacheStats getStats() {
    auto& st = state();
    CacheStats out;
    out.shaderHits   = st.shaderHits.load(std::memory_order_relaxed);
    out.shaderMisses = st.shaderMisses.load(std::memory_order_relaxed);
    out.psoHits      = st.psoHits.load(std::memory_order_relaxed);
    out.psoMisses    = st.psoMisses.load(std::memory_order_relaxed);
    return out;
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

HRESULT getOrCreateGraphicsPso(ID3D12Device* device,
                               const Key128& key,
                               const D3D12_GRAPHICS_PIPELINE_STATE_DESC& desc,
                               REFIID riid,
                               void** ppPipelineState) {
    if (!device || !ppPipelineState) return E_INVALIDARG;
    *ppPipelineState = nullptr;

    auto& st = state();
    const std::wstring nameW = formatKeyHexW(key);

    // 1) 共享锁尝试从 PipelineLibrary 加载
    {
        std::shared_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            const HRESULT loadHr = st.pipelineLib->LoadGraphicsPipeline(
                nameW.c_str(), &desc, riid, ppPipelineState);
            if (SUCCEEDED(loadHr) && *ppPipelineState) {
                st.psoHits.fetch_add(1, std::memory_order_relaxed);
                return S_OK;
            }
            if (loadHr != E_INVALIDARG &&
                loadHr != D3D12_ERROR_DRIVER_VERSION_MISMATCH &&
                loadHr != D3D12_ERROR_ADAPTER_NOT_FOUND) {
                dbgLogInfo("[PSOCache] LoadGraphicsPipeline(%s) hr=0x%08X",
                           wideToUtf8(nameW).c_str(), static_cast<unsigned>(loadHr));
            }
        }
    }

    // 2) 未命中：回退创建 PSO
    st.psoMisses.fetch_add(1, std::memory_order_relaxed);
    const HRESULT createHr = device->CreateGraphicsPipelineState(&desc, riid, ppPipelineState);
    if (FAILED(createHr) || !*ppPipelineState) {
        return createHr;
    }

    // 3) 独占锁存入 PipelineLibrary（忽略重复键 E_INVALIDARG）
    {
        std::unique_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            IUnknown* unk = static_cast<IUnknown*>(*ppPipelineState);
            ComPtr<ID3D12PipelineState> pso;
            if (SUCCEEDED(unk->QueryInterface(IID_PPV_ARGS(&pso))) && pso) {
                const HRESULT storeHr = st.pipelineLib->StorePipeline(nameW.c_str(), pso.Get());
                if (SUCCEEDED(storeHr)) {
                    st.dirty.store(true, std::memory_order_release);
                } else if (storeHr != E_INVALIDARG) {
                    dbgLogInfo("[PSOCache] StorePipeline(G,%s) hr=0x%08X",
                               wideToUtf8(nameW).c_str(), static_cast<unsigned>(storeHr));
                }
            }
        }
    }
    return S_OK;
}

HRESULT getOrCreateComputePso(ID3D12Device* device,
                              const Key128& key,
                              const D3D12_COMPUTE_PIPELINE_STATE_DESC& desc,
                              REFIID riid,
                              void** ppPipelineState) {
    if (!device || !ppPipelineState) return E_INVALIDARG;
    *ppPipelineState = nullptr;

    auto& st = state();
    const std::wstring nameW = formatKeyHexW(key);

    {
        std::shared_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            const HRESULT loadHr = st.pipelineLib->LoadComputePipeline(
                nameW.c_str(), &desc, riid, ppPipelineState);
            if (SUCCEEDED(loadHr) && *ppPipelineState) {
                st.psoHits.fetch_add(1, std::memory_order_relaxed);
                return S_OK;
            }
            if (loadHr != E_INVALIDARG &&
                loadHr != D3D12_ERROR_DRIVER_VERSION_MISMATCH &&
                loadHr != D3D12_ERROR_ADAPTER_NOT_FOUND) {
                dbgLogInfo("[PSOCache] LoadComputePipeline(%s) hr=0x%08X",
                           wideToUtf8(nameW).c_str(), static_cast<unsigned>(loadHr));
            }
        }
    }

    st.psoMisses.fetch_add(1, std::memory_order_relaxed);
    const HRESULT createHr = device->CreateComputePipelineState(&desc, riid, ppPipelineState);
    if (FAILED(createHr) || !*ppPipelineState) {
        return createHr;
    }

    {
        std::unique_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            IUnknown* unk = static_cast<IUnknown*>(*ppPipelineState);
            ComPtr<ID3D12PipelineState> pso;
            if (SUCCEEDED(unk->QueryInterface(IID_PPV_ARGS(&pso))) && pso) {
                const HRESULT storeHr = st.pipelineLib->StorePipeline(nameW.c_str(), pso.Get());
                if (SUCCEEDED(storeHr)) {
                    st.dirty.store(true, std::memory_order_release);
                } else if (storeHr != E_INVALIDARG) {
                    dbgLogInfo("[PSOCache] StorePipeline(C,%s) hr=0x%08X",
                               wideToUtf8(nameW).c_str(), static_cast<unsigned>(storeHr));
                }
            }
        }
    }
    return S_OK;
}

HRESULT getOrCreatePipelineStream(ID3D12Device2* device2,
                                  const Key128& key,
                                  const D3D12_PIPELINE_STATE_STREAM_DESC& streamDesc,
                                  REFIID riid,
                                  void** ppPipelineState) {
    if (!device2 || !ppPipelineState) return E_INVALIDARG;
    *ppPipelineState = nullptr;

    auto& st = state();
    const std::wstring nameW = formatKeyHexW(key);

    // 1) 共享锁尝试从 PipelineLibrary1 加载
    {
        std::shared_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            const HRESULT loadHr = st.pipelineLib->LoadPipeline(
                nameW.c_str(), &streamDesc, riid, ppPipelineState);
            if (SUCCEEDED(loadHr) && *ppPipelineState) {
                st.psoHits.fetch_add(1, std::memory_order_relaxed);
                return S_OK;
            }
            if (loadHr != E_INVALIDARG &&
                loadHr != D3D12_ERROR_DRIVER_VERSION_MISMATCH &&
                loadHr != D3D12_ERROR_ADAPTER_NOT_FOUND) {
                dbgLogInfo("[PSOCache] LoadPipeline(%s) hr=0x%08X",
                           wideToUtf8(nameW).c_str(), static_cast<unsigned>(loadHr));
            }
        }
    }

    // 2) 未命中：回退创建 PipelineState Stream PSO
    st.psoMisses.fetch_add(1, std::memory_order_relaxed);
    const HRESULT createHr = device2->CreatePipelineState(&streamDesc, riid, ppPipelineState);
    if (FAILED(createHr) || !*ppPipelineState) {
        return createHr;
    }

    // 3) 独占锁存入 PipelineLibrary（忽略重复键 E_INVALIDARG）
    {
        std::unique_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            IUnknown* unk = static_cast<IUnknown*>(*ppPipelineState);
            ComPtr<ID3D12PipelineState> pso;
            if (SUCCEEDED(unk->QueryInterface(IID_PPV_ARGS(&pso))) && pso) {
                const HRESULT storeHr = st.pipelineLib->StorePipeline(nameW.c_str(), pso.Get());
                if (SUCCEEDED(storeHr)) {
                    st.dirty.store(true, std::memory_order_release);
                } else if (storeHr != E_INVALIDARG) {
                    dbgLogInfo("[PSOCache] StorePipeline(S,%s) hr=0x%08X",
                               wideToUtf8(nameW).c_str(), static_cast<unsigned>(storeHr));
                }
            }
        }
    }
    return S_OK;
}

// ---------------------------------------------------------------------------
// 纯单元自检
// ---------------------------------------------------------------------------
bool selfTest(std::string* outError) {
    auto fail = [outError](const std::string& msg) {
        if (outError) *outError = msg;
        return false;
    };

    // 1) IEEE 802.3 CRC32 标准向量："123456789" == 0xCBF43926
    const char* vec = "123456789";
    const uint32_t gotCrc = crc32(vec, 9);
    if (gotCrc != 0xCBF43926u) {
        return fail("CRC32 vector mismatch: got " + std::to_string(gotCrc));
    }

    // 2) CacheHeader 校验：正常 / magic / version / LUID / driver / CRC bit flip
    const uint8_t samplePayload[] = {0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80};
    CacheHeader id{};
    id.magic = kCacheMagic;
    id.version = kCacheVersion;
    id.headerSize = sizeof(CacheHeader);
    id.adapterLuidLow = 0x11223344u;
    id.adapterLuidHigh = 0x00000005;
    id.vendorId = 0x10DEu;
    id.deviceId = 0x2684u;
    id.subSysId = 0x12345678u;
    id.revision = 0xA1u;
    id.umdDriverVersion = 0x001F0000000F0001ll;
    id.featureLevel = static_cast<uint32_t>(D3D_FEATURE_LEVEL_12_1);
    id.debugFlags = 0u;
    id.payloadSize = sizeof(samplePayload);
    id.payloadCrc32 = crc32(samplePayload, sizeof(samplePayload));

    std::string reason;
    if (!validateCacheHeader(id, id, samplePayload, sizeof(samplePayload), &reason)) {
        return fail("valid header rejected: " + reason);
    }

    {
        CacheHeader bad = id;
        bad.magic ^= 1u;
        if (validateCacheHeader(bad, id, samplePayload, sizeof(samplePayload))) {
            return fail("corrupted magic accepted");
        }
    }
    {
        CacheHeader bad = id;
        bad.version += 1u;
        if (validateCacheHeader(bad, id, samplePayload, sizeof(samplePayload))) {
            return fail("wrong version accepted");
        }
    }
    {
        CacheHeader bad = id;
        bad.adapterLuidLow ^= 0xFFu;
        if (validateCacheHeader(bad, id, samplePayload, sizeof(samplePayload))) {
            return fail("wrong LUID accepted");
        }
    }
    {
        CacheHeader bad = id;
        bad.umdDriverVersion += 1;
        if (validateCacheHeader(bad, id, samplePayload, sizeof(samplePayload))) {
            return fail("wrong driver version accepted");
        }
    }
    {
        uint8_t flipped[sizeof(samplePayload)];
        std::memcpy(flipped, samplePayload, sizeof(samplePayload));
        flipped[3] ^= 0x01u;
        if (validateCacheHeader(id, id, flipped, sizeof(flipped))) {
            return fail("CRC32 bit-flip accepted");
        }
    }

    // 3) Shader Key 敏感性与 define 顺序无关性
    const char* srcA = "float4 main() : SV_Target { return 1; }";
    const char* srcB = "float4 main() : SV_Target { return 0; }";
    const D3D_SHADER_MACRO defs1[] = {{"ALPHA", "1"}, {"BETA", "2"}, {nullptr, nullptr}};
    const D3D_SHADER_MACRO defs2[] = {{"BETA", "2"}, {"ALPHA", "1"}, {nullptr, nullptr}};
    const D3D_SHADER_MACRO defs3[] = {{"ALPHA", "2"}, {"BETA", "2"}, {nullptr, nullptr}};

    const Key128 kBase   = computeShaderKey(srcA, std::strlen(srcA), defs1, "main", "ps_5_0", 0);
    const Key128 kReord  = computeShaderKey(srcA, std::strlen(srcA), defs2, "main", "ps_5_0", 0);
    const Key128 kDefVal = computeShaderKey(srcA, std::strlen(srcA), defs3, "main", "ps_5_0", 0);
    const Key128 kEntry  = computeShaderKey(srcA, std::strlen(srcA), defs1, "main2", "ps_5_0", 0);
    const Key128 kTarget = computeShaderKey(srcA, std::strlen(srcA), defs1, "main", "vs_5_0", 0);
    const Key128 kFlag   = computeShaderKey(srcA, std::strlen(srcA), defs1, "main", "ps_5_0", D3DCOMPILE_DEBUG);
    const Key128 kSrc    = computeShaderKey(srcB, std::strlen(srcB), defs1, "main", "ps_5_0", 0);

    if (kBase != kReord)  return fail("shader key depends on define order");
    if (kBase == kDefVal) return fail("shader key insensitive to define value");
    if (kBase == kEntry)  return fail("shader key insensitive to entryPoint");
    if (kBase == kTarget) return fail("shader key insensitive to target");
    if (kBase == kFlag)   return fail("shader key insensitive to flags");
    if (kBase == kSrc)    return fail("shader key insensitive to source");

    // 4) 原子临时文件读写 + DXBC 存储/读取/损坏拒绝（隔离临时目录，测试后清理）
    wchar_t tempBase[MAX_PATH];
    const DWORD tempLen = GetTempPathW(MAX_PATH, tempBase);
    if (tempLen == 0 || tempLen >= MAX_PATH) {
        return fail("GetTempPathW failed");
    }
    wchar_t uniqueName[96];
    swprintf_s(uniqueName, L"dx12mc_psocache_test_%lu_%llu",
               static_cast<unsigned long>(GetCurrentProcessId()),
               static_cast<unsigned long long>(GetTickCount64()));
    const std::wstring testDir = joinPath(tempBase, uniqueName);
    const std::wstring testDxbcDir = joinPath(testDir, L"dxbc");

    if (!createDirectoriesRecursive(testDxbcDir)) {
        deleteDirectoryRecursive(testDir);
        return fail("failed to create temp test directory");
    }

    bool ok = true;
    std::string testErr;

    // 原子文件 round-trip
    const std::wstring atomicPath = joinPath(testDir, L"atomic_test.bin");
    if (!writeFileAtomic(atomicPath, &id, sizeof(id), samplePayload, sizeof(samplePayload))) {
        ok = false;
        testErr = "writeFileAtomic failed";
    } else {
        std::vector<uint8_t> readBack;
        if (!readFileAll(atomicPath, readBack) ||
            readBack.size() != sizeof(CacheHeader) + sizeof(samplePayload)) {
            ok = false;
            testErr = "atomic round-trip size mismatch";
        } else {
            CacheHeader hdrBack{};
            std::memcpy(&hdrBack, readBack.data(), sizeof(hdrBack));
            if (!validateCacheHeader(hdrBack, id,
                                     readBack.data() + sizeof(CacheHeader),
                                     sizeof(samplePayload), &reason)) {
                ok = false;
                testErr = "atomic round-trip header invalid: " + reason;
            }
        }
    }

    // DXBC 缓存 store / load / corruption rejection
    if (ok) {
        const uint8_t fakeDxbc[] = {'D', 'X', 'B', 'C', 1, 2, 3, 4, 5, 6, 7, 8};
        if (!writeDxbcFile(testDxbcDir, kBase, fakeDxbc, sizeof(fakeDxbc))) {
            ok = false;
            testErr = "writeDxbcFile failed";
        } else {
            std::vector<uint8_t> loaded;
            if (!readDxbcFile(testDxbcDir, kBase, loaded) ||
                loaded.size() != sizeof(fakeDxbc) ||
                std::memcmp(loaded.data(), fakeDxbc, sizeof(fakeDxbc)) != 0) {
                ok = false;
                testErr = "readDxbcFile round-trip mismatch";
            } else {
                // 翻转 payload 最后一字节，验证被拒绝并删除
                const std::wstring entryPath = makeDxbcPath(testDxbcDir, kBase);
                std::vector<uint8_t> raw;
                if (!readFileAll(entryPath, raw) || raw.empty()) {
                    ok = false;
                    testErr = "failed to read dxbc file for corruption test";
                } else {
                    raw.back() ^= 0x80u;
                    writeFileAtomic(entryPath, nullptr, 0, raw.data(), raw.size());
                    if (readDxbcFile(testDxbcDir, kBase, loaded)) {
                        ok = false;
                        testErr = "corrupted dxbc file was accepted";
                    }
                }
            }
        }
    }

    // 5) flushIfDirty 防抖逻辑 & 并发读写压力测试（2 写 + 2 读，零损坏/崩溃）
    if (ok) {
        std::atomic<bool> mockDirty{false};
        std::atomic<uint64_t> mockLastTick{0};
        if (shouldFlushNow(mockDirty, mockLastTick, 10000, 5000)) {
            ok = false;
            testErr = "shouldFlushNow returned true when not dirty";
        }
        if (ok) {
            mockDirty.store(true, std::memory_order_relaxed);
            if (!shouldFlushNow(mockDirty, mockLastTick, 10000, 5000)) {
                ok = false;
                testErr = "shouldFlushNow returned false on first dirty flush";
            }
        }
        if (ok) {
            mockLastTick.store(10000, std::memory_order_relaxed);
            if (shouldFlushNow(mockDirty, mockLastTick, 14999, 5000)) {
                ok = false;
                testErr = "shouldFlushNow ignored minIntervalMs throttle";
            }
            if (ok && !shouldFlushNow(mockDirty, mockLastTick, 15000, 5000)) {
                ok = false;
                testErr = "shouldFlushNow did not fire once minIntervalMs elapsed";
            }
        }
        if (ok && !isInitialized() && flushIfDirty(5000)) {
            ok = false;
            testErr = "flushIfDirty returned true when uninitialized";
        }
    }

    if (ok) {
        static constexpr int kKeys = 8;
        static constexpr int kIterations = 32;
        Key128 keys[kKeys];
        std::vector<uint8_t> payloads[kKeys];
        for (int i = 0; i < kKeys; ++i) {
            const std::string tag = "concurrent_key_" + std::to_string(i);
            keys[i] = computeShaderKey(tag.data(), tag.size(), nullptr, "main", "ps_5_0",
                                       static_cast<UINT>(i));
            payloads[i].resize(64 + static_cast<size_t>(i) * 8);
            for (size_t j = 0; j < payloads[i].size(); ++j) {
                payloads[i][j] = static_cast<uint8_t>((i * 31u + j * 17u) & 0xFFu);
            }
        }

        std::atomic<bool> stopReaders{false};
        std::atomic<bool> corruptDetected{false};
        std::vector<std::thread> writers;
        std::vector<std::thread> readers;

        for (int w = 0; w < 2; ++w) {
            writers.emplace_back([&, w]() {
                for (int iter = 0; iter < kIterations; ++iter) {
                    const int idx = (w + iter * 2) % kKeys;
                    writeDxbcFile(testDxbcDir, keys[idx], payloads[idx].data(), payloads[idx].size());
                }
            });
        }
        for (int r = 0; r < 2; ++r) {
            readers.emplace_back([&, r]() {
                std::vector<uint8_t> loaded;
                int iter = 0;
                while (!stopReaders.load(std::memory_order_acquire)) {
                    const int idx = (r + iter++) % kKeys;
                    if (readDxbcFile(testDxbcDir, keys[idx], loaded)) {
                        if (loaded.size() != payloads[idx].size() ||
                            std::memcmp(loaded.data(), payloads[idx].data(), payloads[idx].size()) != 0) {
                            corruptDetected.store(true, std::memory_order_release);
                            return;
                        }
                    }
                }
            });
        }

        for (auto& t : writers) t.join();
        stopReaders.store(true, std::memory_order_release);
        for (auto& t : readers) t.join();

        if (corruptDetected.load(std::memory_order_acquire)) {
            ok = false;
            testErr = "concurrent dxbc read detected corrupted payload";
        } else {
            std::vector<uint8_t> loaded;
            for (int i = 0; i < kKeys; ++i) {
                if (!readDxbcFile(testDxbcDir, keys[i], loaded) ||
                    loaded.size() != payloads[i].size() ||
                    std::memcmp(loaded.data(), payloads[i].data(), payloads[i].size()) != 0) {
                    ok = false;
                    testErr = "post-concurrency dxbc verification failed for key " + std::to_string(i);
                    break;
                }
            }
        }
    }

    // 6) Stream PSO Key 稳定性、字段敏感性与未初始化调用安全性
    if (ok) {
        struct TestStream {
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_ROOT_SIGNATURE; ID3D12RootSignature* inner{}; } rs;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_AS; D3D12_SHADER_BYTECODE inner{}; } as;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_MS; D3D12_SHADER_BYTECODE inner{}; } ms;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_PS; D3D12_SHADER_BYTECODE inner{}; } ps;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_BLEND; D3D12_BLEND_DESC inner{}; } blend;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_RASTERIZER; D3D12_RASTERIZER_DESC inner{}; } rast;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL; D3D12_DEPTH_STENCIL_DESC inner{}; } ds;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_PRIMITIVE_TOPOLOGY; D3D12_PRIMITIVE_TOPOLOGY_TYPE inner{}; } topo;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_RENDER_TARGET_FORMATS; D3D12_RT_FORMAT_ARRAY inner{}; } rtf;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL_FORMAT; DXGI_FORMAT inner{}; } dsv;
        };

        const uint8_t blobA[] = { 'D', 'X', 'I', 'L', 1, 2, 3, 4 };
        const uint8_t blobACopy[] = { 'D', 'X', 'I', 'L', 1, 2, 3, 4 };
        const uint8_t blobB[] = { 'D', 'X', 'I', 'L', 1, 2, 3, 5 };

        TestStream s1{};
        s1.rs.inner = reinterpret_cast<ID3D12RootSignature*>(0x1000);
        s1.as.inner = { blobA, sizeof(blobA) };
        s1.ms.inner = { blobA, sizeof(blobA) };
        s1.ps.inner = { blobA, sizeof(blobA) };
        s1.blend.inner.RenderTarget[0].BlendEnable = FALSE;
        s1.rast.inner.CullMode = D3D12_CULL_MODE_BACK;
        s1.rast.inner.FrontCounterClockwise = TRUE;
        s1.ds.inner.DepthEnable = TRUE;
        s1.ds.inner.DepthFunc = D3D12_COMPARISON_FUNC_LESS_EQUAL;
        s1.topo.inner = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
        s1.rtf.inner.NumRenderTargets = 1;
        s1.rtf.inner.RTFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
        s1.dsv.inner = DXGI_FORMAT_D32_FLOAT;

        const char* rsId = "test_mesh_rs";
        const D3D12_PIPELINE_STATE_STREAM_DESC d1{ sizeof(s1), &s1 };
        const Key128 k1 = computePipelineStreamKey(d1, rsId, std::strlen(rsId), 0);

        // Same content at different pointer addresses must produce identical key.
        TestStream sSame = s1;
        sSame.rs.inner = reinterpret_cast<ID3D12RootSignature*>(0x2000);
        sSame.as.inner = { blobACopy, sizeof(blobACopy) };
        const D3D12_PIPELINE_STATE_STREAM_DESC dSame{ sizeof(sSame), &sSame };
        if (computePipelineStreamKey(dSame, rsId, std::strlen(rsId), 0) != k1) {
            ok = false;
            testErr = "stream PSO key depends on raw pointer address";
        }

        // Changing DXIL bytes, blend, depth, cull/flipY, topology, rtFormat, dsFormat, or variantTag must change key.
        auto checkDistinct = [&](const TestStream& s, const char* label, const char* id = nullptr, uint32_t tag = 0) {
            if (!ok) return;
            const char* useId = id ? id : rsId;
            const D3D12_PIPELINE_STATE_STREAM_DESC d{ sizeof(s), const_cast<TestStream*>(&s) };
            if (computePipelineStreamKey(d, useId, std::strlen(useId), tag) == k1) {
                ok = false;
                testErr = std::string("stream PSO key insensitive to ") + label;
            }
        };

        TestStream s;
        s = s1; s.ps.inner = { blobB, sizeof(blobB) };
        checkDistinct(s, "PS DXIL bytes");
        s = s1; s.blend.inner.RenderTarget[0].BlendEnable = TRUE;
        checkDistinct(s, "blend state");
        s = s1; s.ds.inner.DepthFunc = D3D12_COMPARISON_FUNC_GREATER_EQUAL;
        checkDistinct(s, "depth func");
        s = s1; s.rast.inner.CullMode = D3D12_CULL_MODE_NONE;
        checkDistinct(s, "cull mode");
        s = s1; s.rast.inner.FrontCounterClockwise = FALSE;
        checkDistinct(s, "flipY winding");
        s = s1; s.topo.inner = D3D12_PRIMITIVE_TOPOLOGY_TYPE_LINE;
        checkDistinct(s, "topology");
        s = s1; s.rtf.inner.RTFormats[0] = DXGI_FORMAT_R16G16B16A16_FLOAT;
        checkDistinct(s, "RT format");
        s = s1; s.dsv.inner = DXGI_FORMAT_UNKNOWN;
        checkDistinct(s, "DS format");
        checkDistinct(s1, "rootSigId", "test_mesh_rs_v2", 0);
        checkDistinct(s1, "variantTag", rsId, 1);

        // Safe when called with null device / uninitialized cache.
        if (ok) {
            ComPtr<ID3D12PipelineState> nullPso;
            if (SUCCEEDED(getOrCreatePipelineStream(nullptr, k1, d1, IID_PPV_ARGS(&nullPso)))) {
                ok = false;
                testErr = "getOrCreatePipelineStream succeeded with null device";
            }
        }
    }

    deleteDirectoryRecursive(testDir);
    if (!ok) return fail(testErr);
    return true;
}

} // namespace dx12mc::psocache
