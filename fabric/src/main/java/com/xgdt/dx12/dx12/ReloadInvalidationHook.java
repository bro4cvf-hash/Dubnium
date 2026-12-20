package com.xgdt.dx12.dx12;

import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe registry for resource-pack and font reload invalidation hooks.
 */
public final class ReloadInvalidationHook {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-reload");
    private static final CopyOnWriteArrayList<Runnable> RESOURCE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<Runnable> FONT_LISTENERS = new CopyOnWriteArrayList<>();

    private ReloadInvalidationHook() {}

    public static void onResourceReload(Runnable listener) {
        if (listener != null) {
            RESOURCE_LISTENERS.add(listener);
        }
    }

    public static void onFontReload(Runnable listener) {
        if (listener != null) {
            FONT_LISTENERS.add(listener);
        }
    }

    public static void notifyResourceReload() {
        PerfClock.bumpResourceReloadGeneration();
        PerfClock.bumpFontGeneration();
        runListeners(RESOURCE_LISTENERS, "resource");
        runListeners(FONT_LISTENERS, "font");
    }

    public static void notifyFontReload() {
        PerfClock.bumpFontGeneration();
        runListeners(FONT_LISTENERS, "font");
    }

    public static void clearForTest() {
        RESOURCE_LISTENERS.clear();
        FONT_LISTENERS.clear();
    }

    private static void runListeners(CopyOnWriteArrayList<Runnable> listeners, String kind) {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (Throwable t) {
                LOGGER.warn("[reload] {} invalidation listener failed", kind, t);
            }
        }
    }
}
