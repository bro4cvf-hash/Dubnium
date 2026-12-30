package com.xgdt.dx12.shaderpack.iris;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recursive {@code #include} expander for {@link IrisGlslPreprocessor} with cycle, depth,
 * path-traversal, system-include, {@code #pragma once}, and expanded-size guards.
 */
final class IrisGlslIncludes {
    static final int MAX_INCLUDE_DEPTH = 16;
    static final int MAX_EXPANDED_CHARS = 4 * 1024 * 1024;

    static final Pattern UNIFORM_DECL = Pattern.compile(
        "^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?uniform\\s+(?:(?:lowp|mediump|highp)\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(\\[[^]]*])?\\s*(?:=[^;]*)?;\\s*(?://.*)?$");
    private static final Pattern SYSTEM_INCLUDE = Pattern.compile("^\\s*#\\s*include\\s*<[^>]*>");
    private static final Pattern QUOTED_INCLUDE = Pattern.compile("^\\s*#\\s*include\\s*\"([^\"]*)\"");
    private static final Pattern PRAGMA_ONCE = Pattern.compile("^\\s*#\\s*pragma\\s+once\\b");
    private static final Pattern IFNDEF_GUARD = Pattern.compile("^#\\s*ifndef\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern IF_NOT_DEFINED_GUARD = Pattern.compile(
        "^#\\s*if\\s+!\\s*defined\\s*(?:\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)|([A-Za-z_][A-Za-z0-9_]*)\\b)\\s*$");
    private static final Pattern DEFINE_GUARD = Pattern.compile("^#\\s*define\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");

    private IrisGlslIncludes() {
    }

    static ExpandedSource expand(String entryPath, String source, Function<String, String> reader) {
        String normalizedEntry = normalizePath(entryPath == null ? "shader.fsh" : entryPath);
        Context ctx = new Context(reader == null ? p -> null : reader);
        ctx.activeStack.push(normalizedEntry);
        ctx.activeSet.add(normalizedEntry);
        expandFile(ctx, normalizedEntry, source, 0, 0);
        return new ExpandedSource(ctx.out.toString(), ctx.samplers, ctx.uniforms);
    }

    static boolean isOpaqueType(String type) {
        String lower = type.toLowerCase(Locale.ROOT);
        return lower.startsWith("sampler") || lower.startsWith("isampler")
            || lower.startsWith("usampler") || lower.startsWith("image")
            || lower.startsWith("iimage") || lower.startsWith("uimage");
    }

    private static void expandFile(Context ctx, String currentFile, String source, int depth, int parentCondDepth) {
        String[] lines = source.split("\n", -1);
        if (depth > 0 && parentCondDepth == 0 && hasWholeFileIncludeGuard(lines)) {
            ctx.oncePaths.add(currentFile);
        }
        boolean inBlockComment = false;
        int condDepth = 0;
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            String trimmed = line.trim();
            if (inBlockComment) {
                inBlockComment = updateBlockComment(line, true);
                appendChecked(ctx, line);
                if (i < lines.length - 1) {
                    appendChecked(ctx, "\n");
                }
                continue;
            }
            if (trimmed.startsWith("//")) {
                appendChecked(ctx, line);
                if (i < lines.length - 1) {
                    appendChecked(ctx, "\n");
                }
                continue;
            }
            if (trimmed.matches("^#\\s*(if|ifdef|ifndef)\\b.*")) {
                condDepth++;
            } else if (trimmed.matches("^#\\s*endif\\b.*") && condDepth > 0) {
                condDepth--;
            }
            if (SYSTEM_INCLUDE.matcher(line).find()) {
                throw new IllegalArgumentException(
                    "System shader includes (<...>) are not allowed in " + currentFile + ":" + (i + 1));
            }
            if (PRAGMA_ONCE.matcher(line).find()) {
                if (parentCondDepth == 0 && condDepth == 0) {
                    ctx.oncePaths.add(currentFile);
                }
                continue;
            }
            Matcher inc = QUOTED_INCLUDE.matcher(line);
            if (inc.find()) {
                String target = resolveIncludePath(currentFile, inc.group(1));
                if (ctx.oncePaths.contains(target)) {
                    continue;
                }
                if (ctx.activeSet.contains(target)) {
                    throw new IllegalArgumentException(
                        "Circular shader include detected: " + target + " (stack: " + ctx.activeStack + ")");
                }
                if (depth >= MAX_INCLUDE_DEPTH) {
                    throw new IllegalArgumentException(
                        "Shader include depth exceeds limit " + MAX_INCLUDE_DEPTH + ": " + target);
                }
                String content = ctx.reader.apply(target);
                if (content == null && !target.startsWith("shaders/")) {
                    String prefixed = "shaders/" + target;
                    content = ctx.reader.apply(prefixed);
                    if (content != null) {
                        target = prefixed;
                    }
                }
                if (content == null) {
                    if (condDepth > 0) {
                        appendChecked(ctx, "// [dx12] skipped optional missing include in #if: " + target + "\n");
                        continue;
                    }
                    throw new IllegalArgumentException(
                        "Missing shader include: " + target + " (from " + currentFile + ":" + (i + 1) + ")");
                }
                ctx.activeStack.push(target);
                ctx.activeSet.add(target);
                try {
                    expandFile(ctx, target, content, depth + 1, condDepth);
                } finally {
                    ctx.activeStack.pop();
                    ctx.activeSet.remove(target);
                }
                if (ctx.out.length() > 0 && ctx.out.charAt(ctx.out.length() - 1) != '\n') {
                    appendChecked(ctx, "\n");
                }
                continue;
            }
            Matcher um = UNIFORM_DECL.matcher(line);
            if (um.matches()) {
                if (isOpaqueType(um.group(1))) {
                    ctx.samplers.add(um.group(2));
                } else {
                    ctx.uniforms.add(um.group(2));
                }
            }
            inBlockComment = updateBlockComment(line, false);
            appendChecked(ctx, line);
            if (i < lines.length - 1) {
                appendChecked(ctx, "\n");
            }
        }
    }

    private static boolean updateBlockComment(String line, boolean currentlyInComment) {
        boolean in = currentlyInComment;
        for (int i = 0; i + 1 < line.length(); i++) {
            char a = line.charAt(i);
            char b = line.charAt(i + 1);
            if (!in && a == '/' && b == '/') {
                break;
            }
            if (!in && a == '/' && b == '*') {
                in = true;
                i++;
            } else if (in && a == '*' && b == '/') {
                in = false;
                i++;
            }
        }
        return in;
    }

    private static boolean hasWholeFileIncludeGuard(String[] lines) {
        int start = 0;
        boolean inComment = false;
        String guard = null;
        for (; start < lines.length; start++) {
            String t = lines[start].trim();
            if (inComment) { inComment = updateBlockComment(t, true); continue; }
            if (t.isEmpty() || t.startsWith("//")) continue;
            if (t.startsWith("/*")) { inComment = updateBlockComment(t, false); continue; }
            Matcher m1 = IFNDEF_GUARD.matcher(t);
            Matcher m2 = IF_NOT_DEFINED_GUARD.matcher(t);
            if (m1.matches()) { guard = m1.group(1); break; }
            if (m2.matches()) { guard = m2.group(1) != null ? m2.group(1) : m2.group(2); break; }
            return false;
        }
        if (guard == null) return false;
        boolean sawDefine = false;
        int depth = 1;
        for (int i = start + 1; i < lines.length; i++) {
            String t = lines[i].trim();
            if (inComment) { inComment = updateBlockComment(t, true); continue; }
            if (t.isEmpty() || t.startsWith("//")) continue;
            if (t.startsWith("/*")) { inComment = updateBlockComment(t, false); continue; }
            if (!sawDefine && depth == 1) {
                Matcher dm = DEFINE_GUARD.matcher(t);
                if (dm.find() && guard.equals(dm.group(1))) { sawDefine = true; continue; }
            }
            if (t.matches("^#\\s*(if|ifdef|ifndef)\\b.*")) {
                depth++;
            } else if (t.matches("^#\\s*else\\b.*") && depth == 1) {
                return false;
            } else if (t.matches("^#\\s*elif\\b.*") && depth == 1) {
                return false;
            } else if (t.matches("^#\\s*endif\\b.*")) {
                depth--;
                if (depth == 0) {
                    if (!sawDefine) return false;
                    for (int j = i + 1; j < lines.length; j++) {
                        String tail = lines[j].trim();
                        if (inComment) { inComment = updateBlockComment(tail, true); continue; }
                        if (tail.isEmpty() || tail.startsWith("//")) continue;
                        if (tail.startsWith("/*")) { inComment = updateBlockComment(tail, false); continue; }
                        return false;
                    }
                    return true;
                }
            }
            inComment = updateBlockComment(t, false);
        }
        return false;
    }

    private static String resolveIncludePath(String currentFile, String rawInclude) {
        String inc = rawInclude.replace('\\', '/').trim();
        if (inc.isEmpty()) {
            throw new IllegalArgumentException("Empty #include path in " + currentFile);
        }
        String combined;
        if (inc.startsWith("/")) {
            combined = "shaders" + inc;
        } else {
            int slash = currentFile.lastIndexOf('/');
            String dir = slash >= 0 ? currentFile.substring(0, slash + 1) : "";
            combined = dir + inc;
        }
        return normalizePath(combined);
    }

    static String normalizePath(String path) {
        String[] parts = path.replace('\\', '/').split("/");
        Deque<String> stack = new ArrayDeque<>();
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (stack.isEmpty()) {
                    throw new IllegalArgumentException("Path traversal rejected in shader include: " + path);
                }
                stack.removeLast();
            } else {
                stack.addLast(part);
            }
        }
        return String.join("/", stack);
    }

    private static void appendChecked(Context ctx, String text) {
        if (ctx.out.length() + text.length() > MAX_EXPANDED_CHARS) {
            throw new IllegalArgumentException(
                "Expanded shader exceeds maximum size (" + MAX_EXPANDED_CHARS + " chars)");
        }
        ctx.out.append(text);
    }

    record ExpandedSource(String source, Set<String> samplers, Set<String> uniforms) {
    }

    private static final class Context {
        final Function<String, String> reader;
        final StringBuilder out = new StringBuilder(4096);
        final Deque<String> activeStack = new ArrayDeque<>();
        final Set<String> activeSet = new HashSet<>();
        final Set<String> oncePaths = new HashSet<>();
        final Set<String> samplers = new LinkedHashSet<>();
        final Set<String> uniforms = new LinkedHashSet<>();

        Context(Function<String, String> reader) {
            this.reader = reader;
        }
    }
}
