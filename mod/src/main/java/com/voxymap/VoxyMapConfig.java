package com.voxymap;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Client configuration for the NeoForge 1.21.1 build.
 *
 * <p>The 26.2 mainline keeps a JSON config and a self-drawn config screen; NeoForge keeps its own
 * TOML ({@link ModConfigSpec}) backend. To keep the ported 26.2 sources (MapData, MapScreen,
 * MapConfigScreen, Gpu3DMap) source-identical, every option is exposed as a {@link Value} wrapper
 * that mirrors the 26.2 accessor contract ({@code .get()}, {@code .set(Object)},
 * {@code .getDefault()}). Only this file differs between the loaders.</p>
 */
public final class VoxyMapConfig {
    public static final ModConfigSpec SPEC;

    // ---- retired / legacy options (no effect, kept because retired code paths reference them) ----
    /** @deprecated no effect: the 2D tile path has no global auto refresh. */
    @Deprecated public static final Value<Boolean> AUTO_REFRESH;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<String> AUTO_REFRESH_MODE;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Integer> GENTLE_BUDGET_MS_PER_10S;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Integer> GENTLE_IDLE_SECONDS;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Integer> FRONTIER_DISTANCE_CHUNKS;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Integer> OPEN_TIME_FALLBACK_MINUTES;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Integer> IDLE_TIME_FALLBACK_MINUTES;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Integer> FRONTIER_COOLDOWN_SECONDS;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Integer> FRONTIER_BACKOFF_SECONDS;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Integer> INCREMENTAL_MAX_CHANGED_PERCENT;
    /** @deprecated no effect: see {@link #AUTO_REFRESH}. */
    @Deprecated public static final Value<Boolean> INCREMENTAL_REFRESH;
    /** @deprecated no effect: the "wait for SeedGen" dialog is disabled in tile mode. */
    @Deprecated public static final Value<Integer> INITIAL_REFRESH_DELAY_MINUTES;
    /** @deprecated no effect: the legacy snapshot memory guard is unreachable in tile mode. */
    @Deprecated public static final Value<Integer> MAX_MAP_PIXELS;
    /** @deprecated no effect: the verbose lines only existed in the retired refresh lanes. */
    @Deprecated public static final Value<Boolean> DEBUG_REFRESH_VERBOSE;

    // ---- interface / 2D map ---------------------------------------------------------------------
    public static final Value<Boolean> SHOW_COORDINATES;
    public static final Value<Boolean> SHOW_HINT;
    public static final Value<Boolean> HIDE_HUD;
    public static final Value<Boolean> SHOW_START_NOTICE;
    public static final Value<Boolean> ICON_BUTTONS;
    public static final Value<String> UI_THEME;
    public static final Value<Boolean> TELEPORT_ENABLED;
    public static final Value<Double> DEFAULT_ZOOM;
    public static final Value<Boolean> REMEMBER_ZOOM;
    public static final Value<String> ARROW_STYLE;
    public static final Value<String> DEFAULT_STYLE;
    public static final Value<Boolean> SHOW_BIOMES;
    public static final Value<Boolean> SHOW_RENDER_DISTANCE;
    public static final Value<Boolean> XAERO_WAYPOINTS;
    public static final Value<Boolean> XAERO_WAYPOINT_LABELS;
    public static final Value<Boolean> VOXY_WAYPOINTS;
    public static final Value<Boolean> VOXY_WAYPOINT_LABELS;
    public static final Value<Boolean> VOXY_WAYPOINTS_IN_WORLD;
    public static final Value<Boolean> SHOW_WAYPOINTS;
    public static final Value<Integer> BIOME_LABEL_MIN_AREA;
    public static final Value<Boolean> BIOME_LABEL_BACKGROUND;

