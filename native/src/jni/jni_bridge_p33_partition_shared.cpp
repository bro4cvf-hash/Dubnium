// JNI 桥（P33：异步渲染 — RecordPartitionShared）。

#include "jni_bridge_p33_internal.h"

using namespace dx12mc;
using dx12mc_jni_p33::JIntArrayRO;
using dx12mc_jni_p33::JLongArrayRO;
using dx12mc_jni_p33::cachedGpuVA;
using dx12mc_jni_p33::logFail;
using dx12mc_jni_p33::toPtr;

extern "C" {

// P59/B：当一批 draw 的绑定完全一致（区块 renderGroup 的典型情形：同一 PSO、同一
// uniform 切片、同一组纹理），CBV 与 SRV 都只需设置一次。SRV 汇入单个 descriptor
// table，写到 [baseSlot, baseSlot+srvCount) 一次；CBV 走 root descriptor，在循环前
// 设置一次。随后对每个 draw 仅下发索引/顶点缓冲 + DrawIndexed，描述符堆写入为 0。
// 描述符数组（jbType/jbBuf/jbOff/jbLen/jbView）只读取前 bc 项（即 draw 0 的块）。
JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleRecordPartitionShared(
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
        logFail("dx12AsyncBundleRecordPartitionShared: invalid args");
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
        logFail("dx12AsyncBundleRecordPartitionShared: null array");
        return JNI_FALSE;
    }

    const int bcount = (int)bc;
    // B（拆根签名）：CBV -> root descriptor，SRV -> 单个 descriptor table。
    // 全批绑定一致，故 SRV 描述符块只写一份（draw 0 的绑定），CBV 也只设一次。
    int cbvCount = 0;
    int srvCount = 0;
    for (int j = 0; j < bcount; ++j) {
        if (bType.p[j] == 0) {
            ++cbvCount;
        } else {
            ++srvCount;
        }
    }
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
                logFail("dx12AsyncBundleRecordPartitionShared: invalid SRV view");
                return JNI_FALSE;
            }
            srvHandles[s++] = v->cpuHandle;
        }
        if (!dx12mc_jni_p33::writeDescriptorsBatch(a, (UINT)baseSlot, srvHandles, (UINT)srvCount)) {
            return JNI_FALSE;
        }
        r->setDescriptorTable((UINT)cbvCount, a->gpuHandle((UINT)baseSlot));
    }
    // CBV 走 root descriptor：全批共享，循环前设置一次。
    {
        int cbvIdx = 0;
        for (int j = 0; j < bcount; ++j) {
            if (bType.p[j] != 0) {
                continue;
            }
            Dx12Object* buf = toPtr<Dx12Object>(bBuf.p[j]);
            if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
                logFail("dx12AsyncBundleRecordPartitionShared: invalid CBV buffer");
                return JNI_FALSE;
            }
            const jlong off = bOff.p[j];
            if (off < 0) return JNI_FALSE;
            r->setRootConstantBufferView((UINT)cbvIdx,
                cachedGpuVA(buf) + (UINT64)off);
            ++cbvIdx;
        }
    }

    const int n = (int)count;
    // 与 dx12AsyncBundleRecordPartition 一致：探测整批 draw 是否共享同一 VB/IB，
    // 一致则将索引/顶点缓冲设置提到循环外只做一次。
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
    for (int i = 0; i < n; ++i) {
        const int d = (int)startDraw + i;
        if (!vbIbUniform || i == 0) {
            Dx12Object* idx = toPtr<Dx12Object>(idxBuf.p[d]);
            if (!idx || idx->kind != Dx12Object::Kind::Buffer || !idx->resource) {
                logFail("dx12AsyncBundleRecordPartitionShared: invalid index buffer");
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
                logFail("dx12AsyncBundleRecordPartitionShared: invalid vertex buffer");
                return JNI_FALSE;
            }
            D3D12_VERTEX_BUFFER_VIEW vbv{};
            vbv.BufferLocation = cachedGpuVA(vb) + (UINT64)voff;
            vbv.SizeInBytes = (UINT)(vb->size - (UINT64)voff);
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
