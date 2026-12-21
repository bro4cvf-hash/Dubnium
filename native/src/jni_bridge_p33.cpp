// JNI 桥（P33：异步渲染基础设施 — 描述符分配器与 Bundle 录制器池）。
// 与 Java 侧 com.xgdt.dx12.dx12.Dx12Native 的 native 声明一一对应。
// 独立文件，避免与其它 jni_bridge_p*.cpp 冲突。

#include "jni_bridge_p33_internal.h"

using namespace dx12mc;
using dx12mc_jni_p33::cachedGpuVA;
using dx12mc_jni_p33::logFail;
using dx12mc_jni_p33::toPtr;

extern "C" {

// ===========================================================================
// 分区描述符分配器
// ===========================================================================

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncDescriptorCreate(
    JNIEnv*, jclass, jint workerCount) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device || !dc.drawHeap) {
        logFail("dx12AsyncDescriptorCreate: device/drawHeap not ready");
        return 0;
    }
    auto* alloc = new PartitionedDescriptorAllocator();
    // Use only the 4 main frame sections so worker partitions never overlap
    // gBlitSrvCache or the GPU-native bindless heaps appended to drawHeap.
    if (!alloc->init(dc.device.Get(), dc.drawHeap.Get(), asyncDrawHeapSize(),
            (UINT)workerCount, kAsyncSyncRingReserve)) {
        logFail("dx12AsyncDescriptorCreate: init");
        delete alloc;
        return 0;
    }
    // P33：通知同步路径「本帧槽段内属于同步 ring 的槽位数只有 kAsyncSyncRingReserve」，
    // 使 pushDescriptors/blitBindSourceTexture 的容量检查与 worker 分区对齐，避免
    // 同步 ring 越界静默覆盖 worker 描述符。与 alloc->init 的 reservedPerSection 一致。
    dc.syncRingReserve = kAsyncSyncRingReserve;
    return (jlong)(uintptr_t)alloc;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncDescriptorDestroy(
    JNIEnv*, jclass, jlong alloc) {
    if (alloc != 0) {
        // P33：异步分区下线，同步路径恢复可用整段 drawHeap。
        deviceContextForJni().syncRingReserve = 0;
    }
    delete toPtr<PartitionedDescriptorAllocator>(alloc);
}

JNIEXPORT jint JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncDescriptorRegionBase(
    JNIEnv*, jclass, jlong alloc, jint frameSlot, jint worker) {
    PartitionedDescriptorAllocator* a = toPtr<PartitionedDescriptorAllocator>(alloc);
    if (!a) return -1;
    UINT base = a->regionBaseSlot((UINT)frameSlot, (UINT)worker);
    return base == UINT_MAX ? (jint)-1 : (jint)base;
}

