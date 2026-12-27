package me.bluefunny.atelier.client.ui;

import java.util.ArrayList;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;

/** Shared actions for the conversation rail and the full list. */
final class ConversationMenu {
    private ConversationMenu() {
    }

    static void show(Window page, AtelierScreen chat, AtelierSession target, double x, double y) {
        var book = target.conversations();
        var labels = new ArrayList<Component>();
        labels.add(Component.translatable("atelier.conversation.rename"));
        var through = book.canBranch(target, null) ? target.branchPoint(null) : null;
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
                    book.remove(target);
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
