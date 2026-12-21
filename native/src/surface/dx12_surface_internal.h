#pragma once

#include "dx12_device.h"

#include <dxgi.h>
#include <dxgi1_2.h>
#include <dxgi1_4.h>
#include <dxgi1_5.h>

#include <string>

namespace dx12mc {

// swapchain 创建结果（含 DirectComposition 回退资源）。
struct SwapChainBundle {
    ComPtr<IDXGISwapChain1> swapChain;
    bool composition = false;    // true = 由 CreateSwapChainForComposition 创建
    bool allowTearing = false;   // 仅 HWND + ALLOW_TEARING tier 为 true
    bool waitableObject = false; // 默认开启（DX12_WAITABLE_SWAPCHAIN=0 可禁用），失败自动回退
    ComPtr<IDCompositionDevice> dcompDevice;
    ComPtr<IDCompositionTarget> dcompTarget;
    ComPtr<IDCompositionVisual> dcompVisual;
};

std::string hrText(HRESULT hr);
void pumpWindowMessages(int ms);
void initWaitableObject(Dx12Surface* s);
void syncWaitableFrameLatency(Dx12Surface* s);
void closeWaitableObject(Dx12Surface* s);
bool setCompositionContent(IDCompositionVisual* visual, IDCompositionDevice* dev,
    IUnknown* content, std::string& err);
bool createSwapChainForWindow(IDXGIFactory4* factory, ID3D12CommandQueue* queue,
    HWND win, UINT width, UINT height, const SwapChainBundle* reuse,
    SwapChainBundle& out, std::string& err);

}  // namespace dx12mc
