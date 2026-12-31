package me.bluefunny.atelier.client.ui;

import java.util.Objects;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.DraftLabel;
import me.bluefunny.atelier.protocol.Values;

abstract class ManagementPage extends Window {
    private static final long CONFIRM_DELAY = 300_000_000L;
    private static final long CONFIRM_TIMEOUT = 10_000_000_000L;

    record Owner(UUID id, String name, boolean online) {
        Owner(UUID id, String name) {
            this(id, name, true);
        }

        int color() {
            return online ? Panel.GREEN : 0xffa0a0a0;
        }
    }

    protected ManagementSearch search = new ManagementSearch();
    protected RegionCoordinates coordinates;
    protected int x;
    protected int y;
    protected int w;
    protected int h;
    protected int page;
    protected int pages;
    protected int rows;
    private int statusColumn;
    protected Actions actions;

    protected record Actions(boolean stacked, int jump, int count) {
        int stride() {
            return Panel.ITEM_STEP + (stacked ? Panel.STEP + Panel.GAP : 0);
        }

        int top(int row) {
            return row + (stacked ? Panel.ITEM_STEP : (Panel.ITEM - Panel.CONTROL) / 2);
        }

        int rowWidth(int space) {
            return stacked ? space : space - jump - Panel.GAP - (count - 1) * Panel.STEP;
        }
    }

    protected final void layoutActions(int count) {
        int jump = Math.max(36, font.width(Component.translatable("atelier.jump")) + 14);
        var single = new Actions(false, jump, count);
        int space = listWidth() - 2 * Panel.INSET;
        actions = single.rowWidth(space) < 208 ? new Actions(true, jump, count) : single;
    }

    protected final void actionBar(int top, Panel.Action jump, Panel.Action edit,
            Panel.Action remove, Panel.Action insert) {
        int y = actions.top(top);
        int end = x + w - Panel.INSET;
        int start = end - 2 * Panel.STEP - actions.jump();
        if (insert != null) {
            addRenderableWidget(insert.bounds(start - Panel.STEP, y, Panel.CONTROL, Panel.CONTROL));
        }

        addRenderableWidget(jump.bounds(start, y, actions.jump(), Panel.CONTROL));
        addRenderableWidget(edit.bounds(end - Panel.CONTROL - Panel.STEP, y, Panel.CONTROL, Panel.CONTROL));
        addRenderableWidget(remove.bounds(end - Panel.CONTROL, y, Panel.CONTROL, Panel.CONTROL));
    }

    protected final void listItem(GuiGraphicsExtractor g, Button row, boolean armed, int accent) {
        int left = row.getX();
        int top = row.getY();
        int width = row.getWidth();
        if (actions.stacked()) {
            Panel.Shape.PANE.fill(g, left - 4, top - 2, width + 8, actions.stride() - Panel.GAP, tint(Panel.SURFACE));
        }

        if (row.active && row.isFocused() && minecraft.getLastInputType().isKeyboard()) {
            Panel.outline(g, left - 1, top - 1, width + 2, Panel.ITEM + 2, tint(Panel.FOCUS));
        }
        if (armed || row.active && row.isHoveredOrFocused()) {
            Panel.surface(g, left, top, width, Panel.ITEM, tint(armed ? 0xff442934 : Panel.TONAL));
        }

        if (accent != 0 || armed) {
            g.fill(left, top + 5, left + 2, top + Panel.ITEM - 5, armed ? tint(Panel.RED) : accent);
        }
    }

    protected final void rowName(GuiGraphicsExtractor g, Button row, String name, int end, int mx, int my) {
        int left = row.getX() + 7;
        String text = Panel.fit(font, name, end - left - 7);
        g.text(font, text, left, row.getY() + 3, tint(Panel.INK), false);
        if (!text.equals(name) && mx >= left && mx < end && my >= row.getY() && my < row.getY() + 12) {
            Panel.tooltip(g, font, Component.literal(name), mx, my);
        }
    }

    protected final int prompt(GuiGraphicsExtractor g, Button row, String key) {
        var label = Component.translatable(key);
        int pos = row.getX() + row.getWidth() - 8 - font.width(label);
        g.text(font, label, pos, row.getY() + (Panel.ITEM - 8) / 2, tint(Panel.RED), false);
        return pos;
    }

    protected final void measureStatus(String primary, String secondary) {
        statusColumn = Math.max(statusColumn, Math.max(font.width(primary), font.width(secondary)));
    }

