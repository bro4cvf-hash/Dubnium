package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.ZipPackIndex;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.FilePackResources;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.IoSupplier;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Replaces the full zip central-directory scan in {@link FilePackResources#listResources}
 * with a cached binary-searched prefix lookup via {@link ZipPackIndex}.
 *
 * <p>Preserves exact original zip entry order, directory filtering, {@link Identifier#tryBuild}
 * validation, and invalid-path logging. Gated by {@link Dx12Config#isZipPackIndex()}.
 */
@Mixin(FilePackResources.class)
public abstract class ZipPackIndexMixin {

    @Shadow
    @Final
    private static Logger LOGGER;

    @Inject(
        method = "listResources",
        at = @At(
            value = "INVOKE",
            target = "Ljava/util/Enumeration;hasMoreElements()Z",
            ordinal = 0
        ),
        cancellable = true,
        locals = LocalCapture.CAPTURE_FAILHARD,
        remap = false
    )
    private void dx12$listResourcesIndexed(
        PackType packType,
        String namespace,
        String path,
        PackResources.ResourceOutput resourceOutput,
        CallbackInfo ci,
        ZipFile zipFile,
        Enumeration<? extends ZipEntry> ignoredEntries,
        String rootPrefix,
        String dirPrefix
    ) {
        if (!Dx12Config.getInstance().isZipPackIndex()) {
            return;
        }

        ZipEntry[] matches = ZipPackIndex.getOrBuild(zipFile).withPrefix(dirPrefix);
        int rootLen = rootPrefix.length();
        for (ZipEntry entry : matches) {
            String relativePath = entry.getName().substring(rootLen);
            Identifier id = Identifier.tryBuild(namespace, relativePath);
            if (id != null) {
                resourceOutput.accept(id, IoSupplier.create(zipFile, entry));
            } else {
                LOGGER.warn("Invalid path in datapack: {}:{}, ignoring", namespace, relativePath);
            }
        }
        ci.cancel();
    }
}
