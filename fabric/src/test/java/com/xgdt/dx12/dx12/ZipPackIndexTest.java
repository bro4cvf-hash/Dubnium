package com.xgdt.dx12.dx12;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ZipPackIndexTest {

    @TempDir
    Path tempDir;

    private Path createTestZip() throws IOException {
        Path zipPath = tempDir.resolve("pack.zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            // Deliberately out of alphabetical order with directories mixed in
            addDir(out, "assets/");
            addDir(out, "assets/minecraft/");
            addDir(out, "assets/minecraft/textures/");
            addFile(out, "assets/minecraft/textures/z_stone.png");
            addFile(out, "pack.mcmeta");
            addFile(out, "assets/minecraft/models/block/dirt.json");
            addFile(out, "assets/minecraft/textures/a_dirt.png");
            addFile(out, "assets/minecraft/textures/block/grass.png");
            addDir(out, "assets/other/");
            addFile(out, "assets/other/textures/icon.png");
            addFile(out, "assets/minecraft/textures/m_sand.png");
            addFile(out, "data/minecraft/tags/block/mineable.json");
        }
        return zipPath;
    }

    private static void addDir(ZipOutputStream out, String name) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.closeEntry();
    }

    private static void addFile(ZipOutputStream out, String name) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(name.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }

    private static String[] namesOf(ZipEntry[] entries) {
        return Arrays.stream(entries).map(ZipEntry::getName).toArray(String[]::new);
    }

    @Test
    void skipsDirectoriesAndPreservesZipOrderOnEmptyPrefix() throws IOException {
        Path zipPath = createTestZip();
        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            ZipPackIndex index = ZipPackIndex.build(zipFile);
            assertEquals(8, index.size());
            assertArrayEquals(
                    new String[]{
                            "assets/minecraft/textures/z_stone.png",
                            "pack.mcmeta",
                            "assets/minecraft/models/block/dirt.json",
                            "assets/minecraft/textures/a_dirt.png",
                            "assets/minecraft/textures/block/grass.png",
                            "assets/other/textures/icon.png",
                            "assets/minecraft/textures/m_sand.png",
                            "data/minecraft/tags/block/mineable.json"
                    },
                    namesOf(index.withPrefix(""))
            );
            assertArrayEquals(
                    namesOf(index.withPrefix("")),
                    namesOf(index.withPrefix(null))
            );
        }
    }

    @Test
    void matchesPrefixAndRestoresOriginalZipOrder() throws IOException {
        Path zipPath = createTestZip();
        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            ZipPackIndex index = ZipPackIndex.build(zipFile);
            assertArrayEquals(
                    new String[]{
                            "assets/minecraft/textures/z_stone.png",
                            "assets/minecraft/textures/a_dirt.png",
                            "assets/minecraft/textures/block/grass.png",
                            "assets/minecraft/textures/m_sand.png"
                    },
                    namesOf(index.withPrefix("assets/minecraft/textures/"))
            );
        }
    }

    @Test
    void returnsSingleAndMissingPrefixMatches() throws IOException {
        Path zipPath = createTestZip();
        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            ZipPackIndex index = ZipPackIndex.build(zipFile);
            assertArrayEquals(
                    new String[]{ "assets/other/textures/icon.png" },
                    namesOf(index.withPrefix("assets/other/"))
            );
            assertArrayEquals(
                    new String[0],
                    namesOf(index.withPrefix("assets/missing/"))
            );
            assertArrayEquals(
                    new String[0],
                    namesOf(index.withPrefix("zzz/"))
            );
            assertArrayEquals(
                    new String[0],
                    namesOf(index.withPrefix("aaa/"))
            );
        }
    }

    @Test
    void exactFileNamePrefixMatchesSingleEntry() throws IOException {
        Path zipPath = createTestZip();
        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            ZipPackIndex index = ZipPackIndex.build(zipFile);
            assertArrayEquals(
                    new String[]{ "pack.mcmeta" },
                    namesOf(index.withPrefix("pack.mcmeta"))
            );
        }
    }
}
