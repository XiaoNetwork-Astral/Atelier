package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;

final class ActionFootprintTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static SelectionAccess hide(BlockPos cell) {
        return new SelectionAccess(List.of(BlockBox.of(cell)), List.of());
    }

    @Test
    void completedSparseBuildKeepsReferencesAndDoesNotMaskTheEmptyGap() {
        var origin = new BlockPos(-10, 62, 0);
        var reference = origin.above(6);
        var seen = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 1);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var edits = List.of(new NativeBatch.Edit(origin, seen, stone),
                new NativeBatch.Edit(origin.east(24), seen, stone));
        var action = new BuildAction(UUID.randomUUID(), UUID.randomUUID(), "Lead", "Two posts", 1,
                edits, Map.of(reference, seen));
        var records = new HashMap<String, String>();
        ActionFootprint.save(records, action);
        action.stop("Stopped");
        ActionFootprint.save(records, action);
        assertTrue(hide(reference).privateAction(action));
        assertFalse(hide(origin.east(4)).privateAction(action));
        var id = action.id();
        var summary = ActionReport.summary(action);
        assertTrue(ActionFootprint.readable(records, id, summary, hide(origin.east(4))));
        assertFalse(ActionFootprint.readable(records, id, summary, hide(reference)));
        assertFalse(ActionFootprint.readable(records, id, summary, hide(origin)));
        String writes = "writes/" + id + "/0";
        records.put("footprint/" + id + "/0", records.remove(writes));
        assertTrue(ActionFootprint.readable(records, id, summary, hide(origin.east(4))));
        records.remove("footprint/" + id + "/0");
        assertFalse(ActionFootprint.readable(records, id, summary, hide(origin.east(4))));
    }

    @Test
    void legacyMixedFootprintDoesNotProveThatItsCompanionWasWritten() {
        var id = UUID.randomUUID();
        var origin = new BlockPos(0, 64, 0);
        var partner = origin.east();
        var otherWrite = origin.east(8);
        var bits = new BitSet();
        for (var cell : List.of(origin, partner, otherWrite)) {
            bits.set(SectionPos.sectionRelativePos(cell));
        }
        var records = Map.of("footprint/" + id + "/0",
                SectionPos.asLong(origin) + ":" + Base64.getEncoder().encodeToString(bits.toByteArray()) + "\n",
                "referenceCount/" + id, "0", "references/" + id + "/0", "");
        var receipt = new JsonObject();
        receipt.add("bounds", Values.box(BlockBox.of(origin, otherWrite)));
        receipt.addProperty("planned", 2);
        var partnerOnly = new ProjectRegions.Group(List.of(new ProjectRegions.Root(1, id, BlockBox.of(partner))));
        var firstPair = new ProjectRegions.Group(List.of(new ProjectRegions.Root(2, id, BlockBox.of(origin, partner))));

        assertFalse(ActionFootprint.matches(records, id, partnerOnly, receipt));
        assertTrue(ActionFootprint.matches(records, id, firstPair, receipt));
        assertTrue(ActionFootprint.readable(records, id, receipt, hide(origin.above())));
        assertFalse(ActionFootprint.readable(records, id, receipt, hide(partner)));
        assertFalse(ActionFootprint.readable(records, id, receipt, hide(origin.east(4))));
    }

    @Test
    void readOnlyCanvasPagesAndTerrainSamplesRemainProtectedAfterArchiving() {
        var origin = new BlockPos(0, 64, 0);
        var seen = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 1);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var edits = List.of(new NativeBatch.Edit(origin, seen, stone));
        var action = new BuildAction(UUID.randomUUID(), UUID.randomUUID(), "Lead", "Editor", 1,
                edits, Map.of(origin.below(), seen));
        action.sourceArea(BlockBox.of(origin, origin.east(80)));
        var samples = new SectionCells();
        samples.add(origin.above(8));
        action.observedInputs(samples);
        action.stop("Stopped");

        assertEquals(Set.of(origin.below()), action.referencePositions());
        var records = new HashMap<String, String>();
        ActionFootprint.save(records, action);
        var summary = ActionReport.summary(action);
        for (var read : List.of(origin.east(64), origin.above(8), origin.below())) {
            assertTrue(hide(read).privateAction(action));
            assertFalse(ActionFootprint.readable(records, action.id(), summary, hide(read)));
        }
        assertTrue(ActionFootprint.readable(records, action.id(), summary, hide(origin.above(7))));
    }

    @Test
    void aLegacyReceiptNeedsReliableSourcesAndEveryExcludedPage() {
        var records = new HashMap<String, String>();
        var id = UUID.randomUUID();
        var origin = new BlockPos(0, 67, 0);
        var summary = new JsonObject();
        summary.addProperty("planned", 0);
        summary.addProperty("excludedTotal", 1);
        var away = hide(origin.above());
        assertFalse(ActionFootprint.readable(records, id, summary, away));
        var input = new JsonObject();
        input.add("source", Values.box(BlockBox.of(origin.west())));
        records.put("parameters/" + id, input.toString());
        assertFalse(ActionFootprint.readable(records, id, summary, away));
        records.put("excluded/" + id + "/0", "[{\"at\":[0,67,0]}]");
        assertTrue(ActionFootprint.readable(records, id, summary, away));
        assertFalse(ActionFootprint.readable(records, id, summary, hide(origin)));
        assertFalse(ActionFootprint.readable(records, id, summary, hide(origin.west())));
        input.add("ground", new JsonObject());
        records.put("parameters/" + id, input.toString());
        assertFalse(ActionFootprint.readable(records, id, summary, away));
    }
}
