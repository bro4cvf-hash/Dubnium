package com.xgdt.dx12.debug;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;

/**
 * Input simulation and state inspection handlers ({@code /dx12/input}) for {@link Dx12DebugServer}.
 */
final class Dx12DebugInputHandler {
    private static final long DEFAULT_MOVE_MS = 500L;
    private static final long MAX_MOVE_MS = 10_000L;
    private static final long DEFAULT_TAP_MS = 50L;
    private static final long MAX_TAP_MS = 5000L;

    private static final AtomicLong MOVE_GEN = new AtomicLong();
    private static final AtomicLong TAP_GEN = new AtomicLong();

    private Dx12DebugInputHandler() {}

    static Map<String, Object> handleInput(String method, Map<String, String> params, String body) {
        JsonObject json = "POST".equals(method) ? Dx12HttpCodec.parseJsonObject(body) : new JsonObject();
        if (json == null) {
            return Dx12DebugHandler.errorMap("invalid_json", "Expected a JSON object");
        }
        String action = Dx12DebugHandler.firstNonBlank(
                Dx12DebugHandler.getString(json, "action"), params != null ? params.get("action") : null);
        if ("GET".equals(method) || action == null || action.isBlank()) {
            action = "state";
        }
        Minecraft mc = Dx12DebugHandler.getMinecraftSafe();
        if (mc == null) {
            return Dx12DebugHandler.errorMap("client_unavailable", "Minecraft instance is not ready");
        }
        String norm = action.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "state" -> Dx12DebugHandler.runOnRenderThread(mc, Dx12DebugInputHandler::readInputState);
            case "lookat", "look_at", "look" -> {
                Double yaw = Dx12DebugHandler.getNumber(json, params, "yaw");
                Double pitch = Dx12DebugHandler.getNumber(json, params, "pitch");
                if (yaw == null || pitch == null) {
                    yield Dx12DebugHandler.errorMap("missing_angles", "Provide numeric 'yaw' and 'pitch'");
                }
                float y = yaw.floatValue();
                float p = Mth.clamp(pitch.floatValue(), -90.0F, 90.0F);
                yield Dx12DebugHandler.runOnRenderThread(mc, client -> {
                    if (client.player == null || client.level == null) {
                        return Dx12DebugHandler.errorMap("client_unavailable", "Player/world is not loaded");
                    }
                    client.player.setYRot(y);
                    client.player.setXRot(p);
                    client.player.setYHeadRot(y);
                    Map<String, Object> out = readInputState(client);
                    out.put("action", "lookAt");
                    return out;
                });
            }
            case "setslot", "set_slot", "slot" -> {
                Double slotVal = Dx12DebugHandler.getNumber(json, params, "slot");
                if (slotVal == null) {
                    yield Dx12DebugHandler.errorMap("missing_slot", "Provide integer 'slot' in range 0..8");
                }
                int slot = slotVal.intValue();
                if (slot < 0 || slot > 8) {
                    yield Dx12DebugHandler.errorMap("invalid_slot", "Hotbar slot must be in range 0..8");
                }
                yield Dx12DebugHandler.runOnRenderThread(mc, client -> {
                    if (client.player == null || client.level == null) {
                        return Dx12DebugHandler.errorMap("client_unavailable", "Player/world is not loaded");
                    }
                    client.player.getInventory().setSelectedSlot(slot);
                    Map<String, Object> out = readInputState(client);
                    out.put("action", "setSlot");
                    return out;
                });
            }
            case "closescreen", "close_screen" -> Dx12DebugHandler.runOnRenderThread(mc, client -> {
                if (client.level != null && client.gui != null) {
                    client.gui.setScreen(null);
                }
                Map<String, Object> out = readInputState(client);
                out.put("action", "closeScreen");
                return out;
            });
            case "move" -> {
                boolean forward = Boolean.TRUE.equals(Dx12DebugHandler.getBoolean(json, params, "forward"));
                boolean backward = Boolean.TRUE.equals(Dx12DebugHandler.getBoolean(json, params, "backward"));
                boolean left = Boolean.TRUE.equals(Dx12DebugHandler.getBoolean(json, params, "left"));
                boolean right = Boolean.TRUE.equals(Dx12DebugHandler.getBoolean(json, params, "right"));
                boolean jump = Boolean.TRUE.equals(Dx12DebugHandler.getBoolean(json, params, "jump"));
                boolean sneak = Boolean.TRUE.equals(Dx12DebugHandler.getBoolean(json, params, "sneak"));
                boolean sprint = Boolean.TRUE.equals(Dx12DebugHandler.getBoolean(json, params, "sprint"));
                Double durVal = Dx12DebugHandler.getNumber(json, params, "durationMs");
                long durMs = Math.max(0L, Math.min(MAX_MOVE_MS,
                        durVal != null ? durVal.longValue() : DEFAULT_MOVE_MS));
                long gen = MOVE_GEN.incrementAndGet();
                yield Dx12DebugHandler.runOnRenderThread(mc, client -> {
                    if (client.options == null) {
                        return Dx12DebugHandler.errorMap("options_unavailable", "Minecraft options are not ready");
                    }
                    setMoveKeys(client, forward, backward, left, right, jump, sneak, sprint);
                    if (durMs > 0L) {
                        CompletableFuture.delayedExecutor(durMs, TimeUnit.MILLISECONDS).execute(() -> {
                            if (MOVE_GEN.get() != gen) {
                                return;
                            }
                            client.execute(() -> {
                                if (MOVE_GEN.get() == gen && client.options != null) {
                                    setMoveKeys(client, false, false, false, false, false, false, false);
                                }
                            });
                        });
                    }
                    Map<String, Object> out = readInputState(client);
                    out.put("action", "move");
                    out.put("durationMs", durMs);
                    return out;
                });
            }
            case "stopmove", "stop_move" -> {
                MOVE_GEN.incrementAndGet();
                yield Dx12DebugHandler.runOnRenderThread(mc, client -> {
                    if (client.options != null) {
                        setMoveKeys(client, false, false, false, false, false, false, false);
                    }
                    Map<String, Object> out = readInputState(client);
                    out.put("action", "stopMove");
                    return out;
                });
            }
            case "tapkey", "tap_key" -> {
                String key = Dx12DebugHandler.firstNonBlank(
                        Dx12DebugHandler.getString(json, "key"), params != null ? params.get("key") : null);
                if (key == null || key.isBlank()) {
                    yield Dx12DebugHandler.errorMap("missing_key", "Provide 'key' name (up/down/left/right/jump/sneak/sprint/attack/use/esc)");
                }
                Double holdVal = Dx12DebugHandler.getNumber(json, params, "holdMs");
                long holdMs = Math.max(0L, Math.min(MAX_TAP_MS,
                        holdVal != null ? holdVal.longValue() : DEFAULT_TAP_MS));
                String keyNorm = key.trim().toLowerCase(Locale.ROOT);
                long gen = TAP_GEN.incrementAndGet();
                yield Dx12DebugHandler.runOnRenderThread(mc, client -> {
                    if ("esc".equals(keyNorm) || "escape".equals(keyNorm)) {
                        if (client.gui != null && client.level != null) {
                            client.gui.setScreen(null);
                        }
                        Map<String, Object> out = readInputState(client);
                        out.put("action", "tapKey");
                        out.put("key", keyNorm);
                        return out;
                    }
                    KeyMapping mapping = resolveKeyMapping(client, keyNorm);
                    if (mapping == null) {
                        return Dx12DebugHandler.errorMap("unknown_key", "Unknown key name: " + keyNorm);
                    }
                    mapping.setDown(true);
                    if (holdMs == 0L) {
                        mapping.setDown(false);
                    } else {
                        CompletableFuture.delayedExecutor(holdMs, TimeUnit.MILLISECONDS).execute(() -> {
                            if (TAP_GEN.get() != gen) {
                                return;
                            }
                            client.execute(() -> {
                                if (TAP_GEN.get() == gen) {
                                    mapping.setDown(false);
                                }
                            });
                        });
                    }
                    Map<String, Object> out = readInputState(client);
                    out.put("action", "tapKey");
                    out.put("key", keyNorm);
                    out.put("holdMs", holdMs);
                    return out;
                });
            }
            default -> Dx12DebugHandler.errorMap("unknown_action", "Unknown /dx12/input action: " + action);
        };
    }

    private static void setMoveKeys(Minecraft mc, boolean forward, boolean backward,
            boolean left, boolean right, boolean jump, boolean sneak, boolean sprint) {
        if (mc.options.keyUp != null) mc.options.keyUp.setDown(forward);
        if (mc.options.keyDown != null) mc.options.keyDown.setDown(backward);
        if (mc.options.keyLeft != null) mc.options.keyLeft.setDown(left);
        if (mc.options.keyRight != null) mc.options.keyRight.setDown(right);
        if (mc.options.keyJump != null) mc.options.keyJump.setDown(jump);
        if (mc.options.keyShift != null) mc.options.keyShift.setDown(sneak);
        if (mc.options.keySprint != null) mc.options.keySprint.setDown(sprint);
    }

    private static KeyMapping resolveKeyMapping(Minecraft mc, String key) {
        if (mc.options == null) {
            return null;
        }
        return switch (key) {
            case "up", "forward", "w" -> mc.options.keyUp;
            case "down", "backward", "back", "s" -> mc.options.keyDown;
            case "left", "a" -> mc.options.keyLeft;
            case "right", "d" -> mc.options.keyRight;
            case "jump", "space" -> mc.options.keyJump;
            case "sneak", "shift" -> mc.options.keyShift;
            case "sprint", "ctrl" -> mc.options.keySprint;
            case "attack", "leftclick" -> mc.options.keyAttack;
            case "use", "rightclick" -> mc.options.keyUse;
            default -> null;
        };
    }

    private static Map<String, Object> readInputState(Minecraft mc) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        boolean loaded = mc.player != null && mc.level != null;
        out.put("worldLoaded", loaded);
        Object screen = mc.gui != null ? mc.gui.screen() : null;
        out.put("screen", screen != null ? screen.getClass().getSimpleName() : null);
        out.put("player", Dx12DebugHandler.readPlayerSummary(mc));
        if (mc.options != null) {
            Map<String, Object> keys = new LinkedHashMap<>();
            keys.put("up", mc.options.keyUp != null && mc.options.keyUp.isDown());
            keys.put("down", mc.options.keyDown != null && mc.options.keyDown.isDown());
            keys.put("left", mc.options.keyLeft != null && mc.options.keyLeft.isDown());
            keys.put("right", mc.options.keyRight != null && mc.options.keyRight.isDown());
            keys.put("jump", mc.options.keyJump != null && mc.options.keyJump.isDown());
            keys.put("sneak", mc.options.keyShift != null && mc.options.keyShift.isDown());
            keys.put("sprint", mc.options.keySprint != null && mc.options.keySprint.isDown());
            keys.put("attack", mc.options.keyAttack != null && mc.options.keyAttack.isDown());
            keys.put("use", mc.options.keyUse != null && mc.options.keyUse.isDown());
            out.put("keyStates", keys);
        } else {
            out.put("keyStates", null);
        }
        return out;
    }
}
