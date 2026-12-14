package com.voxymap;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.network.chat.Component;

/**
 * Thin platform adapter around the vanilla EditBox used for the waypoint name.
 *
 * <p>26.2/26.1.2 EditBox handles the IME preedit overlay, text-input focus and composition
 * callbacks itself (Minecraft.onTextInputFocusChange), which our old hand-rolled charTyped field
 * could never do. This adapter normalises the event types for WaypointUi; the NeoForge copy
 * forwards the 1.21.1 (char, int) / renderWidget APIs instead.</p>
 */
public final class WaypointTextField {
    private final EditBox box;

    public WaypointTextField(Font font, int x, int y, int width, int height) {
        box = new EditBox(font, x, y, width, height, Component.translatable("voxymap.waypoints.name"));
        box.setBordered(false);
        box.setTextColor(0xFFE8EAED);
        box.setTextShadow(true);
        box.setMaxLength(BuiltinWaypoints.MAX_NAME_LENGTH);
        box.setHint(Component.translatable("voxymap.waypoints.name"));
    }

    public void setBounds(int x, int y, int width, int height) {
        box.setX(x);
        box.setY(y);
        box.setWidth(width);
        box.setHeight(height);
    }

    public void setValue(String value) {
        box.setValue(value == null ? "" : value);
    }

    public String getValue() {
        return box.getValue();
    }

    public void setFocused(boolean focused) {
        box.setFocused(focused);
    }

    public boolean isFocused() {
        return box.isFocused();
    }

    public boolean charTyped(int codepoint) {
        return box.charTyped(new CharacterEvent(codepoint));
    }

    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        return box.keyPressed(new KeyEvent(keyCode, scanCode, modifiers));
    }

    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        return box.mouseClicked(new MouseButtonEvent(mouseX, mouseY, new MouseButtonInfo(button, 0)), false);
    }

    public void render(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        box.extractWidgetRenderState(g, mouseX, mouseY, partialTick);
    }

    public EditBox widget() {
        return box;
    }
}
