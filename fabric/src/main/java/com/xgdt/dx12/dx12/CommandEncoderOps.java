package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.nio.ByteBuffer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.joml.Vector4fc;

/**
 * Clear and buffer/texture copy recording helpers extracted from
 * {@link Dx12CommandEncoderBackend}.
 */
@Environment(EnvType.CLIENT)
final class CommandEncoderOps {
    private CommandEncoderOps() {}

    static void clearColorAndDepthRegion(Dx12CommandEncoderBackend enc,
        CommandEncoderStateCache stateCache, GpuTexture colorTexture, Vector4fc clearColor,
        GpuTexture depthTexture, double clearDepth, int regionX, int regionY,
        int regionWidth, int regionHeight) {
        Dx12StickyPass.flushIfOpen(enc);
        stateCache.flushPendingClears();
        enc.dx12EnsureListOpen();
        long colorTexHandle = ((Dx12GpuTexture) colorTexture).handle();
        long depthTexHandle = ((Dx12GpuTexture) depthTexture).handle();
        stateCache.invalidateDescIfTextureUsed(colorTexHandle);
        stateCache.invalidateDescIfTextureUsed(depthTexHandle);
        Dx12Native.dx12ClearColorTextureRegion(enc.ctx, colorTexHandle,
            clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w(),
            regionX, regionY, regionWidth, regionHeight);
        Dx12Native.dx12ClearDepthTextureRegion(enc.ctx, depthTexHandle,
            clearDepth, regionX, regionY, regionWidth, regionHeight);
    }

    static void writeToBuffer(Dx12CommandEncoderBackend enc,
        Dx12TransientMemory transientMemory, CommandEncoderStateCache stateCache,
        GpuBufferSlice destination, ByteBuffer data) {
        int len = data.remaining();
        if (len == 0) {
            return;
        }
        Dx12StickyPass.flushIfOpen(enc);
        enc.dx12EnsureListOpen();
        GpuBufferSlice staging = transientMemory.uploadBufferStaging(data);
        long dstHandle = ((Dx12GpuBuffer) destination.buffer()).handle();
        stateCache.invalidateDescIfBufferUsed(dstHandle);
        Dx12Native.dx12CopyBuffer(enc.ctx, ((Dx12GpuBuffer) staging.buffer()).handle(),
            staging.offset(), dstHandle, destination.offset(), len);
    }

    static void copyToBuffer(Dx12CommandEncoderBackend enc,
        CommandEncoderStateCache stateCache, GpuBufferSlice source, GpuBufferSlice target) {
        long len = source.length();
        if (len <= 0L) {
            return;
        }
        long srcHandle = ((Dx12GpuBuffer) source.buffer()).handle();
        long dstHandle = ((Dx12GpuBuffer) target.buffer()).handle();
        if (srcHandle == dstHandle && source.offset() == target.offset()) {
            return;
        }
        Dx12StickyPass.flushIfOpen(enc);
        enc.dx12EnsureListOpen();
        if (Dx12Native.LOG_VERBOSE) {
            System.err.printf("[dx12-java] copyToBuf srcBuf=%x srcOff=%d srcLen=%d dstBuf=%x dstOff=%d%n",
                srcHandle, (int) source.offset(), (int) len, dstHandle, (int) target.offset());
            System.err.flush();
        }
        stateCache.invalidateDescIfBufferUsed(srcHandle);
        stateCache.invalidateDescIfBufferUsed(dstHandle);
        Dx12Native.dx12CopyBuffer(enc.ctx, srcHandle, source.offset(), dstHandle, target.offset(), len);
    }

