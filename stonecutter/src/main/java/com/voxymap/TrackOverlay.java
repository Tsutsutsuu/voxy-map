package com.voxymap;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.HashMap;
import java.util.Map;

/**
 * Session-only recording of the player's path, drawn as a map overlay.
 *
 * <p>Deliberately <b>not</b> persisted: the overlay is a "measure while it is switched on" tool, so
 * switching it off throws the path away and nothing is written to disk. Recording is driven from
 * the client tick rather than from the map screen, because the map is normally closed while the
 * player is actually moving — the path has to keep growing in the background.</p>
 *
 * <p>One track per dimension. The map draws the Nether and the End too, and their coordinates are
 * unrelated to the overworld's, so a single shared path would stretch one long segment across the
 * overworld map after every portal trip. Each dimension keeps its own samples, and the accessors
 * below always answer for the dimension the client is in, which is also the dimension the map
 * screen is showing. Tracks live in memory only and disappear with the process.</p>
 *
 * <p>Storage is three primitive arrays per track with a hard cap: a long session must not grow the
 * heap, and the 3D geometry is rebuilt from these arrays whenever {@link #version()} changes.</p>
 */
public final class TrackOverlay {
    /**
     * Hard cap on samples. Once reached, the path is thinned uniformly (every second sample kept,
     * see {@link #compactHalf}) instead of dropping the oldest part, so the recorded period stays
     * fully covered at a coarser resolution; the arrays themselves never grow.
     */
    public static final int MAX_POINTS = 20_000;
    /** Sample at most once per this many blocks... */
    private static final double MIN_STEP_BLOCKS = 2.0;
    /** ...but always keep a sample this often, so standing still still advances time. */
    private static final long MAX_GAP_MS = 4_000L;
    /** A single-tick move longer than this is a teleport / respawn, not walking. */
    private static final double TELEPORT_BLOCKS = 64.0;

    /** One dimension's path. Arrays are preallocated: a long session must not grow the heap. */
    private static final class Track {
        final int[] xs = new int[MAX_POINTS];
        final int[] zs = new int[MAX_POINTS];
        /**
         * The player's own Y at the sample, not the terrain surface: a flying player's path has to
         * float, and a path walked through a cave must not be lifted onto the mountain above it.
         */
        final int[] ys = new int[MAX_POINTS];
        /** True when the sample starts a new segment (first point, dimension return, teleport). */
        final boolean[] segmentStart = new boolean[MAX_POINTS];
        int count;
        long lastSampleMs;
        double lastX;
        double lastZ;
        /** Set when this dimension becomes active again: the next sample must not connect. */
        boolean needsSegment;
    }

    private static boolean enabled;
    /** Bumped on every change; the 3D renderer rebuilds its buffers on a version change. */
    private static volatile int version = 1;
    /** Save/server identity ({@code sp:<level name>} / {@code mp:<address>}); a change clears. */
    private static String lastWorld;
    private static final Map<ResourceKey<Level>, Track> TRACKS = new HashMap<>();
    /** Level the accessors currently answer for; re-checked cheaply on every read. */
    private static Level activeLevel;
    private static Track activeTrack;

    private TrackOverlay() {
    }

    public static boolean enabled() {
        return enabled;
    }

    public static int version() {
        return version;
    }

    public static int count() {
        Track t = active();
        return t == null ? 0 : t.count;
    }

    public static int x(int i) {
        Track t = active();
        return t == null ? 0 : t.xs[i];
    }

    public static int z(int i) {
        Track t = active();
        return t == null ? 0 : t.zs[i];
    }

    /** Player Y (feet) at sample {@code i}; the 3D overlay places the ribbon at this height. */
    public static int y(int i) {
        Track t = active();
        return t == null ? 0 : t.ys[i];
    }

    public static boolean startsSegment(int i) {
        Track t = active();
        return t == null || t.segmentStart[i];
    }

    /**
     * Alpha for sample {@code i}: only the start of the path fades in, everything after the ramp is
     * fully opaque. A fade over the whole path (the first implementation) made the recent part of
     * the trail look washed out, which is the part you actually want to read.
     */
    public static int alphaAt(int i) {
        Track t = active();
        int n = t == null ? 0 : t.count;
        if (n <= 1) return 0xFF;
        int fade = Math.min(n - 1, Math.max(16, n / 8));
        if (i >= fade) return 0xFF;
        return 0x20 + (0xDF * i) / Math.max(1, fade);
    }

    public static void toggle() {
        setEnabled(!enabled);
    }

