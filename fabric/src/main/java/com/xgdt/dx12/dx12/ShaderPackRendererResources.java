package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scene views, intermediate targets, history buffer, and custom pack textures for
 * {@link Dx12ShaderPackRenderer}.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackRendererResources {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");

    /** 主目标 / 深度纹理句柄 -> SRV 视图（RenderTarget 重建后句柄变化，自动失效）。 */
    private final Map<Long, Dx12GpuTextureView> sceneViews = new HashMap<>();
    private final List<ShaderPackRendererTypes.Intermediate> intermediates = new ArrayList<>();
    /**
     * 包内自定义纹理（{@code texture:NAME}）。独立于 {@link #sceneViews}：后者每帧
     * 会被 {@link #retainViews} 按主目标句柄裁掉，自定义纹理会因此每帧重建。
     */
    private final Map<String, ShaderPackRendererTypes.PackTexture> packTextures = new HashMap<>();
    /** 上一帧最终画面的副本（{@code history_color} 端点），仅在有 pass 使用时分配。 */
    private ShaderPackRendererTypes.Intermediate history;

    /** 分配上一帧画面副本（RGBA16F），首次分配时清成黑色避免读到未初始化内存。 */
    void ensureHistory(long ctx, int width, int height) {
        ShaderPackRendererTypes.Intermediate current = this.history;
        if (current != null && current.width() == width && current.height() == height) {
            return;
        }
        if (current != null) {
            current.close();
        }
        Dx12GpuTexture texture = new Dx12GpuTexture(
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
            "shaderpack history", GpuFormat.RGBA16_FLOAT, width, height, 1, 1);
        Dx12GpuTextureView view = new Dx12GpuTextureView(texture, 0, 1);
        this.history = new ShaderPackRendererTypes.Intermediate(texture, view, width, height);
        Dx12Native.dx12ClearColorTexture(ctx, texture.handle(), 0.0f, 0.0f, 0.0f, 1.0f);
    }

    private ShaderPackRendererTypes.Dx12TextureRef historyRef() {
        ShaderPackRendererTypes.Intermediate current = this.history;
        return new ShaderPackRendererTypes.Dx12TextureRef(current.texture(), current.view(),
            current.texture().getFormat().ordinal());
    }

    /** 把本帧最终主目标内容拷进 history，供下一帧的 {@code history_color} 采样。 */
    void captureHistory(long ctx, ShaderPack pack, Dx12GpuTexture color,
                        Dx12GpuTextureView colorView, int sceneFormat, int width, int height,
                        Minecraft minecraft, long uniformHandle, int passIndex,
                        long frameIndex, float deltaSeconds,
                        ShaderPackRendererPipelines pipelines,
                        ShaderPackRendererUniforms uniforms) {
        long pipeline = pipelines.copyPipeline(GpuFormat.RGBA16_FLOAT.ordinal());
        if (pipeline == 0L) {
            return;
        }
        int offset = uniforms.writeUniforms(pack, width, height, minecraft, null,
            passIndex, frameIndex, deltaSeconds);
        Dx12Native.dx12BeginRenderPass(ctx, new long[]{this.history.texture().handle()},
            new int[]{0}, new byte[]{0}, null, 0L, 0, (byte) 0, 0.0, 0, 0, width, height);
        try {
            Dx12Native.dx12SetPipeline(ctx, pipeline, false);
            ShaderPackRendererPipelines.pushDescriptors(ctx,
                List.of(new ShaderPackRendererTypes.Dx12TextureRef(color, colorView, sceneFormat)),
                uniformHandle, offset);
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }
    }

    ShaderPackRendererTypes.Dx12TextureRef resolveInput(String name, Dx12GpuTexture color,
                                                        Dx12GpuTextureView colorView,
                                                        Dx12GpuTexture depth,
                                                        Dx12GpuTextureView depthView) {
        if ("scene_color".equals(name)) {
            return new ShaderPackRendererTypes.Dx12TextureRef(
                color, colorView, color.getFormat().ordinal());
        }
        if ("scene_depth".equals(name)) {
            return new ShaderPackRendererTypes.Dx12TextureRef(
                depth, depthView, depth.getFormat().ordinal());
        }
        if ("history_color".equals(name)) {
            return historyRef();
        }
        if (name.startsWith("texture:")) {
            String textureName = name.substring("texture:".length()).trim();
            ShaderPackRendererTypes.PackTexture texture = this.packTextures.get(textureName);
            if (texture == null) {
                throw new IllegalArgumentException("未上传的自定义纹理: " + name);
            }
            return new ShaderPackRendererTypes.Dx12TextureRef(texture.texture(), texture.view(),
                texture.texture().getFormat().ordinal(), texture.bindingType());
        }
        if (name.startsWith("fx:")) {
            try {
                int index = Integer.parseInt(name.substring(3).trim());
                return intermediateRef(index, color.getWidth(0), color.getHeight(0));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("无效的输入目标: " + name);
            }
        }
        throw new IllegalArgumentException("未知的输入目标: " + name
            + "（可用：scene_color / scene_depth / history_color / fx:N / texture:NAME）");
    }

    /**
     * 上传本帧被 pass 引用的自定义纹理（{@code texture:NAME}），已上传过的直接复用。
     *
     * <p>体积纹理逐切片上传：native 侧的 {@code copyBufferToTexture} 对
     * {@code TEXTURE3D} 会把 {@code layer} 当作 dstZ（subresource 只有 mip 一维）。
     */
    void uploadPackTextures(Dx12CommandEncoderBackend encoder, ShaderPack pack,
                            ShaderPackManifest manifest,
                            List<ShaderPackManifest.Pass> passes) {
        Set<String> referenced = new LinkedHashSet<>();
        for (ShaderPackManifest.Pass pass : passes) {
            for (String input : pass.inputs()) {
                if (input.startsWith("texture:")) {
                    referenced.add(input.substring("texture:".length()).trim());
                }
            }
        }
        for (String name : referenced) {
            if (this.packTextures.containsKey(name)) {
                continue;
            }
            ShaderPackManifest.TextureDecl decl = manifest.texture(name);
            if (decl == null) {
                throw new IllegalArgumentException("pass 引用了未声明的纹理: texture:" + name);
            }
            this.packTextures.put(name, createPackTexture(encoder, pack, decl));
        }
    }

    private ShaderPackRendererTypes.PackTexture createPackTexture(
        Dx12CommandEncoderBackend encoder, ShaderPack pack, ShaderPackManifest.TextureDecl decl) {
        GpuFormat[] formats = GpuFormat.values();
        if (decl.format() < 0 || decl.format() >= formats.length) {
            throw new IllegalArgumentException("纹理 '" + decl.name() + "' 的 format 越界: "
                + decl.format());
        }
        GpuFormat format = formats[decl.format()];
        byte[] bytes;
        try {
            bytes = pack.readBytes(decl.path());
        } catch (IOException e) {
            throw new UncheckedIOException("读取纹理失败: " + decl.path(), e);
        }
        if (bytes == null) {
            throw new IllegalArgumentException("找不到纹理资源: " + decl.path());
        }
        int texelBytes = format.blockSize();
        long sliceBytes = (long) decl.width() * decl.height() * texelBytes;
        long expected = sliceBytes * decl.depth();
        if (bytes.length < expected) {
            throw new IllegalArgumentException("纹理 '" + decl.name() + "' 数据不足: 需要 "
                + expected + " 字节，实际 " + bytes.length);
        }

        int usage = GpuTexture.USAGE_TEXTURE_BINDING
            | (decl.volume() ? ShaderPackRendererShaders.USAGE_VOLUME_3D : 0);
        Dx12GpuTexture texture = new Dx12GpuTexture(usage, "shaderpack " + decl.name(),
            format, decl.width(), decl.height(), decl.depth(), 1);
        for (int z = 0; z < decl.depth(); z++) {
            ByteBuffer slice = ByteBuffer.wrap(bytes, (int) (z * sliceBytes), (int) sliceBytes)
                .slice();
            encoder.writeToTexture(texture, slice, 0, z, 0, 0, decl.width(), decl.height());
        }
        Dx12GpuTextureView view = new Dx12GpuTextureView(texture, 0, 1);

        // 静态采样器类型：7 = linear + WRAP，3 = linear + CLAMP，1 = point + WRAP，
        // 4 = point/mip-linear + CLAMP（见 native createGraphicsPipeline）。
        int bindingType;
        if (decl.linear()) {
            bindingType = decl.wrap() ? 7 : 3;
        } else {
            bindingType = decl.wrap() ? 1 : 4;
        }
        LOGGER.info("[shaderpack] 上传自定义纹理 '{}' {}x{}x{} fmt={} wrap={} type={}",
            decl.name(), decl.width(), decl.height(), decl.depth(), decl.format(),
            decl.wrap(), bindingType);
        return new ShaderPackRendererTypes.PackTexture(texture, view, bindingType);
    }

    ShaderPackRendererTypes.Dx12TextureRef intermediateRef(int index, int width, int height) {
        ShaderPackRendererTypes.Intermediate intermediate = this.intermediate(index, width, height);
        return new ShaderPackRendererTypes.Dx12TextureRef(intermediate.texture(), intermediate.view(),
            intermediate.texture().getFormat().ordinal());
    }

    ShaderPackRendererTypes.Intermediate intermediate(int index, int width, int height) {
        while (this.intermediates.size() <= index) {
            this.intermediates.add(null);
        }
        ShaderPackRendererTypes.Intermediate current = this.intermediates.get(index);
        if (current != null && current.width() == width && current.height() == height) {
            return current;
        }
        if (current != null) {
            current.close();
        }
        Dx12GpuTexture texture = new Dx12GpuTexture(
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT
                | ShaderPackRendererShaders.USAGE_UNORDERED_ACCESS,
            "shaderpack fx:" + index, GpuFormat.RGBA16_FLOAT, width, height, 1, 1);
        Dx12GpuTextureView view = new Dx12GpuTextureView(texture, 0, 1);
        ShaderPackRendererTypes.Intermediate created =
            new ShaderPackRendererTypes.Intermediate(texture, view, width, height);
        this.intermediates.set(index, created);
        return created;
    }

    Dx12GpuTextureView view(Dx12GpuTexture texture) {
        long handle = texture.handle();
        Dx12GpuTextureView existing = this.sceneViews.get(handle);
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        if (existing != null) {
            this.sceneViews.remove(handle);
        }
        Dx12GpuTextureView created = new Dx12GpuTextureView(texture, 0, texture.getMipLevels());
        this.sceneViews.put(handle, created);
        return created;
    }

    /** 关闭除给定句柄之外的全部缓存视图（RenderTarget 重建后旧句柄已失效）。 */
    void retainViews(long keepA, long keepB) {
        var iterator = this.sceneViews.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, Dx12GpuTextureView> entry = iterator.next();
            if (entry.getKey() != keepA && entry.getKey() != keepB) {
                entry.getValue().close();
                iterator.remove();
            }
        }
    }

    void clear() {
        for (Map.Entry<Long, Dx12GpuTextureView> entry : this.sceneViews.entrySet()) {
            entry.getValue().close();
        }
        this.sceneViews.clear();
        for (ShaderPackRendererTypes.Intermediate intermediate : this.intermediates) {
            if (intermediate != null) {
                intermediate.close();
            }
        }
        this.intermediates.clear();
        if (this.history != null) {
            this.history.close();
            this.history = null;
        }
        for (ShaderPackRendererTypes.PackTexture texture : this.packTextures.values()) {
            texture.close();
        }
        this.packTextures.clear();
    }
}
