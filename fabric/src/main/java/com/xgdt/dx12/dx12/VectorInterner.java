package com.xgdt.dx12.dx12;

import it.unimi.dsi.fastutil.HashCommon;
import java.util.concurrent.ConcurrentHashMap;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * Thread-safe interner for immutable {@link Vector3fc} instances created during
 * model loading (keyed by raw IEEE-754 float bits so {@code +0.0f} and {@code -0.0f}
 * remain distinct).
 *
 * <p>Automatically cleared on resource reload via {@link ReloadInvalidationHook} so
 * stale entries never accumulate across reloads.
 */
public final class VectorInterner {
    private static final ConcurrentHashMap<Key, Vector3fc> CACHE = new ConcurrentHashMap<>(512);

    static {
        ReloadInvalidationHook.onResourceReload(VectorInterner::clear);
    }

    private VectorInterner() {}

    /**
     * Returns a canonical {@link Vector3fc} whose raw float bits match {@code v}.
     * Copies {@code v} into a fresh {@link Vector3f} on cache miss so subsequent
     * caller mutation cannot corrupt the interned entry.
     */
    public static Vector3fc intern(Vector3fc v) {
        if (v == null) {
            return null;
        }
        float x = v.x();
        float y = v.y();
        float z = v.z();
        Key key = new Key(Float.floatToRawIntBits(x), Float.floatToRawIntBits(y), Float.floatToRawIntBits(z));
        Vector3fc existing = CACHE.get(key);
        if (existing != null) {
            return existing;
        }
        Vector3f copy = new Vector3f(x, y, z);
        Vector3fc raced = CACHE.putIfAbsent(key, copy);
        return raced != null ? raced : copy;
    }

    public static void clear() {
        CACHE.clear();
    }

    public static int size() {
        return CACHE.size();
    }

    private static final class Key {
        private final int x;
        private final int y;
        private final int z;
        private final int hash;

        private Key(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
            int h = HashCommon.mix(x);
            h = HashCommon.mix(h ^ y);
            h = HashCommon.mix(h ^ z);
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof Key other)) {
                return false;
            }
            return this.x == other.x && this.y == other.y && this.z == other.z;
        }
    }
}
