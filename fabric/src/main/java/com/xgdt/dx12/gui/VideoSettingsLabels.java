package com.xgdt.dx12.gui;

import com.xgdt.dx12.config.Dx12Config;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.OptionInstance;

/**
 * 「图形增强」与 Reflex/LOD/DLSS/XeSS 选项的中英文文案与布尔选项构造器。
 */
final class VideoSettingsLabels {
    private VideoSettingsLabels() {
    }

    static OptionInstance<Boolean> boolOpt(String key,
                                           Supplier<Boolean> getter,
                                           Consumer<Boolean> setter) {
        return OptionInstance.createBoolean(key, getter.get(), setter::accept);
    }

    static String reflexModeLabel(int mode, boolean chinese) {
        return switch (mode) {
            case 1 -> chinese ? "开启" : "On";
            case 2 -> chinese ? "开启 + 增强" : "On + Boost";
            default -> chinese ? "关闭" : "Off";
        };
    }

    static String reflexBackendLabel(int backend, boolean chinese) {
        if (backend == 1) {
            return chinese ? "强制软件调度" : "Software";
        }
        return chinese ? "自动 (优先原生)" : "Auto (Native)";
    }

    static String lodEnabledLabel(int value, boolean chinese) {
        if (value == 1) {
            return chinese ? "开启（远视距 LOD）" : "On (Distant LOD)";
        }
        return chinese ? "关闭" : "Off";
    }

    static String lodDistanceLabel(int value, boolean chinese) {
        if (value >= Dx12Config.LOD_DISTANCE_MAX) {
            // 滑块拉到最大 = 不限制：渲染到几何预算允许的最远处
            return chinese ? "不限制" : "Unlimited";
        }
        return value + (chinese ? " 区块" : " chunks");
    }

    static String lodQualityLabel(int value, boolean chinese) {
        return switch (value) {
            case 0 -> chinese ? "低（4 区块合并）" : "Low (4-chunk merge)";
            case 2 -> chinese ? "高（每区块）" : "High (per-chunk)";
            default -> chinese ? "中（2 区块合并）" : "Medium (2-chunk merge)";
        };
    }

    static String dlssSrLabel(int value, boolean chinese) {
        if (value == 1) {
            return chinese ? "开启（DLSS 超分）" : "On (DLSS SR)";
        }
        return chinese ? "关闭" : "Off";
    }

    static String dlssQualityLabel(int value, boolean chinese) {
        return switch (value) {
            case 0 -> "DLAA";
            case 2 -> chinese ? "均衡" : "Balanced";
            case 3 -> chinese ? "性能" : "Performance";
            case 4 -> chinese ? "极致性能" : "Ultra Performance";
            case 5 -> chinese ? "自定义（渲染缩放）" : "Custom (Render Scale)";
            default -> chinese ? "质量" : "Quality";
        };
    }

    static String dlssPresetLabel(int value, boolean chinese) {
        return switch (value) {
            case 10 -> "J";
            case 11 -> "K";
            case 12 -> "L";
            case 13 -> "M";
            default -> chinese ? "默认" : "Default";
        };
    }

    static String dlssFgLabel(int value, boolean chinese) {
        if (value == 1) {
            return chinese ? "开启（DLSS 帧生成）" : "On (DLSS Frame Gen)";
        }
        return chinese ? "关闭" : "Off";
    }

    static String dlssFgFramesLabel(int value, boolean chinese) {
        return switch (value) {
            case 2 -> chinese ? "3x（2 张生成帧）" : "3x (2 generated)";
            case 3 -> chinese ? "4x（3 张生成帧）" : "4x (3 generated)";
            case 4 -> chinese ? "5x（4 张生成帧）" : "5x (4 generated)";
            case 5 -> chinese ? "6x（5 张生成帧）" : "6x (5 generated)";
            default -> chinese ? "2x（1 张生成帧）" : "2x (1 generated)";
        };
    }

    static String frameGenFramesLabel(int value, boolean chinese) {
        return switch (value) {
            case 2 -> chinese ? "3x（2 张生成帧）" : "3x (2 generated)";
            case 3 -> chinese ? "4x（3 张生成帧）" : "4x (3 generated)";
            case 4 -> chinese ? "5x（4 张生成帧）" : "5x (4 generated)";
            case 5 -> chinese ? "6x（5 张生成帧）" : "6x (5 generated)";
            default -> chinese ? "2x（1 张生成帧）" : "2x (1 generated)";
        };
    }

    static String xessSrLabel(int value, boolean chinese) {
        if (value == 1) {
            return chinese ? "开启（XeSS 超分）" : "On (XeSS SR)";
        }
        return chinese ? "关闭" : "Off";
    }

    static String xessQualityLabel(int value, boolean chinese) {
        return switch (value) {
            case 0 -> "AA";
            case 2 -> chinese ? "均衡" : "Balanced";
            case 3 -> chinese ? "性能" : "Performance";
            case 4 -> chinese ? "极致性能" : "Ultra Performance";
            default -> chinese ? "质量" : "Quality";
        };
    }

    static String upscaleModeLabel(int mode, boolean chinese) {
        return switch (mode) {
            case 1 -> chinese ? "CAS 锐化" : "CAS Sharpening";
            case 2 -> chinese ? "FSR 1.0 超分" : "FSR 1.0";
            default -> chinese ? "双线性" : "Bilinear";
        };
    }

    /** 帧生成开关文案：0 = 关闭，1 = 开启（自研帧间插值，非 DLSS-G）。 */
    static String frameGenLabel(int value, boolean chinese) {
        if (value == 1) {
            return chinese ? "开启（自研插帧）" : "On (Built-in)";
        }
        return chinese ? "关闭" : "Off";
    }
}
