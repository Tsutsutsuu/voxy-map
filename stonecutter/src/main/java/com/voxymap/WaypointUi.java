package com.voxymap;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;

/**
 * In-map waypoint manager / editor. Drawn as a modal layer on top of MapScreen so there is no
 * extra screen transition, no new key binding, and the map state (3D camera, open animation,
 * loaded tiles) is untouched while the panel is open.
 *
 * <p>Rows are a unified list: built-in Voxy Map waypoints first, then Xaero's Minimap waypoints.
 * Every row carries a coloured source badge; Xaero rows also show their set name. Editing a
 * built-in row goes through {@link BuiltinWaypoints}; editing a Xaero row goes through
 * {@link XaeroWaypoints} (Xaero's own objects + saveWorld).</p>
 *
 * <p>The class is copied verbatim to the NeoForge tree except for the GuiGraphicsExtractor
 * import, so it deliberately uses no version-specific Screen/input types: MapScreen translates
 * its own input events into the plain int/string methods here.</p>
 */
public final class WaypointUi {
    public interface Host {
        void waypointNotify(Component message);
        void waypointCopy(String text);
        void waypointTeleport(int x, int y, int z);
        void waypointInvalidateCache();
        boolean waypointOpenXaeroAddHere();
        int[] waypointPlayerPos();
    }

    private static final int COL_PANEL = 0xF014171C;
    private static final int COL_FIELD = 0xF00C1015;
    private static final int COL_BORDER = 0xFF3A424C;
    private static final int COL_ACCENT = 0xFF4F9BC4;
    private static final int COL_SELECTED = 0xE02A3A50;
    private static final int COL_ROW_HOVER = 0x504F9BC4;
    private static final int COL_TEXT = 0xFFE8EAED;
    private static final int COL_DIM = 0xFF8C949E;
    private static final int COL_ERROR = 0xFFFF8080;
    private static final int COL_XAERO = 0xFFFFB74D;
    private static final int COL_BUILTIN = 0xFF6FC3F0;

    private static final int HEADER_H = 28;
    private static final int PAD = 8;
    private static final int ROW_H = 26;
    private static final int BTN_H = 20;
    private static final int BTN_GAP = 5;

    private enum Mode { CLOSED, MANAGER, EDIT, CONFIRM_DELETE }

    private static final int ACT_CLOSE = 0;
    private static final int ACT_ADD = 1;
    private static final int ACT_EDIT = 2;
    private static final int ACT_DELETE = 3;
    private static final int ACT_TELEPORT = 4;
    private static final int ACT_COPY = 5;
    private static final int ACT_XAERO_ADD = 6;
    private static final int ACT_SAVE = 7;
    private static final int ACT_CANCEL = 8;

    private static final class Btn {
        final int action;
        final Component label;
        final int w;
        int x, y, h;
        boolean enabled = true;

        Btn(int action, Component label, int w) {
            this.action = action;
            this.label = label;
            this.w = w;
        }
    }

    private static final class Row {
        final boolean xaero;
        final BuiltinWaypoints.Entry builtin;
        final XaeroWaypoints.Wp xwp;
        final String id;
        final String name;
        final String initials;
        final int x, y, z, rgb;
        final boolean visible;
        final String set;

        private Row(boolean xaero, BuiltinWaypoints.Entry builtin, XaeroWaypoints.Wp xwp, String id,
                    String name, String initials, int x, int y, int z, int rgb, boolean visible, String set) {
            this.xaero = xaero;
            this.builtin = builtin;
            this.xwp = xwp;
            this.id = id;
            this.name = name;
            this.initials = initials;
            this.x = x;
            this.y = y;
            this.z = z;
            this.rgb = rgb & 0xFFFFFF;
            this.visible = visible;
            this.set = set == null ? "" : set;
        }

        static Row builtin(BuiltinWaypoints.Entry e) {
            return new Row(false, e, null, "b:" + e.id, e.name, e.initials(), e.x, e.y, e.z,
                    e.color, e.visible, "");
        }

        static Row xaero(XaeroWaypoints.Wp w) {
            return new Row(true, null, w, "x:" + w.id, w.name, w.initials, w.x, w.y, w.z,
                    w.rgb, !w.disabled, w.setName);
        }
    }

    private final Host host;
    private Mode mode = Mode.CLOSED;
    private List<Row> rows = List.of();
    private boolean rowsDirty = true;
    private int selected = -1;
    private String selectedId;
    private int scroll;
    private String error = "";

    // edit state
    private boolean editNew;
    private boolean editXaero;
    private String editBuiltinId;
    private XaeroWaypoints.Wp editXaeroWp;
    private final String[] fields = new String[]{"", "", "", ""};
    private int focus;
    private int editColor = BuiltinWaypoints.PALETTE[0];
    /** Original colour of an edited entry; kept untouched unless the user picks a swatch. */
    private int editOriginalColor = BuiltinWaypoints.PALETTE[0];
    private boolean editColorTouched;
    private boolean editVisible = true;

    // layout (recomputed every render, read by hit tests)
    private int viewW = 480, viewH = 270;
    private int pX, pY, pW, pH;
    private int bodyX, bodyY, bodyW, bodyH, rowCap = 1, maxScroll;
    private int errorY = -1;
    private final List<Btn> buttons = new ArrayList<>();
    private final int[][] fieldRect = new int[4][4];
    private final int[][] colorRect = new int[BuiltinWaypoints.PALETTE.length][4];
    private final int[] visibleRect = new int[4];
    private boolean editRects;

