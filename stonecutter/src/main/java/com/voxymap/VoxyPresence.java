package com.voxymap;

import net.fabricmc.loader.api.FabricLoader;

/** Platform-specific lookup of the optional Voxy dependency. */
public final class VoxyPresence {
    private VoxyPresence() {
    }

    public static boolean installed() {
        try {
            return FabricLoader.getInstance().isModLoaded("voxy");
        } catch (Throwable t) {
            return false;
        }
    }

    public static String version() {
        try {
            return FabricLoader.getInstance().getModContainer("voxy")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString())
                    .orElse("not installed");
        } catch (Throwable t) {
            return "?";
        }
    }
}