    // ---- map drawing ---------------------------------------------------------------------------
    public static final Value<Boolean> ADAPTIVE_COLOR_RAMP;
    public static final Value<Boolean> MIN_MAX_RAMP;
    public static final Value<Boolean> DRAW_HILLSHADE;
    public static final Value<Boolean> BIOME_COLORS;
    public static final Value<Boolean> DRAW_WATER_DEPTH;
    public static final Value<Boolean> AUTO_SEA_LEVEL;
    public static final Value<Integer> SEA_LEVEL_OVERRIDE;
    public static final Value<Boolean> DRAW_CONTOURS;
    public static final Value<Integer> CONTOUR_DENSITY;
    public static final Value<Integer> MIN_CONTOUR_AREA;
    public static final Value<Boolean> WATER_BLUR;
    public static final Value<Integer> WATER_BLUR_RADIUS;
    public static final Value<Integer> WATER_BLUR_PASSES;
    public static final Value<Boolean> DENOISE;
    public static final Value<Boolean> FILL_HOLES;
    /** Ignore the height of grass-like plants (grass/fern/bush) in the height data. */
    public static final Value<Boolean> IGNORE_PLANT_HEIGHT;
    /** Directional-light strength (0-100) shared by the 2D shading and the advanced 3D view. */
    public static final Value<Integer> LIGHT_STRENGTH;
    /** Ambient fraction (0-100) mixed into the shared directional light; higher = flatter. */
    public static final Value<Integer> LIGHT_AMBIENT;

    // ---- data and refresh ----------------------------------------------------------------------
    public static final Value<Boolean> LIVE_TILES;
    public static final Value<Integer> MAP_SCALE;
    public static final Value<Integer> MAX_LOD_LEVEL;
    public static final Value<Integer> CACHE_KEEP_COUNT;
    public static final Value<Integer> DISK_CACHE_MAX_MB;

    // ---- 3D view -------------------------------------------------------------------------------
    public static final Value<Integer> FOV_3D;
    public static final Value<Double> VERTICAL_SCALE_3D;
    public static final Value<Integer> MIN_DISTANCE_3D;
    public static final Value<Integer> MAX_DISTANCE_3D;
    public static final Value<Double> ROTATE_SENS_3D;
    public static final Value<Double> PAN_SENS_3D;
    public static final Value<Double> ZOOM_SENS_3D;
    public static final Value<Boolean> REMEMBER_3D_VIEW;
    public static final Value<Integer> GPU_TERRAIN_NEAR_DISTANCE;
    public static final Value<Integer> GPU_TERRAIN_MID_DISTANCE;
    public static final Value<Integer> GPU_TERRAIN_NEAR_STEP;
    public static final Value<Integer> GPU_TERRAIN_MID_STEP;
    public static final Value<Integer> GPU_TERRAIN_FAR_STEP;
    public static final Value<Integer> GPU_TERRAIN_SKIRT_DEPTH;
    public static final Value<Integer> GPU_TERRAIN_HYSTERESIS_PCT;
    /** Experimental: blocky voxel columns (flat tops + side walls) for near tiles. */
    public static final Value<Boolean> GPU_TERRAIN_VOXEL;
    /** Experimental advanced 3D: per-vertex AO + shaded side walls on the shared 2D texture. */
    public static final Value<Boolean> ADVANCED_3D_RENDER;
    /** Ambient-occlusion strength (0-100); 0 = off. */
    public static final Value<Integer> ADVANCED_3D_AO;
    /** Fixed far distance of the advanced 3D blocks-style fog, in world blocks. */
    public static final Value<Integer> FOG_DISTANCE_3D;
    public static final Value<Double> PLAYER_MARKER_HEIGHT_3D;
    public static final Value<Double> PLAYER_MARKER_SCALE_3D;
    public static final Value<Integer> BIOME_LABEL_3D_RANGE;
    public static final Value<Boolean> AUTO_HIDE_CONTOURS_3D;
    public static final Value<Boolean> KEEP_3D_TILES_IN_2D;

    // ---- performance ---------------------------------------------------------------------------
    public static final Value<Integer> TILE_RESIDENT_CAP;
    public static final Value<Integer> GPU_TEXTURE_BUDGET_MB;
    public static final Value<Integer> GPU_3D_TEXTURE_BUDGET_MB;
    public static final Value<Integer> GPU3D_BUILD_THREADS;
    public static final Value<Integer> GPU3D_BATCH_BUILD;
    public static final Value<Boolean> SKIP_WORLD_RENDER;
    public static final Value<Boolean> RELEASE_TEXTURES_ON_CLOSE;

    // ---- debug ---------------------------------------------------------------------------------
    public static final Value<Boolean> DEBUG_ENABLED;
    public static final Value<Boolean> DEBUG_REFRESH_CHAT;
    public static final Value<Boolean> DEBUG_VOXY_EVENTS;
    public static final Value<Boolean> DEBUG_TILE_TRACE;
    /** Debug: paint palette misses magenta and report their names/ids in chat (blocks style). */
    public static final Value<Boolean> DEBUG_MISSING_BLOCKS;

