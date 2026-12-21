package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.PerfClock;
import java.util.IdentityHashMap;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Memoizes static entity name-tag and score-text {@link Component} instances per entity and caches
 * their rendered pixel widths by identity.
 *
 * <p>Ported from Polydium ({@code NameTagReuse}) for MC 26.2. Complements
 * {@code StringWidthCacheMixin} (which intentionally skips {@code Font.width(FormattedText)}) and
 * boosts {@code NameTagFeatureRendererGpuMixin}'s {@code c0 == text} identity fast-path in crowded
 * multiplayer hubs.
 */
public final class NameTagReuse {
    public static final int NO_WIDTH = Integer.MIN_VALUE;
    static final int LIMIT = 4096;
    static final long UNUSED_FRAMES = 200L;

    private static final WidthCache WIDTH_CACHE = new WidthCache(LIMIT, UNUSED_FRAMES);

    private NameTagReuse() {
    }

    /** Duck-typed memo interface implemented on {@code net.minecraft.world.entity.Entity}. */
    public interface Memo {
        Component dx12$reuseNameTag(Component nameTag);

        Component dx12$reuseScoreText(Component scoreText);
    }

    public static boolean matches(Component remembered, Component fresh) {
        return remembered != null && remembered.equals(fresh);
    }

    public static Component remembered(Component fresh) {
        return fresh != null && isStatic(fresh) ? snapshot(fresh) : null;
    }

    private static MutableComponent snapshot(Component component) {
        ComponentContents contents = component.getContents();
        if (contents instanceof TranslatableContents translatable) {
            Object[] args = translatable.getArgs().clone();
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Component nested) {
                    args[i] = snapshot(nested);
                }
            }
            contents = new TranslatableContents(
                    translatable.getKey(), translatable.getFallback(), args);
        }
        MutableComponent copy = MutableComponent.create(contents).setStyle(component.getStyle());
        for (Component sibling : component.getSiblings()) {
            copy.append(snapshot(sibling));
        }
        return copy;
    }

    public static boolean isStatic(Component component) {
        ComponentContents contents = component.getContents();
        if (contents instanceof TranslatableContents translatable) {
            for (Object argument : translatable.getArgs()) {
                if (argument instanceof Component nested && !isStatic(nested)) {
                    return false;
                }
            }
        } else if (!(contents instanceof PlainTextContents)) {
            return false;
        }
        for (Component sibling : component.getSiblings()) {
            if (!isStatic(sibling)) {
                return false;
            }
        }
        return true;
    }

    public static int width(Font font, MutableComponent component) {
        return WIDTH_CACHE.get(font, component, PerfClock.frame, PerfClock.fontGeneration);
    }

    public static void putWidth(Font font, MutableComponent component, int width) {
        WIDTH_CACHE.put(font, component, width, PerfClock.frame, PerfClock.fontGeneration);
    }

    /**
     * Pure-Java identity width cache so unit tests can verify generation invalidation, idle-frame
     * eviction, size-cap clearing, and font-instance isolation without bootstrapping Minecraft.
     */
    static final class WidthCache {
        private final IdentityHashMap<Object, Entry> map = new IdentityHashMap<>();
        private final int limit;
        private final long unusedFrames;
        private int generation;
        private long lastEviction;

        WidthCache(int limit, long unusedFrames) {
            this.limit = limit;
            this.unusedFrames = unusedFrames;
        }

        int get(Object font, Object key, long frame, int currentGeneration) {
            if (currentGeneration != this.generation) {
                this.map.clear();
                this.generation = currentGeneration;
                this.lastEviction = frame;
            } else if (frame - this.lastEviction >= this.unusedFrames) {
                this.lastEviction = frame;
                final long cutoff = this.unusedFrames;
                this.map.values().removeIf(entry -> frame - entry.frame > cutoff);
            }
            Entry cached = this.map.get(key);
            if (cached == null || cached.font != font) {
                return NO_WIDTH;
            }
            cached.frame = frame;
            return cached.width;
        }

        void put(Object font, Object key, int width, long frame, int currentGeneration) {
            if (currentGeneration != this.generation) {
                this.map.clear();
                this.generation = currentGeneration;
                this.lastEviction = frame;
            }
            if (this.map.size() >= this.limit) {
                this.map.clear();
            }
            this.map.put(key, new Entry(font, width, frame));
        }

        int size() {
            return this.map.size();
        }

        private static final class Entry {
            private final Object font;
            private final int width;
            private long frame;

            private Entry(Object font, int width, long frame) {
                this.font = font;
                this.width = width;
                this.frame = frame;
            }
        }
    }
}
