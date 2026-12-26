package me.bluefunny.atelier.client.ui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

/** Keep credentials out of narration and the clipboard, including after a select-all gesture. */
final class SecretEditBox extends Panel.Field {
    SecretEditBox(Font font, int x, int y, int width, int height, Component message) {
        super(font, x, y, width, height, message);
        setFormatter((text, index) -> FormattedCharSequence.forward("•".repeat(text.length()), Style.EMPTY));
    }

    @Override
    protected MutableComponent createNarrationMessage() {
        return getMessage().copy();
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (isFocused() && isActive() && (Screen.isCopy(keyCode) || Screen.isCut(keyCode))) {
            return true;
        }

        return super.keyPressed(keyCode, scanCode, modifiers);
    }
}
