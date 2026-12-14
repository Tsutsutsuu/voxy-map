package com.voxymap;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Optional bridge to Xaero's Minimap, by reflection only.
 *
 * <p>voxy-map must not depend on Xaero: the mod has to load and work when Xaero is absent, and it
 * has to survive Xaero version bumps. Everything is therefore looked up lazily, in two independent
 * capability groups (drawing / adding), and every failure degrades to "feature off" with one log
 * line instead of breaking the map.</p>
 *
 * <p>The lookup chain mirrors what Xaero itself does (see its {@code AddWaypointFunction}):</p>
 * <pre>
 * BuiltInHudModules.MINIMAP.getCurrentSession()      -> MinimapSession   (null outside a world)
 *   .getWorldManager().getCurrentWorld()             -> MinimapWorld
 *   .getIterableWaypointSets()                       -> WaypointSet...
 *   .getWaypoints()                                  -> Waypoint...
 * </pre>
 *
 * <p><b>Version note:</b> this chain was verified against the installed Xaero 26.6.2 jar. The
 * 1.21.1 26.6.0 build is different again ({@code XaeroMinimapSession.getWaypointsManager()} /
 * {@code WaypointWorld.getSets()}), and the NeoForge tree keeps its own copy for exactly that
 * reason - re-verify against the jar you ship with rather than trusting another loader's copy.</p>
 *
 * <p><b>Timing is the fragile part.</b> Loading a Xaero class with {@code Class.forName(name)} runs
 * its static initialiser, and Xaero's statics dereference its platform helper (game directory). If
 * that happens before the game is ready, the initialiser throws and the JVM marks the class as
 * erroneous for the rest of the session. The probe therefore loads classes with
 * {@code initialize = false} and retries transient failures with a short backoff.</p>
 */
public final class XaeroWaypoints {
    public static final String MOD_ID = "xaerominimap";
    /**
     * Console tracing for the bridge. Quiet unless the mod's own "debug" config option is on, so a
     * release build logs nothing while a report can still get the full stage-by-stage trace without
     * a rebuild. Genuine failures are logged unconditionally (once each).
     */
    private static boolean debug() {
        try {
            return VoxyMapConfig.DEBUG_ENABLED.get();
        } catch (Throwable t) {
            return false;
        }
    }
    /** Retry delay after a transient probe failure (a static initialiser ran too early). */
    private static final long PROBE_RETRY_NANOS = 2_000_000_000L;

    /** One waypoint as drawn on the map (name already localized, colour already resolved). */
    public static final class Wp {
        /** Stable within one snapshot, used by the manager to keep its selection. */
        public final String id;
        public final String name;
        /** Raw Xaero name (may be a translation key); what the edit form writes back. */
        public final String rawName;
        public final String initials;
        public final int x;
        public final int y;
        public final int z;
        public final int rgb;
        public final boolean server;
        /** False when the waypoint has no meaningful Y (Xaero's "y not included"): draw on terrain. */
        public final boolean hasY;
        public final String setName;
        public final boolean disabled;
        public final boolean temporary;
        final Object handle;
        final Object setHandle;
        final Object worldHandle;
        final Object sessionHandle;

        Wp(String id, String name, String rawName, String initials, int x, int y, int z, int rgb,
           boolean server, boolean hasY, String setName, boolean disabled, boolean temporary,
           Object handle, Object setHandle, Object worldHandle, Object sessionHandle) {
            this.id = id;
            this.name = name;
            this.rawName = rawName;
            this.initials = initials;
            this.x = x;
            this.y = y;
            this.z = z;
            this.rgb = rgb;
            this.server = server;
            this.hasY = hasY;
            this.setName = setName;
            this.disabled = disabled;
            this.temporary = temporary;
            this.handle = handle;
            this.setHandle = setHandle;
            this.worldHandle = worldHandle;
            this.sessionHandle = sessionHandle;
        }

