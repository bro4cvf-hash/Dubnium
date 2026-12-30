#pragma once

// Internal shared state and helper declarations for dx12_gpu_terrain*.cpp.

#include "dx12_gpu_terrain_types.h"

#include "dx12_device.h"
#include "dx12_gpu_terrain_mesh.h"
#include "dx12_pso_cache.h"

#include <d3dcompiler.h>

#include <algorithm>
#include <atomic>
#include <cassert>
#include <climits>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <intrin.h>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace dx12mc::gpu_terrain::detail {

struct TerrainState {
    std::mutex mutex;
    // Leaf mutex protecting CPU allocator, section tracking, and staging ring
    // so background upload threads never block on GPU command list recording.
    std::mutex uploadMutex;
    std::atomic<bool> ready{ false };
    bool use20ByteVerts = false;
    uint32_t vertexStride = 16;
    int maxVertices = kDefaultMaxVertices;
    int maxSections = kDefaultMaxSections;
    uint32_t maxSolidArgs = 0;
    uint32_t maxCutoutArgs = 0;
    uint32_t maxTranslucentArgs = 0;
    uint32_t sortKeyCapacity = 0;
    int flushedTranslucentSections = 0;  // protected by mutex; tracks last flushed GPU section count
    bool countsZeroed = false;           // protected by mutex; true when countBuffer is known zero
    std::string lastError;

    // Allocator state (protected by uploadMutex; active counts atomic for lock-free reads)
    std::vector<TlsfNode> tlsfNodes;
    std::vector<int> tlsfFreeNodes;
    int tlsfBins[kTlsfFlCount][kTlsfSlCount] = {};
    uint32_t tlsfFlBitmap = 0;
    uint16_t tlsfSlBitmap[kTlsfFlCount] = {};
    std::unordered_map<int, int> freeByStart;
    std::unordered_map<int, int> freeByEnd;
    std::vector<DeferredFree> deferredFrees;
    int usedVertices = 0;
    std::vector<uint8_t> sectionValid;
    std::vector<uint8_t> sectionHasTranslucent;
    std::atomic<int> activeSections{ 0 };
    std::atomic<int> activeTranslucentSections{ 0 };
    std::atomic<uint32_t> validHighWater{ 0 };
    std::atomic<uint64_t> translucentRevision{ 0 };

    // Cached translucent cull + bitonic sort state (mesh) & indirect cull state (non-mesh); protected by mutex
    bool translucentSortValid = false;
    bool indirectCullValid = false;
    uint64_t lastCullGeomRev = UINT64_MAX;
    bool lastCullHasTranslucent = false;
    ID3D12Resource* lastCullSolidRes = nullptr;
    ID3D12Resource* lastCullCutoutRes = nullptr;
    uint64_t lastSortTransRev = UINT64_MAX;
    uint32_t lastSortSectionCount = 0;
    uint32_t lastSortFlags = 0;
    float lastCullFogEnd = 0.0f;
    float lastSortViewProj[16] = {};
    bool lastSortCamValid = false;
    int32_t lastSortPosSec[3] = {};
    float lastSortPosFrac[3] = {};
    ID3D12Resource* lastSortTransSortedRes = nullptr;
    ID3D12Resource* lastSortCountRes = nullptr;
    ID3D12Resource* lastSortHizRes = nullptr;
    uint64_t lastSortHizRev = UINT64_MAX;

    // Two-phase Hi-Z visibility bitfields (ping-pong)
    ComPtr<ID3D12Resource> visBitsBuf[2];
    D3D12_RESOURCE_STATES visBitsState[2] = { D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COMMON };
    bool hasValidPrevVis = false;
    uint32_t visParity = 0;
    bool visUavDescValid[kFrameSlots] = {};
    // Per-slot CPU-updated cave-graph visibility bitmask (1 bit/section slot, UPLOAD heap)
    ComPtr<ID3D12Resource> graphVisBuf[kFrameSlots];
    uint32_t* graphVisPtr[kFrameSlots] = {};
    uint32_t graphVisWordCount = 0;
    uint64_t graphVisHash = 0;
    uint64_t graphVisRevision = 0;
    uint64_t lastCullGraphVisRev = UINT64_MAX;
    uint64_t graphVisSlotRev[kFrameSlots] = {};

