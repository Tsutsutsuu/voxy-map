package com.voxymap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Built-in Voxy Map waypoints: our own persistent waypoint book, independent of Xaero and of the
 * map data caches.
 *
 * <p>One JSON file per save+dimension under {@code <gameDir>/voxymap-waypoints/<worldId>/}. The
 * directory is deliberately outside {@code voxymap-cache}: cache pruning or the user deleting the
 * map cache must never delete waypoints. Kept free of Minecraft types so the offline unit test can
 * drive the very same load/save/validation code (see {@code tools/waypoint-store-test}).</p>
 */
public final class BuiltinWaypoints {
    /** Bump only for an incompatible on-disk format; newer files are never overwritten silently. */
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_WAYPOINTS = 500;
    public static final int MAX_NAME_LENGTH = 48;
    public static final int MAX_COORD = 30_000_000;
    public static final int MAX_Y = 1_000_000;
    public static final String DIR_NAME = "voxymap-waypoints";
    public static final String FILE_NAME = "waypoints.json";
    public static final String BACKUP_NAME = "waypoints.json.bak";

    /** Twelve high-contrast colours; stored as 0xRRGGBB. */
    public static final int[] PALETTE = {
            0xFF5555, 0xFFAA00, 0xFFFF55, 0x55FF55,
            0x55FFFF, 0x5555FF, 0xFF55FF, 0xFF99CC,
            0xFFFFFF, 0xAAAAAA, 0xAA6600, 0x55AAAA
    };

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** Immutable waypoint value. A new instance is created for every edit (copy-on-write snapshots). */
    public static final class Entry {
        public final String id;
        public final String name;
        public final int x;
        public final int y;
        public final int z;
        public final int color;
        public final boolean visible;
        /** Precomputed so rendering never walks the name's code points per frame. */
        public final String initials;

        public Entry(String id, String name, int x, int y, int z, int color, boolean visible) {
            this.id = id;
            this.name = name;
            this.x = x;
            this.y = y;
            this.z = z;
            this.color = color & 0xFFFFFF;
            this.visible = visible;
            this.initials = initialsOf(name);
        }

        public String initials() {
            return initials;
        }
    }

    private static final Object LOCK = new Object();
    private static volatile String activeKey;
    private static Path activeFile;
    private static volatile List<Entry> entries = List.of();
    private static boolean activeCorrupt;
    private static String lastErrorKey = "";

    private BuiltinWaypoints() {
    }

    // ---- pure helpers -------------------------------------------------------------------------

    /** Two-letter label in the same spirit as the Xaero bridge: first letters of two words. */
    public static String initialsOf(String name) {
        if (name == null || name.isEmpty()) return "?";
        int[] cps = name.codePoints().toArray();
        StringBuilder sb = new StringBuilder();
        int words = 0;
        boolean inWord = false;
        for (int cp : cps) {
            if (Character.isWhitespace(cp)) {
                inWord = false;
                continue;
            }
            if (!inWord) {
                if (words < 2) sb.appendCodePoint(Character.toUpperCase(cp));
                words++;
                inWord = true;
                if (words >= 2) break;
            }
        }
        if (words <= 1) {
            sb.setLength(0);
            sb.appendCodePoint(Character.toUpperCase(cps[0]));
            if (cps.length > 1) sb.appendCodePoint(Character.toUpperCase(cps[1]));
        }
        return sb.length() == 0 ? "?" : sb.toString();
    }

    /** Strips control characters, collapses whitespace, trims and caps the length in code points. */
    public static String sanitizeName(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean pendingSpace = false;
        int count = 0;
        for (int cp : raw.codePoints().toArray()) {
            if (Character.isISOControl(cp) || cp == 0x7F) {
                if (cp == '\n' || cp == '\r' || cp == '\t') {
                    if (sb.length() > 0) pendingSpace = true;
                }
                continue;
            }
            if (Character.isWhitespace(cp)) {
                if (sb.length() > 0) pendingSpace = true;
                continue;
            }
            if (pendingSpace) {
                if (count >= MAX_NAME_LENGTH) break;
                sb.append(' ');
                count++;
                pendingSpace = false;
            }
            if (count >= MAX_NAME_LENGTH) break;
            sb.appendCodePoint(cp);
            count++;
        }
        return sb.toString().trim();
    }

    public static boolean validCoords(int x, int y, int z) {
        return Math.abs((long) x) <= MAX_COORD && Math.abs((long) z) <= MAX_COORD
                && y >= -MAX_Y && y <= MAX_Y;
    }

    public static int normalizeColor(int rgb) {
        int c = rgb & 0xFFFFFF;
        for (int p : PALETTE) {
            if (p == c) return c;
        }
        // nearest palette colour (simple RGB distance), used when a hand-edited file has another colour
        int best = PALETTE[0];
        long bestD = Long.MAX_VALUE;
        int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
        for (int p : PALETTE) {
            long dr = ((p >> 16) & 0xFF) - r;
            long dg = ((p >> 8) & 0xFF) - g;
            long db = (p & 0xFF) - b;
            long d = dr * dr + dg * dg + db * db;
            if (d < bestD) {
                bestD = d;
                best = p;
            }
        }
        return best;
    }

