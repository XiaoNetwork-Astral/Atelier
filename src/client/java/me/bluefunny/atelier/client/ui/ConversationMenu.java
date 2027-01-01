package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.network.AtelierPackets;

/** Shared actions for the conversation rail and the full list. */
final class ConversationMenu {
    private ConversationMenu() {
    }

    static void show(Window page, AtelierScreen chat, AtelierSession target, double x, double y) {
        var book = target.conversations();
        var labels = new ArrayList<Component>();
        labels.add(Component.translatable("atelier.conversation.rename"));
        var through = book.branchAnswer(target, null);
        if (through != null) {
            labels.add(Component.translatable("atelier.conversation.branch"));
        }

        if (book.removable(target)) {
            labels.add(Component.translatable("atelier.conversation.delete"));
        }
        page.popup(x, y, labels, index -> {
            if (!book.all().contains(target)) {
                return;
            }
            if (index == 0) {
                page.open(new Rename(page, target));
            } else if (through != null && index == 1) {
                if (book.branch(target, through) && page != chat) {
                    page.onClose();
                }
            } else if (book.removable(target)) {
                if (Minecraft.getInstance().hasShiftDown()) {
                    remove(page, target);
                } else {
                    if (page == chat) {
                        chat.open(new ConversationManager(chat, book, false));
                    }

                    var manager = page.find(ConversationManager.class);
                    if (manager != null) {
                        manager.requestRemoval(target);
                    }
                }
            }
        });
    }

    static void remove(Window owner, AtelierSession target) {
        var client = Minecraft.getInstance();
        var book = target.conversations();
        String conversation = book.removalScope(target);
        if (client.gui.screen() != owner || conversation == null) {
            return;
        }

        var removal = new Removal(target, conversation, book.revision(), client.getConnection(), client.level,
                AtelierClient.workLevel());
        if (!removal.current()) {
            return;
        }

        if (removal.connection() == null || !ClientPlayNetworking.canSend(AtelierPackets.REQUEST_TYPE)) {
            removal.erase(null);
        } else {
            var dialog = new DraftRemoval(owner, removal);
            owner.switchTo(dialog);
            dialog.lookup();
        }
    }

    private record Removal(AtelierSession target, String conversation, int revision, ClientPacketListener connection,
            ClientLevel level, ClientLevel workLevel) {
        private boolean sameSite() {
            var client = Minecraft.getInstance();
            return client.getConnection() == connection && client.level == level
                    && AtelierClient.workLevel() == workLevel;
        }

        private boolean current() {
            var book = target.conversations();
            return sameSite() && (connection == null || level != null && workLevel != null)
                    && book.revision() == revision && conversation.equals(book.removalScope(target));
        }

        private JsonObject arguments(String op) {
            var args = new JsonObject();
            args.addProperty("op", op);
            args.addProperty("conversation", conversation);
            return args;
        }

        private void erase(JsonArray release) {
            if (!current() || !target.conversations().remove(target) || release == null) {
                return;
            }

            if (!sameSite()) {
                notifyFailure("atelier.conversation.drafts_release_failed");
                return;
            }

            var args = arguments("releaseDrafts");
            args.add("drafts", release);
            AtelierClient.scratch(args).whenComplete((reply, failure) -> Minecraft.getInstance().execute(() -> {
                if (failure != null || reply == null || reply.has("error")
                        || integer(reply.get("released")) != release.size()) {
                    notifyFailure("atelier.conversation.drafts_release_failed");
                }
            }));
        }

        private void notifyFailure(String key) {
            if (Minecraft.getInstance().getConnection() == connection) {
                target.conversations().active().results().notify("failed", Component.translatable(key).getString());
            }
        }
    }

    private static int integer(JsonElement value) {
        if (value instanceof JsonPrimitive number && number.isNumber()) {
            try {
                return Integer.parseInt(number.getAsString());
            } catch (NumberFormatException malformed) {
                return -1;
            }
        }
        return -1;
    }

    private static boolean text(JsonElement value) {
        return value instanceof JsonPrimitive string && string.isString() && !string.getAsString().isEmpty();
    }

    private static JsonArray drafts(JsonObject reply) {
        if (reply == null || reply.has("error") || !(reply.get("drafts") instanceof JsonArray drafts)) {
            return null;
        }

        for (var value : drafts) {
            if (!(value instanceof JsonObject entry) || !text(entry.get("lease")) || integer(entry.get("number")) < 0
                    || !text(entry.get("destroyVersion"))) {
                return null;
            }
        }
        return drafts;
    }

    private static final class DraftRemoval extends Screen {
        private final Window owner;
        private final Removal removal;
        private final Motion.Origin origin;
        private final long opened = System.nanoTime();
        private JsonArray drafts;
        private List<FormattedCharSequence> lines = List.of();
        private boolean closed;
        private int x;
        private int y;
        private int w;
        private int h;

        DraftRemoval(Window owner, Removal removal) {
            super(Component.translatable("atelier.conversation.drafts_delete_title"));
            this.owner = owner;
            this.removal = removal;
            origin = owner.trigger();
        }

        private boolean active() {
            return !closed && Minecraft.getInstance().gui.screen() == this;
        }

        private boolean current() {
            return active() && owner.present() && removal.current();
        }

