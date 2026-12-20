package com.xgdt.dx12.compat;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;

/**
 * Xaero WorldMap / Minimap 区域扫描双缓冲门控（Wave 6B）。
 *
 * <p>使用双缓冲 {@link ReferenceOpenHashSet}（{@code previous} / {@code pending}）：
 * <ul>
 *   <li>本轮标记为脏的区域写入 {@code pending}，在下一轮 {@link #beginPass()} 交换为 {@code previous} 后立即扫描；</li>
 *   <li>静止区域按 1/8 频率轮询扫描：{@code ((pass + System.identityHashCode(region)) & 7) == 0}。</li>
 * </ul>
 */
public final class XaeroRegionScanGate {
    public static final int IDLE_SCAN_MASK = 7;

    private static final XaeroRegionScanGate INSTANCE = new XaeroRegionScanGate();

    private ReferenceOpenHashSet<Object> previous = new ReferenceOpenHashSet<>();
    private ReferenceOpenHashSet<Object> pending = new ReferenceOpenHashSet<>();
    private int pass;

    public static XaeroRegionScanGate getInstance() {
        return INSTANCE;
    }

    /**
     * 推进扫描轮次并交换双缓冲。
     */
    public void beginPass() {
        ReferenceOpenHashSet<Object> swap = this.previous;
        this.previous = this.pending;
        swap.clear();
        this.pending = swap;
        this.pass++;
    }

    /**
     * 标记区域需要在下一轮扫描。
     */
    public void markDirty(Object region) {
        if (region != null) {
            pending.add(region);
        }
    }

    /**
     * 判定区域在当前轮次是否应执行扫描。
     */
    public boolean shouldScan(Object region) {
        if (region == null) {
            return false;
        }
        return previous.contains(region) || (((pass + System.identityHashCode(region)) & IDLE_SCAN_MASK) == 0);
    }

    public int getPass() {
        return pass;
    }

    public int previousSize() {
        return previous.size();
    }

    public int pendingSize() {
        return pending.size();
    }

    public void reset() {
        previous.clear();
        pending.clear();
        pass = 0;
    }
}
