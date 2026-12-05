package com.voxymap;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Debug aid behind the {@code debugMissingBlocks} option: reports block states that the surface
 * colour table could not classify, i.e. the ones that render with the FALLBACK grey in the
 * "blocks" style. Knowing their registry names and mapping ids is what it takes to extend
 * {@code surface_classes.json}.
 *
 * <p>The mapping scan runs on a loader thread and sees the same block state again on every rescan
 * (manual refresh, dimension change, world switch), so names are deduplicated for the whole
 * session. Switching the option on clears the set, so one switch-on produces one full report.</p>
 */
public final class MissingBlockDebug {
    /** registry names already printed this session */
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

    private MissingBlockDebug() {
    }

    /** Forgets every reported name; called when the option is switched on. */
    public static void reset() {
        REPORTED.clear();
    }

    /**
     * Prints one chat line per block state the palette missed.
     *
     * @param missing registry name to the first mapping id seen for it, in scan order
     */
    static void report(Map<String, Long> missing) {
        if (missing.isEmpty() || !VoxyMapConfig.DEBUG_MISSING_BLOCKS.get()) return;
        for (Map.Entry<String, Long> e : missing.entrySet()) {
            if (isAir(e.getKey())) continue;   // never a surface, only noise in the report
            if (!REPORTED.add(e.getKey())) continue;
            Component line = Component.literal("[voxymap] ")
                    .append(Component.translatable("voxymap.chat.missingBlock",
                            e.getKey(), Long.toString(e.getValue())));
            // the option owns the gate; debugRefreshChat must not be required on top of it
            RefreshDebug.chatComponent(line, ChatFormatting.LIGHT_PURPLE);
        }
    }

    /** Air states live in the block-state table but can never be drawn as a surface. */
    private static boolean isAir(String name) {
        int colon = name.indexOf(':');
        String path = colon >= 0 ? name.substring(colon + 1) : name;
        return path.equals("air") || path.equals("cave_air") || path.equals("void_air");
    }
}