    /** Directory name for a save/dimension key. Safe characters are kept verbatim, anything else is hashed. */
    static String dirNameForKey(String key) {
        if (key == null || key.isEmpty()) return null;
        if (key.length() <= 128 && key.matches("[A-Za-z0-9_-]+")) return key;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("id-");
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", d[i] & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return "id-" + Integer.toHexString(key.hashCode());
        }
    }

    static String toJson(List<Entry> list) {
        JsonObject root = new JsonObject();
        root.addProperty("version", SCHEMA_VERSION);
        JsonArray arr = new JsonArray();
        for (Entry e : list) {
            JsonObject o = new JsonObject();
            o.addProperty("id", e.id);
            o.addProperty("name", e.name);
            o.addProperty("x", e.x);
            o.addProperty("y", e.y);
            o.addProperty("z", e.z);
            o.addProperty("color", e.color);
            o.addProperty("visible", e.visible);
            arr.add(o);
        }
        root.add("waypoints", arr);
        return GSON.toJson(root);
    }

    /**
     * Parses a waypoints document. Fatal structural problems (not an object, newer schema,
     * waypoints not an array, malformed JSON) throw; individual malformed entries are skipped so
     * one hand-edited bad row cannot destroy the whole list.
     */
    static List<Entry> parseJson(String text) {
        JsonElement parsed = JsonParser.parseString(text);
        if (parsed == null || !parsed.isJsonObject()) throw new IllegalArgumentException("not a JSON object");
        JsonObject root = parsed.getAsJsonObject();
        int version = root.has("version") && root.get("version").isJsonPrimitive()
                ? root.get("version").getAsInt() : 1;
        if (version > SCHEMA_VERSION) throw new IllegalArgumentException("unsupported schema version " + version);
        JsonElement wps = root.get("waypoints");
        if (wps == null || !wps.isJsonArray()) throw new IllegalArgumentException("missing waypoints array");
        JsonArray arr = wps.getAsJsonArray();
        List<Entry> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonElement el : arr) {
            if (out.size() >= MAX_WAYPOINTS) break;
            if (el == null || !el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            String name = sanitizeName(stringField(o, "name"));
            if (name.isEmpty()) continue;
            Integer x = intField(o, "x"), y = intField(o, "y"), z = intField(o, "z");
            if (x == null || y == null || z == null || !validCoords(x, y, z)) continue;
            String id = stringField(o, "id");
            if (id == null || id.isBlank() || ids.contains(id)) id = UUID.randomUUID().toString();
            ids.add(id);
            Integer color = intField(o, "color");
            boolean visible = !o.has("visible") || !o.get("visible").isJsonPrimitive()
                    || o.get("visible").getAsBoolean();
            out.add(new Entry(id, name, x, y, z, color == null ? PALETTE[0] : color & 0xFFFFFF, visible));
        }
        return List.copyOf(out);
    }

    private static String stringField(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) return null;
        try {
            return e.getAsString();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static Integer intField(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) return null;
        try {
            long v = e.getAsLong();
            if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) return null;
            return (int) v;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static List<Entry> readFile(Path file) throws IOException {
        if (!Files.exists(file)) return List.of();
        String text = Files.readString(file, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text = text.substring(1);
        if (text.isBlank()) throw new IllegalArgumentException("empty file");
        return parseJson(text);
    }

    /** Writes through a temp file in the same directory; keeps the previous file as .bak. */
    static void writeFile(Path file, List<Entry> list) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
        Path bak = file.resolveSibling(BACKUP_NAME);
        String json = toJson(list);
        Files.writeString(tmp, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            if (Files.isRegularFile(file)) {
                try {
                    Files.copy(file, bak, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                    // the backup is best-effort; the real write below still has to succeed
                }
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    // ---- active store -------------------------------------------------------------------------

    public static String activeKey() {
        return activeKey;
    }

    public static boolean activeFileCorrupt() {
        synchronized (LOCK) {
            return activeCorrupt;
        }
    }

    /**
     * Explicit recovery attempt after the user says they fixed/removed a corrupt file (called when
     * the manager/editor is reopened). Unlike {@link #activate} this does not depend on the world
     * key changing, and it never logs on every tick because tick never calls it.
     */
    public static void reloadIfCorrupt() {
        synchronized (LOCK) {
            if (!activeCorrupt || activeFile == null) return;
            try {
                entries = readFile(activeFile);
                activeCorrupt = false;
                error("");
            } catch (Throwable t) {
                activeCorrupt = true;
                error("corrupt");
            }
        }
    }

    public static String lastErrorKey() {
        synchronized (LOCK) {
            return lastErrorKey;
        }
    }

    private static void error(String key) {
        lastErrorKey = key == null ? "" : key;
    }

    /**
     * Switches the active book to {@code key} under {@code gameDir/voxymap-waypoints/}. Calling it
     * again with the same key is a cheap no-op; only a key change reads the disk.
     */
    public static boolean activate(Path gameDir, String key) {
        return activate(gameDir, key, null);
    }

    /**
     * Activates the current save's book. If {@code legacyKey} is supplied and the scoped target
     * does not exist yet, an existing pre-scope book is copied once so upgrading does not lose
     * waypoints. The old file is left untouched as a backup.
     */
    public static boolean activate(Path gameDir, String key, String legacyKey) {
        synchronized (LOCK) {
            String dir = dirNameForKey(key);
            if (gameDir == null || dir == null) {
                activeKey = null;
                activeFile = null;
                entries = List.of();
                activeCorrupt = false;
                error("");
                return false;
            }
            Path target = gameDir.resolve(DIR_NAME).resolve(dir).resolve(FILE_NAME);
            if (target.equals(activeFile)) return true;
            activeKey = key;
            activeFile = target;
            entries = List.of();
            activeCorrupt = false;
            error("");
            if (legacyKey != null && !legacyKey.equals(key) && !Files.exists(target)) {
                String legacyDir = dirNameForKey(legacyKey);
                if (legacyDir != null) {
                    Path legacy = gameDir.resolve(DIR_NAME).resolve(legacyDir).resolve(FILE_NAME);
                    if (Files.isRegularFile(legacy)) {
                        try {
                            Files.createDirectories(target.getParent());
                            Files.copy(legacy, target);
                        } catch (Throwable t) {
                            System.err.println("[voxymap] could not migrate built-in waypoints from " + legacy + ": " + t);
                        }
                    }
                }
            }
            try {
                entries = readFile(target);
            } catch (Throwable t) {
                activeCorrupt = true;
                error("corrupt");
                System.err.println("[voxymap] built-in waypoints could not be read (" + target + "): " + t);
            }
            return true;
        }
    }

    /** Clears in-memory state only (used by tests/tooling); does not touch any file. */
    static void resetForTests() {
        synchronized (LOCK) {
            activeKey = null;
            activeFile = null;
            entries = List.of();
            activeCorrupt = false;
            lastErrorKey = "";
        }
    }

    /** Current immutable snapshot. */
    public static List<Entry> all() {
        // entries is volatile and replaced copy-on-write: the render thread reads it lock-free.
        return entries;
    }

    public static Entry find(String id) {
        if (id == null) return null;
        synchronized (LOCK) {
            for (Entry e : entries) if (id.equals(e.id)) return e;
        }
        return null;
    }

    public static boolean isFull() {
        synchronized (LOCK) {
            return entries.size() >= MAX_WAYPOINTS;
        }
    }

    private static boolean store(List<Entry> next) {
        Path file = activeFile;
        if (file == null) {
            error("not_active");
            return false;
        }
        if (activeCorrupt) {
            // Never silently replace a file we could not understand (hand-edited or from a newer
            // schema): keep it byte-for-byte until the user fixes or removes it.
            error("corrupt");
            return false;
        }
        List<Entry> old = entries;
        entries = List.copyOf(next);
        try {
            writeFile(file, entries);
            activeCorrupt = false;
            error("");
            return true;
        } catch (Throwable t) {
            entries = old;
            error("io");
            System.err.println("[voxymap] built-in waypoints could not be saved (" + file + "): " + t);
            return false;
        }
    }

    public static Entry add(String name, int x, int y, int z, int color, boolean visible) {
        synchronized (LOCK) {
            if (activeFile == null) {
                error("not_active");
                return null;
            }
            String clean = sanitizeName(name);
            if (clean.isEmpty()) {
                error("name");
                return null;
            }
            if (!validCoords(x, y, z)) {
                error("coords");
                return null;
            }
            if (entries.size() >= MAX_WAYPOINTS) {
                error("limit");
                return null;
            }
            Entry e = new Entry(UUID.randomUUID().toString(), clean, x, y, z, color, visible);
            List<Entry> next = new ArrayList<>(entries);
            next.add(e);
            return store(next) ? e : null;
        }
    }

    public static boolean update(String id, String name, int x, int y, int z, int color, boolean visible) {
        synchronized (LOCK) {
            int idx = indexOf(id);
            if (idx < 0) {
                error("not_found");
                return false;
            }
            String clean = sanitizeName(name);
            if (clean.isEmpty()) {
                error("name");
                return false;
            }
            if (!validCoords(x, y, z)) {
                error("coords");
                return false;
            }
            List<Entry> next = new ArrayList<>(entries);
            next.set(idx, new Entry(entries.get(idx).id, clean, x, y, z, color, visible));
            return store(next);
        }
    }

    public static boolean remove(String id) {
        synchronized (LOCK) {
            int idx = indexOf(id);
            if (idx < 0) {
                error("not_found");
                return false;
            }
            List<Entry> next = new ArrayList<>(entries);
            next.remove(idx);
            return store(next);
        }
    }

    private static int indexOf(String id) {
        if (id == null) return -1;
        for (int i = 0; i < entries.size(); i++) if (id.equals(entries.get(i).id)) return i;
        return -1;
    }
}
