package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

final class HistoryAreasTest {
    private static final String WORLD = "minecraft:overworld";

    private static boolean hidden(BlockBox box) {
        return box.contains(new BlockPos(4, 70, 0));
    }

    private static JsonObject object(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static boolean readable(JsonObject selection) {
        return HistoryAreas.snapshot(selection, WORLD, HistoryAreasTest::hidden);
    }

    @Test
    void anUnrelatedRestrictionLeavesOnlyTheCorrectSubmittedMessageReadable() {
        var log = new CodexTranscript();
        var west = object("""
                {"dimension":"minecraft:overworld","points":[{"from":[1,70,0]}],"position":[0,70,0]}
                """);
        var east = west.deepCopy();
        east.add("pointSpan", object("""
                {"from":[1,70,0],"to":[2,70,0],"survey":{"from":[0,68,0],"to":[6,74,1]}}
                """));
        log.submit("west", new Mailbox.Message(1, "first", west));
        log.acceptSubmission("west");
        log.submit("east", new Mailbox.Message(2, "second", east));
        log.acceptSubmission("east");
        var context = new JsonObject();
        log.addSelections(context, null, HistoryAreasTest::readable);
        assertFalse(context.has("submitted"));
        assertEquals(1, context.getAsJsonArray("submittedMessages").size());
        log.addSelections(context, "east", HistoryAreasTest::readable);
        assertFalse(context.has("submitted"));
        log.addSelections(context, "west", HistoryAreasTest::readable);
        assertEquals("west", context.getAsJsonObject("submitted").get("clientUserMessageId").getAsString());
        assertFalse(HistoryAreas.snapshot(west, "minecraft:the_end", HistoryAreasTest::hidden));
        assertFalse(readable(object("{}")));
    }

    @Test
    void feedbackAndSelectorsCheckEveryPointAndAreaWithoutTreatingDeltasAsPositions() {
        var args = object("""
                {"protect":[{"positions":[[1,70,0],[8,70,0]]}],"delta":[4,70,0]}
                """);
        assertTrue(HistoryAreas.readable(args, HistoryAreasTest::hidden));
        args.add("placements", JsonParser.parseString("""
                [{"requested":[4,70,0],"actual":[4,72,0]}]
                """));
        assertFalse(HistoryAreas.readable(args, HistoryAreasTest::hidden));
        args.remove("placements");
        args.add("projectProtection", object("""
                {"entries":[{"area":{"from":[2,70,0],"to":[5,70,0]}}]}
                """));
        assertFalse(HistoryAreas.readable(args, HistoryAreasTest::hidden));
        assertFalse(HistoryAreas.readable(object("{\"unknown\":[2,3,4]}"), HistoryAreasTest::hidden));
    }
}
