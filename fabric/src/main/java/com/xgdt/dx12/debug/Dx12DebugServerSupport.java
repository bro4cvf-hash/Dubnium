package com.xgdt.dx12.debug;

import com.xgdt.dx12.debug.Dx12HttpCodec.HttpRequest;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

/**
 * Config resolution, HTTP route dispatch, endpoint persistence, and socket helpers for {@link Dx12DebugServer}.
 */
final class Dx12DebugServerSupport {
    private Dx12DebugServerSupport() {}

    static boolean isEnabled() {
        Boolean explicit = parseExplicitFlag(System.getProperty("dx12.debug"));
        if (explicit == null) {
            explicit = parseExplicitFlag(System.getenv("DX12_DEBUG"));
        }
        if (explicit != null) {
            return explicit;
        }
        try {
            return FabricLoader.getInstance().isDevelopmentEnvironment();
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    private static Boolean parseExplicitFlag(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("1".equals(s) || "true".equals(s)) {
            return Boolean.TRUE;
        }
        if ("0".equals(s) || "false".equals(s)) {
            return Boolean.FALSE;
        }
        return null;
    }

    static int resolvePort(int defaultPort) {
        String raw = System.getProperty("dx12.debug.port");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("DX12_DEBUG_PORT");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                int p = Integer.parseInt(raw.trim());
                if (p >= 0 && p <= 65535) {
                    return p;
                }
            } catch (NumberFormatException ignored) {
                // fall back to default
            }
        }
        return defaultPort;
    }

    static Path resolveGameDir() {
        try {
            Path p = FabricLoader.getInstance().getGameDir();
            if (p != null) {
                return p.toAbsolutePath().normalize();
            }
        } catch (Exception | LinkageError ignored) {
            // fall back to user.dir
        }
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    static RouteResponse dispatchRequest(Dx12DebugServer server, HttpRequest req, Logger logger) {
        try {
            String path = req.path();
            String method = req.method();
            return switch (path) {
                case "/health" -> !"GET".equals(method)
                        ? methodNotAllowed("GET")
                        : ok(Dx12HttpCodec.toJson(Dx12DebugHandler.handleHealth(server)));
                case "/dx12/diag" -> !"GET".equals(method)
                        ? methodNotAllowed("GET")
                        : ok(Dx12HttpCodec.toJson(Dx12DebugHandler.handleDiag(req.queryParams())));
                case "/dx12/runtime" -> !"GET".equals(method)
                        ? methodNotAllowed("GET")
                        : ok(Dx12HttpCodec.toJson(Dx12DebugHandler.handleRuntime(server)));
                case "/dx12/config" -> {
                    if ("GET".equals(method)) {
                        yield ok(Dx12HttpCodec.toJson(Dx12DebugHandler.handleConfigGet()));
                    }
                    if ("POST".equals(method)) {
                        yield ok(Dx12HttpCodec.toJson(Dx12DebugHandler.handleConfigPost(req.body())));
                    }
                    yield methodNotAllowed("GET, POST");
                }
                case "/dx12/log" -> !"GET".equals(method)
                        ? methodNotAllowed("GET")
                        : ok(Dx12HttpCodec.toJson(Dx12DebugHandler.handleLog(server, req.queryParams())));
                case "/dx12/command" -> !"POST".equals(method)
                        ? methodNotAllowed("POST")
                        : ok(Dx12HttpCodec.toJson(Dx12DebugHandler.handleCommand(server, req.body())));
                case "/dx12/input" -> {
                    if (!"GET".equals(method) && !"POST".equals(method)) {
                        yield methodNotAllowed("GET, POST");
                    }
                    yield ok(Dx12HttpCodec.toJson(Dx12DebugHandler.handleInput(method, req.queryParams(), req.body())));
                }
                default -> notFound();
            };
        } catch (Exception e) {
            logger.warn("[dx12-debug] Unhandled HTTP request error for {}", req.path(), e);
            return new RouteResponse(500, "Internal Server Error",
                    Dx12HttpCodec.errorJson("internal_error", e.getMessage()), null);
        }
    }

    static Path writeEndpointFile(Path gameDir, int port, String token, long startedAtMs) throws IOException {
        Path dir = gameDir.resolve("dx12mod");
        Files.createDirectories(dir);
        Path target = dir.resolve("debug-endpoint.json");
        Path tmp = dir.resolve("debug-endpoint.json.tmp");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("port", port);
        payload.put("token", token);
        payload.put("pid", ProcessHandle.current().pid());
        payload.put("startedAtMs", startedAtMs);
        payload.put("gameDir", gameDir.toString());
        Files.writeString(tmp, Dx12HttpCodec.toPrettyJson(payload), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // best effort cleanup
        }
    }

    static RouteResponse ok(String jsonBody) {
        return new RouteResponse(200, "OK", jsonBody, null);
    }

    static RouteResponse methodNotAllowed(String allow) {
        return new RouteResponse(405, "Method Not Allowed",
                Dx12HttpCodec.errorJson("method_not_allowed", null), "Allow: " + allow + "\r\n");
    }

    static RouteResponse notFound() {
        return new RouteResponse(404, "Not Found",
                Dx12HttpCodec.errorJson("not_found", null), null);
    }

    static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    record RouteResponse(int status, String reason, String body, String extraHeaders) {}
}
