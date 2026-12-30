package com.xgdt.dx12.shaderpack;

import com.xgdt.dx12.dx12.IrisGbufferRuntime;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 扫描 {@code <game_dir>/shaderpacks/}，管理当前启用的 HLSL 光影包。
 *
 * <p>支持 {@code .zip} 与已解压目录两种形式（与 Iris 一致）。启用状态与
 * {@code option.*} 设置值保存在 {@code config/gl4dx12-shaderpacks.properties}。
 */
@Environment(EnvType.CLIENT)
public final class ShaderPackManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");
    private static final ShaderPackManager INSTANCE = new ShaderPackManager();

    private final Path directory;
    private final Path configPath;

    private final Properties config = new Properties();
    /** packId -> (optionName -> value)；未指定的选项使用 shaders.properties 中的默认值。 */
    private final Map<String, Map<String, Float>> overrides = new LinkedHashMap<>();

    private boolean enabled;
    private String activeId = "";
    private ShaderPack active;
    private boolean activeHasRaytracePass;
    private boolean activeHasIrisGbuffers;
    private String lastError = "";

    private ShaderPackManager() {
        this.directory = Path.of(System.getProperty("user.dir"), "shaderpacks");
        this.configPath = Path.of(System.getProperty("user.dir"),
            "config", "gl4dx12-shaderpacks.properties");
        loadConfig();
        if (this.enabled) {
            reload();
        }
    }

    public static ShaderPackManager getInstance() {
        return INSTANCE;
    }

    public Path directory() { return this.directory; }
    public boolean isEnabled() { return this.enabled && this.active != null; }

    public static final boolean GPU_ENGINES_WITH_RASTER_SHADERPACKS =
        Boolean.parseBoolean(System.getProperty("dx12.gpuEnginesWithRasterShaderpacks", "true"));

    /** 当前启用的光影包是否包含已启用的 raytrace pass（加载时缓存，零分配）。 */
    public boolean hasRaytracePass() { return this.enabled && this.active != null && this.activeHasRaytracePass; }

    /** 当前启用的光影包是否为带有 {@code gbuffers_*} 阶段的 Iris 包（加载时缓存，零分配）。 */
    public boolean hasActiveIrisGbuffers() { return this.enabled && this.active != null && this.activeHasIrisGbuffers; }

    /**
     * Returns {@code true} when GPU-driven engines may run under the current shaderpack state:
     * HLSL packs (e.g. StormBreak) and post-process-only Iris packs stay enabled, while raytrace
     * packs and active {@code gbuffers_*} Iris packs route world geometry through the pack runtime.
     */
    public boolean allowsRasterGpuEngines() {
        return !isEnabled()
            || (GPU_ENGINES_WITH_RASTER_SHADERPACKS
                && !hasRaytracePass()
                && !(this.activeHasIrisGbuffers && IrisGbufferRuntime.isOverrideEnabled()));
    }

    public void setEnabled(boolean enabled) {
        boolean prev = allowsRasterGpuEngines();
        this.enabled = enabled;
        saveConfig();
        if (enabled && this.active == null) reload();
        reloadChunksIfRestored(prev);
    }

    public ShaderPack activePack() { return this.active; }
    public String activeId() { return this.activeId; }
    public String lastError() { return this.lastError; }
    /** 当前启用的包；未启用或加载失败时返回 {@code null}。 */
    public ShaderPack activeIfEnabled() { return this.enabled ? this.active : null; }

    public void select(String id) {
        this.activeId = id == null ? "" : id;
        this.enabled = this.activeId.isEmpty() ? false : this.enabled;
        saveConfig();
        reload();
    }

    public void clearSelection() {
        boolean prev = allowsRasterGpuEngines();
        this.activeId = "";
        this.enabled = false;
        closeActive();
        saveConfig();
        reloadChunksIfRestored(prev);
    }

    /** 重新打开当前包（热重载：文件修改后调用）。 */
    public void reload() {
        boolean prev = allowsRasterGpuEngines();
        try {
            closeActive();
            this.lastError = "";
            if (this.activeId.isEmpty()) return;
            Path path = findById(this.activeId);
            if (path == null) {
                this.lastError = "光影包不存在: " + this.activeId;
                LOGGER.warn("[shaderpack] {}", this.lastError);
                return;
            }
            this.active = ShaderPack.open(path);
            this.activeHasRaytracePass = detectRaytracePass(this.active);
            this.activeHasIrisGbuffers = detectIrisGbuffers(this.active);
            LOGGER.info("[shaderpack] 已加载 {} ({} 个 pass) <- {}",
                this.active.displayName(), this.active.manifest().passes().size(), path.toAbsolutePath());
        } catch (IOException | RuntimeException e) {
            this.lastError = e.getMessage();
            LOGGER.error("[shaderpack] 加载失败: {}", this.activeId, e);
        } finally {
            reloadChunksIfRestored(prev);
        }
    }

    private void reloadChunksIfRestored(boolean prevAllowed) {
        if (prevAllowed || !allowsRasterGpuEngines()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.levelExtractor != null) mc.levelExtractor.allChanged();
    }

    private void closeActive() {
        if (this.active != null) { this.active.close(); this.active = null; }
        this.activeHasRaytracePass = false;
        this.activeHasIrisGbuffers = false;
    }

    private static boolean detectRaytracePass(ShaderPack pack) {
        for (ShaderPackManifest.Pass pass : pack.manifest().passes()) {
            if (pass.enabled() && pass.isRaytrace()) return true;
        }
        return false;
    }

    private static boolean detectIrisGbuffers(ShaderPack pack) {
        if (pack.isIris() && pack.irisData() != null && !pack.irisData().gbufferHlsl().isEmpty()) return true;
        for (ShaderPackManifest.Pass pass : pack.manifest().passes()) {
            if (pass.enabled() && pass.name() != null && pass.name().startsWith("gbuffers_")) return true;
        }
        return false;
    }

    private Path findById(String id) {
        for (PackEntry entry : list()) {
            if (entry.id().equalsIgnoreCase(id)) {
                return entry.path();
            }
        }
        return null;
    }

    /** 扫描 shaderpacks 目录（按显示名排序）；惰性检查元数据，不触发 GLSL/SPIR-V 编译。 */
    public List<PackEntry> list() {
        List<PackEntry> result = new ArrayList<>();
        if (!Files.isDirectory(this.directory)) {
            return result;
        }
        try (Stream<Path> stream = Files.list(this.directory)) {
            for (Path path : stream.toList()) {
                String fileName = path.getFileName().toString();
                boolean zip = fileName.toLowerCase(Locale.ROOT).endsWith(".zip");
                if (!Files.isDirectory(path) && !zip) {
                    continue;
                }
                String id = zip ? fileName.substring(0, fileName.length() - 4) : fileName;
                result.add(inspectEntry(path, id, zip));
            }
        } catch (IOException e) {
            LOGGER.warn("[shaderpack] 无法扫描 {}: {}", this.directory, e.getMessage());
        }
        result.sort(Comparator.comparing(PackEntry::name, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    private static PackEntry inspectEntry(Path path, String id, boolean zip) {
        try {
            if (zip) {
                try (ZipFile zf = new ZipFile(path.toFile())) {
                    var manifestEntry = zf.getEntry("shaders/pipeline.json");
                    if (manifestEntry != null) {
                        try (InputStream in = zf.getInputStream(manifestEntry)) {
                            String json = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                            int count = ShaderPackManifest.parse(json).passes().size();
                            return new PackEntry(id, id, "HLSL shaderpack", path, true, true, count);
                        }
                    }
                    boolean iris = zf.getEntry("shaders/final.fsh") != null
                        || zf.getEntry("shaders/world0/final.fsh") != null
                        || zf.getEntry("shaders/shaders.properties") != null
                        || zf.getEntry("shaders/composite.fsh") != null;
                    return new PackEntry(id, id,
                        iris ? "Iris GLSL pack" : "Missing shaders/pipeline.json",
                        path, true, iris, 0);
                }
            }
            Path manifest = path.resolve("shaders").resolve("pipeline.json");
            if (Files.isRegularFile(manifest)) {
                int count = ShaderPackManifest.parse(Files.readString(manifest)).passes().size();
                return new PackEntry(id, id, "HLSL shaderpack", path, false, true, count);
            }
            Path shaders = path.resolve("shaders");
            boolean iris = Files.isRegularFile(shaders.resolve("final.fsh"))
                || Files.isRegularFile(shaders.resolve("world0").resolve("final.fsh"))
                || Files.isRegularFile(shaders.resolve("shaders.properties"))
                || Files.isRegularFile(shaders.resolve("composite.fsh"));
            return new PackEntry(id, id,
                iris ? "Iris GLSL pack" : "Missing shaders/pipeline.json",
                path, false, iris, 0);
        } catch (IOException | RuntimeException e) {
            return new PackEntry(id, id,
                e.getMessage() == null ? "无效的光影包" : e.getMessage(),
                path, zip, false, 0);
        }
    }

    // ------------------------------------------------------------------
    // option.* 设置值
    // ------------------------------------------------------------------

    public float getSetting(String packId, String option, float fallback) {
        Map<String, Float> map = this.overrides.get(packId);
        if (map == null) {
            return fallback;
        }
        Float value = map.get(option.toUpperCase(Locale.ROOT));
        return value == null ? fallback : value;
    }

    public void setSetting(String packId, String option, float value) {
        this.overrides
            .computeIfAbsent(packId, ignored -> new LinkedHashMap<>())
            .put(option.toUpperCase(Locale.ROOT), value);
        saveConfig();
    }

    /** 当前包的所有设置项（默认值 + 用户覆盖值），按声明顺序。 */
    public List<ShaderPack.Setting> currentSettings() {
        ShaderPack pack = this.active;
        if (pack == null) {
            return List.of();
        }
        List<ShaderPack.Setting> result = new ArrayList<>();
        for (ShaderPack.Setting setting : pack.settings()) {
            float value = getSetting(pack.id(), setting.name(), setting.numericValue());
            result.add(new ShaderPack.Setting(setting.name(), value != 0.0f,
                setting.isBoolean(), value, setting.min(), setting.max(), setting.comment()));
        }
        return result;
    }

    /** 供 shader uniform 使用的设置值数组（最多 {@code max} 个，按声明顺序）。 */
    public float[] settingValues(int max) {
        List<ShaderPack.Setting> settings = currentSettings();
        float[] values = new float[max];
        for (int i = 0; i < max && i < settings.size(); i++) {
            values[i] = settings.get(i).numericValue();
        }
        return values;
    }

    // ------------------------------------------------------------------
    // 持久化
    // ------------------------------------------------------------------

    private void loadConfig() {
        if (!Files.isRegularFile(this.configPath)) {
            return;
        }
        try (InputStream in = Files.newInputStream(this.configPath)) {
            this.config.load(in);
        } catch (IOException e) {
            LOGGER.warn("[shaderpack] 读取配置失败: {}", e.getMessage());
        }
        this.enabled = Boolean.parseBoolean(this.config.getProperty("enabled", "false"));
        this.activeId = this.config.getProperty("active", "");
        String prefix = "option.";
        for (String key : this.config.stringPropertyNames()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            // option.<packId>.<OPTION>=<value>；packId 可能含 '.'，用最后一个 '.' 分隔。
            String rest = key.substring(prefix.length());
            int dot = rest.lastIndexOf('.');
            if (dot <= 0) {
                continue;
            }
            String packId = rest.substring(0, dot);
            String option = rest.substring(dot + 1).toUpperCase(Locale.ROOT);
            try {
                this.overrides
                    .computeIfAbsent(packId, ignored -> new LinkedHashMap<>())
                    .put(option, Float.parseFloat(this.config.getProperty(key)));
            } catch (NumberFormatException ignored) {
                // 忽略损坏的配置项。
            }
        }
    }

    private void saveConfig() {
        this.config.setProperty("enabled", Boolean.toString(this.enabled));
        this.config.setProperty("active", this.activeId);
        for (Map.Entry<String, Map<String, Float>> pack : this.overrides.entrySet()) {
            for (Map.Entry<String, Float> option : pack.getValue().entrySet()) {
                this.config.setProperty("option." + pack.getKey() + "." + option.getKey(),
                    Float.toString(option.getValue()));
            }
        }
        try {
            Files.createDirectories(this.configPath.getParent());
            try (OutputStream out = Files.newOutputStream(this.configPath)) {
                this.config.store(out, "gl4dx12 HLSL shaderpack configuration");
            }
        } catch (IOException e) {
            LOGGER.warn("[shaderpack] 保存配置失败: {}", e.getMessage());
        }
    }

    /** shaderpacks 目录中的一项。 */
    public record PackEntry(String id, String name, String description, Path path,
                            boolean zip, boolean valid, int passCount) {
    }
}
