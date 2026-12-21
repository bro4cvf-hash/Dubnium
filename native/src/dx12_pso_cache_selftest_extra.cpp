#include "dx12_pso_cache_internal.h"

namespace dx12mc::psocache {

bool selfTestConcurrencyAndStream(const std::wstring& testDxbcDir, std::string& testErr) {
    bool ok = true;

    // 5) flushIfDirty 防抖逻辑 & 并发读写压力测试（2 写 + 2 读，零损坏/崩溃）
    {
        std::atomic<bool> mockDirty{false};
        std::atomic<uint64_t> mockLastTick{0};
        if (shouldFlushNow(mockDirty, mockLastTick, 10000, 5000)) {
            ok = false;
            testErr = "shouldFlushNow returned true when not dirty";
        }
        if (ok) {
            mockDirty.store(true, std::memory_order_relaxed);
            if (!shouldFlushNow(mockDirty, mockLastTick, 10000, 5000)) {
                ok = false;
                testErr = "shouldFlushNow returned false on first dirty flush";
            }
        }
        if (ok) {
            mockLastTick.store(10000, std::memory_order_relaxed);
            if (shouldFlushNow(mockDirty, mockLastTick, 14999, 5000)) {
                ok = false;
                testErr = "shouldFlushNow ignored minIntervalMs throttle";
            }
            if (ok && !shouldFlushNow(mockDirty, mockLastTick, 15000, 5000)) {
                ok = false;
                testErr = "shouldFlushNow did not fire once minIntervalMs elapsed";
            }
        }
        if (ok && !isInitialized() && flushIfDirty(5000)) {
            ok = false;
            testErr = "flushIfDirty returned true when uninitialized";
        }
    }

    if (ok) {
        static constexpr int kKeys = 8;
        static constexpr int kIterations = 32;
        Key128 keys[kKeys];
        std::vector<uint8_t> payloads[kKeys];
        for (int i = 0; i < kKeys; ++i) {
            const std::string tag = "concurrent_key_" + std::to_string(i);
            keys[i] = computeShaderKey(tag.data(), tag.size(), nullptr, "main", "ps_5_0",
                                       static_cast<UINT>(i));
            payloads[i].resize(64 + static_cast<size_t>(i) * 8);
            for (size_t j = 0; j < payloads[i].size(); ++j) {
                payloads[i][j] = static_cast<uint8_t>((i * 31u + j * 17u) & 0xFFu);
            }
        }

        std::atomic<bool> stopReaders{false};
        std::atomic<bool> corruptDetected{false};
        std::vector<std::thread> writers;
        std::vector<std::thread> readers;

        for (int w = 0; w < 2; ++w) {
            writers.emplace_back([&, w]() {
                for (int iter = 0; iter < kIterations; ++iter) {
                    const int idx = (w + iter * 2) % kKeys;
                    writeDxbcFile(testDxbcDir, keys[idx], payloads[idx].data(), payloads[idx].size());
                }
            });
        }
        for (int r = 0; r < 2; ++r) {
            readers.emplace_back([&, r]() {
                std::vector<uint8_t> loaded;
                int iter = 0;
                while (!stopReaders.load(std::memory_order_acquire)) {
                    const int idx = (r + iter++) % kKeys;
                    if (readDxbcFile(testDxbcDir, keys[idx], loaded)) {
                        if (loaded.size() != payloads[idx].size() ||
                            std::memcmp(loaded.data(), payloads[idx].data(), payloads[idx].size()) != 0) {
                            corruptDetected.store(true, std::memory_order_release);
                            return;
                        }
                    }
                }
            });
        }

        for (auto& t : writers) t.join();
        stopReaders.store(true, std::memory_order_release);
        for (auto& t : readers) t.join();

        if (corruptDetected.load(std::memory_order_acquire)) {
            ok = false;
            testErr = "concurrent dxbc read detected corrupted payload";
        } else {
            std::vector<uint8_t> loaded;
            for (int i = 0; i < kKeys; ++i) {
                if (!readDxbcFile(testDxbcDir, keys[i], loaded) ||
                    loaded.size() != payloads[i].size() ||
                    std::memcmp(loaded.data(), payloads[i].data(), payloads[i].size()) != 0) {
                    ok = false;
                    testErr = "post-concurrency dxbc verification failed for key " + std::to_string(i);
                    break;
                }
            }
        }
    }

    // 6) Stream PSO Key 稳定性、字段敏感性与未初始化调用安全性
    if (ok) {
        struct TestStream {
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_ROOT_SIGNATURE; ID3D12RootSignature* inner{}; } rs;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_AS; D3D12_SHADER_BYTECODE inner{}; } as;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_MS; D3D12_SHADER_BYTECODE inner{}; } ms;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_PS; D3D12_SHADER_BYTECODE inner{}; } ps;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_BLEND; D3D12_BLEND_DESC inner{}; } blend;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_RASTERIZER; D3D12_RASTERIZER_DESC inner{}; } rast;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL; D3D12_DEPTH_STENCIL_DESC inner{}; } ds;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_PRIMITIVE_TOPOLOGY; D3D12_PRIMITIVE_TOPOLOGY_TYPE inner{}; } topo;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_RENDER_TARGET_FORMATS; D3D12_RT_FORMAT_ARRAY inner{}; } rtf;
            struct alignas(void*) { D3D12_PIPELINE_STATE_SUBOBJECT_TYPE type = D3D12_PIPELINE_STATE_SUBOBJECT_TYPE_DEPTH_STENCIL_FORMAT; DXGI_FORMAT inner{}; } dsv;
        };

        const uint8_t blobA[] = { 'D', 'X', 'I', 'L', 1, 2, 3, 4 };
        const uint8_t blobACopy[] = { 'D', 'X', 'I', 'L', 1, 2, 3, 4 };
        const uint8_t blobB[] = { 'D', 'X', 'I', 'L', 1, 2, 3, 5 };

        TestStream s1{};
        s1.rs.inner = reinterpret_cast<ID3D12RootSignature*>(0x1000);
        s1.as.inner = { blobA, sizeof(blobA) };
        s1.ms.inner = { blobA, sizeof(blobA) };
        s1.ps.inner = { blobA, sizeof(blobA) };
        s1.blend.inner.RenderTarget[0].BlendEnable = FALSE;
        s1.rast.inner.CullMode = D3D12_CULL_MODE_BACK;
        s1.rast.inner.FrontCounterClockwise = TRUE;
        s1.ds.inner.DepthEnable = TRUE;
        s1.ds.inner.DepthFunc = D3D12_COMPARISON_FUNC_LESS_EQUAL;
        s1.topo.inner = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
        s1.rtf.inner.NumRenderTargets = 1;
        s1.rtf.inner.RTFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
        s1.dsv.inner = DXGI_FORMAT_D32_FLOAT;

        const char* rsId = "test_mesh_rs";
        const D3D12_PIPELINE_STATE_STREAM_DESC d1{ sizeof(s1), &s1 };
        const Key128 k1 = computePipelineStreamKey(d1, rsId, std::strlen(rsId), 0);

        // Same content at different pointer addresses must produce identical key.
        TestStream sSame = s1;
        sSame.rs.inner = reinterpret_cast<ID3D12RootSignature*>(0x2000);
        sSame.as.inner = { blobACopy, sizeof(blobACopy) };
        const D3D12_PIPELINE_STATE_STREAM_DESC dSame{ sizeof(sSame), &sSame };
        if (computePipelineStreamKey(dSame, rsId, std::strlen(rsId), 0) != k1) {
            ok = false;
            testErr = "stream PSO key depends on raw pointer address";
        }

        // Changing DXIL bytes, blend, depth, cull/flipY, topology, rtFormat, dsFormat, or variantTag must change key.
        auto checkDistinct = [&](const TestStream& s, const char* label, const char* id = nullptr, uint32_t tag = 0) {
            if (!ok) return;
            const char* useId = id ? id : rsId;
            const D3D12_PIPELINE_STATE_STREAM_DESC d{ sizeof(s), const_cast<TestStream*>(&s) };
            if (computePipelineStreamKey(d, useId, std::strlen(useId), tag) == k1) {
                ok = false;
                testErr = std::string("stream PSO key insensitive to ") + label;
            }
        };

        TestStream s;
        s = s1; s.ps.inner = { blobB, sizeof(blobB) };
        checkDistinct(s, "PS DXIL bytes");
        s = s1; s.blend.inner.RenderTarget[0].BlendEnable = TRUE;
        checkDistinct(s, "blend state");
        s = s1; s.ds.inner.DepthFunc = D3D12_COMPARISON_FUNC_GREATER_EQUAL;
        checkDistinct(s, "depth func");
        s = s1; s.rast.inner.CullMode = D3D12_CULL_MODE_NONE;
        checkDistinct(s, "cull mode");
        s = s1; s.rast.inner.FrontCounterClockwise = FALSE;
        checkDistinct(s, "flipY winding");
        s = s1; s.topo.inner = D3D12_PRIMITIVE_TOPOLOGY_TYPE_LINE;
        checkDistinct(s, "topology");
        s = s1; s.rtf.inner.RTFormats[0] = DXGI_FORMAT_R16G16B16A16_FLOAT;
        checkDistinct(s, "RT format");
        s = s1; s.dsv.inner = DXGI_FORMAT_UNKNOWN;
        checkDistinct(s, "DS format");
        checkDistinct(s1, "rootSigId", "test_mesh_rs_v2", 0);
        checkDistinct(s1, "variantTag", rsId, 1);

        // Safe when called with null device / uninitialized cache.
        if (ok) {
            ComPtr<ID3D12PipelineState> nullPso;
            if (SUCCEEDED(getOrCreatePipelineStream(nullptr, k1, d1, IID_PPV_ARGS(&nullPso)))) {
                ok = false;
                testErr = "getOrCreatePipelineStream succeeded with null device";
            }
        }
    }

    return ok;
}

}  // namespace dx12mc::psocache
