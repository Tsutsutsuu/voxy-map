package com.voxymap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Standalone test for {@link CachePrune} (no Minecraft, no JUnit).
 *
 * <pre>
 * javac -d tools/cache-prune-test/out ^
 *       stonecutter/src/main/java/com/voxymap/CachePrune.java ^
 *       tools/cache-prune-test/CachePruneTest.java
 * java -cp tools/cache-prune-test/out com.voxymap.CachePruneTest
 * </pre>
 *
 * Exits 0 on success, 1 on the first failed expectation. The scenario is the one that motivated the
 * grouping: two saves with several dimension caches each, and a pre-0.6.3 directory with no
 * metadata. Deleting a single dimension cache while its save is the one being played is the bug
 * this code exists to prevent, so it is asserted explicitly.
 */
public final class CachePruneTest {
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("voxymap-cacheprune-");
        try {
            scenarioGroupsBySaveAndProtectsTheCurrentOne(root);
            scenarioNothingDeletedWhenUnderTheLimit(root.resolve("under"));
            scenarioUntaggedDirectoriesStaySeparate(root.resolve("untagged"));
            scenarioLegacyRootFilesAreDropped(root.resolve("legacy"));
            scenarioDeleteTreeRemovesNestedContent(root.resolve("tree"));
        } finally {
            deleteTree(root);
        }
        System.out.println("checks=" + checks + " failures=" + failures.size());
        for (String f : failures) System.out.println("FAIL " + f);
        if (!failures.isEmpty()) System.exit(1);
        System.out.println("OK");
    }

    /**
     * Save A has three dimension caches (overworld/nether/end), save B has one, and there is one
     * untagged directory from an older version. With {@code keep=1} the whole of save A must
     * survive (it is being played), and only the newest of {B, legacy} may remain.
     */
    private static void scenarioGroupsBySaveAndProtectsTheCurrentOne(Path root) throws IOException {
        Path cache = root.resolve("cache");
        Path voxyA = root.resolve("saves").resolve("A").resolve("voxy");
        Path voxyB = root.resolve("saves").resolve("B").resolve("voxy");

        Path aOw = cacheDirFor(cache, voxyA, "aaaaaaaa");
        Path aNether = cacheDirFor(cache, voxyA, "bbbbbbbb");
        Path aEnd = cacheDirFor(cache, voxyA, "cccccccc");
        Path bOw = cacheDirFor(cache, voxyB, "dddddddd");
        Path legacy = cache.resolve("eeeeeeee");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("state.properties"), "style=blocks\n");

        // save A is the OLDEST, save B is newer, the untagged directory is older than B
        touch(aOw.resolve("state.properties"), 1_000_000L);
        touch(aNether.resolve("state.properties"), 1_100_000L);
        touch(aEnd.resolve("state.properties"), 1_200_000L);
        touch(bOw.resolve("state.properties"), 3_000_000L);
        touch(legacy.resolve("state.properties"), 2_000_000L);

        // the player is standing in save A's overworld
        int deleted = CachePrune.prune(cache, aOw, 1);

        // keep=1 leaves the current save plus one other world: save B survives, the untagged
        // directory is the single directory that gets deleted
        check("untagged group deleted", deleted == 1, "deleted=" + deleted);
        check("save A overworld kept", Files.isDirectory(aOw), aOw.toString());
        check("save A nether kept", Files.isDirectory(aNether), aNether.toString());
        check("save A end kept", Files.isDirectory(aEnd), aEnd.toString());
        check("save B kept (newer than legacy)", Files.isDirectory(bOw), bOw.toString());
        check("untagged directory pruned", !Files.isDirectory(legacy), legacy.toString());
    }

    /** Fewer groups than the keep limit: nothing is deleted, even when a group is the oldest. */
    private static void scenarioNothingDeletedWhenUnderTheLimit(Path root) throws IOException {
        Path cache = root.resolve("cache");
        Path voxy = root.resolve("saves").resolve("A").resolve("voxy");
        Path ow = cacheDirFor(cache, voxy, "aaaaaaaa");
        Path nether = cacheDirFor(cache, voxy, "bbbbbbbb");
        touch(ow.resolve("state.properties"), 1_000_000L);
        touch(nether.resolve("state.properties"), 2_000_000L);

        int deleted = CachePrune.prune(cache, ow, 5);

        check("no deletion under the limit", deleted == 0, "deleted=" + deleted);
        check("overworld still there", Files.isDirectory(ow), ow.toString());
        check("nether still there", Files.isDirectory(nether), nether.toString());
    }

    /** Without metadata a directory is its own group, so old caches are still pruned by age. */
    private static void scenarioUntaggedDirectoriesStaySeparate(Path root) throws IOException {
        Path cache = root.resolve("cache");
        Path newest = cache.resolve("11111111");
        Path middle = cache.resolve("22222222");
        Path oldest = cache.resolve("33333333");
        for (Path p : List.of(newest, middle, oldest)) {
            Files.createDirectories(p);
            Files.writeString(p.resolve("state.properties"), "style=blocks\n");
        }
        touch(newest.resolve("state.properties"), 5_000_000L);
        touch(middle.resolve("state.properties"), 3_000_000L);
        touch(oldest.resolve("state.properties"), 1_000_000L);

        check("untagged key is the directory", CachePrune.groupKey(newest).equals("dir:11111111"),
                CachePrune.groupKey(newest));

        int deleted = CachePrune.prune(cache, newest, 1);

        check("oldest untagged directory pruned", deleted == 1, "deleted=" + deleted);
        check("current untagged directory kept", Files.isDirectory(newest), newest.toString());
        check("second untagged directory kept", Files.isDirectory(middle), middle.toString());
        check("oldest untagged directory gone", !Files.isDirectory(oldest), oldest.toString());
    }

    /** The old flat layout left .vxm/.vxc/.state files in the cache root; they are removed. */
    private static void scenarioLegacyRootFilesAreDropped(Path root) throws IOException {
        Path cache = root.resolve("cache");
        Files.createDirectories(cache);
        Path stray1 = Files.writeString(cache.resolve("map.vxm"), "x");
        Path stray2 = Files.writeString(cache.resolve("color.vxc.tmp"), "x");
        Path kept = Files.writeString(cache.resolve("notes.txt"), "x");

        CachePrune.prune(cache, null, 5);

        check("legacy map.vxm removed", !Files.exists(stray1), stray1.toString());
        check("stray .tmp removed", !Files.exists(stray2), stray2.toString());
        check("unrelated file kept", Files.exists(kept), kept.toString());
    }

    private static void scenarioDeleteTreeRemovesNestedContent(Path root) throws IOException {
        Path dir = root.resolve("nested").resolve("tiles").resolve("pb4");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("0_0.vxt"), "x");
        CachePrune.deleteTree(root.resolve("nested"));
        check("nested tree removed", !Files.exists(root.resolve("nested")), dir.toString());
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Creates {@code <cache>/<worldId>} with a {@code storage} directory and the metadata that names
     * it, mimicking what MapData writes before pruning.
     */
    private static Path cacheDirFor(Path cache, Path voxyRoot, String worldId) throws IOException {
        Path storage = voxyRoot.resolve(worldId).resolve("storage");
        Files.createDirectories(storage);
        Path cacheDir = cache.resolve(worldId);
        Files.createDirectories(cacheDir);
        // a state file makes lastWrite() meaningful without touching tile directories
        Files.writeString(cacheDir.resolve("state.properties"), "style=blocks\n");
        CachePrune.writeMetaFile(cacheDir, storage);
        return cacheDir;
    }

    private static void touch(Path file, long millis) throws IOException {
        Files.setLastModifiedTime(file, FileTime.fromMillis(millis));
    }

    private static void check(String what, boolean ok, String detail) {
        checks++;
        if (!ok) failures.add(what + " (" + detail + ")");
    }

    private static void deleteTree(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
