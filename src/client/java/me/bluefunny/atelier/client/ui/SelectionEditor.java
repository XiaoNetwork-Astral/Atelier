package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.function.BiConsumer;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.SelectionPanelData;
import me.bluefunny.atelier.protocol.Values;

final class SelectionEditor extends Window {
    private final String owner;
    private final Anchors.Anchor anchor;
    private final JsonObject row;
    private final BiConsumer<String, String> submit;
    private Panel.Field field;
    private RegionCoordinates coordinates;
    private int x, y, w;
    private static final int HEIGHT = 116;

    SelectionEditor(SelectionScreen parent, String owner, JsonObject row, BiConsumer<String, String> submit) {
        super(Component.translatable("atelier.details"), parent);
        this.owner = owner;
        this.row = row;
        this.anchor = SelectionPanelData.unpack(row);
        this.submit = submit;
    }
    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }
    @Override
    protected void init() {
        w = Math.min(width - 16, 340);
        place(w, HEIGHT);
        coordinates = new RegionCoordinates(font, List.of(anchor));
        addRenderableWidget(Panel.icon(x + w - 27, y + 5, "screen.atelier.close", Panel.Icon.CLOSE, this::onClose));
        boolean edit = !Values.flag(row, "locked", true);
        String value = field == null ? anchor.name() : field.getValue();
        field = addRenderableWidget(
                new Panel.Field(font, x + 10, y + 56, w - 87, 20, Component.translatable("atelier.rename")));
        field.setMaxLength(36);
        field.setHint(Component.literal(anchor.title()));
        field.setValue(value);
        field.active = edit;
        if (edit)
            setInitialFocus(field);
        addRenderableWidget(Panel.button(x + w - 71, y + 56, 61, Component.translatable("atelier.rename"),
                () -> commit("rename", field.getValue()))).active = edit;
        var slider = addRenderableWidget(new PermissionSlider(x + 10, y + 83, w - 20,
                Anchors.Permission.valueOf(Values.required(row, "permission")),
                selected -> commit("permission", selected.name())));
        boolean canChange = edit && Values.integer(row, "parent", 0, 0, Integer.MAX_VALUE) == 0;
        slider.active = canChange && value.equals(anchor.name());
        field.setResponder(name -> slider.active = canChange && name.equals(anchor.name()));
    }

    private void commit(String op, String value) {
        dismiss(false);
        submit.accept(op, value);
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        Panel.frame(g, x, y, w, HEIGHT, opacity);
        g.renderOutline(x - 3, y - 3, w + 6, HEIGHT + 6, tint(Anchors.AI_COLOR));
        g.drawString(font, Panel.fit(font, owner + "  ·  " + anchor.title(), w - 48), x + 11, y + 11,
                tint(Anchors.AI_COLOR), false);
        coordinates.draw(g, font, anchor, x + 11, y + 34, w - 22, opacity);
        widgets(g, mx, my, delta);
    }
}