    protected final int statusLeft(Button row, String primary) {
        return row.getX() + row.getWidth() - 28 - Math.max(statusColumn, font.width(primary));
    }

    protected final int metadata(GuiGraphicsExtractor g, Button row, int mx, int my,
            int accent, String primary, String secondary, String link, JsonObject draft) {
        int left = row.getX();
        int right = left + row.getWidth();
        int top = row.getY();
        int center = top + row.getHeight() / 2;
        int muted = tint(Panel.MUTED);
        if (row.active) {
            Panel.Icon.NEXT.draw(g, right - 10, center, row.isHoveredOrFocused() ? tint(Panel.AQUA) : muted);
        }

        int end = statusLeft(row, primary);
        int width = right - 28 - end;
        int middle = right - 23 - width / 2;
        Panel.Shape.PANE.fill(g, middle - width / 2 - 5, center - (secondary.isEmpty() ? 7 : 12),
                width + 10, secondary.isEmpty() ? 14 : 24, tint(Panel.CANVAS));
        g.text(font, primary, middle - font.width(primary) / 2,
                center - (secondary.isEmpty() ? 4 : 10), accent, false);
        if (!secondary.isEmpty()) {
            g.text(font, secondary, middle - font.width(secondary) / 2, center + 2, muted, false);
        }

        if (link.isEmpty()) {
            return end;
        }
        int space = Math.min(row.getWidth() / 4, end - left - 102);
        String title = "";
        if (space >= font.width("…")) {
            title = draft == null
                    ? Panel.fit(font, link, space)
                    : DraftLabel.fit(draft, font, space);
            if (font.width(title) > space) {
                title = "";
            }
        }

        int pos = end - 8 - font.width(title);
        if (!title.isEmpty()) {
            g.text(font, title, pos, center - 4, muted, false);
        }
        Panel.Icon.LINK.draw(g, pos - 9, center, muted);
        if (!link.equals(title) && mx >= pos - 15 && mx < end && my >= top && my < top + row.getHeight()) {
            Panel.tooltip(g, font, Component.literal(link), mx, my);
        }

        return pos - 15;
    }

    protected boolean admin;
    private final String kind;
    private Owner owner;
    private int ownerVersion;

    protected record Scope(ClientPacketListener connection, ClientLevel world, UUID player, int ownerVersion) {
    }

    protected record Confirmation<T>(Scope scope, T target, long readyAt, long deadline) {
    }

    ManagementPage(String title, Screen parent, String kind) {
        super(Component.translatable(title), parent);
        this.kind = kind;
    }

    protected final boolean delegated() {
        return owner != null;
    }

    protected final void target(JsonObject request) {
        if (owner != null) {
            request.addProperty("owner", owner.id().toString());
            if (!owner.online()) {
                request.addProperty("offline", true);
            }
        }
    }

    protected final boolean updateOwnerPresence(JsonObject reply) {
        if (owner == null || reply == null) {
            return false;
        }

        boolean online = Values.flag(reply, "online", owner.online());
        if (owner.online() == online) {
            return false;
        }

        changeOwner(new Owner(owner.id(), owner.name(), online));
        return true;
    }

    protected final Scope scope() {
        var player = minecraft.player;
        return player == null
                ? null
                : new Scope(minecraft.getConnection(), AtelierClient.workLevel(), player.getUUID(), ownerVersion);
    }

    protected final boolean current(Scope scope) {
        var player = minecraft.player;
        return scope != null && player != null && scope.connection() == minecraft.getConnection()
                && scope.player().equals(player.getUUID()) && AtelierClient.inWorkLevel(scope.world())
                && scope.ownerVersion() == ownerVersion && present();
    }

    protected final <T> Confirmation<T> confirm(T target) {
        long now = System.nanoTime();
        return new Confirmation<>(scope(), target, now + CONFIRM_DELAY, now + CONFIRM_TIMEOUT);
    }

    protected final boolean valid(Confirmation<?> confirmation) {
        return confirmation != null && System.nanoTime() - confirmation.deadline() < 0
                && current(confirmation.scope());
    }

    protected final Panel.Action removal(String label, Confirmation<?> armed, boolean locked, Runnable action) {
        if (armed == null || locked) {
            return Panel.removal(label, false, locked, action);
        }

        // A list redraw must not start the confirmation's click guard over.
        return Panel.icon(0, 0, label, Panel.Icon.CHECK, () -> {
            if (minecraft.hasShiftDown() || System.nanoTime() - armed.readyAt() >= 0) {
                action.run();
            }
        }).tonal().danger(true);
    }