    // ---- config metadata -----------------------------------------------------------------------
    /**
     * Bumped when the shipped defaults change in a way that should replace old config files once.
     * A TOML file without the marker (or with an older one) is reset to the current defaults.
     * Ordinary default tweaks, new options and description edits must NOT bump this.
     */
    private static final int CONFIG_VERSION = 1;
    /** Stored copy of {@link #CONFIG_VERSION}; written to the TOML file. */
    public static final Value<Integer> CONFIG_VERSION_VALUE;
    /** True when the TOML on disk predates {@code configVersion} (checked before the spec loads). */
    private static boolean legacyConfigFile;
    private static boolean configChecked;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();

        b.comment("Retired options (no effect) / 已废弃选项").push("legacy");
        AUTO_REFRESH = new Value<>(b.define("autoRefresh", true), true);
        AUTO_REFRESH_MODE = new Value<>(b.define("autoRefreshMode", "gentle"), "gentle");
        GENTLE_BUDGET_MS_PER_10S = new Value<>(b.define("gentleBudgetMsPer10s", 100), 100);
        GENTLE_IDLE_SECONDS = new Value<>(b.define("gentleIdleSeconds", 2), 2);
        FRONTIER_DISTANCE_CHUNKS = new Value<>(b.define("frontierDistanceChunks", 16), 16);
        OPEN_TIME_FALLBACK_MINUTES = new Value<>(b.define("openTimeFallbackMinutes", 5), 5);
        IDLE_TIME_FALLBACK_MINUTES = new Value<>(b.define("idleTimeFallbackMinutes", 30), 30);
        FRONTIER_COOLDOWN_SECONDS = new Value<>(b.define("frontierCooldownSeconds", 15), 15);
        FRONTIER_BACKOFF_SECONDS = new Value<>(b.define("frontierBackoffSeconds", 60), 60);
        INCREMENTAL_MAX_CHANGED_PERCENT = new Value<>(b.define("incrementalMaxChangedPercent", 60), 60);
        INCREMENTAL_REFRESH = new Value<>(b.define("incrementalRefresh", true), true);
        INITIAL_REFRESH_DELAY_MINUTES = new Value<>(b.define("initialRefreshDelayMinutes", 3), 3);
        MAX_MAP_PIXELS = new Value<>(b.define("maxMapPixels", 120_000_000), 120_000_000);
        DEBUG_REFRESH_VERBOSE = new Value<>(b.define("debugRefreshVerbose", false), false);
        b.pop();

