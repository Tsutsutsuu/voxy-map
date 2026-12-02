package com.voxymap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pruning of the {@code voxymap-cache} directory.
 *
 * <p>Kept free of Minecraft types on purpose: this code deletes user data, so it has to be
 * exercisable by a plain {@code javac}/{@code java} run (see {@code tools/cache-prune-test}).</p>
 *
 * <p>One world owns one cache directory <em>per dimension</em>, because Voxy keeps a separate
 * RocksDB per world and dimension. A directory names the Voxy storage it was built from in
 * {@code meta.properties}, and every directory whose storage shares the same {@code <save>/voxy}
 * root belongs to the same world: the whole group is kept or deleted together, never a single
 * dimension of the world the player is currently in.</p>
 */
final class CachePrune {
    /** Metadata in a world cache directory: which Voxy storage it belongs to. */
    static final String META_FILE = "meta.properties";

    private CachePrune() {
    }

    /**
     * Keeps only the newest {@code keep} worlds and drops leftover {@code .tmp} files.
     *
     * @param cacheRoot       the {@code voxymap-cache} directory
     * @param currentWorldDir the world cache directory in use right now: neither it nor any other
     *                        dimension cache of the same save is deleted, even when that save is
     *                        older than the kept ones
     * @param keep            number of worlds to keep (besides the current one)
     * @return number of cache directories that were deleted
     */
    static int prune(Path cacheRoot, Path currentWorldDir, int keep) {
        int deleted = 0;
        try {
            if (cacheRoot == null || !Files.isDirectory(cacheRoot)) return 0;
            dropLegacyRootFiles(cacheRoot);
            List<Path> cacheDirs = new ArrayList<>();
            try (var stream = Files.list(cacheRoot)) {
                for (Path p : (Iterable<Path>) stream::iterator) {
                    if (Files.isDirectory(p)) cacheDirs.add(p);
                }
            }
            // group by save: the dimensions of one world share a group and live or die together
            Map<String, List<Path>> groups = new LinkedHashMap<>();
            for (Path cacheDirOfDimension : cacheDirs) {
                groups.computeIfAbsent(groupKey(cacheDirOfDimension),
                        k -> new ArrayList<>()).add(cacheDirOfDimension);
            }
            int max = Math.max(1, keep);
            if (groups.size() <= max) return 0;
            List<Map.Entry<String, List<Path>>> ordered = new ArrayList<>(groups.entrySet());
            ordered.sort((a, b) -> Long.compare(groupLastWrite(b.getValue()),
                    groupLastWrite(a.getValue())));
            String currentGroup = currentWorldDir == null ? null : groupKey(currentWorldDir);
            int kept = 0;
            for (Map.Entry<String, List<Path>> group : ordered) {
                if (currentGroup != null && currentGroup.equals(group.getKey())) continue;
                if (kept < max) {
                    kept++;
                    continue;
                }
                for (Path cacheDirOfDimension : group.getValue()) {
                    deleteTree(cacheDirOfDimension);
                    deleted++;
                }
            }
        } catch (Throwable ignored) {
        }
        return deleted;
    }

    /** The old flat layout kept {@code .vxm}/{@code .vxc}/{@code .state} in the cache root. */
    private static void dropLegacyRootFiles(Path cacheRoot) {
        try (var stream = Files.list(cacheRoot)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString();
                if (name.endsWith(".vxm") || name.endsWith(".vxc") || name.endsWith(".vxi")
                        || name.endsWith(".state") || name.endsWith(".tmp")) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Group key of one dimension cache directory: the save's {@code voxy} root when the metadata is
     * present (the storage's grandparent), otherwise the directory itself, so caches written before
     * this metadata existed are still pruned by age as single directories.
     */
    static String groupKey(Path cacheDirOfDimension) {
        String storage = readMetaStorage(cacheDirOfDimension);
        if (storage != null) {
            try {
                Path st = Path.of(storage);
                Path root = st.getParent() == null ? null : st.getParent().getParent();
                if (root != null) return "save:" + root.toAbsolutePath().normalize();
            } catch (Throwable ignored) {
            }
        }
        Path name = cacheDirOfDimension.getFileName();
        return "dir:" + (name == null ? cacheDirOfDimension : name);
    }

    /** The {@code storage=} value of a cache directory's {@code meta.properties}, or null. */
    static String readMetaStorage(Path cacheDirOfDimension) {
        try {
            Path f = cacheDirOfDimension.resolve(META_FILE);
            if (!Files.isRegularFile(f)) return null;
            for (String line : Files.readAllLines(f)) {
                int eq = line.indexOf('=');
                if (eq > 0 && line.substring(0, eq).trim().equals("storage")) {
                    String value = line.substring(eq + 1).trim();
                    return value.isEmpty() ? null : value;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static void writeMetaFile(Path cacheDirOfDimension, Path storage) {
        try {
            Files.createDirectories(cacheDirOfDimension);
            Files.writeString(cacheDirOfDimension.resolve(META_FILE),
                    "storage=" + storage.toAbsolutePath().normalize() + "\n");
        } catch (Throwable ignored) {
        }
    }

    /** Newest write across every dimension cache of one world. */
    private static long groupLastWrite(List<Path> cacheDirs) {
        long newest = 0L;
        for (Path p : cacheDirs) newest = Math.max(newest, lastWrite(p));
        return newest;
    }

    /** Newest known write time of a world cache: legacy .vxm, the UI state file, or its tile dir. */
    static long lastWrite(Path worldDir) {
        long newest = 0L;
        for (String name : new String[]{"map.vxm", "color.vxc", "state.properties"}) {
            try {
                Path f = worldDir.resolve(name);
                if (Files.isRegularFile(f)) {
                    newest = Math.max(newest, Files.getLastModifiedTime(f).toMillis());
                }
            } catch (Exception ignored) {
            }
        }
        try {
            Path tiles = worldDir.resolve("tiles");
            if (Files.isDirectory(tiles)) {
                newest = Math.max(newest, Files.getLastModifiedTime(tiles).toMillis());
            }
        } catch (Exception ignored) {
        }
        if (newest == 0L) {
            try {
                newest = Files.getLastModifiedTime(worldDir).toMillis();
            } catch (Exception ignored) {
            }
        }
        return newest;
    }

    static void deleteTree(Path dir) {
        try (var stream = Files.walk(dir)) {
            List<Path> all = new ArrayList<>();
            for (Path p : (Iterable<Path>) stream::iterator) all.add(p);
            for (int i = all.size() - 1; i >= 0; i--) {
                try {
                    Files.deleteIfExists(all.get(i));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }
}