    protected final void rebuildList() {
        var focused = getFocused();
        rebuildWidgets();
        if (focused instanceof ManagementSearch.Input && children().contains(focused)) {
            setFocused(focused);
        }
    }

    protected final void changeOwner(Owner next) {
        if (!present() || Objects.equals(owner, next)) {
            return;
        }
        owner = next;
        ownerVersion++;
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
        return listWidth(width);
    }

    static int listWidth(int screenWidth) {
        return Math.min(screenWidth - 16, Math.clamp(screenWidth * 2 / 5, 324, 352));
    }

    protected final void header(int count, int stride) {
        w = listWidth();
        statusColumn = 0;
        int available = Math.min(height - (delegated() ? OWNER_TOP + 6 : 14), Panel.windowHeight(height));
        h = Panel.listHeight(available, count, stride);
        place(w, h);
        if (delegated()) {
            var home = Component.translatable(kind.equals("scratch")
                    ? "atelier.management.my_drafts"
                    : "atelier.management.my_selections");
            int span = Math.min(w / 2 - Panel.STEP - Panel.INSET, font.width(home) + 32);
            addRenderableWidget(Panel.button(x + 5, y + Panel.HEADER_Y, span, home, () -> changeOwner(null))
                    .leading(Panel.Icon.BACK).quiet());
        }

        if (admin) {
            addRenderableWidget(Panel.icon(x + w / 2 - Panel.STEP, y + Panel.HEADER_Y, "atelier.management.players",
                    Panel.Icon.PEOPLE,
                    () -> open(new ManagedPlayers(this, kind, this::changeOwner))));
        }

        addRenderableWidget(
                search.field(this, font, x + w / 2, y + Panel.HEADER_Y, w - w / 2 - Panel.ICON_END - Panel.GAP, () -> {
                    page = 0;
                    pages = 1;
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
        if (page + delta < 0 || page + delta >= pages || delta == 0) {
            return;
        }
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

    protected final void frame(GuiGraphicsExtractor g) {
        frame(g, x, y, w, h, opacity);
        if (!actions.stacked()) {
            Panel.divisions(g, x, y, w, h, opacity);
        }

        var decoration = decoration();
        if (decoration != null) {
            decoration.render(g, opacity);
            return;
        }
        var icon = kind.equals("scratch") ? Panel.Icon.LAYERS : Panel.Icon.BOX;
        icon.draw(g, x + 16, y + Panel.HEADER / 2, tint(Panel.AQUA));
        g.text(font, Panel.fit(font, title.getString(), w / 2 - (admin ? 56 : 36)),
                x + 28, y + 11, tint(Panel.INK), false);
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

    @Override
    protected final OwnerFrame decoration() {
        return delegated() ? OwnerFrame.of(font, x, y, w, h, owner, kind.equals("selection")) : null;
    }

    record OwnerFrame(Font font, String label, int left, int top, int width, int height, int tabWidth, int ink,
            int tab)
            implements
                Decoration {

        private static final int TAB_RISE = 10;
        private static final int TAB_HEIGHT = 11;

        static OwnerFrame of(Font font, int left, int top, int width, int height, Owner owner, boolean presence) {
            String label = Panel.fit(font, owner.name(), width - 8);
            int ink = presence ? owner.color() : 0xff221709;
            int tab = presence ? Panel.SURFACE : OWNER_COLOR;
            return new OwnerFrame(font, label, left - 3, top - 3, width + 6, height + 6, font.width(label) + 10,
                    ink, tab);
        }

        @Override
        public ScreenRectangle bounds() {
            return new ScreenRectangle(left, top - TAB_RISE, Math.max(width, tabWidth), height + TAB_RISE);
        }

        @Override
        public void rectangles(Panel.Rects rects) {
            Panel.outline(left, top, width, height, rects);
            Panel.surfaceShape(tabWidth, TAB_HEIGHT).bands(left, top - TAB_RISE, tabWidth, TAB_HEIGHT,
                    true, false, rects);
        }

        void render(GuiGraphicsExtractor g, float opacity) {
            Panel.outline(g, left, top, width, height, Panel.alpha(OWNER_COLOR, opacity));
            Panel.surface(g, left, top - TAB_RISE, tabWidth, TAB_HEIGHT, Panel.alpha(tab, opacity), true, false);
            g.text(font, label, left + 5, top - TAB_RISE + 2, Panel.alpha(ink, opacity), false);
        }
    }
}