        b.comment("Interface / 界面").push("ui");
        SHOW_COORDINATES = new Value<>(b.comment("Show cursor coordinates at the bottom of the map screen")
                .define("showCoordinates", true), true);
        SHOW_HINT = new Value<>(b.comment("Show the control hint strip in the top-left corner")
                .define("showHint", true), true);
        HIDE_HUD = new Value<>(b.comment("Hide the game HUD (hotbar / chat / overlays) while the map is open, exactly like F1")
                .define("hideHud", true), true);
        SHOW_START_NOTICE = new Value<>(b.comment("Show the early-development / feedback notice when the map opens")
                .define("showStartNotice", true), true);
        ICON_BUTTONS = new Value<>(b.comment("Use compact icons instead of text for the map buttons (config, refresh, waypoints, track, render distance, biomes, contours)")
                .define("iconButtons", true), true);
        UI_THEME = new Value<>(b.comment("UI palette: azure, teal, violet, voxygreen or graphite (default)")
                .define("uiTheme", "graphite"), "graphite");
        TELEPORT_ENABLED = new Value<>(b.comment("Offer the teleport entry in the right-click menu")
                .define("teleportEnabled", true), true);
        DEFAULT_ZOOM = new Value<>(b.comment("Initial map zoom for new worlds (or when rememberZoom is off)")
                .defineInRange("defaultZoom", 0.5, 0.04, 8.0), 0.5);
        REMEMBER_ZOOM = new Value<>(b.comment("Remember the zoom level between map sessions")
                .define("rememberZoom", true), true);
        ARROW_STYLE = new Value<>(b.comment("Arrow marker style: clean or classic")
                .define("arrowStyle", "clean"), "clean");
        DEFAULT_STYLE = new Value<>(b.comment("Default palette: blocks, current, gradient, gmt, nautical, gradient-turbo, gradient-soft")
                .define("defaultStyle", "blocks"), "blocks");
        SHOW_BIOMES = new Value<>(b.comment("Show the biome boundary overlay when opening the map")
                .define("showBiomes", false), false);
        SHOW_RENDER_DISTANCE = new Value<>(b.comment("Show the player render distance as a yellow box")
                .define("showRenderDistance", true), true);
        XAERO_WAYPOINTS = new Value<>(b.comment("Draw Xaero's Minimap waypoints on the map (needs Xaero's Minimap)")
                .define("xaeroWaypoints", true), true);
        XAERO_WAYPOINT_LABELS = new Value<>(b.comment("Draw the waypoint names/initials next to the dots")
                .define("xaeroWaypointLabels", true), true);
        VOXY_WAYPOINTS = new Value<>(b.comment("Draw Voxy Map's own built-in waypoints on the map (stored in voxymap-waypoints)")
                .define("voxyWaypoints", true), true);
        VOXY_WAYPOINT_LABELS = new Value<>(b.comment("Draw the built-in waypoint names/initials next to the dots")
                .define("voxyWaypointLabels", true), true);
        VOXY_WAYPOINTS_IN_WORLD = new Value<>(b.comment("Show built-in waypoints in the world through Xaero's in-world renderer (requires Xaero's Minimap; read-only)")
                .define("voxyWaypointsInWorld", true), true);
        SHOW_WAYPOINTS = new Value<>(b.comment("Default Voxy Map waypoint visibility for new worlds only; each world stores its own switch in the waypoint manager, and Xaero's own in-world waypoints are never hidden")
                .define("showWaypoints", true), true);
        BIOME_LABEL_MIN_AREA = new Value<>(b.comment("Minimum biome region area (map pixels) needed to show its name")
                .defineInRange("biomeLabelMinArea", 600, 1, 5000), 600);
        BIOME_LABEL_BACKGROUND = new Value<>(b.comment("Draw a semi-transparent background behind biome labels")
                .define("biomeLabelBackground", true), true);
        b.pop();

        b.comment("Map drawing / 地图绘制").push("map");
        ADAPTIVE_COLOR_RAMP = new Value<>(b.comment("Stretch the land colour ramp to the world's actual height range")
                .define("adaptiveColorRamp", true), true);
        MIN_MAX_RAMP = new Value<>(b.comment("Land only: sea level (green) up to the map's highest point (white)")
                .define("landMaxRamp", true), true);
        DRAW_HILLSHADE = new Value<>(b.comment("Apply hillshade to the terrain")
                .define("drawHillshade", true), true);
        LIGHT_STRENGTH = new Value<>(b.comment("Sun light strength (0 = flat)")
                .defineInRange("lightStrength", 30, 0, 100), 30);
        LIGHT_AMBIENT = new Value<>(b.comment("Ambient light (0-100); higher = softer contrast")
                .defineInRange("lightAmbient", 20, 0, 100), 20);
        BIOME_COLORS = new Value<>(b.comment("Tint grass, leaves and water by biome in the block-color style")
                .define("biomeColors", true), true);
        DRAW_WATER_DEPTH = new Value<>(b.comment("Colour water by bathymetry depth")
                .define("drawWaterDepth", true), true);
        AUTO_SEA_LEVEL = new Value<>(b.comment("Read the sea level from the world (adapts to terrain mods)")
                .define("autoSeaLevel", true), true);
        SEA_LEVEL_OVERRIDE = new Value<>(b.comment("Sea level used when autoSeaLevel is disabled")
                .defineInRange("seaLevelOverride", 63, -2048, 2048), 63);
        DRAW_CONTOURS = new Value<>(b.comment("Draw contour lines on land")
                .define("drawContours", true), true);
        CONTOUR_DENSITY = new Value<>(b.comment("How many contour lines span the land height range")
                .defineInRange("contourDensity", 12, 1, 24), 12);
        MIN_CONTOUR_AREA = new Value<>(b.comment("Drop contour fragments smaller than this many pixels")
                .defineInRange("minContourArea", 256, 0, 1000), 256);
        WATER_BLUR = new Value<>(b.comment("Blur the water depth to smooth out sea-floor speckles")
                .define("waterBlur", true), true);
        WATER_BLUR_RADIUS = new Value<>(b.comment("Water blur radius in map pixels")
                .defineInRange("waterBlurRadius", 4, 1, 16), 4);
        WATER_BLUR_PASSES = new Value<>(b.comment("Water blur passes (more = smoother)")
                .defineInRange("waterBlurPasses", 1, 1, 5), 1);
        DENOISE = new Value<>(b.comment("Remove isolated height outliers on land")
                .define("denoise", false), false);
        FILL_HOLES = new Value<>(b.comment("Fill small interior data holes with the local median")
                .define("fillHoles", false), false);
        IGNORE_PLANT_HEIGHT = new Value<>(b.comment(
                "Ignore the height of grass, ferns and bushes so only the ground below them is shown")
                .define("ignorePlantHeight", false), false);
        b.pop();

