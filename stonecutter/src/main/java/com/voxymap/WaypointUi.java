package com.voxymap;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-map waypoint manager / editor, drawn as a modal layer on top of MapScreen.
 *
 * <p>Visual language and controls come from {@link VoxymapUi}, the same painters used by the
 * configuration/feedback screen. The name field is a real vanilla EditBox (via
 * {@link WaypointTextField}) so Chinese/IME input works exactly like the feedback dialog on each
 * platform. No new screen or key binding is needed.</p>
 *
 * <p>Copied verbatim to the NeoForge tree except for the GuiGraphicsExtractor import.</p>
 */
public final class WaypointUi {
    public interface Host {
        void waypointNotify(Component message);
        void waypointCopy(String text);
        void waypointTeleport(int x, int y, int z);
        void waypointInvalidateCache();
        boolean waypointOpenXaeroAddHere();
        int[] waypointPlayerPos();
        Font waypointFont();
        void waypointNameFocusChanged(EditBox widget, boolean focused);
    }


    private static final int HEADER_H = 24;
    private static final int PAD = 8;
    private static final int ROW_H = 30;
    private static final int BTN_H = 20;
    private static final int BTN_GAP = 6;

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
    private static final int ACT_TOGGLE_WAYPOINTS = 9;

    private static final class Btn {
        final int action;
        final String fullText;
        Component label;
        int w;
        int x, y, h;
        boolean enabled = true;

        Btn(int action, Component label, int w) {
            this.action = action;
            this.label = label;
            this.fullText = label.getString();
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
    private boolean closing;
    private float appearT;
    private float contentT = 1f;
    private long lastNs;
    private float lastDt = 0.016f;
    private final Map<String, Float> hoverMap = new HashMap<>();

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
    private int editOriginalColor = BuiltinWaypoints.PALETTE[0];
    private boolean editColorTouched;
    private boolean editVisible = true;
    private WaypointTextField nameInput;

    // layout (recomputed every render, read by hit tests)
    private int viewW = 480, viewH = 270;
    private int pX, pY, pW, pH;
    private int bodyX, bodyY, bodyW, bodyH, rowCap = 1, maxScroll;
    private int errorY = -1;
    private int[] rowY = new int[0];
    private int[] rowH = new int[0];
    private int selectedTextRight;
    private boolean scrollToSelection;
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

    public void close() {
        if (mode == Mode.CLOSED) return;
        releaseTextFocus();
        closing = true;
    }

    private void forceClose() {
        releaseTextFocus();
        mode = Mode.CLOSED;
        closing = false;
        appearT = 0f;
        contentT = 1f;
        error = "";
        editRects = false;
        buttons.clear();
        hoverMap.clear();
        scroll = 0;
        scrollToSelection = true;
    }

    public void openManager() {
        BuiltinWaypoints.reloadIfCorrupt();
        rowsDirty = true;
        ensureRows();
        boolean wasClosed = mode == Mode.CLOSED || closing;
        releaseTextFocus();
        mode = Mode.MANAGER;
        closing = false;
        error = "";
        editRects = false;
        if (wasClosed) appearT = 0f;
        contentT = 0f;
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
        String def = Component.translatable("voxymap.waypoints.defaultName", builtinCount + 1).getString();
        boolean wasClosed = mode == Mode.CLOSED || closing;
        ensureNameInput();
        nameInput.setValue(def);
        fields[0] = def;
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
        closing = false;
        if (wasClosed) appearT = 0f;
        contentT = 0f;
        applyFocus(0);
    }

    private void openEditSelected() {
        Row row = selectedRow();
        if (row == null) return;
        ensureNameInput();
        if (row.xaero) {
            if (!XaeroWaypoints.managementAvailable() || !row.xwp.editableFields()) {
                error = "voxymap.waypoints.xaeroReadOnly";
                return;
            }
            if (!XaeroWaypoints.editingAllowed()) {
                error = "voxymap.waypoints.err.permission";
                return;
            }
            String name = row.xwp.name == null ? "" : row.xwp.name;
            nameInput.setValue(name);
            fields[0] = name;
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
            nameInput.setValue(e.name);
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
        closing = false;
        contentT = 0f;
        applyFocus(0);
    }

    private void backToManager() {
        releaseTextFocus();
        mode = Mode.MANAGER;
        error = "";
        editRects = false;
        contentT = 0f;
        scrollToSelection = true;
        rowsDirty = true;
        ensureRows();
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

    // ---- text field / focus -------------------------------------------------------------------

    private WaypointTextField ensureNameInput() {
        if (nameInput == null) nameInput = new WaypointTextField(host.waypointFont(), 0, 0, 100, 16);
        return nameInput;
    }

    private void applyFocus(int newFocus) {
        focus = newFocus;
        WaypointTextField ni = nameInput;
        if (ni == null) return;
        boolean nameFocused = newFocus == 0;
        ni.setFocused(nameFocused);
        host.waypointNameFocusChanged(ni.widget(), nameFocused);
    }

    private void releaseTextFocus() {
        if (nameInput != null) {
            nameInput.setFocused(false);
            host.waypointNameFocusChanged(nameInput.widget(), false);
        }
    }

    // ---- input --------------------------------------------------------------------------------

    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (!isOpen()) return false;
        if (closing) return true;
        if (mode == Mode.EDIT) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                backToManager();
            } else if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                saveEdit();
            } else if (keyCode == GLFW.GLFW_KEY_TAB) {
                applyFocus((focus + 1) % 4);
            } else if (focus == 0 && nameInput != null) {
                nameInput.keyPressed(keyCode, scanCode, modifiers);
                fields[0] = nameInput.getValue();
            } else if (keyCode == GLFW.GLFW_KEY_BACKSPACE && focus > 0) {
                String s = fields[focus];
                if (!s.isEmpty()) fields[focus] = s.substring(0, s.length() - 1);
            }
            return true;
        }
        if (mode == Mode.CONFIRM_DELETE) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                backToManager();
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
    public boolean charTyped(int cp) {
        if (!isOpen() || closing) return true;
        if (mode != Mode.EDIT) return true;
        if (focus == 0) {
            if (nameInput != null) {
                // The real EditBox applies the platform's allowed-character filter and emits the
                // IME preedit/cursor handling; just keep our string mirror for re-open safety.
                nameInput.charTyped(cp);
                fields[0] = nameInput.getValue();
            }
            return true;
        }
        if (cp < 32 || cp == 127) return true;
        String cur = fields[focus];
        if (cp >= '0' && cp <= '9') {
            if (cur.length() < 9) fields[focus] = cur + Character.toString((char) cp);
        } else if (cp == '-' && cur.isEmpty()) {
            fields[focus] = "-";
        }
        return true;
    }