        /** True when this entry belongs to a normal, persistent Xaero waypoint we may edit/delete. */
        public boolean editableFields() {
            return !server && !temporary && handle != null && setHandle != null
                    && worldHandle != null && sessionHandle != null;
        }
    }

    private static boolean probed;
    private static boolean usable;
    private static boolean dialogProbed;
    private static boolean dialogUsable;
    private static boolean logged;
    private static int probeFailures;
    private static long lastProbeFailureNanos;
    /** Last waypoint count written to the log (only changes are logged). */
    private static int lastLoggedCount = -1;
    /** States already logged once, so a repeating condition cannot spam the log. */
    private static final Set<String> LOGGED_STATES = new java.util.HashSet<>();

    private static void dbgOnce(String state, String message) {
        if (!debug()) return;
        if (LOGGED_STATES.add(state)) System.out.println("[voxymap] " + message);
    }

    private static void clearDbg(String state) {
        LOGGED_STATES.remove(state);
    }

    // --- drawing capability ------------------------------------------------------------------
    private static Field fBuiltInMinimap;        // BuiltInHudModules.MINIMAP (static HudModule)
    private static Method mGetCurrentSession;    // HudModule.getCurrentSession()
    private static Method mGetWorldManager;      // MinimapSession.getWorldManager()
    private static Method mGetCurrentWorld;      // MinimapWorldManager.getCurrentWorld()
    private static Method mGetWaypointSets;      // MinimapWorld.getIterableWaypointSets()
    private static Method mSetGetWaypoints;      // WaypointSet.getWaypoints()
    private static Method mGetName;
    /** 26.6.2 dropped getLocalizedName; older builds still have it, so it is optional. */
    private static Method mGetLocalizedName;
    private static Method mGetInitials;
    private static Method mGetX;
    private static Method mGetY;
    private static Method mGetZ;
    /** {@code Waypoint.getColor()} is the palette ordinal; {@code getActualColor()} is often 0. */
    private static Method mGetColor;
    /** ARGB per palette ordinal, resolved once from the WaypointColor enum. */
    private static int[] palette;
    private static Method mIsDisabled;
    private static Method mIsServerWaypoint;
    private static Method mIsYIncluded;
    private static Method mIsTemporary;

    // --- waypoint management capability (edit / delete / save through Xaero's own objects) ----
    private static boolean manageProbed;
    private static boolean manageUsable;
    private static String lastError = "";
    private static Method mSetGetName;
    private static Method mSetRemove;
    private static Method mSetAdd;
    private static Method mSetNameSet;
    private static Method mSetXSet;
    private static Method mSetYSet;
    private static Method mSetZSet;
    private static Method mSetColorSet;
    private static Method mSetDisabledSet;
    private static Method mSetYIncludedSet;
    private static Method mGetWorldManagerIO;
    private static Method mSaveWorld;

    // --- add-waypoint dialog capability ------------------------------------------------------
    private static Constructor<?> ctorAddWaypoint;
    private static Field fHudModInstance;        // HudMod.INSTANCE
    private static Method mGetSettings;          // HudMod.getSettings()
    private static Method mWaypointsGui;         // ModSettings.waypointsGUI(MinimapSession)
    private static Method mGetWorldState;        // MinimapSession.getWorldState()
    private static Method mGetCurrentWorldPath;  // MinimapWorldState.getCurrentWorldPath()
    private static Method mGetRoot;              // XaeroPath.getRoot()
    private static Method mGetCurrentSetId;      // MinimapWorld.getCurrentWaypointSetId()

    private XaeroWaypoints() {
    }

    /** True when Xaero's Minimap is installed (regardless of whether the bridge resolved). */
    public static boolean installed() {
        return FabricLoader.getInstance().isModLoaded(MOD_ID);
    }

    /** True when Xaero's Minimap is installed and the read path resolved. */
    public static boolean available() {
        probe();
        return usable;
    }

