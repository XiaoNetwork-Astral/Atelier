package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.properties.Property;

import me.bluefunny.atelier.client.BlockNames;
import me.bluefunny.atelier.client.PlacementPresets;
import me.bluefunny.atelier.edit.PlacementRules;

final class PlacementScreen extends Window {
    private final PlacementPresets presets;
    private final List<Block> registry;
    private ManagementSearch search = new ManagementSearch();
    private int x;
    private int y;
    private int w;
    private int h;
    private int page;
    private int pages;

    private record ListPosition(ManagementSearch search, int page) {
    }

    private ListPosition rules;
    private ListPosition blocks;
    private boolean adding;
    private boolean empty;
    private String error = "";
    private Block selected;
    private Block confirming;
    private JsonObject draft;
    private final Map<String, List<String>> properties = new LinkedHashMap<>();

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
        w = ManagementPage.listWidth(width);
        h = Math.min(Panel.windowHeight(height), 68 + 4 * Panel.ITEM_STEP);
        place(w, h);
        boolean detail = selected != null;
        if (detail || adding) {
            addRenderableWidget(Panel.icon(x + 6, y + Panel.HEADER_Y, "gui.back", Panel.Icon.BACK, this::onClose));
        } else {
            addRenderableWidget(
                    Panel.icon(x + w / 2 - Panel.STEP, y + Panel.HEADER_Y, "atelier.rules.add", Panel.Icon.ADD, () -> {
                        rules = new ListPosition(search, page);
                        adding = true;
                        reset();
                    }));
        }

