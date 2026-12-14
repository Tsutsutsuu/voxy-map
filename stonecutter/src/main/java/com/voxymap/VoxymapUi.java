package com.voxymap;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/**
 * Voxy Map UI design system v2 — "Midnight Azure".
 *
 * <p>Two classes of controls: floating controls over the dynamic map (A: one pre-composited RGBA
 * fill per state at fixed alpha 0.80) and controls inside a panel/page (B: fully opaque surfaces,
 * state changes only swap colours — never stack translucent overlays). Only containers and whole
 * fade animations use alpha. Checkbox is two plain squares; structural dividers share one colour
 * for both 1px and 2px.</p>
 *
 * <p>Copied to the NeoForge tree verbatim except for the GuiGraphicsExtractor import.</p>
 */
public final class VoxymapUi {
    // canvas / containers
    public static final int BG = 0xFF0B1018;
    public static final int PANEL_BASE = 0xFF0F1822;
    public static final int PANEL_FLOATING = 0xE00F1822;
    // B: opaque surfaces
    public static final int ROW_REST = 0xFF131E2A;
    public static final int ROW_HOVER = 0xFF1B3145;
    public static final int ROW_SELECTED = 0xFF17405B;
    public static final int ROW_HEADER = 0xFF101B26;
    public static final int SURFACE_REST = 0xFF1A2B3C;
    public static final int SURFACE_HOVER = 0xFF213A50;
    public static final int SURFACE_PRESSED = 0xFF294D68;
    public static final int SURFACE_SELECTED = 0xFF14415E;
    public static final int SURFACE_DISABLED = 0xFF121B25;
    public static final int BORDER_REST = 0xFF2F4A61;
    public static final int BORDER_DISABLED = 0xFF1E2C39;
    public static final int DIVIDER = 0xFF203345;
    public static final int FIELD = 0xFF0C141D;
    // A: floating controls over the dynamic map, one pre-composited RGBA per state (alpha 0.90)
    public static final int A_REST = 0xCC1A2B3C;
    public static final int A_HOVER = 0xCC213A50;
    public static final int A_PRESSED = 0xCC294D68;
    public static final int A_SELECTED = 0xCC14415E;
    public static final int A_DISABLED = 0xCC121B25;
    // accents / text / semantics
    public static final int ACCENT = 0xFF4FC3F7;
    public static final int ACCENT_BRIGHT = 0xFF8ADFFF;
    public static final int ACCENT_TEXT = 0xFF7AD8FF;
    public static final int TEXT = 0xFFF2F6FA;
    public static final int TEXT_STRONG = 0xFFFFFFFF;
    public static final int SECONDARY = 0xFFB8C6D3;
    public static final int DIM = 0xFF8FA3B5;
    public static final int DISABLED = 0xFF566777;
    public static final int XAERO = 0xFFF5B74A;
    public static final int WARNING = 0xFFFFD166;
    public static final int DANGER = 0xFFFF7A7A;
    public static final int TOGGLE_OFF_BORDER = 0xFF8294A6;
    public static final int SCRIM = 0xB3000000;
    // supporting components
    public static final int SLIDER_TRACK = 0xFF223446;
    public static final int SLIDER_FILL = ACCENT;
    public static final int SLIDER_KNOB = TEXT;
    public static final int SLIDER_TRACK_DISABLED = 0xFF16222E;
    public static final int SLIDER_FILL_DISABLED = 0xFF2A4357;
    public static final int SLIDER_KNOB_DISABLED = DISABLED;
    public static final int SCROLL_TRACK = 0xFF162535;
    public static final int SCROLL_THUMB = ACCENT;
    public static final int PLATE_HUD = 0xB80E1721;
    public static final int PLATE_LABEL = 0x990E1721;
    public static final int BADGE_BUILTIN_BG = 0xFF12374D;
    public static final int BADGE_XAERO_BG = 0xFF3B2E17;

    // Kept only as source-compatibility aliases while older helper call-sites migrate.
    public static final int COL_BG = BG;
    public static final int COL_PANEL = SURFACE_REST;
    public static final int COL_PANEL_DIALOG = PANEL_FLOATING;
    public static final int COL_PANEL_OFF = ROW_REST;
    public static final int COL_FIELD = FIELD;
    public static final int COL_BORDER = BORDER_REST;
    public static final int COL_ACCENT = ACCENT;
    public static final int COL_SELECTED = ROW_SELECTED;
    public static final int COL_ROW_HOVER = ROW_HOVER;
    public static final int COL_TEXT = TEXT;
    public static final int COL_DIM = DIM;
    public static final int COL_WARN = WARNING;
    public static final int COL_DANGER = DANGER;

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

