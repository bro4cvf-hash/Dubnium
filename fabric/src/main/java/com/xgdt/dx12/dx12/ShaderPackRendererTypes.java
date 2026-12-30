package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.slf4j.Logger;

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
        GpuFormat format() {
            return this.texture.getFormat();
        }

        void close() {
            this.view.close();
            this.texture.close();
        }
    }

    static GpuFormat resolveBufferFormat(String name) {
        if (name == null || name.isBlank()) {
            return GpuFormat.RGBA16_FLOAT;
        }
        return switch (name.trim().toUpperCase(Locale.ROOT)) {
            case "R11G11B10_FLOAT", "R11F_G11F_B10F", "RG11B10_FLOAT" -> GpuFormat.RG11B10_FLOAT;
            case "RGBA8", "RGBA8_UNORM" -> GpuFormat.RGBA8_UNORM;
            case "RGBA8_SNORM" -> GpuFormat.RGBA8_SNORM;
            case "RGB8", "RGB8_UNORM" -> GpuFormat.RGB8_UNORM;
            case "RGB8_SNORM" -> GpuFormat.RGB8_SNORM;
            case "RGBA16", "RGBA16_UNORM" -> GpuFormat.RGBA16_UNORM;
            case "RGB16", "RGB16_UNORM" -> GpuFormat.RGB16_UNORM;
            case "RG16", "RG16_UNORM" -> GpuFormat.RG16_UNORM;
            case "R16", "R16_UNORM" -> GpuFormat.R16_UNORM;
            case "RGB16F", "RGB16_FLOAT" -> GpuFormat.RGB16_FLOAT;
            case "RG16F", "RG16_FLOAT" -> GpuFormat.RG16_FLOAT;
            case "R16F", "R16_FLOAT" -> GpuFormat.R16_FLOAT;
            case "R32F", "R32_FLOAT" -> GpuFormat.R32_FLOAT;
            case "R8", "R8_UNORM" -> GpuFormat.R8_UNORM;
            case "RGB10_A2", "RGB10A2", "RGB10A2_UNORM" -> GpuFormat.RGB10A2_UNORM;
            default -> GpuFormat.RGBA16_FLOAT;
        };
    }

    static boolean isFallbackOrDepthInput(String name) {
        return "noisetex".equals(name) || "shadowtex0".equals(name) || "shadowtex1".equals(name)
            || "shadowcolor0".equals(name) || "shadowcolor1".equals(name)
            || "normals".equals(name) || "specular".equals(name)
            || "depthtex0".equals(name) || "depthtex1".equals(name);
    }

    static PackTexture createSolidFallback(Dx12CommandEncoderBackend encoder, String label,
                                           int r, int g, int b, int a, int bindingType) {
        byte[] data = new byte[]{(byte) r, (byte) g, (byte) b, (byte) a};
        Dx12GpuTexture texture = new Dx12GpuTexture(GpuTexture.USAGE_TEXTURE_BINDING,
            label, GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
        encoder.writeToTexture(texture, ByteBuffer.wrap(data), 0, 0, 0, 0, 1, 1);
        return new PackTexture(texture, new Dx12GpuTextureView(texture, 0, 1), bindingType);
    }

    static PackTexture createNoiseFallback(Dx12CommandEncoderBackend encoder) {
        int size = 64;
        byte[] data = new byte[size * size * 4];
        int state = 0x9E3779B9;
        for (int i = 0; i < data.length; i++) {
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            data[i] = (byte) (state & 0xFF);
        }
        Dx12GpuTexture texture = new Dx12GpuTexture(GpuTexture.USAGE_TEXTURE_BINDING,
            "shaderpack noisetex fallback", GpuFormat.RGBA8_UNORM, size, size, 1, 1);
        encoder.writeToTexture(texture, ByteBuffer.wrap(data), 0, 0, 0, 0, size, size);
        return new PackTexture(texture, new Dx12GpuTextureView(texture, 0, 1), 7);
    }

    static void ensureFallbacks(Dx12CommandEncoderBackend encoder,
                                Map<String, PackTexture> fallbacks,
                                List<ShaderPackManifest.Pass> passes) {
        for (ShaderPackManifest.Pass pass : passes) {
            for (String input : pass.inputs()) {
                if (fallbacks.containsKey(input) || !isFallbackOrDepthInput(input)) {
                    continue;
                }
                switch (input) {
                    case "noisetex" -> fallbacks.put(input, createNoiseFallback(encoder));
                    case "shadowtex0", "shadowtex1" -> fallbacks.put(input,
                        createSolidFallback(encoder, "shaderpack " + input, 255, 255, 255, 255, 8));
                    case "shadowcolor0", "shadowcolor1" -> fallbacks.put(input,
                        createSolidFallback(encoder, "shaderpack " + input, 255, 255, 255, 255, 3));
                    case "normals" -> fallbacks.put(input,
                        createSolidFallback(encoder, "shaderpack normals", 128, 128, 255, 255, 3));
                    case "specular" -> fallbacks.put(input,
                        createSolidFallback(encoder, "shaderpack specular", 0, 0, 0, 0, 3));
                    default -> { }
                }
            }
        }
    }

    static PackTexture createPackTexture(Dx12CommandEncoderBackend encoder, ShaderPack pack,
                                         ShaderPackManifest.TextureDecl decl, Logger logger) {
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
            if (pack.isIris()) {
                return fallbackPackTexture(encoder, decl, logger, "找不到纹理资源");
            }
            throw new IllegalArgumentException("找不到纹理资源: " + decl.path());
        }
        if (isPng(decl.path(), bytes)) {
            return createPngPackTexture(encoder, decl, bytes, logger);
        }
        if (pack.isIris() && decl.width() == 1 && decl.height() == 1 && decl.depth() == 1 && bytes.length != 4) {
            return fallbackPackTexture(encoder, decl, logger, "非 PNG 纹理暂不支持解码");
        }
        long voxels = (long) decl.width() * decl.height() * decl.depth();
        if (format == GpuFormat.RGB16_FLOAT && bytes.length == voxels * 6L) {
            bytes = expandRgb16fToRgba16f(bytes, (int) voxels);
            format = GpuFormat.RGBA16_FLOAT;
        } else if (format == GpuFormat.RGB8_UNORM && bytes.length == voxels * 3L) {
            bytes = expandRgb8ToRgba8(bytes, (int) voxels);
            format = GpuFormat.RGBA8_UNORM;
        }
        int texelBytes = format.blockSize();
        long sliceBytes = (long) decl.width() * decl.height() * texelBytes;
        long expected = sliceBytes * decl.depth();
        if (bytes.length < expected) {
            if (pack.isIris()) {
                return fallbackPackTexture(encoder, decl, logger, "数据不足 " + bytes.length + "/" + expected);
            }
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
        int bindingType = decl.linear() ? (decl.wrap() ? 7 : 3) : (decl.wrap() ? 1 : 4);
        logger.info("[shaderpack] 上传自定义纹理 '{}' {}x{}x{} fmt={} wrap={} type={}",
            decl.name(), decl.width(), decl.height(), decl.depth(), decl.format(),
            decl.wrap(), bindingType);
        return new PackTexture(texture, view, bindingType);
    }

    private static byte[] expandRgb16fToRgba16f(byte[] src, int voxels) {
        byte[] dst = new byte[voxels * 8];
        for (int i = 0; i < voxels; i++) {
            int s = i * 6, d = i * 8;
            System.arraycopy(src, s, dst, d, 6);
            dst[d + 6] = 0x00;
            dst[d + 7] = 0x3C; // binary16 1.0 (little-endian)
        }
        return dst;
    }

    private static byte[] expandRgb8ToRgba8(byte[] src, int voxels) {
        byte[] dst = new byte[voxels * 4];
        for (int i = 0; i < voxels; i++) {
            int s = i * 3, d = i * 4;
            dst[d] = src[s];
            dst[d + 1] = src[s + 1];
            dst[d + 2] = src[s + 2];
            dst[d + 3] = (byte) 0xFF;
        }
        return dst;
    }

    private static boolean isPng(String path, byte[] bytes) {
        if (bytes.length >= 8
            && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
            && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A) {
            return true;
        }
        return path != null && path.toLowerCase(Locale.ROOT).endsWith(".png");
    }

    private static PackTexture createPngPackTexture(Dx12CommandEncoderBackend encoder,
                                                    ShaderPackManifest.TextureDecl decl,
                                                    byte[] bytes, Logger logger) {
        BufferedImage img;
        try {
            img = ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            return fallbackPackTexture(encoder, decl, logger, "PNG 解码异常: " + e.getMessage());
        }
        if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0) {
            return fallbackPackTexture(encoder, decl, logger, "PNG 解码返回空图像");
        }
        int w = img.getWidth(), h = img.getHeight();
        int[] argb = img.getRGB(0, 0, w, h, null, 0, w);
        byte[] rgba = new byte[argb.length * 4];
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i], o = i * 4;
            rgba[o] = (byte) ((p >>> 16) & 0xFF);
            rgba[o + 1] = (byte) ((p >>> 8) & 0xFF);
            rgba[o + 2] = (byte) (p & 0xFF);
            rgba[o + 3] = (byte) ((p >>> 24) & 0xFF);
        }
        Dx12GpuTexture texture = new Dx12GpuTexture(GpuTexture.USAGE_TEXTURE_BINDING,
            "shaderpack " + decl.name(), GpuFormat.RGBA8_UNORM, w, h, 1, 1);
        encoder.writeToTexture(texture, ByteBuffer.wrap(rgba), 0, 0, 0, 0, w, h);
        Dx12GpuTextureView view = new Dx12GpuTextureView(texture, 0, 1);
        int bindingType = decl.linear() ? (decl.wrap() ? 7 : 3) : (decl.wrap() ? 1 : 4);
        logger.info("[shaderpack] 上传自定义纹理 '{}' {}x{}x1 fmt={} (PNG->RGBA8) wrap={} type={}",
            decl.name(), w, h, GpuFormat.RGBA8_UNORM.ordinal(), decl.wrap(), bindingType);
        return new PackTexture(texture, view, bindingType);
    }

    private static PackTexture fallbackPackTexture(Dx12CommandEncoderBackend encoder,
                                                   ShaderPackManifest.TextureDecl decl,
                                                   Logger logger, String reason) {
        String lower = decl.name() == null ? "" : decl.name().toLowerCase(Locale.ROOT);
        if (lower.contains("noise")) {
            logger.warn("[shaderpack] 纹理 '{}' ({}) — 回退到 64x64 程序噪声", decl.name(), reason);
            return createNoiseFallback(encoder);
        }
        logger.warn("[shaderpack] 纹理 '{}' ({}) — 回退到 1x1 白色占位", decl.name(), reason);
        return createSolidFallback(encoder, "shaderpack " + decl.name(), 255, 255, 255, 255,
            decl.linear() ? (decl.wrap() ? 7 : 3) : (decl.wrap() ? 1 : 4));
    }
}
