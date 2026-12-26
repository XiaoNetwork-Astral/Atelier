package me.bluefunny.atelier.server;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockBox;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;

/** Send a remote projection through the normal server connection, without generating the target chunk. */
public final class StreamProbe {
    private StreamProbe() {
    }

    public static void run(ServerLevel world, ServerPlayer player) {
        var pos = player.blockPosition().offset(0, 0, 864);
        if (world.hasChunkAt(pos)) {
            throw new AssertionError("Expected an unloaded distant section");
        }

        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var edits = List.of(new Edit(pos, new ObservedBlock(stone, 0), air),
                new Edit(pos.above(), new ObservedBlock(air, 0), stone));
        var stream = new ProjectionStream();
        var version = UUID.randomUUID();
        try (var pages = EditPages.store(edits)) {
            var action = new BuildAction(UUID.randomUUID(), player.getUUID(), "Player@owner", "distant", 8, pages,
                    Map.of());
            action.stage(version);
            stream.describe(player, action, "owner", Map.of());
            var unrestricted = SelectionAccess.current(player);
            stream.setVisible(version, true, 0);
            stream.tick(player, unrestricted);
            check(stream, 0);
            stream.setVisible(version, true, 1536);
            stream.tick(player, new SelectionAccess(List.of(BlockBox.of(pos, pos.above())), List.of()));
            check(stream, 0);
            stream.setVisible(version, true, 1500);
            stream.tick(player, unrestricted);
            check(stream, pages.pages().size());
            stream.setVisible(version, true, 0);
            stream.tick(player, unrestricted);
            check(stream, 0);
            stream.remove(action);
        }

        if (world.hasChunkAt(pos)) {
            throw new AssertionError("The overview loaded terrain");
        }
        LoggerFactory.getLogger("AtelierProjection").info("Remote mask delivery, privacy and eviction passed");
    }

    private static void check(ProjectionStream stream, int expected) {
        try {
            var field = ProjectionStream.class.getDeclaredField("visible");
            field.setAccessible(true);
            var tiles = (Set<?>) field.get(stream);
            if (tiles.size() != expected) {
                throw new AssertionError("Unexpected visible tile count: " + tiles.size() + ", expected " + expected);
            }

            for (var tile : tiles) {
                var kind = tile.getClass().getDeclaredMethod("overview");
                kind.setAccessible(true);
                if (!Boolean.TRUE.equals(kind.invoke(tile))) {
                    throw new AssertionError("Sent individual blocks outside view distance");
                }
            }
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }
}