    /** True when Xaero's own add-waypoint dialog can be opened (a subset of {@link #available()}). */
    public static boolean dialogAvailable() {
        probe();
        probeDialog();
        return usable && dialogUsable;
    }

    /**
     * Loads a Xaero class <b>without initialising it</b>: {@code getMethod} only needs the linked
     * class, and running Xaero's static initialisers from our probe is what used to brick the bridge
     * (see the class javadoc).
     */
    private static Class<?> xaeroClass(String name) throws ClassNotFoundException {
        return Class.forName(name, false, XaeroWaypoints.class.getClassLoader());
    }

    private static void probe() {
        if (probed) return;
        if (probeFailures > 0 && System.nanoTime() - lastProbeFailureNanos < PROBE_RETRY_NANOS) return;
        if (!installed()) {
            probed = true;
            return;
        }
        try {
            Class<?> cHudModule = xaeroClass("xaero.hud.module.HudModule");
            Class<?> cBuiltIn = xaeroClass("xaero.hud.minimap.BuiltInHudModules");
            Class<?> cMinimapSession = xaeroClass("xaero.hud.minimap.module.MinimapSession");
            Class<?> cWorldManager = xaeroClass("xaero.hud.minimap.world.MinimapWorldManager");
            Class<?> cWorld = xaeroClass("xaero.hud.minimap.world.MinimapWorld");
            Class<?> cSet = xaeroClass("xaero.hud.minimap.waypoint.set.WaypointSet");
            Class<?> cWaypoint = xaeroClass("xaero.common.minimap.waypoints.Waypoint");

            fBuiltInMinimap = cBuiltIn.getField("MINIMAP");
            mGetCurrentSession = cHudModule.getMethod("getCurrentSession");
            mGetWorldManager = cMinimapSession.getMethod("getWorldManager");
            mGetCurrentWorld = cWorldManager.getMethod("getCurrentWorld");
            mGetWaypointSets = cWorld.getMethod("getIterableWaypointSets");
            mSetGetWaypoints = cSet.getMethod("getWaypoints");

            mGetName = cWaypoint.getMethod("getName");
            try {
                mGetLocalizedName = cWaypoint.getMethod("getLocalizedName");
            } catch (Throwable ignored) {
                mGetLocalizedName = null;
            }
            mGetInitials = cWaypoint.getMethod("getInitials");
            mGetX = cWaypoint.getMethod("getX");
            mGetY = cWaypoint.getMethod("getY");
            mGetZ = cWaypoint.getMethod("getZ");
            mGetColor = cWaypoint.getMethod("getColor");
            mIsDisabled = cWaypoint.getMethod("isDisabled");
            mIsServerWaypoint = cWaypoint.getMethod("isServerWaypoint");
            mIsYIncluded = cWaypoint.getMethod("isYIncluded");
            palette = readPalette();
            usable = true;
            probed = true;
            probeFailures = 0;
            if (debug()) {
                System.out.println("[voxymap] xaero bridge ready (localizedName="
                        + (mGetLocalizedName != null) + ")");
            }
        } catch (ClassNotFoundException e) {
            // A missing class will never appear later: give up for this session, once.
            probed = true;
            disable("probe (class missing)", e);
        } catch (Throwable t) {
            // Transient (a static initialiser ran before the game was ready): retry with backoff.
            probeFailures++;
            lastProbeFailureNanos = System.nanoTime();
            if (!logged) {
                logged = true;
                System.out.println("[voxymap] xaero probe failed, will retry: " + t);
            }
        }
        if (usable) {
            probeManagement();
            probeDialog();
        }
    }

