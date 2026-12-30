package com.xgdt.dx12.debug;

import com.google.gson.JsonObject;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;

/**
 * Command execution handlers ({@code /dx12/command}) for {@link Dx12DebugServer}.
 */
final class Dx12DebugCommandHandler {
    private Dx12DebugCommandHandler() {}

    static Map<String, Object> handleCommand(Dx12DebugServer server, String body) {
        JsonObject json = Dx12HttpCodec.parseJsonObject(body);
        if (json == null) {
            return Dx12DebugHandler.errorMap("invalid_json", "Expected a JSON object");
        }
        String action = Dx12DebugHandler.getString(json, "action");
        if (action == null || action.isBlank()) {
            action = Dx12DebugHandler.getString(json, "command");
        }
        if (action == null || action.isBlank()) {
            return Dx12DebugHandler.errorMap("missing_action", "Provide 'action' in JSON body");
        }
        String norm = action.trim().toLowerCase(Locale.ROOT);
        if ("listworlds".equals(norm) || "list_worlds".equals(norm)) {
            return listWorlds(server.getGameDir());
        }
        if ("setprof".equals(norm) || "set_prof".equals(norm)) {
            Boolean en = Dx12DebugHandler.getBoolean(json, "enabled");
            if (en == null) {
                return Dx12DebugHandler.errorMap("missing_enabled", "Provide boolean 'enabled'");
            }
            Dx12RenderProf.ENABLED = en;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("action", "setProf");
            out.put("profEnabled", Dx12RenderProf.ENABLED);
            return out;
        }
        if ("gc".equals(norm)) {
            long before = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20;
            System.gc();
            long after = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("action", "gc");
            out.put("heapBeforeMb", before);
            out.put("heapAfterMb", after);
            return out;
        }

        Minecraft mc = Dx12DebugHandler.getMinecraftSafe();
        if (mc == null) {
            return Dx12DebugHandler.errorMap("client_unavailable", "Minecraft instance is not ready");
        }
        if ("quit".equals(norm) || "exit".equals(norm) || "stop".equals(norm)) {
            CompletableFuture.delayedExecutor(100L, TimeUnit.MILLISECONDS)
                    .execute(() -> mc.execute(mc::stop));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("action", "quit");
            return out;
        }

        return switch (norm) {
            case "screenshot", "shot" -> handleScreenshot(mc, Dx12DebugHandler.getString(json, "name"));
            case "joinworld", "join_world" -> {
                String name = Dx12DebugHandler.getString(json, "name");
                if (name == null || name.isBlank()) {
                    name = "New World";
                }
                final String worldName = name.trim();
                yield Dx12DebugHandler.runOnRenderThread(mc, client -> {
                    try {
                        client.createWorldOpenFlows().openWorld(worldName,
                                () -> client.gui.setScreen(new TitleScreen()));
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("ok", true);
                        out.put("action", "joinWorld");
                        out.put("name", worldName);
                        return out;
                    } catch (Throwable t) {
                        return Dx12DebugHandler.errorMap("join_world_failed", t.getMessage());
                    }
                });
            }
            case "disconnect" -> Dx12DebugHandler.runOnRenderThread(mc, client -> {
                try {
                    client.disconnectWithProgressScreen();
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("ok", true);
                    out.put("action", "disconnect");
                    return out;
                } catch (Throwable t) {
                    return Dx12DebugHandler.errorMap("disconnect_failed", t.getMessage());
                }
            });
            case "connectlocal", "connect_local" -> {
                Double portVal = Dx12DebugHandler.getNumber(json, "port");
                int port = portVal != null ? portVal.intValue() : 25565;
                String addrStr = "127.0.0.1:" + port;
                yield Dx12DebugHandler.runOnRenderThread(mc, client -> {
                    try {
                        ServerAddress addr = ServerAddress.parseString(addrStr);
                        ServerData data = new ServerData("Local Test", addrStr, ServerData.Type.OTHER);
                        ConnectScreen.startConnecting(new TitleScreen(), client, addr, data, false, null);
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("ok", true);
                        out.put("action", "connectLocal");
                        out.put("address", addrStr);
                        return out;
                    } catch (Throwable t) {
                        return Dx12DebugHandler.errorMap("connect_local_failed", t.getMessage());
                    }
                });
            }
            case "mccommand", "mc_command", "chat" -> {
                String msg = Dx12DebugHandler.getString(json, "text");
                if (msg == null) msg = Dx12DebugHandler.getString(json, "message");
                if (msg == null) msg = Dx12DebugHandler.getString(json, "cmd");
                if (msg == null || msg.isBlank()) {
                    yield Dx12DebugHandler.errorMap("missing_text", "Provide 'text', 'message', or 'cmd'");
                }
                final String payload = msg.trim();
                final boolean isChat = "chat".equals(norm) && !payload.startsWith("/");
                yield Dx12DebugHandler.runOnRenderThread(mc, client -> {
                    if (client.player == null || client.player.connection == null) {
                        return Dx12DebugHandler.errorMap("client_unavailable", "Player connection is not active");
                    }
                    if (isChat) {
                        client.player.connection.sendChat(payload);
                    } else {
                        String cmd = payload.startsWith("/") ? payload.substring(1) : payload;
                        client.player.connection.sendCommand(cmd);
                    }
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("ok", true);
                    out.put("action", isChat ? "chat" : "mcCommand");
                    out.put("sent", payload);
                    return out;
                });
            }
            case "reloadchunks", "reload_chunks" -> Dx12DebugHandler.runOnRenderThread(mc, client -> {
                if (client.levelExtractor != null) {
                    client.levelExtractor.allChanged();
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("action", "reloadChunks");
                return out;
            });
            case "setoption", "set_option" -> handleSetOption(mc, json);
            case "shaderpack", "shader_pack" -> Dx12DebugShaderPackHelper.handleShaderPack(mc, json);
            default -> Dx12DebugHandler.errorMap("unknown_action", "Unknown /dx12/command action: " + action);
        };
    }

    private static Map<String, Object> handleScreenshot(Minecraft mc, String rawName) {
        String name = (rawName != null && !rawName.isBlank()) ? rawName.trim() : null;
        return Dx12DebugHandler.runOnRenderThread(mc, client -> {
            if (client.gameRenderer == null || client.gameRenderer.mainRenderTarget() == null) {
                return Dx12DebugHandler.errorMap("render_target_unavailable", "Main render target is not ready");
            }
            Path screenshotsDir = client.gameDirectory.toPath().resolve("screenshots");
            String expected = name != null
                    ? screenshotsDir.resolve(name).toString()
                    : screenshotsDir.toString();
            String[] msgHolder = new String[1];
            Screenshot.grab(
                    client.gameDirectory,
                    name,
                    client.gameRenderer.mainRenderTarget(),
                    1,
                    component -> msgHolder[0] = component != null ? component.getString() : null
            );
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("action", "screenshot");
            out.put("name", name);
            out.put("path", expected);
            if (msgHolder[0] != null) {
                out.put("message", msgHolder[0]);
            }
            return out;
        });
    }

    private static Map<String, Object> handleSetOption(Minecraft mc, JsonObject json) {
        return Dx12DebugHandler.runOnRenderThread(mc, client -> {
            if (client.options == null) {
                return Dx12DebugHandler.errorMap("options_unavailable", "Minecraft options are not ready");
            }
            Map<String, Object> changed = new LinkedHashMap<>();
            Double rd = Dx12DebugHandler.getNumber(json, "renderDistance");
            if (rd != null) {
                int v = rd.intValue();
                client.options.renderDistance().set(v);
                changed.put("renderDistance", client.options.renderDistance().get());
            }
            Double fl = Dx12DebugHandler.getNumber(json, "framerateLimit");
            if (fl != null) {
                int v = fl.intValue();
                client.options.framerateLimit().set(v);
                changed.put("framerateLimit", client.options.framerateLimit().get());
            }
            Boolean vs = Dx12DebugHandler.getBoolean(json, "enableVsync");
            if (vs != null) {
                client.options.enableVsync().set(vs);
                changed.put("enableVsync", client.options.enableVsync().get());
            }
            Double fov = Dx12DebugHandler.getNumber(json, "fov");
            if (fov != null) {
                int v = fov.intValue();
                client.options.fov().set(v);
                changed.put("fov", client.options.fov().get());
            }
            Double gs = Dx12DebugHandler.getNumber(json, "guiScale");
            if (gs != null) {
                int v = gs.intValue();
                client.options.guiScale().set(v);
                changed.put("guiScale", client.options.guiScale().get());
            }
            Boolean polf = Dx12DebugHandler.getBoolean(json, "pauseOnLostFocus");
            if (polf != null) {
                client.options.pauseOnLostFocus = polf;
                changed.put("pauseOnLostFocus", client.options.pauseOnLostFocus);
            }
            if (changed.isEmpty()) {
                return Dx12DebugHandler.errorMap("no_options", "No supported options provided");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("action", "setOption");
            out.put("changed", changed);
            return out;
        });
    }

    private static Map<String, Object> listWorlds(Path gameDir) {
        Path savesDir = gameDir.resolve("saves");
        List<String> worlds = new ArrayList<>();
        if (Files.isDirectory(savesDir)) {
            try (Stream<Path> stream = Files.list(savesDir)) {
                stream.filter(Files::isDirectory)
                        .map(p -> p.getFileName().toString())
                        .sorted()
                        .forEach(worlds::add);
            } catch (IOException e) {
                return Dx12DebugHandler.errorMap("list_worlds_failed", e.getMessage());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("action", "listWorlds");
        out.put("savesDir", savesDir.toString());
        out.put("worlds", worlds);
        return out;
    }
}
