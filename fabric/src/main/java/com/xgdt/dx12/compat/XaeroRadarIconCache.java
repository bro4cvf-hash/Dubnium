package com.xgdt.dx12.compat;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/**
 * Xaero 雷达图标缓存（Wave 6B）。
 *
 * <p>按 {@code entityId} 索引复用雷达图标对象，每 {@link #REFRESH_NANOS}（1 秒）整表清空刷新一次，
 * 避免每帧重复解析实体图标并防止过期实体长期滞留。
 */
public final class XaeroRadarIconCache {
    /** 缓存 TTL：1 秒。 */
    public static final long REFRESH_NANOS = 1_000_000_000L;

    private static final XaeroRadarIconCache INSTANCE = new XaeroRadarIconCache();

    private final Int2ObjectOpenHashMap<Object> icons = new Int2ObjectOpenHashMap<>();
    private boolean initialized;
    private long lastRefreshNs;

    public static XaeroRadarIconCache getInstance() {
        return INSTANCE;
    }

    /**
     * 若距离上次清空已达到 {@link #REFRESH_NANOS}，则清空缓存并重置计时。
     */
    public boolean maybeRefresh(long nowNs) {
        if (!initialized) {
            initialized = true;
            lastRefreshNs = nowNs;
            return false;
        }
        long elapsed = nowNs - lastRefreshNs;
        if (elapsed >= REFRESH_NANOS || elapsed < 0L) {
            icons.clear();
            lastRefreshNs = nowNs;
            return true;
        }
        return false;
    }

    public Object get(int entityId, long nowNs) {
        maybeRefresh(nowNs);
        return icons.get(entityId);
    }

    public void put(int entityId, Object icon, long nowNs) {
        maybeRefresh(nowNs);
        icons.put(entityId, icon);
    }

    public int size() {
        return icons.size();
    }

    public void clear(long nowNs) {
        icons.clear();
        initialized = true;
        lastRefreshNs = nowNs;
    }
}
