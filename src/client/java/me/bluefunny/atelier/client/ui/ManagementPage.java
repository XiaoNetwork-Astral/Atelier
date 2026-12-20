package me.bluefunny.atelier.client.ui;

import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;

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
        h = Math.min(height - 16, 252);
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
        if (owner == null)
            g.drawString(font, title, x + 12, y + 11, tint(Panel.AQUA), false);
        else
            ownerFrame(g, x, y, w, h, owner, title.getString());
    }

    protected final String ownerName() {
        return owner.name();
    }

    private void ownerFrame(GuiGraphics g, int left, int top, int width, int height, Owner target, String caption) {
        g.renderOutline(left - 3, top - 3, width + 6, height + 6, tint(Anchors.AI_COLOR));
        var name = Panel.fit(font, target.name(), width / 2 - 46);
        int size = font.width(name);
        g.fill(left + 7, top + 6, left + 17 + size, top + 24, tint(Anchors.AI_COLOR));
        g.drawString(font, name, left + 12, top + 11, tint(0xff171229), false);
        g.drawString(font, Panel.fit(font, caption, width / 2 - 52 - size), left + 22 + size, top + 11,
                tint(Panel.AQUA), false);
    }
}