    public boolean mouseClicked(double mx, double my, int button) {
        if (!isOpen()) return false;
        if (closing) return true;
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
            if (mx >= bodyX && mx <= bodyX + bodyW && my >= bodyY && my <= bodyY + bodyH) {
                for (int i = scroll; i < rows.size() && i < rowY.length; i++) {
                    if (rowY[i] < 0) break;
                    if (my >= rowY[i] && my < rowY[i] + rowH[i]) {
                        selectIndex(i);
                        break;
                    }
                }
            }
        } else if (mode == Mode.EDIT && editRects) {
            for (int i = 0; i < 4; i++) {
                if (inRect(fieldRect[i], mx, my)) {
                    if (focus != i) applyFocus(i);
                    if (i == 0 && nameInput != null) nameInput.mouseClicked(mx, my, button);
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
        if (!closing && mode == Mode.MANAGER && scrollY != 0) {
            ensureRows();
            if (mx >= bodyX && mx <= bodyX + bodyW && my >= bodyY && my <= bodyY + bodyH) {
                scrollToSelection = false;
                scroll = clamp(scroll + (scrollY > 0 ? -1 : 1), 0, maxScroll);
            }
        }
        return true;
    }

    /** Re-read the active book after MapScreen synced it to the current save/dimension. */
    public void onWorldKeyChanged() {
        if (mode != Mode.CLOSED) forceClose();
        rowsDirty = true;
        selected = -1;
        selectedId = null;
        scroll = 0;
        rows = List.of();
    }

    private void handleAction(int action) {
        switch (action) {
            case ACT_CLOSE:
            case ACT_CANCEL:
                if (mode == Mode.MANAGER) {
                    close();
                } else {
                    backToManager();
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
                if (mode == Mode.CONFIRM_DELETE) deleteConfirmed();
                else askDeleteSelected();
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
            case ACT_TOGGLE_WAYPOINTS:
                MapData.INSTANCE.setShowWaypoints(!MapData.INSTANCE.showWaypoints());
                error = "";
                break;
            default:
                break;
        }
    }

    private void askDeleteSelected() {
        Row row = selectedRow();
        // Xaero deletion is intentionally not offered; built-in waypoints keep the confirm flow.
        if (row == null || row.xaero) return;
        error = "";
        mode = Mode.CONFIRM_DELETE;
        closing = false;
        contentT = 0f;
    }

    private void deleteConfirmed() {
        Row row = selectedRow();
        if (row == null || row.xaero) {
            backToManager();
            return;
        }
        if (!BuiltinWaypoints.remove(row.builtin.id)) {
            mode = Mode.MANAGER;
            contentT = 0f;
            error = builtinErrorKey(BuiltinWaypoints.lastErrorKey());
            host.waypointNotify(Component.translatable(error));
            return;
        }
        mode = Mode.MANAGER;
        closing = false;
        contentT = 0f;
        error = "";
        selectedId = null;
        selected = -1;
        rowsDirty = true;
        scrollToSelection = true;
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
        String rawName = nameInput != null ? nameInput.getValue() : fields[0];
        String name = BuiltinWaypoints.sanitizeName(rawName);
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
        releaseTextFocus();
        rowsDirty = true;
        // A newly added waypoint is appended at the end and selected; bring it into view instead
        // of leaving the selection off-screen after the user scrolled earlier.
        scrollToSelection = true;
        mode = Mode.MANAGER;
        closing = false;
        contentT = 0f;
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
        forceClose();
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
            forceClose();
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
        scrollToSelection = true;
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

    public void render(GuiGraphicsExtractor g, Font font, int width, int height, int mouseX, int mouseY, float partialTick) {
        if (!isOpen()) return;
        long nowNs = System.nanoTime();
        float dt = lastNs == 0L ? 0.016f : Math.min(0.1f, Math.max(0.001f, (nowNs - lastNs) / 1_000_000_000f));
        lastNs = nowNs;
        lastDt = dt;
        viewW = width;
        viewH = height;
        if (closing) {
            appearT = Math.max(0f, appearT - dt / 0.18f);
            if (appearT <= 0f) {
                forceClose();
                lastNs = 0L;
                return;
            }
        } else {
            appearT = Math.min(1f, appearT + dt / 0.25f);
        }
        contentT = Math.min(1f, contentT + dt / 0.22f);
        float fade = easeOutCubic(appearT);
        int dy = (int) Math.round((1f - fade) * 8f);
        if (mode != Mode.EDIT) ensureRows();
        layout(font, dy);
        g.fill(0, 0, width, height, VoxymapUi.withAlpha(VoxymapUi.SCRIM, fade));
        if (mode == Mode.CONFIRM_DELETE) {
            drawConfirm(g, font, mouseX, mouseY, fade);
        } else {
            VoxymapUi.drawModalPanel(g, pX, pY, pW, pH, fade);
            if (mode == Mode.EDIT) drawEditor(g, font, mouseX, mouseY, fade, partialTick);
            else drawManager(g, font, mouseX, mouseY, fade);
        }
        for (Btn b : buttons) drawButton(g, font, b, mouseX, mouseY, fade);
    }

    private void layout(Font font, int dy) {
        buttons.clear();
        editRects = false;
        errorY = -1;
        if (mode == Mode.CONFIRM_DELETE) {
            pW = Math.min(Math.max(280, viewW - 24), 370);
            if (pW > viewW - 8) pW = Math.max(170, viewW - 8);
            pH = Math.min(Math.max(136, viewH - 40), 156);
            if (pH > viewH - 8) pH = Math.max(120, viewH - 8);
            pX = (viewW - pW) / 2;
            pY = (viewH - pH) / 2 + dy;
            Btn del = new Btn(ACT_DELETE, tr("voxymap.waypoints.delete"),
                    Math.min(pW - 24, Math.max(56, font.width(tr("voxymap.waypoints.delete")) + 16)));
            Btn cancel = new Btn(ACT_CANCEL, tr("voxymap.waypoints.cancel"),
                    Math.min(pW - 24, Math.max(56, font.width(tr("voxymap.waypoints.cancel")) + 16)));
            int total = del.w + cancel.w + BTN_GAP + 4;
            if (total > pW - 16) {
                del.w = (pW - 16 - BTN_GAP - 4) / 2;
                cancel.w = del.w;
                total = del.w + cancel.w + BTN_GAP + 4;
            }
            int bx = pX + (pW - total) / 2;
            int by = pY + pH - BTN_H - 12;
            del.x = bx; del.y = by; del.h = BTN_H;
            cancel.x = bx + del.w + BTN_GAP + 4; cancel.y = by; cancel.h = BTN_H;
            buttons.add(del);
            buttons.add(cancel);
            return;
        }
        pW = Math.min(Math.max(300, viewW - 24), 460);
        if (pW > viewW - 8) pW = Math.max(180, viewW - 8);
        pH = Math.min(Math.max(190, viewH - 20), mode == Mode.EDIT ? 250 : 336);
        if (pH > viewH - 8) pH = Math.max(150, viewH - 8);
        pX = (viewW - pW) / 2;
        pY = (viewH - pH) / 2 + dy;
        bodyX = pX + PAD;
        bodyW = pW - 2 * PAD;
        int headerBottom = pY + HEADER_H;
        if (mode == Mode.EDIT) {
            bodyY = headerBottom + 6;
            bodyH = 0;
            Btn save = fitted(font, ACT_SAVE, tr("voxymap.waypoints.save"), 96);
            Btn cancel = fitted(font, ACT_CANCEL, tr("voxymap.waypoints.cancel"), 96);
            int by = pY + pH - BTN_H - 8;
            int sx = pX + pW - PAD - save.w - BTN_GAP - cancel.w;
            cancel.x = sx; cancel.y = by; cancel.h = BTN_H;
            save.x = sx + cancel.w + BTN_GAP; save.y = by; save.h = BTN_H;
            buttons.add(cancel);
            buttons.add(save);
            return;
        }
        // Manager: no fixed action toolbar. Selected-row actions are drawn inline right after the
        // selected item (before its source badge) and only while that row is selected. On very
        // narrow/localised labels they wrap to a second line inside the same selected row.
        int footerTop = pY + pH - 8 - BTN_H;
        int errH = error.isEmpty() ? 0 : 13;
        int bottom = footerTop - (errH > 0 ? errH + 2 : 3);
        bodyY = headerBottom + 4;
        bodyH = Math.max(ROW_H, bottom - bodyY);
        errorY = errH > 0 ? footerTop - errH : -1;
        Btn add = fitted(font, ACT_ADD, tr("voxymap.waypoints.add"), 112);
        add.x = bodyX; add.y = footerTop; add.h = BTN_H;
        buttons.add(add);
        Btn toggle = fitted(font, ACT_TOGGLE_WAYPOINTS, tr("voxymap.waypoints.show"), 132);
        toggle.x = bodyX + add.w + BTN_GAP;
        toggle.y = footerTop;
        toggle.h = BTN_H;
        buttons.add(toggle);
        List<Btn> right = new ArrayList<>();
        if (XaeroWaypoints.dialogAvailable()) {
            right.add(fitted(font, ACT_XAERO_ADD, tr("voxymap.waypoints.xaeroAdd"), 132));
        }
        right.add(fitted(font, ACT_CLOSE, tr("voxymap.feedback.close"), 76));
        int totalRight = 0;
        for (Btn b : right) totalRight += b.w + BTN_GAP;
        totalRight -= BTN_GAP;
        int leftEdge = toggle.x + toggle.w;
        if (leftEdge + BTN_GAP + totalRight > bodyX + bodyW) {
            int overflow = leftEdge + BTN_GAP + totalRight - (bodyX + bodyW);
            for (Btn b : right) {
                if (b.action == ACT_XAERO_ADD) {
                    fitButton(font, b, Math.max(40, b.w - overflow));
                    break;
                }
            }
            totalRight = 0;
            for (Btn b : right) totalRight += b.w + BTN_GAP;
            totalRight -= BTN_GAP;
        }
        if (leftEdge + BTN_GAP + totalRight > bodyX + bodyW) {
            int overflow = leftEdge + BTN_GAP + totalRight - (bodyX + bodyW);
            fitButton(font, toggle, Math.max(52, toggle.w - overflow));
        }
        int rx = pX + pW - PAD - totalRight;
        for (Btn b : right) {
            b.x = rx; b.y = footerTop; b.h = BTN_H;
            buttons.add(b);
            rx += b.w + BTN_GAP;
        }
        Row selRow = selected >= 0 && selected < rows.size() ? rows.get(selected) : null;
        List<Btn> actions = new ArrayList<>();
        if (selRow != null) {
            actions.add(fitted(font, ACT_EDIT, tr("voxymap.waypoints.edit"), 78));
            actions.add(fitted(font, ACT_COPY, tr("voxymap.waypoints.copy"), 62));
            if (VoxyMapConfig.TELEPORT_ENABLED.get()) {
                actions.add(fitted(font, ACT_TELEPORT, tr("voxymap.waypoints.teleport"), 86));
            }
            // Xaero waypoints are edit/manage only from Voxy Map: deletion is built-in only.
            if (!selRow.xaero) {
                actions.add(fitted(font, ACT_DELETE, tr("voxymap.waypoints.delete"), 76));
            }
        }
        int actionsTotal = 0;
        for (int i = 0; i < actions.size(); i++) actionsTotal += actions.get(i).w + (i > 0 ? BTN_GAP : 0);
        String selBadge = selRow == null ? "" : (selRow.xaero ? tr("voxymap.waypoints.badge.xaero") : tr("voxymap.waypoints.badge.builtin")).getString();
        int selBadgeW = selRow == null ? 0 : font.width(selBadge) + 8;
        int selBadgeX = bodyX + bodyW - 5 - selBadgeW;
        boolean inline = selRow != null && actionsTotal <= Math.max(0, selBadgeX - 6 - (bodyX + 24) - 64);
        int extraH = selRow != null && !inline ? BTN_H + 4 : 0;
        rowCap = Math.max(1, (bodyH - extraH) / ROW_H);
        rowCap = Math.min(rowCap, Math.max(1, rows.size()));
        maxScroll = Math.max(0, rows.size() - rowCap);
        scroll = clamp(scroll, 0, maxScroll);
        if (scrollToSelection && selected >= 0) {
            if (selected < scroll) scroll = selected;
            if (selected >= scroll + rowCap) scroll = selected - rowCap + 1;
            scroll = clamp(scroll, 0, maxScroll);
        }
        scrollToSelection = false;
        rowY = new int[rows.size()];
        rowH = new int[rows.size()];
        for (int i = 0; i < rowY.length; i++) rowY[i] = -1;
        int ry = bodyY;
        for (int i = scroll; i < rows.size(); i++) {
            int rh = i == selected && !inline ? ROW_H + BTN_H + 4 : ROW_H;
            if (ry + ROW_H > bodyY + bodyH) break;
            rowY[i] = ry;
            rowH[i] = rh;
            ry += rh;
        }
        selectedTextRight = selBadgeX - 6;
        if (selRow != null && selected >= 0 && selected < rowY.length && rowY[selected] >= 0) {
            int sry = rowY[selected];
            int ax;
            int ay;
            if (inline) {
                ax = selBadgeX - 6 - actionsTotal;
                ay = sry + (ROW_H - BTN_H) / 2;
                selectedTextRight = Math.max(bodyX + 24, ax - 6);
            } else {
                ax = bodyX + 24;
                ay = sry + ROW_H + 1;
            }
            for (Btn b : actions) {
                b.x = ax; b.y = ay; b.h = BTN_H;
                buttons.add(b);
                ax += b.w + BTN_GAP;
            }
        }
    }

    /** Button whose label is ellipsized to a maximum width so long translations never overflow. */
    private static Btn fitted(Font font, int action, Component fullLabel, int maxW) {
        Btn b = new Btn(action, fullLabel, 0);
        fitButton(font, b, maxW);
        return b;
    }

    private static void fitButton(Font font, Btn b, int maxW) {
        b.w = Math.max(38, Math.min(maxW, font.width(b.fullText) + 16));
        b.label = Component.literal(ellipsize(font, b.fullText, Math.max(6, b.w - 14)));
    }

    private int placeWrapped(List<Btn> list, int startY, int x0, int maxW, boolean center) {
        int y = startY;
        int i = 0;
        while (i < list.size()) {
            int total = 0;
            int j = i;
            while (j < list.size()) {
                int add = list.get(j).w + (j > i ? BTN_GAP : 0);
                if (j > i && total + add > maxW) break;
                total += add;
                j++;
            }
            int x = center ? x0 + Math.max(0, (maxW - total) / 2) : x0;
            for (int k = i; k < j; k++) {
                Btn b = list.get(k);
                b.x = x; b.y = y; b.h = BTN_H;
                buttons.add(b);
                x += b.w + BTN_GAP;
            }
            y += BTN_H + 4;
            i = j;
        }
        return y;
    }

    private float hover(String key, boolean hovered) {
        float cur = hoverMap.getOrDefault(key, 0f);
        float target = hovered ? 1f : 0f;
        cur = VoxymapUi.approach(cur, target, lastDt, 14f);
        hoverMap.put(key, cur);
        return cur;
    }

    private static float easeOutCubic(float t) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        float inv = 1f - t;
        return 1f - inv * inv * inv;
    }

    private void drawTitle(GuiGraphicsExtractor g, Font font, Component title, float fade) {
        int tx = pX + (pW - font.width(title)) / 2;
        g.text(font, title, tx, pY + 9, VoxymapUi.withAlpha(VoxymapUi.ACCENT_TEXT, fade));
    }

    private void drawManager(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY, float fade) {
        drawTitle(g, font, tr("voxymap.waypoints.title"), fade);
        if (rows.isEmpty()) {
            String line = ellipsize(font, tr("voxymap.waypoints.empty").getString(), bodyW - 12);
            g.text(font, Component.literal(line), bodyX + (bodyW - font.width(line)) / 2,
                    bodyY + Math.max(12, bodyH / 2 - 12), VoxymapUi.withAlpha(VoxymapUi.DIM, fade));
            if (XaeroWaypoints.installed() && !XaeroWaypoints.available()) {
                String hint = ellipsize(font, tr("voxymap.waypoints.xaeroUnavailable").getString(), bodyW - 12);
                g.text(font, Component.literal(hint), bodyX + (bodyW - font.width(hint)) / 2,
                        bodyY + Math.max(26, bodyH / 2 + 4), VoxymapUi.withAlpha(VoxymapUi.XAERO, fade));
            }
        } else {
            for (int i = scroll; i < rows.size() && i < rowY.length; i++) {
                if (rowY[i] < 0) break;
                Row row = rows.get(i);
                int ry = rowY[i];
                int rh = rowH[i];
                boolean sel = i == selected;
                boolean hov = mouseX >= bodyX && mouseX <= bodyX + bodyW && mouseY >= ry && mouseY < ry + rh;
                float rowT = fade * clampF((contentT - (i - scroll) * 0.025f) / 0.16f);
                if (rowT <= 0.01f) continue;
                float rhv = hover("row:" + row.id, hov);
                int rowFill = sel ? VoxymapUi.ROW_SELECTED
                        : VoxymapUi.lerpColor(VoxymapUi.ROW_REST, VoxymapUi.ROW_HOVER, rhv);
                g.fill(bodyX, ry, bodyX + bodyW, ry + rh, VoxymapUi.withAlpha(rowFill, rowT));
                if (sel) {
                    g.fill(bodyX, ry, bodyX + 2, ry + rh, VoxymapUi.withAlpha(VoxymapUi.ACCENT, rowT));
                }
                if (i > scroll) g.fill(bodyX, ry, bodyX + bodyW, ry + 1, VoxymapUi.withAlpha(VoxymapUi.DIVIDER, rowT));
                float itemAlpha = rowT;
                int dotX = bodyX + 9, dotY = ry + (ROW_H - 9) / 2;
                // Both sources use the same dark halo + colour core. Xaero entries additionally
                // get the 1 px amber outline around the whole dot (matching the map's Xaero ring);
                // built-in entries stay unoutlined. The selection stripe above is always blue.
                if (row.xaero) {
                    g.fill(dotX - 1, dotY - 1, dotX + 10, dotY + 10, VoxymapUi.withAlpha(VoxymapUi.XAERO, rowT));
                }
                g.fill(dotX, dotY, dotX + 9, dotY + 9, VoxymapUi.withAlpha(0xB0000000, rowT));
                int dotRgb = row.visible ? row.rgb : VoxymapUi.lerpColor(row.rgb, 0x0B1018, 0.45f) & 0xFFFFFF;
                g.fill(dotX + 1, dotY + 1, dotX + 8, dotY + 8, VoxymapUi.withAlpha(0xFF000000 | dotRgb, rowT));
                String badgeLabel = (row.xaero ? tr("voxymap.waypoints.badge.xaero") : tr("voxymap.waypoints.badge.builtin")).getString();
                int badgeColor = row.xaero ? VoxymapUi.XAERO : VoxymapUi.ACCENT_TEXT;
                int badgeBg = row.xaero ? VoxymapUi.BADGE_XAERO_BG : VoxymapUi.BADGE_BUILTIN_BG;
                int badgeW = font.width(badgeLabel) + 8;
                int badgeX = bodyX + bodyW - 5 - badgeW;
                g.fill(badgeX, ry + 5, badgeX + badgeW, ry + 16, VoxymapUi.withAlpha(badgeBg, rowT));
                g.text(font, Component.literal(badgeLabel), badgeX + 4, ry + 7, VoxymapUi.withAlpha(badgeColor, rowT));
                int textX = bodyX + 24;
                int textRight = sel ? selectedTextRight : badgeX - 6;
                int maxNameW = Math.max(20, textRight - textX);
                String name = row.name;
                if (!row.visible) name = name + " \u00b7 " + tr("voxymap.waypoints.hidden").getString();
                g.text(font, Component.literal(ellipsize(font, name, maxNameW)), textX, ry + 5,
                        VoxymapUi.withAlpha(sel ? 0xFFFFFFFF : VoxymapUi.TEXT, itemAlpha));
                String coords = row.x + " " + row.y + " " + row.z;
                if (!row.set.isEmpty()) coords += " \u00b7 " + row.set;
                g.text(font, Component.literal(ellipsize(font, coords, Math.max(20, textRight - textX))), textX, ry + 17,
                        VoxymapUi.withAlpha(VoxymapUi.DIM, itemAlpha));
            }
            if (rows.size() > rowCap && maxScroll > 0) {
                int trackX = pX + pW - PAD;
                int thumbH = Math.max(18, bodyH * rowCap / rows.size());
                int thumbY = bodyY + (bodyH - thumbH) * scroll / maxScroll;
                VoxymapUi.drawScrollbar(g, trackX, bodyY, bodyH, thumbH, thumbY, fade);
            }
        }
        if (!error.isEmpty() && errorY >= 0) {
            g.text(font, Component.literal(ellipsize(font, tr(error).getString(), bodyW)), bodyX, errorY,
                    VoxymapUi.withAlpha(VoxymapUi.WARNING, fade));
        }
    }

    private void drawEditor(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY, float fade, float partialTick) {
        String titleKey = editXaero ? "voxymap.waypoints.editXaeroTitle"
                : (editNew ? "voxymap.waypoints.newTitle" : "voxymap.waypoints.editTitle");
        Component title = tr(titleKey);
        drawTitle(g, font, title, fade);
        float contentAlpha = fade * clampF(contentT / 0.16f);
        int y = bodyY + 2;
        g.text(font, tr("voxymap.waypoints.name"), bodyX, y, VoxymapUi.withAlpha(VoxymapUi.DIM, contentAlpha));
        y += 11;
        int nameBoxH = 22;
        fieldRect[0][0] = bodyX; fieldRect[0][1] = y; fieldRect[0][2] = bodyX + bodyW; fieldRect[0][3] = y + nameBoxH;
        VoxymapUi.drawFieldBox(g, bodyX, y, bodyW, nameBoxH, contentAlpha, focus == 0);
        WaypointTextField ni = ensureNameInput();
        ni.setBounds(bodyX + 4, y + 3, Math.max(20, bodyW - 8), 16);
        if (focus == 0) {
            // Like the feedback dialog: window focus loss can clear the screen focus; reclaim it
            // while the name field owns the editor focus so IME composition stays attached.
            if (!ni.isFocused()) ni.setFocused(true);
            host.waypointNameFocusChanged(ni.widget(), true);
        }
        ni.render(g, mouseX, mouseY, partialTick);
        y += nameBoxH + 8;

        int gap = 6;
        int cw = Math.max(30, (bodyW - gap * 2) / 3);
        String[] axis = {"X", "Y", "Z"};
        for (int i = 0; i < 3; i++) {
            int bx = bodyX + i * (cw + gap);
            g.text(font, Component.literal(axis[i]), bx, y, VoxymapUi.withAlpha(VoxymapUi.DIM, contentAlpha));
            int by = y + 10;
            fieldRect[i + 1][0] = bx; fieldRect[i + 1][1] = by;
            fieldRect[i + 1][2] = bx + cw; fieldRect[i + 1][3] = by + 20;
            VoxymapUi.drawFieldBox(g, bx, by, cw, 20, contentAlpha, focus == i + 1);
            String shown = fields[i + 1] == null ? "" : fields[i + 1];
            if (focus == i + 1) shown += "_";
            while (font.width(shown) > Math.max(4, cw - 10) && shown.length() > 1) shown = shown.substring(1);
            g.text(font, Component.literal(shown), bx + 5, by + (20 - font.lineHeight) / 2 + 1,
                    VoxymapUi.withAlpha(VoxymapUi.TEXT, contentAlpha));
        }
        y += 38;
        g.text(font, tr("voxymap.waypoints.color"), bodyX, y, VoxymapUi.withAlpha(VoxymapUi.DIM, contentAlpha));
        y += 11;
        int swatchStep = Math.min(18, Math.max(1, (bodyW - 4) / BuiltinWaypoints.PALETTE.length));
        int swatchSize = Math.max(6, Math.min(15, swatchStep - 2));
        for (int i = 0; i < BuiltinWaypoints.PALETTE.length; i++) {
            int bx = bodyX + i * swatchStep;
            colorRect[i][0] = bx; colorRect[i][1] = y;
            colorRect[i][2] = bx + swatchSize; colorRect[i][3] = y + swatchSize;
            boolean selColor = BuiltinWaypoints.PALETTE[i] == editColor;
            float sh = hover("sw:" + i, mouseX >= bx && mouseX <= bx + swatchSize && mouseY >= y && mouseY <= y + swatchSize);
            g.fill(bx, y, bx + swatchSize, y + swatchSize,
                    VoxymapUi.withAlpha(selColor ? 0xFFFFFFFF : VoxymapUi.lerpColor(VoxymapUi.BORDER_REST, 0xFFFFFFFF, sh * 0.5f), contentAlpha));
            g.fill(bx + 1, y + 1, bx + swatchSize - 1, y + swatchSize - 1,
                    VoxymapUi.withAlpha(0xFF000000 | BuiltinWaypoints.PALETTE[i], contentAlpha));
            if (selColor) g.fill(bx + swatchSize, y, bx + swatchSize + 1, y + swatchSize,
                    VoxymapUi.withAlpha(VoxymapUi.ACCENT, contentAlpha));
        }
        y += 24;
        visibleRect[0] = bodyX; visibleRect[1] = y; visibleRect[2] = bodyX + 16 + font.width(tr("voxymap.waypoints.visible")); visibleRect[3] = y + 12;
        VoxymapUi.drawCheckbox(g, font, bodyX, y, editVisible, tr("voxymap.waypoints.visible"), contentAlpha);
        if (editXaero) {
            g.text(font, Component.literal(ellipsize(font, tr("voxymap.waypoints.xaeroNote").getString(), bodyW)),
                    bodyX, y + 18, VoxymapUi.withAlpha(VoxymapUi.DIM, contentAlpha));
        }
        editRects = true;
        if (!error.isEmpty()) {
            g.text(font, Component.literal(ellipsize(font, tr(error).getString(), bodyW)),
                    bodyX, pY + pH - BTN_H - 8 - 14, VoxymapUi.withAlpha(VoxymapUi.WARNING, fade));
        }
    }

    private void drawConfirm(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY, float fade) {
        VoxymapUi.drawDialogPanel(g, pX, pY, pW, pH, fade);
        Component title = tr("voxymap.waypoints.deleteTitle");
        g.centeredText(font, title, pX + pW / 2, pY + 10, VoxymapUi.withAlpha(VoxymapUi.DANGER, fade));
        Row row = selectedRow();
        String name = row == null ? "" : row.name;
        String msg = Component.translatable("voxymap.waypoints.deleteConfirm", name).getString();
        List<String> lines = wrap(font, msg, pW - 28, 3);
        int ty = pY + 10 + font.lineHeight + 8;
        for (String line : lines) {
            g.centeredText(font, Component.literal(line), pX + pW / 2, ty, VoxymapUi.withAlpha(VoxymapUi.TEXT, fade));
            ty += font.lineHeight + 1;
        }
    }

    private void drawButton(GuiGraphicsExtractor g, Font font, Btn b, int mouseX, int mouseY, float fade) {
        boolean hov = b.enabled && mouseX >= b.x && mouseX <= b.x + b.w && mouseY >= b.y && mouseY <= b.y + b.h;
        float bh = hover("btn:" + b.action, hov);
        if (mode == Mode.CONFIRM_DELETE) {
            int accent = b.action == ACT_DELETE ? VoxymapUi.DANGER : VoxymapUi.ACCENT;
            VoxymapUi.drawDialogButton(g, font, b.x, b.y, b.w, b.h, b.label, accent, bh, fade);
        } else if (b.action == ACT_TOGGLE_WAYPOINTS) {
            drawWaypointToggle(g, font, b, bh, fade);
        } else if (b.action == ACT_ADD || b.action == ACT_CLOSE || b.action == ACT_XAERO_ADD) {
            VoxymapUi.drawBottomButton(g, font, b.x, b.y, b.w, b.label, bh, fade, b.enabled);
        } else {
            int accent = b.action == ACT_SAVE ? VoxymapUi.ACCENT : VoxymapUi.BORDER_REST;
            if (b.action == ACT_DELETE && mode == Mode.MANAGER) accent = VoxymapUi.DANGER;
            VoxymapUi.drawSmallButton(g, font, b.x, b.y, b.w, b.h, b.label, accent, bh, fade, b.enabled);
        }
    }

    /** Fixed-label B-class toggle: blue when shown, neutral grey when off — same normal surface brightness. */
    private void drawWaypointToggle(GuiGraphicsExtractor g, Font font, Btn b, float hover, float fade) {
        boolean on = MapData.INSTANCE.showWaypoints();
        int fill = on ? VoxymapUi.lerpColor(VoxymapUi.SURFACE_SELECTED, VoxymapUi.SURFACE_PRESSED, hover * 0.8f)
                : VoxymapUi.lerpColor(VoxymapUi.SURFACE_REST, VoxymapUi.SURFACE_HOVER, hover);
        int edge = on ? VoxymapUi.lerpColor(VoxymapUi.ACCENT, VoxymapUi.ACCENT_BRIGHT, hover)
                : VoxymapUi.lerpColor(VoxymapUi.TOGGLE_OFF_BORDER, VoxymapUi.ACCENT, hover);
        int col = on ? VoxymapUi.lerpColor(VoxymapUi.ACCENT_TEXT, VoxymapUi.TEXT_STRONG, hover * 0.6f)
                : VoxymapUi.lerpColor(VoxymapUi.SECONDARY, VoxymapUi.TEXT_STRONG, hover);
        g.fill(b.x, b.y, b.x + b.w, b.y + b.h, VoxymapUi.withAlpha(fill, fade));
        g.fill(b.x, b.y, b.x + b.w, b.y + 1, VoxymapUi.withAlpha(edge, fade));
        g.text(font, b.label, b.x + 6, b.y + (b.h - font.lineHeight) / 2 + 1, VoxymapUi.withAlpha(col, fade));
    }

    // ---- small pure helpers -------------------------------------------------------------------

    private static Component tr(String key) {
        return Component.translatable(key);
    }

    private static boolean inRect(int[] r, double mx, double my) {
        return r != null && r.length >= 4 && r[2] > r[0] && mx >= r[0] && mx <= r[2] && my >= r[1] && my <= r[3];
    }

    private static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static float clampF(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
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
