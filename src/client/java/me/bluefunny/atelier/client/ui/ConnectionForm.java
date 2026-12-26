package me.bluefunny.atelier.client.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

/** Connection editors contribute widgets to the settings screen and never own a window. */
abstract class ConnectionForm {
    final ConnectionScreen host;
    final Minecraft minecraft = Minecraft.getInstance();
    final Font font = minecraft.font;
    Component title;
    int width;
    int height;

    ConnectionForm(Component title, ConnectionScreen host) {
        this.title = title;
        this.host = host;
    }

    final boolean present() {
        return host.form == this && host.present();
    }

    final void rebuildWidgets() {
        if (host.form == this) {
            host.refreshForm();
        }
    }

    final <T extends AbstractWidget> T addRenderableWidget(T widget) {
        return host.control(widget);
    }

    final void setInitialFocus(AbstractWidget widget) {
        host.focusField(widget);
    }

    final void onClose() {
        if (host.form == this) {
            host.onClose();
        }
    }

    abstract void positioned(int x, int y);

    abstract void init();

    abstract boolean scroll(double x, double y, double horizontal, double vertical);

    abstract void paint(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta);

    void dispose() {
    }
}
