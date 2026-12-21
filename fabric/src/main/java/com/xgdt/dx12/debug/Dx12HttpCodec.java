package com.xgdt.dx12.debug;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xgdt.dx12.debug.Dx12HttpBodyReader.HttpParseException;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP/1.1 request/response codec, security validator, and JSON helpers for {@link Dx12DebugServer}.
 */
final class Dx12HttpCodec {
    static final int KEEP_ALIVE_TIMEOUT_SEC = 15;
    static final int MAX_KEEP_ALIVE_REQUESTS = 100;
    static final String TOKEN_HEADER = "x-dx12-token";

    private static final Gson COMPACT_GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private Dx12HttpCodec() {}

    record HttpRequest(
            String method,
            String path,
            Map<String, String> queryParams,
            Map<String, String> headers,
            String httpVersion,
            String body
    ) {}

    static HttpRequest readRequest(BufferedInputStream in) throws IOException {
        String rawHeaderBlock = Dx12HttpBodyReader.readHeaderBlock(in);
        if (rawHeaderBlock == null || rawHeaderBlock.isEmpty()) {
            return null;
        }
        String[] lines = rawHeaderBlock.split("\r?\n");
        if (lines.length == 0 || lines[0].isBlank()) {
            throw new HttpParseException(400, "Bad Request", "malformed_request");
        }
        String[] requestParts = lines[0].split(" ");
        if (requestParts.length < 2) {
            throw new HttpParseException(400, "Bad Request", "malformed_request_line");
        }
        String method = requestParts[0].toUpperCase(Locale.ROOT);
        String httpVersion = requestParts.length >= 3 ? requestParts[2] : "HTTP/1.1";
        Map<String, String> headers = parseHeaders(lines);

        String rawTarget = requestParts[1];
        int qIdx = rawTarget.indexOf('?');
        String path = qIdx >= 0 ? rawTarget.substring(0, qIdx) : rawTarget;
        String query = qIdx >= 0 ? rawTarget.substring(qIdx + 1) : "";
        Map<String, String> queryParams = parseQuery(query);

        String body = Dx12HttpBodyReader.readBody(in, headers);
        return new HttpRequest(method, path, queryParams, headers, httpVersion, body);
    }

    static Map<String, String> parseHeaders(String[] lines) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = line.substring(colon + 1).trim();
                headers.put(name, val);
            }
        }
        return headers;
    }

    static Map<String, String> parseQuery(String query) {
        Map<String, String> params = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return params;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            String decodedKey = urlDecode(k);
            // Never expose a query-supplied credential to handlers or logs.
            if ("token".equalsIgnoreCase(decodedKey)) {
                continue;
            }
            params.put(decodedKey, urlDecode(v));
        }
        return params;
    }

    static boolean shouldKeepAlive(Map<String, String> headers, int servedRequests) {
        if (servedRequests >= MAX_KEEP_ALIVE_REQUESTS) {
            return false;
        }
        String conn = headers != null ? headers.get("connection") : null;
        if (conn == null || conn.isBlank()) {
            return false;
        }
        String lower = conn.toLowerCase(Locale.ROOT);
        return lower.contains("keep-alive") && !lower.contains("close");
    }

    static boolean isAllowedHost(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return false;
        }
        String trimmed = hostHeader.trim().toLowerCase(Locale.ROOT);
        if (trimmed.startsWith("[")) {
            return false;
        }
        int colonIdx = trimmed.indexOf(':');
        String hostOnly;
        if (colonIdx >= 0) {
            String portPart = trimmed.substring(colonIdx + 1);
            if (portPart.isEmpty() || !portPart.chars().allMatch(Character::isDigit)) {
                return false;
            }
            hostOnly = trimmed.substring(0, colonIdx);
        } else {
            hostOnly = trimmed;
        }
        return "127.0.0.1".equals(hostOnly) || "localhost".equals(hostOnly);
    }

    static boolean isTokenValid(byte[] expectedTokenBytes, String providedToken) {
        if (providedToken == null || providedToken.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(expectedTokenBytes, providedToken.getBytes(StandardCharsets.UTF_8));
    }

    static boolean validateSecurity(HttpRequest req, byte[] expectedTokenBytes, OutputStream out) throws IOException {
        if (!"GET".equals(req.method()) && !"POST".equals(req.method())) {
            writeJson(out, 405, "Method Not Allowed", "{\"error\":\"method_not_allowed\"}", "Allow: GET, POST\r\n", false);
            return false;
        }
        if (!isAllowedHost(req.headers().get("host"))) {
            writeJson(out, 403, "Forbidden", "{\"error\":\"forbidden_host\"}", null, false);
            return false;
        }
        if (req.headers().containsKey("origin")) {
            writeJson(out, 403, "Forbidden", "{\"error\":\"forbidden_origin\"}", null, false);
            return false;
        }
        String providedToken = req.headers().get(TOKEN_HEADER);
        if (!isTokenValid(expectedTokenBytes, providedToken)) {
            writeJson(out, 401, "Unauthorized", "{\"error\":\"unauthorized\"}", null, false);
            return false;
        }
        return true;
    }

    static JsonObject parseJsonObject(String body) {
        if (body == null || body.isBlank()) {
            return new JsonObject();
        }
        try {
            JsonElement el = JsonParser.parseString(body);
            if (el != null && el.isJsonObject()) {
                return el.getAsJsonObject();
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    static void writeJson(
            OutputStream out,
            int status,
            String reason,
            String jsonBody,
            String extraHeaders,
            boolean keepAlive
    ) throws IOException {
        byte[] bodyBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        StringBuilder head = new StringBuilder(192);
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        head.append("Content-Type: application/json; charset=utf-8\r\n");
        head.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        head.append("Cache-Control: no-store\r\n");
        head.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n");
        if (keepAlive) {
            head.append("Keep-Alive: timeout=").append(KEEP_ALIVE_TIMEOUT_SEC)
                    .append(", max=").append(MAX_KEEP_ALIVE_REQUESTS).append("\r\n");
        }
        if (extraHeaders != null && !extraHeaders.isEmpty()) {
            head.append(extraHeaders);
        }
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(bodyBytes);
        out.flush();
    }

    static String toJson(Object value) {
        return COMPACT_GSON.toJson(value);
    }

    static String toPrettyJson(Object value) {
        return PRETTY_GSON.toJson(value);
    }

    static String errorJson(String error, String message) {
        Map<String, Object> m = new LinkedHashMap<>(3);
        m.put("ok", false);
        m.put("error", error);
        if (message != null && !message.isBlank()) {
            m.put("message", message);
        }
        return toJson(m);
    }

    static String generateHexToken(SecureRandom secureRandom) {
        byte[] bytes = new byte[24];
        secureRandom.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }
}