    // Persistent GPU resources
    bool sharedTerrain = false;
    ComPtr<ID3D12Resource> vertexArena;
    ComPtr<ID3D12Resource> indexBuffer;
    ComPtr<ID3D12Resource> indexInitStaging;
    bool indexBufReady = false;
    ComPtr<ID3D12Resource> sectionIdBuffer;
    ComPtr<ID3D12Resource> sectionIdInitStaging;
    bool sectionIdBufReady = false;
    ComPtr<ID3D12Resource> sectionBuffer;
    ComPtr<ID3D12Resource> solidArgBuffer;
    ComPtr<ID3D12Resource> cutoutArgBuffer;
    ComPtr<ID3D12Resource> translucentArgBuffer;
    ComPtr<ID3D12Resource> translucentSortedArgBuffer;
    ComPtr<ID3D12Resource> translucentSortKeys;
    ComPtr<ID3D12Resource> countBuffer;
    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    UINT frameUniformCursor[kFrameSlots] = {};
    UINT frameUniformActiveOffset[kFrameSlots] = {};
    // Track last uploaded frame uniforms for Hi-Z invalidation
    float lastFrameViewProj[16] = {};
    int32_t lastFrameCamSecX = 0;
    int32_t lastFrameCamSecY = 0;
    int32_t lastFrameCamSecZ = 0;
    float lastFrameCamFracX = 0.0f;
    float lastFrameCamFracY = 0.0f;
    float lastFrameCamFracZ = 0.0f;
    bool hasLastFrameCamera = false;
    uint32_t lastFrameFlags = 0;
    float lastFrameFogEnd = 0.0f;

    // Tracked states for our internal DEFAULT buffers (reset on new command list)
    CommandContext* lastCmdCtx = nullptr;
    uint64_t lastCmdFence = UINT64_MAX;
    UINT lastCmdSlot = UINT_MAX;
    D3D12_RESOURCE_STATES vertexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES indexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES sectionIdState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES sectionState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES solidArgState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES cutoutArgState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES translucentArgState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES translucentSortedArgState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES translucentSortKeysState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES countState = D3D12_RESOURCE_STATE_COMMON;

    // Upload staging ring (4 slots (kFrameSlots), protected by uploadMutex)
    ComPtr<ID3D12Resource> stagingRing[kFrameSlots];
    uint8_t* stagingPtr[kFrameSlots] = {};
    uint64_t stagingCursor[kFrameSlots] = {};
    uint64_t slotPendingFence[kFrameSlots] = {};
    uint64_t slotCopyFence[kFrameSlots] = {};
    std::vector<OverflowBuf> overflow[kFrameSlots];
    std::vector<OverflowBuf> overflowPool;
    uint64_t overflowPoolBytes = 0;
    UINT activeUploadSlot = 0;
    uint32_t stagingPendingCount[kFrameSlots] = {};
    std::vector<PendingCopy> pendingCopies;

    // Dedicated CPU-only descriptor heap for ClearUnorderedAccessViewUint
    ComPtr<ID3D12DescriptorHeap> cpuUavHeap;   // CPU-only for ClearUnorderedAccessViewUint

    // Hi-Z pyramid
    ComPtr<ID3D12Resource> hizTex;
    int hizWidth = 0;
    int hizHeight = 0;
    UINT hizMipCount = 0;
    bool hizValid = false;
    uint32_t hizLastReverseZ = UINT32_MAX;
    uint64_t geometryRevision = 0;
    uint64_t hizBuiltGeometryRevision = UINT64_MAX;
    ID3D12Resource* hizLastDepthRes = nullptr;
    float hizLastViewProj[16] = {};
    int32_t hizLastCamSecX = 0;
    int32_t hizLastCamSecY = 0;
    int32_t hizLastCamSecZ = 0;
    float hizLastCamFracX = 0.0f;
    float hizLastCamFracY = 0.0f;
    float hizLastCamFracZ = 0.0f;

    // Pipelines & signatures (all PSOs share dx12_scene's universal root signature)
    ComPtr<ID3D12RootSignature> univRootSig;
    ComPtr<ID3D12PipelineState> hizPass1Pso;
    ComPtr<ID3D12PipelineState> hizPass2Pso;
    ComPtr<ID3D12PipelineState> hizDownsamplePso;

    ComPtr<ID3D12PipelineState> cullPso;
    ComPtr<ID3D12PipelineState> cullTranslucentOnlyPso;

    ComPtr<ID3D12PipelineState> translucentSortPso;
    ComPtr<ID3D12PipelineState> translucentSortInitPso;
    ComPtr<ID3D12PipelineState> translucentSortStepPso;
    ComPtr<ID3D12PipelineState> translucentSortLocalMergePso;
    ComPtr<ID3D12PipelineState> translucentSortScatterPso;

    ComPtr<ID3D12CommandSignature> cmdSig;
    // [pass: 0=solid, 1=cutout, 2=translucent][hasDepth: 0/1][reverseZ: 0/1][flipY: 0/1]
    ComPtr<ID3D12PipelineState> gfxPso[3][2][2][2];
    // Depth-only pass for translucent terrain so water occludes clouds without self-depth striping.
    ComPtr<ID3D12PipelineState> gfxPsoTransDepth[2][2];

    // SM 6.5 Amplification + Mesh Shader fast path state
    bool meshShaderEnvDisabled = false;
    bool meshShaderUserEnabled = true;
    bool meshShaderInitOk = false;
    uint32_t lastSectionCount = 0;

