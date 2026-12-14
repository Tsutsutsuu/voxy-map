package com.voxymap;

import com.voxymap.compat.GuiGraphicsExtractor;
import com.voxymap.compat.GuiPipelines;
import net.minecraft.resources.ResourceLocation;

/** The six optional button icons (16x16, white transparent glyphs, tinted like button text). */
public final class VoxymapIcons {
    public enum Icon { CONFIG, REFRESH, WAYPOINTS, TRACK, BIOMES, CONTOURS, RENDER_DISTANCE }

    private static final ResourceLocation[] TEXTURES = {
            tex("config.png"), tex("refresh.png"), tex("waypoints.png"),
            tex("track.png"), tex("biomes.png"), tex("contours.png"), tex("render_distance.png")
    };

    private VoxymapIcons() {
    }

    private static ResourceLocation tex(String name) {
        return ResourceLocation.fromNamespaceAndPath("voxymap", "textures/gui/icons/" + name);
    }

    /** Draws a 16x16 glyph tinted to the current text colour (alpha used only for fades). */
    public static void draw(GuiGraphicsExtractor g, Icon icon, int x, int y, int rgb, float alpha) {
        if (icon == null) return;
        int color = VoxymapUi.withAlpha(0xFF000000 | (rgb & 0xFFFFFF), alpha);
        g.blit(GuiPipelines.GUI_TEXTURED, TEXTURES[icon.ordinal()], x, y, 0f, 0f,
                16, 16, 16, 16, 16, 16, color);
    }
}
