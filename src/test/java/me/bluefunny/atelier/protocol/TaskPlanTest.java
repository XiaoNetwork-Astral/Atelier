package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

class TaskPlanTest {
    private static void set(TaskPlan plan, String steps) {
        plan.update(JsonParser.parseString("{'op':'set','steps':[" + steps + "]}").getAsJsonObject());
    }

    @Test
    void onlyLiveReceiptCanAdvanceTheBoundStepOnce() {
        var plan = new TaskPlan();
        String a = "{'id':'a','title':'外墙'}";
        String b = "{'id':'b','title':'入口'}";
        set(plan, a + "," + b);
        plan.begin("stage");
        plan.begin("stage");
        assertThrows(IllegalStateException.class, () -> set(plan, b));
        assertThrows(IllegalStateException.class, () -> set(plan, a.replace("}", ",'done':true}")));
        assertThrows(IllegalArgumentException.class, () -> set(plan, a + "," + a));
        assertThrows(IllegalStateException.class, () -> plan.begin("another"));
        set(plan, b + ",{'id':'a','title':'内外墙'},{'id':'c','title':'屋顶'}");
        assertEquals("a", plan.active());
        assertFalse(plan.verified("old"));
        assertTrue(plan.verified("stage"));
        assertFalse(plan.verified("stage"));
        assertEquals("b", plan.active());
        assertEquals(1, plan.completed());
        assertTrue(plan.describe(true).toString().contains("stage"));

        var copy = new TaskPlan();
        copy.restore(plan.steps());
        assertFalse(copy.running());
        assertEquals("b", copy.active());
        set(copy, b + "," + a);
        assertTrue(copy.running());
        copy.begin("next");
        copy.pause("cancelled");
        assertFalse(copy.verified("next"));
        assertTrue(plan.running());
    }
}
