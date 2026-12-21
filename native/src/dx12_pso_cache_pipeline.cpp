#include "dx12_pso_cache_internal.h"

#include "dx12_device.h"

namespace dx12mc::psocache {

HRESULT getOrCreateGraphicsPso(ID3D12Device* device,
                               const Key128& key,
                               const D3D12_GRAPHICS_PIPELINE_STATE_DESC& desc,
                               REFIID riid,
                               void** ppPipelineState) {
    if (!device || !ppPipelineState) return E_INVALIDARG;
    *ppPipelineState = nullptr;

    auto& st = state();
    const std::wstring nameW = formatKeyHexW(key);

    // 1) 共享锁尝试从 PipelineLibrary 加载
    {
        std::shared_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            const HRESULT loadHr = st.pipelineLib->LoadGraphicsPipeline(
                nameW.c_str(), &desc, riid, ppPipelineState);
            if (SUCCEEDED(loadHr) && *ppPipelineState) {
                st.psoHits.fetch_add(1, std::memory_order_relaxed);
                return S_OK;
            }
            if (loadHr != E_INVALIDARG &&
                loadHr != D3D12_ERROR_DRIVER_VERSION_MISMATCH &&
                loadHr != D3D12_ERROR_ADAPTER_NOT_FOUND) {
                dbgLogInfo("[PSOCache] LoadGraphicsPipeline(%s) hr=0x%08X",
                           wideToUtf8(nameW).c_str(), static_cast<unsigned>(loadHr));
            }
        }
    }

    // 2) 未命中：回退创建 PSO
    st.psoMisses.fetch_add(1, std::memory_order_relaxed);
    const HRESULT createHr = device->CreateGraphicsPipelineState(&desc, riid, ppPipelineState);
    if (FAILED(createHr) || !*ppPipelineState) {
        return createHr;
    }

    // 3) 独占锁存入 PipelineLibrary（忽略重复键 E_INVALIDARG）
    {
        std::unique_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            IUnknown* unk = static_cast<IUnknown*>(*ppPipelineState);
            ComPtr<ID3D12PipelineState> pso;
            if (SUCCEEDED(unk->QueryInterface(IID_PPV_ARGS(&pso))) && pso) {
                const HRESULT storeHr = st.pipelineLib->StorePipeline(nameW.c_str(), pso.Get());
                if (SUCCEEDED(storeHr)) {
                    st.dirty.store(true, std::memory_order_release);
                } else if (storeHr != E_INVALIDARG) {
                    dbgLogInfo("[PSOCache] StorePipeline(G,%s) hr=0x%08X",
                               wideToUtf8(nameW).c_str(), static_cast<unsigned>(storeHr));
                }
            }
        }
    }
    return S_OK;
}

HRESULT getOrCreateComputePso(ID3D12Device* device,
                              const Key128& key,
                              const D3D12_COMPUTE_PIPELINE_STATE_DESC& desc,
                              REFIID riid,
                              void** ppPipelineState) {
    if (!device || !ppPipelineState) return E_INVALIDARG;
    *ppPipelineState = nullptr;

    auto& st = state();
    const std::wstring nameW = formatKeyHexW(key);

    {
        std::shared_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            const HRESULT loadHr = st.pipelineLib->LoadComputePipeline(
                nameW.c_str(), &desc, riid, ppPipelineState);
            if (SUCCEEDED(loadHr) && *ppPipelineState) {
                st.psoHits.fetch_add(1, std::memory_order_relaxed);
                return S_OK;
            }
            if (loadHr != E_INVALIDARG &&
                loadHr != D3D12_ERROR_DRIVER_VERSION_MISMATCH &&
                loadHr != D3D12_ERROR_ADAPTER_NOT_FOUND) {
                dbgLogInfo("[PSOCache] LoadComputePipeline(%s) hr=0x%08X",
                           wideToUtf8(nameW).c_str(), static_cast<unsigned>(loadHr));
            }
        }
    }

    st.psoMisses.fetch_add(1, std::memory_order_relaxed);
    const HRESULT createHr = device->CreateComputePipelineState(&desc, riid, ppPipelineState);
    if (FAILED(createHr) || !*ppPipelineState) {
        return createHr;
    }

    {
        std::unique_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            IUnknown* unk = static_cast<IUnknown*>(*ppPipelineState);
            ComPtr<ID3D12PipelineState> pso;
            if (SUCCEEDED(unk->QueryInterface(IID_PPV_ARGS(&pso))) && pso) {
                const HRESULT storeHr = st.pipelineLib->StorePipeline(nameW.c_str(), pso.Get());
                if (SUCCEEDED(storeHr)) {
                    st.dirty.store(true, std::memory_order_release);
                } else if (storeHr != E_INVALIDARG) {
                    dbgLogInfo("[PSOCache] StorePipeline(C,%s) hr=0x%08X",
                               wideToUtf8(nameW).c_str(), static_cast<unsigned>(storeHr));
                }
            }
        }
    }
    return S_OK;
}

HRESULT getOrCreatePipelineStream(ID3D12Device2* device2,
                                  const Key128& key,
                                  const D3D12_PIPELINE_STATE_STREAM_DESC& streamDesc,
                                  REFIID riid,
                                  void** ppPipelineState) {
    if (!device2 || !ppPipelineState) return E_INVALIDARG;
    *ppPipelineState = nullptr;

    auto& st = state();
    const std::wstring nameW = formatKeyHexW(key);

    // 1) 共享锁尝试从 PipelineLibrary1 加载
    {
        std::shared_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            const HRESULT loadHr = st.pipelineLib->LoadPipeline(
                nameW.c_str(), &streamDesc, riid, ppPipelineState);
            if (SUCCEEDED(loadHr) && *ppPipelineState) {
                st.psoHits.fetch_add(1, std::memory_order_relaxed);
                return S_OK;
            }
            if (loadHr != E_INVALIDARG &&
                loadHr != D3D12_ERROR_DRIVER_VERSION_MISMATCH &&
                loadHr != D3D12_ERROR_ADAPTER_NOT_FOUND) {
                dbgLogInfo("[PSOCache] LoadPipeline(%s) hr=0x%08X",
                           wideToUtf8(nameW).c_str(), static_cast<unsigned>(loadHr));
            }
        }
    }

    // 2) 未命中：回退创建 PipelineState Stream PSO
    st.psoMisses.fetch_add(1, std::memory_order_relaxed);
    const HRESULT createHr = device2->CreatePipelineState(&streamDesc, riid, ppPipelineState);
    if (FAILED(createHr) || !*ppPipelineState) {
        return createHr;
    }

    // 3) 独占锁存入 PipelineLibrary（忽略重复键 E_INVALIDARG）
    {
        std::unique_lock<std::shared_mutex> lock(st.rwMutex);
        if (st.initialized && st.pipelineLibAvailable && st.pipelineLib) {
            IUnknown* unk = static_cast<IUnknown*>(*ppPipelineState);
            ComPtr<ID3D12PipelineState> pso;
            if (SUCCEEDED(unk->QueryInterface(IID_PPV_ARGS(&pso))) && pso) {
                const HRESULT storeHr = st.pipelineLib->StorePipeline(nameW.c_str(), pso.Get());
                if (SUCCEEDED(storeHr)) {
                    st.dirty.store(true, std::memory_order_release);
                } else if (storeHr != E_INVALIDARG) {
                    dbgLogInfo("[PSOCache] StorePipeline(S,%s) hr=0x%08X",
                               wideToUtf8(nameW).c_str(), static_cast<unsigned>(storeHr));
                }
            }
        }
    }
    return S_OK;
}

}  // namespace dx12mc::psocache
