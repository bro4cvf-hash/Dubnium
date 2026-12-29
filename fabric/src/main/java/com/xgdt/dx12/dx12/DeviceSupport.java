package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.HintsAndWorkarounds;
import java.util.Map;
import java.util.Set;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Device info, close watchdog, and dual-write shutdown logging helpers for {@link Dx12Device}.
 */
@Environment(EnvType.CLIENT)
final class DeviceSupport {
    private DeviceSupport() {
    }

    /**
     * P12b 诊断：看门狗线程——若 close() 5 秒未完成，dump 全部线程栈到
     * %TEMP%\dx12-java.log（System.err 在 Worker shutdown 后不再写入
     * debug.log，卡死时只有独立文件能看到渲染线程卡在哪一行）。
     */
    static Thread startCloseWatchdog() {
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                return;
            }
            StringBuilder sb = new StringBuilder("[dx12-java] WATCHDOG: device.close() hung >5s\n");
            for (Map.Entry<Thread, StackTraceElement[]> en : Thread.getAllStackTraces().entrySet()) {
                Thread t = en.getKey();
                sb.append("Thread ").append(t.getName()).append(" [").append(t.getState()).append("]\n");
                for (StackTraceElement el : en.getValue()) {
                    sb.append("    at ").append(el).append('\n');
                }
            }
            appendJavaLog(sb.toString());
        }, "dx12-close-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        return watchdog;
    }

    /** P12b：关闭流程日志双写（System.err -> debug.log + 文件 %TEMP%\dx12-java.log）。 */
    static void appendJavaLog(String msg) {
        System.err.println("[dx12-java] " + msg);
        System.err.flush();
        try {
            String path = System.getProperty("java.io.tmpdir");
            if (path == null) path = ".";
            java.io.FileWriter fw = new java.io.FileWriter(path + "\\dx12-java.log", true);
            fw.write("[dx12-java] " + msg + "\n");
            fw.close();
        } catch (Exception ignored) {
        }
    }

    static String parseAdapterName(String probe) {
        if (probe == null || probe.isBlank()) {
            return "D3D12 adapter";
        }
        int sep = probe.indexOf(" (");
        return sep < 0 ? probe : probe.substring(0, sep);
    }

    static DeviceInfo buildDeviceInfo(String adapterName, long timestampFrequency) {
        float timestampPeriod = timestampFrequency > 0 ? 1.0f / (float) timestampFrequency : 1.0f;
        return new DeviceInfo(
            adapterName,  // name
            "D3D12",      // vendorName
            "D3D12 driver",  // driverInfo
            true,         // isZZeroToOne: D3D12 NDC depth is 0..1
            "DX12",       // backendName
            timestampPeriod,
            new DeviceLimits(16, 256, 16384, Long.MAX_VALUE, 4096, 8, 65536),
            new DeviceFeatures(true, true, true, true, true, true, true, true),
            Set.of(),
            new HintsAndWorkarounds(false, false, false, false),
            DeviceType.DISCRETE  // heuristic; refine via DXGI adapter info
        );
    }
}
