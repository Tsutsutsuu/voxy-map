package com.voxymap;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/**
 * Shared visual language and widget painters for Voxy Map's self-drawn screens.
 *
 * <p>The colours, panel shape, buttons, checkbox and scrollbar are the ones MapConfigScreen has
 * used for its configuration/feedback UI since the early releases. WaypointUi calls exactly
 * these painters and MapConfigScreen itself now routes its bottom buttons / small buttons /
 * checkbox through them too, so the two screens cannot drift apart visually again.</p>
 *
 * <p>Copied to the NeoForge tree verbatim except for the GuiGraphicsExtractor import.</p>
 */
public final class VoxymapUi {
    public static final int COL_BG = 0xFF14171C;
    public static final int COL_PANEL = 0xF014171C;
    public static final int COL_PANEL_DIALOG = 0xE614171C;
    public static final int COL_PANEL_OFF = 0xE0101216;
    public static final int COL_FIELD = 0xE0101216;
    public static final int COL_BORDER = 0xFF3A424C;
    public static final int COL_ACCENT = 0xFF4F9BC4;
    public static final int COL_SELECTED = 0xE02A3A50;
    public static final int COL_ROW_HOVER = 0x504F9BC4;
    public static final int COL_TEXT = 0xFFE8EAED;
    public static final int COL_DIM = 0xFF8C949E;
    public static final int COL_WARN = 0xFFE0A040;

    private VoxymapUi() {
    }

    public static int withAlpha(int color, float t) {
        int a = (int) (((color >>> 24) & 0xFF) * Math.max(0f, Math.min(1f, t)));
        return (a << 24) | (color & 0xFFFFFF);
    }

    public static int lerpColor(int from, int to, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int a = (int) (((from >>> 24) & 0xFF) + (((to >>> 24) & 0xFF) - ((from >>> 24) & 0xFF)) * t);
        int r = (int) (((from >> 16) & 0xFF) + (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * t);
        int g = (int) (((from >> 8) & 0xFF) + (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * t);
        int b = (int) ((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** Frame-rate independent approach used by every hover animation in the mod. */
    public static float approach(float cur, float target, float dt, float speed) {
        if (Math.abs(cur - target) < 0.01f) return target;
        return cur + (target - cur) * Math.min(1f, dt * speed);
    }

    /** Modal / feedback panel: translucent dark surface with the single accent top edge. */
    public static void drawModalPanel(GuiGraphicsExtractor g, int x, int y, int w, int h, float alpha) {
        g.fill(x, y, x + w, y + h, withAlpha(COL_PANEL, alpha));
        g.fill(x, y, x + w, y + 1, withAlpha(COL_ACCENT, alpha));
    }

    /** Dialog panel used by the existing map warnings. */
    public static void drawDialogPanel(GuiGraphicsExtractor g, int x, int y, int w, int h, float alpha) {
        g.fill(x, y, x + w, y + h, withAlpha(COL_PANEL_DIALOG, alpha));
        g.fill(x, y, x + w, y + 1, withAlpha(COL_BORDER, alpha));
    }

    /** Config-screen bottom-bar button: 20 px panel, accent top edge, hover tint, left-aligned text. */
    public static void drawBottomButton(GuiGraphicsExtractor g, Font font, int x, int y, int w,
                                        Component label, float hover, float alpha, boolean enabled) {
        float h = enabled ? hover : 0f;
        g.fill(x, y, x + w, y + 20, withAlpha(enabled ? COL_PANEL : COL_PANEL_OFF, alpha));
        if (h > 0.01f) g.fill(x, y, x + w, y + 20, withAlpha(COL_ROW_HOVER, alpha * h));
        int accent = enabled ? lerpColor(COL_BORDER, COL_ACCENT, h) : COL_BORDER;
        g.fill(x, y, x + w, y + 1, withAlpha(accent, alpha));
        g.text(font, label, x + 6, y + 6,
                withAlpha(enabled ? lerpColor(COL_TEXT, 0xFFFFFFFF, h) : COL_DIM, alpha));
    }

    /** Feedback-panel small button: compact centred label, accent top edge, hover tint. */
    public static void drawSmallButton(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
                                       Component label, int accent, float hover, float alpha, boolean enabled) {
        float bh = enabled ? hover : 0f;
        g.fill(x, y, x + w, y + h, withAlpha(enabled ? COL_PANEL_OFF : COL_PANEL_OFF, alpha));
        if (bh > 0.01f) g.fill(x, y, x + w, y + h, withAlpha(COL_ROW_HOVER, alpha * bh));
        g.fill(x, y, x + w, y + 1, withAlpha(enabled ? lerpColor(accent, 0xFFFFFFFF, bh * 0.3f) : COL_BORDER, alpha));
        g.text(font, label, x + (w - font.width(label)) / 2, y + (h - font.lineHeight) / 2 + 1,
                withAlpha(enabled ? lerpColor(COL_TEXT, 0xFFFFFFFF, bh) : COL_DIM, alpha));
    }

    /** Map dialog button (centred label, warning/cancel accent). */
    public static void drawDialogButton(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
                                        Component label, int accent, float hover, float alpha) {
        g.fill(x, y, x + w, y + h, withAlpha(COL_PANEL, alpha));
        if (hover > 0.01f) g.fill(x, y, x + w, y + h, withAlpha(COL_ROW_HOVER, alpha * hover));
        g.fill(x, y, x + w, y + 1, withAlpha(lerpColor(accent, 0xFFFFFFFF, hover * 0.3f), alpha));
        g.centeredText(font, label, x + w / 2, y + (h - font.lineHeight) / 2 + 1,
                withAlpha(lerpColor(COL_TEXT, 0xFFFFFFFF, hover), alpha));
    }

    /** Checkbox used in the feedback dialog and the waypoint editor. */
    public static void drawCheckbox(GuiGraphicsExtractor g, Font font, int x, int y, boolean on,
                                    Component label, float alpha) {
        g.fill(x, y, x + 10, y + 10, withAlpha(on ? COL_SELECTED : 0xE0101216, alpha));
        g.fill(x, y, x + 10, y + 1, withAlpha(COL_BORDER, alpha));
        if (on) g.fill(x + 2, y + 3, x + 8, y + 8, withAlpha(COL_ACCENT, alpha));
        g.text(font, label, x + 15, y + 1, withAlpha(COL_TEXT, alpha));
    }

    /** Single-line text field surface (the native EditBox / typed digits render inside it). */
    public static void drawFieldBox(GuiGraphicsExtractor g, int x, int y, int w, int h, float alpha, boolean focused) {
        g.fill(x, y, x + w, y + h, withAlpha(COL_FIELD, alpha));
        g.fill(x, y, x + w, y + 1, withAlpha(focused ? COL_ACCENT : COL_BORDER, alpha));
    }

    /** Config-screen scrollbar: 3 px turquoise thumb on a faint track. */
    public static void drawScrollbar(GuiGraphicsExtractor g, int trackX, int top, int trackH,
                                     int thumbH, int thumbY, float alpha) {
        g.fill(trackX, top, trackX + 3, top + trackH, withAlpha(0x30FFFFFF, alpha));
        g.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, withAlpha(COL_ACCENT, alpha));
    }
}
