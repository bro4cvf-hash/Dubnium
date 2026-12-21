// JNI 桥（P33：异步渲染 — 批量描述符写入与 RecordPartition）。

#include "jni_bridge_p33_internal.h"

using namespace dx12mc;
using dx12mc_jni_p33::JIntArrayRO;
using dx12mc_jni_p33::JLongArrayRO;
using dx12mc_jni_p33::cachedGpuVA;
using dx12mc_jni_p33::logFail;
using dx12mc_jni_p33::toPtr;

namespace dx12mc_jni_p33 {

bool writeDescriptorsBatch(PartitionedDescriptorAllocator* a,
    UINT dstBaseSlot, const D3D12_CPU_DESCRIPTOR_HANDLE* srcHandles, UINT count) {
    if (!a || !srcHandles || count == 0) return false;
    if (dstBaseSlot >= a->heapSize() || count > a->heapSize() - dstBaseSlot) return false;
    if (count == 1) {
        return a->writeDescriptor(dstBaseSlot, srcHandles[0]);
    }
    ID3D12Device* dev = deviceContextForJni().device.Get();
    if (!dev) return false;
    D3D12_CPU_DESCRIPTOR_HANDLE dstStart = a->cpuHandle(dstBaseSlot);
    const UINT dstSizes[1] = { count };
    constexpr UINT kStackSrc = 32;
    UINT srcSizesStack[kStackSrc];
    std::vector<UINT> srcSizesVec;
    UINT* srcSizes = srcSizesStack;
    if (count > kStackSrc) {
        srcSizesVec.assign(count, 1u);
        srcSizes = srcSizesVec.data();
    } else {
        for (UINT i = 0; i < count; ++i) srcSizesStack[i] = 1u;
    }
    dev->CopyDescriptors(1, &dstStart, dstSizes,
        count, srcHandles, srcSizes,
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    return true;
}

}  // namespace dx12mc_jni_p33

extern "C" {

// P57：把 worker 分区内「每个 draw 的写描述符 + 根描述符表 + 索引/顶点缓冲 +
// DrawIndexed」合并为单次 JNI 调用。
// B（拆根签名）：CBV 走 root descriptor（SetGraphicsRootConstantBufferView，地址
// 烘焙进命令列表）；SRV 汇入单个 descriptor table，整段只写一份 + 一次
// SetGraphicsRootDescriptorTable。因此每 draw 的描述符堆写入为 0，每段仅需
// srvCount 个槽位（此前为 n*bc，是 workers≈0.26ms/帧 的主体）。
// 语义与逐个调用完全一致：任何参数非法 → 返回 false，Java 侧丢弃 bundle
// 并回退串行路径重录。
JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleRecordPartition(
    JNIEnv* env, jclass, jlong alloc, jlong pool, jint worker,
    jint baseSlot, jint bc, jint startDraw, jint count,
    jintArray jbType,
    jlongArray jbBuf, jlongArray jbOff, jlongArray jbLen, jlongArray jbView,
    jlongArray jidxBuf, jintArray jidxType, jintArray jidxCount,
    jintArray jfirstIdx, jintArray jbaseVert,
    jintArray jvbSlot, jlongArray jvbBuf, jlongArray jvbOff, jintArray jvbStride) {
    PartitionedDescriptorAllocator* a = toPtr<PartitionedDescriptorAllocator>(alloc);
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    if (!a || !r || bc <= 0 || count <= 0 || baseSlot < 0 || startDraw < 0) {
        logFail("dx12AsyncBundleRecordPartition: invalid args");
        return JNI_FALSE;
    }
    JIntArrayRO bType(env, jbType);
    JLongArrayRO bBuf(env, jbBuf);
    JLongArrayRO bOff(env, jbOff);
    JLongArrayRO bLen(env, jbLen);
    JLongArrayRO bView(env, jbView);
    JLongArrayRO idxBuf(env, jidxBuf);
    JIntArrayRO idxType(env, jidxType);
    JIntArrayRO idxCount(env, jidxCount);
    JIntArrayRO firstIdx(env, jfirstIdx);
    JIntArrayRO baseVert(env, jbaseVert);
    JIntArrayRO vbSlot(env, jvbSlot);
    JLongArrayRO vbBuf(env, jvbBuf);
    JLongArrayRO vbOff(env, jvbOff);
    JIntArrayRO vbStride(env, jvbStride);
    if (!bType.p || !bBuf.p || !bOff.p || !bLen.p || !bView.p
        || !idxBuf.p || !idxType.p || !idxCount.p || !firstIdx.p || !baseVert.p
        || !vbSlot.p || !vbBuf.p || !vbOff.p || !vbStride.p) {
        logFail("dx12AsyncBundleRecordPartition: null array");
        return JNI_FALSE;
    }

    const int bcount = (int)bc;
    const int n = (int)count;
    // CBV -> root 参数索引（按 binding 顺序稠密编号）；SRV -> SRV 表内序号。
    int cbvCount = 0;
    int srvCount = 0;
    for (int j = 0; j < bcount; ++j) {
        if (bType.p[j] == 0) {
            ++cbvCount;
        } else {
            ++srvCount;
        }
    }
    // B：SRV 描述符块 + 根描述符表整段只写一次（此前每 draw 写 bc 个），并批量 CopyDescriptors。
    if (srvCount > 0) {
        constexpr int kStackSrvs = 32;
        D3D12_CPU_DESCRIPTOR_HANDLE srvStack[kStackSrvs];
        std::vector<D3D12_CPU_DESCRIPTOR_HANDLE> srvVec;
        D3D12_CPU_DESCRIPTOR_HANDLE* srvHandles = srvStack;
        if (srvCount > kStackSrvs) {
            srvVec.resize((size_t)srvCount);
            srvHandles = srvVec.data();
        }
        int s = 0;
        for (int j = 0; j < bcount; ++j) {
            if (bType.p[j] == 0) {
                continue;
            }
            Dx12Object* v = toPtr<Dx12Object>(bView.p[j]);
            if (!v || v->cpuHandle.ptr == 0) {
                logFail("dx12AsyncBundleRecordPartition: invalid SRV view");
                return JNI_FALSE;
            }
            srvHandles[s++] = v->cpuHandle;
        }
        if (!dx12mc_jni_p33::writeDescriptorsBatch(a, (UINT)baseSlot, srvHandles, (UINT)srvCount)) {
            return JNI_FALSE;
        }
        r->setDescriptorTable((UINT)cbvCount, a->gpuHandle((UINT)baseSlot));
    }

    // P63：P62 诊断显示整批 draw 100% 共享同一 VB/IB（drawMultipleIndexed 的语义即
    // 「一个 VB + 一个 IB，多组 (indexCount, baseVertex)」）。先探测一致性，一致则把
    // 索引/顶点缓冲设置提到循环外只做一次，每 draw 省 2 次 IASet* 录制（整批 ~n×2 次）。
    bool vbIbUniform = true;
    {
        const int d0 = (int)startDraw;
        const int dLast = (int)(startDraw + n) - 1;
        for (int d = d0 + 1; d <= dLast; ++d) {
            if (idxBuf.p[d] != idxBuf.p[d0] || idxType.p[d] != idxType.p[d0]
                || vbBuf.p[d] != vbBuf.p[d0] || vbOff.p[d] != vbOff.p[d0]
                || vbStride.p[d] != vbStride.p[d0] || vbSlot.p[d] != vbSlot.p[d0]) {
                vbIbUniform = false;
                break;
            }
        }
    }

    // P64：常量 CBV 提升。P62b 实测每批 bc 个绑定中 4 个 CBV 里仅 1 个逐 draw 变化，
    // 其余整批恒定。恒定者只需在循环前设置一次（root descriptor 地址直接烘焙进命令
    // 列表）；循环内只重设变化者 → 每 draw 录制命令从 cbvCount+1 降到 varyCount+1。
    // varyMask 第 i 位 = 第 i 个 CBV 绑定（稠密编号）在整批内变化。绑定数 > 64 时保守
    // 视为全部变化（不优化，语义不变）。
    UINT64 varyMask = 0;
    if (cbvCount <= 64) {
        int ci = 0;
        for (int j = 0; j < bcount; ++j) {
            if (bType.p[j] != 0) {
                continue;
            }
            const int o0 = (int)startDraw * bcount + j;
            for (int i = 1; i < n; ++i) {
                const int oi = ((int)startDraw + i) * bcount + j;
                if (bBuf.p[oi] != bBuf.p[o0] || bOff.p[oi] != bOff.p[o0]) {
                    varyMask |= (UINT64)1 << ci;
                    break;
                }
            }
            ++ci;
        }
    } else {
        varyMask = ~(UINT64)0;
    }
    // 恒定 CBV：循环前一次性设置。
    {
        int ci = 0;
        for (int j = 0; j < bcount; ++j) {
            if (bType.p[j] != 0) {
                continue;
            }
            if (varyMask & ((UINT64)1 << ci)) { ++ci; continue; }
            const int o0 = (int)startDraw * bcount + j;
            Dx12Object* buf = toPtr<Dx12Object>(bBuf.p[o0]);
            if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
                logFail("dx12AsyncBundleRecordPartition: invalid CBV buffer");
                return JNI_FALSE;
            }
            const jlong off = bOff.p[o0];
            if (off < 0) return JNI_FALSE;
            r->setRootConstantBufferView((UINT)ci,
                cachedGpuVA(buf) + (UINT64)off);
            ++ci;
        }
    }

    for (int i = 0; i < n; ++i) {
        const int d = (int)startDraw + i;
        const int o = d * bcount;
        // B：CBV 走 root descriptor——地址烘焙进命令列表，零描述符堆写入。
        // P64：跳过整批恒定的 CBV（已在循环前设置）。
        int cbvIdx = 0;
        for (int j = 0; j < bcount; ++j) {
            if (bType.p[j] != 0) {
                continue;
            }
            if (!(varyMask & ((UINT64)1 << cbvIdx))) {
                ++cbvIdx;
                continue;
            }
            Dx12Object* buf = toPtr<Dx12Object>(bBuf.p[o + j]);
            if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
                logFail("dx12AsyncBundleRecordPartition: invalid CBV buffer");
                return JNI_FALSE;
            }
            const jlong off = bOff.p[o + j];
            if (off < 0) return JNI_FALSE;
            r->setRootConstantBufferView((UINT)cbvIdx,
                cachedGpuVA(buf) + (UINT64)off);
            ++cbvIdx;
        }

        if (!vbIbUniform || i == 0) {
            Dx12Object* idx = toPtr<Dx12Object>(idxBuf.p[d]);
            if (!idx || idx->kind != Dx12Object::Kind::Buffer || !idx->resource) {
                logFail("dx12AsyncBundleRecordPartition: invalid index buffer");
                return JNI_FALSE;
            }
            D3D12_INDEX_BUFFER_VIEW ib{};
            ib.BufferLocation = cachedGpuVA(idx);
            ib.SizeInBytes = (UINT)idx->size;
            ib.Format = idxType.p[d] == 1 ? DXGI_FORMAT_R32_UINT : DXGI_FORMAT_R16_UINT;
            r->setIndexBuffer(&ib);

            Dx12Object* vb = toPtr<Dx12Object>(vbBuf.p[d]);
            const jlong voff = vbOff.p[d];
            if (!vb || vb->kind != Dx12Object::Kind::Buffer || !vb->resource
                || voff < 0 || (UINT64)voff >= (UINT64)vb->size) {
                logFail("dx12AsyncBundleRecordPartition: invalid vertex buffer");
                return JNI_FALSE;
            }
            D3D12_VERTEX_BUFFER_VIEW vbv{};
            vbv.BufferLocation = cachedGpuVA(vb) + (UINT64)voff;
            vbv.SizeInBytes = (UINT)(vb->size - (UINT64)voff);
            // 与同步路径 / dx12AsyncBundleSetVertexBuffer 一致：优先用管线修正 stride。
            UINT effStride = (UINT)vbStride.p[d];
            const UINT corrected = r->correctedStride((int)vbSlot.p[d]);
            if (corrected > 0) effStride = corrected;
            vbv.StrideInBytes = effStride;
            r->setVertexBuffers((UINT)vbSlot.p[d], 1, &vbv);
        }

        r->drawIndexedInstanced((UINT)idxCount.p[d], 1, (UINT)firstIdx.p[d],
            (INT)baseVert.p[d], 0);
    }
    return JNI_TRUE;
}

}  // extern "C"
