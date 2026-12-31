package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

class BuildProgressTest {
    private static JsonObject event(int id, String phase, int processed) {
        var change = new JsonObject();
        change.addProperty("personal", true);
        change.addProperty("label", "clear " + id);
        change.addProperty("action", "action-" + id);
        change.addProperty("phase", phase);
        change.addProperty("planned", 100);
        change.addProperty("processed", processed);
        return change;
    }

    @Test
    void previewsAndOtherPlayersDoNotCountAndUpdatesDoNotReorderTheStack() {
        var hud = new BuildProgress();
        hud.receive(event(1, "preview", 0), 0);
        hud.receive(event(2, "queued", 0), 0);
        var other = event(3, "running", 2);
        other.addProperty("personal", false);
        hud.receive(other, 0);
        assertNull(hud.view(3, 0));

        for (int id = 1; id <= 6; id++) {
            hud.receive(event(id, "running", 10), 0);
        }
        hud.receive(event(1, "running", 90), 1);
        var view = hud.view(3, 100_000_000_000L);
        assertEquals(3, view.more());
        assertEquals("clear 6", view.tasks().getFirst().label());
        assertEquals("clear 4", view.tasks().getLast().label());
        hud.receive(event(6, "stopped", 10), 200_000_000_000L);
        var afterStop = hud.view(3, 200_000_000_001L);
        assertEquals(2, afterStop.more());
        assertEquals("clear 5", afterStop.tasks().getFirst().label());
        hud.clear();
        assertNull(hud.view(3, 0));
    }

    @Test
    void barEasesMonotonicallyBetweenReceiptsAndOnlyFinishesOnConfirmation() {
        var hud = new BuildProgress();
        hud.receive(event(1, "running", 0), 0);
        hud.receive(event(1, "running", 50), 50_000_000L);
        var task = hud.view(3, 50_000_000L).tasks().getFirst();
        assertEquals(0, task.fraction(50_000_000L));
        double middle = task.fraction(100_000_000L);
        assertTrue(0 < middle && middle < .5);
        hud.receive(event(1, "running", 100), 100_000_000L);
        assertEquals(middle, task.fraction(100_000_000L), 1e-12);
        assertTrue(task.fraction(400_000_000L) < 1);
        hud.receive(event(1, "complete", 100), 400_000_000L);
        assertEquals(1, task.fraction(610_000_000L));
        assertNull(hud.view(3, 1_500_000_000L));
        hud.receive(event(2, "running", 35), 2_000_000_000L);
        hud.receive(event(2, "conflict", 35), 2_100_000_000L);
        assertEquals(.35, hud.view(3, 2_500_000_000L).tasks().getFirst().fraction(2_500_000_000L));
    }
}
