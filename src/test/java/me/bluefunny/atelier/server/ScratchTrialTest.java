package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.protocol.PonderData;

final class ScratchTrialTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static ScratchTrial unmountedTrial() {
        var owner = new ScratchTrial.Owner(UUID.randomUUID(), "transfer-test");
        return new ScratchTrial(owner, null, new BlockPos(8, 8, 8), 0, 12000);
    }

    private static ScratchTrial assignedTrial() {
        var trial = unmountedTrial();
        trial.base = new BlockPos(2080, 64, 2080);
        return trial;
    }

    private static JsonObject ponderAction(String action) {
        var args = new JsonObject();
        args.addProperty("op", "ponder");
        args.addProperty("action", action);
        return args;
    }

    private static JsonObject lesson(String secondState, BlockPos secondPos) {
        var args = ponderAction("load");
        args.addProperty("item", "minecraft:oak_button");
        var palette = new JsonArray();
        palette.add("minecraft:stone");
        palette.add(secondState);
        var frames = new JsonArray();
        var first = new JsonArray();
        first.add(PonderData.pack(BlockPos.ZERO, 0));
        frames.add(first);
        var second = new JsonArray();
        second.add(PonderData.pack(secondPos, 1));
        frames.add(second);
        var data = new JsonObject();
        data.add("palette", palette);
        data.add("frames", frames);
        args.add("lesson", data);
        return args;
    }

    private static BlockState parseLessonState(String specification) {
        var blocks = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY)
                .lookupOrThrow(Registries.BLOCK);
        try {
            return BlockStateParser.parseForBlock(blocks, specification, false).blockState();
        } catch (CommandSyntaxException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    @Test
    void ponderNavigationReplacesAnEditableDraftAndCancelsItsPendingRun() throws ReflectiveOperationException {
        var trial = assignedTrial();
        trial.consumeReset();
        var overloads = ScratchTrial.class.getDeclaredField("overloads");
        overloads.setAccessible(true);
        overloads.setInt(trial, 2);

        var button = Blocks.OAK_BUTTON.defaultBlockState().setValue(BlockStateProperties.POWERED, true);
        var secondPos = BlockPos.ZERO.east();
        trial.ponder(lesson(BlockStateParser.serialize(button), secondPos), ScratchTrialTest::parseLessonState);
        assertEquals("model", trial.freezeReason());
        assertThrows(IllegalStateException.class, () -> trial.checkOperation("run"));
        trial.modelFreeze(false);
        trial.checkOperation("write");
        trial.requireIdle();
        var tag = new CompoundTag();
        tag.putString("CustomName", "Old draft contents");
        var original = new BlockImage(Blocks.BARREL.defaultBlockState(), tag);
        var edit = trial.new Edit();
        edit.importCell(BlockPos.ZERO, new ScratchTrial.Source(Level.OVERWORLD, BlockPos.ZERO, original, original),
                false);
        edit.publish();
        assertTrue(trial.hasProtectedData());

        trial.checkOperation("run");
        var pending = trial.start(new JsonObject(), () -> {
            throw new AssertionError("The replaced run must not publish an old frame");
        });
        var absolute = trial.base.offset(secondPos);
        trial.queue.schedule(new ScheduledTick<>(button.getBlock(), absolute, 12, TickPriority.NORMAL, 0), 12);
        var completion = pending.handle((reply, failure) -> {
            assertFalse(trial.running());
            assertEquals(button, trial.visible().get(secondPos));
            return failure;
        });
        trial.ponder(ponderAction("next"), ScratchTrialTest::parseLessonState);

        assertTrue(completion.join() instanceof IllegalStateException);
        assertFalse(trial.queue.contains(absolute, button.getBlock()));
        assertFalse(trial.hasProtectedData());
        assertTrue(trial.sources.isEmpty());
        assertTrue(trial.data.isEmpty());
        assertEquals("not_run", trial.resultState());
        assertNull(trial.visible().get(BlockPos.ZERO));
        assertEquals("model", trial.freezeReason());
        var status = trial.info();
        var details = status.getAsJsonObject("ponder");
        assertEquals("minecraft:oak_button", details.get("item").getAsString());
        assertEquals(1, details.get("scene").getAsInt());
        assertEquals(2, details.get("step").getAsInt());
        assertEquals(2, details.get("steps").getAsInt());

        assertThrows(IllegalArgumentException.class, () -> trial.ponder(ponderAction("next"),
                ScratchTrialTest::parseLessonState));
        trial.ponder(ponderAction("previous"), ScratchTrialTest::parseLessonState);
        assertEquals(Blocks.STONE.defaultBlockState(), trial.visible().get(BlockPos.ZERO));
        var jump = ponderAction("jump");
        jump.addProperty("step", 2);
        trial.ponder(jump, ScratchTrialTest::parseLessonState);
        assertEquals(button, trial.visible().get(secondPos));
        trial.modelFreeze(false);
        var customized = trial.new Edit();
        customized.put(secondPos, button.setValue(BlockStateProperties.POWERED, false), null);
        customized.put(BlockPos.ZERO, Blocks.DIRT.defaultBlockState(), null);
        customized.publish();

        trial.ponder(ponderAction("reset"), ScratchTrialTest::parseLessonState);
        assertEquals("model", trial.freezeReason());
        assertEquals(button, trial.visible().get(secondPos));
        assertNull(trial.visible().get(BlockPos.ZERO));
        var reset = trial.info();
        assertEquals(2, reset.getAsJsonObject("ponder").get("step").getAsInt());
        assertEquals(2, reset.get("overloads").getAsInt());
        trial.modelFreeze(false);
        assertThrows(IllegalStateException.class, () -> trial.checkOperation("reset"));
        trial.checkOperation("write");
        trial.checkOperation("run");
        trial.requireIdle();
    }

    @Test
    void invalidUnselectedFramesLeaveTheOldRunAndDesignIntact() {
        var trial = assignedTrial();
        var edit = trial.new Edit();
        edit.put(BlockPos.ZERO, Blocks.DIRT.defaultBlockState(), null);
        edit.publish();
        var pending = trial.start(new JsonObject(), () -> {
            throw new AssertionError("Invalid lessons must not interrupt a running draft");
        });
        var version = trial.destroyVersion();

        for (var args : new JsonObject[]{
                lesson("minecraft:oak_button[powered=invalid]", BlockPos.ZERO.east()),
                lesson("minecraft:oak_button", BlockPos.ZERO.east()),
                lesson("minecraft:air", BlockPos.ZERO.east()),
                lesson("minecraft:glass", new BlockPos(8, 0, 0))
        }) {
            assertThrows(IllegalArgumentException.class, () -> trial.ponder(args, ScratchTrialTest::parseLessonState));
        }
        assertEquals(version, trial.destroyVersion());
        assertFalse(pending.isDone());
        assertFalse(trial.paused());
        assertEquals(Blocks.DIRT.defaultBlockState(), trial.visible().get(BlockPos.ZERO));
        assertFalse(trial.info().has("ponder"));
    }

    @Test
    void ponderCannotBypassTransferExpiryOrManualHolds() throws ReflectiveOperationException {
        var trial = assignedTrial();
        var load = lesson("minecraft:glass", BlockPos.ZERO.east());
        var transfer = new CompletableFuture<JsonObject>();
        trial.transfer(stopped -> transfer);
        assertThrows(IllegalStateException.class, () -> trial.ponder(load, ScratchTrialTest::parseLessonState));
        assertTrue(trial.transferring());
        transfer.complete(new JsonObject());

        for (var action : new String[]{"list", "inspect", "unknown"}) {
            var args = ponderAction(action);
            assertTrue(ScratchSpace.local(args));
            assertThrows(IllegalArgumentException.class, () -> trial.ponder(args, ScratchTrialTest::parseLessonState));
        }

        trial.ponder(load, ScratchTrialTest::parseLessonState);
        var navigate = ponderAction("next");
        trial.expire(12000);
        assertThrows(IllegalStateException.class, () -> trial.ponder(navigate, ScratchTrialTest::parseLessonState));
        trial.renew(24000);
        trial.freeze(false);
        assertThrows(IllegalStateException.class, () -> trial.ponder(navigate, ScratchTrialTest::parseLessonState));
        trial.freeze(true);
        assertThrows(IllegalStateException.class, () -> trial.ponder(navigate, ScratchTrialTest::parseLessonState));
        trial.revokeAccess();
        assertThrows(IllegalStateException.class, () -> trial.ponder(navigate, ScratchTrialTest::parseLessonState));
        assertEquals("permissions_changed", trial.freezeReason());
        trial.resume();

        var overloads = ScratchTrial.class.getDeclaredField("overloads");
        overloads.setAccessible(true);
        overloads.setInt(trial, 3);
        assertEquals("reset_required", trial.freezeReason());
        assertThrows(IllegalStateException.class, () -> trial.ponder(navigate, ScratchTrialTest::parseLessonState));
        trial.consumeReset();
        overloads.setInt(trial, 3);
        assertEquals("inspection", trial.freezeReason());
        assertThrows(IllegalStateException.class, () -> trial.ponder(navigate, ScratchTrialTest::parseLessonState));
        assertEquals(1, trial.info().getAsJsonObject("ponder").get("step").getAsInt());
    }

    @Test
    void queuedLeaseExpiresOnceAndRenewalCannotRemoveAnotherFreeze() {
        var trial = unmountedTrial();
        trial.modelFreeze(true);
        trial.expire(11999);
        assertFalse(trial.expired());
        assertEquals("model", trial.freezeReason());
        trial.expire(12000);
        assertEquals("expired", trial.freezeReason());
        assertEquals("model", trial.trialHold());
        var generation = trial.destroyVersion();
        trial.expire(12001);
        assertEquals(generation, trial.destroyVersion());
        assertThrows(IllegalStateException.class, () -> trial.modelFreeze(false));
        trial.renew(24007);
        assertEquals("model", trial.freezeReason());
        assertThrows(IllegalStateException.class, () -> trial.renew(99999));
        trial.modelFreeze(false);
        trial.expire(24006);
        assertFalse(trial.paused());
        trial.freeze(true);
        trial.expire(24007);
        assertTrue(trial.expired());
        trial.renew(36015);
        assertEquals("administrator", trial.freezeReason());
        assertThrows(IllegalStateException.class, () -> trial.modelFreeze(false));
        assertThrows(IllegalStateException.class, () -> trial.checkResume(false));
        assertTrue(trial.paused());
        var info = trial.info();
        assertFalse(info.has("leaseTicks"));
        assertTrue(info.get("queued").getAsBoolean());
        assertEquals("frozen", info.get("state").getAsString());
    }

    @Test
    void expiredTransferCannotPublishIntoARenewedLease() {
        var trial = unmountedTrial();
        var delayed = new CompletableFuture<JsonObject>();
        var reply = trial.transfer(cancelled -> delayed.thenApply(data -> {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Transfer cancelled");
            }
            return data;
        }));
        trial.expire(12000);
        assertThrows(IllegalStateException.class, () -> trial.checkOperation("write"));
        trial.renew(24000);
        delayed.complete(new JsonObject());
        assertTrue(reply.isCompletedExceptionally());
        assertFalse(trial.transferring());
        assertFalse(trial.paused());
    }

    @Test
    void aDesignChangedAfterDeletionReviewInvalidatesConsentButAnEmptyEditDoesNot() {
        var trial = unmountedTrial();
        var consent = trial.destroyVersion();
        var edit = trial.new Edit();
        edit.put(BlockPos.ZERO, Blocks.STONE.defaultBlockState(), null);
        edit.publish();
        assertTrue(trial.destroyVersion() > consent);
        var refreshed = trial.destroyVersion();
        var unchanged = trial.new Edit();
        unchanged.put(BlockPos.ZERO, Blocks.STONE.defaultBlockState(), null);
        unchanged.publish();
        assertEquals(refreshed, trial.destroyVersion());
        assertEquals(Blocks.STONE.defaultBlockState(), trial.blocks(false).get(BlockPos.ZERO));
    }

    @Test
    void aDefaultProjectedBarrelIsNotAnUnknownWorldInventory() {
        var barrel = new BlockImage(Blocks.BARREL.defaultBlockState(), new CompoundTag());
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var projected = new ScratchTrial.Source(Level.OVERWORLD, BlockPos.ZERO, air, barrel);

        assertTrue(projected.original().matches(air));
        assertTrue(projected.canReplaceContents(air));
        assertFalse(projected.refresh(barrel).canReplaceContents(barrel));
        assertFalse(new ScratchTrial.Source(Level.OVERWORLD, BlockPos.ZERO, BlockImage.of(barrel.state()),
                BlockImage.of(barrel.state())).refresh(barrel).canReplaceContents(barrel));
    }

    @Test
    void refreshingAnInventoryKeepsTheOriginalDraftAndDoesNotAuthorizeReplacingNewContents() {
        var state = Blocks.BARREL.defaultBlockState();
        var before = new BlockImage(state, new CompoundTag());
        var tag = new CompoundTag();
        tag.putString("CustomName", "Visible world change");
        var after = new BlockImage(state, tag);
        var source = new ScratchTrial.Source(Level.OVERWORLD, BlockPos.ZERO, before, before);

        assertFalse(source.original().matches(after));
        var refreshed = source.refresh(after);
        assertTrue(refreshed.original().matches(after));
        assertEquals(before, refreshed.design());
        assertFalse(refreshed.canReplaceContents(after));
        assertTrue(refreshed.canReplaceContents(before));
    }

    @Test
    void aCellWithAnUncertainOrMissingEntityCannotBeReplacedAsAnEmptyCell() {
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var state = Blocks.BARREL.defaultBlockState();
        var source = new ScratchTrial.Source(Level.OVERWORLD, BlockPos.ZERO, air, air);

        for (var issue : BlockImage.EntityIssue.values()) {
            assertFalse(source.canReplaceContents(new BlockImage(state, null, null, issue)));
        }
    }

    @Test
    void transientTagChangesDoNotRequireAuthorizationForTheFinalDesign() {
        var trial = unmountedTrial();
        var edit = trial.new Edit();
        var barrel = Blocks.BARREL.defaultBlockState();
        var tag = new CompoundTag();
        tag.putString("CustomName", "Draft contents");
        var other = BlockPos.ZERO.east();

        edit.put(BlockPos.ZERO, barrel, tag);
        edit.put(other, barrel, tag);
        assertTrue(edit.changesData());
        edit.put(BlockPos.ZERO, Blocks.AIR.defaultBlockState(), null);
        assertTrue(edit.changesData());
        edit.put(other, barrel, null);
        assertFalse(edit.changesData());
        assertEquals(barrel, edit.stateAt(other));
        assertTrue(trial.blocks(false).isEmpty());
        assertTrue(trial.data.isEmpty());
    }

    @Test
    void restoringTheOriginalBarrelPreservesItsSourceWithoutCountingADataChange() {
        var trial = unmountedTrial();
        var pos = BlockPos.ZERO;
        var other = pos.east();
        var air = Blocks.AIR.defaultBlockState();
        var barrel = Blocks.BARREL.defaultBlockState();
        var original = new CompoundTag();
        original.putString("CustomName", "World contents");
        var image = new BlockImage(barrel, original);
        var initial = trial.new Edit();
        initial.importCell(pos, new ScratchTrial.Source(Level.OVERWORLD, pos, image, image), false);
        initial.publish();

        var unchanged = trial.new Edit();
        unchanged.put(pos, air, null);
        assertTrue(unchanged.changesData());
        unchanged.put(pos, barrel, original.copy());
        assertFalse(unchanged.changesData());
        unchanged.publish();
        assertTrue(trial.hasProtectedData(pos, false));
        assertTrue(trial.protectedDataIn(Level.OVERWORLD));
        assertFalse(trial.protectedDataIn(Level.NETHER));

        var rotated = barrel.setValue(BarrelBlock.FACING, barrel.getValue(BarrelBlock.FACING) == Direction.EAST
                ? Direction.WEST
                : Direction.EAST);
        var stone = Blocks.STONE.defaultBlockState();
        var revised = trial.new Edit();
        revised.put(pos, air, null);
        revised.put(other, stone, null);
        revised.put(pos, rotated, original.copy());
        assertFalse(revised.changesData());
        revised.publish();
        assertEquals(rotated, trial.blocks(false).get(pos));
        assertEquals(stone, trial.blocks(false).get(other));
        assertTrue(trial.hasProtectedData(pos, false));
        assertFalse(trial.hasProtectedData(other, false));
        assertFalse(trial.protectedDataIn(Level.NETHER));

        var independent = trial.new Edit();
        var newName = new CompoundTag();
        newName.putString("CustomName", "Independent contents");
        independent.put(pos, air, null);
        independent.put(pos, rotated, newName);
        independent.put(other, barrel, original.copy());
        assertTrue(independent.changesData());
        independent.publish();
        assertEquals(newName, trial.data.get(pos));
        assertEquals(original, trial.data.get(other));
        assertFalse(trial.hasProtectedData(pos, false));
        assertFalse(trial.hasProtectedData(other, false));
        assertFalse(trial.hasProtectedData());
    }

    @Test
    void anExplicitImportCanChangeTheSourceWithoutChangingContents() {
        var trial = unmountedTrial();
        var pos = BlockPos.ZERO;
        var named = new CompoundTag();
        named.putString("CustomName", "Imported contents");
        var image = new BlockImage(Blocks.BARREL.defaultBlockState(), named);
        var initial = trial.new Edit();
        initial.importCell(pos, new ScratchTrial.Source(Level.OVERWORLD, pos, image, image), false);
        initial.publish();

        var replacement = trial.new Edit();
        replacement.importCell(pos, new ScratchTrial.Source(Level.NETHER, pos, image, image), false);
        assertFalse(replacement.changesData());
        replacement.publish();
        assertTrue(trial.hasProtectedData(pos, false));
        assertTrue(trial.protectedDataIn(Level.NETHER));
        assertFalse(trial.protectedDataIn(Level.OVERWORLD));
    }

    @Test
    void aRepeatedStateKeepsTheReadyResultAndItsScheduledTick() throws ReflectiveOperationException {
        var trial = unmountedTrial();
        var pos = BlockPos.ZERO;
        var state = Blocks.OAK_BUTTON.defaultBlockState();
        var initial = trial.new Edit();
        initial.put(pos, state, null);
        initial.publish();
        mountResult(trial, pos, state);
        var absolute = trial.base.offset(pos);
        trial.queue.schedule(new ScheduledTick<>(state.getBlock(), absolute, 12, TickPriority.NORMAL, 0), 12);

        var repeated = trial.new Edit();
        repeated.put(pos, state, null);
        repeated.publish();

        assertTrue(trial.resultReady());
        assertEquals("current", trial.resultState());
        assertTrue(trial.queue.contains(absolute, state.getBlock()));
    }

    @Test
    void restoringTheDesignAfterSimulationOnlyInvalidatesTheChangedCell() throws ReflectiveOperationException {
        var trial = unmountedTrial();
        var pos = BlockPos.ZERO;
        var design = Blocks.OAK_BUTTON.defaultBlockState();
        var initial = trial.new Edit();
        initial.put(pos, design, null);
        initial.put(pos.east(), design, null);
        initial.publish();
        mountResult(trial, pos, design.setValue(BlockStateProperties.POWERED, true));
        trial.blocks(true).put(pos.east(), design);
        var changed = trial.base.offset(pos);
        var untouched = changed.east();
        trial.queue.schedule(new ScheduledTick<>(design.getBlock(), changed, 12, TickPriority.NORMAL, 0), 12);
        trial.queue.schedule(new ScheduledTick<>(design.getBlock(), untouched, 12, TickPriority.NORMAL, 1), 12);

        var restore = trial.new Edit();
        restore.put(pos, design, null);
        restore.put(pos.east(), design, null);
        restore.publish();

        assertFalse(trial.resultReady());
        assertEquals("mixed", trial.resultState());
        assertEquals(design, trial.visible().get(pos));
        assertFalse(trial.queue.contains(changed, design.getBlock()));
        assertTrue(trial.queue.contains(untouched, design.getBlock()));
    }

    private static void mountResult(ScratchTrial trial, BlockPos pos, BlockState state)
            throws ReflectiveOperationException {
        trial.base = new BlockPos(2080, 64, 2080);
        var snapshot = new ScratchCells<BlockState>(trial.box);
        snapshot.put(pos, state);
        var snapshotField = ScratchTrial.class.getDeclaredField("snapshot");
        snapshotField.setAccessible(true);
        snapshotField.set(trial, snapshot);
        var initialized = ScratchTrial.class.getDeclaredField("initialized");
        initialized.setAccessible(true);
        initialized.setBoolean(trial, true);
        var observation = ScratchTrial.class.getDeclaredField("observation");
        observation.setAccessible(true);
        observation.set(trial, "current");
    }

    @Test
    void aFrameStopsAfterATimeSpikeButNotAfter4097CheapCallbacks() {
        var cpu = new AtomicLong();
        var budget = new ScratchBudget(cpu::get, cpu::get);
        var owner = new ScratchTrial.Owner(UUID.randomUUID(), "budget-test");
        var trial = new ScratchTrial(owner, null, new BlockPos(8, 8, 8), 0, 12000, budget);

        budget.begin(false);
        for (int i = 0; i < 4097; i++) {
            assertTrue(trial.beginCallback(BlockPos.ZERO, "scheduled block tick"));
            cpu.incrementAndGet();
            assertTrue(trial.endCallback());
        }

        assertTrue(trial.beginCallback(BlockPos.ZERO, "scheduled block tick"));
        cpu.addAndGet(ScratchLimits.DEFAULT_CPU_MILLIS * 8_000_000L);
        assertTrue(trial.count());
        assertFalse(trial.endCallback());
        assertFalse(trial.beginCallback(BlockPos.ZERO, "scheduled block tick"));
    }

    @Test
    void aFailedDimensionOpenDoesNotLeakPathsOrRepeatTheSameNoticeWhenPolled() {
        var trial = unmountedTrial();
        var failure = new ScratchLevel.Unavailable(new IOException("private world path"));
        assertFalse(failure.getMessage().contains("private world path"));
        assertTrue(trial.unavailable(failure));
        assertFalse(trial.unavailable(failure));
    }

    @Test
    void revokedAccessFailsThePendingRunWithoutPublishingAReport() {
        var trial = unmountedTrial();
        assertEquals("not_run", trial.resultState());
        var result = trial.start(new JsonObject(), () -> {
            throw new AssertionError("Revocation must not attempt to publish a report");
        });
        assertFalse(result.isDone());
        assertEquals("initializing", trial.resultState());
        assertFalse(trial.initialized());

        trial.revokeAccess();

        var failure = assertThrows(CompletionException.class, result::join);
        assertEquals("Scratch permissions changed", failure.getCause().getMessage());
        assertTrue(trial.paused());
        assertFalse(trial.running());
        assertEquals("partial", trial.resultState());
        assertEquals("permissions_changed", trial.freezeReason());
    }

    @Test
    void delayedCompletionCannotUnlockAReplacementTransfer() {
        var trial = unmountedTrial();
        var first = new CompletableFuture<JsonObject>();
        var second = new CompletableFuture<JsonObject>();
        var cancelled = new CompletableFuture<Boolean>();
        trial.transfer(stopped -> first.thenApply(result -> {
            cancelled.complete(stopped.getAsBoolean());
            return result;
        }));
        assertTrue(trial.transferring());

        trial.freeze(true);
        trial.freeze(false);
        assertThrows(IllegalStateException.class, () -> trial.checkResume(false));
        trial.checkResume(true);
        trial.resume();

        trial.transfer(stopped -> second);
        first.complete(new JsonObject());
        assertTrue(cancelled.getNow(false));
        assertTrue(trial.transferring());

        second.complete(new JsonObject());
        assertFalse(trial.transferring());
    }

    @Test
    void rejectionAndAsynchronousFailureReleaseTheTransfer() {
        var trial = unmountedTrial();
        assertThrows(IllegalArgumentException.class, () -> trial.transfer(stopped -> {
            throw new IllegalArgumentException("Invalid request");
        }));
        assertFalse(trial.transferring());

        var pending = new CompletableFuture<JsonObject>();
        var receipt = trial.transfer(stopped -> pending);
        pending.completeExceptionally(new IllegalStateException("Access changed"));
        assertTrue(receipt.isCompletedExceptionally());
        assertFalse(trial.transferring());
    }
}
