package me.bluefunny.atelier.client.ui;

import java.util.UUID;

import org.lwjgl.glfw.GLFW;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;

public final class PeerOutlineUiProbe {
    private PeerOutlineUiProbe() {
    }

    public static void verify(UUID owner, UUID key) {
        var client = Minecraft.getInstance();
        var peers = AtelierClient.outlines();
        var entries = peers.entries();
        var outline = entries.stream().filter(a -> a.owner().equals(owner) && a.key().equals(key)).findFirst()
                .orElseThrow(() -> new AssertionError("Missing observer outline before opening the UI"));
        int index = entries.indexOf(outline);
        boolean original = peers.shown(outline);
        require(client.screen == null, "Open world required for the outline controls probe");
        var selection = new SelectionScreen(null, AtelierClient.session().anchors(), null);
        client.setScreen(selection);
        try {
            var list = open(client, selection);
            var toggle = row(list, index);
            if (original) {
                press(list, toggle, PeerOutlineScreen.HIDE);
            }
            require(!peers.shown(outline) && labelled(toggle, PeerOutlineScreen.SHOW),
                    "The visibility control did not hide the observer's outline");

            list.dismiss(false);
            require(client.screen == selection, "Closing the read-only list did not return to Selections");
            list = open(client, selection);
            toggle = row(list, index);
            press(list, toggle, PeerOutlineScreen.SHOW);
            require(peers.shown(outline) && labelled(toggle, PeerOutlineScreen.HIDE),
                    "The hidden outline could not be found and restored from a reopened list");
            require(peers.entries().equals(entries), "Changing visibility mutated the shared outline roster");
            checkWithdrawal(client, list, toggle, index);
        } finally {
            peers.shown(outline, original);
            if (client.screen instanceof PeerOutlineScreen list) {
                list.dismiss(false);
            }
            selection.dismiss(false);
        }
    }

    private static void checkWithdrawal(Minecraft client, PeerOutlineScreen list, AbstractWidget toggle, int index) {
        list.setFocused(toggle);
        int x = toggle.getX() + toggle.getWidth() / 2;
        int y = toggle.getY() + toggle.getHeight() / 2;
        paint(client, list, x, y);
        require(toggle.isHovered(), "The live row did not expose its hover control");
        paint(client, list, -1, -1);
        require(!toggle.isHovered(), "Could not reset hover before checking a withdrawn roster");

        var player = client.player;
        client.player = null;
        try {
            require(AtelierClient.outlines().entries().isEmpty(), "The roster was not invalidated");
            // Draw immediately, without giving the screen an intervening tick or input event.
            paint(client, list, x, y);
            require(!toggle.isHovered() && !list.children().contains(toggle) && list.getFocused() != toggle,
                    "The withdrawn row still displayed a control or could disclose its tooltip");
            require(!list.keyPressed(GLFW.GLFW_KEY_PAGE_DOWN, 0, 0), "The withdrawn roster retained a stale page");
        } finally {
            client.player = player;
        }

        paint(client, list, -1, -1);
        press(list, row(list, index), PeerOutlineScreen.HIDE);
    }

    private static void paint(Minecraft client, PeerOutlineScreen list, int x, int y) {
        list.paint(new GuiGraphics(client, client.renderBuffers().bufferSource()), x, y, 0);
    }

    private static PeerOutlineScreen open(Minecraft client, SelectionScreen selection) {
        selection.resize(client, 200, 150);
        selection.resumeWindow();
        var entry = selection.children().stream().filter(AbstractWidget.class::isInstance)
                .map(AbstractWidget.class::cast).filter(w -> w.active && labelled(w, PeerOutlineScreen.TITLE))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing Other Players on the regular Selections page"));
        inside(selection, entry);
        int x = entry.getX() + entry.getWidth() / 2;
        int y = entry.getY() + entry.getHeight() / 2;
        require(selection.mouseClicked(x, y, GLFW.GLFW_MOUSE_BUTTON_LEFT),
                "Opening Other Players did not accept a click");
        selection.mouseReleased(x, y, GLFW.GLFW_MOUSE_BUTTON_LEFT);
        require(client.screen instanceof PeerOutlineScreen, "Other Players did not open the read-only outlines list");
        var list = (PeerOutlineScreen) client.screen;
        // Force clipping so the hover tooltip includes the complete row.
        list.resize(client, 112, 150);
        list.resumeWindow();
        return list;
    }

    private static AbstractWidget row(PeerOutlineScreen list, int index) {
        while (true) {
            var toggles = list.children().stream().filter(AbstractWidget.class::isInstance)
                    .map(AbstractWidget.class::cast).filter(w -> w.visible && w.active
                            && (labelled(w, PeerOutlineScreen.SHOW) || labelled(w, PeerOutlineScreen.HIDE)))
                    .toList();
            require(!toggles.isEmpty(), "No visibility rows on a populated outline page");
            if (index < toggles.size()) {
                var target = toggles.get(index);
                inside(list, target);
                return target;
            }
            index -= toggles.size();
            require(list.keyPressed(GLFW.GLFW_KEY_PAGE_DOWN, 0, 0), "Could not page to the requested outline");
        }
    }

    private static void press(PeerOutlineScreen list, AbstractWidget widget, String action) {
        require(labelled(widget, action), "Unexpected outline row action: " + widget.getMessage().getString());
        list.setFocused(widget);
        require(list.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0), "Visibility control ignored keyboard activation");
    }

    private static void inside(Window screen, AbstractWidget widget) {
        var frame = screen.frameBounds();
        require(widget.getX() >= frame.left() && widget.getX() + widget.getWidth() <= frame.right()
                && widget.getY() >= frame.top() && widget.getY() + widget.getHeight() <= frame.bottom(),
                "Outline control overflowed the narrow layout: " + widget.getMessage().getString());
    }

    private static boolean labelled(AbstractWidget widget, String key) {
        return widget.getMessage().equals(Component.translatable(key));
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
