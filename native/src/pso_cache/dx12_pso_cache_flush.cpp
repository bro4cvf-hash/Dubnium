#include "dx12_pso_cache_internal.h"

#include "dx12_device.h"

#include <chrono>

namespace dx12mc::psocache {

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

namespace {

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

}  // namespace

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

}  // namespace dx12mc::psocache
