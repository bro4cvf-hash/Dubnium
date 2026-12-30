package com.xgdt.dx12.debug;

import com.google.gson.JsonObject;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import net.minecraft.client.Minecraft;

/**
 * {@code /dx12/command} handler for {@code action="shaderpack"} runtime control.
 */
final class Dx12DebugShaderPackHelper {
    private static final long SHADERPACK_TIMEOUT_MS = 30_000L;

    private Dx12DebugShaderPackHelper() {}

    static Map<String, Object> handleShaderPack(Minecraft mc, JsonObject json) {
        String rawOp = Dx12DebugHandler.getString(json, "op");
        String op = (rawOp == null || rawOp.isBlank()) ? "status" : rawOp.trim().toLowerCase(Locale.ROOT);
        return switch (op) {
            case "list" -> handleList();
            case "status" -> buildStatus("status");
            case "select" -> handleSelect(mc, json);
            case "disable" -> Dx12DebugHandler.runOnRenderThread(mc, client -> {
                ShaderPackManager.getInstance().setEnabled(false);
                return buildStatus("disable");
            });
            case "reload" -> runOnRenderThread(mc, SHADERPACK_TIMEOUT_MS, client -> {
                ShaderPackManager.getInstance().reload();
                return buildStatus("reload");
            });
            default -> Dx12DebugHandler.errorMap("unknown_op", "Unknown shaderpack op: " + rawOp);
        };
    }

    private static Map<String, Object> handleList() {
        ShaderPackManager mgr = ShaderPackManager.getInstance();
        List<Map<String, Object>> packs = new ArrayList<>();
        for (ShaderPackManager.PackEntry entry : mgr.list()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", entry.id());
            item.put("name", entry.name());
            item.put("description", entry.description());
            item.put("zip", entry.zip());
            item.put("valid", entry.valid());
            item.put("passCount", entry.passCount());
            packs.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("action", "shaderpack");
        out.put("op", "list");
        out.put("active", mgr.activeId());
        out.put("enabled", mgr.isEnabled());
        out.put("packs", packs);
        return out;
    }

    private static Map<String, Object> handleSelect(Minecraft mc, JsonObject json) {
        String id = Dx12DebugHandler.getString(json, "id");
        if (id == null || id.isBlank()) {
            return Dx12DebugHandler.errorMap("missing_id", "Provide shaderpack 'id'");
        }
        Boolean enableVal = Dx12DebugHandler.getBoolean(json, "enable");
        boolean enable = enableVal == null || enableVal;
        String packId = id.trim();
        return runOnRenderThread(mc, SHADERPACK_TIMEOUT_MS, client -> {
            ShaderPackManager mgr = ShaderPackManager.getInstance();
            mgr.select(packId);
            if (!enable) mgr.setEnabled(false);
            else if (mgr.activePack() != null && !mgr.isEnabled()) mgr.setEnabled(true);
            return buildStatus("select");
        });
    }

    private static Map<String, Object> runOnRenderThread(
        Minecraft mc, long timeoutMs, Function<Minecraft, Map<String, Object>> task) {
        if (mc.isSameThread()) {
            try { return task.apply(mc); }
            catch (Throwable t) { return Dx12DebugHandler.errorMap("render_thread_error", t.getMessage()); }
        }
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        mc.execute(() -> {
            try { future.complete(task.apply(mc)); }
            catch (Throwable t) { future.complete(Dx12DebugHandler.errorMap("render_thread_error", t.getMessage())); }
        });
        try { return future.get(timeoutMs, TimeUnit.MILLISECONDS); }
        catch (TimeoutException e) { return Dx12DebugHandler.errorMap("render_thread_timeout", "Timed out after " + timeoutMs + "ms"); }
        catch (Exception e) { return Dx12DebugHandler.errorMap("render_thread_error", e.getMessage()); }
    }

    private static Map<String, Object> buildStatus(String op) {
        ShaderPackManager mgr = ShaderPackManager.getInstance();
        ShaderPack active = mgr.activePack();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("action", "shaderpack");
        out.put("op", op);
        out.put("active", mgr.activeId());
        out.put("enabled", mgr.isEnabled());
        out.put("lastError", mgr.lastError());
        out.put("passCount", active == null ? 0 : active.manifest().passes().size());
        return out;
    }
}
