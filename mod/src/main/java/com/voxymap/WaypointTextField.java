package com.voxymap;

import com.voxymap.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

/**
 * Thin platform adapter around the vanilla EditBox used for the waypoint name.
 *
 * <p>NeoForge 1.21.1 flavour: EditBox uses the old (keyCode, scanCode, modifiers) and
 * charTyped(char, int) callbacks plus renderWidget(GuiGraphics...). The shared 26.2/26.1.2 copy
 * wraps KeyEvent/CharacterEvent/MouseButtonEvent and extractWidgetRenderState instead.</p>
 */
public final class WaypointTextField {
    private final EditBox box;

    public WaypointTextField(Font font, int x, int y, int width, int height) {
        box = new EditBox(font, x, y, width, height, Component.translatable("voxymap.waypoints.name"));
        box.setBordered(false);
        box.setTextColor(0xFFE8EAED);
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
        return box.charTyped((char) codepoint, 0);
    }

    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        return box.keyPressed(keyCode, scanCode, modifiers);
    }

    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        return box.mouseClicked(mouseX, mouseY, button);
    }

    public void render(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        box.renderWidget(g.vanilla(), mouseX, mouseY, partialTick);
    }

    public EditBox widget() {
        return box;
    }
}