        private void lookup() {
            if (!current()) {
                onClose();
                return;
            }

            AtelierClient.scratch(removal.arguments("conversationDrafts"))
                    .whenComplete((reply, failure) -> minecraft.execute(() -> {
                        if (!current()) {
                            onClose();
                            return;
                        }

                        drafts = failure == null ? drafts(reply) : null;
                        if (drafts == null) {
                            removal.notifyFailure("atelier.conversation.drafts_lookup_failed");
                            onClose();
                        } else if (drafts.isEmpty()) {
                            erase(false);
                        } else {
                            rebuildWidgets();
                        }
                    }));
        }

        private Component message() {
            return drafts == null
                    ? Component.translatable("atelier.conversation.drafts_lookup")
                    : Component.translatable("atelier.conversation.drafts_delete_detail", drafts.size());
        }

        @Override
        public Component getNarrationMessage() {
            return title.copy().append("\n").append(message());
        }

        @Override
        protected void init() {
            w = Math.min(340, width - 16);
            int span = w - 2 * Panel.INSET;
            lines = font.split(message(), span);
            int lineHeight = lines.size() * 12;
            h = 36 + lineHeight + (drafts == null ? 0 : 2 * Panel.STEP) + Panel.CONTROL + Panel.INSET;
            var anchor = owner.dialogBounds(this, w, h);
            x = anchor.left();
            y = anchor.top();
            int left = x + Panel.INSET;
            int top = y + 36 + lineHeight;
            if (drafts != null) {
                addRenderableWidget(Panel.button(left, top, span,
                        Component.translatable("atelier.conversation.drafts_release_all"), () -> erase(true)).primary()
                        .danger(true));
                top += Panel.STEP;
                addRenderableWidget(Panel.button(left, top, span,
                        Component.translatable("atelier.conversation.drafts_keep"), () -> erase(false)));
                top += Panel.STEP;
            }
            // The primary choice is release; a held confirmation key must not also approve it.
            setInitialFocus(addRenderableWidget(Panel.button(left, top, span, Component.translatable("gui.cancel"),
                    this::onClose).quiet()));
        }

        private void erase(boolean release) {
            if (active() && owner.present()) {
                removal.erase(release ? drafts : null);
            }
            onClose();
        }

        @Override
        public void tick() {
            if (!current()) {
                onClose();
            }
        }

        @Override
        public void onClose() {
            if (!active()) {
                return;
            }

            closed = true;
            if (owner.present() && removal.sameSite()) {
                owner.closeDialog(x, y, w, h, origin, opened);
                minecraft.gui.setScreen(owner);
            } else {
                minecraft.gui.setScreen(null);
            }
        }

        @Override
        public void removed() {
            closed = true;
            super.removed();
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float delta) {
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            owner.extractRenderState(g, -1, -1, delta);
            origin.dialog(g, width, height, x, y, w, h, opened, () -> {
                Panel.Icon.WARNING.drawAligned(g, x + 16, y + 16, Panel.WARN);
                g.text(font, Panel.fit(font, title.getString(), w - 40), x + 30, y + 12, Panel.INK, false);
                int lineY = y + 32;
                for (var line : lines) {
                    g.text(font, line, x + Panel.INSET, lineY, Panel.INK, false);
                    lineY += 12;
                }
                super.extractRenderState(g, mx, my, delta);
            });
        }
    }

    private static final class Rename extends Window {
        private final Window owner;
        private final AtelierSession target;
        private int x;
        private int y;
        private int w;
        private String text;

        Rename(Window page, AtelierSession target) {
            super(Component.translatable("atelier.conversation.rename"), page);
            this.owner = page;
            this.target = target;
            text = target.title();
        }

        @Override
        protected void positioned(int left, int top) {
            x = left;
            y = top;
        }

        @Override
        protected void init() {
            w = Math.min(230, width - 16);
            var anchor = owner.dialogBounds(this, w, 86);
            place(w, 86, anchor.left(), anchor.top());
            addRenderableWidget(Panel.icon(x + w - Panel.ICON_END, y + Panel.HEADER_Y, "gui.close", Panel.Icon.CLOSE,
                    this::onClose));
            var field = addRenderableWidget(new Panel.Field(font, x + 10, y + 30, w - 20, Panel.CONTROL,
                    Component.translatable("atelier.conversation.name")));
            field.setMaxLength(36);
            field.setValue(text);
            field.setHighlightPos(0);
            field.setResponder(v -> text = v);
            setInitialFocus(field);
            int end = x + w - Panel.INSET;
            addRenderableWidget(
                    Panel.button(end - 116, y + 58, 56, Component.translatable("gui.cancel"), this::onClose).quiet());
            addRenderableWidget(
                    Panel.button(end - 56, y + 58, 56, Component.translatable("gui.done"), this::apply).primary());
        }

        private void apply() {
            if (target.conversations().all().contains(target)) {
                target.title(text);
            }
            onClose();
        }

        @Override
        public boolean keyPressed(KeyEvent event) {
            int key = event.key();
            if (getFocused() instanceof Panel.Field
                    && (key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER)) {
                apply();
                return true;
            }

            return super.keyPressed(event);
        }

        @Override
        protected void paint(GuiGraphicsExtractor g, int mx, int my, float delta) {
            frame(g, x, y, w, 86, opacity);
            g.text(font, title, x + 10, y + 11, tint(Panel.AQUA), false);
            widgets(g, mx, my, delta);
        }
    }
}
