package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.properties.Property;

import me.bluefunny.atelier.client.PlacementPresets;
import me.bluefunny.atelier.edit.PlacementNbt;
import me.bluefunny.atelier.edit.PlacementRules;
import me.bluefunny.atelier.network.AtelierPackets;

final class PlacementScreen extends Window {
    private final PlacementPresets presets;
    private final List<Block> registry;
    private ManagementSearch search = new ManagementSearch();
    private int x, y, w, h, page, pages, previousPage;
    private boolean adding, advanced, empty;
    private String error = "";
    private Block selected, confirming;
    private JsonObject draft;
    private ManagementSearch previousSearch;
    private final Map<String, List<String>> properties = new LinkedHashMap<>();
    private int textFields;
    private String nbt;
    private MultiLineEditBox editor;
    private Component nbtError;

    PlacementScreen(Screen parent, PlacementPresets presets) {
        super(Component.translatable("atelier.rules.manage"), parent);
        this.presets = presets;
        registry = BuiltInRegistries.BLOCK.stream().filter(b -> !b.defaultBlockState().isAir())
                .sorted(Comparator.comparing(PlacementRules::id)).toList();
    }
    @Override
    protected void positioned(int left, int top) {
        x = left;
        y = top;
    }
    @Override
    protected void init() {
        w = Math.min(width - 16, 450);
        h = Math.min(height - 16, 272);
        place(w, h);
        if (nbt != null) {
            initEditor();
            return;
        }
        boolean detail = selected != null;
        if (detail || adding)
            addRenderableWidget(Panel.icon(x + 5, y + 5, "gui.back", Panel.Icon.BACK, this::onClose));
        else
            addRenderableWidget(Panel.icon(x + w - 32, y + h - 52, "atelier.rules.add", Panel.Icon.ADD, () -> {
                adding = true;
                reset();
            }));
        addRenderableWidget(search.field(this, font, x + w / 2, y + 5, w / 2 - 34, () -> {
            page = 0;
            confirming = null;
            rebuildWidgets();
        }));
        addRenderableWidget(Panel.icon(x + w - 27, y + 5, "screen.atelier.close", Panel.Icon.CLOSE, super::onClose));
        if (detail)
            details();
        else
            list();
        if (pages > 1) {
            addRenderableWidget(Panel.icon(x + w - 58, y + h - 26, "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(Panel.icon(x + w - 32, y + h - 26, "atelier.next", Panel.Icon.NEXT,
                    () -> move(1))).active = page + 1 < pages;
        }
    }
    private void reset() {
        search = new ManagementSearch();
        page = 0;
        confirming = null;
        error = "";
        refreshContent();
        rebuildWidgets();
    }
    private void move(int delta) {
        if (page + delta < 0 || page + delta >= pages)
            return;
        page += delta;
        confirming = null;
        refreshContent();
        rebuildWidgets();
    }
    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        if (nbt != null)
            return editor.mouseScrolled(mx, my, dx, dy);
        move(-(int) Math.signum(dy));
        return true;
    }
    @Override
    public void onClose() {
        if (nbt != null) {
            nbt = null;
            editor = null;
            nbtError = null;
            refreshContent();
            rebuildWidgets();
            return;
        }
        if (closeMenu())
            return;
        if (selected != null) {
            selected = null;
            search = previousSearch;
            page = previousPage;
            confirming = null;
            error = "";
            refreshContent();
            rebuildWidgets();
        } else if (adding) {
            adding = false;
            reset();
        } else
            super.onClose();
    }
    private <T> List<T> slice(List<T> values, int size) {
        size = Math.max(1, size);
        empty = values.isEmpty();
        pages = Math.max(1, (values.size() + size - 1) / size);
        page = Math.clamp(page, 0, pages - 1);
        return values.subList(page * size, Math.min(values.size(), (page + 1) * size));
    }
    private void list() {
        var candidates = registry.stream().filter(b -> presets.get(b).isEmpty() == adding).toList();
        int top = y + 33;
        for (var block : slice(search.filter(candidates, b -> b.getName().getString() + " " + PlacementRules.id(b)),
                (h - (adding ? 60 : 86)) / 31)) {
            addRenderableWidget(new Entry(block, top, w - (adding ? 20 : 89)));
            if (!adding)
                remove(block, x + w - 74, top + 4, 64);
            top += 31;
        }
    }
    private final class Entry extends Button {
        final Block block;
        Entry(Block b, int top, int span) {
            super(PlacementScreen.this.x + 10, top, span, 28, b.getName(), btn -> edit(b), DEFAULT_NARRATION);
            block = b;
        }
        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float delta) {
            int l = getX(), t = getY();
            if (isHoveredOrFocused())
                g.fill(l, t, l + getWidth(), t + 28, tint(0xbb274655));
            identity(g, block, l + 4, t + 6, 1, getWidth() - 24);
            Panel.Icon.NEXT.draw(g, l + getWidth() - 10, t + 14, tint(Panel.MUTED));
        }
    }
    private void identity(GuiGraphics g, Block b, int left, int top, int scale, int width) {
        var item = new ItemStack(b);
        g.pose().pushMatrix();
        g.pose().translate(left, top).scale(scale);
        if (item.isEmpty())
            g.drawString(font, "?", 5, 4, tint(Panel.MUTED), false);
        else
            g.renderItem(item, 0, 0);
        g.pose().popMatrix();
        int tx = left + 16 * scale + 8, ty = top + 8 * scale - 10;
        g.drawString(font, Panel.fit(font, b.getName().getString(), width - 16 * scale - 8), tx, ty, tint(Panel.INK),
                false);
        g.drawString(font, Panel.fit(font, PlacementRules.id(b), width - 16 * scale - 8), tx, ty + 12,
                tint(Panel.MUTED), false);
    }
    private static <T extends Comparable<T>> List<String> values(Property<T> p) {
        return p.getPossibleValues().stream().map(p::getName).toList();
    }
    private void edit(Block b) {
        previousPage = page;
        previousSearch = search;
        selected = b;
        draft = presets.get(b);
        advanced = false;
        properties.clear();
        if (PlacementRules.waxable(b))
            properties.put("$wax", List.of("true", "false"));
        for (var p : b.getStateDefinition().getProperties())
            properties.put(p.getName(), values(p));
        textFields = 0;
        if (b instanceof EntityBlock factory) {
            try {
                var entity = factory.newBlockEntity(BlockPos.ZERO, b.defaultBlockState());
                if (entity instanceof SignBlockEntity)
                    textFields = 8;
                else if (entity instanceof BaseContainerBlockEntity && !new ItemStack(b).isEmpty())
                    textFields = 1;
            } catch (RuntimeException ignored) {
                // Some modded entities cannot be constructed without a live level.
            }
        }
        reset();
    }
    private void remove(Block b, int left, int top, int size) {
        boolean confirm = confirming == b;
        addRenderableWidget(Panel.button(left, top, size,
                Component.translatable(confirm ? "atelier.remove_confirm" : "atelier.remove"), () -> {
                    if (confirm || Screen.hasShiftDown())
                        save(b, new JsonObject());
                    else {
                        confirming = b;
                        rebuildWidgets();
                    }
                }).danger(confirm));
    }
    private void save(Block b, JsonObject value) {
        if (!presets.save(b, value)) {
            error = "atelier.rules.failed";
            rebuildWidgets();
            return;
        }
        confirming = null;
        if (selected != null) {
            selected = null;
            if (adding) {
                adding = false;
                reset();
                return;
            }
            search = previousSearch;
            page = previousPage;
        }
        refreshContent();
        rebuildWidgets();
    }
    private String label(String key) {
        if (key.equals(PlacementNbt.KEY))
            return Component.translatable("atelier.rules.nbt").getString();
        if (key.startsWith("$text")) {
            int n = Integer.parseInt(key.substring(5));
            return Component.translatable(
                    textFields == 1 ? "atelier.rules.name" : n < 4 ? "atelier.rules.front" : "atelier.rules.back",
                    n % 4 + 1).getString();
        }
        String name = "atelier.rules." + (key.equals("$wax") ? "wax" : key);
        return net.minecraft.client.resources.language.I18n.exists(name)
                ? Component.translatable(name).getString()
                : key;
    }
    private Component option(String s) {
        return switch (s) {
            case "" -> Component.translatable("atelier.rules.auto");
            case "true" -> Component.translatable("options.on");
            case "false" -> Component.translatable("options.off");
            default -> Component.literal(s);
        };
    }
    private void details() {
        int top = y + Math.min(73, h - 106);
        var keys = new ArrayList<>(properties.keySet());
        if (selected instanceof EntityBlock) {
            addRenderableWidget(Panel.button(x + 10, top, w - 20,
                    Component.translatable(advanced ? "atelier.rules.collapse" : "atelier.rules.advanced"), () -> {
                        advanced = !advanced;
                        page = 0;
                        refreshContent();
                        rebuildWidgets();
                    }).aligned().dropdown());
            top += 24;
            if (advanced) {
                for (int i = textFields - 1; i >= 0; i--)
                    keys.addFirst("$text" + i);
                keys.addFirst(PlacementNbt.KEY);
            }
        }
        for (var key : slice(search.filter(keys, k -> k + " " + label(k)), (y + h - 58 - top) / 24)) {
            String current = draft.has(key) ? draft.get(key).getAsString() : "";
            if (key.equals(PlacementNbt.KEY)) {
                addRenderableWidget(Panel.button(x + 10, top, w - 20, Component.literal(label(key)), () -> {
                    confirming = null;
                    nbt = current;
                    refreshContent();
                    rebuildWidgets();
                }).aligned().arrow());
            } else if (key.startsWith("$text")) {
                var field = new Panel.Field(font, x + 10 + w / 3, top, w - 20 - w / 3, 20,
                        Component.literal(label(key)));
                field.setMaxLength(96);
                field.setValue(current);
                field.setResponder(v -> {
                    if (v.isBlank())
                        draft.remove(key);
                    else
                        draft.addProperty(key, v);
                });
                addRenderableWidget(
                        Panel.button(x + 10, top, w / 3 - 4, Component.literal(label(key)), () -> setFocused(field))
                                .aligned());
                addRenderableWidget(field);
            } else {
                var options = new ArrayList<>(properties.get(key));
                options.addFirst("");
                addRenderableWidget(Panel.action(Component.literal(label(key)),
                        b -> choices(b, options.stream().map(this::option).toList(),
                                Math.max(0, options.indexOf(current)), i -> {
                                    if (i == 0)
                                        draft.remove(key);
                                    else
                                        draft.addProperty(key, options.get(i));
                                    confirming = null;
                                }))
                        .value(option(current).getString()).aligned().dropdown().bounds(x + 10, top, w - 20, 20));
            }
            top += 24;
        }
        int step = (w - 16) / 3;
        int bottom = y + h - 51;
        addRenderableWidget(Panel.button(x + 10, bottom, step - 4, Component.translatable("atelier.rules.save"),
                () -> save(selected, draft)));
        addRenderableWidget(
                Panel.button(x + 10 + step, bottom, step - 4, Component.translatable("atelier.rules.default"), () -> {
                    draft = PlacementRules.defaults(selected);
                    confirming = null;
                    rebuildWidgets();
                }));
        remove(selected, x + 10 + step * 2, bottom, w - 20 - step * 2);
    }
    private void initEditor() {
        addRenderableWidget(Panel.icon(x + 5, y + 5, "gui.back", Panel.Icon.BACK, this::onClose));
        editor = MultiLineEditBox.builder().setX(x + 10).setY(y + 34).setShowBackground(false)
                .setShowDecorations(false).setTextShadow(false).setPlaceholder(Component.literal("{}"))
                .build(font, w - 20, h - 94, Component.translatable("atelier.rules.nbt"));
        editor.setValue(nbt);
        editor.setValueListener(value -> {
            nbt = value;
            nbtError = null;
        });
        addRenderableWidget(editor);
        setInitialFocus(editor);
        int step = (w - 16) / 3;
        int bottom = y + h - 30;
        addRenderableWidget(Panel.button(x + 10, bottom, step - 4, Component.translatable("gui.done"),
                this::applyNbt));
        addRenderableWidget(Panel.button(x + 10 + step, bottom, step - 4,
                Component.translatable("atelier.rules.nbt.example"), () -> {
                    if (!nbt.isBlank()) {
                        nbtError = Component.translatable("atelier.rules.nbt.clear");
                        return;
                    }
                    try {
                        var entity = ((EntityBlock) selected).newBlockEntity(BlockPos.ZERO,
                                selected.defaultBlockState());
                        if (entity == null)
                            throw new IllegalArgumentException();
                        editor.setValue(entity.saveWithoutMetadata(minecraft.level.registryAccess()).toString());
                        setFocused(editor);
                    } catch (RuntimeException ex) {
                        nbtError = Component.translatable("atelier.rules.nbt.unavailable");
                    }
                }));
        addRenderableWidget(Panel.button(x + 10 + step * 2, bottom, w - 20 - step * 2,
                Component.translatable("gui.cancel"), this::onClose));
    }

    private void applyNbt() {
        try {
            var updated = draft.deepCopy();
            if (nbt.isBlank())
                updated.remove(PlacementNbt.KEY);
            else
                updated.addProperty(PlacementNbt.KEY, nbt);
            if (updated.toString().length() + PlacementRules.id(selected).length()
                    + 5 > AtelierPackets.MAX_PLACEMENT_RULES_LENGTH) {
                nbtError = Component.translatable("atelier.rules.nbt.large");
                return;
            }
            var data = PlacementNbt.parse(nbt);
            if (data.isEmpty())
                updated.remove(PlacementNbt.KEY);
            else
                PlacementNbt.apply(minecraft.level.registryAccess(), selected.defaultBlockState(), null, data);
            draft = updated;
        } catch (CommandSyntaxException ex) {
            nbtError = Component.translatable("atelier.rules.nbt.syntax", Math.max(1, ex.getCursor() + 1));
            return;
        } catch (RuntimeException | StackOverflowError ex) {
            nbtError = Component.translatable("atelier.rules.nbt.invalid");
            return;
        }
        onClose();
    }

    private void paintEditor(GuiGraphics g) {
        var title = Component.translatable("atelier.rules.nbt").getString() + "  " + selected.getName().getString();
        g.drawString(font, Panel.fit(font, title, w - 42), x + 32, y + 11, tint(Panel.AQUA), false);
        g.fill(x + 10, y + 34, x + w - 10, y + h - 60, tint(0xff081720));
        g.fill(x + 10, y + h - 61, x + w - 10, y + h - 60, tint(editor.isFocused() ? Panel.AQUA : Panel.MUTED));
        var hint = nbtError == null ? Component.translatable("atelier.rules.nbt.hint") : nbtError;
        g.drawString(font, Panel.fit(font, hint.getString(), w - 20), x + 10, y + h - 49,
                tint(nbtError == null ? Panel.MUTED : Panel.RED), false);
    }

    @Override
    protected void paint(GuiGraphics g, int mx, int my, float delta) {
        Panel.frame(g, x, y, w, h, opacity);
        if (nbt != null) {
            paintEditor(g);
            widgets(g, mx, my, delta);
            paintRefresh(g, x + 5, y + 31, w - 10, h - 36);
            return;
        }
        var heading = Component.translatable(
                selected != null ? "atelier.rules.detail" : adding ? "atelier.rules.add" : "atelier.rules.manage");
        g.drawString(font, Panel.fit(font, heading.getString(), w / 2 - 44), x + (selected != null || adding ? 32 : 10),
                y + 11, tint(Panel.AQUA), false);
        if (selected != null)
            identity(g, selected, x + 12, y + 34, h < 174 ? 1 : 2, w - 24);
        if (empty) {
            String msg = Component
                    .translatable(selected != null && search.empty() ? "atelier.rules.none" : "atelier.search.empty")
                    .getString();
            g.drawString(font, msg, x + (w - font.width(msg)) / 2, y + h / 2, tint(Panel.MUTED), false);
        }
        String msg = (page + 1) + " / " + pages;
        g.drawString(font, msg, x + (w - font.width(msg)) / 2, y + h - 20, tint(Panel.MUTED), false);
        if (!error.isBlank() || presets.unreadable())
            g.drawString(font, Component.translatable("atelier.rules.failed"), x + 10, y + h - 20, tint(Panel.RED),
                    false);
        widgets(g, mx, my, delta);
        paintRefresh(g, x + 5, y + 31, w - 10, h - 61);
    }
}
