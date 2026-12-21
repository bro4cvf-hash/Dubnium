package com.xgdt.dx12.lod;

import com.xgdt.dx12.config.Dx12Config;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;

/**
 * {@link LodRegionCache} 的持久化体素/列 KV 存储生命周期与命中统计管理器。
 */
final class LodRegionStoreManager {

    private final AtomicLong statVoxelStoreHit = new AtomicLong();
    private final AtomicLong statVoxelStoreMiss = new AtomicLong();
    private final AtomicLong statColumnStoreHit = new AtomicLong();
    private final AtomicLong statColumnStoreMiss = new AtomicLong();

    private volatile LodSectionStore store;
    private volatile LodSectionStore columnStore;
    private volatile Path storeDir;

    void openStore(Path saveRoot, Identifier dimensionId, Path regionDir, Logger logger) {
        closeStore(logger);
        this.statVoxelStoreHit.set(0);
        this.statVoxelStoreMiss.set(0);
        this.statColumnStoreHit.set(0);
        this.statColumnStoreMiss.set(0);
        Path base = saveRoot.resolve("gl4dx12_lod")
            .resolve(dimensionId.getNamespace())
            .resolve(dimensionId.getPath());
        Path dir = base.resolve("voxel");
        this.storeDir = dir;
        if (Dx12Config.getInstance().getLodCache() == 0) {
            return;
        }
        Path parent = regionDir.getParent();
        Path legacyBase = parent == null ? regionDir : parent;
        migrateLegacyStore(legacyBase.resolve("gl4dx12_lod"), dir, logger);
        try {
            this.store = LodSectionStore.open(dir);
            logger.info("[lod] Section store opened: {} ({} entries, {} KB)",
                dir, this.store.entryCount(), this.store.sizeBytes() / 1024);
        } catch (Throwable t) {
            this.store = null;
            logger.warn("[lod] Failed to open section store {}: {}", dir, t.toString());
        }
        Path columnDir = base.resolve("columns");
        migrateLegacyStore(legacyBase.resolve("gl4dx12_lod_columns"), columnDir, logger);
        try {
            this.columnStore = LodSectionStore.open(columnDir);
            logger.info("[lod] Column store opened: {} ({} entries, {} KB)",
                columnDir, this.columnStore.entryCount(), this.columnStore.sizeBytes() / 1024);
        } catch (Throwable t) {
            this.columnStore = null;
            logger.warn("[lod] Failed to open column store {}: {}", columnDir, t.toString());
        }
    }

    void closeStore(Logger logger) {
        LodSectionStore current = this.store;
        this.store = null;
        if (current != null) {
            try {
                current.flush();
                logger.info("[lod] Section store closed: {} entries, {} KB",
                    current.entryCount(), current.sizeBytes() / 1024);
                current.close();
            } catch (Throwable ignored) {
            }
        }
        LodSectionStore columns = this.columnStore;
        this.columnStore = null;
        if (columns != null) {
            try {
                columns.flush();
                logger.info("[lod] Column store closed: {} entries, {} KB",
                    columns.entryCount(), columns.sizeBytes() / 1024);
                columns.close();
            } catch (Throwable ignored) {
            }
        }
    }

    void reset(Logger logger) {
        closeStore(logger);
        this.storeDir = null;
    }

    void remove(long key) {
        if (this.store != null) {
            this.store.remove(key);
        }
        if (this.columnStore != null) {
            this.columnStore.remove(key);
        }
    }

    LodSectionStore voxelStore() {
        return this.store;
    }

    LodSectionStore columnStore() {
        return this.columnStore;
    }

    void recordVoxelHit() { this.statVoxelStoreHit.incrementAndGet(); }
    void recordVoxelMiss() { this.statVoxelStoreMiss.incrementAndGet(); }
    void recordColumnHit() { this.statColumnStoreHit.incrementAndGet(); }
    void recordColumnMiss() { this.statColumnStoreMiss.incrementAndGet(); }

    String storeStats() {
        return "体素[命中=" + this.statVoxelStoreHit.get()
            + " 未命中=" + this.statVoxelStoreMiss.get() + "]"
            + " 列[命中=" + this.statColumnStoreHit.get()
            + " 未命中=" + this.statColumnStoreMiss.get() + "]";
    }

    private static void migrateLegacyStore(Path legacy, Path target, Logger logger) {
        if (legacy == null || target == null || legacy.equals(target)) {
            return;
        }
        try {
            if (!Files.isDirectory(legacy)) {
                return;
            }
            if (Files.isDirectory(target)) {
                try (var entries = Files.list(target)) {
                    if (entries.findAny().isPresent()) {
                        return;
                    }
                }
            }
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            if (Files.exists(target)) {
                Files.delete(target);
            }
            Files.move(legacy, target);
            logger.info("[lod] Migrated legacy store: {} -> {}", legacy, target);
        } catch (Throwable t) {
            logger.warn("[lod] Failed to migrate legacy store {} -> {}: {}",
                legacy, target, t.toString());
        }
    }
}
