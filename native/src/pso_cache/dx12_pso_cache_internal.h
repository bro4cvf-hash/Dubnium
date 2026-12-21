#pragma once

#include "dx12_pso_cache.h"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <thread>
#include <vector>

namespace dx12mc::psocache {

using Microsoft::WRL::ComPtr;

// ---------------------------------------------------------------------------
// 常量
// ---------------------------------------------------------------------------
inline constexpr uint32_t kDxbcEntryMagic   = 0x43445844u; // "DXDC"
inline constexpr uint32_t kDxbcEntryVersion = 1u;

inline constexpr uint64_t kFnvOffsetBasis64 = 0xcbf29ce484222325ull;
inline constexpr uint64_t kFnvPrime64       = 0x100000001b3ull;
inline constexpr uint64_t kAltSeed64        = 0x9e3779b97f4a7c15ull;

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
// 128-bit 哈希构造器（双独立通道：FNV-1a + Sip-like mix）
// ---------------------------------------------------------------------------
class Hasher128 {
public:
    Hasher128() : lo_(kFnvOffsetBasis64), hi_(kAltSeed64) {}

    void feed(const void* data, size_t len);

    template <typename T>
    void feedPod(const T& v) {
        feed(&v, sizeof(T));
    }

    void feedU32(uint32_t v) { feedPod(v); }
    void feedU64(uint64_t v) { feedPod(v); }
    void feedI32(int32_t v)  { feedPod(v); }
    void feedCString(const char* s);
    Key128 finish() const noexcept;

private:
    uint64_t lo_;
    uint64_t hi_;
};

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

    ~CacheState();
};

CacheState& state();

// ---------------------------------------------------------------------------
// 内部跨 TU 辅助函数
// ---------------------------------------------------------------------------

// IO / 路径工具 (dx12_pso_cache_io.cpp)
std::string wideToUtf8(const std::wstring& w);
std::wstring ensureTrailingBackslash(std::wstring path);
std::wstring joinPath(const std::wstring& dir, const std::wstring& leaf);
bool createDirectoriesRecursive(const std::wstring& dirPath);
bool getEnvVarW(const wchar_t* name, std::wstring& out);
bool isDirectoryWritable(const std::wstring& dir);
std::wstring resolveCacheDir(const wchar_t* overrideDir);
bool writeFileAtomic(const std::wstring& dstPath,
                     const void* header,
                     size_t headerSize,
                     const void* payload,
                     size_t payloadSize);
bool readFileAll(const std::wstring& path, std::vector<uint8_t>& outBytes);
void deleteDxbcFilesInDir(const std::wstring& dxbcDir);
void deleteDirectoryRecursive(const std::wstring& dir);
std::wstring formatKeyHexW(const Key128& key);
std::wstring makeDxbcPath(const std::wstring& dxbcDir, const Key128& key);

// 哈希辅助 (dx12_pso_cache_hash.cpp)
void hashShaderBytecode(Hasher128& h, const D3D12_SHADER_BYTECODE& bc);
void hashBlendState(Hasher128& h, const D3D12_BLEND_DESC& b);
void hashRasterizerState(Hasher128& h, const D3D12_RASTERIZER_DESC& r);
void hashDepthStencilOp(Hasher128& h, const D3D12_DEPTH_STENCILOP_DESC& op);
void hashDepthStencilState(Hasher128& h, const D3D12_DEPTH_STENCIL_DESC& d);
void hashStreamOutputDesc(Hasher128& h, const D3D12_STREAM_OUTPUT_DESC& so);
void hashInputLayoutDesc(Hasher128& h, const D3D12_INPUT_LAYOUT_DESC& il);

// 刷盘 / 序列化 (dx12_pso_cache_flush.cpp)
bool shouldFlushNow(const std::atomic<bool>& dirty,
                    const std::atomic<uint64_t>& lastFlushTickMs,
                    uint64_t nowTickMs,
                    uint64_t minIntervalMs);
HRESULT safeSerializePipelineLibrary(ID3D12PipelineLibrary1* lib,
                                     void* dst,
                                     SIZE_T size,
                                     DWORD* outExceptionCode);
void startFlushWorker(CacheState& st);
void stopFlushWorker(CacheState& st);
bool flushLocked(CacheState& st);

// Shader DXBC 磁盘文件 (dx12_pso_cache_shader.cpp)
bool writeDxbcFile(const std::wstring& dxbcDir, const Key128& key, const void* bytes, size_t size);
bool readDxbcFile(const std::wstring& dxbcDir, const Key128& key, std::vector<uint8_t>& outBytes);

// 自检扩展 (dx12_pso_cache_selftest_extra.cpp)
bool selfTestConcurrencyAndStream(const std::wstring& testDxbcDir, std::string& outError);

}  // namespace dx12mc::psocache
