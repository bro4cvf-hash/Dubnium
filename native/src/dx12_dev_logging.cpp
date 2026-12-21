#include "dx12_device_internal.h"

namespace dx12mc {

// 毫秒时间戳（QPC），供诊断插桩打印精确阻塞点（渲染线程卡死排查用）。
double nowMs() {
    static const double sInvFreqMs = []() {
        LARGE_INTEGER f{};
        QueryPerformanceFrequency(&f);
        return (f.QuadPart > 0) ? (1000.0 / (double)f.QuadPart) : 0.0;
    }();
    LARGE_INTEGER c;
    QueryPerformanceCounter(&c);
    return (double)c.QuadPart * sInvFreqMs;
}

// P15: 日志级别 - 默认只输出 WARNING 及以上；设置环境变量 DX12_LOG_VERBOSE=1 开启 INFO/DEBUG
static int gLogLevel = 1; // WARN=1; ERR=0, WARN=1, INFO=2, DEBUG=3

// 诊断插桩：打印到 stderr（PCL 启动器会写入游戏日志；不影响 debug.log）。
// P12/P30：仅当环境变量 DX12_NATIVE_LOG_FILE 非空时镜像写入独立日志文件，
// 复用 static FILE* 句柄，避免渲染热路径每次日志的系统调用开销。
static void mirrorLogToFile(const char* line) {
    static const char* s_path = std::getenv("DX12_NATIVE_LOG_FILE");
    static FILE* s_mirrorFile = nullptr;
    if (!s_path || !*s_path) return;  // 未显式启用则不写镜像文件
    if (!s_mirrorFile) {
        s_mirrorFile = std::fopen(s_path, "a");
        if (!s_mirrorFile) return;
    }
    std::fprintf(s_mirrorFile, "%s\n", line);
    std::fflush(s_mirrorFile);
}

void dbgLog(const char* fmt, ...) {
    if (gLogLevel < 1) return; // WARN=1, ERR=0
    char line[2048];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    double t = nowMs();
    char full[2304];
    std::snprintf(full, sizeof(full), "[dx12][t=%8.1fms] %s", t, line);
    std::fprintf(stderr, "%s\n", full);
    fflush(stderr);
    mirrorLogToFile(full);
}

void dbgLogInfo(const char* fmt, ...) {
    if (gLogLevel < 2) return; // INFO=2
    char line[2048];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    double t = nowMs();
    char full[2304];
    std::snprintf(full, sizeof(full), "[dx12][t=%8.1fms] %s", t, line);
    std::fprintf(stderr, "%s\n", full);
    fflush(stderr);
    mirrorLogToFile(full);
}

void dbgLogDebug(const char* fmt, ...) {
    if (gLogLevel < 3) return; // DEBUG=3
    char line[2048];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    double t = nowMs();
    char full[2304];
    std::snprintf(full, sizeof(full), "[dx12][t=%8.1fms] %s", t, line);
    std::fprintf(stderr, "%s\n", full);
    fflush(stderr);
    mirrorLogToFile(full);
}

void setLogLevel(int level) {
    gLogLevel = (level < 0) ? 0 : (level > 3) ? 3 : level;
}

int getLogLevel() {
    return gLogLevel;
}

namespace dev {

// P44 诊断：D3D12 调试层同步消息回调。
// 仅打印 WARNING 及以上（0=CORRUPTION 1=ERROR 2=WARNING）。
DWORD gInfoQueueCookie = 0;

void CALLBACK dx12DebugMessageCallback(D3D12_MESSAGE_CATEGORY /*category*/,
    D3D12_MESSAGE_SEVERITY severity, D3D12_MESSAGE_ID id,
    LPCSTR description, void* /*context*/) {
    if ((int)severity > (int)D3D12_MESSAGE_SEVERITY_WARNING) return;
    static const char* kSev[] = { "CORRUPTION", "ERROR", "WARNING", "INFO", "MESSAGE" };
    int si = (int)severity;
    const char* sevName = (si >= 0 && si <= 4) ? kSev[si] : "?";
    char full[2304];
    std::snprintf(full, sizeof(full), "[dx12][D3D12 %s #%d] %s", sevName, (int)id,
        description ? description : "(null)");
    std::fprintf(stderr, "%s\n", full);
    std::fflush(stderr);
    mirrorLogToFile(full);
}

// P33/P44 诊断：全局未处理异常过滤器。在进程因原生异常终止前打印异常码、
// 出错地址、延迟删除状态、设备移除原因与栈回溯（模块名 + RVA）。
static LONG WINAPI dx12CrashFilter(EXCEPTION_POINTERS* ep) {
    if (ep != nullptr && ep->ExceptionRecord != nullptr) {
        EXCEPTION_RECORD* rec = ep->ExceptionRecord;
        char modPath[MAX_PATH] = "<unknown>";
        HMODULE mod = nullptr;
        if (GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                               GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                               reinterpret_cast<LPCSTR>(rec->ExceptionAddress), &mod)) {
            GetModuleFileNameA(mod, modPath, MAX_PATH);
        }
        std::fprintf(stderr,
            "[dx12] FATAL native exception code=0x%08X addr=%p tid=%lu module=%s\n",
            (unsigned)rec->ExceptionCode, rec->ExceptionAddress,
            (unsigned long)GetCurrentThreadId(), modPath);
        std::fprintf(stderr,
            "[dx12] FATAL context: pendingDeletes=%lld openList=%d flushInProgress=%ld "
            "deletingObj=%p deletingIndex=%ld deletingTotal=%ld\n",
            (long long)gPendingDeletes.size(), gOpenListCount.load(), (long)gPdInProgress,
            (void*)gPdDeletingObj, (long)gPdDeletingIndex, (long)gPdDeletingTotal);
        Dx12Object* dObj = gPdDeletingObj;
        if (dObj) {
            std::fprintf(stderr,
                "[dx12] FATAL deletingObj: kind=%d descSlot=%d resource=%p "
                "sourceTexture=%p mappedPtr=%p size=%lld\n",
                (int)dObj->kind, dObj->descSlot, (void*)dObj->resource.Get(),
                (void*)dObj->sourceTexture, dObj->mappedPtr, (long long)dObj->size);
        }
        if (gCtx.device) {
            std::fprintf(stderr, "[dx12] FATAL deviceRemovedReason=0x%08X\n",
                (unsigned)gCtx.device->GetDeviceRemovedReason());
        }
        void* frames[48];
        USHORT nframes = RtlCaptureStackBackTrace(0, 48, frames, nullptr);
        std::fprintf(stderr, "[dx12] FATAL backtrace: %u frames\n", (unsigned)nframes);
        for (USHORT i = 0; i < nframes; ++i) {
            HMODULE fm = nullptr;
            char fpath[MAX_PATH] = "<unknown>";
            unsigned long long rva = 0;
            if (GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                                   GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                                   reinterpret_cast<LPCSTR>(frames[i]), &fm)) {
                GetModuleFileNameA(fm, fpath, MAX_PATH);
                rva = (unsigned long long)((uintptr_t)frames[i] - (uintptr_t)fm);
            }
            const char* fb = fpath;
            for (const char* p = fpath; *p; ++p) {
                if (*p == '\\' || *p == '/') fb = p + 1;
            }
            std::fprintf(stderr, "  [%02u] %s+0x%llx\n",
                (unsigned)i, fb, rva);
        }
        std::fflush(stderr);
    }
    return EXCEPTION_EXECUTE_HANDLER;  // 按原行为终止进程
}

// 仅安装一次（进程级）。
void installCrashHandlerOnce() {
    static bool installed = false;
    if (installed) return;
    installed = true;
    SetUnhandledExceptionFilter(&dx12CrashFilter);
}

}  // namespace dev
}  // namespace dx12mc
