// JNI 桥接层（P3 查询池与 P33 异步渲染线程接口）。

#include "jni_bridge_p3_internal.h"
#include "../device/dx12_timed_lock.h"

#include <cstddef>
#include <cstdint>
#include <psapi.h>
#include <string>
#include <vector>

using dx12mc_jni_p3::throwJava;

extern "C" {

// ---------------------------------------------------------------------------
// P3：timestamp query pool
// ---------------------------------------------------------------------------

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12CreateQueryPool(
    JNIEnv* env, jclass, jint size) {
    std::string err;
    dx12mc::QueryPool* pool = dx12mc::createQueryPool(size, err);
    if (!pool) { throwJava(env, "dx12CreateQueryPool: " + err); return 0; }
    return reinterpret_cast<jlong>(pool);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DestroyQueryPool(
    JNIEnv*, jclass, jlong pool) {
    dx12mc::destroyQueryPool(reinterpret_cast<dx12mc::QueryPool*>(pool));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12WriteTimestamp(
    JNIEnv* env, jclass, jlong ctx, jlong pool, jint index) {
    std::string err;
    if (!dx12mc::writeTimestampToPool(
            reinterpret_cast<dx12mc::CommandContext*>(ctx),
            reinterpret_cast<dx12mc::QueryPool*>(pool), index, err)) {
        throwJava(env, "dx12WriteTimestamp: " + err);
    }
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReadQueryValue(
    JNIEnv* env, jclass, jlong pool, jint index) {
    std::string err;
    long long out = 0;
    if (!dx12mc::readQueryValue(
            reinterpret_cast<dx12mc::QueryPool*>(pool), index, out, err)) {
        throwJava(env, "dx12ReadQueryValue: " + err); return 0;
    }
    return (jlong)out;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReadQueryValues(
    JNIEnv* env, jclass, jlong pool, jint start, jint count, jlongArray out) {
    std::string err;
    constexpr jint kStackQueries = 64;
    long long stackBuf[kStackQueries];
    std::vector<long long> vecBuf;
    long long* buf = stackBuf;
    if (count > kStackQueries) {
        vecBuf.resize((size_t)count);
        buf = vecBuf.data();
    }
    if (!dx12mc::readQueryValues(
            reinterpret_cast<dx12mc::QueryPool*>(pool), start, count,
            buf, err)) {
        throwJava(env, "dx12ReadQueryValues: " + err); return;
    }
    env->SetLongArrayRegion(out, 0, count, (const jlong*)buf);
}

// ===========================================================================
// P33 async：独立渲染线程接口
// ===========================================================================

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12InitAsyncRenderer(
    JNIEnv* env, jclass, jint workerCount) {
    std::string err;
    if (!dx12mc::initAsyncRenderer((UINT)workerCount)) {
        throwJava(env, "dx12InitAsyncRenderer: " + err);
    }
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DestroyAsyncRenderer(
    JNIEnv* env, jclass) {
    dx12mc::destroyAsyncRenderer();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderBeginFrame(
    JNIEnv* env, jclass, jlong ctx) {
    std::string err;
    bool ok = dx12mc::asyncRenderBeginFrame(
        reinterpret_cast<dx12mc::CommandContext*>(ctx), err);
    if (!ok && !err.empty()) {
        throwJava(env, "dx12AsyncRenderBeginFrame: " + err);
    }
    return ok;
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderBeginFrameAndFence(
    JNIEnv* env, jclass, jlong ctx) {
    auto* c = reinterpret_cast<dx12mc::CommandContext*>(ctx);
    std::string err;
    if (!dx12mc::asyncRenderBeginFrame(c, err)) {
        if (!err.empty()) {
            throwJava(env, "dx12AsyncRenderBeginFrameAndFence: " + err);
        }
        return static_cast<jlong>(-1);
    }
    if (!dx12mc::asyncRenderWaitRecordingReady(c, 5000ULL)) {
        dx12mc::clearAsyncRenderCtx();
        return static_cast<jlong>(-2);
    }
    return static_cast<jlong>(dx12mc::currentQueueFenceValue());
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderWaitComplete(
    JNIEnv* env, jclass, jlong ctx, jlong timeoutMs) {
    std::string err;
    bool ok = dx12mc::asyncRenderWaitComplete(
        reinterpret_cast<dx12mc::CommandContext*>(ctx),
        (UINT64)timeoutMs, err);
    if (!ok && !err.empty()) {
        throwJava(env, "dx12AsyncRenderWaitComplete: " + err);
    }
    return ok;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderIsRecordingReady(
    JNIEnv* env, jclass, jlong ctx) {
    return dx12mc::asyncRenderIsRecordingReady(
        reinterpret_cast<dx12mc::CommandContext*>(ctx));
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderWaitRecordingReady(
    JNIEnv* env, jclass, jlong ctx, jlong timeoutMs) {
    return dx12mc::asyncRenderWaitRecordingReady(
        reinterpret_cast<dx12mc::CommandContext*>(ctx), (UINT64)timeoutMs)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncSendCommandsReady(
    JNIEnv* env, jclass, jlong ctx) {
    dx12mc::asyncSendCommandsReady(
        reinterpret_cast<dx12mc::CommandContext*>(ctx));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ClearAsyncRenderCtx(
    JNIEnv* env, jclass) {
    dx12mc::clearAsyncRenderCtx();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12IsListOpen(
    JNIEnv*, jclass, jlong ctx) {
    return dx12mc::isListOpen(reinterpret_cast<dx12mc::CommandContext*>(ctx)) ? JNI_TRUE : JNI_FALSE;
}

static std::atomic<DWORD> gRenderWin32Tid{0};

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12QueryThreadCycleTime(JNIEnv*, jclass) {
    if (gRenderWin32Tid.load(std::memory_order_relaxed) == 0) {
        gRenderWin32Tid.store(GetCurrentThreadId(), std::memory_order_relaxed);
    }
    ULONG64 cycles = 0;
    QueryThreadCycleTime(GetCurrentThread(), &cycles);
    return static_cast<jlong>(cycles);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12QueryThreadOsStats(
    JNIEnv* env, jclass, jlongArray outArr) {
    if (!outArr || env->GetArrayLength(outArr) < 4) return;
    if (gRenderWin32Tid.load(std::memory_order_relaxed) == 0) {
        gRenderWin32Tid.store(GetCurrentThreadId(), std::memory_order_relaxed);
    }
    ULONG64 cycles = 0;
    QueryThreadCycleTime(GetCurrentThread(), &cycles);
    PROCESS_MEMORY_COUNTERS pmc{};
    pmc.cb = sizeof(pmc);
    DWORD pageFaults = 0;
    if (K32GetProcessMemoryInfo(GetCurrentProcess(), &pmc, sizeof(pmc))) {
        pageFaults = pmc.PageFaultCount;
    }
    FILETIME ftCreate{}, ftExit{}, ftKernel{}, ftUser{};
    uint64_t kernel100ns = 0;
    uint64_t user100ns = 0;
    if (GetThreadTimes(GetCurrentThread(), &ftCreate, &ftExit, &ftKernel, &ftUser)) {
        kernel100ns = (static_cast<uint64_t>(ftKernel.dwHighDateTime) << 32) | ftKernel.dwLowDateTime;
        user100ns = (static_cast<uint64_t>(ftUser.dwHighDateTime) << 32) | ftUser.dwLowDateTime;
    }
    jlong vals[4] = {
        static_cast<jlong>(cycles),
        static_cast<jlong>(pageFaults),
        static_cast<jlong>(kernel100ns),
        static_cast<jlong>(user100ns)
    };
    env->SetLongArrayRegion(outArr, 0, 4, vals);
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12QueryContextSwitches(JNIEnv*, jclass) {
#if defined(_WIN64)
    struct Dx12UnicodeString {
        USHORT Length;
        USHORT MaximumLength;
        PWSTR Buffer;
    };
    struct Dx12ClientId {
        HANDLE UniqueProcess;
        HANDLE UniqueThread;
    };
    struct Dx12SysThreadInfo {
        LARGE_INTEGER KernelTime;
        LARGE_INTEGER UserTime;
        LARGE_INTEGER CreateTime;
        ULONG WaitTime;
        PVOID StartAddress;
        Dx12ClientId ClientId;
        LONG Priority;
        LONG BasePriority;
        ULONG ContextSwitches;
        ULONG ThreadState;
        ULONG WaitReason;
    };
    struct Dx12SysProcInfo {
        ULONG NextEntryOffset;
        ULONG NumberOfThreads;
        LARGE_INTEGER WorkingSetPrivateSize;
        ULONG HardFaultCount;
        ULONG NumberOfThreadsHighWatermark;
        ULONGLONG CycleTime;
        LARGE_INTEGER CreateTime;
        LARGE_INTEGER UserTime;
        LARGE_INTEGER KernelTime;
        Dx12UnicodeString ImageName;
        LONG BasePriority;
        HANDLE UniqueProcessId;
        HANDLE InheritedFromUniqueProcessId;
        ULONG HandleCount;
        ULONG SessionId;
        ULONG_PTR UniqueProcessKey;
        SIZE_T PeakVirtualSize;
        SIZE_T VirtualSize;
        ULONG PageFaultCount;
        SIZE_T PeakWorkingSetSize;
        SIZE_T WorkingSetSize;
        SIZE_T QuotaPeakPagedPoolUsage;
        SIZE_T QuotaPagedPoolUsage;
        SIZE_T QuotaPeakNonPagedPoolUsage;
        SIZE_T QuotaNonPagedPoolUsage;
        SIZE_T PagefileUsage;
        SIZE_T PeakPagefileUsage;
        SIZE_T PrivatePageCount;
        LARGE_INTEGER ReadOperationCount;
        LARGE_INTEGER WriteOperationCount;
        LARGE_INTEGER OtherOperationCount;
        LARGE_INTEGER ReadTransferCount;
        LARGE_INTEGER WriteTransferCount;
        LARGE_INTEGER OtherTransferCount;
    };
    static_assert(sizeof(Dx12SysThreadInfo) == 0x50, "x64 SYSTEM_THREAD_INFORMATION size");
    static_assert(offsetof(Dx12SysThreadInfo, ClientId) == 0x28, "x64 ClientId offset");
    static_assert(offsetof(Dx12SysThreadInfo, ContextSwitches) == 0x40, "x64 ContextSwitches offset");
    static_assert(offsetof(Dx12SysProcInfo, UniqueProcessId) == 0x50, "x64 UniqueProcessId offset");
    static_assert(sizeof(Dx12SysProcInfo) == 0x100, "x64 SYSTEM_PROCESS_INFORMATION size");

    using NtQuerySysInfoFn = LONG(NTAPI*)(ULONG, PVOID, ULONG, PULONG);
    static const NtQuerySysInfoFn sNtQuery = []() -> NtQuerySysInfoFn {
        HMODULE ntdll = GetModuleHandleW(L"ntdll.dll");
        return ntdll ? reinterpret_cast<NtQuerySysInfoFn>(
            GetProcAddress(ntdll, "NtQuerySystemInformation")) : nullptr;
    }();
    if (!sNtQuery) return -1;

    constexpr ULONG kSystemProcessInformation = 5;
    constexpr LONG kStatusInfoLengthMismatch = static_cast<LONG>(0xC0000004L);
    constexpr size_t kMaxBufBytes = 16u * 1024u * 1024u;
    thread_local std::vector<BYTE> tBuf(256u * 1024u);

    ULONG retLen = 0;
    LONG status = kStatusInfoLengthMismatch;
    for (int attempt = 0; attempt < 5; ++attempt) {
        status = sNtQuery(kSystemProcessInformation, tBuf.data(),
            static_cast<ULONG>(tBuf.size()), &retLen);
        if (status != kStatusInfoLengthMismatch) break;
        const size_t nextSize = (retLen > tBuf.size() ? static_cast<size_t>(retLen) : tBuf.size() * 2) + 65536u;
        if (nextSize > kMaxBufBytes) return -1;
        tBuf.resize(nextSize);
    }
    if (status < 0) return -1;

    const uintptr_t myPid = static_cast<uintptr_t>(GetCurrentProcessId());
    const DWORD recordedTid = gRenderWin32Tid.load(std::memory_order_relaxed);
    const uintptr_t myTid = static_cast<uintptr_t>(recordedTid ? recordedTid : GetCurrentThreadId());
    const size_t limit = (retLen > 0 && retLen <= tBuf.size()) ? static_cast<size_t>(retLen) : tBuf.size();
    size_t offset = 0;
    while (offset + sizeof(Dx12SysProcInfo) <= limit) {
        const auto* proc = reinterpret_cast<const Dx12SysProcInfo*>(tBuf.data() + offset);
        if (reinterpret_cast<uintptr_t>(proc->UniqueProcessId) == myPid) {
            const size_t threadsOff = offset + sizeof(Dx12SysProcInfo);
            const auto* threads = reinterpret_cast<const Dx12SysThreadInfo*>(tBuf.data() + threadsOff);
            for (ULONG i = 0; i < proc->NumberOfThreads; ++i) {
                if (threadsOff + (static_cast<size_t>(i) + 1u) * sizeof(Dx12SysThreadInfo) > limit) break;
                if (reinterpret_cast<uintptr_t>(threads[i].ClientId.UniqueThread) == myTid) {
                    return static_cast<jlong>(threads[i].ContextSwitches);
                }
            }
            return -1;
        }
        if (proc->NextEntryOffset == 0) break;
        offset += proc->NextEntryOffset;
    }
#endif
    return -1;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12QueryMutexWaitStats(
    JNIEnv* env, jclass, jlongArray outArr) {
    constexpr jsize kLen = dx12mc::kMtxCount * 2;
    if (!outArr || env->GetArrayLength(outArr) < kLen) return;
    int64_t tmp[kLen]{};
    dx12mc::readAndResetMutexWaitStats(tmp);
    env->SetLongArrayRegion(outArr, 0, kLen, reinterpret_cast<const jlong*>(tmp));
}

}  // extern "C"
