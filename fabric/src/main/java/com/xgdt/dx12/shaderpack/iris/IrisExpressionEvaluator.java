package com.xgdt.dx12.shaderpack.iris;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Compiles Iris {@code shaders.properties} variable/uniform expressions into a lightweight AST.
 * Supports scalar/vec2/3/4 math, swizzles, matrix indexing, chained {@code if()}, and {@code smooth()}.
 */
public final class IrisExpressionEvaluator {
    private static final Logger LOG = Logger.getLogger(IrisExpressionEvaluator.class.getName());
    private static final Set<String> WARNED_UNKNOWN = ConcurrentHashMap.newKeySet();

    private IrisExpressionEvaluator() {}

    @FunctionalInterface
    public interface VarLookup {
        float get(String name);
        default float getComponent(String name, int comp) {
            return get(name + "." + "xyzw".charAt(Math.max(0, Math.min(3, comp))));
        }
        default float getMatrix(String name, int col, int row) {
            return get(name + "." + col + "." + row);
        }
    }

    public static final class SmoothState {
        private final Map<Integer, Float> values = new HashMap<>();
        public float apply(int id, float target, float fadeIn, float fadeOut, float dt) {
            float prev = values.getOrDefault(id, target);
            float tau = target >= prev ? fadeIn : fadeOut;
            float next = tau <= 1e-6f ? target
                : prev + (target - prev) * (1.0f - (float) Math.exp(-Math.max(dt, 0.0f) / tau));
            values.put(id, next);
            return next;
        }
    }

    @FunctionalInterface
    public interface Expr {
        void eval(VarLookup lookup, SmoothState smooth, float dt, float[] out);
        default float evalScalar(VarLookup lookup) {
            float[] buf = new float[4];
            eval(lookup, null, 0.016f, buf);
            return buf[0];
        }
        default float[] evalVec4(VarLookup lookup, SmoothState smooth, float dt) {
            float[] buf = new float[4];
            eval(lookup, smooth, dt, buf);
            return buf;
        }
    }

    private static final Expr ZERO = (l, s, dt, out) -> fill(out, 0.0f);

    public static Expr compile(String expression) {
        if (expression == null || expression.isBlank()) return ZERO;
        try {
            Expr e = new Parser(expression).parseOr();
            return e != null ? e : ZERO;
        } catch (RuntimeException ex) {
            return ZERO;
        }
    }

    private static final class Parser {
        private final String s;
        private int pos;
        private static final AtomicInteger NEXT_SMOOTH_ID = new AtomicInteger(-1);

        Parser(String s) { this.s = s; }

        private void ws() { while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++; }

        private boolean match(String tok) {
            ws();
            if (s.startsWith(tok, pos)) { pos += tok.length(); return true; }
            return false;
        }

        private Expr parseOr() {
            Expr left = parseAnd();
            while (match("||")) {
                Expr l = left, r = parseAnd();
                left = (lk, sm, dt, out) -> fill(out, (sc(l, lk, sm, dt) != 0f || sc(r, lk, sm, dt) != 0f) ? 1f : 0f);
            }
            return left;
        }

        private Expr parseAnd() {
            Expr left = parseEq();
            while (match("&&")) {
                Expr l = left, r = parseEq();
                left = (lk, sm, dt, out) -> fill(out, (sc(l, lk, sm, dt) != 0f && sc(r, lk, sm, dt) != 0f) ? 1f : 0f);
            }
            return left;
        }

        private Expr parseEq() {
            Expr left = parseRel();
            while (true) {
                if (match("==")) {
                    Expr l = left, r = parseRel();
                    left = (lk, sm, dt, out) -> fill(out, sc(l, lk, sm, dt) == sc(r, lk, sm, dt) ? 1f : 0f);
                } else if (match("!=")) {
                    Expr l = left, r = parseRel();
                    left = (lk, sm, dt, out) -> fill(out, sc(l, lk, sm, dt) != sc(r, lk, sm, dt) ? 1f : 0f);
                } else break;
            }
            return left;
        }

