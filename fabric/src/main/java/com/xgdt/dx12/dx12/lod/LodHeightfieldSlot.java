package com.xgdt.dx12.dx12.lod;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 顶点/索引缓冲槽位：{@code ensure} 只在容量不足时重建缓冲。 */
public final class LodHeightfieldSlot {
    public Dx12GpuBuffer vertexBuffer;
    public Dx12GpuBuffer indexBuffer;
    private GpuBufferSlice.MappedView vertexView;
    private GpuBufferSlice.MappedView indexView;
    public ByteBuffer vertexData;
    public ByteBuffer indexData;
    /** 容量按“顶点数/索引数”计，字节数由 VERTEX_STRIDE 换算。 */
    private int vertexCapacity;
    private int indexCapacity;
    public int indexCount;
    /** 顶点缓冲是否由 compute（UAV）写入：DEFAULT 堆，不可 map。 */
    private boolean vertexUav;
    /** 顶点是否按 quad 方式生成，索引走共享静态模式 + ExecuteIndirect 绘制。 */
    public boolean quadMode;
    /** ExecuteIndirect 参数：{vertexCount, instanceCount, startVertex, startInstance}。 */
    public Dx12GpuBuffer argsBuffer;
    /** compute 抢槽计数器（Pass 2 清零 / Pass 0 累加 / Pass 1 读回写 args）。 */
    public Dx12GpuBuffer counterBuffer;

    public void ensure(int vertexCount, int indexCount, boolean gpu) {
        // 缓冲类型必须和本帧的建网方式一致，否则 GPU→CPU 回退时容量已够、
        // 会被误判为“无需重建”，vertexData 仍是 null。
        if (this.vertexBuffer == null || this.vertexBuffer.isClosed()
            || this.vertexCapacity < vertexCount || this.vertexUav != gpu) {
            closeVertex();
            long bytes = (long) vertexCount * LodRenderConstants.VERTEX_STRIDE;
            if (gpu) {
                // compute 只能写 DEFAULT 堆，而 DEFAULT 堆不可 map
                this.vertexBuffer = new Dx12GpuBuffer(
                    LodRenderConstants.BUFFER_USAGE_UAV | GpuBuffer.USAGE_VERTEX, bytes);
                this.vertexView = null;
                this.vertexData = null;
                this.vertexUav = true;
            } else {
                this.vertexBuffer = new Dx12GpuBuffer(
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_VERTEX, bytes);
                this.vertexView = this.vertexBuffer.map(0L, bytes, false, true);
                this.vertexData = this.vertexView.data();
                this.vertexData.order(ByteOrder.LITTLE_ENDIAN);
                this.vertexUav = false;
            }
            this.vertexCapacity = vertexCount;
        }
        this.quadMode = gpu;
        if (gpu) {
            // quad 模式：参数与计数器都是 compute 的 UAV，各给 256B（对齐友好）
            if (this.argsBuffer == null || this.argsBuffer.isClosed()) {
                this.argsBuffer = new Dx12GpuBuffer(LodRenderConstants.BUFFER_USAGE_UAV, 256L);
            }
            if (this.counterBuffer == null || this.counterBuffer.isClosed()) {
                this.counterBuffer = new Dx12GpuBuffer(LodRenderConstants.BUFFER_USAGE_UAV, 256L);
            }
            // quad 模式每格 8 个顶点（顶面 + 两条墙），索引由全局共享的静态模式提供，
            // 槽位自己不留索引
            if (this.indexBuffer != null) {
                closeIndex();
            }
            this.indexCount = 0;
            return;
        }
        closeQuadSupport();
        if (indexCount > 0
            && (this.indexBuffer == null || this.indexBuffer.isClosed()
                || this.indexCapacity < indexCount)) {
            closeIndex();
            long bytes = (long) indexCount * 4L;
            this.indexBuffer = new Dx12GpuBuffer(
                GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_INDEX, bytes);
            this.indexView = this.indexBuffer.map(0L, bytes, false, true);
            this.indexData = this.indexView.data();
            this.indexData.order(ByteOrder.LITTLE_ENDIAN);
            this.indexCapacity = indexCount;
        }
    }

    private void closeVertex() {
        if (this.vertexView != null) {
            try {
                this.vertexView.close();
            } catch (Throwable ignored) {
            }
            this.vertexView = null;
        }
        this.vertexData = null;
        if (this.vertexBuffer != null) {
            try {
                this.vertexBuffer.close();
            } catch (Throwable ignored) {
            }
            this.vertexBuffer = null;
        }
        this.vertexCapacity = 0;
        this.vertexUav = false;
        this.quadMode = false;
    }

    private void closeQuadSupport() {
        if (this.argsBuffer != null) {
            try {
                this.argsBuffer.close();
            } catch (Throwable ignored) {
            }
            this.argsBuffer = null;
        }
        if (this.counterBuffer != null) {
            try {
                this.counterBuffer.close();
            } catch (Throwable ignored) {
            }
            this.counterBuffer = null;
        }
    }

    private void closeIndex() {
        if (this.indexView != null) {
            try {
                this.indexView.close();
            } catch (Throwable ignored) {
            }
            this.indexView = null;
        }
        this.indexData = null;
        if (this.indexBuffer != null) {
            try {
                this.indexBuffer.close();
            } catch (Throwable ignored) {
            }
            this.indexBuffer = null;
        }
        this.indexCapacity = 0;
    }
}
