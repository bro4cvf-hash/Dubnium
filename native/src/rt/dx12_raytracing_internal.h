// Internal state and helpers shared across dx12_raytracing*.cpp translation units.
#pragma once

#include <string>
#include <vector>

#include "dx12_device.h"

namespace dx12mc {

std::string dxrHrText(HRESULT hr);
bool dxrCreateBuffer(ID3D12Device* dev, UINT64 size, D3D12_HEAP_TYPE heapType,
                     D3D12_RESOURCE_STATES state, D3D12_RESOURCE_FLAGS flags,
                     ID3D12Resource** out, std::string& err, const char* what);
bool dxrUploadBuffer(ID3D12Device* dev, const void* data, size_t size,
                     ID3D12Resource** out, std::string& err, const char* what);

// ---------------------------------------------------------------------------
// Smoke test context
// ---------------------------------------------------------------------------
constexpr UINT kDxrSmokeDim = 64;
constexpr UINT kDxrSmokeRowPitch = kDxrSmokeDim * 4;
constexpr UINT64 kDxrSmokeReadbackSize = (UINT64)kDxrSmokeRowPitch * kDxrSmokeDim;

struct DxrSmokeCtx {
    ComPtr<ID3D12Resource> output;
    ComPtr<ID3D12Resource> readback;
    ComPtr<ID3D12Resource> vertexBuffer;
    ComPtr<ID3D12Resource> blas;
    ComPtr<ID3D12Resource> instanceBuffer;
    ComPtr<ID3D12Resource> tlas;
    ComPtr<ID3D12Resource> scratch;
    ComPtr<ID3D12DescriptorHeap> heap;
    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12StateObject> stateObject;
    ComPtr<ID3D12StateObjectProperties> stateProps;
    ComPtr<ID3D12Resource> sbt;

    D3D12_RAYTRACING_GEOMETRY_DESC geom{};
    D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_INPUTS blasInputs{};
    D3D12_BUILD_RAYTRACING_ACCELERATION_STRUCTURE_INPUTS tlasInputs{};
    D3D12_GPU_DESCRIPTOR_HANDLE gpuSrv{};
    D3D12_GPU_DESCRIPTOR_HANDLE gpuUav{};
};

std::string dxrSmokeSetup(ID3D12Device* dev, ID3D12Device5* dev5, DxrSmokeCtx& sc);

// ---------------------------------------------------------------------------
// Demo state & scene
// ---------------------------------------------------------------------------
constexpr UINT kDemoWidth = 512;
constexpr UINT kDemoHeight = 288;
constexpr UINT kDemoMaxTris = 48;

// 与 dxr_demo.hlsl 的 cbuffer Scene 布局严格一致。
struct DemoCB {
    float params[4];                    // x=秒, y=aspect
    float triColor[kDemoMaxTris][4];    // rgb + w>0.5 => 棋盘地面
    float triNormal[kDemoMaxTris][4];   // xyz 法线
};

struct DemoScene {
    std::vector<float> verts;      // 3 floats/vertex
    std::vector<float> triColor;   // 4 floats/tri
    std::vector<float> triNormal;  // 4 floats/tri
    UINT triCount = 0;

    void tri(const float (&a)[3], const float (&b)[3], const float (&c)[3],
             const float (&n)[3], const float (&col)[3], float checker);
    void quad(const float (&a)[3], const float (&b)[3], const float (&c)[3],
              const float (&d)[3], const float (&n)[3], const float (&col)[3],
              float checker);
    void box(float cx, float cy, float cz, float h, const float (&col)[3]);
};

struct DxrDemoState {
    bool initialized = false;
    bool failed = false;
    bool asBuilt = false;   // BLAS/TLAS 是否已在 GPU 上构建
    std::string failReason;
    UINT triCount = 0;

    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12StateObject> stateObject;
    ComPtr<ID3D12StateObjectProperties> props;
    ComPtr<ID3D12DescriptorHeap> heap;
    ComPtr<ID3D12Resource> output;
    ComPtr<ID3D12Resource> blas;
    ComPtr<ID3D12Resource> tlas;
    ComPtr<ID3D12Resource> scratch;
    ComPtr<ID3D12Resource> vertexBuffer;
    ComPtr<ID3D12Resource> instanceBuffer;
    ComPtr<ID3D12Resource> sbt;
    ComPtr<ID3D12Resource> cb;
    D3D12_GPU_DESCRIPTOR_HANDLE gpuSrv{};
    D3D12_GPU_DESCRIPTOR_HANDLE gpuUav{};
    D3D12_GPU_VIRTUAL_ADDRESS cbAddr = 0;
    D3D12_GPU_VIRTUAL_ADDRESS sbtAddr = 0;
    unsigned char* cbMapped = nullptr;
    D3D12_RESOURCE_STATES outputState = D3D12_RESOURCE_STATE_COMMON;
};

extern DxrDemoState gDxrDemo;

void buildDxrDemoScene(DemoScene& s);
bool initDxrDemo(std::string& err);
bool initDxrDemoPipelineAndSbt(ID3D12Device* dev, ID3D12Device5* dev5,
                               const DemoScene& scene, std::string& err);

}  // namespace dx12mc