        b.comment("Data and refresh / 数据与刷新").push("data");
        LIVE_TILES = new Value<>(b.comment("Event-driven tile updates for newly explored chunks")
                .define("liveTiles", true), true);
        MAP_SCALE = new Value<>(b.comment("Map scale: 1 to 1/8 (blocks per pixel)")
                .defineInRange("mapScale", 1, 1, 8), 1);
        MAX_LOD_LEVEL = new Value<>(b.comment("Highest Voxy LOD level to merge (0-4)")
                .defineInRange("maxLodLevel", 4, 0, 4), 4);
        CACHE_KEEP_COUNT = new Value<>(b.comment("How many world caches to keep")
                .defineInRange("cacheKeepCount", 5, 1, 100), 5);
        DISK_CACHE_MAX_MB = new Value<>(b.comment("Disk .vxt cache soft limit in MB")
                .defineInRange("diskCacheMaxMb", 8192, 256, 65536), 8192);
        b.pop();

        b.comment("3D view / 3D 视图").push("view3d");
        FOV_3D = new Value<>(b.comment("3D camera field of view in degrees")
                .defineInRange("fov3d", 55, 30, 110), 55);
        VERTICAL_SCALE_3D = new Value<>(b.comment("Vertical exaggeration of the 3D terrain")
                .defineInRange("verticalScale3d", 1.0, 0.1, 3.0), 1.0);
        MIN_DISTANCE_3D = new Value<>(b.comment("Closest 3D camera distance")
                .defineInRange("minDistance3d", 64, 16, 4096), 64);
        MAX_DISTANCE_3D = new Value<>(b.comment("Farthest 3D camera distance")
                .defineInRange("maxDistance3d", 8192, 512, 32768), 8192);
        ROTATE_SENS_3D = new Value<>(b.comment("3D orbit sensitivity")
                .defineInRange("rotateSens3d", 2.0, 0.2, 5.0), 2.0);
        PAN_SENS_3D = new Value<>(b.comment("3D pan sensitivity")
                .defineInRange("panSens3d", 2.0, 0.2, 5.0), 2.0);
        ZOOM_SENS_3D = new Value<>(b.comment("3D zoom sensitivity")
                .defineInRange("zoomSens3d", 1.0, 0.2, 5.0), 1.0);
        REMEMBER_3D_VIEW = new Value<>(b.comment("Remember the 3D camera per world")
                .define("remember3dView", true), true);
        GPU_TERRAIN_NEAR_DISTANCE = new Value<>(b.comment("Near mesh precision distance (blocks)")
                .defineInRange("gpuTerrainNearDistance", 768, 64, 4096), 768);
        GPU_TERRAIN_MID_DISTANCE = new Value<>(b.comment("Mid mesh precision distance (blocks)")
                .defineInRange("gpuTerrainMidDistance", 2048, 256, 16384), 2048);
        GPU_TERRAIN_NEAR_STEP = new Value<>(b.comment("Near mesh step (map pixels per vertex, must divide 256)")
                .defineInRange("gpuTerrainNearStep", 1, 1, 256), 1);
        GPU_TERRAIN_MID_STEP = new Value<>(b.comment("Mid mesh step (map pixels per vertex, must divide 256)")
                .defineInRange("gpuTerrainMidStep", 4, 1, 256), 4);
        GPU_TERRAIN_FAR_STEP = new Value<>(b.comment("Far mesh step (map pixels per vertex, must divide 256)")
                .defineInRange("gpuTerrainFarStep", 32, 1, 256), 32);
        GPU_TERRAIN_SKIRT_DEPTH = new Value<>(b.comment("Vertical skirt depth that hides LOD seams")
                .defineInRange("gpuTerrainSkirtDepth", 16, 0, 64), 16);
        GPU_TERRAIN_HYSTERESIS_PCT = new Value<>(b.comment("Distance hysteresis percent between mesh steps")
                .defineInRange("gpuTerrainHysteresisPct", 15, 0, 50), 15);
        GPU_TERRAIN_VOXEL = new Value<>(b.comment(
                "Experimental: show near 3D terrain as blocky voxel columns (flat tops + side walls)")
                .define("gpuTerrainVoxel", true), true);
        ADVANCED_3D_RENDER = new Value<>(b.comment(
                "Advanced 3D rendering: ambient occlusion and shaded sides, plus sky and fog for the blocks style")
                .define("advanced3dRender", true), true);
        ADVANCED_3D_AO = new Value<>(b.comment("Ambient occlusion strength (0 = off)")
                .defineInRange("advanced3dAo", 50, 0, 100), 50);
        FOG_DISTANCE_3D = new Value<>(b.comment(
                "How far the horizontal fog of the advanced 3D view reaches, in blocks (blocks style only)")
                .defineInRange("fogDistance3d", 10000, 1000, 60000), 10000);
        PLAYER_MARKER_HEIGHT_3D = new Value<>(b.comment("3D player marker height above the terrain")
                .defineInRange("playerMarkerHeight3d", 50.0, 0.0, 200.0), 50.0);
        PLAYER_MARKER_SCALE_3D = new Value<>(b.comment("3D player marker scale")
                .defineInRange("playerMarkerScale3d", 2.5, 0.0, 5.0), 2.5);
        BIOME_LABEL_3D_RANGE = new Value<>(b.comment("Horizontal range (blocks) for 3D biome labels")
                .defineInRange("biomeLabel3dRange", 3000, 200, 20000), 3000);
        AUTO_HIDE_CONTOURS_3D = new Value<>(b.comment(
                "Temporarily hide the contour lines while in the 3D view, without changing the saved setting")
                .define("autoHideContours3d", true), true);
        KEEP_3D_TILES_IN_2D = new Value<>(b.comment("Keep built GPU terrain when returning to 2D")
                .define("keep3dTilesIn2d", true), true);
        b.pop();

