package com.xgdt.dx12.dx12;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Per-{@link ZipFile} prefix index for fast {@code FilePackResources#listResources} lookups.
 *
 * <p>Avoids O(N) full zip central-directory scans on every resource listing by indexing
 * non-directory entries once, sorting their names lexicographically alongside original entry
 * ordinals, and serving {@link #withPrefix(String)} via {@link Arrays#binarySearch}. Matched
 * ordinals are re-sorted so returned entries preserve exact original zip order.
 *
 * <p>Note: values must never strongly reference the {@link ZipFile} key so {@link WeakHashMap}
 * can reclaim entries once a pack zip is closed and garbage-collected.
 */
public final class ZipPackIndex {

    private static final ZipEntry[] EMPTY_ENTRIES = new ZipEntry[0];
    private static final String[] EMPTY_NAMES = new String[0];
    private static final int[] EMPTY_ORDINALS = new int[0];

    private static final Map<ZipFile, ZipPackIndex> CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final ZipEntry[] entries;
    private final String[] sortedNames;
    private final int[] ordinals;

    private ZipPackIndex(ZipEntry[] entries, String[] sortedNames, int[] ordinals) {
        this.entries = entries;
        this.sortedNames = sortedNames;
        this.ordinals = ordinals;
    }

    /**
     * Returns the cached index for {@code zipFile}, building it on first access.
     */
    public static ZipPackIndex getOrBuild(ZipFile zipFile) {
        ZipPackIndex existing = CACHE.get(zipFile);
        if (existing != null) {
            return existing;
        }
        ZipPackIndex built = build(zipFile);
        synchronized (CACHE) {
            ZipPackIndex raced = CACHE.get(zipFile);
            if (raced != null) {
                return raced;
            }
            CACHE.put(zipFile, built);
            return built;
        }
    }

    /**
     * Builds a fresh index for {@code zipFile} without inserting into the global cache.
     */
    public static ZipPackIndex build(ZipFile zipFile) {
        List<ZipEntry> entryList = new ArrayList<>();
        List<String> nameList = new ArrayList<>();

        Enumeration<? extends ZipEntry> enumeration = zipFile.entries();
        while (enumeration.hasMoreElements()) {
            ZipEntry entry = enumeration.nextElement();
            if (entry.isDirectory()) {
                continue;
            }
            entryList.add(entry);
            nameList.add(entry.getName());
        }

        int count = entryList.size();
        if (count == 0) {
            return new ZipPackIndex(EMPTY_ENTRIES, EMPTY_NAMES, EMPTY_ORDINALS);
        }

        ZipEntry[] entries = entryList.toArray(new ZipEntry[count]);
        Integer[] boxedOrder = new Integer[count];
        for (int i = 0; i < count; i++) {
            boxedOrder[i] = i;
        }
        final String[] rawNames = nameList.toArray(new String[count]);
        Arrays.sort(boxedOrder, (a, b) -> rawNames[a].compareTo(rawNames[b]));

        String[] sortedNames = new String[count];
        int[] ordinals = new int[count];
        for (int i = 0; i < count; i++) {
            int ord = boxedOrder[i];
            ordinals[i] = ord;
            sortedNames[i] = rawNames[ord];
        }

        return new ZipPackIndex(entries, sortedNames, ordinals);
    }

    /**
     * Returns all non-directory entries whose names start with {@code prefix},
     * ordered by their original position in the zip file.
     */
    public ZipEntry[] withPrefix(String prefix) {
        if (entries.length == 0) {
            return EMPTY_ENTRIES;
        }
        if (prefix == null || prefix.isEmpty()) {
            return entries.clone();
        }

        int pos = Arrays.binarySearch(sortedNames, prefix);
        if (pos < 0) {
            pos = -pos - 1;
        }

        int end = pos;
        while (end < sortedNames.length && sortedNames[end].startsWith(prefix)) {
            end++;
        }

        int matchCount = end - pos;
        if (matchCount == 0) {
            return EMPTY_ENTRIES;
        }
        if (matchCount == 1) {
            return new ZipEntry[]{ entries[ordinals[pos]] };
        }

        int[] matched = new int[matchCount];
        System.arraycopy(ordinals, pos, matched, 0, matchCount);
        Arrays.sort(matched);

        ZipEntry[] result = new ZipEntry[matchCount];
        for (int i = 0; i < matchCount; i++) {
            result[i] = entries[matched[i]];
        }
        return result;
    }

    /**
     * Total number of indexed non-directory entries.
     */
    public int size() {
        return entries.length;
    }

    /**
     * Removes the cached index for {@code zipFile}, if present.
     */
    public static void evict(ZipFile zipFile) {
        CACHE.remove(zipFile);
    }
}
