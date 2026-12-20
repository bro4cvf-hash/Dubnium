package com.xgdt.dx12.compat;

/**
 * Xaero's Minimap HUD 重绘节流缓存（Wave 6B）。
 *
 * <p>移动 / 转向 / 缩放时按 60 Hz（{@link #MOVING_INTERVAL_NS}）节流，
 * 静止时按 20 Hz（{@link #IDLE_INTERVAL_NS}）节流，避免在每帧高频重绘小地图 FBO。
 */
public final class XaeroMinimapHudCache {
    /** 相机移动/旋转/缩放时的重绘间隔：60 Hz。 */
    public static final long MOVING_INTERVAL_NS = 1_000_000_000L / 60L;
    /** 相机静止时的重绘间隔：20 Hz。 */
    public static final long IDLE_INTERVAL_NS = 1_000_000_000L / 20L;

    private static final double POS_EPSILON_SQ = 1e-6;
    private static final float YAW_EPSILON = 0.05f;
    private static final double ZOOM_EPSILON = 1e-4;

    private static final XaeroMinimapHudCache INSTANCE = new XaeroMinimapHudCache();

    private boolean hasRendered;
    private long lastRenderNs;
    private double lastCamX;
    private double lastCamY;
    private double lastCamZ;
    private float lastYaw;
    private double lastZoom;

    public static XaeroMinimapHudCache getInstance() {
        return INSTANCE;
    }

    /**
     * 判断给定相机状态与时间是否需要重绘小地图 HUD。
     */
    public boolean shouldRedraw(long nowNs, double camX, double camY, double camZ, float yaw, double zoom) {
        if (!hasRendered) {
            return true;
        }
        long elapsed = nowNs - lastRenderNs;
        if (elapsed < 0L) {
            return true;
        }
        boolean moving = hasCameraChanged(camX, camY, camZ, yaw, zoom);
        long interval = moving ? MOVING_INTERVAL_NS : IDLE_INTERVAL_NS;
        return elapsed >= interval;
    }

    /**
     * 综合判定并在允许重绘时原子更新状态。
     */
    public boolean shouldRedrawAndMark(long nowNs, double camX, double camY, double camZ, float yaw, double zoom) {
        if (!shouldRedraw(nowNs, camX, camY, camZ, yaw, zoom)) {
            return false;
        }
        markRendered(nowNs, camX, camY, camZ, yaw, zoom);
        return true;
    }

    /**
     * 记录一次小地图重绘完成的相机状态与时间戳。
     */
    public void markRendered(long nowNs, double camX, double camY, double camZ, float yaw, double zoom) {
        this.hasRendered = true;
        this.lastRenderNs = nowNs;
        this.lastCamX = camX;
        this.lastCamY = camY;
        this.lastCamZ = camZ;
        this.lastYaw = yaw;
        this.lastZoom = zoom;
    }

    /**
     * 比较当前相机位置、偏航角、缩放是否相对上次重绘发生变化。
     */
    public boolean hasCameraChanged(double camX, double camY, double camZ, float yaw, double zoom) {
        if (!hasRendered) {
            return true;
        }
        double dx = camX - lastCamX;
        double dy = camY - lastCamY;
        double dz = camZ - lastCamZ;
        if (dx * dx + dy * dy + dz * dz > POS_EPSILON_SQ) {
            return true;
        }
        float dYaw = Math.abs(yaw - lastYaw);
        if (dYaw > 180.0f) {
            dYaw = 360.0f - dYaw;
        }
        if (dYaw > YAW_EPSILON) {
            return true;
        }
        return Math.abs(zoom - lastZoom) > ZOOM_EPSILON;
    }

    public void invalidate() {
        this.hasRendered = false;
        this.lastRenderNs = 0L;
    }
}