    public WaypointUi(Host host) {
        this.host = host;
    }

    public boolean isOpen() {
        return mode != Mode.CLOSED;
    }

    public boolean isEditing() {
        return mode == Mode.EDIT;
    }

    public boolean isManager() {
        return mode == Mode.MANAGER;
    }

    /** Only true while the manager (not the editor) is showing; map overlays can keep drawing dots. */
    public boolean isModalOverlay() {
        return mode != Mode.CLOSED;
    }

    public void close() {
        mode = Mode.CLOSED;
        error = "";
        editRects = false;
        buttons.clear();
    }

    public void openManager() {
        BuiltinWaypoints.reloadIfCorrupt();
        rowsDirty = true;
        ensureRows();
        mode = Mode.MANAGER;
        error = "";
        editRects = false;
        if (selected < 0 && !rows.isEmpty()) {
            selected = 0;
            selectedId = rows.get(0).id;
        }
        scroll = 0;
    }

    public void openAdd(int x, int y, int z) {
        BuiltinWaypoints.reloadIfCorrupt();
        ensureRows();
        int builtinCount = 0;
        for (Row r : rows) if (!r.xaero) builtinCount++;
        fields[0] = Component.translatable("voxymap.waypoints.defaultName", builtinCount + 1).getString();
        fields[1] = Integer.toString(x);
        fields[2] = Integer.toString(y);
        fields[3] = Integer.toString(z);
        editColor = BuiltinWaypoints.PALETTE[builtinCount % BuiltinWaypoints.PALETTE.length];
        editOriginalColor = editColor;
        editColorTouched = true;
        editVisible = true;
        editNew = true;
        editXaero = false;
        editXaeroWp = null;
        editBuiltinId = null;
        focus = 0;
        error = "";
        editRects = false;
        mode = Mode.EDIT;
    }

    private void openEditSelected() {
        Row row = selectedRow();
        if (row == null) return;
        if (row.xaero) {
            if (!XaeroWaypoints.managementAvailable() || !row.xwp.editableFields()
                    || !XaeroWaypoints.editingAllowed()) {
                error = "voxymap.waypoints.xaeroReadOnly";
                return;
            }
            fields[0] = row.xwp.name == null ? "" : row.xwp.name;
            fields[1] = Integer.toString(row.xwp.x);
            fields[2] = Integer.toString(row.xwp.y);
            fields[3] = Integer.toString(row.xwp.z);
            editColor = BuiltinWaypoints.normalizeColor(row.xwp.rgb);
            editOriginalColor = row.xwp.rgb;
            editColorTouched = false;
            editVisible = !row.xwp.disabled;
            editXaeroWp = row.xwp;
            editBuiltinId = null;
            editXaero = true;
            editNew = false;
        } else {
            BuiltinWaypoints.Entry e = row.builtin;
            fields[0] = e.name;
            fields[1] = Integer.toString(e.x);
            fields[2] = Integer.toString(e.y);
            fields[3] = Integer.toString(e.z);
            editColor = BuiltinWaypoints.normalizeColor(e.color);
            editOriginalColor = e.color;
            editColorTouched = false;
            editVisible = e.visible;
            editXaeroWp = null;
            editBuiltinId = e.id;
            editXaero = false;
            editNew = false;
        }
        focus = 0;
        error = "";
        editRects = false;
        mode = Mode.EDIT;
    }

    private void ensureRows() {
        if (!rowsDirty) return;
        rowsDirty = false;
        List<Row> out = new ArrayList<>();
        for (BuiltinWaypoints.Entry e : BuiltinWaypoints.all()) out.add(Row.builtin(e));
        if (XaeroWaypoints.available()) {
            for (XaeroWaypoints.Wp w : XaeroWaypoints.snapshotForManagement()) out.add(Row.xaero(w));
        }
        rows = out;
        int idx = -1;
        if (selectedId != null) {
            for (int i = 0; i < rows.size(); i++) {
                if (selectedId.equals(rows.get(i).id)) {
                    idx = i;
                    break;
                }
            }
        }
        if (idx >= 0) selected = idx;
        if (rows.isEmpty()) {
            selected = -1;
            selectedId = null;
        } else {
            if (selected < 0 || selected >= rows.size()) selected = 0;
            selectedId = rows.get(selected).id;
        }
    }

    private Row selectedRow() {
        ensureRows();
        if (selected < 0 || selected >= rows.size()) return null;
        return rows.get(selected);
    }

    // ---- input --------------------------------------------------------------------------------

