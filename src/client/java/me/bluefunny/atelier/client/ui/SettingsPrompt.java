package me.bluefunny.atelier.client.ui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Keep the underlying editor alive until the player has made a choice. */
final class SettingsPrompt extends Screen {
    private final ConnectionScreen editor;
    private final Runnable save;
    private final Runnable discard;
    private int x, y, w, h;

    SettingsPrompt(ConnectionScreen editor, Runnable save, Runnable discard) {
        super(Component.translatable("atelier.settings.unsaved"));
        this.editor = editor;
        this.save = save;
        this.discard = discard;
    }

    @Override
    protected void init() {
        w = Math.min(290, width - 16);
        h = 108;
        x = (width - w) / 2;
        y = (height - h) / 2;
        action("atelier.settings.save", y + 28, save).selected(true);
        action("atelier.settings.discard", y + 53, discard).danger(true);
        action("atelier.settings.continue", y + 78, () -> {
        });
    }

    private Panel.Action action(String key, int top, Runnable run) {
        return addRenderableWidget(Panel.button(x + 10, top, w - 20, Component.translatable(key), () -> {
            onClose();
            run.run();
        }));
    }

    @Override
    public void onClose() {
        minecraft.setScreen(editor);
    }

    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float delta) {
        editor.render(g, -1, -1, delta);
        g.nextStratum();
        g.fill(0, 0, width, height, 0x9906101a);
        Panel.frame(g, x, y, w, h, 1f);
        g.drawString(font, title, x + 11, y + 10, Panel.INK, false);
    }
}
