package com.xgdt.dx12.text.mixinhelp;

import com.xgdt.dx12.gui.GpuUiTextManager;
import java.util.Arrays;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import org.joml.Matrix4fc;

/**
 * 2-way set-associative local-space quad cache shared across NORMAL and SEE_THROUGH name tag passes.
 * Pose, light, and seeThrough are always applied from the current Submit on every hit.
 */
public final class NameTagQuadCache {
    private static final int TAG_CACHE_SETS = 256;
    private static final int TAG_CACHE_SET_MASK = TAG_CACHE_SETS - 1;
    private static final int TAG_CACHE_SLOTS = TAG_CACHE_SETS * 2;
    private static final int TAG_CACHE_TTL = 256;

    private final ObfuscationCheckSink obfuscationCheck = new ObfuscationCheckSink();
    private Font cacheFont;
    private int cacheTick;

    private final Component[] tagText = new Component[TAG_CACHE_SLOTS];
    private final int[] tagXBits = new int[TAG_CACHE_SLOTS];
    private final int[] tagYBits = new int[TAG_CACHE_SLOTS];
    private final int[] tagColor = new int[TAG_CACHE_SLOTS];
    private final int[] tagBgColor = new int[TAG_CACHE_SLOTS];
    private final int[] tagHash = new int[TAG_CACHE_SLOTS];
    private final int[] tagRefreshTick = new int[TAG_CACHE_SLOTS];
    private final CachedTagQuads[] tagQuads = new CachedTagQuads[TAG_CACHE_SLOTS];
    private final byte[] tagLru = new byte[TAG_CACHE_SETS];

    public int nextTickForFont(Font font) {
        if (font != this.cacheFont) {
            clear();
            this.cacheFont = font;
        }
        return ++this.cacheTick;
    }

    public boolean hasObfuscation(FormattedCharSequence seq) {
        return this.obfuscationCheck.hasObfuscation(seq);
    }

    public static boolean isAffinePose(Matrix4fc pose) {
        return pose.m03() == 0.0f && pose.m13() == 0.0f && pose.m23() == 0.0f && pose.m33() == 1.0f;
    }

    public static int computeTagHash(Component text, int xBits, int yBits, int color, int bgColor) {
        int h = text.hashCode();
        h = 31 * h + xBits;
        h = 31 * h + yBits;
        h = 31 * h + color;
        return 31 * h + bgColor;
    }

    public CachedTagQuads lookup(
            int hash, Component text, int xBits, int yBits, int color, int bgColor, int tick) {
        int set = (hash ^ (hash >>> 16)) & TAG_CACHE_SET_MASK;
        int s0 = set << 1;
        Component c0 = this.tagText[s0];
        if (c0 != null
                && this.tagHash[s0] == hash
                && this.tagXBits[s0] == xBits
                && this.tagYBits[s0] == yBits
                && this.tagColor[s0] == color
                && this.tagBgColor[s0] == bgColor
                && (tick - this.tagRefreshTick[s0]) < TAG_CACHE_TTL
                && (c0 == text || c0.equals(text))) {
            this.tagLru[set] = 1;
            return this.tagQuads[s0];
        }
        int s1 = s0 + 1;
        Component c1 = this.tagText[s1];
        if (c1 != null
                && this.tagHash[s1] == hash
                && this.tagXBits[s1] == xBits
                && this.tagYBits[s1] == yBits
                && this.tagColor[s1] == color
                && this.tagBgColor[s1] == bgColor
                && (tick - this.tagRefreshTick[s1]) < TAG_CACHE_TTL
                && (c1 == text || c1.equals(text))) {
            this.tagLru[set] = 0;
            return this.tagQuads[s1];
        }
        return null;
    }

