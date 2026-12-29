package com.xgdt.dx12.debug;

import com.xgdt.dx12.dx12.Dx12AsyncContext;
import com.xgdt.dx12.dx12.Dx12FpsOverlay;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.entity.ClientTickSlicer;
import com.xgdt.dx12.entity.GpuEntityManager;
import com.xgdt.dx12.entity.StaticBlockEntityCache;
import com.xgdt.dx12.network.PacketBudget;
import com.xgdt.dx12.particle.ParticleTickSlicer;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import com.xgdt.dx12.terrain.DirectTerrainMesher;
import com.xgdt.dx12.terrain.GpuTerrainManager;
import com.xgdt.dx12.world.AnimateTickSlicer;
import com.xgdt.dx12.world.BlockEntityTickSlicer;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;

/**
 * Health, diagnostic snapshot, and runtime info handlers for {@link Dx12DebugServer}.
 */
final class Dx12DebugDiagHandler {
    private Dx12DebugDiagHandler() {}

    static Map<String, Object> handleHealth(Dx12DebugServer server) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("pid", ProcessHandle.current().pid());
        out.put("uptimeMs", System.currentTimeMillis() - server.getStartedAtMs());
        out.put("profEnabled", Dx12RenderProf.ENABLED);
        out.put("port", server.getPort());
        out.put("gameDir", server.getGameDir().toString());
        out.put("smoothFrameMs", Dx12DebugHandler.round2(Dx12RenderProf.frameMs()));

