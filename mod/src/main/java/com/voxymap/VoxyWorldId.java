package com.voxymap;

import java.lang.reflect.Method;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves the Voxy storage directory name for the dimension that is loaded right now.
 *
 * <p>Voxy keeps one directory per world and dimension under {@code <world>/voxy/}, named
 * {@code <worldId>} where {@code worldId = hex(SHA-256(biomeSeed + levelKey))[0:32]}. That name is
 * not derivable from anything the map can read cheaply (26.x moved the world seed out of
 * {@code level.dat}), so the id is asked from Voxy itself: {@code WorldIdentifier.of(level)
 * .getWorldId()}. Both members are Voxy's own public API, so a future algorithm change cannot
 * silently break the mapping.</p>
 *
 * <p>Everything here is reflection because Voxy is an optional dependency: its classes must never
 * show up in the mod's constant pool. Any failure marks the bridge unavailable and the caller falls
 * back to a safe, non-guessing path.</p>
 */
public final class VoxyWorldId {
    private static final Logger LOGGER = LoggerFactory.getLogger("voxymap");

    private static boolean initTried;
    private static boolean unavailable;
    private static Method ofLevel;
    private static Method getWorldId;

    /** The level the cached id belongs to: Voxy builds one identifier per level instance. */
    private static Level cachedLevel;
    private static String cachedId;

    private VoxyWorldId() {
    }

    /** @return the storage directory name for {@code level}, or {@code null} when unavailable */
    public static String of(Level level) {
        if (level == null) return null;
        synchronized (VoxyWorldId.class) {
            if (cachedLevel == level && cachedId != null) return cachedId;
            if (!initTried) init();
            if (unavailable) return null;
            try {
                Object identifier = ofLevel.invoke(null, level);
                if (identifier == null) return null;
                String id = (String) getWorldId.invoke(identifier);
                if (id == null || id.isEmpty()) return null;
                cachedLevel = level;
                cachedId = id;
                return id;
            } catch (Throwable t) {
                unavailable = true;
                LOGGER.warn("voxy world id unavailable, falling back to the single-directory path: {}", t.toString());
                return null;
            }
        }
    }

    private static void init() {
        initTried = true;
        try {
            Class<?> identifier = Class.forName("me.cortex.voxy.commonImpl.WorldIdentifier");
            ofLevel = identifier.getMethod("of", Level.class);
            getWorldId = identifier.getMethod("getWorldId");
        } catch (Throwable t) {
            unavailable = true;
            LOGGER.warn("voxy WorldIdentifier not found, falling back to the single-directory path: {}", t.toString());
        }
    }
}
