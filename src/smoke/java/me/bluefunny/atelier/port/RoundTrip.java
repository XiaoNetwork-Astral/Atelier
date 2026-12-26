package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.server.RepairProbe;
import me.bluefunny.atelier.server.StreamProbe;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Test the same packaged edit implementation on integrated and dedicated servers. */
final class RoundTrip {
    private static final Logger LOGGER = LoggerFactory.getLogger("AtelierRoundTrip");
    int stage;
    private BlockPos west;
    private BuildHistory history;
    private BuildAction action;

    boolean step(ServerLevel level, ServerPlayer player, BlockPos target, boolean allowUndo) {
        if (stage == 0) {
            require(WorldSurvey.canRead(player) && NativeBatch.canEdit(player), "Missing Axiom access");
            var point = player.blockPosition().offset(0, 1, 5);
            checkOrder();
            StreamProbe.run(level, player);
            RepairProbe.run(level, player);
            sendProjection(player, point);
            west = target != null ? target : new BlockPos((point.getX() & ~15) + 15, 140, point.getZ());
            history = new BuildHistory(player.getUUID());
            var edits = List.of(west, west.east()).stream()
                    .map(pos -> new Edit(pos, ObservedBlock.read(level.getChunkAt(pos), pos),
                            BlockImage.of(Blocks.GOLD_BLOCK.defaultBlockState())))
                    .toList();
            action = start(player, edits, false);
            stage++;
        }

        history.tick(level, player);
        if (!history.pending().isEmpty()) {
            return false;
        }
        require(action.changes().size() == 2, "Unexpected changes " + action.skipped());
        if (stage == 1) {
            if (!allowUndo) {
                return false;
            }

            require(level.getBlockState(west).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(west.east()).is(Blocks.GOLD_BLOCK), "Cross-chunk placement failed");
            var area = BlockBox.of(west, west.east());
            var view = WorldSurvey.read(player, area, false).getNow(null);
            require(view != null && view.state(west).is(Blocks.GOLD_BLOCK)
                    && view.state(west.east()).is(Blocks.GOLD_BLOCK), "Survey missed the construction");
            var inverse = action.changes().stream()
                    .map(c -> new Edit(c.pos(), c.after(), c.before().image())).toList();
            var group = Map.of(inverse.getFirst().pos(), inverse.getFirst(), inverse.getLast().pos(),
                    inverse.getLast());
            require(inverse.stream().allMatch(e -> NativeBatch.canRestore(player, e, group)), "Cannot undo");
            action = start(player, inverse, true);
            stage++;
            return false;
        }

        require(level.isEmptyBlock(west) && level.isEmptyBlock(west.east()), "Cross-chunk undo failed");
        LOGGER.info("Axiom survey, cross-chunk placement and undo passed");
        return true;
    }

    private static void checkOrder() {
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var input = new ArrayList<Edit>();
        for (int x = -33; x <= 35; x++) {
            for (int z = -17; z <= 16; z++) {
                for (int y = 14; y <= 17; y++) {
                    var pos = new BlockPos(x, y, z);
                    input.add(new Edit(pos, new ObservedBlock(stone, pos.asLong()), air));
                }
            }
        }

        Collections.shuffle(input, new Random(37));
        var direct = new BuildAction(UUID.randomUUID(), UUID.randomUUID(), "test", "clear", 83, input, Map.of());
        direct.start(0);
        try (var packed = EditPages.store(input)) {
            require(packed.size() == input.size(), "Lost paged edits");
            for (int i = 0; i < packed.size(); i++) {
                var actual = packed.get(i);
                require(actual.equals(direct.edits().get(i)) && actual.before().revision() == actual.pos().asLong(),
                        "Paged and direct order differ at " + i);
                if (i % 83 == 0) {
                    require(packed.find(actual.pos()).equals(actual), "Position index lost after page movement");
                }
            }
        }

        LOGGER.info("Paged and direct demolition order matched for {} shuffled edits", input.size());
    }

    private static void sendProjection(ServerPlayer player, BlockPos point) {
        var cells = new JsonArray();
        diamond(cells, point);
        // A second view spans several mesh pages. Leave the surroundings of the center cube clear.
        for (int z = -12; z <= 12; z++) {
            for (int y = -7; y <= 7; y++) {
                if ((z + y) % 2 == 0) {
                    diamond(cells, player.blockPosition().offset(18, 1 + y, z));
                }
            }
        }

        var packet = new JsonObject();
        packet.addProperty("action", UUID.randomUUID().toString());
        packet.addProperty("design", UUID.randomUUID().toString());
        packet.addProperty("phase", "preview");
        packet.addProperty("planned", cells.size());
        packet.add("cells", cells);
        ServerPlayNetworking.send(player, new AtelierPackets.Display(packet.toString()));
    }

    private static void diamond(JsonArray cells, BlockPos point) {
        var cell = new JsonArray();
        cell.add(point.getX());
        cell.add(point.getY());
        cell.add(point.getZ());
        cell.add(Block.getId(Blocks.DIAMOND_BLOCK.defaultBlockState()));
        cells.add(cell);
    }

    private BuildAction start(ServerPlayer player, List<Edit> edits, boolean undo) {
        var next = history.add(new BuildAction(UUID.randomUUID(), player.getUUID(), "Player@owner",
                undo ? "undo" : "port-test", 1, edits, Map.of()));
        if (undo) {
            next.guardRestore(() -> true, () -> true);
        }

        next.start(0);
        return next;
    }
}
