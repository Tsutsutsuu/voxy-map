package com.voxymap;

import net.neoforged.fml.ModList;

/** Platform-specific lookup of the optional Voxy dependency. */
public final class VoxyPresence {
    private VoxyPresence() {
    }

    public static boolean installed() {
        try {
            return ModList.get().isLoaded("voxy");
        } catch (Throwable t) {
            return false;
        }
    }

    public static String version() {
        try {
            return ModList.get().getModContainerById("voxy")
                    .map(c -> c.getModInfo().getVersion().toString())
                    .orElse("not installed");
        } catch (Throwable t) {
            return "?";
        }
    }
}