    public void store(
            int hash, Component text, int xBits, int yBits, int color, int bgColor,
            int tick, CachedTagQuads quads) {
        int set = (hash ^ (hash >>> 16)) & TAG_CACHE_SET_MASK;
        int way = this.tagLru[set] & 1;
        int slot = (set << 1) + way;
        // Snapshot Component copy so we never hold a live reference to a dead entity's mutable tag.
        this.tagText[slot] = text.copy();
        this.tagXBits[slot] = xBits;
        this.tagYBits[slot] = yBits;
        this.tagColor[slot] = color;
        this.tagBgColor[slot] = bgColor;
        this.tagHash[slot] = hash;
        this.tagRefreshTick[slot] = tick;
        this.tagQuads[slot] = quads;
        this.tagLru[set] = (byte) (way ^ 1);
    }

    public void clear() {
        Arrays.fill(this.tagText, null);
        Arrays.fill(this.tagQuads, null);
        Arrays.fill(this.tagLru, (byte) 0);
    }

    public static boolean flushCached(
            CachedTagQuads cached, Matrix4fc pose, int light, boolean seeThrough, GpuUiTextManager mgr) {
        float m00 = pose.m00(), m01 = pose.m01(), m02 = pose.m02();
        float m10 = pose.m10(), m11 = pose.m11(), m12 = pose.m12();
        float m20 = pose.m20(), m21 = pose.m21(), m22 = pose.m22();
        float m30 = pose.m30(), m31 = pose.m31(), m32 = pose.m32();
        int glyphFlags = seeThrough ? 1 : 0;
        boolean allOk = true;
        for (int i = 0, n = cached.count; i < n; i++) {
            float lx = cached.ox[i], ly = cached.oy[i], lz = cached.oz[i];
            float lrx = cached.rx[i], lry = cached.ry[i], lrz = cached.rz[i];
            float lux = cached.ux[i], luy = cached.uy[i], luz = cached.uz[i];
            int qFlags = cached.isEffect[i] ? 2 : glyphFlags;
            if (!mgr.captureGlyph(
                    cached.texHandles[i],
                    seeThrough,
                    m00 * lx + m10 * ly + m20 * lz + m30,
                    m01 * lx + m11 * ly + m21 * lz + m31,
                    m02 * lx + m12 * ly + m22 * lz + m32,
                    light,
                    m00 * lrx + m10 * lry + m20 * lrz,
                    m01 * lrx + m11 * lry + m21 * lrz,
                    m02 * lrx + m12 * lry + m22 * lrz,
                    qFlags,
                    m00 * lux + m10 * luy + m20 * luz,
                    m01 * lux + m11 * luy + m21 * luz,
                    m02 * lux + m12 * luy + m22 * luz,
                    cached.colors[i],
                    cached.u0[i], cached.v0[i], cached.u1[i], cached.v1[i])) {
                allOk = false;
            }
        }
        return allOk;
    }

    public static final class CachedTagQuads {
        public final int count;
        final long[] texHandles;
        final float[] ox, oy, oz;
        final float[] rx, ry, rz;
        final float[] ux, uy, uz;
        final float[] u0, v0, u1, v1;
        final int[] colors;
        final boolean[] isEffect;

        CachedTagQuads(
                int count,
                long[] texHandles,
                float[] ox, float[] oy, float[] oz,
                float[] rx, float[] ry, float[] rz,
                float[] ux, float[] uy, float[] uz,
                float[] u0, float[] v0, float[] u1, float[] v1,
                int[] colors,
                boolean[] isEffect) {
            this.count = count;
            this.texHandles = texHandles;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.rx = rx;
            this.ry = ry;
            this.rz = rz;
            this.ux = ux;
            this.uy = uy;
            this.uz = uz;
            this.u0 = u0;
            this.v0 = v0;
            this.u1 = u1;
            this.v1 = v1;
            this.colors = colors;
            this.isEffect = isEffect;
        }
    }

    private static final class ObfuscationCheckSink implements FormattedCharSink {
        private boolean found;

        boolean hasObfuscation(FormattedCharSequence seq) {
            this.found = false;
            seq.accept(this);
            return this.found;
        }

        @Override
        public boolean accept(int index, Style style, int codePoint) {
            if (style.isObfuscated()) {
                this.found = true;
                return false;
            }
            return true;
        }
    }
}
