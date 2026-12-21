package me.bluefunny.atelier.client.ui;

import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

abstract class ManagementPage extends Window {
    record Owner(UUID id, String name) {
    }
    protected ManagementSearch search = new ManagementSearch();
    protected RegionCoordinates coordinates;
    protected int x, y, w, h, page, pages, rows;
    private int statusColumn;

    protected record Actions(boolean stacked, int step, int remove) {
        int stride() {
            return Panel.ITEM_STEP + (stacked ? Panel.STEP : 0);
        }
        int top(int row) {
            return row + (stacked ? Panel.ITEM_STEP : (Panel.ITEM - Panel.CONTROL) / 2);
        }
    }

    protected final Actions actions(int count, String confirmKey) {
        int space = listWidth() - 2 * Panel.INSET;
        int confirm = font.width(Component.translatable(confirmKey)) + 12;
        int step = 44 + Panel.GAP;
        int remove = Math.max(step - Panel.GAP, confirm);
        boolean stacked = space - (count - 1) * step - remove - Panel.GAP < 184;
        if (stacked) {
            step = Math.min((space + Panel.GAP) / count, (space - confirm) / (count - 1));
            remove = space - (count - 1) * step;
        }
        return new Actions(stacked, step, remove);
    }

    protected final void measureStatus(String primary, String secondary) {
        statusColumn = Math.max(statusColumn, Math.max(font.width(primary), font.width(secondary)));
    }

    protected final int metadata(GuiGraphics g, net.minecraft.client.gui.components.Button row, int mx, int my,
            int accent, String primary, String secondary, String link, JsonObject draft) {
        int left = row.getX(), right = left + row.getWidth(), top = row.getY();
        int center = top + row.getHeight() / 2;
        int muted = tint(Panel.MUTED);
        if (row.active)
            Panel.Icon.NEXT.draw(g, right - 10, center, row.isHoveredOrFocused() ? tint(Panel.AQUA) : muted);
        int width = Math.max(statusColumn, font.width(primary));
        int middle = right - 18 - width / 2;
        g.drawString(font, primary, middle - font.width(primary) / 2,
                center - (secondary.isEmpty() ? 4 : 10), accent, false);
        if (!secondary.isEmpty())
            g.drawString(font, secondary, middle - font.width(secondary) / 2, center + 2, muted, false);
        int end = right - 18 - width;
        if (link.isEmpty())
            return end;
        int space = Math.min(row.getWidth() / 4, end - left - 102);
        String title = "";
        if (space >= font.width("…")) {
            title = draft == null
                    ? Panel.fit(font, link, space)
                    : me.bluefunny.atelier.client.DraftLabel.fit(draft, font, space);
            if (font.width(title) > space)
                title = "";
        }
        int pos = end - 8 - font.width(title);
        if (!title.isEmpty())
            g.drawString(font, title, pos, center - 4, muted, false);
        Panel.Icon.LINK.draw(g, pos - 9, center, muted);
        if (!link.equals(title) && mx >= pos - 15 && mx < end && my >= top && my < top + row.getHeight())
            Panel.tooltip(g, font, Component.literal(link), mx, my);
        return pos - 15;
    }
    protected boolean admin;
    private final String kind;
    private Owner owner;

    ManagementPage(String title, Screen parent, String kind) {
        super(Component.translatable(title), parent);
        this.kind = kind;
    }

    protected final boolean delegated() {
        return owner != null;
    }

    protected final void target(JsonObject request) {
        if (owner != null)
            request.addProperty("owner", owner.id().toString());
    }

    protected final void changeOwner(Owner next) {
        if (!present())
            return;
        owner = next;
        search = new ManagementSearch();
        page = 0;
        pages = 1;
        resetPage(true);
        refreshContent();
        rebuildWidgets();
    }

    protected abstract void resetPage(boolean switched);

    @Override
    protected final void positioned(int left, int top) {
        x = left;
        y = top;
    }

    protected final int listWidth() {
        return Panel.windowWidth(width);
    }

    protected final void header(int count, int stride) {
        w = listWidth();
        statusColumn = 0;
        int available = Math.min(height - (delegated() ? OWNER_TOP + 6 : 14), Panel.windowHeight(height));
        h = Panel.listHeight(available, count, stride);
        place(w, h);
        if (admin)
            addRenderableWidget(Panel.icon(x + w / 2 - Panel.STEP, y + Panel.HEADER_Y, "atelier.management.players",
                    Panel.Icon.PEOPLE,
                    () -> open(new ManagedPlayers(this, kind, this::changeOwner))));
        addRenderableWidget(
                search.field(this, font, x + w / 2, y + Panel.HEADER_Y, w - w / 2 - Panel.ICON_END - Panel.GAP, () -> {
                    page = 0;
                    resetPage(false);
                    rebuildWidgets();
                }));
        addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "screen.atelier.close",
                Panel.Icon.CLOSE, this::onClose));
    }

    protected final void footer() {
        if (pages > 1) {
            addRenderableWidget(Panel.icon(x + w - Panel.ICON_END - Panel.STEP, y + h - Panel.FOOTER_Y,
                    "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(
                    Panel.icon(x + w - Panel.ICON_END, y + h - Panel.FOOTER_Y, "atelier.next", Panel.Icon.NEXT,
                            () -> move(1))).active = page + 1 < pages;
        }
    }

    private void move(int delta) {
        if (page + delta < 0 || page + delta >= pages || delta == 0)
            return;
        page += delta;
        resetPage(false);
        refreshContent();
        rebuildWidgets();
    }

    @Override
    protected final boolean scroll(double mx, double my, double dx, double dy) {
        move(-(int) Math.signum(dy));
        return true;
    }

    protected final void frame(GuiGraphics g) {
        Panel.frame(g, x, y, w, h, opacity);
        Panel.divisions(g, x, y, w, h, opacity);
        g.drawString(font, Panel.fit(font, title.getString(), w / 2 - (admin ? 42 : 20)),
                x + 11, y + 11, tint(Panel.INK), false);
        if (delegated())
            ownerFrame(g, font, x, y, w, h, owner.name(), opacity);
    }

    protected final Owner owner() {
        return owner;
    }

    static final int OWNER_TOP = 16;
    private static final int OWNER_COLOR = 0xffffc768;

    @Override
    protected int topMargin() {
        return delegated() ? OWNER_TOP : super.topMargin();
    }

    static void ownerFrame(GuiGraphics g, Font font, int left, int top, int width, int height, String owner,
            float opacity) {
        int color = Panel.alpha(OWNER_COLOR, opacity);
        String label = Panel.fit(font, owner, width - 8);
        Panel.outline(g, left - 3, top - 3, width + 6, height + 6, color);
        Panel.surface(g, left - 3, top - 13, font.width(label) + 10, 11, color, true, false);
        g.drawString(font, label, left + 2, top - 11, Panel.alpha(0xff221709, opacity), false);
    }
}
