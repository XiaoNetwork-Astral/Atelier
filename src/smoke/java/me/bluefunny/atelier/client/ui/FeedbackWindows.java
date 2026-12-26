package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.function.Consumer;

import net.minecraft.client.gui.screens.Screen;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierSession;

public final class FeedbackWindows {
    private AtelierScreen chat;
    private SelectionScreen list;

    public static void dismissIntro(AtelierSession session) {
        session.workspace().set("intro", true);
        session.workspace().set("tips.off", true);
    }

    public static void through(AtelierSession session, boolean enabled) {
        session.workspace().set("throughBlocks", enabled);
    }

    public void show(Consumer<Screen> show, AtelierSession session) {
        session.workspace().set("tour", true);
        session.workspace().tipStep("regions", 2);
        session.workspace().notices().clear();
        chat = new AtelierScreen(session, session.anchors());
        show.accept(chat);
    }

    public void overlap(Anchors anchors) {
        list = new SelectionScreen(chat, anchors, null);
        chat.open(list);
    }

    public void hide() {
        list.hideForHud();
    }

    public void check(int id) {
        try {
            var entries = SelectionScreen.class.getDeclaredField("entries");
            entries.setAccessible(true);
            var roots = (List<?>) entries.get(list);
            if (roots.stream().noneMatch(a -> a instanceof Anchors.Anchor anchor && anchor.id() == id)) {
                throw new AssertionError("Selection list did not refresh while passive");
            }
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }
}