    /**
     * Resolves the management capability independently of reading and the add dialog: an older
     * Xaero build without these accessors keeps the map drawing working and simply makes Xaero
     * rows read-only in the manager.
     */
    private static void probeManagement() {
        if (!usable || manageProbed) return;
        manageProbed = true;
        try {
            Class<?> cMinimapSession = xaeroClass("xaero.hud.minimap.module.MinimapSession");
            Class<?> cWorld = xaeroClass("xaero.hud.minimap.world.MinimapWorld");
            Class<?> cSet = xaeroClass("xaero.hud.minimap.waypoint.set.WaypointSet");
            Class<?> cWaypoint = xaeroClass("xaero.common.minimap.waypoints.Waypoint");
            mSetGetName = cSet.getMethod("getName");
            mSetRemove = cSet.getMethod("remove", cWaypoint);
            mSetAdd = cSet.getMethod("add", cWaypoint);
            mSetNameSet = cWaypoint.getMethod("setName", String.class);
            mSetXSet = cWaypoint.getMethod("setX", int.class);
            mSetYSet = cWaypoint.getMethod("setY", int.class);
            mSetZSet = cWaypoint.getMethod("setZ", int.class);
            mSetColorSet = cWaypoint.getMethod("setColor", int.class);
            mSetDisabledSet = cWaypoint.getMethod("setDisabled", boolean.class);
            try {
                mSetYIncludedSet = cWaypoint.getMethod("setYIncluded", boolean.class);
            } catch (Throwable ignored) {
                mSetYIncludedSet = null;
            }
            try {
                mIsTemporary = cWaypoint.getMethod("isTemporary");
            } catch (Throwable ignored) {
                mIsTemporary = null;
            }
            mGetWorldManagerIO = cMinimapSession.getMethod("getWorldManagerIO");
            Class<?> cIo = mGetWorldManagerIO.getReturnType();
            mSaveWorld = cIo.getMethod("saveWorld", cWorld);
            manageUsable = true;
            if (debug()) System.out.println("[voxymap] xaero waypoint management ready");
        } catch (Throwable t) {
            manageUsable = false;
            System.out.println("[voxymap] xaero waypoint management unavailable: " + t);
        }
    }

    private static void probeDialog() {
        if (!usable || dialogProbed) return;
        try {
            Class<?> cHudMod = xaeroClass("xaero.common.HudMod");
            Class<?> cSettings = xaeroClass("xaero.common.settings.ModSettings");
            Class<?> cMinimapSession = xaeroClass("xaero.hud.minimap.module.MinimapSession");
            Class<?> cWorldState = xaeroClass("xaero.hud.minimap.world.state.MinimapWorldState");
            Class<?> cWorld = xaeroClass("xaero.hud.minimap.world.MinimapWorld");
            Class<?> cPath = xaeroClass("xaero.hud.path.XaeroPath");
            Class<?> cAdd = xaeroClass("xaero.common.gui.GuiAddWaypoint");

            fHudModInstance = cHudMod.getField("INSTANCE");
            mGetSettings = cHudMod.getMethod("getSettings");
            mWaypointsGui = cSettings.getMethod("waypointsGUI", cMinimapSession);
            mGetWorldState = cMinimapSession.getMethod("getWorldState");
            mGetCurrentWorldPath = cWorldState.getMethod("getCurrentWorldPath");
            mGetRoot = cPath.getMethod("getRoot");
            mGetCurrentSetId = cWorld.getMethod("getCurrentWaypointSetId");

            // (HudMod, MinimapSession, Screen parent, Screen escape, ArrayList<Waypoint>,
            //  XaeroPath root, MinimapWorld defaultWorld, String fromSet, boolean adding,
            //  boolean hasForcedPlayerPos, int fx, int fy, int fz, double fScale,
            //  MinimapWorld forcedCoordSrcWorld)
            ctorAddWaypoint = cAdd.getConstructor(cHudMod, cMinimapSession, Screen.class, Screen.class,
                    ArrayList.class, cPath, cWorld, String.class, boolean.class,
                    boolean.class, int.class, int.class, int.class, double.class, cWorld);
            dialogProbed = true;
            dialogUsable = true;
            if (debug()) System.out.println("[voxymap] xaero add-waypoint dialog ready");
        } catch (Throwable t) {
            if (t instanceof ClassNotFoundException) {
                dialogProbed = true;
                dialogUsable = false;
            }
            if (!logged) {
                logged = true;
                System.out.println("[voxymap] xaero add-waypoint dialog unavailable: " + t);
            }
        }
    }

