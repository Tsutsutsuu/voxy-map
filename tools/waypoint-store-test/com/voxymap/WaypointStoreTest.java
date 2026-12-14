package com.voxymap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Standalone test for {@link BuiltinWaypoints} (no Minecraft, no JUnit).
 *
 * <pre>
 * javac -cp gson.jar -d tools/waypoint-store-test/out ^
 *       stonecutter/src/main/java/com/voxymap/BuiltinWaypoints.java ^
 *       tools/waypoint-store-test/com/voxymap/WaypointStoreTest.java
 * java -cp "gson.jar;tools/waypoint-store-test/out" com.voxymap.WaypointStoreTest
 * </pre>
 */
public final class WaypointStoreTest {
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("voxymap-waypoints-");
        try {
            scenarioCrudAndReload(root.resolve("crud"));
            scenarioKeyIsolationAndSafeDirName(root.resolve("keys"));
            scenarioCorruptFileIsNeverOverwritten(root.resolve("corrupt"));
            scenarioParseValidationAndUnicode(root.resolve("parse"));
            scenarioParsingCapsAndInitials();
            scenarioNoActiveBook();
        } finally {
            deleteTree(root);
        }
        System.out.println("checks=" + checks + " failures=" + failures.size());
        for (String f : failures) System.out.println("FAIL " + f);
        if (!failures.isEmpty()) System.exit(1);
        System.out.println("OK");
    }

    private static void scenarioCrudAndReload(Path gameDir) throws Exception {
        BuiltinWaypoints.resetForTests();
        check("activate", BuiltinWaypoints.activate(gameDir, "saveA-dim0"));
        check("empty initially", BuiltinWaypoints.all().isEmpty());
        BuiltinWaypoints.Entry home = BuiltinWaypoints.add("Home Base", 10, 64, -20, 0xFF5555, true);
        check("add returns entry", home != null);
        check("one entry", BuiltinWaypoints.all().size() == 1);
        check("initials", "HB".equals(home.initials()));
        BuiltinWaypoints.Entry second = BuiltinWaypoints.add("  Mine\n entrance  ", -128, 32, 512, 0x55FF55, false);
        check("second add", second != null && "Mine entrance".equals(second.name));
        Path file = gameDir.resolve("voxymap-waypoints").resolve("saveA-dim0").resolve("waypoints.json");
        check("file exists", Files.isRegularFile(file));
        check("json has version", Files.readString(file).contains("\"version\": 1"));
        check("update", BuiltinWaypoints.update(home.id, "Home Sweet Home", 11, 65, -21, 0x55FFFF, true));
        check("updated value", "Home Sweet Home".equals(BuiltinWaypoints.find(home.id).name)
                && BuiltinWaypoints.find(home.id).x == 11 && BuiltinWaypoints.find(home.id).color == 0x55FFFF);
        check("invisible kept", BuiltinWaypoints.find(second.id) != null
                && !BuiltinWaypoints.find(second.id).visible);
        check("remove", BuiltinWaypoints.remove(second.id));
        check("one left", BuiltinWaypoints.all().size() == 1);
        check("backup created", Files.isRegularFile(file.resolveSibling("waypoints.json.bak")));
        check("reject bad coords", BuiltinWaypoints.update(home.id, "x", 30_000_001, 64, 0, 0xFF5555, true)
                == false && "coords".equals(BuiltinWaypoints.lastErrorKey()));
        check("reject empty name", BuiltinWaypoints.add(" \n\t ", 0, 64, 0, 0xFF5555, true) == null
                && "name".equals(BuiltinWaypoints.lastErrorKey()));
        // simulate a new session / game restart: the on-disk file is reloaded
        BuiltinWaypoints.resetForTests();
        check("re-activate", BuiltinWaypoints.activate(gameDir, "saveA-dim0"));
        check("persisted after reset", BuiltinWaypoints.all().size() == 1
                && "Home Sweet Home".equals(BuiltinWaypoints.all().get(0).name)
                && BuiltinWaypoints.all().get(0).y == 65);
        check("unicode name accepted", BuiltinWaypoints.add("家 🏠", 1, 2, 3, 0xFFFFFF, true) != null);
        BuiltinWaypoints.Entry custom = BuiltinWaypoints.add("Custom colour", 4, 5, 6, 0x123456, true);
        check("custom colour preserved verbatim", custom != null && custom.color == 0x123456);
        BuiltinWaypoints.resetForTests();
        BuiltinWaypoints.activate(gameDir, "saveA-dim0");
        check("unicode persisted", BuiltinWaypoints.all().stream().anyMatch(e -> "家 🏠".equals(e.name)));
        check("custom colour persisted", BuiltinWaypoints.all().stream().anyMatch(e -> e.color == 0x123456));
    }

    private static void scenarioKeyIsolationAndSafeDirName(Path gameDir) throws Exception {
        BuiltinWaypoints.resetForTests();
        check("activate alpha", BuiltinWaypoints.activate(gameDir, "alpha"));
        check("add alpha", BuiltinWaypoints.add("Alpha", 1, 64, 2, 0xFF5555, true) != null);
        check("activate beta", BuiltinWaypoints.activate(gameDir, "beta"));
        check("beta empty", BuiltinWaypoints.all().isEmpty());
        check("add beta", BuiltinWaypoints.add("Beta", 3, 64, 4, 0xFF5555, true) != null);
        check("activate alpha again", BuiltinWaypoints.activate(gameDir, "alpha"));
        check("alpha intact", BuiltinWaypoints.all().size() == 1 && "Alpha".equals(BuiltinWaypoints.all().get(0).name));
        String evil = BuiltinWaypoints.dirNameForKey("../../evil:path");
        check("unsafe key hashed", evil != null && evil.startsWith("id-") && !evil.contains("/") && !evil.contains(".."));
        BuiltinWaypoints.resetForTests();
        check("activate unsafe key", BuiltinWaypoints.activate(gameDir, "../../evil:path"));
        Path base = gameDir.resolve("voxymap-waypoints").toAbsolutePath().normalize();
        Path file = gameDir.resolve("voxymap-waypoints").resolve(evil).resolve("waypoints.json").toAbsolutePath().normalize();
        check("stays inside base", file.startsWith(base));
        check("add under hashed key", BuiltinWaypoints.add("Safe", 0, 64, 0, 0xFF5555, true) != null);
        check("activate null clears", !BuiltinWaypoints.activate(gameDir, null) && BuiltinWaypoints.all().isEmpty());
    }

    private static void scenarioCorruptFileIsNeverOverwritten(Path gameDir) throws Exception {
        Path file = gameDir.resolve("voxymap-waypoints").resolve("broken").resolve("waypoints.json");
        Files.createDirectories(file.getParent());
        String broken = "{\"version\":1,\"waypoints\":[{\"name\":\"oops\"";
        Files.writeString(file, broken, StandardCharsets.UTF_8);
        BuiltinWaypoints.resetForTests();
        check("activate broken", BuiltinWaypoints.activate(gameDir, "broken"));
        check("marked corrupt", BuiltinWaypoints.activeFileCorrupt() && BuiltinWaypoints.all().isEmpty());
        check("add refused", BuiltinWaypoints.add("New", 0, 64, 0, 0xFF5555, true) == null);
        check("error corrupt", "corrupt".equals(BuiltinWaypoints.lastErrorKey()));
        check("original untouched", broken.equals(Files.readString(file, StandardCharsets.UTF_8)));
        String future = "{\"version\":99,\"waypoints\":[]}";
        Files.writeString(file, future, StandardCharsets.UTF_8);
        BuiltinWaypoints.resetForTests();
        check("future schema corrupt", BuiltinWaypoints.activate(gameDir, "broken") && BuiltinWaypoints.activeFileCorrupt());
        check("future not overwritten", BuiltinWaypoints.add("New", 0, 64, 0, 0xFF5555, true) == null
                && future.equals(Files.readString(file, StandardCharsets.UTF_8)));
        // empty file counts as corrupt instead of silently resetting the user's file
        Files.writeString(file, "   ", StandardCharsets.UTF_8);
        BuiltinWaypoints.resetForTests();
        check("blank file corrupt", BuiltinWaypoints.activate(gameDir, "broken") && BuiltinWaypoints.activeFileCorrupt());
        // After the user fixes the file, reopening the manager retries the read and unlocks writes.
        Files.writeString(file, "{\"version\":1,\"waypoints\":[]}", StandardCharsets.UTF_8);
        BuiltinWaypoints.reloadIfCorrupt();
        check("reload after fix clears corrupt", !BuiltinWaypoints.activeFileCorrupt());
        check("add works after fix", BuiltinWaypoints.add("Recovered", 1, 64, 1, 0xFF5555, true) != null);
    }

    private static void scenarioParseValidationAndUnicode(Path gameDir) throws Exception {
        String json = "{\"version\":1,\"waypoints\":["
                + "{\"id\":\"a\",\"name\":\"Good \\\"quoted\\\"\",\"x\":1,\"y\":64,\"z\":-2,\"color\":16724787,\"visible\":true},"
                + "{\"id\":\"a\",\"name\":\"Duplicate id\",\"x\":2,\"y\":64,\"z\":3,\"color\":1},"
                + "{\"name\":\"Missing id\",\"x\":4,\"y\":65,\"z\":5,\"color\":255},"
                + "{\"id\":\"badcoord\",\"name\":\"Bad coords\",\"x\":999999999,\"y\":64,\"z\":0},"
                + "{\"id\":\"noname\",\"name\":\" \\n \",\"x\":0,\"y\":64,\"z\":0},"
                + "{\"id\":\"noy\",\"name\":\"No y\",\"x\":0,\"z\":0},"
                + "{\"id\":\"defaultvis\",\"name\":\"Default visible\",\"x\":-30000000,\"y\":-1000000,\"z\":30000000,\"color\":123}"
                + "]}";
        List<BuiltinWaypoints.Entry> parsed = BuiltinWaypoints.parseJson(json);
        check("parsed valid entries", parsed.size() == 4);
        check("quoted name kept", parsed.get(0).name.equals("Good \"quoted\""));
        check("ids unique after duplicate", parsed.get(0).id.equals("a") && !parsed.get(1).id.equals("a")
                && !parsed.get(1).id.isEmpty());
        check("missing id generated", !parsed.get(2).id.isEmpty());
        check("visible defaults true", parsed.get(3).visible);
        String round = BuiltinWaypoints.toJson(parsed);
        List<BuiltinWaypoints.Entry> again = BuiltinWaypoints.parseJson(round);
        check("roundtrip size", again.size() == parsed.size());
        check("roundtrip values", again.get(0).name.equals(parsed.get(0).name)
                && again.get(3).x == -30000000 && again.get(3).z == 30000000 && again.get(3).y == -1000000);
        boolean malformedRejected = false;
        try {
            BuiltinWaypoints.parseJson("[]");
        } catch (RuntimeException ex) {
            malformedRejected = true;
        }
        check("array root rejected", malformedRejected);
        boolean futureRejected = false;
        try {
            BuiltinWaypoints.parseJson("{\"version\":2,\"waypoints\":[]}");
        } catch (RuntimeException ex) {
            futureRejected = true;
        }
        check("future schema parse rejected", futureRejected);
        check("coord bounds", BuiltinWaypoints.validCoords(-30000000, -1000000, 30000000)
                && !BuiltinWaypoints.validCoords(30000001, 0, 0)
                && !BuiltinWaypoints.validCoords(0, 1000001, 0));
        check("nearest palette colour", BuiltinWaypoints.normalizeColor(0xFE5454) == 0xFF5555);
        check("sanitize limit", BuiltinWaypoints.sanitizeName("a".repeat(100)).length() == BuiltinWaypoints.MAX_NAME_LENGTH);
        check("control chars stripped", "ab".equals(BuiltinWaypoints.sanitizeName("a\u0000b")));
    }

    private static void scenarioParsingCapsAndInitials() {
        StringBuilder sb = new StringBuilder("{\"version\":1,\"waypoints\":[");
        for (int i = 0; i < BuiltinWaypoints.MAX_WAYPOINTS + 25; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":\"i").append(i).append("\",\"name\":\"P").append(i)
                    .append("\",\"x\":").append(i).append(",\"y\":64,\"z\":0,\"color\":16724787}");
        }
        sb.append("]}");
        List<BuiltinWaypoints.Entry> parsed = BuiltinWaypoints.parseJson(sb.toString());
        check("parsed capped at max", parsed.size() == BuiltinWaypoints.MAX_WAYPOINTS);
        check("initials two words", "HB".equals(BuiltinWaypoints.initialsOf("home base")));
        check("initials single word", "HO".equals(BuiltinWaypoints.initialsOf("home")));
        check("initials cjk", "家主".equals(BuiltinWaypoints.initialsOf("家 主城")));
        check("initials empty", "?".equals(BuiltinWaypoints.initialsOf("")));
    }

    private static void scenarioNoActiveBook() {
        BuiltinWaypoints.resetForTests();
        check("no active add fails", BuiltinWaypoints.add("X", 0, 64, 0, 0xFF5555, true) == null
                && "not_active".equals(BuiltinWaypoints.lastErrorKey()));
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) failures.add(what);
    }

    private static void deleteTree(Path root) throws Exception {
        if (root == null || !Files.exists(root)) return;
        try (var s = Files.walk(root)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        }
    }
}
