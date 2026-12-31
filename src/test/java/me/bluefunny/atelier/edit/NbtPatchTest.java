package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.ToolRole;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

final class NbtPatchTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static JsonObject object(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private static NbtPatch patch(String s) {
        return new NbtPatch(object(s));
    }

    private static NbtPatch set(String field, String value) {
        var request = object("{\"set\":[{\"path\":[\"" + field + "\"]}]}");
        request.getAsJsonArray("set").get(0).getAsJsonObject().addProperty("value", value);
        return new NbtPatch(request);
    }

    @Test
    void moreThan64SourcesCanShareOneValidationSample() {
        var state = Blocks.CHEST.defaultBlockState();
        var batch = new NbtBatch();
        batch.bind(ignored -> new CompoundTag());
        var edits = new ArrayList<NativeBatch.Edit>();
        var expectedData = new CompoundTag();
        expectedData.putShort("value", (short) -1);
        expectedData.putString("other", "kept");
        var expected = new BlockImage(state, expectedData);
        for (int i = 0; i < 70; i++) {
            var pos = new BlockPos(i, 64, 0);
            var data = expectedData.copy();
            data.putShort("value", (short) i);
            var before = new BlockImage(state, data);
            var target = batch.apply(pos, state, before, set("value", "-1s"));
            assertEquals(expected, target);
            batch.track(pos, target);
            edits.add(new NativeBatch.Edit(pos, new ObservedBlock(before, 0), target));
        }

        assertEquals(List.of(new NbtBatch.Sample(edits.getFirst().pos(), expected)), batch.resolve(edits).samples());
    }

    private static CompoundTag inventoryWithPayload(byte[] bytes) {
        var custom = new CompoundTag();
        custom.putByteArray("payload", bytes);
        var components = new CompoundTag();
        components.put("minecraft:custom_data", custom);
        var stack = new CompoundTag();
        stack.putByte("Slot", (byte) 0);
        stack.putString("id", "minecraft:stone");
        stack.putInt("count", 1);
        stack.put("components", components);
        var items = new ListTag();
        items.add(stack);
        var tag = new CompoundTag();
        tag.put("Items", items);
        return tag;
    }

    @Test
    void finalProposalCanShareOneLargeConfigurationAcrossMoreThan65536Changes() {
        int changes = 65_537;
        var state = Blocks.BARREL.defaultBlockState();
        var template = inventoryWithPayload(new byte[63_000]);
        var patch = set("CustomName", "'Cargo'");
        var plan = new BuildPlan();
        plan.bindNbtDefaults(ignored -> template);
        var batch = plan.nbtBatch();
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var edits = new ArrayList<NativeBatch.Edit>(changes + 1);
        var first = new BlockPos(0, 64, 0);
        var expectedData = template.copy();
        expectedData.putString("CustomName", "Cargo");
        var expected = new BlockImage(state, expectedData);
        for (int i = 0; i < changes; i++) {
            var pos = new BlockPos(i & 255, 64, i >> 8);
            var target = batch.apply(pos, state, air.image(), patch);
            if (i == changes - 1) {
                // Equal content need not use the same tag instance or biome as the representative.
                target = new BlockImage(target.state(), target.data().copy(), Biomes.PLAINS);
            }
            edits.add(new NativeBatch.Edit(pos, air, batch.track(pos, target)));
        }

        var reverted = first.above();
        var live = new ObservedBlock(expected, 0);
        var transientValue = batch.apply(reverted, state, expected, set("CustomName", "'Intermediate'"));
        batch.track(reverted, transientValue);
        edits.add(new NativeBatch.Edit(reverted, live,
                batch.track(reverted, batch.apply(reverted, state, transientValue, patch))));

        plan.finishNbt(edits);
        assertEquals(List.of(new NbtBatch.Sample(first, expected)), plan.samples());
        assertEquals(changes, plan.netNbtTargets().size());
        assertTrue(plan.netNbtTargets().contains(edits.get(changes - 1).pos()));
        assertFalse(plan.netNbtTargets().contains(reverted));
    }

    @Test
    void finalProposalCanKeepMoreThan16MiBOfDistinctIndividuallyLegalConfigurations() {
        var plan = new BuildPlan();
        var batch = plan.nbtBatch();
        var state = Blocks.BARREL.defaultBlockState();
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var edits = new ArrayList<NativeBatch.Edit>(270);
        var samples = new ArrayList<NbtBatch.Sample>(270);
        for (int i = 0; i < 270; i++) {
            var payload = new byte[63_000];
            payload[0] = (byte) i;
            payload[1] = (byte) (i >> 8);
            var pos = new BlockPos(i, 64, 0);
            var target = new BlockImage(state, inventoryWithPayload(payload));
            edits.add(new NativeBatch.Edit(pos, air, batch.track(pos, target)));
            samples.add(new NbtBatch.Sample(pos, target));
        }

        plan.finishNbt(edits);
        assertEquals(samples, plan.samples());
        assertEquals(edits.size(), plan.netNbtTargets().size());
    }

    @Test
    void collectsDistinctValidationConfigurationsForGrouping() {
        var state = Blocks.CHEST.defaultBlockState();
        var batch = new NbtBatch();
        batch.bind(ignored -> new CompoundTag());
        var before = new ObservedBlock(new BlockImage(state, new CompoundTag()), 0);
        var edits = new ArrayList<NativeBatch.Edit>();
        var samples = new ArrayList<NbtBatch.Sample>();
        for (int i = 0; i < 17; i++) {
            var pos = new BlockPos(i, 64, 0);
            var data = new CompoundTag();
            data.putInt("value", i);
            var expected = new BlockImage(state, data);
            var target = batch.apply(pos, state, before.image(), set("value", Integer.toString(i)));
            assertEquals(expected, target);
            batch.track(pos, target);
            edits.add(new NativeBatch.Edit(pos, before, target));
            samples.add(new NbtBatch.Sample(pos, expected));
        }

        assertEquals(samples, batch.resolve(edits).samples());
    }

    @Test
    void samplesPreservePositionBoundTrialAndInheritedIntents() {
        var state = Blocks.CHEST.defaultBlockState();
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var batch = new NbtBatch();
        var importedPos = new BlockPos(0, 64, 0);
        var trialPos = importedPos.east();
        var secondPos = trialPos.east();
        var importedData = new CompoundTag();
        importedData.putLong("LootTableSeed", 1);
        var imported = new BlockImage(state, importedData);
        batch.inheritVerified(importedPos, imported);
        var changedData = new CompoundTag();
        changedData.putLong("LootTableSeed", 2);
        var trial = new BlockImage(state, changedData);
        batch.track(trialPos, trial);
        batch.track(secondPos, imported);
        batch.inheritVerified(trialPos, trial);

        var guard = new BlockImage(state.setValue(ChestBlock.TYPE, ChestType.LEFT), importedData);
        var edits = List.of(
                new NativeBatch.Edit(importedPos, before, imported.withBiome(Biomes.PLAINS)),
                new NativeBatch.Edit(trialPos, before, trial),
                new NativeBatch.Edit(secondPos, before, imported),
                new NativeBatch.Edit(secondPos.east(), new ObservedBlock(guard, 0), guard),
                new NativeBatch.Edit(secondPos.west(3), new ObservedBlock(imported, 0),
                        imported.withBiome(Biomes.PLAINS)));
        var expected = List.of(new NbtBatch.Sample(trialPos, trial), new NbtBatch.Sample(secondPos, imported));

        var changedState = new BlockImage(state.setValue(ChestBlock.WATERLOGGED, true), importedData);
        assertThrows(IllegalStateException.class,
                () -> batch.resolve(List.of(new NativeBatch.Edit(importedPos, before, changedState))));
        assertThrows(IllegalStateException.class,
                () -> batch.resolve(List.of(new NativeBatch.Edit(trialPos, before, imported))));
        assertThrows(IllegalStateException.class,
                () -> batch.resolve(List.of(new NativeBatch.Edit(trialPos, before, BlockImage.of(state)))));
        assertThrows(IllegalStateException.class,
                () -> batch.resolve(List.of(new NativeBatch.Edit(importedPos.north(), before, imported))));
        assertEquals(expected, batch.resolve(edits).samples());
    }

    @Test
    void samplesTheFinalStateOfConnectedBlockEntities() {
        var state = Blocks.CHEST.defaultBlockState();
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var batch = new NbtBatch();
        var leftPos = new BlockPos(0, 64, 0);
        var rightPos = leftPos.east();
        var singlePos = rightPos.east(2);
        var data = new CompoundTag();
        data.putLong("LootTableSeed", 1);
        var single = new BlockImage(state, data);
        var left = new BlockImage(state.setValue(ChestBlock.TYPE, ChestType.LEFT), data);
        var right = new BlockImage(state.setValue(ChestBlock.TYPE, ChestType.RIGHT), data);
        batch.track(leftPos, single);
        batch.inheritTrial(rightPos, single);
        batch.inheritTrial(singlePos, single);

        var edits = List.of(new NativeBatch.Edit(leftPos, before, left), new NativeBatch.Edit(rightPos, before, right),
                new NativeBatch.Edit(singlePos, before, single));
        assertEquals(List.of(new NbtBatch.Sample(leftPos, left), new NbtBatch.Sample(rightPos, right)),
                batch.resolve(edits).samples());
    }

    @Test
    void literalPathsPreserveTypesAndDoNotMutateTheSource() throws Exception {
        var initial = TagParser.parseTag("{a:{b:8s},list:[{key:0b},{key:1b}],other:7L}");
        var original = initial.copy();
        var edit = patch("""
                {"set":[{"path":["list","0","key"],"value":"2b"},{"path":["a.b"],"value":"1s"},
                {"path":["new","foo:bar"],"value":"[I;1,2,3]"}],"remove":[{"path":["a","b"]}]}
                """);
        var result = edit.apply(initial);
        assertEquals(original, initial);
        assertEquals(TagParser.parseTag(
                "{a:{},'a.b':1s,list:[{key:2b},{key:1b}],other:7L,new:{'foo:bar':[I;1,2,3]}}"), result);
        assertTrue(NbtPatch.retained(result, result.copy()));
        assertFalse(NbtPatch.retained(result, initial));
    }

    @Test
    void removingAListItemChecksTheShiftedContents() throws Exception {
        var edit = patch("""
                {"remove":[{"path":["items","0"]}]}
                """);
        var source = TagParser.parseTag("{items:[5,7]}");
        var result = edit.apply(source);
        assertEquals(TagParser.parseTag("{items:[7]}"), result);
        assertTrue(NbtPatch.retained(result, result));
        assertFalse(NbtPatch.retained(result, source));
    }

    @Test
    void skipsOnlyExplicitlyOptionalMissingRemovals() throws Exception {
        var source = TagParser.parseTag("{gone:1,items:[5],number:3b}");
        var original = source.copy();
        var edit = patch("""
                {"remove":[{"path":["gone"],"ifPresent":true},{"path":["missing","nested"],"ifPresent":true},
                {"path":["items","9"],"ifPresent":true}]}
                """);
        var expected = TagParser.parseTag("{items:[5],number:3b}");
        var result = edit.apply(source);
        assertEquals(expected, result);
        assertEquals(expected, edit.apply(result));

        for (String invalid : List.of("""
                {"remove":[{"path":["missing","nested"]}]}
                """, """
                {"remove":[{"path":["items","9"],"ifPresent":false}]}
                """, """
                {"remove":[{"path":["number","nested"],"ifPresent":true}]}
                """, """
                {"remove":[{"path":["items","append"],"ifPresent":true}]}
                """, """
                {"remove":[{"path":["keepPacked"],"ifPresent":true}]}
                """, """
                {"remove":[{"path":["gone"],"ifPresent":"true"}]}
                """)) {
            assertThrows(IllegalArgumentException.class, () -> patch(invalid).apply(source), invalid);
        }
        assertEquals(original, source);
    }

    @Test
    void insertsByIndexAndAppendsWithoutLosingListOrArrayTypes() throws Exception {
        var source = TagParser.parseTag("{items:[9,10],bytes:[B;]}");
        var original = source.copy();
        var edit = patch("""
                {"remove":[{"path":["items","2"]}],
                "insert":[{"path":["items","1"],"value":"12"},{"path":["items","append"],"value":"13"},
                {"path":["bytes","0"],"value":"7b"}],
                "set":[{"path":["items","1"],"value":"11"}]}
                """);
        assertEquals(TagParser.parseTag("{items:[9,12,13],bytes:[B;7b]}"), edit.apply(source));
        for (String invalid : List.of("""
                {"insert":[{"path":["items","8"],"value":"1"}]}
                """, """
                {"insert":[{"path":["missing","append"],"value":"1"}]}
                """, """
                {"insert":[{"path":["bytes","append"],"value":"256"}]}
                """)) {
            assertThrows(IllegalArgumentException.class, () -> patch(invalid).apply(source), invalid);
        }
        assertEquals(original, source);
    }

    @Test
    void legacyListsRejectMixedTypesWithoutChangingTheirContents() throws Exception {
        var original = TagParser.parseTag("{items:[1,2]}");
        var edit = patch("""
                {"insert":[{"path":["items","append"],"value":"'wrong type'"}]}
                """);
        assertThrows(IllegalArgumentException.class, () -> edit.apply(original));
        assertEquals(TagParser.parseTag("{items:[1,2]}"), original);
        assertThrows(IllegalArgumentException.class, () -> set("items", "[1,'wrong type']"));
    }

    @Test
    void reducesLargeOriginalsButKeepsTheFinalWriteBudget() throws Exception {
        var source = TagParser.parseTag("{kept:2s,keepPacked:1b}");
        source.putByteArray("large", new byte[70_000]);
        var original = source.copy();
        NbtPatch.checkReadable(source);
        assertEquals(original, set("kept", "2s").apply(source));
        assertThrows(IllegalArgumentException.class, () -> set("kept", "3s").apply(source));

        var edit = patch("""
                {"set":[{"path":["kept"],"value":"3s"}],"remove":[{"path":["large"]}]}
                """);
        assertEquals(TagParser.parseTag("{kept:3s,keepPacked:1b}"), edit.apply(source));
        assertEquals(original, source);
    }

    @Test
    void enforcesTheWriteBudgetOnlyOnFinalChangesInAProposal() {
        var pos = new BlockPos(0, 64, 0);
        var state = Blocks.CHEST.defaultBlockState();
        var source = new CompoundTag();
        source.putInt("value", 1);
        source.putByteArray("large", new byte[70_000]);
        var original = new BlockImage(state, source);
        var before = new ObservedBlock(original, 0);
        var batch = new NbtBatch();

        var candidate = batch.apply(pos, state, original, set("value", "2"));
        var changed = source.copy();
        changed.putInt("value", 2);
        assertEquals(new BlockImage(state, changed), candidate);
        batch.track(pos, candidate);
        assertThrows(IllegalArgumentException.class,
                () -> batch.resolve(List.of(new NativeBatch.Edit(pos, before, candidate))));

        var restored = batch.apply(pos, state, candidate, set("value", "1"));
        assertEquals(original, restored);
        batch.track(pos, restored);
        assertEquals(List.of(), batch.resolve(List.of(new NativeBatch.Edit(pos, before, restored))).samples());
    }

    @Test
    void rejectsOverBudgetSourcesAndIntermediateGrowthEvenWhenTheFinalTagWouldFit() {
        var source = new CompoundTag();
        source.putByteArray("large", new byte[1024 * 1024 - 256]);
        var remove = patch("""
                {"remove":[{"path":["large"]}]}
                """);
        assertEquals(new CompoundTag(), remove.apply(source));

        var request = object("""
                {"set":[{"path":["temporary"]}],"remove":[{"path":["large"]},{"path":["temporary"]}]}
                """);
        request.getAsJsonArray("set").get(0).getAsJsonObject().addProperty("value", "[" + "0,".repeat(8000) + "0]");
        var temporary = new NbtPatch(request);
        var smallSource = new CompoundTag();
        smallSource.putInt("large", 1);
        assertEquals(new CompoundTag(), temporary.apply(smallSource));

        var original = source.copy();
        assertThrows(IllegalArgumentException.class, () -> temporary.apply(source));
        assertEquals(original, source);

        source.putByteArray("large", new byte[1024 * 1024]);
        var oversized = source.copy();
        assertThrows(IllegalArgumentException.class, () -> remove.apply(source));
        assertEquals(oversized, source);
    }

    @Test
    void rejectsExcessDepthBeforeALaterRemove() {
        var request = object("""
                {"set":[{"path":["nested"]}],"remove":[{"path":["nested"]}]}
                """);
        request.getAsJsonArray("set").get(0).getAsJsonObject()
                .addProperty("value", "[".repeat(24) + "0" + "]".repeat(24));
        var edit = new NbtPatch(request);
        var source = new CompoundTag();
        assertThrows(IllegalArgumentException.class, () -> edit.apply(source));
        assertEquals(new CompoundTag(), source);
    }

    @Test
    void deniesReservedPathsAndAbusiveDepthOrSize() {
        for (String field : List.of("id", "x", "y", "z", "keepPacked")) {
            assertThrows(IllegalArgumentException.class, () -> set(field, "0"));
        }

        assertThrows(IllegalArgumentException.class, () -> set("v", "[".repeat(10000) + "1" + "]".repeat(10000)));
        assertThrows(IllegalArgumentException.class, () -> set("v", "'a'" + " ".repeat(6) + "suffix"));
        assertThrows(IllegalArgumentException.class, () -> set("v", "x".repeat(32769)));
        assertThrows(IllegalArgumentException.class, () -> set("v", "[I;1,2,"));
        assertThrows(IllegalArgumentException.class, () -> patch("{\"set\":[]}"));
        assertThrows(IllegalArgumentException.class, () -> patch("""
                {"remove":[{"path":["a"]}]}
                """).apply(new CompoundTag()));
    }

    @Test
    void writeBoundaryUsesModifiedUtfAndPreservesTheOriginalOnRejection() throws IOException {
        var original = new CompoundTag();
        original.putInt("kept", 12);
        var unchanged = original.copy();
        var at = new BlockPos(1, 64, 1);
        var state = Blocks.BARREL.defaultBlockState();
        var before = new ObservedBlock(new BlockImage(state, original), 1);

        for (String boundary : List.of("箱".repeat(21845), "𠮷".repeat(10922) + "箱",
                "箱".repeat(21844) + "\0a")) {
            var encoded = new CompoundTag();
            encoded.putString("value", boundary);
            NbtPatch.check(encoded);
            var output = new ByteArrayOutputStream();
            NbtIo.writeCompressed(encoded, output);
            assertEquals(encoded, NbtIo.readCompressed(new ByteArrayInputStream(output.toByteArray()),
                    NbtAccounter.create(1024 * 1024)));
            encoded.putString("value", boundary + "a");
            assertThrows(IllegalArgumentException.class, () -> NbtPatch.check(encoded));
            encoded.remove("value");
            encoded.putString(boundary, "small");
            NbtPatch.check(encoded);
            encoded.remove(boundary);
            encoded.putString(boundary + "a", "small");
            assertThrows(IllegalArgumentException.class, () -> NbtPatch.check(encoded));
        }

        var batch = new NbtBatch();
        var overlong = set("CustomName", "'" + "箱".repeat(22000) + "'");
        var target = batch.track(at, batch.apply(at, state, before.image(), overlong));
        var edit = new NativeBatch.Edit(at, before, target);
        var failure = assertThrows(IllegalArgumentException.class, () -> batch.resolve(List.of(edit)));
        assertTrue(failure.getMessage().contains("65535-byte"), failure.getMessage());
        assertThrows(IllegalArgumentException.class, () -> overlong.apply(original));
        assertEquals(unchanged, original);
        var valid = batch.track(at, batch.apply(at, state, before.image(), set("CustomName", "'Cargo'")));
        assertEquals(List.of(new NbtBatch.Sample(at, valid)),
                batch.resolve(List.of(new NativeBatch.Edit(at, before, valid))).samples());
    }

    @Test
    void recoveredUndoRetainsTheExactBoundaryImage() throws IOException {
        var at = new BlockPos(1, 64, 1);
        var owner = UUID.randomUUID();
        var world = UUID.randomUUID();
        var actionId = UUID.randomUUID();
        String agent = "Builder@" + UUID.randomUUID();
        var state = Blocks.BARREL.defaultBlockState();
        var original = new CompoundTag();
        original.putString("CustomName", "Original");
        var before = new ObservedBlock(new BlockImage(state, original), 1);
        var target = new BlockImage(state, set("CustomName", "'" + "箱".repeat(21845) + "'").apply(original));
        var after = new ObservedBlock(target, 2);
        var edit = new NativeBatch.Edit(at, before, target);
        var action = new BuildAction(actionId, owner, agent, "Boundary name", 1, List.of(edit), Map.of());
        action.requireNbt(player -> Decision.ALLOWED, action.targetsFrom(0));
        TestReceipts.confirm(action, after.revision());

        var records = new HashMap<String, String>();
        try (var journal = new UndoJournal(world, action)) {
            journal.append(action);
            journal.finish(records, action, null, null);
        }

        var loaded = new BuildAction(actionId, owner, agent, "Boundary name", 1, List.of(), Map.of());
        var receipt = new UndoJournal.Receipt(loaded, action.phase(), action.reason(), 1, after.revision());
        try (var storage = new HistoryStorage()) {
            var history = new BuildHistory(owner, storage);
            try (var recovery = new UndoJournal.Recovery(records, world, after.revision(), history,
                    new UndoJournal.Approvals(records), receipt, ignored -> state, player -> Decision.ALLOWED)) {
                while (recovery.advance()) {
                    assertFalse(history.recoverable(actionId));
                }
            }
            var undo = history.inverse(UUID.randomUUID(), actionId, false, BlockBox.of(at), agent);
            var inverse = undo.edits().getFirst();
            assertEquals(after, inverse.before());
            assertEquals(before.image(), inverse.target());
        }
    }

    @Test
    void rejectsNonStringSnbt() {
        assertThrows(IllegalArgumentException.class, () -> patch("""
                {"set":[{"path":["a"],"value":1}]}
                """));
    }

    @Test
    void rejectsLossyNumericArrayCasts() throws Exception {
        var edit = patch("""
                {"set":[{"path":["values","0"],"value":"256"}]}
                """);
        var data = TagParser.parseTag("{values:[B;1b]}");
        assertThrows(IllegalArgumentException.class, () -> edit.apply(data));
        assertFalse(NbtPatch.retained(data, TagParser.parseTag("{values:[B;]}")));
    }

    @Test
    void firstDecodeMustKeepUntouchedSiblingsAndNestedFields() throws Exception {
        var contents = TagParser.parseTag(
                "{CustomName:'Old',Items:[{Slot:7b,id:'minecraft:diamond',count:5}],other:{number:1s}}");
        var edited = set("CustomName", "'Cargo'").apply(contents);
        assertTrue(NbtPatch.retained(edited, edited.copy()));
        for (String invalid : List.of("{CustomName:'Cargo',other:{number:1s}}",
                "{CustomName:'Cargo',Items:[{Slot:7b,id:'minecraft:diamond'}],other:{number:1s}}",
                "{CustomName:'Cargo',Items:[{Slot:7b,id:'minecraft:diamond',count:5}],other:{number:1}}",
                "{CustomName:'Cargo',Items:[{Slot:7b,id:'minecraft:diamond',count:5}],other:{number:1s},newKey:1}")) {
            assertFalse(NbtPatch.retained(edited, TagParser.parseTag(invalid)), invalid);
        }
    }

    @Test
    void runningDataMayRegainOnlyTheExactStartupFields() throws Exception {
        var input = TagParser.parseTag("{init:1b,speed:42}");
        var saved = TagParser.parseTag("{speed:42,progress:{elapsed:60L}}");
        var reloaded = TagParser.parseTag("{init:1b,speed:42,progress:{elapsed:60L}}");
        assertTrue(NbtPatch.preservesRunningData(input, saved, reloaded));
        assertTrue(NbtPatch.preservesRunningData(input, saved, saved.copy()));

        for (String invalid : List.of("{speed:42}", "{speed:41,progress:{elapsed:60L}}",
                "{speed:42,progress:{elapsed:60}}", "{speed:42,progress:{elapsed:60L},init:1}",
                "{speed:42,progress:{elapsed:60L},newKey:1b}")) {
            assertFalse(NbtPatch.preservesRunningData(input, saved, TagParser.parseTag(invalid)), invalid);
        }
    }

    @Test
    void validatesRolesAndExactFieldPlacement() {
        assertTrue(ToolRole.OBSERVER.allows("atelier_nbt", "diff"));
        assertFalse(ToolRole.OBSERVER.allows("atelier_nbt", "simulate"));
        assertFalse(ToolRole.OBSERVER.allows("atelier_nbt", "patch"));
        assertTrue(ToolRole.BUILDER.allows("atelier_nbt", "patch"));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_nbt", object("""
                {"op":"read","at":[1,2,3],"nbt":{}}
                """)));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_nbt", object("""
                {"op":"simulate","at":[1,2,3],"block":"chest","nbt":{}}
                """)));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_scratch", object("""
                {"op":"allocate","chunks":[1,2],"preset":"small"}
                """)));
        ToolCatalog.expandOptions("atelier_scratch", object("{\"op\":\"allocate\",\"preset\":\"huge\"}"));
    }
}
