package me.bluefunny.atelier.client.ui;

import java.util.List;
import java.util.function.Consumer;

import net.minecraft.client.gui.navigation.ScreenRectangle;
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

    // Compare every retained pixel with an independent mask, including partial and stacked overlaps.
    private static void checkClips(ScreenRectangle area, List<Window> upper) {
        var clips = Window.visibleParts(area, upper, 0);
        if (clips == null) {
            throw new AssertionError("Missing overlap in test layout");
        }

        var visible = new boolean[area.height()][area.width()];
        for (var clip : clips) {
            int top = clip.top() - area.top();
            int left = clip.left() - area.left();
            for (int y = top; y < top + clip.height(); y++) {
                for (int x = left; x < left + clip.width(); x++) {
                    if (visible[y][x]) {
                        throw new AssertionError("Overlapping fade clips at " + x + ", " + y);
                    }
                    visible[y][x] = true;
                }
            }
        }

        var frames = upper.stream().map(Window::frameBounds).toList();
        int[] corners = {7, 5, 3, 2, 2, 1, 1};
        for (int y = 0; y < area.height(); y++) {
            for (int x = 0; x < area.width(); x++) {
                boolean covered = false;
                for (var frame : frames) {
                    int row = y + area.top() - frame.top();
                    int column = x + area.left() - frame.left();
                    int edge = Math.min(row, frame.height() - 1 - row);
                    if (edge >= 0) {
                        int inset = edge < corners.length ? corners[edge] : 0;
                        if (column >= inset && column < frame.width() - inset) {
                            covered = true;
                            break;
                        }
                    }
                }
                if (covered == visible[y][x]) {
                    throw new AssertionError("Wrong fade mask at " + x + ", " + y);
                }
            }
        }
    }

    public void check(int id) {
        checkClips(list.frameBounds(), List.of(list));
        var frame = list.frameBounds();
        checkClips(new ScreenRectangle(frame.left() - 2, frame.top() - 2, 10, 10), List.of(list));
        checkClips(new ScreenRectangle(0, 0, chat.width, chat.height), List.of(chat, list));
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
