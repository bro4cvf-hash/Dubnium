package com.xgdt.dx12.dx12;

/**
 * Fast render-thread identity check to bypass {@link ThreadLocal#get()} on hot paths.
 *
 * <p>When unbound (including unit tests and early startup), {@link #isRenderThread()}
 * returns {@code false} so callers safely fall back to their {@link ThreadLocal}.
 */
public final class RenderThreadFast {
    private static volatile Thread renderThread;

    private RenderThreadFast() {}

    public static void bindRenderThread() {
        renderThread = Thread.currentThread();
    }

    public static void bindRenderThreadIfUnset() {
        if (renderThread == null) {
            renderThread = Thread.currentThread();
        }
    }

    public static void clearForTests() {
        renderThread = null;
    }

    public static boolean isRenderThread() {
        return renderThread == Thread.currentThread();
    }
}
