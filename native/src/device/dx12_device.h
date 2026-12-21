#pragma once

// 禁用 Windows min/max 宏，避免与 std::max/std::min 冲突（须在任何
// windows.h/d3d12.h 之前定义）。
#ifndef NOMINMAX
#define NOMINMAX
#endif

// dx12-mc 原生 D3D12 层（C++）
// P2 目标：D3D12 设备上下文 + 资源创建（texture/buffer/sampler/view）+ 自检。
// P3 目标：命令层（CommandEncoder 双缓冲提交 + fence 同步 + copy/clear +
//          render pass 生命周期 + timestamp query）。
// 设计参考：官方 com.mojang.blaze3d.vulkan.VulkanDevice / VulkanGpuTexture /
// VulkanGpuBuffer.Direct / VulkanGpuSampler / VulkanGpuTextureView /
// VulkanCommandEncoder / VulkanRenderPass。

#include <d3d12.h>
#include <d3d12sdklayers.h>
#include <d3dcompiler.h>
#include <dxgi1_4.h>
#include <dcomp.h>
#include <wrl/client.h>

#include "dx12_heap_pool.h"

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

// P33 async：异步渲染基础设施（MainCommandExecutor + BundleRecorderPool）
#include "dx12_async_executor.h"
#include "dx12_async_bundle.h"
#include "dx12_async_descriptor.h"


// Umbrella header: preserves #include "dx12_device.h" across all translation units.
#include "dx12_device_types.h"
#include "dx12_device_cmd.h"
#include "dx12_device_cmd_ops.h"
#include "dx12_device_pipeline.h"
#include "dx12_device_surface.h"
