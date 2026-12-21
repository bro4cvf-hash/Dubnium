package com.xgdt.dx12.debug;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xgdt.dx12.config.Dx12Config;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

/**
 * Handlers for {@link Dx12DebugServer} endpoints using MC 26.2 Mojang official mappings.
 * All Minecraft client reads/mutations are marshaled onto the render thread with a 5s timeout.
 */
final class Dx12DebugHandler {
    private static final long RENDER_THREAD_TIMEOUT_MS = 5000L;
    private static final int DEFAULT_LOG_TAIL = 100;
    private static final int MAX_LOG_TAIL = 2000;

    private Dx12DebugHandler() {}

    static Map<String, Object> handleHealth(Dx12DebugServer server) {
        return Dx12DebugDiagHandler.handleHealth(server);
    }

    static Map<String, Object> handleDiag(Map<String, String> queryParams) {
        return Dx12DebugDiagHandler.handleDiag(queryParams);
    }

    static Map<String, Object> handleRuntime(Dx12DebugServer server) {
        return Dx12DebugDiagHandler.handleRuntime(server);
    }

    static Map<String, Object> handleCommand(Dx12DebugServer server, String body) {
        return Dx12DebugCommandHandler.handleCommand(server, body);
    }

    static Map<String, Object> handleInput(String method, Map<String, String> params, String body) {
        return Dx12DebugInputHandler.handleInput(method, params, body);
    }

