package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

/**
 * Unpacks {@link RenderPassDescriptor}, folds deferred full-texture clears,
 * begins the native render pass, and manages reusable pass instance acquisition.
 */
@Environment(EnvType.CLIENT)
final class CommandEncoderPassFactory {
    private static final int CACHED_COLOR_SLOTS = 4;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final float[] EMPTY_FLOATS = new float[0];

    private final long[][] scratchColorTextures = new long[CACHED_COLOR_SLOTS][];
    private final int[][] scratchColorMips = new int[CACHED_COLOR_SLOTS][];
    private final byte[][] scratchColorClearFlags = new byte[CACHED_COLOR_SLOTS][];
    private final float[][] scratchClearColors = new float[CACHED_COLOR_SLOTS][];

    private final Dx12CommandEncoderBackend owner;

    CommandEncoderPassFactory(Dx12CommandEncoderBackend owner) {
        this.owner = owner;
    }

    Dx12RenderPassBackend create(RenderPassDescriptor descriptor, CommandEncoderStateCache stateCache) {
        List<RenderPassDescriptor.@Nullable Attachment<Optional<Vector4fc>>> colorAttachments =
            descriptor.colorAttachments();
        int colorCount = colorAttachments.size();
        long[] colorTextures;
        int[] colorMips;
        byte[] colorClearFlags;
        float[] clearColors;
        if (colorCount == 0) {
            colorTextures = CommandEncoderStateCache.EMPTY_LONGS;
            colorMips = CommandEncoderStateCache.EMPTY_INTS;
            colorClearFlags = EMPTY_BYTES;
            clearColors = EMPTY_FLOATS;
        } else if (colorCount <= CACHED_COLOR_SLOTS) {
            int slot = colorCount - 1;
            if (this.scratchColorTextures[slot] == null) {
                this.scratchColorTextures[slot] = new long[colorCount];
                this.scratchColorMips[slot] = new int[colorCount];
                this.scratchColorClearFlags[slot] = new byte[colorCount];
                this.scratchClearColors[slot] = new float[colorCount * 4];
            }
            colorTextures = this.scratchColorTextures[slot];
            colorMips = this.scratchColorMips[slot];
            colorClearFlags = this.scratchColorClearFlags[slot];
            clearColors = this.scratchClearColors[slot];
        } else {
            colorTextures = new long[colorCount];
            colorMips = new int[colorCount];
            colorClearFlags = new byte[colorCount];
            clearColors = new float[colorCount * 4];
        }
        for (int i = 0; i < colorCount; ++i) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> attachment = colorAttachments.get(i);
            if (attachment == null) {
                colorTextures[i] = 0L;  // withUnusedColorAttachment
                colorMips[i] = 0;
                colorClearFlags[i] = 0;
                continue;
            }
            GpuTextureView view = attachment.textureView();
            colorTextures[i] = ((Dx12GpuTexture) view.texture()).handle();
            // P3b：把 view 的 base mip 传给 native RTV（TextureAtlas 对 mipViews[level]
            // 逐级上传；此前 RTV 恒绑 mip0 → 图集 mip1+ 从未写入，远处大 LOD 采样
            // 到未初始化内容）。
            colorMips[i] = (view instanceof Dx12GpuTextureView dx12View) ? dx12View.baseMip() : 0;
            if (attachment.clearValue().isPresent()) {
                Vector4fc color = attachment.clearValue().get();
                colorClearFlags[i] = 1;
                clearColors[i * 4] = color.x();
                clearColors[i * 4 + 1] = color.y();
                clearColors[i * 4 + 2] = color.z();
                clearColors[i * 4 + 3] = color.w();
            } else {
                colorClearFlags[i] = 0;
            }
        }

        long depthTexture = 0L;
        int depthMip = 0;
        byte depthClearFlag = 0;
        double depthClearValue = 0.0;
        RenderPassDescriptor.Attachment<OptionalDouble> depthAttachment = descriptor.depthAttachment();
        if (depthAttachment != null) {
            GpuTextureView depthView = depthAttachment.textureView();
            depthTexture = ((Dx12GpuTexture) depthView.texture()).handle();
            if (depthView instanceof Dx12GpuTextureView dx12View) {
                depthMip = dx12View.baseMip();
            }
            if (depthAttachment.clearValue().isPresent()) {
                depthClearFlag = 1;
                depthClearValue = depthAttachment.clearValue().getAsDouble();
            }
        }