        b.comment("Performance / 性能").push("perf");
        TILE_RESIDENT_CAP = new Value<>(b.comment("Soft resident tile cap")
                .defineInRange("tileResidentCap", 1024, 64, 65536), 1024);
        GPU_TEXTURE_BUDGET_MB = new Value<>(b.comment("2D tile-texture VRAM budget in MB")
                .defineInRange("gpuTextureBudgetMb", 512, 16, 4096), 512);
        GPU_3D_TEXTURE_BUDGET_MB = new Value<>(b.comment(
                "3D atlas VRAM budget in MB (independent of the 2D tile budget)")
                .defineInRange("gpu3dTextureBudgetMb", 512, 16, 4096), 512);
        GPU3D_BUILD_THREADS = new Value<>(b.comment("3D mesh build threads (0 = automatic)")
                .defineInRange("gpu3dBuildThreads", 0, 0, 16), 0);
        GPU3D_BATCH_BUILD = new Value<>(b.comment("3D mesh uploads per frame")
                .defineInRange("gpu3dBatchBuild", 16, 1, 32), 16);
        SKIP_WORLD_RENDER = new Value<>(b.comment("Skip rendering the world while the map is open")
                .define("skipWorldRender", true), true);
        RELEASE_TEXTURES_ON_CLOSE = new Value<>(b.comment("Release map textures when closing the map")
                .define("releaseTexturesOnClose", true), true);
        b.pop();