    static Map<String, Object> handleConfigGet() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("properties", Dx12Config.getInstance().snapshotProperties());
        return out;
    }

    static Map<String, Object> handleConfigPost(String body) {
        JsonObject json = Dx12HttpCodec.parseJsonObject(body);
        if (json == null) {
            return errorMap("invalid_json", "Expected a JSON object");
        }
        Dx12Config cfg = Dx12Config.getInstance();
        boolean save = true;
        if (json.has("save") && json.get("save").isJsonPrimitive()) {
            save = parseBoolString(json.get("save").getAsString(), true);
        }
        Map<String, String> updated = new LinkedHashMap<>();
        if (json.has("key") && json.get("key").isJsonPrimitive()) {
            String key = json.get("key").getAsString();
            String val = (json.has("value") && !json.get("value").isJsonNull())
                    ? json.get("value").getAsString()
                    : null;
            if (cfg.setRawProperty(key, val, save)) {
                updated.put(key.trim(), val);
            }
        } else if (json.has("properties") && json.get("properties").isJsonObject()) {
            JsonObject pObj = json.getAsJsonObject("properties");
            for (Map.Entry<String, JsonElement> entry : pObj.entrySet()) {
                String val = entry.getValue() == null || entry.getValue().isJsonNull()
                        ? null
                        : entry.getValue().getAsString();
                if (cfg.setRawProperty(entry.getKey(), val, false)) {
                    updated.put(entry.getKey().trim(), val);
                }
            }
            if (save && !updated.isEmpty()) {
                cfg.setRawProperty(updated.keySet().iterator().next(),
                        updated.values().iterator().next(), true);
            }
        } else {
            String lastKey = null;
            String lastVal = null;
            for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
                if ("save".equals(entry.getKey())) {
                    continue;
                }
                String val = entry.getValue() == null || entry.getValue().isJsonNull()
                        ? null
                        : entry.getValue().getAsString();
                if (cfg.setRawProperty(entry.getKey(), val, false)) {
                    updated.put(entry.getKey().trim(), val);
                    lastKey = entry.getKey().trim();
                    lastVal = val;
                }
            }
            if (save && lastKey != null) {
                cfg.setRawProperty(lastKey, lastVal, true);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("updated", updated);
        out.put("saved", save);
        out.put("properties", cfg.snapshotProperties());
        return out;
    }

    static Map<String, Object> handleLog(Dx12DebugServer server, Map<String, String> queryParams) {
        int tail = DEFAULT_LOG_TAIL;
        String tailRaw = queryParams != null ? queryParams.get("tail") : null;
        if (tailRaw != null && !tailRaw.isBlank()) {
            try {
                tail = Math.max(1, Math.min(MAX_LOG_TAIL, Integer.parseInt(tailRaw.trim())));
            } catch (NumberFormatException ignored) {
                tail = DEFAULT_LOG_TAIL;
            }
        }
        String fileMode = queryParams != null ? queryParams.get("file") : null;
        Path logPath;
        if ("native".equalsIgnoreCase(fileMode)) {
            String envLog = System.getenv("DX12_NATIVE_LOG_FILE");
            if (envLog != null && !envLog.isBlank()) {
                logPath = Path.of(envLog.trim()).toAbsolutePath().normalize();
            } else {
                logPath = server.getGameDir().resolve("dx12mod").resolve("dx12-native.log");
            }
        } else {
            logPath = server.getGameDir().resolve("logs").resolve("latest.log");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("path", logPath.toString());
        if (!Files.isRegularFile(logPath)) {
            out.put("exists", false);
            out.put("lines", List.of());
            return out;
        }
        out.put("exists", true);
        try {
            List<String> all = Files.readAllLines(logPath, StandardCharsets.UTF_8);
            int from = Math.max(0, all.size() - tail);
            out.put("totalLines", all.size());
            out.put("lines", new ArrayList<>(all.subList(from, all.size())));
        } catch (IOException e) {
            return errorMap("log_read_failed", e.getMessage());
        }
        return out;
    }

    static Map<String, Object> readPlayerSummary(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null) {
            return null;
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("pos", List.of(player.getX(), player.getY(), player.getZ()));
        p.put("yaw", player.getYRot());
        p.put("pitch", player.getXRot());
        p.put("selectedSlot", player.getInventory().getSelectedSlot());
        p.put("usingItem", player.isUsingItem());
        String gamemode = null;
        try {
            if (mc.gameMode != null) {
                gamemode = mc.gameMode.getPlayerMode().getName();
            }
        } catch (Throwable ignored) {
            gamemode = null;
        }
        p.put("gamemode", gamemode);
        return p;
    }

    static Minecraft getMinecraftSafe() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Map<String, Object> runOnRenderThread(Minecraft mc, Function<Minecraft, Map<String, Object>> task) {
        if (mc.isSameThread()) {
            try {
                return task.apply(mc);
            } catch (Throwable t) {
                return errorMap("render_thread_error", t.getMessage());
            }
        }
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        mc.execute(() -> {
            try {
                future.complete(task.apply(mc));
            } catch (Throwable t) {
                future.complete(errorMap("render_thread_error", t.getMessage()));
            }
        });
        try {
            return future.get(RENDER_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return errorMap("render_thread_timeout", "Timed out waiting for render thread after "
                    + RENDER_THREAD_TIMEOUT_MS + "ms");
        } catch (Exception e) {
            return errorMap("render_thread_error", e.getMessage());
        }
    }

    static Map<String, Object> errorMap(String error, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", error);
        if (message != null && !message.isBlank()) {
            m.put("message", message);
        }
        return m;
    }

    static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return null;
    }

    static String getString(JsonObject json, String key) {
        if (json == null || !json.has(key) || json.get(key).isJsonNull()) {
            return null;
        }
        JsonElement el = json.get(key);
        return el.isJsonPrimitive() ? el.getAsString() : null;
    }

    static Double getNumber(JsonObject json, String key) {
        return getNumber(json, Collections.emptyMap(), key);
    }

    static Double getNumber(JsonObject json, Map<String, String> params, String key) {
        if (json != null && json.has(key) && !json.get(key).isJsonNull()) {
            JsonElement el = json.get(key);
            if (el.isJsonPrimitive()) {
                try {
                    return el.getAsDouble();
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        String raw = params != null ? params.get(key) : null;
        if (raw != null && !raw.isBlank()) {
            try {
                return Double.parseDouble(raw.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    static Boolean getBoolean(JsonObject json, String key) {
        return getBoolean(json, Collections.emptyMap(), key);
    }

    static Boolean getBoolean(JsonObject json, Map<String, String> params, String key) {
        if (json != null && json.has(key) && !json.get(key).isJsonNull()) {
            JsonElement el = json.get(key);
            if (el.isJsonPrimitive()) {
                if (el.getAsJsonPrimitive().isBoolean()) {
                    return el.getAsBoolean();
                }
                return parseBoolObj(el.getAsString());
            }
        }
        String raw = params != null ? params.get(key) : null;
        return parseBoolObj(raw);
    }

    static Boolean parseBoolObj(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s)) return Boolean.TRUE;
        if ("false".equals(s) || "0".equals(s)) return Boolean.FALSE;
        return null;
    }

    static boolean parseBoolString(String raw, boolean def) {
        Boolean b = parseBoolObj(raw);
        return b != null ? b : def;
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