    /**
     * The waypoints of the world the player is currently in, over all of its sets, de-duplicated.
     * Empty when Xaero is missing, the player is not in a world, or anything failed.
     */
    public static List<Wp> snapshot() {
        return snapshotInternal(false);
    }

    /**
     * All waypoints including Xaero's disabled ones, with the handles the manager needs to edit
     * or delete them. Independent of {@code xaeroWaypoints}: hiding the overlay must not hide
     * them from the manager.
     */
    public static List<Wp> snapshotForManagement() {
        return snapshotInternal(true);
    }

    private static List<Wp> snapshotInternal(boolean includeDisabled) {
        if (!available()) return List.of();
        try {
            Object minimap = currentMinimapSession();
            if (minimap == null) {
                dbgOnce("no-session", "xaero read: no minimap session yet");
                return List.of();
            }
            Object manager = mGetWorldManager.invoke(minimap);
            Object world = manager == null ? null : mGetCurrentWorld.invoke(manager);
            if (world == null) {
                dbgOnce("no-world", "xaero read: no current world yet"
                        + " (manager=" + (manager != null) + ")");
                return List.of();
            }
            clearDbg("no-session");
            clearDbg("no-world");

            List<Wp> out = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            int setCount = 0;
            Object sets = mGetWaypointSets.invoke(world);
            Iterable<?> iterable;
            if (sets instanceof Map<?, ?> map) {
                iterable = map.values();
            } else if (sets instanceof Iterable<?> it) {
                iterable = it;
            } else {
                return List.of();
            }
            for (Object set : iterable) {
                if (set == null) continue;
                setCount++;
                String setName = "";
                try {
                    if (mSetGetName != null) setName = String.valueOf(mSetGetName.invoke(set));
                } catch (Throwable ignored) {
                }
                Object waypoints = mSetGetWaypoints.invoke(set);
                if (!(waypoints instanceof Iterable<?> ws)) continue;
                for (Object wp : ws) add(out, seen, wp, set, world, minimap, setName, includeDisabled);
            }
            if (debug() && out.size() != lastLoggedCount) {
                lastLoggedCount = out.size();
                System.out.println("[voxymap] xaero waypoints: " + out.size() + " (sets=" + setCount + ")");
            }
            return out;
        } catch (Throwable t) {
            // transient failures (world still loading) must not disable the feature for the session
            if (!logged) {
                logged = true;
                System.out.println("[voxymap] xaero waypoint read failed: " + t);
            }
            return List.of();
        }
    }

    private static void add(List<Wp> out, Set<String> seen, Object wp, Object set, Object world,
                            Object session, String setName, boolean includeDisabled) throws Exception {
        if (wp == null) return;
        boolean disabled = Boolean.TRUE.equals(mIsDisabled.invoke(wp));
        if (disabled && !includeDisabled) return;
        int x = (Integer) mGetX.invoke(wp);
        int y = (Integer) mGetY.invoke(wp);
        int z = (Integer) mGetZ.invoke(wp);
        String name = localized(wp);
        if (!seen.add(x + ":" + y + ":" + z + ":" + name)) return;
        int rgb = colorOf((Integer) mGetColor.invoke(wp));
        boolean server = Boolean.TRUE.equals(mIsServerWaypoint.invoke(wp));
        boolean hasY = Boolean.TRUE.equals(mIsYIncluded.invoke(wp));
        boolean temporary = false;
        if (mIsTemporary != null) {
            try {
                temporary = Boolean.TRUE.equals(mIsTemporary.invoke(wp));
            } catch (Throwable ignored) {
            }
        }
        String rawName = name;
        try {
            Object raw = mGetName.invoke(wp);
            if (raw instanceof String s) rawName = s;
        } catch (Throwable ignored) {
        }
        String id = (setName == null ? "" : setName) + "|" + System.identityHashCode(wp);
        out.add(new Wp(id, name, rawName, initials(wp), x, y, z, rgb, server, hasY,
                setName == null ? "" : setName, disabled, temporary, wp, set, world, session));
    }