    static void writeToTexture(Dx12CommandEncoderBackend enc,
        Dx12TransientMemory transientMemory, CommandEncoderStateCache stateCache,
        GpuTexture destination, ByteBuffer source, int mipLevel, int depthOrLayer,
        int destX, int destY, int width, int height) {
        Dx12StickyPass.flushIfOpen(enc);
        stateCache.flushPendingClears();
        enc.dx12EnsureListOpen();
        GpuBufferSlice staging = transientMemory.uploadStaging(source, 512, GpuBuffer.USAGE_COPY_SRC);
        long dstTexHandle = ((Dx12GpuTexture) destination).handle();
        stateCache.invalidateDescIfTextureUsed(dstTexHandle);
        Dx12Native.dx12WriteToTexture(enc.ctx, ((Dx12GpuBuffer) staging.buffer()).handle(),
            staging.offset(), width, height, dstTexHandle, mipLevel, depthOrLayer, destX, destY);
    }

    static void copyBufferToTexture(Dx12CommandEncoderBackend enc,
        CommandEncoderStateCache stateCache, GpuBufferSlice source, int sourceX, int sourceY,
        int sourceWidth, int sourceHeight, GpuTexture destination, int destinationX,
        int destinationY, int copyWidth, int copyHeight, int mipLevel, int arrayLayer) {
        Dx12StickyPass.flushIfOpen(enc);
        stateCache.flushPendingClears();
        enc.dx12EnsureListOpen();
        int texelSize = destination.getFormat().blockSize();
        long skipBytes = ((long) sourceX + (long) sourceY * sourceWidth) * texelSize;
        long srcBufHandle = ((Dx12GpuBuffer) source.buffer()).handle();
        long dstTexHandle = ((Dx12GpuTexture) destination).handle();
        stateCache.invalidateDescIfBufferUsed(srcBufHandle);
        stateCache.invalidateDescIfTextureUsed(dstTexHandle);
        Dx12Native.dx12CopyBufferToTexture(enc.ctx, srcBufHandle,
            source.offset() + skipBytes, sourceWidth, sourceHeight,
            dstTexHandle, mipLevel, arrayLayer, destinationX, destinationY, copyWidth, copyHeight);
    }

    static void copyTextureToBuffer(Dx12CommandEncoderBackend enc,
        CommandEncoderStateCache stateCache, CommandEncoderCallbacks callbacks,
        GpuTexture source, GpuBuffer destination, long offset, Runnable callback,
        int mipLevel, int x, int y, int width, int height) {
        Dx12StickyPass.flushIfOpen(enc);
        stateCache.flushPendingClears();
        enc.dx12EnsureListOpen();
        long srcTexHandle = ((Dx12GpuTexture) source).handle();
        long dstBufHandle = ((Dx12GpuBuffer) destination).handle();
        stateCache.invalidateDescIfTextureUsed(srcTexHandle);
        stateCache.invalidateDescIfBufferUsed(dstBufHandle);
        Dx12Native.dx12CopyTextureToBuffer(enc.ctx, srcTexHandle, mipLevel, 0,
            x, y, width, height, dstBufHandle, offset);
        if (callback != null) {
            callbacks.enqueueReadbackCallback(destination, offset, width, height,
                source.getFormat().blockSize(), callback);
        }
    }

    static void copyTextureToTexture(Dx12CommandEncoderBackend enc,
        CommandEncoderStateCache stateCache, GpuTexture source, GpuTexture destination,
        int mipLevel, int destX, int destY, int sourceX, int sourceY, int width, int height) {
        Dx12StickyPass.flushIfOpen(enc);
        stateCache.flushPendingClears();
        enc.dx12EnsureListOpen();
        long srcTexHandle = ((Dx12GpuTexture) source).handle();
        long dstTexHandle = ((Dx12GpuTexture) destination).handle();
        stateCache.invalidateDescIfTextureUsed(srcTexHandle);
        stateCache.invalidateDescIfTextureUsed(dstTexHandle);
        Dx12Native.dx12CopyTextureToTexture(enc.ctx, srcTexHandle,
            dstTexHandle, mipLevel, 0, sourceX, sourceY, destX, destY, width, height);
    }
}
