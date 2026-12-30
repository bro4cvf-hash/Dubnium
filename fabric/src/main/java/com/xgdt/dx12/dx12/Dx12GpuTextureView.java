package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * D3D12-backed {@link GpuTextureView} (an SRV over a {@link Dx12GpuTexture}).
 */
@Environment(EnvType.CLIENT)
public class Dx12GpuTextureView implements GpuTextureView {
    private final GpuTexture texture;
    private final int mipLevels;
    private long handle;
    private boolean closed;
    /** P3b：本 view 的 base mip（render pass 绑 RTV 时须用，图集逐级上传 mip）。 */
    private final int baseMip;

    public Dx12GpuTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        this.texture = texture;
        this.baseMip = baseMipLevel;
        this.mipLevels = mipLevels;
        Dx12GpuTexture dx12Texture = (Dx12GpuTexture) texture;
        // 镜像 VulkanGpuTextureView：构造时注册 view 引用，close() 时 removeViews
        dx12Texture.addViews();
        this.handle = Dx12Native.dx12CreateTextureView(dx12Texture.handle(), baseMipLevel, mipLevels);
        if (this.handle == 0) {
            throw new IllegalStateException("dx12CreateTextureView returned a null handle");
        }
    }

    private Dx12GpuTextureView(long handle) {
        this.texture = null;
        this.baseMip = 0;
        this.mipLevels = 1;
        this.handle = handle;
        this.closed = false;
    }

    /** Wraps an existing native view handle without taking ownership or registering with a Java texture. */
    public static Dx12GpuTextureView wrapNonOwning(long handle) {
        return new Dx12GpuTextureView(handle);
    }

    @Override
    public GpuTexture texture() {
        return this.texture;
    }

    @Override
    public int baseMipLevel() {
        return this.baseMip;
    }

    @Override
    public int mipLevels() {
        return this.mipLevels;
    }

    @Override
    public int getWidth(int mipLevel) {
        return this.texture != null ? this.texture.getWidth(this.baseMip + mipLevel) : 0;
    }

    @Override
    public int getHeight(int mipLevel) {
        return this.texture != null ? this.texture.getHeight(this.baseMip + mipLevel) : 0;
    }

    /** Native handle ({@code Dx12Object*} as long). */
    public long handle() {
        return this.handle;
    }

    /** 该 view 指向的 base mip slice（render pass 附件 RTV/DSV 绑定用）。 */
    public int baseMip() {
        return this.baseMip;
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        long h = this.handle;
        this.handle = 0L;
        if (this.texture == null) {
            return;
        }
        if (h != 0L) {
            com.xgdt.dx12.entity.GpuEntityManager.notifyTextureViewClosed(h);
        }
        GpuTexture tex = this.texture();
        String label = tex.getLabel();
        if (label != null && (label.contains("font") || label.contains("glyph") || label.contains("atlas"))) {
            com.xgdt.dx12.dx12.PerfClock.bumpFontGeneration();
        }
        // 镜像 VulkanGpuTextureView.close()：先通知 texture 移除本 view 引用，
        // 再销毁 native 层描述符（入 gPendingDeletes 延迟销毁，等 GPU 空闲后释放）。
        ((Dx12GpuTexture) tex).removeViews();
        Dx12Native.dx12DestroyResource(h);
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }
}