    /**
     * Resolves the palette ordinal to RGB. Xaero keeps the colour as a {@code WaypointColor} enum
     * ordinal ({@code getColor()}); the {@code getActualColor()} field is only populated for custom
     * colours and reads as 0 (black) for ordinary waypoints — which is exactly what made every
     * waypoint on the map black.
     */
    private static int colorOf(int index) {
        int[] table = palette;
        if (table != null && index >= 0 && index < table.length) {
            return table[index] & 0xFFFFFF;
        }
        return 0xFFFFFF;
    }

    private static int[] readPalette() {
        try {
            Class<?> cColor = xaeroClass("xaero.hud.minimap.waypoint.WaypointColor");
            Object[] values = (Object[]) cColor.getMethod("values").invoke(null);
            Method hex = cColor.getMethod("getHex");
            int[] table = new int[values.length];
            for (int i = 0; i < values.length; i++) {
                table[i] = (Integer) hex.invoke(values[i]);
            }
            return table;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Xaero stores deathpoints and other built-ins as translation keys ({@code gui.xaero_deathpoint}),
     * so the raw name is run through the language table; ordinary names come back unchanged.
     * Builds that still expose {@code getLocalizedName()} are preferred (26.6.2 dropped it).
     */
    private static String localized(Object wp) {
        if (mGetLocalizedName != null) {
            try {
                Object n = mGetLocalizedName.invoke(wp);
                if (n instanceof String s && !s.isEmpty()) return s;
            } catch (Throwable ignored) {
            }
        }
        try {
            Object n = mGetName.invoke(wp);
            if (n instanceof String s && !s.isEmpty()) {
                return Component.translatable(s).getString();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String initials(Object wp) {
        try {
            Object n = mGetInitials.invoke(wp);
            if (n instanceof String s && !s.isEmpty()) return s;
        } catch (Throwable ignored) {
        }
        String name = localized(wp);
        return name.isEmpty() ? "?" : name.substring(0, Math.min(2, name.length()));
    }

    /**
     * Opens Xaero's own "add waypoint" dialog with {@code x/y/z} pre-filled. The user then picks
     * name / colour / set and confirms, and Xaero
     * saves the waypoint into the player's own waypoint set — a plain third-party API waypoint
     * would only live in memory.
     *
     * @return true when the dialog was opened
     */
    public static boolean openAddDialog(Screen parent, int x, int y, int z) {
        if (!dialogAvailable()) return false;
        try {
            Object minimap = currentMinimapSession();
            Object mod = fHudModInstance.get(null);
            if (minimap == null || mod == null) {
                if (debug()) System.out.println("[voxymap] xaero dialog: no session yet");
                return false;
            }

            // Xaero's own gate (fair-play editions / settings can forbid waypoint editing)
            Object settings = mGetSettings.invoke(mod);
            Object allowed = settings == null ? null : mWaypointsGui.invoke(settings, minimap);
            if (Boolean.FALSE.equals(allowed)) {
                if (debug()) System.out.println("[voxymap] xaero dialog: editing disabled in Xaero");
                return false;
            }

            Object state = mGetWorldState.invoke(minimap);
            Object path = state == null ? null : mGetCurrentWorldPath.invoke(state);
            Object root = path == null ? null : mGetRoot.invoke(path);
            Object manager = mGetWorldManager.invoke(minimap);
            Object world = manager == null ? null : mGetCurrentWorld.invoke(manager);
            if (root == null || world == null) {
                if (debug()) System.out.println("[voxymap] xaero dialog: no world path yet");
                return false;
            }
            Object fromSet = mGetCurrentSetId.invoke(world);

            // ScreenBase(parent, escape): Xaero's own key-bind path passes null for both, and the
            // dialog then returns to the game when it closes. Passing the calling map screen here
            // made the open path unreliable (the map's removed()/re-init chain runs while the
            // third-party screen is still initialising), so stay on the exact shape Xaero uses.
            if (debug()) System.out.println("[voxymap] xaero dialog: constructing");
            Object screen = ctorAddWaypoint.newInstance(mod, minimap, null, null,
                    new ArrayList<>(), root, world, fromSet,
                    true,          // adding
                    true, x, y, z, 1.0D, world);   // pre-filled coordinates
            if (debug()) System.out.println("[voxymap] xaero dialog: constructed");

            // Gui.setScreen, not Minecraft.setScreenAndShow: the latter also renders a frame
            // synchronously (renderFrame(false)), which nests a full render inside our mouse-click
            // handling while another mod's screen is still initialising. Xaero itself only sets the
            // screen and lets the normal frame draw it.
            BlazeCompat.openScreen((Screen) screen);
            if (debug()) System.out.println("[voxymap] xaero dialog: screen set");
            return true;
        } catch (Throwable t) {
            // A failed open must not cost the (working) waypoint read path: keep `usable`, drop the
            // dialog capability for this session and leave the map's GUI state clean.
            System.out.println("[voxymap] xaero dialog failed: " + t);
            if (debug()) t.printStackTrace();
            dialogUsable = false;
            return false;
        }
    }

    /** True when the management accessors resolved. Reading/drawing does not depend on this. */
    public static boolean managementAvailable() {
        probe();
        return usable && manageUsable;
    }

    /** Why the last management call failed: "", "unavailable", "readonly", "permission", "invalid", "io". */
    public static String lastErrorKey() {
        return lastError;
    }

    /** Xaero's own editing gate ({@code ModSettings.waypointsGUI}), read through reflection. */
    public static boolean editingAllowed() {
        if (!available() || !manageUsable) return false;
        probeDialog();
        if (fHudModInstance == null || mGetSettings == null || mWaypointsGui == null) return false;
        try {
            Object minimap = currentMinimapSession();
            Object mod = fHudModInstance.get(null);
            if (minimap == null || mod == null) return false;
            Object settings = mGetSettings.invoke(mod);
            Object allowed = settings == null ? null : mWaypointsGui.invoke(settings, minimap);
            return !Boolean.FALSE.equals(allowed);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean saveWorld(Object session, Object world) throws Exception {
        if (session == null || world == null || mGetWorldManagerIO == null || mSaveWorld == null) return false;
        Object io = mGetWorldManagerIO.invoke(session);
        if (io == null) return false;
        mSaveWorld.invoke(io, world);
        return true;
    }

    private static int nearestPaletteIndex(int rgb) {
        int[] table = palette;
        if (table == null || table.length == 0) return -1;
        int c = rgb & 0xFFFFFF;
        int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
        int best = 0;
        long bestD = Long.MAX_VALUE;
        for (int i = 0; i < table.length; i++) {
            int p = table[i] & 0xFFFFFF;
            long dr = ((p >> 16) & 0xFF) - r;
            long dg = ((p >> 8) & 0xFF) - g;
            long db = (p & 0xFF) - b;
            long d = dr * dr + dg * dg + db * db;
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * Edits a normal Xaero waypoint through Xaero's own public waypoint objects and persists it
     * with Xaero's {@code MinimapWorldManagerIO.saveWorld} (never by rewriting Xaero's files).
     * Respects Xaero's editing gate. On a save failure the old in-memory fields are restored.
     */
    public static boolean setWaypoint(Wp wp, String name, int x, int y, int z, int rgb, boolean visible) {
        if (!available() || !manageUsable) { lastError = "unavailable"; return false; }
        if (wp == null || !wp.editableFields()) { lastError = "readonly"; return false; }
        String clean = BuiltinWaypoints.sanitizeName(name);
        if (clean.isEmpty() || !BuiltinWaypoints.validCoords(x, y, z)) { lastError = "invalid"; return false; }
        try {
            int colorIndex = nearestPaletteIndex(rgb);
            mSetNameSet.invoke(wp.handle, clean);
            mSetXSet.invoke(wp.handle, x);
            mSetYSet.invoke(wp.handle, y);
            mSetZSet.invoke(wp.handle, z);
            if (colorIndex >= 0 && mSetColorSet != null) mSetColorSet.invoke(wp.handle, colorIndex);
            if (mSetDisabledSet != null) mSetDisabledSet.invoke(wp.handle, !visible);
            // Editing a name/colour must not silently turn "draw on terrain" (hasY=false) into a
            // fixed-height waypoint: include Y only when it was already included or the user edited it.
            if (mSetYIncludedSet != null) mSetYIncludedSet.invoke(wp.handle, wp.hasY || y != wp.y);
            if (!saveWorld(wp.sessionHandle, wp.worldHandle)) throw new IllegalStateException("Xaero world IO unavailable");
            lastError = "";
            return true;
        } catch (Throwable t) {
            lastError = "io";
            System.out.println("[voxymap] xaero waypoint edit failed: " + t);
            try {
                mSetNameSet.invoke(wp.handle, wp.rawName);
                mSetXSet.invoke(wp.handle, wp.x);
                mSetYSet.invoke(wp.handle, wp.y);
                mSetZSet.invoke(wp.handle, wp.z);
                int oldColor = nearestPaletteIndex(wp.rgb);
                if (oldColor >= 0 && mSetColorSet != null) mSetColorSet.invoke(wp.handle, oldColor);
                if (mSetDisabledSet != null) mSetDisabledSet.invoke(wp.handle, wp.disabled);
                if (mSetYIncludedSet != null) mSetYIncludedSet.invoke(wp.handle, wp.hasY);
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    /** Deletes a normal Xaero waypoint from its set and persists the world via Xaero's own IO. */
    public static boolean deleteWaypoint(Wp wp) {
        if (!available() || !manageUsable) { lastError = "unavailable"; return false; }
        if (wp == null || !wp.editableFields()) { lastError = "readonly"; return false; }
        try {
            mSetRemove.invoke(wp.setHandle, wp.handle);
            // 1.21.1's base WaypointSet.remove mutates the inherited list; verify it actually
            // disappeared and fall back to removing from getList()/getWaypoints() directly if a
            // future Xaero build copies the list somewhere else.
            try {
                Object list = mSetGetWaypoints.invoke(wp.setHandle);
                if (list instanceof java.util.List<?> l && l.contains(wp.handle)) {
                    ((java.util.List<Object>) l).remove(wp.handle);
                }
            } catch (Throwable ignored) {
            }
            try {
                if (!saveWorld(wp.sessionHandle, wp.worldHandle)) {
                    throw new IllegalStateException("Xaero world IO unavailable");
                }
            } catch (Throwable saveFailure) {
                try {
                    mSetAdd.invoke(wp.setHandle, wp.handle);
                } catch (Throwable ignored) {
                }
                throw saveFailure;
            }
            lastError = "";
            return true;
        } catch (Throwable t) {
            lastError = "io";
            System.out.println("[voxymap] xaero waypoint delete failed: " + t);
            return false;
        }
    }

    private static Object currentMinimapSession() throws Exception {
        Object module = fBuiltInMinimap.get(null);
        if (module == null) return null;
        return mGetCurrentSession.invoke(module);
    }

    private static void disable(String where, Throwable t) {
        usable = false;
        if (logged) return;
        logged = true;
        System.out.println("[voxymap] xaero bridge disabled at " + where + ": " + t);
    }
}
