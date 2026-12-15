package com.voxymap;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/**
 * Voxy Map UI design system. Five switchable palettes derived from Midnight Azure.
 *
 * <p>Rules stay identical across themes: floating controls over the map (A) use one pre-composited
 * RGBA fill per state at fixed alpha 0.80; controls inside a panel/page (B) are fully opaque and
 * swap colours directly without overlaying alpha; semantic XAERO/WARNING/DANGER colours never
 * change; Canvas/Panel/Border/Surface/Text tokens are swapped by {@link #applyTheme(String)}.
 * Default theme (and the initial static state) is "graphite" (Glacier Slate).</p>
 *
 * <p>Copied to the NeoForge tree verbatim except for the GuiGraphicsExtractor import.</p>
 */
public final class VoxymapUi {
    /** Config values; display names live in lang keys voxymap.theme.&lt;id&gt;. */
    public static final String[] THEME_IDS = {"azure", "teal", "violet", "voxygreen", "graphite"};
    private static final String DEFAULT_THEME = "graphite";

    // Palette tuple order:
    // BG, PANEL_BASE, ROW_REST, ROW_HOVER, ROW_SELECTED, ROW_HEADER,
    // SURFACE_REST, SURFACE_HOVER, SURFACE_PRESSED, SURFACE_SELECTED, SURFACE_DISABLED,
    // BORDER_REST, BORDER_DISABLED, DIVIDER, FIELD, ACCENT, ACCENT_BRIGHT, ACCENT_TEXT,
    // TEXT, TEXT_STRONG, SECONDARY, DIM, DISABLED, TOGGLE_OFF_BORDER,
    // HUD, BADGE_BUILTIN_BG, SLIDER_TRACK.
    private static final int[][] THEMES = {
            {0xFF0B1018, 0xFF0F1822, 0xFF131E2A, 0xFF1B3145, 0xFF17405B, 0xFF101B26, 0xFF1A2B3C, 0xFF213A50, 0xFF294D68, 0xFF14415E, 0xFF121B25, 0xFF2F4A61, 0xFF1E2C39, 0xFF203345, 0xFF0C141D, 0xFF4FC3F7, 0xFF8ADFFF, 0xFF7AD8FF, 0xFFF2F6FA, 0xFFFFFFFF, 0xFFB8C6D3, 0xFF8FA3B5, 0xFF566777, 0xFF8294A6, 0xFF0E1721, 0xFF12374D, 0xFF223446}, // azure
            {0xFF071213, 0xFF0C1B1D, 0xFF112326, 0xFF19353B, 0xFF143E43, 0xFF0B1719, 0xFF163036, 0xFF1E4149, 0xFF26545E, 0xFF124852, 0xFF0E1C1F, 0xFF2D5560, 0xFF1A3037, 0xFF1B343B, 0xFF081416, 0xFF45D6C4, 0xFF8AF4E6, 0xFF7CE8DB, 0xFFF1F8F7, 0xFFFFFFFF, 0xFFB5CFCC, 0xFF89A9A7, 0xFF536E6E, 0xFF7F9B9F, 0xFF0A1A1D, 0xFF0E3E40, 0xFF1D3639}, // teal
            {0xFF0D0B16, 0xFF151226, 0xFF1D1930, 0xFF2D2448, 0xFF2C2355, 0xFF120F20, 0xFF241E3B, 0xFF332A53, 0xFF42366B, 0xFF382766, 0xFF181426, 0xFF4B4070, 0xFF2C2544, 0xFF31294C, 0xFF100D1C, 0xFFB59CFF, 0xFFDCCFFF, 0xFFCDBBFF, 0xFFF6F3FF, 0xFFFFFFFF, 0xFFCDC4E0, 0xFFA397B8, 0xFF696078, 0xFF9186A6, 0xFF121022, 0xFF2E2357, 0xFF2A2342}, // violet
            {0xFF0A110D, 0xFF101B14, 0xFF15251B, 0xFF1E3628, 0xFF1D4030, 0xFF0D160F, 0xFF1B3123, 0xFF264332, 0xFF325B43, 0xFF1A4B34, 0xFF111D15, 0xFF3A5B46, 0xFF213529, 0xFF253D2E, 0xFF0A140E, 0xFF7ED69A, 0xFFB4F2C5, 0xFFA7EDB9, 0xFFF3F9F3, 0xFFFFFFFF, 0xFFBED3C0, 0xFF90AB95, 0xFF58705E, 0xFF8DA291, 0xFF0D1911, 0xFF1B4430, 0xFF21392B}, // moss
            {0xFF0C0F12, 0xFF14191E, 0xFF1C232A, 0xFF28323C, 0xFF263B4A, 0xFF101519, 0xFF202931, 0xFF2B3843, 0xFF394B5A, 0xFF274151, 0xFF161D23, 0xFF465866, 0xFF293640, 0xFF26343E, 0xFF0C1217, 0xFFA8CFE8, 0xFFD9F0FF, 0xFFC2E3F8, 0xFFF3F6F8, 0xFFFFFFFF, 0xFFC1CCD4, 0xFF92A2AE, 0xFF5B6B77, 0xFF8B9AA5, 0xFF11171C, 0xFF253B49, 0xFF28333C}, // frost
    };