        private Expr parseRel() {
            Expr left = parseAdd();
            while (true) {
                if (match("<=")) { Expr l = left, r = parseAdd(); left = (lk, sm, dt, o) -> fill(o, sc(l, lk, sm, dt) <= sc(r, lk, sm, dt) ? 1f : 0f); }
                else if (match(">=")) { Expr l = left, r = parseAdd(); left = (lk, sm, dt, o) -> fill(o, sc(l, lk, sm, dt) >= sc(r, lk, sm, dt) ? 1f : 0f); }
                else if (match("<")) { Expr l = left, r = parseAdd(); left = (lk, sm, dt, o) -> fill(o, sc(l, lk, sm, dt) < sc(r, lk, sm, dt) ? 1f : 0f); }
                else if (match(">")) { Expr l = left, r = parseAdd(); left = (lk, sm, dt, o) -> fill(o, sc(l, lk, sm, dt) > sc(r, lk, sm, dt) ? 1f : 0f); }
                else break;
            }
            return left;
        }

        private Expr parseAdd() {
            Expr left = parseMul();
            while (true) {
                if (match("+")) { Expr l = left, r = parseMul(); left = (lk, sm, dt, o) -> bin(l, r, lk, sm, dt, o, 0); }
                else if (match("-")) { Expr l = left, r = parseMul(); left = (lk, sm, dt, o) -> bin(l, r, lk, sm, dt, o, 1); }
                else break;
            }
            return left;
        }

        private Expr parseMul() {
            Expr left = parseUnary();
            while (true) {
                if (match("*")) { Expr l = left, r = parseUnary(); left = (lk, sm, dt, o) -> bin(l, r, lk, sm, dt, o, 2); }
                else if (match("/")) { Expr l = left, r = parseUnary(); left = (lk, sm, dt, o) -> bin(l, r, lk, sm, dt, o, 3); }
                else if (match("%")) { Expr l = left, r = parseUnary(); left = (lk, sm, dt, o) -> bin(l, r, lk, sm, dt, o, 4); }
                else break;
            }
            return left;
        }

        private Expr parseUnary() {
            if (match("!")) { Expr inner = parseUnary(); return (lk, sm, dt, o) -> fill(o, sc(inner, lk, sm, dt) == 0f ? 1f : 0f); }
            if (match("-")) {
                Expr inner = parseUnary();
                return (lk, sm, dt, o) -> { inner.eval(lk, sm, dt, o); for (int i = 0; i < 4; i++) o[i] = -o[i]; };
            }
            if (match("+")) return parseUnary();
            return parsePrimary();
        }

        private Expr parsePrimary() {
            ws();
            if (pos >= s.length()) return ZERO;
            if (match("(")) { Expr inner = parseOr(); match(")"); return parsePostfix(inner); }
            char c = s.charAt(pos);
            if (Character.isDigit(c) || c == '.') return parseNumber();
            if (Character.isLetter(c) || c == '_') {
                String name = parseIdent();
                if (match("(")) {
                    List<Expr> args = new ArrayList<>();
                    if (!match(")")) {
                        do { args.add(parseOr()); } while (match(","));
                        match(")");
                    }
                    return parsePostfix(buildCall(name, args, "smooth".equalsIgnoreCase(name) ? NEXT_SMOOTH_ID.getAndDecrement() : 0));
                }
                if ("true".equals(name)) return (lk, sm, dt, o) -> fill(o, 1f);
                if ("false".equals(name)) return ZERO;
                if ("pi".equalsIgnoreCase(name)) return (lk, sm, dt, o) -> fill(o, (float) Math.PI);
                return parseVarRef(name);
            }
            pos++;
            return ZERO;
        }

        private Expr parseVarRef(String name) {
            ws();
            if (match("[")) {
                int col = (int) sc(parseOr(), l -> 0f, null, 0f);
                match("]");
                if (match("[")) {
                    int row = (int) sc(parseOr(), l -> 0f, null, 0f);
                    match("]");
                    return (lk, sm, dt, o) -> fill(o, lk.getMatrix(name, col, row));
                }
                return (lk, sm, dt, o) -> fill(o, lk.getComponent(name, col));
            }
            if (s.startsWith(".", pos) && pos + 1 < s.length()) {
                char next = s.charAt(pos + 1);
                if (Character.isDigit(next)) {
                    pos++;
                    int col = next - '0';
                    if (pos + 2 < s.length() && s.charAt(pos + 1) == '.' && Character.isDigit(s.charAt(pos + 2))) {
                        int row = s.charAt(pos + 2) - '0';
                        pos += 3;
                        return (lk, sm, dt, o) -> fill(o, lk.getMatrix(name, col, row));
                    }
                    pos++;
                    return (lk, sm, dt, o) -> fill(o, lk.getComponent(name, col));
                }
                if ("xyzwrgba".indexOf(next) >= 0) {
                    pos++;
                    int idx = swizzleIndex(parseIdent().charAt(0));
                    return (lk, sm, dt, o) -> fill(o, lk.getComponent(name, idx));
                }
            }
            return (lk, sm, dt, o) -> {
                float v = lk.get(name);
                if (Float.isNaN(v)) {
                    if (WARNED_UNKNOWN.add(name)) LOG.fine("Unknown Iris expression identifier: " + name);
                    v = 0f;
                }
                fill(o, v);
            };
        }

