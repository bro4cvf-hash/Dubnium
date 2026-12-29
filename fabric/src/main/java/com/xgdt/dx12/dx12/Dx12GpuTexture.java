package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.common.BaseGpuTexture;
import com.xgdt.dx12.texture.GpuAnimTexConfig;
import java.util.Locale;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * D3D12-backed {@link GpuTexture}.
 *
 * Native counterpart: {@code dx12CreateTexture} in dx12_mc.dll, which creates a
 * committed D3D12 texture resource and returns a handle ({@code Dx12Object*}).
 */
@Environment(EnvType.CLIENT)
public class Dx12GpuTexture extends BaseGpuTexture {
    /** P68/GPU anim tex: custom native usage bit for D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS. */
    private static final int USAGE_UAV = 32;
    private static final int USAGE_CUBEMAP = 16;
    private static final int USAGE_VOLUME = 64;

    private final long handle;
    private boolean closed;
    /** View 计数器（镜像 VulkanGpuTexture.views）。close() 时若 view=0 则入延迟销毁。 */
    private int views = 0;

    public Dx12GpuTexture(@Usage int usage, String label, GpuFormat format, int width,
        int height, int depthOrLayers, int mipLevels) {
        super(usage, label, format, width, height, depthOrLayers, mipLevels);
        int nativeUsage = resolveNativeUsage(usage, label, format, depthOrLayers);
        this.handle = Dx12Native.dx12CreateTexture(nativeUsage, format.ordinal(), width, height,
            depthOrLayers, mipLevels);
        if (this.handle == 0) {
            throw new IllegalStateException("dx12CreateTexture returned a null handle");
        }
    }

    private static int resolveNativeUsage(@Usage int usage, String label, GpuFormat format,
        int depthOrLayers) {
        if ((usage & USAGE_UAV) != 0 || depthOrLayers != 1) {
            return usage;
        }
        if ((usage & (USAGE_CUBEMAP | USAGE_VOLUME)) != 0 || format != GpuFormat.RGBA8_UNORM) {
            return usage;
        }
        if (label != null && label.toLowerCase(Locale.ROOT).contains("atlas")
            && GpuAnimTexConfig.shouldUseGpuAnimTex()) {
            return usage | USAGE_UAV;
        }
        return usage;
    }

    /** Native handle ({@code Dx12Object*} as long). */
    public long handle() {
        return this.handle;
    }

    /** 镜像 {@code VulkanGpuTexture.addViews}：每创建一个 TextureView 时调用。 */
    public void addViews() {
        ++this.views;
    }

    /** 镜像 {@code VulkanGpuTexture.removeViews}：关闭 TextureView 时调用；
     * 若 texture 本身也已 close 且无残留 view，则入延迟销毁队列。 */
    public void removeViews() {
        --this.views;
        if (this.views < 0) {
            throw new IllegalStateException("Too many views removed from texture");
        }
        if (this.closed && this.views == 0) {
            Dx12Native.dx12DestroyResource(this.handle);
        }
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (this.views == 0) {
            Dx12Native.dx12DestroyResource(this.handle);
        }
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }
}
