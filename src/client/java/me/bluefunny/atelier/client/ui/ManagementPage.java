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

    protected final void header() {
        w = Math.min(width - 16, 450);
        h = Math.min(height - (delegated() ? OWNER_TOP + 6 : 16), 252);
        place(w, h);
        if (admin)
            addRenderableWidget(Panel.icon(x + w / 2 - 25, y + 5, "atelier.management.players", Panel.Icon.PEOPLE,
                    () -> open(new ManagedPlayers(this, kind, this::changeOwner))));
        addRenderableWidget(search.field(this, font, x + w / 2, y + 5, w / 2 - 34, () -> {
            page = 0;
            resetPage(false);
            rebuildWidgets();
        }));
        addRenderableWidget(Panel.icon(x + w - 27, y + 5, "screen.atelier.close", Panel.Icon.CLOSE, this::onClose));
    }

    protected final void footer() {
        if (pages > 1) {
            addRenderableWidget(Panel.icon(x + w - 58, y + h - 26, "atelier.previous", Panel.Icon.BACK,
                    () -> move(-1))).active = page > 0;
            addRenderableWidget(Panel.icon(x + w - 32, y + h - 26, "atelier.next", Panel.Icon.NEXT,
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
        g.drawString(font, title, x + 12, y + 11, tint(Panel.AQUA), false);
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
        g.renderOutline(left - 3, top - 3, width + 6, height + 6, color);
        g.fill(left - 3, top - 13, left + 7 + font.width(label), top - 2, color);
        g.drawString(font, label, left + 2, top - 11, Panel.alpha(0xff221709, opacity), false);
    }
}
