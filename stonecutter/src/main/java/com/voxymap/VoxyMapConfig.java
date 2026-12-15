package com.voxymap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Fabric-side configuration. Keeps the same field names and {@code .get()} access pattern as the
 * NeoForge build so MapData/MapScreen port without changes; persisted as JSON under
 * {@code config/voxymap-client.json}.
 */
public final class VoxyMapConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "voxymap-client.json";

    // ---- legacy global-refresh options (no effect on the 2D tile path) --------------------------
    // The unified tile renderer streams Voxy sections directly and never runs the old global
    // snapshot refresh lane, so these knobs are dead. They are kept (deprecated) only because the
    // legacy code paths still reference them; @Deprecated also makes load()/save() ignore them, so
    // they stop appearing in the config file. Remove together with the legacy refresh pipeline.
    /** @deprecated no effect: the 2D tile path has no global auto refresh. */
    @Deprecated
    public static final Value<Boolean> AUTO_REFRESH = new Value<>("autoRefresh", true);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<String> AUTO_REFRESH_MODE = new Value<>("autoRefreshMode", "gentle");
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Integer> GENTLE_BUDGET_MS_PER_10S = new Value<>("gentleBudgetMsPer10s", 100);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Integer> GENTLE_IDLE_SECONDS = new Value<>("gentleIdleSeconds", 2);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Integer> FRONTIER_DISTANCE_CHUNKS = new Value<>("frontierDistanceChunks", 16);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Integer> OPEN_TIME_FALLBACK_MINUTES = new Value<>("openTimeFallbackMinutes", 5);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Integer> IDLE_TIME_FALLBACK_MINUTES = new Value<>("idleTimeFallbackMinutes", 30);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Integer> FRONTIER_COOLDOWN_SECONDS = new Value<>("frontierCooldownSeconds", 15);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Integer> FRONTIER_BACKOFF_SECONDS = new Value<>("frontierBackoffSeconds", 60);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Integer> INCREMENTAL_MAX_CHANGED_PERCENT = new Value<>("incrementalMaxChangedPercent", 60);
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated
    public static final Value<Boolean> INCREMENTAL_REFRESH = new Value<>("incrementalRefresh", true);
    /** @deprecated no effect: the "wait for SeedGen" dialog is disabled in tile mode. */
    @Deprecated
    public static final Value<Integer> INITIAL_REFRESH_DELAY_MINUTES = new Value<>("initialRefreshDelayMinutes", 3);
    public static final Value<String> DEFAULT_STYLE = new Value<>("defaultStyle", "blocks");
    public static final Value<Integer> MAP_SCALE = new Value<>("mapScale", 1);
    public static final Value<Integer> MAX_LOD_LEVEL = new Value<>("maxLodLevel", 4);
    public static final Value<Boolean> AUTO_SEA_LEVEL = new Value<>("autoSeaLevel", true);
    public static final Value<Integer> SEA_LEVEL_OVERRIDE = new Value<>("seaLevelOverride", 63);
    public static final Value<Boolean> ADAPTIVE_COLOR_RAMP = new Value<>("adaptiveColorRamp", true);
    public static final Value<Boolean> MIN_MAX_RAMP = new Value<>("landMaxRamp", true);
    public static final Value<Boolean> WATER_BLUR = new Value<>("waterBlur", true);
    public static final Value<Integer> WATER_BLUR_RADIUS = new Value<>("waterBlurRadius", 4);
    public static final Value<Integer> WATER_BLUR_PASSES = new Value<>("waterBlurPasses", 1);
    public static final Value<Boolean> DENOISE = new Value<>("denoise", false);
    public static final Value<Boolean> FILL_HOLES = new Value<>("fillHoles", false);
    public static final Value<Boolean> DRAW_CONTOURS = new Value<>("drawContours", true);
    public static final Value<Boolean> DRAW_HILLSHADE = new Value<>("drawHillshade", true);
    /**
     * Ignore the height of grass-like plants (short/tall grass, fern/large fern, bush) in the height
     * data. One-block plants subtract 1, two-block plants subtract 2.
     */
    public static final Value<Boolean> IGNORE_PLANT_HEIGHT = new Value<>("ignorePlantHeight", false);
    /**
     * Biome-tinted colours for the "blocks" style: grass/foliage use the biome colour (vanilla
     * {@code Biome#getGrassColor(x,z)} / {@code getFoliageColor()}) and water is multiplied by the
     * biome water colour. Off = the palette's static class colours and plain current water.
     */
    public static final Value<Boolean> BIOME_COLORS = new Value<>("biomeColors", true);
    public static final Value<Boolean> DRAW_WATER_DEPTH = new Value<>("drawWaterDepth", true);
    public static final Value<Boolean> SHOW_COORDINATES = new Value<>("showCoordinates", true);
    public static final Value<Boolean> TELEPORT_ENABLED = new Value<>("teleportEnabled", true);
    public static final Value<Boolean> DEBUG_ENABLED = new Value<>("debugEnabled", true);
    /** Test aid: print a compact refresh report to the chat. */
    public static final Value<Boolean> DEBUG_REFRESH_CHAT = new Value<>("debugRefreshChat", false);
    /**
     * @deprecated no effect: the verbose lines only existed in the retired refresh lanes; the
     *     remaining live chat messages are gated by {@link #DEBUG_REFRESH_CHAT}.
     */
    @Deprecated
    public static final Value<Boolean> DEBUG_REFRESH_VERBOSE = new Value<>("debugRefreshVerbose", false);
    /** PoC: observe Voxy's live section dirty callbacks instead of polling RocksDB. */
    public static final Value<Boolean> DEBUG_VOXY_EVENTS = new Value<>("debugVoxyEvents", false);
    /** Writes a per-tile lifecycle trace to logs/voxymap-tile-*.log. */
    public static final Value<Boolean> DEBUG_TILE_TRACE = new Value<>("debugTileTrace", false);
    /**
     * Debug: in the "blocks" style, paint every block whose colour lookup missed the surface-class
     * table magenta instead of the FALLBACK grey, and list its registry name + mapping id in the
     * chat (deduplicated) so the palette can be extended.
     */
    public static final Value<Boolean> DEBUG_MISSING_BLOCKS = new Value<>("debugMissingBlocks", false);
    /** Event-driven 2D tile updates for newly explored chunks. */
    public static final Value<Boolean> LIVE_TILES = new Value<>("liveTiles", true);
    /** Soft resident tile cap; eviction only happens above this, down to ~70%. */
    public static final Value<Integer> TILE_RESIDENT_CAP = new Value<>("tileResidentCap", 1024);
    /** VRAM budget for the 2D tile textures (256×256 RGBA ≈ 256 KiB each). */
    public static final Value<Integer> GPU_TEXTURE_BUDGET_MB = new Value<>("gpuTextureBudgetMb", 512);
    /**
     * VRAM budget for the 3D atlas pages, kept separate from {@link #GPU_TEXTURE_BUDGET_MB}: the
     * two views own different GPU resources and used to share one estimate, so the map could use
     * twice the configured amount. Each resident 3D tile owns one 256×256 atlas slot (256 KiB), so
     * the tile cap is {@code budget × 4}.
     */
    public static final Value<Integer> GPU_3D_TEXTURE_BUDGET_MB = new Value<>("gpu3dTextureBudgetMb", 512);
    /** Experimental: build 3D mesh per map tile and rebuild only changed tiles. */
    /** Disk .vxt cache soft limit. Oldest files are removed first. */
    public static final Value<Integer> DISK_CACHE_MAX_MB = new Value<>("diskCacheMaxMb", 8192);
    public static final Value<Boolean> SKIP_WORLD_RENDER = new Value<>("skipWorldRender", true);
    public static final Value<Integer> CACHE_KEEP_COUNT = new Value<>("cacheKeepCount", 5);
    public static final Value<Integer> MIN_CONTOUR_AREA = new Value<>("minContourArea", 256);
    public static final Value<Integer> CONTOUR_DENSITY = new Value<>("contourDensity", 12);
    public static final Value<Boolean> SHOW_BIOMES = new Value<>("showBiomes", false);
    public static final Value<String> ARROW_STYLE = new Value<>("arrowStyle", "clean");
    public static final Value<Boolean> SHOW_RENDER_DISTANCE = new Value<>("showRenderDistance", true);
    public static final Value<Boolean> RELEASE_TEXTURES_ON_CLOSE = new Value<>("releaseTexturesOnClose", true);
    public static final Value<Integer> BIOME_LABEL_MIN_AREA = new Value<>("biomeLabelMinArea", 600);
    public static final Value<Boolean> BIOME_LABEL_BACKGROUND = new Value<>("biomeLabelBackground", true);
    public static final Value<Double> DEFAULT_ZOOM = new Value<>("defaultZoom", 0.5);
    public static final Value<Boolean> REMEMBER_ZOOM = new Value<>("rememberZoom", true);
    public static final Value<Boolean> SHOW_HINT = new Value<>("showHint", true);
    /** Hide the game HUD (hotbar / chat / overlays) while the map is open, exactly like F1. */
    public static final Value<Boolean> HIDE_HUD = new Value<>("hideHud", true);
    /** Show the early-development / feedback notice when the map opens. */
    public static final Value<Boolean> SHOW_START_NOTICE = new Value<>("showStartNotice", true);

    // ---- 3D map view ----
    public static final Value<Double> VERTICAL_SCALE_3D = new Value<>("verticalScale3d", 1.0);
    /** GPU terrain mesh precision (not Minecraft's chunk LOD). */
    public static final Value<Integer> GPU_TERRAIN_NEAR_DISTANCE = new Value<>("gpuTerrainNearDistance", 768);
    public static final Value<Integer> GPU_TERRAIN_MID_DISTANCE = new Value<>("gpuTerrainMidDistance", 2048);
    public static final Value<Integer> GPU_TERRAIN_NEAR_STEP = new Value<>("gpuTerrainNearStep", 1);
    public static final Value<Integer> GPU_TERRAIN_MID_STEP = new Value<>("gpuTerrainMidStep", 4);
    public static final Value<Integer> GPU_TERRAIN_FAR_STEP = new Value<>("gpuTerrainFarStep", 32);
    public static final Value<Integer> GPU_TERRAIN_SKIRT_DEPTH = new Value<>("gpuTerrainSkirtDepth", 16);
    public static final Value<Integer> GPU_TERRAIN_HYSTERESIS_PCT = new Value<>("gpuTerrainHysteresisPct", 15);
    /**
     * Experimental: render 3D terrain as blocky voxel columns (flat per-cell tops + vertical side
     * walls) instead of the interpolated height field. Side faces reuse the top face colour.
     */
    public static final Value<Boolean> GPU_TERRAIN_VOXEL = new Value<>("gpuTerrainVoxel", true);
    /**
     * Experimental "advanced 3D rendering": adds per-vertex AO and side-face darkening on top of the
     * shared 2D coloured texture (same atlas as the normal 3D view, no extra render passes).
     */
    public static final Value<Boolean> ADVANCED_3D_RENDER = new Value<>("advanced3dRender", true);
    /** Ambient-occlusion strength (0-100) for the experimental advanced 3D features; 0 = off. */
    public static final Value<Integer> ADVANCED_3D_AO = new Value<>("advanced3dAo", 50);
    /** Fixed far distance of the advanced 3D blocks-style fog, in world blocks. */
    public static final Value<Integer> FOG_DISTANCE_3D = new Value<>("fogDistance3d", 10000);
    /**
     * Directional-light strength (0-100) shared by the 2D map shading and the advanced 3D
     * renderer; 0 = completely flat. Moving this recolours the 2D map and re-lights 3D.
     */
    public static final Value<Integer> LIGHT_STRENGTH = new Value<>("lightStrength", 30);
    /** Ambient fraction (0-100) mixed into the shared directional light; higher = flatter. */
    public static final Value<Integer> LIGHT_AMBIENT = new Value<>("lightAmbient", 20);
    public static final Value<Integer> GPU3D_BUILD_THREADS = new Value<>("gpu3dBuildThreads", 0);
    public static final Value<Integer> GPU3D_BATCH_BUILD = new Value<>("gpu3dBatchBuild", 16);
    public static final Value<Boolean> KEEP_3D_TILES_IN_2D = new Value<>("keep3dTilesIn2d", true);
    public static final Value<Integer> FOV_3D = new Value<>("fov3d", 55);
    public static final Value<Integer> MIN_DISTANCE_3D = new Value<>("minDistance3d", 64);
    public static final Value<Integer> MAX_DISTANCE_3D = new Value<>("maxDistance3d", 8192);
    public static final Value<Double> ROTATE_SENS_3D = new Value<>("rotateSens3d", 2.0);
    public static final Value<Double> PAN_SENS_3D = new Value<>("panSens3d", 2.0);
    public static final Value<Double> ZOOM_SENS_3D = new Value<>("zoomSens3d", 1.0);
    public static final Value<Boolean> REMEMBER_3D_VIEW = new Value<>("remember3dView", true);
    public static final Value<Boolean> AUTO_HIDE_CONTOURS_3D = new Value<>("autoHideContours3d", true);
    public static final Value<Double> PLAYER_MARKER_HEIGHT_3D = new Value<>("playerMarkerHeight3d", 50.0);
    public static final Value<Double> PLAYER_MARKER_SCALE_3D = new Value<>("playerMarkerScale3d", 2.5);
    /** pixel count above which the map asks before loading (memory guard) */
    /** @deprecated no effect: the legacy snapshot memory guard is unreachable in tile mode. */
    @Deprecated
    public static final Value<Integer> MAX_MAP_PIXELS = new Value<>("maxMapPixels", 120_000_000);
    /** horizontal range (blocks) within which 3D biome labels are drawn */
    public static final Value<Integer> BIOME_LABEL_3D_RANGE = new Value<>("biomeLabel3dRange", 3000);
    /** Draw Xaero's waypoints on the map (both views). Off = no bridge reads at all. */
    public static final Value<Boolean> XAERO_WAYPOINTS = new Value<>("xaeroWaypoints", true);
    /** Draw the waypoint names next to the markers (off = only the coloured dots). */
    public static final Value<Boolean> XAERO_WAYPOINT_LABELS = new Value<>("xaeroWaypointLabels", true);
    /** Draw Voxy Map's own built-in waypoints (stored in voxymap-waypoints, independent of Xaero). */
    public static final Value<Boolean> VOXY_WAYPOINTS = new Value<>("voxyWaypoints", true);
    /** Draw the built-in waypoint names next to their markers (off = only the coloured dots). */
    public static final Value<Boolean> VOXY_WAYPOINT_LABELS = new Value<>("voxyWaypointLabels", true);
    /** Replace the six supported map-button labels with compact tinted icons. */
    public static final Value<Boolean> ICON_BUTTONS = new Value<>("iconButtons", true);
    /** Draw built-in waypoints in the world through Xaero's in-world renderer when Xaero is installed. */
    public static final Value<Boolean> VOXY_WAYPOINTS_IN_WORLD = new Value<>("voxyWaypointsInWorld", true);
    /** Initial waypoint-layer visibility for newly created world UI state; each world then stores its own value from the waypoint manager toggle. */
    public static final Value<Boolean> SHOW_WAYPOINTS = new Value<>("showWaypoints", true);
    /** UI palette id; see VoxymapUi.THEME_IDS. Missing/unknown values fall back to graphite. */
    public static final Value<String> UI_THEME = new Value<>("uiTheme", "graphite");

    private VoxyMapConfig() {
    }

    /** Minimal typed config entry, mirrors ModConfigSpec's .get()/set() usage. */
    public static final class Value<T> {
        private final String key;
        private final T defaultValue;
        private T value;

        Value(String key, T defaultValue) {
            this.key = key;
            this.defaultValue = defaultValue;
            this.value = defaultValue;
        }

        public T get() {
            return value;
        }

        /** factory default, used by the config screen's reset button */
        public T getDefault() {
            return defaultValue;
        }

        @SuppressWarnings("unchecked")
        public void set(Object v) {
            if (v != null) {
                value = (T) coerce(v);
                // callers persist explicitly (the config screen works on a draft and saves on apply)
            }
        }

        private Object coerce(Object v) {
            if (defaultValue instanceof Boolean) return Boolean.parseBoolean(v.toString());
            if (defaultValue instanceof Integer) return Integer.parseInt(v.toString());
            if (defaultValue instanceof Double) return Double.parseDouble(v.toString());
            return v.toString();
        }
    }

    private static Path configFile() {
        return Minecraft.getInstance().gameDirectory.toPath().resolve("config").resolve(FILE_NAME);
    }

    /**
     * Bumped when the shipped defaults change in a way that should replace old config files once.
     * A config without this marker (or with an older one) is reset to the current defaults.
     */
    private static final int CONFIG_VERSION = 1;
    private static final String VERSION_KEY = "configVersion";

    public static void load() {
        Path file = configFile();
        if (!Files.exists(file)) {
            save();
            return;
        }
        try {
            JsonObject root = GSON.fromJson(Files.readString(file), JsonObject.class);
            if (root == null) {
                resetToDefaults();
                save();
                return;
            }
            int version = root.has(VERSION_KEY) ? root.get(VERSION_KEY).getAsInt() : 0;
            if (version < CONFIG_VERSION) {
                // Old config (including every config written before versioning existed): replace it
                // with the current defaults once. save() then writes the new version marker.
                System.out.println("[voxymap] old config version " + version + " -> resetting to defaults (v"
                        + CONFIG_VERSION + ")");
                resetToDefaults();
                save();
                return;
            }
            for (java.lang.reflect.Field f : VoxyMapConfig.class.getDeclaredFields()) {
                if (f.getType() != Value.class) continue;
                if (f.isAnnotationPresent(Deprecated.class)) continue;
                f.setAccessible(true);
                Value<?> v = (Value<?>) f.get(null);
                if (v == null || !root.has(v.key)) continue;
                JsonElement json = root.get(v.key);
                if (!json.isJsonPrimitive()) continue;
                try {
                    v.set(json.getAsJsonPrimitive().getAsString());
                } catch (RuntimeException e) {
                    // one malformed entry must not abort loading every field after it (which then
                    // would be saved back as defaults and silently reset the player's options)
                    System.err.println("[voxymap] config value '" + v.key + "' is invalid: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            System.err.println("[voxymap] config file could not be read, resetting to defaults: " + e);
            resetToDefaults();
            save();
        }
    }

    private static void resetToDefaults() {
        for (java.lang.reflect.Field f : VoxyMapConfig.class.getDeclaredFields()) {
            if (f.getType() != Value.class) continue;
            if (f.isAnnotationPresent(Deprecated.class)) continue;
            try {
                f.setAccessible(true);
                Value<?> v = (Value<?>) f.get(null);
                if (v != null) v.set(v.getDefault());
            } catch (Exception ignored) {
            }
        }
    }

    public static void save() {
        JsonObject root = new JsonObject();
        root.addProperty(VERSION_KEY, CONFIG_VERSION);
        for (java.lang.reflect.Field f : VoxyMapConfig.class.getDeclaredFields()) {
            if (f.getType() != Value.class) continue;
            if (f.isAnnotationPresent(Deprecated.class)) continue;
            try {
                f.setAccessible(true);
                Value<?> v = (Value<?>) f.get(null);
                if (v == null) continue;
                Object val = v.value;
                if (val instanceof Boolean b) root.addProperty(v.key, b);
                else if (val instanceof Integer i) root.addProperty(v.key, i);
                else if (val instanceof Double d) root.addProperty(v.key, d);
                else root.addProperty(v.key, String.valueOf(val));
            } catch (Exception ignored) {
            }
        }
        try {
            Path file = configFile();
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(root));
        } catch (IOException ignored) {
        }
    }
}
