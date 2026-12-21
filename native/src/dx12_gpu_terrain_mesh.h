#pragma once

// SM 6.5 Amplification + Mesh Shader (as_6_5 / ms_6_5 / ps_6_5) DispatchMesh
// fast-path backend for GPU-driven D3D12 terrain.
//
// Uses offline dxc.exe-compiled DXIL embedded in gpu_terrain_mesh_dxil.h so
// there is zero runtime dxcompiler.dll dependency.

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstdint>
#include <string>

#ifndef DX12_MESH_SHADER_AVAILABLE
#define DX12_MESH_SHADER_AVAILABLE 1
#endif

namespace dx12mc::gpu_terrain_mesh {

// Initialize root signature and 16 mesh PSO variants (pass x hasDepth x reverseZ x flipY).
// Returns false cleanly if device lacks D3D12_MESH_SHADER_TIER_1 or ID3D12Device2.
bool init(ID3D12Device* device);
void shutdown();
bool isAvailable();

// Returns the SRV table layout expected at root slot 2 (6 contiguous SRVs: t0..t5).
//   t0: StructuredBuffer<GpuSectionDesc>   gSections
//   t1: StructuredBuffer<uint4>            gVertexArena (16-byte GpuPackedVertex16)
//   t2: Texture2D<float>                   gHiZ
//   t3: Texture2D                          gAtlas
//   t4: Texture2D                          gLightmap
//   t5: StructuredBuffer<uint>             gPrevVis (two-phase Hi-Z visibility bits)
ID3D12RootSignature* getRootSignature();

// Dispatch one terrain pass (pass: 0=solid, 1=cutout) using AS+MS DispatchMesh.
// Caller must already have RTV/DSV, viewport/scissor, and descriptor heap bound.
void dispatchPass(
    ID3D12GraphicsCommandList6* cmdList6,
    D3D12_GPU_VIRTUAL_ADDRESS frameCbv,
    D3D12_GPU_DESCRIPTOR_HANDLE srvTableGpu,
    int pass,
    uint32_t sectionCount,
    bool hasDepth,
    bool reverseZ,
    bool flipY = false,
    bool bindSharedState = true,
    int phase = 0,
    bool recordVis = false,
    D3D12_GPU_DESCRIPTOR_HANDLE uavTableGpu = {});

const std::string& getLastError();

}  // namespace dx12mc::gpu_terrain_mesh
