package me.bluefunny.atelier.client.ui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Keep the underlying editor alive until the player has made a choice. */
final class SettingsPrompt extends Screen {
    private final ConnectionScreen editor;
    private final long opened = System.nanoTime();
    private final Motion.Origin origin;
    private final Runnable save;
    private final Runnable discard;
    private int x, y, w, h;

    SettingsPrompt(ConnectionScreen editor, Runnable save, Runnable discard) {
        super(Component.translatable("atelier.settings.unsaved"));
        this.editor = editor;
        origin = editor.trigger();
        this.save = save;
        this.discard = discard;
    }

    @Override
    protected void init() {
        w = Math.min(Math.clamp(font.width(title) + 28, 192, 260), width - 16);
        h = 28 + 2 * Panel.STEP + Panel.CONTROL + 10;
        x = (width - w) / 2;
        y = (height - h) / 2;
        action("atelier.settings.save", y + 28, save).primary();
        action("atelier.settings.discard", y + 28 + Panel.STEP, discard).danger(true);
        action("atelier.settings.continue", y + 28 + 2 * Panel.STEP, () -> {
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
        editor.closeDialog(x, y, w, h, origin, opened);
        minecraft.setScreen(editor);
    }

    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float delta) {
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
        editor.render(g, -1, -1, delta);
        origin.dialog(g, width, height, x, y, w, h, opened, () -> {
            g.drawString(font, Panel.fit(font, title.getString(), w - 20), x + Panel.INSET, y + 10, Panel.INK, false);
            super.render(g, mouseX, mouseY, delta);
        });
    }
}
