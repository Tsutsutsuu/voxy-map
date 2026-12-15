package com.voxymap;

import net.minecraft.client.Minecraft;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only bridge that lets Xaero's own in-world waypoint renderer draw Voxy Map's built-in
 * waypoints. We never add these objects to a Xaero WaypointSet/WaypointWorld and never call any
 * Xaero save method: they are short-lived Waypoint instances placed into the render provider's
 * collecting list just before Xaero filters/sorts it. If Xaero is absent or its internals change,
 * the mixin / this class fails soft and the map still works exactly as before.
 */
public final class XaeroWorldWaypoints {
    private static boolean probed;
    private static boolean usable;
    private static boolean loggedFailure;
    private static Constructor<?> ctor;
    private static Method setYIncluded;
    private static Object[] colorValues;
    private static int[] colorRgb;
    private static List<BuiltinWaypoints.Entry> lastSource;
    private static String lastKey;
    private static List<Object> lastGenerated = List.of();

    private XaeroWorldWaypoints() {
    }

    /** Called by the optional Xaero mixin immediately before Xaero builds its render iterator. */
    public static void appendForProvider(Object provider, List<?> collectingList) {
        if (provider == null || collectingList == null) return;
        try {
            if (!provider.getClass().getName().endsWith(".WaypointWorldRenderProvider")) return;
            if (!MapData.INSTANCE.showWaypoints() || !VoxyMapConfig.VOXY_WAYPOINTS.get()
                    || !VoxyMapConfig.VOXY_WAYPOINTS_IN_WORLD.get()) return;
            if (!probe()) return;
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null || mc.player == null) return;
            String key = MapData.waypointWorldKey();
            if (key == null) return;
            if (!key.equals(BuiltinWaypoints.activeKey())) {
                BuiltinWaypoints.activate(mc.gameDirectory.toPath(), key, MapData.legacyWaypointWorldKey());
            }
            List<BuiltinWaypoints.Entry> source = BuiltinWaypoints.all();
            if (source != lastSource || !key.equals(lastKey)) {
                List<Object> created = new ArrayList<>();
                for (BuiltinWaypoints.Entry e : source) {
                    if (!e.visible) continue;
                    int idx = nearestColor(e.color);
                    if (idx < 0) continue;
                    Object wp = ctor.newInstance(e.x, e.y, e.z, e.name, e.initials, colorValues[idx]);
                    if (setYIncluded != null) setYIncluded.invoke(wp, true);
                    created.add(wp);
                }
                lastGenerated = created;
                lastSource = source;
                lastKey = key;
            }
            @SuppressWarnings("unchecked")
            List<Object> sink = (List<Object>) collectingList;
            sink.addAll(lastGenerated);
        } catch (Throwable t) {
            if (!loggedFailure) {
                loggedFailure = true;
                System.out.println("[voxymap] in-world built-in waypoint bridge failed: " + t);
            }
        }
    }

    private static boolean probe() {
        if (probed) return usable;
        probed = true;
        try {
            ClassLoader cl = XaeroWorldWaypoints.class.getClassLoader();
            Class<?> cWaypoint = Class.forName("xaero.common.minimap.waypoints.Waypoint", false, cl);
            Class<?> cColor = Class.forName("xaero.hud.minimap.waypoint.WaypointColor", false, cl);
            Object[] values = cColor.getEnumConstants();
            if (values == null || values.length == 0) {
                values = (Object[]) cColor.getMethod("values").invoke(null);
            }
            Method getHex = cColor.getMethod("getHex");
            int[] rgb = new int[values.length];
            for (int i = 0; i < values.length; i++) rgb[i] = (Integer) getHex.invoke(values[i]);
            ctor = cWaypoint.getConstructor(int.class, int.class, int.class, String.class, String.class, cColor);
            try {
                setYIncluded = cWaypoint.getMethod("setYIncluded", boolean.class);
            } catch (Throwable ignored) {
                setYIncluded = null;
            }
            colorValues = values;
            colorRgb = rgb;
            usable = true;
            return true;
        } catch (Throwable t) {
            if (!loggedFailure) {
                loggedFailure = true;
                System.out.println("[voxymap] in-world built-in waypoint bridge unavailable: " + t);
            }
            return false;
        }
    }

    private static int nearestColor(int rgb) {
        int[] table = colorRgb;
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
}