        b.comment("Debug / 调试").push("debug");
        DEBUG_ENABLED = new Value<>(b.comment("Debug: press Q in the map screen to toggle the debug panel")
                .define("debugEnabled", true), true);
        DEBUG_REFRESH_CHAT = new Value<>(b.comment("Print a compact refresh report to the chat")
                .define("debugRefreshChat", false), false);
        DEBUG_VOXY_EVENTS = new Value<>(b.comment("Observe Voxy's live section dirty callbacks")
                .define("debugVoxyEvents", false), false);
        DEBUG_TILE_TRACE = new Value<>(b.comment("Write a per-tile lifecycle trace to logs/")
                .define("debugTileTrace", false), false);
        DEBUG_MISSING_BLOCKS = new Value<>(b.comment(
                "In the blocks style, paint blocks with no palette colour magenta and list their names/ids in chat")
                .define("debugMissingBlocks", false), false);
        b.pop();

        // Kept out of the config screen: the loader loads/validates the TOML before the client
        // reaches the menu, so this only records which defaults the file was written with.
        b.comment("Config metadata / 配置元数据（请勿手动修改）").push("meta");
        CONFIG_VERSION_VALUE = new Value<>(b.comment(
                "Config version; an older value (or a file without this key) resets every option once")
                .defineInRange("configVersion", CONFIG_VERSION, 0, 10000), CONFIG_VERSION);
        b.pop();

        SPEC = b.build();
    }

    private VoxyMapConfig() {
    }

    /**
     * Typed config entry that mirrors the 26.2 {@code VoxyMapConfig.Value} contract on top of a
     * NeoForge {@link ModConfigSpec.ConfigValue}.
     */
    public static final class Value<T> {
        private final ModConfigSpec.ConfigValue<T> spec;
        private final T defaultValue;

        private Value(ModConfigSpec.ConfigValue<T> spec, T defaultValue) {
            this.spec = spec;
            this.defaultValue = defaultValue;
        }

        /** factory default, used by the config screen's reset button */
        public T getDefault() {
            return defaultValue;
        }

        public T get() {
            return spec.get();
        }

        @SuppressWarnings("unchecked")
        public void set(Object v) {
            if (v == null) return;
            spec.set((T) coerce(v));
        }

        private Object coerce(Object v) {
            if (defaultValue instanceof Boolean) return Boolean.parseBoolean(v.toString());
            if (defaultValue instanceof Integer) return Integer.parseInt(v.toString());
            if (defaultValue instanceof Double) return Double.parseDouble(v.toString());
            return v.toString();
        }
    }

    /** Persist the current values to the TOML file (called by the config screen's Apply/Done). */
    public static void save() {
        SPEC.save();
    }

    /**
     * Records whether the TOML on disk predates {@code configVersion}. Must run before the spec is
     * registered: once NeoForge has loaded the file it rewrites missing keys with their defaults,
     * so the raw file is the only place that still knows the config is old.
     */
    public static void inspectConfigFile() {
        try {
            java.nio.file.Path file = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get()
                    .resolve("voxymap-client.toml");
            if (java.nio.file.Files.isRegularFile(file)) {
                String text = java.nio.file.Files.readString(file);
                legacyConfigFile = !text.contains("configVersion");
            }
        } catch (Throwable t) {
            System.err.println("[voxymap] could not inspect the config file: " + t);
        }
    }

    /**
     * Implements the 26.2 config-version rule on the TOML backend: a file written by an older build
     * (no marker, or a lower {@code configVersion}) is replaced by the current defaults exactly once.
     * Called after the spec has loaded, so setting values here is legal.
     */
    public static void load() {
        if (configChecked) return;
        configChecked = true;
        int stored = CONFIG_VERSION_VALUE.get();
        if (!legacyConfigFile && stored >= CONFIG_VERSION) return;
        System.out.println("[voxymap] old config version " + (legacyConfigFile ? "<missing>" : stored)
                + " -> resetting to defaults (v" + CONFIG_VERSION + ")");
        for (java.lang.reflect.Field f : VoxyMapConfig.class.getDeclaredFields()) {
            if (f.getType() != Value.class) continue;
            if (f.isAnnotationPresent(Deprecated.class)) continue;
            try {
                f.setAccessible(true);
                Value<?> v = (Value<?>) f.get(null);
                if (v != null && v != CONFIG_VERSION_VALUE) v.set(v.getDefault());
            } catch (Exception ignored) {
            }
        }
        CONFIG_VERSION_VALUE.set(CONFIG_VERSION);
        SPEC.save();
    }
}