        private Expr parsePostfix(Expr base) {
            ws();
            if (pos + 1 < s.length() && s.charAt(pos) == '.' && "xyzwrgba".indexOf(s.charAt(pos + 1)) >= 0) {
                pos++;
                int idx = swizzleIndex(parseIdent().charAt(0));
                return (lk, sm, dt, o) -> { float[] tmp = new float[4]; base.eval(lk, sm, dt, tmp); fill(o, tmp[idx]); };
            }
            return base;
        }

        private Expr parseNumber() {
            int start = pos;
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            if (pos < s.length() && (s.charAt(pos) == 'f' || s.charAt(pos) == 'F')) pos++;
            float fv = 0f;
            try {
                String num = s.substring(start, pos);
                if (num.endsWith("f") || num.endsWith("F")) num = num.substring(0, num.length() - 1);
                fv = Float.parseFloat(num);
            } catch (NumberFormatException ignored) {}
            float val = fv;
            return (lk, sm, dt, o) -> fill(o, val);
        }

        private String parseIdent() {
            int start = pos;
            while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '_')) pos++;
            return s.substring(start, pos);
        }
    }

    private static Expr buildCall(String name, List<Expr> a, int autoSmoothId) {
        int n = a.size();
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "if" -> (lk, sm, dt, o) -> {
                for (int i = 0; i + 1 < n; i += 2) {
                    if (sc(a.get(i), lk, sm, dt) != 0f) { a.get(i + 1).eval(lk, sm, dt, o); return; }
                }
                if (n % 2 == 1) a.get(n - 1).eval(lk, sm, dt, o); else fill(o, 0f);
            };
            case "in" -> (lk, sm, dt, o) -> {
                float x = n > 0 ? sc(a.get(0), lk, sm, dt) : 0f;
                for (int i = 1; i < n; i++) if (x == sc(a.get(i), lk, sm, dt)) { fill(o, 1f); return; }
                fill(o, 0f);
            };
            case "smooth" -> (lk, sm, dt, o) -> {
                if (n >= 4) {
                    int id = (int) sc(a.get(0), lk, sm, dt);
                    float v = sc(a.get(1), lk, sm, dt), fi = sc(a.get(2), lk, sm, dt), fo = sc(a.get(3), lk, sm, dt);
                    fill(o, sm != null ? sm.apply(id, v, fi, fo, dt) : v);
                } else if (n == 3) {
                    float v = sc(a.get(0), lk, sm, dt), fi = sc(a.get(1), lk, sm, dt), fo = sc(a.get(2), lk, sm, dt);
                    fill(o, sm != null ? sm.apply(autoSmoothId, v, fi, fo, dt) : v);
                } else fill(o, n >= 1 ? sc(a.get(0), lk, sm, dt) : 0f);
            };
            case "vec2", "vec3", "vec4" -> (lk, sm, dt, o) -> {
                fill(o, 0f);
                if (n == 1) fill(o, sc(a.get(0), lk, sm, dt));
                else for (int i = 0; i < Math.min(4, n); i++) o[i] = sc(a.get(i), lk, sm, dt);
            };
            case "clamp" -> (lk, sm, dt, o) -> fill(o, Math.max(sc(a.get(1), lk, sm, dt), Math.min(sc(a.get(2), lk, sm, dt), sc(a.get(0), lk, sm, dt))));
            case "mix" -> (lk, sm, dt, o) -> { float x = sc(a.get(0), lk, sm, dt); fill(o, x + (sc(a.get(1), lk, sm, dt) - x) * sc(a.get(2), lk, sm, dt)); };
            case "step" -> (lk, sm, dt, o) -> fill(o, sc(a.get(1), lk, sm, dt) < sc(a.get(0), lk, sm, dt) ? 0f : 1f);
            case "smoothstep" -> (lk, sm, dt, o) -> {
                float e0 = sc(a.get(0), lk, sm, dt), e1 = sc(a.get(1), lk, sm, dt), x = sc(a.get(2), lk, sm, dt);
                float t = Math.max(0f, Math.min(1f, (x - e0) / (e1 - e0)));
                fill(o, t * t * (3f - 2f * t));
            };
            case "frac", "fract" -> (lk, sm, dt, o) -> { float x = sc(a.get(0), lk, sm, dt); fill(o, x - (float) Math.floor(x)); };
            case "min" -> (lk, sm, dt, o) -> fill(o, Math.min(sc(a.get(0), lk, sm, dt), sc(a.get(1), lk, sm, dt)));
            case "max" -> (lk, sm, dt, o) -> fill(o, Math.max(sc(a.get(0), lk, sm, dt), sc(a.get(1), lk, sm, dt)));
            case "abs" -> (lk, sm, dt, o) -> fill(o, Math.abs(sc(a.get(0), lk, sm, dt)));
            case "floor" -> (lk, sm, dt, o) -> fill(o, (float) Math.floor(sc(a.get(0), lk, sm, dt)));
            case "ceil" -> (lk, sm, dt, o) -> fill(o, (float) Math.ceil(sc(a.get(0), lk, sm, dt)));
            case "round" -> (lk, sm, dt, o) -> fill(o, Math.round(sc(a.get(0), lk, sm, dt)));
            case "sin" -> (lk, sm, dt, o) -> fill(o, (float) Math.sin(sc(a.get(0), lk, sm, dt)));
            case "cos" -> (lk, sm, dt, o) -> fill(o, (float) Math.cos(sc(a.get(0), lk, sm, dt)));
            case "tan" -> (lk, sm, dt, o) -> fill(o, (float) Math.tan(sc(a.get(0), lk, sm, dt)));
            case "asin" -> (lk, sm, dt, o) -> fill(o, (float) Math.asin(sc(a.get(0), lk, sm, dt)));
            case "acos" -> (lk, sm, dt, o) -> fill(o, (float) Math.acos(sc(a.get(0), lk, sm, dt)));
            case "atan" -> (lk, sm, dt, o) -> fill(o, n >= 2
                ? (float) Math.atan2(sc(a.get(0), lk, sm, dt), sc(a.get(1), lk, sm, dt))
                : (float) Math.atan(sc(a.get(0), lk, sm, dt)));
            case "pow" -> (lk, sm, dt, o) -> fill(o, (float) Math.pow(sc(a.get(0), lk, sm, dt), sc(a.get(1), lk, sm, dt)));
            case "sqrt" -> (lk, sm, dt, o) -> fill(o, (float) Math.sqrt(Math.max(0f, sc(a.get(0), lk, sm, dt))));
            case "exp" -> (lk, sm, dt, o) -> fill(o, (float) Math.exp(sc(a.get(0), lk, sm, dt)));
            case "log" -> (lk, sm, dt, o) -> fill(o, (float) Math.log(Math.max(1e-6f, sc(a.get(0), lk, sm, dt))));
            case "sign" -> (lk, sm, dt, o) -> fill(o, Math.signum(sc(a.get(0), lk, sm, dt)));
            default -> ZERO;
        };
    }

    private static float sc(Expr e, VarLookup lk, SmoothState sm, float dt) {
        float[] tmp = new float[4];
        e.eval(lk, sm, dt, tmp);
        return tmp[0];
    }

    private static void bin(Expr l, Expr r, VarLookup lk, SmoothState sm, float dt, float[] o, int op) {
        float[] a = new float[4], b = new float[4];
        l.eval(lk, sm, dt, a);
        r.eval(lk, sm, dt, b);
        for (int i = 0; i < 4; i++) {
            o[i] = switch (op) {
                case 0 -> a[i] + b[i];
                case 1 -> a[i] - b[i];
                case 2 -> a[i] * b[i];
                case 3 -> b[i] == 0f ? 0f : a[i] / b[i];
                default -> b[i] == 0f ? 0f : a[i] % b[i];
            };
        }
    }

    private static void fill(float[] o, float v) { o[0] = o[1] = o[2] = o[3] = v; }

    private static int swizzleIndex(char c) {
        return switch (c) { case 'x', 'r' -> 0; case 'y', 'g' -> 1; case 'z', 'b' -> 2; default -> 3; };
    }
}