    // Descriptor caches & per-slot transient table bump cursor
    ID3D12Resource* hizCachedDepthRes[kFrameSlots] = {};
    DXGI_FORMAT hizCachedDepthFmt[kFrameSlots] = {};
    bool cullStaticDescValid[kFrameSlots] = {};
    ID3D12Resource* cullCachedHizRes[kFrameSlots] = {};
    ID3D12Resource* cullCachedGraphVisRes[kFrameSlots] = {};
    UINT transientTableCursor[kFrameSlots] = {};
    MeshPassDescCache meshPassCache[kFrameSlots][kMaxTransientPassTables] = {};
};

extern TerrainState gState;

// Core helpers (dx12_gpu_terrain_helpers.cpp)
void setErr(const std::string& msg);
uint64_t alignUp(uint64_t v, uint64_t a);
uint32_t nextPow2(uint32_t v);
ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name);
ComPtr<ID3DBlob> compileShader(const char* src, const char* target,
    const D3D_SHADER_MACRO* defines, const char* label);
void syncCommandListGeneration(CommandContext* ctx);
void transitionBuf(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
    D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst);
void uavBarrier(ID3D12GraphicsCommandList* list, ID3D12Resource* res);
bool isMeshShaderActiveLocked();
void resetDescriptorCachesLocked();
D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT slot, UINT offset);
D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT slot, UINT offset);
bool ensureTerrainHeapBound(CommandContext* ctx);
void markSlotUsed(UINT slot);
DXGI_FORMAT depthSrvFormat(DXGI_FORMAT fmt);

// TLSF allocator & staging ring helpers (dx12_gpu_terrain_alloc.cpp)
void tlsfResetLocked();
void tlsfRemoveFreeBlockLocked(int idx);
void tlsfInsertFreeBlockLocked(int offset, int count);
int tlsfFindSuitableLocked(int reqCount);
void reclaimDeferredFreesLocked();
void recycleStagingSlotIfDoneLocked(UINT slot);
void updateValidHighWaterLocked(uint32_t slot, bool nowValid);
bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset);

// Pipelines & Hi-Z texture helpers (dx12_gpu_terrain_pipelines.cpp)
bool createComputePipelines(ID3D12Device* dev);
bool createGraphicsPipelines(ID3D12Device* dev);
bool ensureHiZTexture(ID3D12Device* dev, int w, int h);

// Upload & cull helpers (dx12_gpu_terrain_upload.cpp / _cull_desc.cpp)
void ensureIndexBufferReadyLocked(CommandContext* ctx);
bool initSectionIdBufferLocked(ID3D12Device* dev);
void clearCountsForEmptySceneLocked(CommandContext* ctx);
bool initGraphVisBuffersLocked(ID3D12Device* dev, uint32_t visWords, uint64_t visBytes);
void ensureCullDescriptorsLocked(ID3D12Device* dev, UINT slot);
void dispatchTranslucentSortLocked(ID3D12GraphicsCommandList* list, UINT slot, int transUpperBound);

// Render helpers (dx12_gpu_terrain_render_mesh.cpp / _indirect.cpp / _render.cpp)
void recordMeshPassesLocked(CommandContext* ctx, const int* passes, int passCount,
    Dx12Object* atlasView, Dx12Object* lightmapView, ID3D12Resource* atlasRes, ID3D12Resource* lightmapRes,
    uint64_t atlasCpuPtr, uint64_t lightmapCpuPtr, UINT slot, UINT tableIdx, UINT baseOff,
    bool tableWrapped, bool hasDepth, int revZ, int flipYIdx, int width, int height,
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr, bool allowMesh,
    const int* meshPhases, const bool* meshRecordVis, bool uavBarrierCurVis,
    uint64_t nowMs, bool diagPeriodic, uint32_t& sDiagCount, uint64_t& sLastDiagMs,
    uint32_t& sEarlyRetMask);
void recordIndirectPassesLocked(CommandContext* ctx, const int* passes, int passCount,
    Dx12Object* atlasView, Dx12Object* lightmapView, ID3D12Resource* atlasRes, ID3D12Resource* lightmapRes,
    uint64_t atlasCpuPtr, uint64_t lightmapCpuPtr, UINT slot, UINT tableIdx, UINT baseOff,
    bool tableWrapped, bool hasDepth, int revZ, int flipYIdx, int width, int height,
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr);
void recordRenderPassesLocked(CommandContext* ctx, const int* passes, int passCount,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, int width, int height, bool allowMesh = true,
    const int* meshPhases = nullptr, const bool* meshRecordVis = nullptr,
    bool uavBarrierCurVis = false);

// Sun shadow map helpers (dx12_gpu_terrain_shadow.cpp)
void shutdownShadowResourcesLocked();

}  // namespace dx12mc::gpu_terrain::detail
