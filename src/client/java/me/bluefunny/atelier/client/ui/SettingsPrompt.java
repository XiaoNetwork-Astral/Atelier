package me.bluefunny.atelier.client.ui;

import java.util.List;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/** Keep the underlying editor alive until the player has made a choice. */
final class SettingsPrompt extends Screen {
    private final Window editor;
    private final long opened = System.nanoTime();
    private final Motion.Origin origin;
    private final Component message;
    private final String saveKey;
    private final Runnable save;
    private final Runnable discard;
    private boolean resolved;
    private int x;
    private int y;
    private int w;
    private int h;
    private List<FormattedCharSequence> risk = List.of();

    SettingsPrompt(ConnectionScreen editor, Runnable enable) {
        this(editor, "atelier.scratch.nbtEdit", Component.translatable("atelier.scratch.nbtRisk"),
                "atelier.scratch.nbtEnable", enable);
    }

    SettingsPrompt(Window editor, String heading, Component message, String saveKey, Runnable save) {
        this(editor, heading, message, saveKey, save, null);
    }

    SettingsPrompt(Window editor, Runnable save, Runnable discard) {
        this(editor, "atelier.settings.unsaved", Component.empty(), "atelier.settings.save", save, discard);
    }

    private SettingsPrompt(Window editor, String heading, Component message, String saveKey,
            Runnable save, Runnable discard) {
        super(Component.translatable(heading));
        this.editor = editor;
        this.origin = editor.trigger();
        this.message = message;
        this.saveKey = saveKey;
        this.save = save;
        this.discard = discard;
    }

    @Override
    public Component getNarrationMessage() {
        return title.copy().append("\n").append(message);
    }

    private int span(String key) {
        return Math.max(58, font.width(Component.translatable(key)) + 14);
    }

    @Override
    protected void init() {
        boolean warning = discard == null;
        String stay = warning ? "gui.cancel" : "atelier.settings.continue";
        int keep = span(stay);
        int commit = span(saveKey);
        int drop = warning ? 0 : span("atelier.settings.discard") + Panel.GAP;
        int row = keep + commit + Panel.GAP + drop;
        w = Math.min(width - 16, Math.max(Math.max(font.width(title) + 42, warning ? 262 : 230), row + 20));
        boolean stacked = row > w - 20;
        risk = warning ? font.split(message, w - 2 * Panel.INSET) : List.of();
        int lines = warning ? risk.size() * 12 + 6 : 0;
        int extra = stacked ? Panel.STEP * (warning ? 1 : 2) : 0;
        h = 32 + lines + extra + Panel.CONTROL + Panel.INSET;
        var bounds = editor.dialogBounds(this, w, h);
        x = bounds.left();
        y = bounds.top();

        int right = x + w - Panel.INSET;
        int bottom = y + h - Panel.INSET - Panel.CONTROL;
        if (stacked) {
            keep = commit = w - 20;
        }

        int stayX = right - keep - (warning || stacked ? 0 : Panel.GAP + commit);
        int stayY = bottom - (stacked && !warning ? Panel.STEP : 0);
        var cancel = action(stay, stayX, stayY, keep, () -> {
        });
        if (warning) {
            cancel.primary();
            setInitialFocus(cancel);
            action(saveKey, right - commit - (stacked ? 0 : keep + Panel.GAP),
                    bottom - extra, commit, save).danger(true);
        } else {
            action("atelier.settings.discard", x + Panel.INSET, bottom - extra,
                    stacked ? w - 20 : drop - Panel.GAP, discard).quiet().danger(true);
            action(saveKey, right - commit, bottom, commit, save).primary();
        }
    }

    private Panel.Action action(String key, int left, int top, int width, Runnable run) {
        return addRenderableWidget(Panel.button(left, top, width, Component.translatable(key), () -> {
            if (resolved) {
                return;
            }

            onClose();
            run.run();
        }));
    }

    @Override
    public void onClose() {
        if (resolved) {
            return;
        }

        resolved = true;
        editor.closeDialog(x, y, w, h, origin, opened);
        minecraft.gui.setScreen(editor);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        editor.extractRenderState(g, -1, -1, delta);
        origin.dialog(g, width, height, x, y, w, h, opened, () -> {
            (discard == null ? Panel.Icon.WARNING : Panel.Icon.EDIT).drawAligned(g, x + 16, y + 16,
                    discard == null ? Panel.WARN : Panel.AQUA);
            g.text(font, Panel.fit(font, title.getString(), w - 40), x + 30, y + 12, Panel.INK, false);
            int lineY = y + 32;

            for (var line : risk) {
                g.text(font, line, x + Panel.INSET, lineY, Panel.INK, false);
                lineY += 12;
            }
            super.extractRenderState(g, mouseX, mouseY, delta);
        });
    }
}