        Minecraft mc = Dx12DebugHandler.getMinecraftSafe();
        if (mc == null) {
            out.put("inWorld", false);
            out.put("levelName", null);
            out.put("screen", null);
            out.put("fps", 0);
            out.put("player", null);
            return out;
        }
        Map<String, Object> mcState = Dx12DebugHandler.runOnRenderThread(mc, client -> {
            Map<String, Object> s = new LinkedHashMap<>();
            boolean inWorld = client.level != null && client.player != null;
            s.put("inWorld", inWorld);
            String levelName = null;
            try {
                if (client.getSingleplayerServer() != null) {
                    levelName = client.getSingleplayerServer().getWorldData().getLevelName();
                }
            } catch (Throwable ignored) {
                levelName = null;
            }
            s.put("levelName", levelName);
            Object screen = client.gui != null ? client.gui.screen() : null;
            s.put("screen", screen != null ? screen.getClass().getSimpleName() : null);
            s.put("fps", client.getFps());
            s.put("player", Dx12DebugHandler.readPlayerSummary(client));
            return s;
        });
        out.putAll(mcState);
        return out;
    }

    static Map<String, Object> handleDiag(Map<String, String> queryParams) {
        boolean clear = Dx12DebugHandler.parseBoolString(queryParams != null ? queryParams.get("clear") : null, false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("fps", Dx12FpsOverlay.snapshotMap());
        Map<String, Object> prof = Dx12RenderProf.snapshotMap(clear);
        out.put("prof", prof);

        long gcCount = 0L;
        long gcTimeMs = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            if (c > 0L) gcCount += c;
            if (t > 0L) gcTimeMs += t;
        }
        Runtime rt = Runtime.getRuntime();
        Map<String, Object> gcMap = new LinkedHashMap<>();
        gcMap.put("count", gcCount);
        gcMap.put("timeMs", gcTimeMs);
        gcMap.put("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) >> 20);
        gcMap.put("heapTotalMb", rt.totalMemory() >> 20);
        gcMap.put("heapMaxMb", rt.maxMemory() >> 20);
        out.put("gc", gcMap);

        GpuTerrainManager terrain = GpuTerrainManager.getInstance();
        Map<String, Object> terrainMap = new LinkedHashMap<>();
        terrainMap.put("active", terrain.isActive());
        terrainMap.put("sceneUploadActive", terrain.isSceneUploadActive());
        terrainMap.put("sceneUploadDisabled", terrain.isSceneUploadDisabled());
        terrainMap.put("activeSections", terrain.getActiveSectionCount());
        terrainMap.put("arenaUsedVertices", terrain.getArenaUsedVertices());
        terrainMap.put("arenaCapacityVertices", terrain.getArenaCapacityVertices());
        terrainMap.put("use20ByteVerts", terrain.isUse20ByteVerts());
        terrainMap.put("lastError", terrain.getLastError());

        GpuEntityManager entity = GpuEntityManager.getInstance();
        Map<String, Object> entityMap = new LinkedHashMap<>();
        entityMap.put("initialized", entity.isInitialized());
        entityMap.put("nativeSortAvailable", GpuEntityManager.isNativeSortAvailable());
        entityMap.put("lastSolidDrawn", entity.getLastSolidDrawn());
        entityMap.put("lastCutoutDrawn", entity.getLastCutoutDrawn());
        entityMap.put("lastCutoutCullDrawn", entity.getLastCutoutCullDrawn());
        if (entity.isInitialized()) {
            entityMap.put("nativeStaticSections", com.xgdt.dx12.dx12.Dx12GpuEntitiesNative.getStaticSectionCount());
            entityMap.put("nativeStaticInstances", com.xgdt.dx12.dx12.Dx12GpuEntitiesNative.getStaticInstanceCount());
            entityMap.put("nativeLastError", com.xgdt.dx12.dx12.Dx12GpuEntitiesNative.getLastError());
        }
        entityMap.put("staticBeCache", StaticBlockEntityCache.getInstance().snapshotStats());
        entityMap.put("gpuBe", entity.snapshotBeDiag());

        long dmOk = DirectTerrainMesher.getDirectOkCount();
        long dmFb = DirectTerrainMesher.getDirectFallbackCount();
        long dmErr = DirectTerrainMesher.getDirectErrorCount();
        Map<String, Object> dmMap = new LinkedHashMap<>();
        dmMap.put("enabled", DirectTerrainMesher.isEnabled());
        dmMap.put("ok", dmOk);
        dmMap.put("fallback", dmFb);
        dmMap.put("error", dmErr);

        Map<String, Object> asyncMap = Dx12AsyncContext.snapshotMap();

        Map<String, Object> engines = new LinkedHashMap<>();
        engines.put("terrain", terrainMap);
        engines.put("entity", entityMap);
        engines.put("directMesher", dmMap);
        engines.put("async", asyncMap);
        out.put("engines", engines);

        Map<String, Object> fallbacks = new LinkedHashMap<>();
        fallbacks.put("terrainSceneUploadDisabled", terrain.isSceneUploadDisabled());
        fallbacks.put("entityJavaSortFallback", !GpuEntityManager.isNativeSortAvailable());
        fallbacks.put("directMesherFallbackCount", dmFb);
        fallbacks.put("directMesherErrorCount", dmErr);
        fallbacks.put("asyncFallbackCount", asyncMap.get("fallbackCount"));
        Map<String, Object> waveFallbacks = new LinkedHashMap<>();
        Object wavesObj = prof.get("waves");
        if (wavesObj instanceof Map<?, ?> waves) {
            for (Map.Entry<?, ?> e : waves.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> wm) {
                    Object fbObj = wm.get("fallback");
                    if (fbObj instanceof Number n && n.longValue() > 0L) {
                        waveFallbacks.put(String.valueOf(e.getKey()), n.longValue());
                    }
                }
            }
        }
        fallbacks.put("waveFallbacks", waveFallbacks);
        out.put("fallbacks", fallbacks);
        return out;
    }

    static Map<String, Object> handleRuntime(Dx12DebugServer server) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);

        ShaderPackManager spm = ShaderPackManager.getInstance();
        out.put("shaderpackEnabled", spm.isEnabled());
        out.put("shaderpackId", spm.activeId());

        Map<String, Object> slicers = new LinkedHashMap<>();
        slicers.put("clientTick", ClientTickSlicer.ENABLED);
        slicers.put("particleTick", ParticleTickSlicer.ENABLED);
        slicers.put("animateTick", AnimateTickSlicer.ENABLED);
        slicers.put("blockEntityTick", BlockEntityTickSlicer.ENABLED);
        slicers.put("packetBudget", PacketBudget.ENABLED);
        out.put("slicers", slicers);

        Path dllPath = server.getGameDir().resolve("dx12mod").resolve("dx12_mc.dll");
        Map<String, Object> dll = new LinkedHashMap<>();
        dll.put("path", dllPath.toString());
        boolean exists = Files.isRegularFile(dllPath);
        dll.put("exists", exists);
        long bytes = 0L;
        if (exists) {
            try {
                bytes = Files.size(dllPath);
            } catch (IOException ignored) {
                bytes = -1L;
            }
        }
        dll.put("bytes", bytes);
        out.put("nativeDll", dll);

        Minecraft mc = Dx12DebugHandler.getMinecraftSafe();
        if (mc == null) {
            out.put("options", null);
            out.put("worldLoaded", false);
            out.put("screen", null);
            return out;
        }
        Map<String, Object> mcInfo = Dx12DebugHandler.runOnRenderThread(mc, client -> {
            Map<String, Object> s = new LinkedHashMap<>();
            if (client.options != null) {
                Map<String, Object> opts = new LinkedHashMap<>();
                opts.put("renderDistance", client.options.renderDistance().get());
                opts.put("framerateLimit", client.options.framerateLimit().get());
                opts.put("enableVsync", client.options.enableVsync().get());
                opts.put("fov", client.options.fov().get());
                opts.put("guiScale", client.options.guiScale().get());
                opts.put("pauseOnLostFocus", client.options.pauseOnLostFocus);
                s.put("options", opts);
            } else {
                s.put("options", null);
            }
            s.put("worldLoaded", client.level != null && client.player != null);
            Object screen = client.gui != null ? client.gui.screen() : null;
            s.put("screen", screen != null ? screen.getClass().getSimpleName() : null);
            return s;
        });
        out.putAll(mcInfo);
        return out;
    }
}
