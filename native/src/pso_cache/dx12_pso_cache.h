#pragma once

// 禁用 Windows min/max 宏，避免与 std::max/std::min 冲突（须在任何
// windows.h/d3d12.h 之前定义）。
#ifndef NOMINMAX
#define NOMINMAX
#endif

// dx12-mc 持久化磁盘 PSO Library 与 Shader Bytecode（DXBC）缓存
// Wave 2-A：独立模块，零现有文件修改，MSVC /W3 /utf-8 /MD C++17。

#include <d3d12.h>
#include <dxgi1_4.h>
#include <d3dcompiler.h>
#include <wrl/client.h>

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace dx12mc::psocache {

// ---------------------------------------------------------------------------
// 常量与标识头（同时用于 shader cache identity.bin 与 pso_library.bin）
// ---------------------------------------------------------------------------
static constexpr uint32_t kCacheMagic   = 0x43505844u; // "DXPC"
static constexpr uint32_t kCacheVersion = 1u;

struct CacheHeader {
    uint32_t magic;            // kCacheMagic ("DXPC")
    uint32_t version;          // kCacheVersion (1)
    uint32_t headerSize;       // sizeof(CacheHeader)
    uint32_t adapterLuidLow;
    int32_t  adapterLuidHigh;
    uint32_t vendorId;
    uint32_t deviceId;
    uint32_t subSysId;
    uint32_t revision;
    uint32_t pad0;             // explicit alignment padding (0)
    int64_t  umdDriverVersion; // LARGE_INTEGER.QuadPart (fallback 0 if unsupported)
    uint32_t featureLevel;     // D3D_FEATURE_LEVEL_11_0 .. 12_2
    uint32_t debugFlags;       // debugShaders ? 1u : 0u
    uint64_t payloadSize;
    uint32_t payloadCrc32;     // IEEE 802.3 CRC32 over payload bytes
    uint32_t reserved;         // 0
};
static_assert(sizeof(CacheHeader) == 72, "CacheHeader must remain 72 bytes packed");

struct Key128 {
    uint64_t lo = 0;
    uint64_t hi = 0;

    bool operator==(const Key128& o) const noexcept { return lo == o.lo && hi == o.hi; }
    bool operator!=(const Key128& o) const noexcept { return !(*this == o); }
};

struct CacheStats {
    uint64_t shaderHits   = 0;
    uint64_t shaderMisses = 0;
    uint64_t psoHits      = 0;
    uint64_t psoMisses    = 0;
};

// ---------------------------------------------------------------------------
// 生命周期
// ---------------------------------------------------------------------------
// cacheDirOverride 解析优先级：
//   1) cacheDirOverride（非空）
//   2) 环境变量 DX12_CACHE_DIR（非空）
//   3) %LOCALAPPDATA%\DirectXmod\cache\
//   4) 全部不可写时安全降级为内存/直通模式（不崩溃）
bool init(ID3D12Device* device,
          IDXGIAdapter* adapter,
          const wchar_t* cacheDirOverride = nullptr,
          bool debugShaders = false);

// 仅在 pso library 有新增 PSO（dirty）时执行 GetSerializedSize + Serialize + 原子替换。
bool flush();

// 非阻塞防抖刷盘：仅在 dirty 且距上次刷盘已满 minIntervalMs 时唤醒后台低优先级刷盘线程。
// 调用线程绝不执行 Serialize / CRC32 / 磁盘 I/O（< 100 ns 无锁返回）。
bool flushIfDirty(uint64_t minIntervalMs = 5000);

// 调用 flush() 并释放所有 D3D12 / PipelineLibrary 引用。可重复调用或未 init 调用。
void shutdown();

bool isInitialized();
std::wstring getCacheDir();
CacheStats getStats();

// ---------------------------------------------------------------------------
// 哈希与校验工具
// ---------------------------------------------------------------------------
uint64_t hashBytes64(const void* data, size_t len, uint64_t seed = 0xcbf29ce484222325ull);
uint32_t crc32(const void* data, size_t len, uint32_t initial = 0u);

// 校验 CacheHeader 与期望设备身份 + 实际 payload 字节数及 IEEE CRC32。
bool validateCacheHeader(const CacheHeader& actual,
                         const CacheHeader& expectedIdentity,
                         const void* payload,
                         size_t actualPayloadSize,
                         std::string* outReason = nullptr);

// ---------------------------------------------------------------------------
// Shader Bytecode Disk Cache（<cacheDir>\dxbc\<hash16>.dxbc）
// ---------------------------------------------------------------------------
Key128 computeShaderKey(const char* source,
                        size_t sourceLen,
                        const D3D_SHADER_MACRO* defines,
                        const char* entryPoint,
                        const char* target,
                        UINT flags);

bool loadShaderBytecode(const Key128& key, std::vector<uint8_t>& outBytes);
bool storeShaderBytecode(const Key128& key, const void* bytes, size_t size);

// 命中时通过 D3DCreateBlob 返回标准 ID3DBlob*；未命中时调用 D3DCompile 并在成功后落盘。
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
                            ID3DBlob** ppErrorMsgs);

// ---------------------------------------------------------------------------
// Pipeline Library（ID3D12PipelineLibrary1，<cacheDir>\pso_library.bin）
// ---------------------------------------------------------------------------
Key128 computeGraphicsPsoKey(const D3D12_GRAPHICS_PIPELINE_STATE_DESC& desc,
                             const void* rootSigId,
                             size_t rootSigIdLen,
                             uint32_t variantTag = 0);

Key128 computeComputePsoKey(const D3D12_COMPUTE_PIPELINE_STATE_DESC& desc,
                            const void* rootSigId,
                            size_t rootSigIdLen,
                            uint32_t variantTag = 0);

Key128 computePipelineStreamKey(const D3D12_PIPELINE_STATE_STREAM_DESC& streamDesc,
                                const void* rootSigId,
                                size_t rootSigIdLen,
                                uint32_t variantTag = 0);

HRESULT getOrCreateGraphicsPso(ID3D12Device* device,
                               const Key128& key,
                               const D3D12_GRAPHICS_PIPELINE_STATE_DESC& desc,
                               REFIID riid,
                               void** ppPipelineState);

HRESULT getOrCreateComputePso(ID3D12Device* device,
                              const Key128& key,
                              const D3D12_COMPUTE_PIPELINE_STATE_DESC& desc,
                              REFIID riid,
                              void** ppPipelineState);

HRESULT getOrCreatePipelineStream(ID3D12Device2* device2,
                                  const Key128& key,
                                  const D3D12_PIPELINE_STATE_STREAM_DESC& streamDesc,
                                  REFIID riid,
                                  void** ppPipelineState);

// ---------------------------------------------------------------------------
// 纯单元自检（供 dx12_bench.exe --wave=unit 调用；不污染已初始化的全局缓存）
// ---------------------------------------------------------------------------
bool selfTest(std::string* outError = nullptr);

} // namespace dx12mc::psocache