        addRenderableWidget(
                search.field(this, font, x + w / 2, y + Panel.HEADER_Y, w - w / 2 - Panel.ICON_END - Panel.GAP, () -> {
                    page = 0;
                    confirming = null;
                    rebuildWidgets();
                }));
        addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close",
                Panel.Icon.CLOSE, () -> leave(true)));
        if (detail) {
            details();
        } else {
            list();
        }

        if (pages > 1) {
            int top = pagerY();
            addRenderableWidget(Panel.icon(x + w - Panel.ICON_END - Panel.STEP, top,
                    "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(
                    Panel.icon(x + w - Panel.ICON_END, top, "atelier.next", Panel.Icon.NEXT,
                            () -> move(1))).active = page + 1 < pages;
        }
    }

    private int pagerY() {
        return selected == null ? y + h - Panel.FOOTER_Y : y + 38;
    }

    private void reset() {
        restore(new ListPosition(new ManagementSearch(), 0));
    }

    private void restore(ListPosition position) {
        search = position.search();
        page = position.page();
        confirming = null;
        error = "";
        refreshContent();
        rebuildWidgets();
    }

    private void move(int delta) {
        if (page + delta < 0 || page + delta >= pages) {
            return;
        }
        page += delta;
        confirming = null;
        refreshContent();
        rebuildWidgets();
    }

    @Override
    protected boolean scroll(double mx, double my, double dx, double dy) {
        move(-(int) Math.signum(dy));
        return true;
    }

    @Override
    public void onClose() {
        if (!closeMenu()) {
            leave(false);
        }
    }

    private void leave(boolean close) {
        if (selected != null && !draft.equals(presets.get(selected))) {
            switchTo(new SettingsPrompt(this, () -> save(selected, draft, close), () -> back(close)));
            return;
        }

        back(close);
    }

    private void back(boolean close) {
        if (close || selected == null && !adding) {
            super.onClose();
        } else if (selected != null) {
            selected = null;
            restore(blocks);
        } else {
            adding = false;
            restore(rules);
        }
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
        int top = y + 35;
        for (var block : slice(
                search.filter(candidates, b -> BlockNames.display(b).getString() + " " + PlacementRules.id(b)),
                (h - 68) / Panel.ITEM_STEP)) {
            addRenderableWidget(new Entry(block, top, w - 2 * Panel.INSET - (adding ? 0 : Panel.STEP)));
            if (!adding) {
                remove(block, x + w - Panel.ICON_END, top + 4);
            }

            top += Panel.ITEM_STEP;
        }
    }

    private final class Entry extends Button {
        final Block block;

        Entry(Block b, int top, int span) {
            super(PlacementScreen.this.x + 10, top, span, Panel.ITEM, BlockNames.display(b), btn -> edit(b),
                    DEFAULT_NARRATION);
            block = b;
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int l = getX();
            int t = getY();
            if (isFocused() && minecraft.getLastInputType().isKeyboard()) {
                Panel.outline(g, l - 1, t - 1, getWidth() + 2, Panel.ITEM + 2, tint(Panel.FOCUS));
            }

            if (isHoveredOrFocused() || confirming == block) {
                Panel.surface(g, l, t, getWidth(), Panel.ITEM, tint(confirming == block ? 0xff442934 : Panel.TONAL));
            }
            identity(g, block, l + 4, t + 5, getWidth() - 24);
            Panel.Icon.NEXT.draw(g, l + getWidth() - 10, t + 13, tint(Panel.MUTED));
        }
    }

    private void identity(GuiGraphicsExtractor g, Block b, int left, int top, int width) {
        var item = new ItemStack(b);
        g.pose().pushMatrix();
        g.pose().translate(left, top);
        if (item.isEmpty()) {
            g.text(font, "?", 5, 4, tint(Panel.MUTED), false);
        } else {
            g.item(item, 0, 0);
        }

        g.pose().popMatrix();
        int tx = left + 24;
        int ty = top - 2;
        g.text(font, Panel.fit(font, BlockNames.display(b).getString(), width - 24), tx, ty,
                tint(Panel.INK),
                false);
        String detail = confirming == b
                ? Component.translatable("atelier.remove_confirm").getString()
                : PlacementRules.id(b);
        g.text(font, Panel.fit(font, detail, width - 24), tx, ty + 12,
                tint(confirming == b ? Panel.RED : Panel.MUTED), false);
    }

    private static <T extends Comparable<T>> List<String> values(Property<T> p) {
        return p.getPossibleValues().stream().map(p::getName).toList();
    }

    private void edit(Block b) {
        blocks = new ListPosition(search, page);
        selected = b;
        draft = presets.get(b);
        properties.clear();
        if (PlacementRules.waxable(b)) {
            properties.put("$wax", List.of("true", "false"));
        }

        for (var p : b.getStateDefinition().getProperties()) {
            properties.put(p.getName(), values(p));
        }
        reset();
    }

    private void remove(Block b, int left, int top) {
        boolean confirm = confirming == b;
        addRenderableWidget(Panel.removal(confirm ? "atelier.remove_confirm" : "atelier.remove", confirm, false, () -> {
            if (confirm || Minecraft.getInstance().hasShiftDown()) {
                save(b, new JsonObject(), false);
            } else {
                confirming = b;
                rebuildWidgets();
            }
        }).bounds(left, top, Panel.CONTROL, Panel.CONTROL));
    }

    private void save(Block b, JsonObject value, boolean close) {
        if (!presets.save(b, value)) {
            error = "atelier.rules.failed";
            rebuildWidgets();
            return;
        }
        if (close) {
            super.onClose();
            return;
        }
        if (selected == null) {
            restore(new ListPosition(search, page));
        } else {
            selected = null;
            var destination = adding ? rules : blocks;
            adding = false;
            restore(destination);
        }
    }

    private Component option(String value) {
        return value.isEmpty() ? Component.translatable("atelier.rules.auto") : Component.literal(value);
    }

    private void details() {
        int top = y + 64;
        var keys = new ArrayList<>(properties.keySet());
        for (var key : slice(search.filter(keys, k -> k), (y + h - Panel.FOOTER - top) / Panel.STEP)) {
            String current = draft.has(key) ? draft.get(key).getAsString() : "";
            var options = new ArrayList<>(properties.get(key));
            options.addFirst("");
            addRenderableWidget(Panel.action(Component.literal(key.equals("$wax") ? "waxed" : key),
                    b -> choices(b, options.stream().map(this::option).toList(),
                            Math.max(0, options.indexOf(current)), i -> {
                                if (i == 0) {
                                    draft.remove(key);
                                } else {
                                    draft.addProperty(key, options.get(i));
                                }

                                confirming = null;
                            }))
                    .value(option(current).getString()).aligned().dropdown()
                    .bounds(x + 10, top, w - 20, Panel.CONTROL));
            top += Panel.STEP;
        }

        int bottom = y + h - Panel.FOOTER_Y;
        int saveX = x + w - Panel.INSET - 60;
        var defaults = Component.translatable("atelier.rules.default");
        int size = Math.max(68, font.width(defaults) + 16);
        int defaultX = saveX - Panel.GAP - size;
        if (adding) {
            addRenderableWidget(
                    Panel.button(defaultX - Panel.GAP - 60, bottom, 60, Component.translatable("gui.cancel"),
                            this::onClose).quiet());
        } else {
            remove(selected, x + Panel.INSET, bottom);
        }

        addRenderableWidget(Panel.button(defaultX, bottom, size, defaults, () -> {
            draft = PlacementRules.defaults(selected);
            confirming = null;
            rebuildWidgets();
        })).active = !draft.equals(PlacementRules.defaults(selected));
        addRenderableWidget(Panel.button(saveX, bottom, 60, Component.translatable("atelier.rules.save"),
                () -> save(selected, draft, false)).primary()).active = !draft.equals(presets.get(selected));
    }

    @Override
    protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
        frame(g, x, y, w, h, opacity);
        Panel.divisions(g, x, y, w, h, opacity);
        boolean failed = !error.isBlank() || presets.unreadable();
        boolean root = selected == null && !adding;
        if (root) {
            Panel.Icon.BUILD.draw(g, x + 16, y + 15, tint(Panel.AQUA));
        }

        var heading = Component.translatable(failed
                ? "atelier.rules.failed"
                : selected != null ? "atelier.rules.detail" : adding ? "atelier.rules.add" : "atelier.rules.manage");
        String text = Panel.fit(font, heading.getString(), w / 2 - (root ? 56 : 36));
        g.text(font, text, x + 30, y + 11, tint(failed ? Panel.RED : Panel.INK), false);
        if (!text.equals(heading.getString()) && mx >= x + 30 && mx < x + w / 2 && my >= y && my < y + Panel.HEADER) {
            hover(heading, mx, my);
        }

        if (selected != null) {
            identity(g, selected, x + 14, y + 39, w - 28 - (pages > 1 ? 86 : 0));
        }
        if (empty) {
            String msg = Component
                    .translatable(selected != null && search.empty() ? "atelier.rules.none" : "atelier.search.empty")
                    .getString();
            g.text(font, msg, x + (w - font.width(msg)) / 2, y + h / 2 + (selected == null ? -4 : 12),
                    tint(Panel.MUTED), false);
        }

        if (pages > 1) {
            String count = (page + 1) + " / " + pages;
            int labelX = selected == null ? x + (w - font.width(count)) / 2 : x + w - 60 - font.width(count);
            g.text(font, count, labelX, pagerY() + 5, tint(Panel.MUTED), false);
        }

        widgets(g, mx, my, delta);
        paintRefresh(g, x + 5, y + Panel.HEADER, w - 10, h - Panel.HEADER - Panel.FOOTER);
    }
}