        RenderPass.RenderArea area = descriptor.renderArea();
        int x = 0, y = 0, w = 0, h = 0;
        if (area != null) {
            x = area.x();
            y = area.y();
            w = area.width();
            h = area.height();
        } else {
            // Fall back to the first attachment's size (vanilla asserts non-null).
            if (colorCount > 0) {
                GpuTextureView view = colorAttachments.get(0).textureView();
                w = view.getWidth(0);
                h = view.getHeight(0);
            }
        }

        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this.owner);
        this.owner.dx12EnsureListOpen();
        // Fold pending full-texture clears into dx12BeginRenderPass when possible.
        if (stateCache.pendingColorClearCount > 0) {
            for (int i = 0; i < colorCount; ++i) {
                long ch = colorTextures[i];
                if (ch == 0L) {
                    continue;
                }
                for (int p = 0; p < stateCache.pendingColorClearCount; ++p) {
                    if (stateCache.pendingColorClearHandles[p] == ch) {
                        boolean coversFull = colorMips[i] == 0
                            && (area == null
                                || (x == 0 && y == 0
                                    && w >= stateCache.pendingColorClearWidths[p]
                                    && h >= stateCache.pendingColorClearHeights[p]));
                        int base = p * 4;
                        if (coversFull) {
                            if (colorClearFlags[i] == 0) {
                                colorClearFlags[i] = 1;
                                clearColors[i * 4] = stateCache.pendingColorClearRGBA[base];
                                clearColors[i * 4 + 1] = stateCache.pendingColorClearRGBA[base + 1];
                                clearColors[i * 4 + 2] = stateCache.pendingColorClearRGBA[base + 2];
                                clearColors[i * 4 + 3] = stateCache.pendingColorClearRGBA[base + 3];
                            }
                        } else {
                            Dx12Native.dx12ClearColorTexture(this.owner.ctx, ch,
                                stateCache.pendingColorClearRGBA[base],
                                stateCache.pendingColorClearRGBA[base + 1],
                                stateCache.pendingColorClearRGBA[base + 2],
                                stateCache.pendingColorClearRGBA[base + 3]);
                        }
                        stateCache.removePendingColorClearAt(p);
                        break;
                    }
                }
            }
        }
        if (stateCache.pendingDepthClearHandle != 0L && depthTexture == stateCache.pendingDepthClearHandle) {
            boolean coversFull = depthMip == 0
                && (area == null
                    || (x == 0 && y == 0
                        && w >= stateCache.pendingDepthClearWidth
                        && h >= stateCache.pendingDepthClearHeight));
            if (coversFull) {
                if (depthClearFlag == 0) {
                    depthClearFlag = 1;
                    depthClearValue = stateCache.pendingDepthClearValue;
                }
            } else {
                Dx12Native.dx12ClearDepthTexture(this.owner.ctx, stateCache.pendingDepthClearHandle,
                    stateCache.pendingDepthClearValue);
            }
            stateCache.pendingDepthClearHandle = 0L;
        }
        if (stateCache.lastDescValid) {
            for (int i = 0; i < colorCount && stateCache.lastDescValid; ++i) {
                stateCache.invalidateDescIfTextureUsed(colorTextures[i]);
            }
            stateCache.invalidateDescIfTextureUsed(depthTexture);
        }
        if (!this.owner.listOpen || this.owner.needsNativeListCheck) {
            this.owner.verifyAndReopenListIfNeeded();
        }
        if (IrisGbufferRuntime.hasActiveOverride() && colorCount == 1 && depthTexture != 0L) {
            long[] redirected = IrisGbufferRuntime.redirectColorTargets(colorTextures, colorTextures[0]);
            if (redirected != colorTextures) {
                colorTextures = redirected;
                colorMips = new int[redirected.length];
                byte[] newFlags = new byte[redirected.length];
                float[] newColors = new float[redirected.length * 4];
                int zeroSlot = IrisGbufferRuntime.activeUnionZeroSlot();
                if (zeroSlot >= 0 && zeroSlot < redirected.length) {
                    newFlags[zeroSlot] = colorClearFlags[0];
                    System.arraycopy(clearColors, 0, newColors, zeroSlot * 4, 4);
                }
                colorClearFlags = newFlags;
                clearColors = newColors;
            }
        }
        Dx12Native.dx12BeginRenderPass(this.owner.ctx, colorTextures, colorMips,
            colorClearFlags, clearColors, depthTexture, depthMip,
            depthClearFlag, depthClearValue, x, y, w, h);
        boolean hasDepth = depthTexture != 0L;
        // P28/P31：识别「离屏图集合成 pass」（GuiItemAtlas / PictureInPicture），其特征是
        // color[0] 的 usage == 13 = COPY_DST|TEXTURE_BINDING|RENDER_ATTACHMENT（GpuTexture 位常量
        // 1|4|8）且带 depth attachment（color depth usage==9，lightmap 则无 depth）。
        // 这类 pass 用 invertY=true 的正交投影渲染，其内容随后以 GL 自底向上的 UV 约定采样，
        // 在 D3D12（NDC Y 向上）下需要 flipY 变体管线（shader 注入 gl_Position.y 取反）修正。
        //
        // 注意：绝不能用 usage == 15（=COPY_DST|COPY_SRC|TEXTURE_BINDING|RENDER_ATTACHMENT，主窗口
        // MainTarget / TextureAtlas 的通用特征）。此前误用 15 导致每帧主窗口 pass 被判定为
        // 「离屏图集 pass」，对 item_cutout/entity_cutout 注入 Y 翻转并翻转 scissor，使 GUI 图标
        // 镜像/错位、按钮底图裁剪区错乱（实测日志中 854x480 主 pass 命中 4920 次）。
        boolean flipY = false;
        if (hasDepth && colorCount > 0) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> first = colorAttachments.get(0);
            if (first != null && first.textureView() != null) {
                int usage = ((Dx12GpuTexture) first.textureView().texture()).usage();
                if (usage == 13) {
                    flipY = true;
                    // 每个离屏 pass 都会命中（实测单次启动 6 万+ 次），必须走 verbose 门控。
                    if (Dx12Native.LOG_VERBOSE) {
                        System.err.println("[dx12-java] [P28] flipY=true for offscreen GUI atlas/PIP pass ("
                            + w + "x" + h + ")");
                        System.err.flush();
                    }
                }
            }
        }
        // P6 诊断：打印 pass 尺寸 + Java 调用来源（P29：getStackTrace() 开销大，
        // 仅 DX12_LOG_VERBOSE=1 时输出，避免图集上传时每帧数百次堆栈遍历）。
        if (Dx12Native.LOG_VERBOSE) {
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            StringBuilder sb = new StringBuilder();
            sb.append("createRenderPass: ").append(w).append('x').append(h)
                .append(" area=").append(x).append(',').append(y)
                .append(hasDepth ? " depth=yes" : " depth=no").append(" from:");
            int shown = 0;
            for (int i = 3; i < st.length && shown < 6; ++i) {
                String cn = st[i].getClassName();
                int dot = cn.lastIndexOf('.');
                sb.append(' ').append(dot >= 0 ? cn.substring(dot + 1) : cn)
                    .append('.').append(st[i].getMethodName());
                shown++;
            }
            System.err.println("[dx12-java] " + sb);
            System.err.flush();
        }
        long primaryColorTex = colorCount > 0 ? colorTextures[0] : 0L;
        // outputWidth/outputHeight 是渲染目标纹理的完整尺寸（不是 RenderArea 子区域），
        // 供 flipY/disableScissor 等换算坐标使用；RenderArea 单独保存在 area 字段。
        int targetW = w, targetH = h;
        if (colorCount > 0 && colorAttachments.get(0) != null
            && colorAttachments.get(0).textureView() != null) {
            GpuTextureView targetView = colorAttachments.get(0).textureView();
            targetW = targetView.getWidth(0);
            targetH = targetView.getHeight(0);
        } else if (depthAttachment != null && depthAttachment.textureView() != null) {
            GpuTextureView targetView = depthAttachment.textureView();
            targetW = targetView.getWidth(0);
            targetH = targetView.getHeight(0);
        }
        return this.owner.acquireRenderPass(area, targetW, targetH, hasDepth, primaryColorTex, flipY);
    }
}