    public boolean keyPressed(int keyCode) {
        if (!isOpen()) return false;
        if (mode == Mode.EDIT) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                mode = Mode.MANAGER;
                error = "";
                editRects = false;
            } else if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                saveEdit();
            } else if (keyCode == GLFW.GLFW_KEY_TAB) {
                focus = (focus + 1) % 4;
            } else if (keyCode == GLFW.GLFW_KEY_BACKSPACE) {
                String s = fields[focus];
                if (!s.isEmpty()) {
                    int cut = s.offsetByCodePoints(s.length(), -1);
                    fields[focus] = s.substring(0, cut);
                }
            }
            return true;
        }
        if (mode == Mode.CONFIRM_DELETE) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                mode = Mode.MANAGER;
                error = "";
            } else if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                deleteConfirmed();
            } else if (keyCode == GLFW.GLFW_KEY_DELETE) {
                deleteConfirmed();
            }
            return true;
        }
        if (mode == Mode.MANAGER) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                close();
            } else if (keyCode == GLFW.GLFW_KEY_UP) {
                moveSelection(-1);
            } else if (keyCode == GLFW.GLFW_KEY_DOWN) {
                moveSelection(1);
            } else if (keyCode == GLFW.GLFW_KEY_PAGE_UP) {
                moveSelection(-Math.max(1, rowCap));
            } else if (keyCode == GLFW.GLFW_KEY_PAGE_DOWN) {
                moveSelection(Math.max(1, rowCap));
            } else if (keyCode == GLFW.GLFW_KEY_HOME) {
                ensureRows();
                if (!rows.isEmpty()) selectIndex(0);
            } else if (keyCode == GLFW.GLFW_KEY_END) {
                ensureRows();
                if (!rows.isEmpty()) selectIndex(rows.size() - 1);
            } else if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                openEditSelected();
            } else if (keyCode == GLFW.GLFW_KEY_DELETE) {
                askDeleteSelected();
            }
            return true;
        }
        return true;
    }

    /** Printable code point from MapScreen's charTyped event. */
    public boolean charTyped(String codePointString) {
        if (!isOpen() || mode != Mode.EDIT || codePointString == null || codePointString.isEmpty()) return true;
        int cp = codePointString.codePointAt(0);
        if (cp < 32 || cp == 127) return true;
        if (focus == 0) {
            String cur = fields[0];
            if (cur.codePointCount(0, cur.length()) < BuiltinWaypoints.MAX_NAME_LENGTH) fields[0] = cur + codePointString;
        } else {
            String cur = fields[focus];
            if (cp >= '0' && cp <= '9') {
                if (cur.length() < 9) fields[focus] = cur + codePointString;
            } else if (cp == '-' && cur.isEmpty()) {
                fields[focus] = "-";
            }
        }
        return true;
    }

    public boolean mouseClicked(double mx, double my, int button) {
        if (!isOpen()) return false;
        if (button != 0) return true;
        for (int i = buttons.size() - 1; i >= 0; i--) {
            Btn b = buttons.get(i);
            if (b.enabled && mx >= b.x && mx <= b.x + b.w && my >= b.y && my <= b.y + b.h) {
                handleAction(b.action);
                return true;
            }
        }
        if (mode == Mode.MANAGER) {
            ensureRows();
            if (mx >= bodyX && mx <= bodyX + bodyW && my >= bodyY && my < bodyY + rowCap * ROW_H) {
                int idx = scroll + (int) ((my - bodyY) / ROW_H);
                if (idx >= 0 && idx < rows.size()) selectIndex(idx);
            }
        } else if (mode == Mode.EDIT && editRects) {
            for (int i = 0; i < 4; i++) {
                if (inRect(fieldRect[i], mx, my)) {
                    focus = i;
                    return true;
                }
            }
            for (int i = 0; i < colorRect.length; i++) {
                if (inRect(colorRect[i], mx, my)) {
                    editColor = BuiltinWaypoints.PALETTE[i];
                    editColorTouched = true;
                    return true;
                }
            }
            if (inRect(visibleRect, mx, my)) editVisible = !editVisible;
        }
        return true;
    }

    public boolean mouseScrolled(double mx, double my, double scrollY) {
        if (!isOpen()) return false;
        if (mode == Mode.MANAGER && scrollY != 0) {
            ensureRows();
            if (mx >= bodyX && mx <= bodyX + bodyW && my >= bodyY && my <= bodyY + bodyH) {
                scroll = clamp(scroll + (scrollY > 0 ? -1 : 1), 0, maxScroll);
            }
        }
        return true;
    }

    /** Re-read the active book after MapScreen synced it to the current save/dimension. */
    public void onWorldKeyChanged() {
        if (mode != Mode.CLOSED) close();
        rowsDirty = true;
        selected = -1;
        selectedId = null;
        scroll = 0;
    }

    private void handleAction(int action) {
        switch (action) {
            case ACT_CLOSE:
            case ACT_CANCEL:
                if (mode == Mode.MANAGER) {
                    close();
                } else {
                    mode = Mode.MANAGER;
                    error = "";
                    editRects = false;
                }
                break;
            case ACT_ADD:
                int[] pos = host.waypointPlayerPos();
                if (pos != null) openAdd(pos[0], pos[1], pos[2]);
                else error = "voxymap.waypoints.err.notFound";
                break;
            case ACT_EDIT:
                openEditSelected();
                break;
            case ACT_DELETE:
                askDeleteSelected();
                break;
            case ACT_TELEPORT:
                teleportSelected();
                break;
            case ACT_COPY:
                copySelected();
                break;
            case ACT_XAERO_ADD:
                addXaeroHere();
                break;
            case ACT_SAVE:
                saveEdit();
                break;
            default:
                break;
        }
    }

    private void askDeleteSelected() {
        Row row = selectedRow();
        if (row == null) return;
        if (row.xaero && (!XaeroWaypoints.managementAvailable() || !row.xwp.editableFields()
                || !XaeroWaypoints.editingAllowed())) {
            error = "voxymap.waypoints.xaeroReadOnly";
            return;
        }
        error = "";
        mode = Mode.CONFIRM_DELETE;
    }

    private void deleteConfirmed() {
        Row row = selectedRow();
        if (row == null) {
            mode = Mode.MANAGER;
            return;
        }
        if (row.xaero) {
            if (!XaeroWaypoints.deleteWaypoint(row.xwp)) {
                mode = Mode.MANAGER;
                error = xaeroErrorKey(XaeroWaypoints.lastErrorKey());
                host.waypointNotify(Component.translatable(error));
                return;
            }
        } else {
            if (!BuiltinWaypoints.remove(row.builtin.id)) {
                mode = Mode.MANAGER;
                error = builtinErrorKey(BuiltinWaypoints.lastErrorKey());
                host.waypointNotify(Component.translatable(error));
                return;
            }
        }
        mode = Mode.MANAGER;
        error = "";
        selectedId = null;
        selected = -1;
        rowsDirty = true;
        host.waypointInvalidateCache();
        ensureRows();
        host.waypointNotify(Component.translatable("voxymap.waypoints.deleted"));
    }

    private void saveEdit() {
        Integer x = parseInt(fields[1]), y = parseInt(fields[2]), z = parseInt(fields[3]);
        if (x == null || y == null || z == null || !BuiltinWaypoints.validCoords(x, y, z)) {
            error = "voxymap.waypoints.err.coords";
            return;
        }
        String name = BuiltinWaypoints.sanitizeName(fields[0]);
        if (name.isEmpty()) {
            error = "voxymap.waypoints.err.name";
            return;
        }
        int saveColor = editColorTouched ? editColor : editOriginalColor;
        if (editXaero) {
            if (editXaeroWp == null) {
                error = "voxymap.waypoints.err.generic";
                return;
            }
            if (!XaeroWaypoints.setWaypoint(editXaeroWp, name, x, y, z, saveColor, editVisible)) {
                error = xaeroErrorKey(XaeroWaypoints.lastErrorKey());
                return;
            }
            selectedId = "x:" + editXaeroWp.id;
        } else if (editNew) {
            BuiltinWaypoints.Entry created = BuiltinWaypoints.add(name, x, y, z, editColor, editVisible);
            if (created == null) {
                error = builtinErrorKey(BuiltinWaypoints.lastErrorKey());
                return;
            }
            selectedId = "b:" + created.id;
        } else {
            if (!BuiltinWaypoints.update(editBuiltinId, name, x, y, z, saveColor, editVisible)) {
                error = builtinErrorKey(BuiltinWaypoints.lastErrorKey());
                return;
            }
            selectedId = "b:" + editBuiltinId;
        }
        rowsDirty = true;
        mode = Mode.MANAGER;
        error = "";
        editRects = false;
        host.waypointInvalidateCache();
        ensureRows();
        host.waypointNotify(Component.translatable("voxymap.waypoints.saved"));
    }

    private void teleportSelected() {
        Row row = selectedRow();
        if (row == null || !VoxyMapConfig.TELEPORT_ENABLED.get()) return;
        int x = row.x, y = row.y, z = row.z;
        close();
        host.waypointTeleport(x, y, z);
    }

    private void copySelected() {
        Row row = selectedRow();
        if (row == null) return;
        host.waypointCopy(row.x + " " + row.y + " " + row.z);
        error = "";
        host.waypointNotify(Component.translatable("voxymap.waypoints.copied"));
    }

    private void addXaeroHere() {
        if (!XaeroWaypoints.dialogAvailable()) {
            error = "voxymap.ui.xaeroMissing";
            return;
        }
        boolean opened = host.waypointOpenXaeroAddHere();
        if (opened) {
            close();
        } else {
            error = "voxymap.ui.xaeroMissing";
        }
    }

    private static Integer parseInt(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty() || t.length() > 12) return null;
        try {
            long v = Long.parseLong(t);
            if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) return null;
            return (int) v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String builtinErrorKey(String code) {
        if ("name".equals(code)) return "voxymap.waypoints.err.name";
        if ("coords".equals(code)) return "voxymap.waypoints.err.coords";
        if ("limit".equals(code)) return "voxymap.waypoints.err.limit";
        if ("corrupt".equals(code)) return "voxymap.waypoints.err.corrupt";
        return "voxymap.waypoints.err.io";
    }

    private static String xaeroErrorKey(String code) {
        if ("permission".equals(code)) return "voxymap.waypoints.err.permission";
        if ("readonly".equals(code) || "unavailable".equals(code)) return "voxymap.waypoints.xaeroReadOnly";
        if ("invalid".equals(code)) return "voxymap.waypoints.err.coords";
        return "voxymap.waypoints.err.xaero";
    }

    private void selectIndex(int idx) {
        ensureRows();
        if (rows.isEmpty()) return;
        selected = clamp(idx, 0, rows.size() - 1);
        selectedId = rows.get(selected).id;
        if (!error.isEmpty()) error = "";
        ensureSelectedVisible();
    }

    private void moveSelection(int delta) {
        ensureRows();
        if (rows.isEmpty()) return;
        selectIndex((selected < 0 ? 0 : selected) + delta);
    }

    private void ensureSelectedVisible() {
        if (selected < 0) return;
        if (selected < scroll) scroll = selected;
        if (selected >= scroll + rowCap) scroll = selected - rowCap + 1;
        scroll = clamp(scroll, 0, Math.max(0, rows.size() - rowCap));
    }

    // ---- rendering ----------------------------------------------------------------------------

    public void render(GuiGraphicsExtractor g, Font font, int width, int height, int mouseX, int mouseY) {
        if (!isOpen()) return;
        viewW = width;
        viewH = height;
        if (mode != Mode.EDIT) ensureRows();
        layout(font);
        g.fill(0, 0, width, height, 0xB80A0A0A);
        if (mode == Mode.CONFIRM_DELETE) {
            drawConfirm(g, font, mouseX, mouseY);
            return;
        }
        drawPanel(g);
        if (mode == Mode.EDIT) {
            drawEditor(g, font, mouseX, mouseY);
        } else {
            drawManager(g, font, mouseX, mouseY);
        }
        for (Btn b : buttons) drawButton(g, font, b, mouseX, mouseY);
    }

    private void layout(Font font) {
        buttons.clear();
        editRects = false;
        errorY = -1;
        if (mode == Mode.CONFIRM_DELETE) {
            pW = Math.min(Math.max(250, viewW - 24), 390);
            if (pW > viewW - 8) pW = Math.max(170, viewW - 8);
            pH = Math.min(Math.max(130, viewH - 40), 158);
            if (pH > viewH - 8) pH = Math.max(120, viewH - 8);
            pX = (viewW - pW) / 2;
            pY = (viewH - pH) / 2;
            buttons.add(new Btn(ACT_CLOSE, Component.literal("x"), 14));
            Btn a = new Btn(ACT_DELETE, tr("voxymap.waypoints.delete"), Math.max(60, font.width(tr("voxymap.waypoints.delete")) + 18));
            Btn b = new Btn(ACT_CANCEL, tr("voxymap.waypoints.cancel"), Math.max(60, font.width(tr("voxymap.waypoints.cancel")) + 18));
            int total = a.w + b.w + BTN_GAP;
            int bx = pX + (pW - total) / 2;
            int by = pY + pH - BTN_H - 12;
            a.x = bx; a.y = by; a.h = BTN_H;
            b.x = bx + a.w + BTN_GAP; b.y = by; b.h = BTN_H;
            buttons.get(0).x = pX + pW - 20; buttons.get(0).y = pY + 7; buttons.get(0).h = 14;
            buttons.add(a);
            buttons.add(b);
            return;
        }
        pW = Math.min(Math.max(280, viewW - 24), 460);
        if (pW > viewW - 8) pW = Math.max(180, viewW - 8);
        pH = Math.min(Math.max(190, viewH - 20), mode == Mode.EDIT ? 246 : 322);
        if (pH > viewH - 8) pH = Math.max(150, viewH - 8);
        pX = (viewW - pW) / 2;
        pY = (viewH - pH) / 2;
        bodyX = pX + PAD;
        bodyW = pW - 2 * PAD;
        bodyY = pY + HEADER_H + 2;
        Btn close = new Btn(ACT_CLOSE, Component.literal("x"), 14);
        close.x = pX + pW - 20; close.y = pY + 7; close.h = 14;
        buttons.add(close);
        if (mode == Mode.EDIT) {
            bodyH = pH - HEADER_H - 8;
            Btn save = new Btn(ACT_SAVE, tr("voxymap.waypoints.save"), Math.max(54, font.width(tr("voxymap.waypoints.save")) + 18));
            Btn cancel = new Btn(ACT_CANCEL, tr("voxymap.waypoints.cancel"), Math.max(54, font.width(tr("voxymap.waypoints.cancel")) + 18));
            int total = save.w + cancel.w + BTN_GAP;
            int bx = bodyX + (bodyW - total) / 2;
            int by = pY + pH - BTN_H - 8;
            save.x = bx; save.y = by; save.h = BTN_H;
            cancel.x = bx + save.w + BTN_GAP; cancel.y = by; cancel.h = BTN_H;
            buttons.add(save);
            buttons.add(cancel);
            return;
        }
        // MANAGER footer: primary row + optional secondary row, wrapped if the panel is narrow.
        List<Btn> specs = new ArrayList<>();
        specs.add(spec(font, ACT_ADD, "voxymap.waypoints.add"));
        specs.add(spec(font, ACT_EDIT, "voxymap.waypoints.edit"));
        specs.add(spec(font, ACT_DELETE, "voxymap.waypoints.delete"));
        List<List<Btn>> rowsOfButtons = new ArrayList<>();
        List<Btn> current = new ArrayList<>();
        int used = 0;
        for (Btn b : specs) {
            if (!current.isEmpty() && used + b.w > bodyW) {
                rowsOfButtons.add(current);
                current = new ArrayList<>();
                used = 0;
            }
            current.add(b);
            used += b.w + BTN_GAP;
        }
        if (!current.isEmpty()) rowsOfButtons.add(current);

        List<Btn> secondary = new ArrayList<>();
        if (VoxyMapConfig.TELEPORT_ENABLED.get()) secondary.add(spec(font, ACT_TELEPORT, "voxymap.waypoints.teleport"));
        secondary.add(spec(font, ACT_COPY, "voxymap.waypoints.copy"));
        if (XaeroWaypoints.dialogAvailable()) secondary.add(spec(font, ACT_XAERO_ADD, "voxymap.waypoints.xaeroAdd"));
        List<Btn> secCur = new ArrayList<>();
        used = 0;
        for (Btn b : secondary) {
            if (!secCur.isEmpty() && used + b.w > bodyW) {
                rowsOfButtons.add(secCur);
                secCur = new ArrayList<>();
                used = 0;
            }
            secCur.add(b);
            used += b.w + BTN_GAP;
        }
        if (!secCur.isEmpty()) rowsOfButtons.add(secCur);
        int footerH = rowsOfButtons.size() * (BTN_H + 4) + 2;
        int footerTop = pY + pH - 6 - rowsOfButtons.size() * (BTN_H + 4) + 2;
        int ry = footerTop;
        for (List<Btn> rowB : rowsOfButtons) {
            int total = 0;
            for (Btn b : rowB) total += b.w;
            total += Math.max(0, rowB.size() - 1) * BTN_GAP;
            int bx = bodyX + Math.max(0, (bodyW - total) / 2);
            for (Btn b : rowB) {
                b.x = bx; b.y = ry; b.h = BTN_H;
                buttons.add(b);
                bx += b.w + BTN_GAP;
            }
            ry += BTN_H + 4;
        }
        int errH = error.isEmpty() ? 0 : 14;
        int bottom = footerTop - (errH > 0 ? errH : 2) - 2;
        bodyH = Math.max(ROW_H, bottom - bodyY);
        rowCap = Math.max(1, bodyH / ROW_H);
        if (errH > 0) errorY = bodyY + bodyH + 2;
    }

    private static Btn spec(Font font, int action, String labelKey) {
        Component label = tr(labelKey);
        int w = Math.max(42, Math.min(180, font.width(label) + 16));
        return new Btn(action, label, w);
    }

    private static Component tr(String key) {
        return Component.translatable(key);
    }

    private void drawPanel(GuiGraphicsExtractor g) {
        g.fill(pX, pY, pX + pW, pY + pH, COL_PANEL);
        g.fill(pX, pY, pX + pW, pY + 1, COL_BORDER);
        g.fill(pX, pY + pH - 1, pX + pW, pY + pH, COL_BORDER);
        g.fill(pX, pY, pX + 1, pY + pH, COL_BORDER);
        g.fill(pX + pW - 1, pY, pX + pW, pY + pH, COL_BORDER);
    }

    private void drawManager(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY) {
        Component title = tr("voxymap.waypoints.title");
        int builtin = 0, xaero = 0;
        for (Row r : rows) if (r.xaero) xaero++; else builtin++;
        Component count = Component.translatable("voxymap.waypoints.count", builtin, xaero);
        g.text(font, title, pX + 10, pY + 9, COL_ACCENT);
        int countW = font.width(count);
        if (pX + 16 + font.width(title) + countW + 30 < pX + pW) {
            g.text(font, count, pX + pW - 28 - countW, pY + 9, COL_DIM);
        }
        maxScroll = Math.max(0, rows.size() - rowCap);
        scroll = clamp(scroll, 0, maxScroll);
        ensureSelectedVisible();
        if (rows.isEmpty()) {
            Component empty = tr("voxymap.waypoints.empty");
            String line = ellipsize(font, empty.getString(), bodyW - 12);
            g.text(font, Component.literal(line), bodyX + (bodyW - font.width(line)) / 2,
                    bodyY + Math.max(8, bodyH / 2 - 12), COL_DIM);
            if (XaeroWaypoints.installed() && !XaeroWaypoints.available()) {
                String hint = ellipsize(font, tr("voxymap.waypoints.xaeroUnavailable").getString(), bodyW - 12);
                g.text(font, Component.literal(hint), bodyX + (bodyW - font.width(hint)) / 2,
                        bodyY + Math.max(22, bodyH / 2 + 4), COL_XAERO);
            }
        } else {
            int end = Math.min(rows.size(), scroll + rowCap);
            for (int i = scroll; i < end; i++) {
                Row row = rows.get(i);
                int ry = bodyY + (i - scroll) * ROW_H;
                boolean sel = i == selected;
                boolean hov = mouseX >= bodyX && mouseX <= bodyX + bodyW && mouseY >= ry && mouseY < ry + ROW_H;
                if (sel) {
                    g.fill(bodyX, ry, bodyX + bodyW, ry + ROW_H, COL_SELECTED);
                    g.fill(bodyX, ry, bodyX + 2, ry + ROW_H, COL_ACCENT);
                } else if (hov) {
                    g.fill(bodyX, ry, bodyX + bodyW, ry + ROW_H, COL_ROW_HOVER);
                }
                int alpha = row.visible ? 255 : 130;
                int rgb = row.rgb;
                int dotX = bodyX + 8, dotY = ry + 8;
                g.fill(dotX, dotY, dotX + 9, dotY + 9, withAlpha(0xB0000000, alpha / 255f));
                g.fill(dotX + 1, dotY + 1, dotX + 8, dotY + 8, withAlpha(0xFF000000 | rgb, alpha / 255f));
                if (row.xaero) {
                    // extra visual cue on the map-list dot: amber corner ticks around Xaero rows
                    g.fill(dotX - 1, dotY - 1, dotX, dotY + 10, withAlpha(COL_XAERO, alpha / 255f));
                    g.fill(dotX + 9, dotY - 1, dotX + 10, dotY + 10, withAlpha(COL_XAERO, alpha / 255f));
                }
                String badgeLabel = row.xaero ? tr("voxymap.waypoints.badge.xaero").getString()
                        : tr("voxymap.waypoints.badge.builtin").getString();
                int badgeW = font.width(badgeLabel) + 8;
                int badgeColor = row.xaero ? COL_XAERO : COL_BUILTIN;
                int badgeX = bodyX + bodyW - 6 - badgeW;
                g.fill(badgeX, ry + 4, badgeX + badgeW, ry + 15, withAlpha(badgeColor, 0.18f));
                g.fill(badgeX, ry + 15, badgeX + badgeW, ry + 16, withAlpha(badgeColor, 0.65f));
                g.text(font, Component.literal(badgeLabel), badgeX + 4, ry + 6, withAlpha(badgeColor, alpha / 255f));
                int textX = bodyX + 24;
                int maxNameW = Math.max(20, badgeX - 6 - textX);
                String name = row.name;
                if (!row.visible) name = name + " \u00b7 " + tr("voxymap.waypoints.hidden").getString();
                g.text(font, Component.literal(ellipsize(font, name, maxNameW)), textX, ry + 4,
                        withAlpha(sel ? 0xFFFFFFFF : COL_TEXT, alpha / 255f));
                String coords = row.x + " " + row.y + " " + row.z;
                if (!row.set.isEmpty()) coords += " \u00b7 " + row.set;
                g.text(font, Component.literal(ellipsize(font, coords, bodyW - 28)), textX, ry + 14,
                        withAlpha(COL_DIM, alpha / 255f));
            }
            if (rows.size() > rowCap && maxScroll > 0) {
                int trackX = pX + pW - 6;
                g.fill(trackX, bodyY, trackX + 2, bodyY + bodyH, 0x30FFFFFF);
                int thumbH = Math.max(12, bodyH * rowCap / rows.size());
                int thumbY = bodyY + (bodyH - thumbH) * scroll / maxScroll;
                g.fill(trackX, thumbY, trackX + 2, thumbY + thumbH, COL_ACCENT);
            }
        }
        if (!error.isEmpty() && errorY >= 0) {
            String line = ellipsize(font, tr(error).getString(), bodyW);
            g.text(font, Component.literal(line), bodyX, errorY, COL_ERROR);
        }
    }

    private void drawEditor(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY) {
        String titleKey = editXaero ? "voxymap.waypoints.editXaeroTitle"
                : (editNew ? "voxymap.waypoints.newTitle" : "voxymap.waypoints.editTitle");
        Component title = tr(titleKey);
        g.text(font, title, pX + 10, pY + 9, COL_ACCENT);
        String badgeLabel = (editXaero ? tr("voxymap.waypoints.badge.xaero") : tr("voxymap.waypoints.badge.builtin")).getString();
        int badgeColor = editXaero ? COL_XAERO : COL_BUILTIN;
        int badgeW = font.width(badgeLabel) + 8;
        int titleRight = pX + 16 + font.width(title);
        int badgeX = Math.min(pX + pW - 28 - badgeW, titleRight + 6);
        if (badgeX >= titleRight) {
            g.fill(badgeX, pY + 9, badgeX + badgeW, pY + 20, withAlpha(badgeColor, 0.18f));
            g.fill(badgeX, pY + 20, badgeX + badgeW, pY + 21, withAlpha(badgeColor, 0.65f));
            g.text(font, Component.literal(badgeLabel), badgeX + 4, pY + 11, badgeColor);
        }
        int y = bodyY + 2;
        g.text(font, tr("voxymap.waypoints.name"), bodyX, y, COL_DIM);
        y += 11;
        fieldRect[0][0] = bodyX; fieldRect[0][1] = y; fieldRect[0][2] = bodyX + bodyW; fieldRect[0][3] = y + 18;
        drawField(g, font, fieldRect[0], fields[0], focus == 0);
        y += 26;
        int gap = 6;
        int cw = Math.max(30, (bodyW - gap * 2) / 3);
        String[] axis = {"X", "Y", "Z"};
        for (int i = 0; i < 3; i++) {
            int bx = bodyX + i * (cw + gap);
            g.text(font, Component.literal(axis[i]), bx, y, COL_DIM);
            fieldRect[i + 1][0] = bx; fieldRect[i + 1][1] = y + 10;
            fieldRect[i + 1][2] = bx + cw; fieldRect[i + 1][3] = y + 28;
            drawField(g, font, fieldRect[i + 1], fields[i + 1], focus == i + 1);
        }
        y += 36;
        g.text(font, tr("voxymap.waypoints.color"), bodyX, y, COL_DIM);
        y += 11;
        int swatchStep = Math.min(18, Math.max(1, (bodyW - 4) / BuiltinWaypoints.PALETTE.length));
        int swatchSize = Math.max(6, Math.min(15, swatchStep - 2));
        for (int i = 0; i < BuiltinWaypoints.PALETTE.length; i++) {
            int bx = bodyX + i * swatchStep;
            colorRect[i][0] = bx; colorRect[i][1] = y;
            colorRect[i][2] = bx + swatchSize; colorRect[i][3] = y + swatchSize;
            boolean sel = BuiltinWaypoints.PALETTE[i] == editColor;
            g.fill(bx, y, bx + swatchSize, y + swatchSize, sel ? 0xFFFFFFFF : COL_BORDER);
            g.fill(bx + 1, y + 1, bx + swatchSize - 1, y + swatchSize - 1, 0xFF000000 | BuiltinWaypoints.PALETTE[i]);
            if (sel) g.fill(bx + swatchSize, y, bx + swatchSize + 1, y + swatchSize, COL_ACCENT);
        }
        y += 24;
        visibleRect[0] = bodyX; visibleRect[1] = y; visibleRect[2] = bodyX + 12; visibleRect[3] = y + 12;
        g.fill(bodyX, y, bodyX + 12, y + 12, COL_FIELD);
        g.fill(bodyX, y, bodyX + 12, y + 1, COL_BORDER);
        g.fill(bodyX, y + 11, bodyX + 12, y + 12, COL_BORDER);
        g.fill(bodyX, y, bodyX + 1, y + 12, COL_BORDER);
        g.fill(bodyX + 11, y, bodyX + 12, y + 12, COL_BORDER);
        if (editVisible) g.fill(bodyX + 3, y + 3, bodyX + 9, y + 9, COL_ACCENT);
        g.text(font, tr("voxymap.waypoints.visible"), bodyX + 18, y + 2, COL_TEXT);
        if (editXaero) {
            g.text(font, Component.literal(ellipsize(font, tr("voxymap.waypoints.xaeroNote").getString(), bodyW)),
                    bodyX, y + 18, COL_DIM);
        }
        editRects = true;
        if (!error.isEmpty()) {
            g.text(font, Component.literal(ellipsize(font, tr(error).getString(), bodyW)),
                    bodyX, pY + pH - BTN_H - 8 - 14, COL_ERROR);
        }
    }

    private void drawConfirm(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY) {
        drawPanel(g);
        g.text(font, tr("voxymap.waypoints.deleteTitle"), pX + 10, pY + 9, COL_ERROR);
        Row row = selectedRow();
        String name = row == null ? "" : row.name;
        String key = row != null && row.xaero ? "voxymap.waypoints.deleteConfirmXaero" : "voxymap.waypoints.deleteConfirm";
        String msg = Component.translatable(key, name).getString();
        List<String> lines = wrap(font, msg, pW - 28, 3);
        int y = pY + 34;
        for (String line : lines) {
            g.text(font, Component.literal(line), pX + 14, y, COL_TEXT);
            y += 11;
        }
    }

    private void drawField(GuiGraphicsExtractor g, Font font, int[] r, String text, boolean focused) {
        int x = r[0], y = r[1], x1 = r[2], y1 = r[3];
        g.fill(x, y, x1, y1, COL_FIELD);
        int border = focused ? COL_ACCENT : COL_BORDER;
        g.fill(x, y, x1, y + 1, border);
        g.fill(x, y1 - 1, x1, y1, border);
        g.fill(x, y, x + 1, y1, border);
        g.fill(x1 - 1, y, x1, y1, border);
        String shown = text == null ? "" : text;
        if (focused) shown += "_";
        int maxW = Math.max(4, x1 - x - 8);
        while (font.width(shown) > maxW && shown.length() > 1) shown = shown.substring(1);
        g.enableScissor(x + 2, y + 1, x1 - 2, y1 - 1);
        g.text(font, Component.literal(shown), x + 4, y + (y1 - y - font.lineHeight) / 2 + 1, COL_TEXT);
        g.disableScissor();
    }

    private void drawButton(GuiGraphicsExtractor g, Font font, Btn b, int mouseX, int mouseY) {
        boolean hover = b.enabled && mouseX >= b.x && mouseX <= b.x + b.w && mouseY >= b.y && mouseY <= b.y + b.h;
        g.fill(b.x, b.y, b.x + b.w, b.y + b.h, hover ? 0xFF2A3A50 : 0xFF1E2834);
        g.fill(b.x, b.y, b.x + b.w, b.y + 1, hover ? COL_ACCENT : COL_BORDER);
        int tw = font.width(b.label);
        int tx = b.x + Math.max(2, (b.w - tw) / 2);
        int ty = b.y + (b.h - font.lineHeight) / 2 + 1;
        g.text(font, b.label, tx, ty, b.enabled ? (hover ? 0xFFFFFFFF : COL_TEXT) : COL_DIM);
    }

    // ---- small pure helpers -------------------------------------------------------------------

    private static boolean inRect(int[] r, double mx, double my) {
        return r != null && r.length >= 4 && r[2] > r[0] && mx >= r[0] && mx <= r[2] && my >= r[1] && my <= r[3];
    }

    private static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static int withAlpha(int color, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(((color >>> 24) & 0xFF) * alpha)));
        return (a << 24) | (color & 0xFFFFFF);
    }

    private static String ellipsize(Font font, String text, int maxW) {
        if (text == null) return "";
        if (font.width(text) <= maxW) return text;
        String dots = "\u2026";
        int end = text.length();
        while (end > 0 && font.width(text.substring(0, end)) + font.width(dots) > maxW) {
            end = text.offsetByCodePoints(end, -1);
            if (end <= 0) break;
        }
        return end <= 0 ? dots : text.substring(0, end) + dots;
    }

    private static List<String> wrap(Font font, String text, int maxW, int maxLines) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) return lines;
        StringBuilder line = new StringBuilder();
        int i = 0;
        while (i < text.length() && lines.size() < maxLines) {
            int cp = text.codePointAt(i);
            int len = Character.charCount(cp);
            String cand = line.toString() + new String(Character.toChars(cp));
            if (line.length() > 0 && font.width(cand) > maxW) {
                lines.add(line.toString());
                line.setLength(0);
                if (lines.size() == maxLines) break;
                continue;
            }
            line.appendCodePoint(cp);
            i += len;
        }
        if (lines.size() < maxLines) {
            if (i < text.length()) {
                String rest = line + ellipsize(font, text.substring(i), Math.max(4, maxW - font.width(line.toString())));
                lines.add(rest);
            } else if (line.length() > 0) {
                lines.add(line.toString());
            }
        }
        return lines;
    }
}
