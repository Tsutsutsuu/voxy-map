package com.voxymap;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only snapshot for the "where is my Voxy data / why is this dimension not mapped?" reminder.
 * Runs once when the map opens. It never edits or deletes any Voxy files.
 */
public final class VoxyDataNotice {
    public enum Kind {
        HAS_DATA_NON_VANILLA,
        NO_DATA_NON_VANILLA,
        MISSING_VOXY,
        NO_DATA_VANILLA,
        READ_FAILED,
        CANNOT_LOCATE
    }

    public final Kind kind;
    public final String dimension;
    public final String path;
    public final String reason;
    public final String version;
    public final String server;
    public final boolean emptyStorage;

    private VoxyDataNotice(Kind kind, String dimension, String path, String reason, String version,
                           String server, boolean emptyStorage) {
        this.kind = kind;
        this.dimension = dimension == null ? "?" : dimension;
        this.path = path == null ? "-" : path;
        this.reason = reason == null ? "" : reason;
        this.version = version == null ? "?" : version;
        this.server = server == null ? "" : server;
        this.emptyStorage = emptyStorage;
    }

    /** @return null when Voxy data is present and the current dimension is one of the vanilla three. */
    public static VoxyDataNotice evaluate() {
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) return null;
        boolean vanilla = MapData.isMapDimension(level);
        String dimension = dimensionName(level);
        boolean voxyInstalled = VoxyPresence.installed();
        String version = VoxyPresence.version();
        String server = serverLabel(mc);

        Path base = voxyBase(mc);
        String worldId = VoxyWorldId.of(level);
        List<Path> dirs = storageDirs(base);
        Path storage = null;
        boolean ambiguous = false;
        if (base != null) {
            if (worldId != null) {
                Path candidate = base.resolve(worldId).resolve("storage");
                if (Files.isDirectory(candidate)) storage = candidate;
            } else if (dirs.size() == 1) {
                storage = dirs.get(0).resolve("storage");
            } else if (dirs.size() > 1) {
                ambiguous = true;
            }
        }
        boolean exists = storage != null && Files.isDirectory(storage);
        String path = storage != null ? storage.toString() : (base != null ? base.toString() : "-");

        if (!voxyInstalled) {
            return new VoxyDataNotice(vanilla ? Kind.MISSING_VOXY : Kind.NO_DATA_NON_VANILLA,
                    dimension, path, "Voxy mod not installed", version, server, false);
        }
        if (!RocksBridge.available()) {
            return new VoxyDataNotice(vanilla ? Kind.MISSING_VOXY : Kind.NO_DATA_NON_VANILLA,
                    dimension, path, RocksBridge.error(), version, server, false);
        }
        if (!vanilla) {
            return new VoxyDataNotice(exists ? Kind.HAS_DATA_NON_VANILLA : Kind.NO_DATA_NON_VANILLA,
                    dimension, path, "", version, server, false);
        }
        if (ambiguous) {
            return new VoxyDataNotice(Kind.CANNOT_LOCATE, dimension, path,
                    "Voxy world identifier unavailable; multiple storage candidates", version, server, false);
        }
        if (!exists) {
            return new VoxyDataNotice(Kind.NO_DATA_VANILLA, dimension, path, "", version, server, false);
        }
        // Probe the world_sections column family read-only. Opening does not modify the database.
        List<Object> handles = new ArrayList<>();
        Object db = null;
        Object iterator = null;
        try {
            db = RocksBridge.openReadOnly(storage.toString(), handles);
            if (db == null || handles.size() < 2) {
                return new VoxyDataNotice(Kind.READ_FAILED, dimension, path,
                        "RocksDB returned no database/handles", version, server, false);
            }
            iterator = RocksBridge.newIterator(db, handles.get(1));
            RocksBridge.seekToFirst(iterator);
            if (RocksBridge.isValid(iterator)) return null; // data present + vanilla dimension: normal
            return new VoxyDataNotice(Kind.NO_DATA_VANILLA, dimension, path, "", version, server, true);
        } catch (Throwable t) {
            String msg = String.valueOf(t.getMessage() == null ? t : t.getMessage());
            if (msg.length() > 140) msg = msg.substring(0, 140) + "…";
            return new VoxyDataNotice(Kind.READ_FAILED, dimension, path, msg, version, server, false);
        } finally {
            if (db != null) {
                if (iterator != null) RocksBridge.close(iterator);
                RocksBridge.close(db);
                for (Object h : handles) RocksBridge.close(h);
            }
        }
    }

    private static String dimensionName(Level level) {
        Object key = level.dimension();
        try {
            for (String method : new String[]{"identifier", "location"}) {
                try {
                    Object id = key.getClass().getMethod(method).invoke(key);
                    if (id != null) return id.toString();
                } catch (NoSuchMethodException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return String.valueOf(key);
    }

    private static String serverLabel(Minecraft mc) {
        try {
            if (mc.getConnection() != null && mc.getConnection().getServerData() != null) {
                ServerData info = mc.getConnection().getServerData();
                return info.isRealm() ? "Realms" : info.ip;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static Path voxyBase(Minecraft mc) {
        try {
            if (mc.getSingleplayerServer() != null) {
                return mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).resolve("voxy");
            }
            if (mc.getConnection() != null && mc.getConnection().getServerData() != null) {
                var info = mc.getConnection().getServerData();
                return mc.gameDirectory.toPath().resolve(".voxy").resolve("saves")
                        .resolve(info.isRealm() ? "realms" : info.ip.replace(":", "_"));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static List<Path> storageDirs(Path base) {
        List<Path> out = new ArrayList<>();
        if (base == null || !Files.isDirectory(base)) return out;
        try (var stream = Files.list(base)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (Files.isDirectory(p) && Files.isDirectory(p.resolve("storage"))) out.add(p);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Text copied by the dialog's first button. */
    public String diagnosticsText() {
        return "Voxy Map data notice\n"
                + "kind=" + kind + "\n"
                + "dimension=" + dimension + "\n"
                + "voxyInstalled=" + VoxyPresence.installed() + "\n"
                + "voxyVersion=" + version + "\n"
                + "confirmedPath=" + path + "\n"
                + "emptyStorage=" + emptyStorage + "\n"
                + "server=" + server + "\n"
                + "reason=" + reason + "\n"
                + "voxymapVersion=" + AboutInfo.modVersion() + "\n";
    }
}
