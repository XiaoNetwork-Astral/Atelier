package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskPlanTest {
    private static void set(TaskPlan plan, String steps) {
        set(plan, steps, false);
    }

    private static void set(TaskPlan plan, String steps, boolean untrackedConstruction) {
        plan.update(JsonParser.parseString("{'op':'set','steps':[" + steps + "]}").getAsJsonObject(),
                untrackedConstruction);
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
        assertEquals("stage", plan.describe(true).getAsJsonObject("verified").get("a").getAsString());

        var copy = new TaskPlan();
        copy.restore(plan.steps());
        assertFalse(copy.running());
        assertEquals("b", copy.active());
        set(copy, b + "," + a);
        assertTrue(copy.running());
        copy.begin("next");
        copy.pause("cancelled");
        assertFalse(copy.verified("next"));
        assertThrows(IllegalStateException.class, () -> set(copy, b.replace("}", ",'done':true}")));
        set(copy, b);
        copy.begin("replacement");
        assertFalse(copy.verified("next"));
        assertTrue(copy.verified("replacement"));
        assertTrue(plan.running());
    }

    @Test
    void restoringAnInterruptedPlanKeepsItsGuardButNotTheOldStage(@TempDir Path directory) throws IOException {
        var plan = new TaskPlan();
        String step = "{'id':'roof','title':'Roof'}";
        String done = "{'id':'roof','title':'Roof','done':true}";
        set(plan, step);
        plan.begin("original-stage");
        plan.pause("cancelled");

        var player = UUID.randomUUID();
        var store = new ConversationStore(directory, player, "save:fixture");
        store.read();
        var chat = new ConversationStore.Chat(1, null, "", "", "", "", null, "", List.of(), player,
                true, "", plan.steps(), false, null, plan.unverified());
        store.write(List.of(new ConversationStore.Page("MCP", 0, List.of(chat))));

        var archived = new ConversationStore(directory, player, "save:fixture").read().getFirst().chats().getFirst();
        var restored = new TaskPlan();
        restored.restore(archived.steps(), archived.unverified());
        assertFalse(restored.running());
        assertFalse(restored.awaitingVerification());
        assertFalse(restored.verified("original-stage"));
        assertThrows(IllegalStateException.class, () -> set(restored, done));
        set(restored, "");
        assertThrows(IllegalStateException.class, () -> set(restored, done));
        set(restored, step);
        restored.begin("new-stage");
        assertTrue(restored.verified("new-stage"));
        assertEquals(1, restored.completed());
    }

    @Test
    void verifiedReceiptsStaySeparateWhenWritingBackSteps() {
        var plan = new TaskPlan();
        set(plan, "{'id':'foundation','title':'Foundation'},{'id':'roof','title':'Roof'}");
        plan.begin("foundation-stage");
        assertTrue(plan.verified("foundation-stage"));

        var get = JsonParser.parseString("{'op':'get'}").getAsJsonObject();
        var schedule = plan.update(get, false);
        assertEquals("foundation-stage", schedule.getAsJsonObject("verified").get("foundation").getAsString());
        var set = JsonParser.parseString("{'op':'set','steps':" + schedule.getAsJsonArray("steps") + "}")
                .getAsJsonObject();
        long revision = plan.revision();
        plan.update(set, false);
        assertEquals(revision, plan.revision());
        assertEquals(schedule, plan.update(get, false));
        set.add("verified", schedule.get("verified"));
        assertThrows(IllegalArgumentException.class, () -> plan.update(set, false));
    }

    @Test
    void unfinishedStepsCanBePreparedWithoutClaimingUntrackedWork() {
        var plan = new TaskPlan();
        plan.begin("untracked-stage");
        set(plan, "{'id':'walls','title':'Walls'}", true);
        assertEquals("walls", plan.active());
        plan.begin("untracked-stage");
        assertFalse(plan.awaitingVerification());
        assertThrows(IllegalStateException.class,
                () -> set(plan, "{'id':'walls','title':'Walls','done':true}", true));
        assertFalse(plan.verified("untracked-stage"));
        assertEquals(0, plan.completed());

        plan.begin("tracked-stage");
        assertTrue(plan.verified("tracked-stage"));
        assertEquals(1, plan.completed());
        set(plan, "{'id':'walls','title':'Walls'},{'id':'roof','title':'Roof'}");
        plan.begin("tracked-stage");
        assertFalse(plan.verified("tracked-stage"));
        assertEquals("roof", plan.active());
    }

    @Test
    void pagesShowTheSameScheduleAndCanResumeWithUnfinishedSteps() {
        var plan = new TaskPlan();
        var args = JsonParser.parseString("{'op':'set','steps':[]}").getAsJsonObject();
        var steps = args.getAsJsonArray("steps");
        for (int i = 0; i < 40; i++) {
            steps.add(JsonParser.parseString("{'id':'step" + i + "','title':'Wall'}"));
        }
        plan.update(args, false);
        plan.begin("wall");
        assertTrue(plan.verified("wall"));

        var first = plan.update(JsonParser.parseString("{'op':'get'}").getAsJsonObject(), false);
        assertEquals(40, first.get("total").getAsInt());
        assertEquals("step0", first.getAsJsonArray("steps").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("wall", first.getAsJsonObject("verified").get("step0").getAsString());
        var rest = plan.update(JsonParser.parseString("{'op':'get','offset':" + first.get("nextOffset") + "}")
                .getAsJsonObject(), false);
        assertEquals("step1", rest.get("current").getAsString());
        assertEquals("step32", rest.getAsJsonArray("steps").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("step39", rest.getAsJsonArray("steps").get(7).getAsJsonObject().get("id").getAsString());
        assertNull(rest.get("nextOffset"));
        assertNull(rest.get("verified"));

        steps.remove(0);
        steps.add(JsonParser.parseString("{'id':'next','title':'Gate'}"));
        plan.update(args, false);
        plan.begin("wall-next");
        assertEquals("step1", plan.active());
        assertEquals(0, plan.completed());
    }
}