    public static float approach(float cur, float target, float dt, float speed) {
        if (Math.abs(cur - target) < 0.01f) return target;
        return cur + (target - cur) * Math.min(1f, dt * speed);
    }

    /** Floating container: one 94% navy panel over the map/veil, accent top edge. */
    public static void drawModalPanel(GuiGraphicsExtractor g, int x, int y, int w, int h, float alpha) {
        g.fill(x, y, x + w, y + h, withAlpha(PANEL_FLOATING, alpha));
        g.fill(x, y, x + w, y + 1, withAlpha(ACCENT, alpha));
    }

    public static void drawDialogPanel(GuiGraphicsExtractor g, int x, int y, int w, int h, float alpha) {
        drawModalPanel(g, x, y, w, h, alpha);
    }

    /** A-class button over the dynamic map: single fixed-alpha RGBA per state. */
    public static void drawFloatingButton(GuiGraphicsExtractor g, Font font, int x, int y, int w,
                                          Component label, float hover, float alpha, boolean enabled) {
        int fill = enabled ? lerpColor(A_REST, A_HOVER, hover) : A_DISABLED;
        g.fill(x, y, x + w, y + 20, withAlpha(fill, alpha));
        int edge = enabled ? lerpColor(BORDER_REST, ACCENT, hover) : BORDER_DISABLED;
        g.fill(x, y, x + w, y + 1, withAlpha(edge, alpha));
        int col = enabled ? lerpColor(TEXT, TEXT_STRONG, hover) : DISABLED;
        g.text(font, label, x + 6, y + 6, withAlpha(col, alpha));
    }

    public static void drawFloatingToggle(GuiGraphicsExtractor g, Font font, int x, int y, int w,
                                          Component label, boolean on, float hover, float alpha, boolean enabled) {
        if (!enabled) {
            g.fill(x, y, x + w, y + 20, withAlpha(A_DISABLED, alpha));
            g.fill(x, y, x + w, y + 1, withAlpha(BORDER_DISABLED, alpha));
            g.text(font, label, x + 6, y + 6, withAlpha(DISABLED, alpha));
            return;
        }
        int fill = on ? lerpColor(A_SELECTED, A_PRESSED, hover * 0.8f) : lerpColor(A_REST, A_HOVER, hover);
        int edge = on ? lerpColor(ACCENT, ACCENT_BRIGHT, hover) : lerpColor(BORDER_REST, ACCENT, hover);
        int col = on ? lerpColor(ACCENT_TEXT, TEXT_STRONG, hover * 0.6f) : lerpColor(TEXT, TEXT_STRONG, hover);
        g.fill(x, y, x + w, y + 20, withAlpha(fill, alpha));
        g.fill(x, y, x + w, y + 1, withAlpha(edge, alpha));
        g.text(font, label, x + 6, y + 6, withAlpha(col, alpha));
    }

    /** A-class compact icon button: identical state colours to the text button, with a 16px tinted glyph. */
    public static void drawFloatingIconButton(GuiGraphicsExtractor g, int x, int y, int w,
                                              VoxymapIcons.Icon icon, float hover, float alpha,
                                              boolean enabled, boolean on) {
        int fill = !enabled ? A_DISABLED : (on ? lerpColor(A_SELECTED, A_PRESSED, hover * 0.8f)
                : lerpColor(A_REST, A_HOVER, hover));
        int edge = !enabled ? BORDER_DISABLED : (on ? lerpColor(ACCENT, ACCENT_BRIGHT, hover)
                : lerpColor(BORDER_REST, ACCENT, hover));
        int col = !enabled ? DISABLED : (on ? lerpColor(ACCENT_TEXT, TEXT_STRONG, hover * 0.6f)
                : lerpColor(TEXT, TEXT_STRONG, hover));
        g.fill(x, y, x + w, y + 20, withAlpha(fill, alpha));
        g.fill(x, y, x + w, y + 1, withAlpha(edge, alpha));
        VoxymapIcons.draw(g, icon, x + (w - 16) / 2, y + 2, col, alpha);
    }