    /**
     * Turning the overlay on starts a fresh path ("record from the moment I switched this on");
     * turning it off clears it, which is what the button label promises.
     */
    public static void setEnabled(boolean on) {
        if (enabled == on) return;
        enabled = on;
        clear();
    }

    /** Throws away every dimension's path: a new save, or the overlay being switched off. */
    public static synchronized void clear() {
        if (!TRACKS.isEmpty()) TRACKS.clear();
        activeLevel = null;
        activeTrack = null;
        version++;
    }

    /** Called from every client tick, whether the map is open or not. */
    public static synchronized void tick() {
        if (!enabled) return;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        Level level = mc.level;
        if (player == null || level == null) return;
        // A different save/server means the recorded coordinates belong to another world: clear
        // instead of drawing the old path over the new map. A dimension change is NOT a new world:
        // each dimension keeps its own track (see the class comment).
        String world = worldSignature(mc);
        if (lastWorld == null) {
            lastWorld = world;
        } else if (!lastWorld.equals(world)) {
            lastWorld = world;
            clear();
        }
        // The map only draws the vanilla three dimensions, so a track recorded anywhere else could
        // never be shown; do not spend samples on it.
        if (!MapData.isMapDimension(level)) return;
        Track t = trackFor(level);
        if (t == null) return;

        long now = System.currentTimeMillis();
        double x = player.getX();
        double z = player.getZ();
        double y = player.getY();

        boolean first = t.count == 0;
        double moved = first ? 0.0 : Math.hypot(x - t.lastX, z - t.lastZ);
        boolean teleported = !first && moved > TELEPORT_BLOCKS;

        if (!first && !teleported
                && moved < MIN_STEP_BLOCKS && now - t.lastSampleMs < MAX_GAP_MS) {
            return;
        }

        push(t, x, y, z, first || t.needsSegment || teleported);
        t.lastX = x;
        t.lastZ = z;
        t.lastSampleMs = now;
    }

    private static void push(Track t, double x, double y, double z, boolean segmentStart) {
        if (t.count >= MAX_POINTS) {
            // Uniform downsampling instead of dropping the oldest half: keep every second sample, so
            // the path keeps covering the whole recorded period at half the resolution. Dropping
            // the old half would silently forget everything before some point in time; thinning
            // just gets progressively coarser (2 blocks -> 4 -> 8 ...).
            compactHalf(t);
        }
        t.xs[t.count] = (int) Math.floor(x);
        t.ys[t.count] = (int) Math.floor(y);
        t.zs[t.count] = (int) Math.floor(z);
        t.segmentStart[t.count] = segmentStart;
        t.needsSegment = false;
        t.count++;
        version++;
    }

    /**
     * Track of the dimension the client is in, creating it on first use and re-pointing the
     * accessors when the dimension changes. Cheap enough to call from every read: the level
     * reference only changes on a dimension switch or a world change.
     */
    private static Track trackFor(Level level) {
        if (level != activeLevel) {
            activeLevel = level;
            activeTrack = level == null ? null : TRACKS.computeIfAbsent(level.dimension(), k -> new Track());
            // whatever the 3D renderer built belongs to the previous dimension now
            version++;
            if (activeTrack != null && activeTrack.count > 0) {
                // coming back to a dimension: start a new segment instead of a line from the last
                // sample (which may be an hour old and far away)
                activeTrack.needsSegment = true;
            }
        }
        return activeTrack;
    }

    /** The active dimension's track, or null when no level is loaded. */
    private static Track active() {
        Level level = Minecraft.getInstance().level;
        return level == null ? null : trackFor(level);
    }

    /**
     * Identity of the save/server the player is in. Singleplayer uses the level name (the save
     * folder name), multiplayer the server address — both are cheap field reads, and neither
     * changes when the player switches dimension.
     */
    private static String worldSignature(Minecraft mc) {
        var singleplayer = mc.getSingleplayerServer();
        if (singleplayer != null) {
            return "sp:" + singleplayer.getWorldData().getLevelName();
        }
        var server = mc.getCurrentServer();
        return server == null ? "mp:" : "mp:" + server.ip;
    }

    /** Keeps every second sample (and any segment boundary it would have dropped). */
    private static void compactHalf(Track t) {
        int kept = 0;
        for (int i = 0; i < t.count; i += 2) {
            boolean start = t.segmentStart[i] || (i > 0 && t.segmentStart[i - 1]);
            t.xs[kept] = t.xs[i];
            t.ys[kept] = t.ys[i];
            t.zs[kept] = t.zs[i];
            t.segmentStart[kept] = start;
            kept++;
        }
        t.count = kept;
        // the first surviving sample always starts a segment
        t.segmentStart[0] = true;
    }
}
