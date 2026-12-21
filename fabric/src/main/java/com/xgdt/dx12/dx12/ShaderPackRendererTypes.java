package com.xgdt.dx12.dx12;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Shared resource record types for {@link Dx12ShaderPackRenderer} helpers.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackRendererTypes {
    private ShaderPackRendererTypes() {
    }

    record Dx12TextureRef(Dx12GpuTexture texture, Dx12GpuTextureView view,
                          int formatOrdinal, int bindingType) {
        /** 默认按线性/CLAMP（type 3）采样：内置端点与中间纹理都用它。 */
        Dx12TextureRef(Dx12GpuTexture texture, Dx12GpuTextureView view, int formatOrdinal) {
            this(texture, view, formatOrdinal, 3);
        }
    }

    /** 包内自定义纹理：纹理 + 独立 SRV 视图 + 采样器绑定类型（3/7/1/4）。 */
    record PackTexture(Dx12GpuTexture texture, Dx12GpuTextureView view, int bindingType) {
        void close() {
            this.view.close();
            this.texture.close();
        }
    }

    /** 结构化缓冲（SSBO）：{@code unordered} 为 true 时按 UAV 绑定，否则按只读 SRV。 */
    record Ssbo(Dx12GpuBuffer buffer, int stride, int count, boolean unordered) {
        long byteSize() {
            return (long) this.stride * this.count;
        }

        void close() {
            this.buffer.close();
        }
    }

    /** 某 pass 对某个 SSBO 的绑定方式：资源来自共享缓存，读写模式取自本 pass 的声明。 */
    record SsboBinding(Ssbo ssbo, boolean writable) {
    }

    record Intermediate(Dx12GpuTexture texture, Dx12GpuTextureView view,
                        int width, int height) {
        void close() {
            this.view.close();
            this.texture.close();
        }
    }
}