    /** B-class button inside an opaque panel: state colours are direct opaque fills. */
    public static void drawPanelButton(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
                                       Component label, int accent, float hover, float alpha, boolean enabled) {
        int fill = enabled ? lerpColor(SURFACE_REST, SURFACE_HOVER, hover) : SURFACE_DISABLED;
        g.fill(x, y, x + w, y + h, withAlpha(fill, alpha));
        int edge = enabled ? lerpColor(accent, TEXT_STRONG, hover * 0.22f) : BORDER_DISABLED;
        g.fill(x, y, x + w, y + 1, withAlpha(edge, alpha));
        int col = enabled ? lerpColor(TEXT, TEXT_STRONG, hover) : DISABLED;
        g.text(font, label, x + (w - font.width(label)) / 2, y + (h - font.lineHeight) / 2 + 1, withAlpha(col, alpha));
    }

    /** Config-screen bottom bar button (B-class, left aligned label like the original). */
    public static void drawBottomButton(GuiGraphicsExtractor g, Font font, int x, int y, int w,
                                        Component label, float hover, float alpha, boolean enabled) {
        int fill = enabled ? lerpColor(SURFACE_REST, SURFACE_HOVER, hover) : SURFACE_DISABLED;
        g.fill(x, y, x + w, y + 20, withAlpha(fill, alpha));
        int edge = enabled ? lerpColor(ACCENT, TEXT_STRONG, hover * 0.22f) : BORDER_DISABLED;
        g.fill(x, y, x + w, y + 1, withAlpha(edge, alpha));
        int col = enabled ? lerpColor(TEXT, TEXT_STRONG, hover) : DISABLED;
        g.text(font, label, x + 6, y + 6, withAlpha(col, alpha));
    }

    public static void drawSmallButton(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
                                       Component label, int accent, float hover, float alpha, boolean enabled) {
        drawPanelButton(g, font, x, y, w, h, label, accent, hover, alpha, enabled);
    }

    public static void drawDialogButton(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
                                        Component label, int accent, float hover, float alpha) {
        int fill = lerpColor(SURFACE_REST, SURFACE_HOVER, hover);
        g.fill(x, y, x + w, y + h, withAlpha(fill, alpha));
        g.fill(x, y, x + w, y + 1, withAlpha(lerpColor(accent, TEXT_STRONG, hover * 0.25f), alpha));
        g.centeredText(font, label, x + w / 2, y + (h - font.lineHeight) / 2 + 1,
                withAlpha(lerpColor(TEXT, TEXT_STRONG, hover), alpha));
    }

    /**
     * Checkbox: two plain squares, no top accent line. Outer 12x12 (inside the caller's layout;
     * the label sits at x+17), inner 6x6 only when checked.
     */
    public static void drawCheckbox(GuiGraphicsExtractor g, Font font, int x, int y, boolean on,
                                    Component label, float alpha) {
        g.fill(x, y, x + 12, y + 12, withAlpha(FIELD, alpha));
        int edge = on ? ACCENT : DIM;
        g.fill(x, y, x + 12, y + 1, withAlpha(edge, alpha));
        g.fill(x, y + 11, x + 12, y + 12, withAlpha(edge, alpha));
        g.fill(x, y, x + 1, y + 12, withAlpha(edge, alpha));
        g.fill(x + 11, y, x + 12, y + 12, withAlpha(edge, alpha));
        if (on) g.fill(x + 3, y + 3, x + 9, y + 9, withAlpha(ACCENT, alpha));
        g.text(font, label, x + 17, y + 2, withAlpha(TEXT, alpha));
    }

    public static void drawFieldBox(GuiGraphicsExtractor g, int x, int y, int w, int h, float alpha, boolean focused) {
        g.fill(x, y, x + w, y + h, withAlpha(FIELD, alpha));
        g.fill(x, y, x + w, y + 1, withAlpha(focused ? ACCENT : BORDER_REST, alpha));
    }

    public static void drawScrollbar(GuiGraphicsExtractor g, int trackX, int top, int trackH,
                                     int thumbH, int thumbY, float alpha) {
        g.fill(trackX, top, trackX + 3, top + trackH, withAlpha(SCROLL_TRACK, alpha));
        g.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, withAlpha(SCROLL_THUMB, alpha));
    }
}