JNIEXPORT jint JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncDescriptorAllocate(
    JNIEnv*, jclass, jlong alloc, jint frameSlot, jint worker, jint count) {
    PartitionedDescriptorAllocator* a = toPtr<PartitionedDescriptorAllocator>(alloc);
    if (!a || count <= 0) return -1;
    UINT slot = a->allocate((UINT)frameSlot, (UINT)worker, (UINT)count);
    return slot == UINT_MAX ? (jint)-1 : (jint)slot;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncDescriptorResetFrame(
    JNIEnv*, jclass, jlong alloc, jint frameSlot) {
    PartitionedDescriptorAllocator* a = toPtr<PartitionedDescriptorAllocator>(alloc);
    if (a) a->resetFrame((UINT)frameSlot);
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncDescriptorGpuHandle(
    JNIEnv*, jclass, jlong alloc, jint slot) {
    PartitionedDescriptorAllocator* a = toPtr<PartitionedDescriptorAllocator>(alloc);
    if (!a || slot < 0) return 0;
    return (jlong)a->gpuHandle((UINT)slot).ptr;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncDescriptorWriteCBV(
    JNIEnv*, jclass, jlong alloc, jint slot, jlong buffer, jlong offset, jlong size) {
    PartitionedDescriptorAllocator* a = toPtr<PartitionedDescriptorAllocator>(alloc);
    Dx12Object* buf = toPtr<Dx12Object>(buffer);
    if (!a || !buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
        logFail("dx12AsyncDescriptorWriteCBV: invalid args");
        return JNI_FALSE;
    }
    if (slot < 0 || offset < 0 || size < 0) return JNI_FALSE;
    if (!a->writeCBV((UINT)slot, buf->resource.Get(), (UINT64)offset, (UINT64)size)) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncDescriptorWriteSRV(
    JNIEnv*, jclass, jlong alloc, jint slot, jlong view) {
    PartitionedDescriptorAllocator* a = toPtr<PartitionedDescriptorAllocator>(alloc);
    Dx12Object* v = toPtr<Dx12Object>(view);
    if (!a || !v || v->cpuHandle.ptr == 0 || slot < 0) {
        logFail("dx12AsyncDescriptorWriteSRV: invalid args");
        return JNI_FALSE;
    }
    return a->writeDescriptor((UINT)slot, v->cpuHandle) ? JNI_TRUE : JNI_FALSE;
}

// ===========================================================================
// Bundle 录制器池
// ===========================================================================

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundlePoolCreate(
    JNIEnv*, jclass, jint workerCount) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        logFail("dx12AsyncBundlePoolCreate: device not ready");
        return 0;
    }
    auto* pool = new BundleRecorderPool();
    // bundle 会录制 SetGraphicsRootDescriptorTable，须自行绑定 shader-visible
    // 描述符堆；传入与父命令列表相同的 drawHeap（非拥有）。
    if (!pool->init(dc.device.Get(), dc.drawHeap.Get(), (UINT)workerCount)) {
        logFail("dx12AsyncBundlePoolCreate: init");
        delete pool;
        return 0;
    }
    return (jlong)(uintptr_t)pool;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundlePoolDestroy(
    JNIEnv*, jclass, jlong pool) {
    delete toPtr<BundleRecorderPool>(pool);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleBegin(
    JNIEnv*, jclass, jlong pool, jint worker, jint frameSlot, jlong frameValue) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    if (!r || frameSlot < 0 || frameValue < 0
        || !r->begin((UINT)frameSlot, (UINT64)frameValue)) {
        logFail("dx12AsyncBundleBegin");
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleEnd(
    JNIEnv*, jclass, jlong pool, jint worker) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    if (!r) return 0;
    ID3D12GraphicsCommandList* bundle = r->end();
    return (jlong)(uintptr_t)bundle;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleSetPipelineState(
    JNIEnv*, jclass, jlong pool, jint worker, jlong pipeline, jboolean hasDepth) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    Dx12Pipeline* pl = toPtr<Dx12Pipeline>(pipeline);
    if (!r || !pl) {
        logFail("dx12AsyncBundleSetPipelineState: invalid args");
        return JNI_FALSE;
    }
    ID3D12PipelineState* pso = hasDepth == JNI_TRUE ? pl->withDepth.Get()
                                                     : pl->withoutDepth.Get();
    if (!pso) pso = pl->withDepth.Get();
    if (!pso || !pl->rootSignature) return JNI_FALSE;
    r->setRootSignature(pl->rootSignature.Get());
    r->setPipelineState(pso);
    r->setPrimitiveTopology(bundlePrimitiveTopology(pl->topology));
    // P33：记录管线，使 setVertexBuffer 能与同步路径一样用修正 stride 覆盖 Java 传入值。
    r->setPipeline(pl);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleSetDescriptorTable(
    JNIEnv*, jclass, jlong pool, jint worker, jint slot, jlong gpuHandle) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    if (!r) {
        logFail("dx12AsyncBundleSetDescriptorTable: invalid recorder");
        return JNI_FALSE;
    }
    D3D12_GPU_DESCRIPTOR_HANDLE h{};
    h.ptr = (UINT64)gpuHandle;
    r->setDescriptorTable((UINT)slot, h);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleSetVertexBuffer(
    JNIEnv*, jclass, jlong pool, jint worker, jint slot, jlong buffer,
    jlong offset, jint stride) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    Dx12Object* buf = toPtr<Dx12Object>(buffer);
    if (!r || !buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource
        || slot < 0 || offset < 0 || offset >= buf->size) {
        logFail("dx12AsyncBundleSetVertexBuffer: invalid args");
        return JNI_FALSE;
    }
    D3D12_VERTEX_BUFFER_VIEW vb{};
    vb.BufferLocation = cachedGpuVA(buf) + (UINT64)offset;
    vb.SizeInBytes = (UINT)(buf->size - offset);
    // P33：与同步路径 setVertexBuffer 一致，优先使用管线记录的修正 stride
    // （Java 的 getVertexSize() 在部分管线上不等于实际顶点步长）。
    UINT effectiveStride = (UINT)stride;
    const UINT corrected = r->correctedStride((int)slot);
    if (corrected > 0) effectiveStride = corrected;
    vb.StrideInBytes = effectiveStride;
    r->setVertexBuffers((UINT)slot, 1, &vb);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleSetIndexBuffer(
    JNIEnv*, jclass, jlong pool, jint worker, jlong buffer, jint indexType) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    Dx12Object* buf = toPtr<Dx12Object>(buffer);
    if (!r || !buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
        logFail("dx12AsyncBundleSetIndexBuffer: invalid args");
        return JNI_FALSE;
    }
    D3D12_INDEX_BUFFER_VIEW ib{};
    ib.BufferLocation = cachedGpuVA(buf);
    ib.SizeInBytes = (UINT)buf->size;
    ib.Format = indexType == 1 ? DXGI_FORMAT_R32_UINT : DXGI_FORMAT_R16_UINT;
    r->setIndexBuffer(&ib);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleDrawIndexed(
    JNIEnv*, jclass, jlong pool, jint worker, jint indexCount, jint instanceCount,
    jint firstIndex, jint baseVertex, jint firstInstance) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    if (!r) return JNI_FALSE;
    r->drawIndexedInstanced((UINT)indexCount, (UINT)instanceCount, (UINT)firstIndex,
        (INT)baseVertex, (UINT)firstInstance);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleDraw(
    JNIEnv*, jclass, jlong pool, jint worker, jint vertexCount, jint instanceCount,
    jint firstVertex, jint firstInstance) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    if (!r) return JNI_FALSE;
    r->drawInstanced((UINT)vertexCount, (UINT)instanceCount, (UINT)firstVertex,
        (UINT)firstInstance);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncBundleDrawIndexedIndirect(
    JNIEnv*, jclass, jlong pool, jint worker, jlong commands, jlong offset,
    jint drawCount) {
    BundleRecorderPool* p = toPtr<BundleRecorderPool>(pool);
    BundleRecorder* r = p ? p->recorder((UINT)worker) : nullptr;
    Dx12Object* cmds = toPtr<Dx12Object>(commands);
    if (!r || !cmds || cmds->kind != Dx12Object::Kind::Buffer || !cmds->resource) {
        logFail("dx12AsyncBundleDrawIndexedIndirect: invalid args");
        return JNI_FALSE;
    }
    if (!r->drawIndexedIndirect(cmds->resource.Get(), (UINT64)offset, (UINT)drawCount)) {
        logFail("dx12AsyncBundleDrawIndexedIndirect: no command signature");
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

}  // extern "C"
