package me.bluefunny.atelier.edit;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.protocol.Values;

public final class HistoryStorageProbe {
    private HistoryStorageProbe() {
    }

    private static void verifyDetails(ServerPlayer player, HistoryStorage store) {
        var history = new BuildHistory(player.getUUID(), store);
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var carpet = BlockImage.of(Blocks.RED_CARPET.defaultBlockState());
        var reasons = new LinkedHashMap<BlockPos, String>();
        var log = new ChangeLog();
        log.storage(store);
        var support = new SupportCheck();

        for (int i = 0; i < 10001; i++) {
            var pos = new BlockPos(i % 100 - 50, 180, 50 - i / 100);
            reasons.put(pos, i % 3 == 0 ? "protected" : "filtered by only");
            var change = new NativeBatch.Change(pos, air, new ObservedBlock(carpet, i), Set.of());
            log.add(change);
            support.record(change, i);
        }

        log.seal();
        support.seal(log);
        var report = new JsonObject();
        support.addTo(player, report);
        if (support.samples().size() != 512
                || report.getAsJsonObject("supportCheck").get("unsampled").getAsInt() != 9489) {
            throw new AssertionError("Support check lost the original count");
        }

        for (int i = 0; i < 512; i++) {
            if (!support.samples().get(i).equals(log.get(i * 10000 / 511))) {
                throw new AssertionError("Support sample moved");
            }
        }

        var edit = new NativeBatch.Edit(new BlockPos(80, 180, 80), air, carpet);
        var action = history.add(new BuildAction(UUID.randomUUID(), player.getUUID(), "test@details", "test",
                1, List.of(edit), Map.of()));
        action.recordPlan(new BuildPlan.Draft(List.of(edit), Map.of(), reasons, (pos, state) -> false),
                new JsonObject());
        action.stop("Stopped by conversation");
        var before = store.residentBytes();
        history.advance(action, player.level(), player, 4096);
        if (store.residentBytes() != before || history.pending().contains(action)) {
            throw new AssertionError("Stopped action archived twice");
        }
        // Evict every ordered page, including the small action's edit list.
        store.store(ByteBuffer.allocate(65536));
        var first = reasons.firstEntry().getKey();
        if (action.references(List.of(BlockBox.of(new BlockPos(512, 180, 512))))
                || !action.references(List.of(BlockBox.of(first))) || store.residentBytes() != 65536) {
            throw new AssertionError("Checking private areas loaded ordered history pages");
        }

        var packed = action.excluded();
        var last = new JsonObject();
        ActionReport.addExceptions(last, packed, "excluded", 10000, 32);
        var items = last.getAsJsonArray("excluded");
        if (items.size() != 1 || !items.get(0).getAsJsonObject().get("at").equals(
                Values.point(reasons.lastEntry().getKey()))
                || store.residentBytes() != 8L * (10001 % 1024)) {
            throw new AssertionError("Exception report did not seek directly to the final page");
        }
        if (!action.references(List.of(BlockBox.of(edit.pos())))) {
            throw new AssertionError("Archived edit escaped the private area check");
        }
        if (!(packed instanceof HistoryExceptions) || packed.containsKey(edit.pos()) || !packed.equals(reasons)
                || !reasons.equals(packed) || !List.copyOf(packed.entrySet()).equals(List.copyOf(reasons.entrySet()))) {
            throw new AssertionError("Exception order, position or reason changed");
        }
    }

    public static void run(ServerPlayer player) {
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        int budget = 64 * 1024;
        try (var store = new HistoryStorage(budget)) {
            var owners = List.of(UUID.randomUUID(), UUID.randomUUID());
            var histories = owners.stream().map(owner -> new BuildHistory(owner, store)).toList();
            var changes = new ArrayList<ChangeLog>();

            for (int run = 0; run < 8; run++) {
                int user = run % owners.size();
                var log = new ChangeLog();
                log.storage(store);
                changes.add(log);
                var edits = new ArrayList<NativeBatch.Edit>();
                for (int i = 0; i < 9217; i++) {
                    var pos = new BlockPos(i % 32, run + 64, i / 32);
                    var before = new ObservedBlock(air, i);
                    var after = new ObservedBlock(stone, 100000L * run + i);
                    log.add(new NativeBatch.Change(pos, before, after, Set.of("axis")));
                    edits.add(new NativeBatch.Edit(pos, before, stone));
                }

                log.seal();
                var history = histories.get(user);
                var action = history.add(new BuildAction(UUID.randomUUID(), owners.get(user), "worker@room", "draft",
                        1, edits, Map.of()));
                action.stage(UUID.randomUUID());
                history.stopAll("Disconnected");
                if (!action.finished() || action.pages().onDisk() || store.residentBytes() > budget) {
                    throw new AssertionError("Unbounded history or active draft after disconnect");
                }
            }

            for (int run = 0; run < changes.size(); run++) {
                var history = histories.get(run % owners.size());
                var action = history.conversation("room").get(run / 2);
                if (history.get(action.id()) != action) {
                    throw new AssertionError("Lost receipt");
                }

                for (int i : new int[]{0, 15, 1023, 1024, 9216}) {
                    var change = changes.get(run).get(i);
                    var edit = action.pages().find(change.pos());
                    if (edit == null || !edit.before().equals(change.before())
                            || !edit.target().equals(change.after().image())
                            || !change.pinned().equals(Set.of("axis")) || change.after().revision() != 100000L * run + i
                            || store.residentBytes() > budget) {
                        throw new AssertionError("Cold history changed during reload");
                    }
                }
            }

            verifyDetails(player, store);
            LoggerFactory.getLogger("HistoryStorageProbe")
                    .info("Atelier history probe passed for 2 owners and 8 rounds, {} of {} packed bytes resident",
                            store.residentBytes(), budget);
        }
    }
}
