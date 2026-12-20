package com.xgdt.dx12.entity;

import java.util.Map;

/**
 * Duck interface mixed onto {@code EntityType} and {@code BlockEntityType} to cache
 * the active renderer lookup without hashing into the dispatcher's {@code Map} on every call.
 *
 * <p>Entries are keyed by both the backing map identity ({@code source == dispatcher.renderers})
 * and {@link com.xgdt.dx12.dx12.PerfClock#resourceReloadGeneration} ({@code epoch}) so any
 * dispatcher map swap or resource reload invalidates stale entries automatically in O(1).
 */
public interface EntityRendererCacheHolder {

    /**
     * Immutable cached renderer lookup bound to a specific backing map instance and reload epoch.
     */
    record Entry(Map<?, ?> source, Object renderer, int epoch) {
        public boolean matches(Map<?, ?> source, int epoch) {
            return this.source == source && this.epoch == epoch;
        }
    }

    Entry getDx12RendererCache();

    void setDx12RendererCache(Entry entry);
}
