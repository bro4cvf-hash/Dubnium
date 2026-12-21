#include "dx12_pso_cache_internal.h"

#include "dx12_device.h"

#include <cstdio>
#include <utility>

namespace dx12mc::psocache {

CacheState::~CacheState() {
    // 若进程退出前未显式调用 shutdown()，避免在 DLL loader lock 下 join 死锁或 terminate。
    stopFlushThread.store(true, std::memory_order_release);
    flushCv.notify_all();
    if (flushThread.joinable()) {
        flushThread.detach();
    }
}

CacheState& state() {
    static CacheState s;
    return s;
}

namespace {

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

}  // namespace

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

}  // namespace dx12mc::psocache
