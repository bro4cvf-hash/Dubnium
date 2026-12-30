package com.xgdt.dx12.shaderpack;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sandboxed HLSL {@code #include} and {@code #pragma once} preprocessor.
 *
 * <p>Resolves relative quoted includes strictly inside the shaderpack root,
 * enforces include depth and expanded-size limits, detects cycles, ignores
 * directives inside comments, and emits {@code #line} directives so FXC
 * diagnostics report exact source file and line numbers.
 */
public final class HlslIncludePreprocessor {
    public static final int MAX_INCLUDE_DEPTH = 16;
    public static final int MAX_EXPANDED_CHARS = 2 * 1024 * 1024;

    private static final Pattern SYSTEM_INCLUDE = Pattern.compile("^\\s*#\\s*include\\s*<[^>]*>");
    private static final Pattern QUOTED_INCLUDE = Pattern.compile("^\\s*#\\s*include\\s*\"([^\"]*)\"");
    private static final Pattern PRAGMA_ONCE = Pattern.compile("^\\s*#\\s*pragma\\s+once\\b");

    private HlslIncludePreprocessor() {
    }

    public static String expand(ShaderPack pack, String entryPath, String source) {
        return expand(entryPath, source, path -> {
            try {
                return pack.readText(path);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    public static String expand(String entryPath, String source, Function<String, String> reader) {
        if (source == null) {
            throw new IllegalArgumentException("Shader source must not be null");
        }
        if (reader == null) {
            throw new IllegalArgumentException("Include reader must not be null");
        }
        String normalizedEntry = normalizeEntryPath(entryPath);
        Context ctx = new Context(reader);
        ctx.activeStack.push(normalizedEntry);
        ctx.activeSet.add(normalizedEntry);
        expandFile(ctx, normalizedEntry, source, 0);
        return ctx.out.toString();
    }

    private static void expandFile(Context ctx, String currentFile, String source, int depth) {
        appendChecked(ctx, "#line 1 \"" + currentFile + "\"\n");
        String[] lines = source.split("\n", -1);
        boolean[] inBlockComment = new boolean[]{false};

        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            String rawLine = lines[i];
            boolean hasCr = !rawLine.isEmpty() && rawLine.charAt(rawLine.length() - 1) == '\r';
            String line = hasCr ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            String codeOnly = stripComments(line, inBlockComment);

            if (SYSTEM_INCLUDE.matcher(codeOnly).find()) {
                throw new IllegalArgumentException(
                    "System shader includes (<...>) are not allowed in " + currentFile
                        + ":" + lineNo + ": " + line.trim());
            }
            if (PRAGMA_ONCE.matcher(codeOnly).find()) {
                ctx.oncePaths.add(currentFile);
                appendChecked(ctx, "// pragma once\n");
                continue;
            }
            Matcher inc = QUOTED_INCLUDE.matcher(codeOnly);
            if (inc.find()) {
                String rawInclude = inc.group(1);
                String resolved = resolveInclude(currentFile, rawInclude);
                ResolvedInclude included = readWithFallback(ctx.reader, resolved);
                if (included == null) {
                    throw new IllegalArgumentException(
                        "Missing shader include: " + resolved + " (from " + currentFile
                            + ":" + lineNo + ")");
                }
                String canonical = included.canonicalPath();
                String content = included.content();
                if (ctx.oncePaths.contains(canonical)) {
                    appendChecked(ctx, "// pragma once skipped: " + canonical + "\n");
                    continue;
                }
                if (ctx.activeSet.contains(canonical)) {
                    throw new IllegalArgumentException(
                        "Circular shader include detected: " + canonical
                            + " (stack: " + ctx.activeStack + ")");
                }
                if (depth >= MAX_INCLUDE_DEPTH) {
                    throw new IllegalArgumentException(
                        "Shader include depth exceeds limit " + MAX_INCLUDE_DEPTH
                            + ": " + canonical);
                }
                ctx.activeStack.push(canonical);
                ctx.activeSet.add(canonical);
                try {
                    expandFile(ctx, canonical, content, depth + 1);
                } finally {
                    ctx.activeStack.pop();
                    ctx.activeSet.remove(canonical);
                }
                if (ctx.out.length() > 0 && ctx.out.charAt(ctx.out.length() - 1) != '\n') {
                    appendChecked(ctx, "\n");
                }
                appendChecked(ctx, "#line " + (lineNo + 1) + " \"" + currentFile + "\"\n");
                continue;
            }
            appendChecked(ctx, line);
            if (i < lines.length - 1) {
                appendChecked(ctx, "\n");
            }
        }
    }

    private static String stripComments(String line, boolean[] inBlockComment) {
        StringBuilder code = new StringBuilder(line.length());
        int n = line.length();
        int i = 0;
        while (i < n) {
            if (inBlockComment[0]) {
                int end = line.indexOf("*/", i);
                if (end < 0) {
                    break;
                }
                inBlockComment[0] = false;
                i = end + 2;
                code.append(' ');
                continue;
            }
            char c = line.charAt(i);
            if (c == '/' && i + 1 < n) {
                char next = line.charAt(i + 1);
                if (next == '/') {
                    break;
                }
                if (next == '*') {
                    inBlockComment[0] = true;
                    i += 2;
                    continue;
                }
            }
            code.append(c);
            i++;
        }
        return code.toString();
    }

    private static String normalizeEntryPath(String entryPath) {
        if (entryPath == null || entryPath.isBlank()) {
            return "<shader>";
        }
        return sanitizeAndNormalize(entryPath, entryPath);
    }

    private static String resolveInclude(String currentFile, String rawInclude) {
        validateRawInclude(rawInclude);
        String slashNormalized = rawInclude.replace('\\', '/');
        int lastSlash = currentFile.lastIndexOf('/');
        String combined = (lastSlash >= 0)
            ? currentFile.substring(0, lastSlash) + "/" + slashNormalized
            : slashNormalized;
        return normalizeSegments(combined, rawInclude);
    }

    private static String sanitizeAndNormalize(String raw, String originalLabel) {
        validateRawInclude(raw);
        return normalizeSegments(raw.replace('\\', '/'), originalLabel);
    }

    private static void validateRawInclude(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Empty shader include path");
        }
        if (raw.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Include path contains null byte");
        }
        if (raw.indexOf('"') >= 0) {
            throw new IllegalArgumentException("Include path contains quote: " + raw);
        }
        String unified = raw.replace('\\', '/');
        if (unified.startsWith("/")) {
            throw new IllegalArgumentException("Absolute shader include path not allowed: " + raw);
        }
        if (unified.length() >= 2 && isAsciiLetter(unified.charAt(0)) && unified.charAt(1) == ':') {
            throw new IllegalArgumentException(
                "Drive-prefixed shader include path not allowed: " + raw);
        }
    }

    private static String normalizeSegments(String unifiedPath, String originalLabel) {
        Deque<String> parts = new ArrayDeque<>();
        for (String seg : unifiedPath.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            if (seg.equals("..")) {
                if (parts.isEmpty()) {
                    throw new IllegalArgumentException(
                        "Include path escapes shaderpack root: " + originalLabel);
                }
                parts.removeLast();
                continue;
            }
            parts.addLast(seg);
        }
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("Empty normalized include path: " + originalLabel);
        }
        return String.join("/", parts);
    }

    private static ResolvedInclude readWithFallback(Function<String, String> reader, String resolved) {
        String direct = reader.apply(resolved);
        if (direct != null) {
            return new ResolvedInclude(resolved, direct);
        }
        String fallback = !resolved.startsWith("shaders/")
            ? "shaders/" + resolved
            : resolved.substring("shaders/".length());
        String fallbackContent = reader.apply(fallback);
        return fallbackContent != null ? new ResolvedInclude(fallback, fallbackContent) : null;
    }

    private record ResolvedInclude(String canonicalPath, String content) {
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static void appendChecked(Context ctx, String text) {
        if (ctx.out.length() + text.length() > MAX_EXPANDED_CHARS) {
            throw new IllegalArgumentException(
                "Expanded shader exceeds limit of " + MAX_EXPANDED_CHARS + " characters");
        }
        ctx.out.append(text);
    }

    private static final class Context {
        final Function<String, String> reader;
        final StringBuilder out = new StringBuilder(4096);
        final Set<String> oncePaths = new HashSet<>();
        final Deque<String> activeStack = new ArrayDeque<>();
        final Set<String> activeSet = new HashSet<>();

        Context(Function<String, String> reader) {
            this.reader = reader;
        }
    }
}