    public static int BG;
    public static int PANEL_BASE;
    public static int ROW_REST;
    public static int ROW_HOVER;
    public static int ROW_SELECTED;
    public static int ROW_HEADER;
    public static int SURFACE_REST;
    public static int SURFACE_HOVER;
    public static int SURFACE_PRESSED;
    public static int SURFACE_SELECTED;
    public static int SURFACE_DISABLED;
    public static int BORDER_REST;
    public static int BORDER_DISABLED;
    public static int DIVIDER;
    public static int FIELD;
    public static int ACCENT;
    public static int ACCENT_BRIGHT;
    public static int ACCENT_TEXT;
    public static int TEXT;
    public static int TEXT_STRONG;
    public static int SECONDARY;
    public static int DIM;
    public static int DISABLED;
    public static int TOGGLE_OFF_BORDER;
    public static int BADGE_BUILTIN_BG;
    public static int SLIDER_TRACK;

    public static int PANEL_FLOATING;
    public static int A_REST, A_HOVER, A_PRESSED, A_SELECTED, A_DISABLED;
    public static int XAERO, WARNING, DANGER, SCRIM;
    public static int SLIDER_FILL, SLIDER_KNOB, SLIDER_TRACK_DISABLED, SLIDER_FILL_DISABLED, SLIDER_KNOB_DISABLED;
    public static int SCROLL_TRACK, SCROLL_THUMB;
    public static int PLATE_HUD, PLATE_LABEL;
    public static int BADGE_XAERO_BG;
    public static int COL_BG, COL_PANEL, COL_PANEL_DIALOG, COL_PANEL_OFF, COL_FIELD, COL_BORDER, COL_ACCENT, COL_SELECTED, COL_ROW_HOVER, COL_TEXT, COL_DIM, COL_WARN, COL_DANGER;

    static {
        applyTheme(DEFAULT_THEME);
    }

    private VoxymapUi() {
    }

    /** Switches all runtime UI colours. Unknown ids fall back to graphite (the default). */
    public static void applyTheme(String id) {
        int idx = THEME_IDS.length - 1;
        if (id != null) {
            for (int i = 0; i < THEME_IDS.length; i++) {
                if (THEME_IDS[i].equalsIgnoreCase(id)) {
                    idx = i;
                    break;
                }
            }
        }
        int[] p = THEMES[idx];
        int k = 0;
        BG = p[k++]; PANEL_BASE = p[k++]; ROW_REST = p[k++]; ROW_HOVER = p[k++];
        ROW_SELECTED = p[k++]; ROW_HEADER = p[k++]; SURFACE_REST = p[k++]; SURFACE_HOVER = p[k++];
        SURFACE_PRESSED = p[k++]; SURFACE_SELECTED = p[k++]; SURFACE_DISABLED = p[k++];
        BORDER_REST = p[k++]; BORDER_DISABLED = p[k++]; DIVIDER = p[k++]; FIELD = p[k++];
        ACCENT = p[k++]; ACCENT_BRIGHT = p[k++]; ACCENT_TEXT = p[k++]; TEXT = p[k++];
        TEXT_STRONG = p[k++]; SECONDARY = p[k++]; DIM = p[k++]; DISABLED = p[k++];
        TOGGLE_OFF_BORDER = p[k++];
        int hud = p[k++];
        BADGE_BUILTIN_BG = p[k++];
        SLIDER_TRACK = p[k++];

        PANEL_FLOATING = 0xE0000000 | (PANEL_BASE & 0xFFFFFF);
        A_REST = 0xCC000000 | (SURFACE_REST & 0xFFFFFF);
        A_HOVER = 0xCC000000 | (SURFACE_HOVER & 0xFFFFFF);
        A_PRESSED = 0xCC000000 | (SURFACE_PRESSED & 0xFFFFFF);
        A_SELECTED = 0xCC000000 | (SURFACE_SELECTED & 0xFFFFFF);
        A_DISABLED = 0xCC000000 | (SURFACE_DISABLED & 0xFFFFFF);

        XAERO = 0xFFF5B74A;
        WARNING = 0xFFFFD166;
        DANGER = 0xFFFF7A7A;
        SCRIM = 0xB3000000;
        BADGE_XAERO_BG = 0xFF3B2E17;

        SLIDER_FILL = ACCENT;
        SLIDER_KNOB = TEXT;
        SLIDER_KNOB_DISABLED = DISABLED;
        SLIDER_TRACK_DISABLED = opaque(lerpColor(SLIDER_TRACK, FIELD, 0.45f));
        SLIDER_FILL_DISABLED = opaque(lerpColor(SURFACE_REST, ACCENT, 0.28f));
        SCROLL_TRACK = opaque(lerpColor(PANEL_BASE, SURFACE_REST, 0.45f));
        SCROLL_THUMB = ACCENT;
        PLATE_HUD = 0xB8000000 | (hud & 0xFFFFFF);
        PLATE_LABEL = 0x99000000 | (hud & 0xFFFFFF);

        COL_BG = BG;
        COL_PANEL = SURFACE_REST;
        COL_PANEL_DIALOG = PANEL_FLOATING;
        COL_PANEL_OFF = ROW_REST;
        COL_FIELD = FIELD;
        COL_BORDER = BORDER_REST;
        COL_ACCENT = ACCENT;
        COL_SELECTED = ROW_SELECTED;
        COL_ROW_HOVER = ROW_HOVER;
        COL_TEXT = TEXT;
        COL_DIM = DIM;
        COL_WARN = WARNING;
        COL_DANGER = DANGER;
    }

    private static int opaque(int color) {
        return 0xFF000000 | (color & 0xFFFFFF);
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
