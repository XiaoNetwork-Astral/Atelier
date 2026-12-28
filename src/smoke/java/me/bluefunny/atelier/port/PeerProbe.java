package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.BUILDER;
import static me.bluefunny.atelier.port.PortChecks.OBSERVER;
import static me.bluefunny.atelier.port.PortChecks.WEST;
import static me.bluefunny.atelier.port.PortChecks.require;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.world.level.block.Blocks;

/** The marker files only synchronize the tests. Observe edits through each client's actual level. */
final class PeerProbe {
    private final long deadline = System.nanoTime() + 180_000_000_000L;
    private final String role = System.getProperty("atelier.peer");
    private final ScratchProbe scratch = new ScratchProbe();
    private int stage;
    private int ticks;

    void tick(Minecraft client) {
        require(System.nanoTime() < deadline, "Timed out waiting for peer at stage " + stage);
        if (!TestWorld.ready(client)) {
            return;
        }
        if (stage == 0 && TestWorld.screen(client) instanceof TitleScreen title) {
            require((BUILDER.equals(role) || OBSERVER.equals(role)) && role.equals(client.getUser().getName()),
                    "Unexpected test player");
            String address = "127.0.0.1:" + Integer.getInteger("atelier.serverPort");
            var data = new ServerData("Atelier test", address, ServerData.Type.OTHER);
            ConnectScreen.startConnecting(title, client, ServerAddress.parseString(address), data, false, null);
            stage = 1;
            return;
        }

        var world = client.level;
        if (world == null || client.player == null || !world.hasChunkAt(WEST) || !world.hasChunkAt(WEST.east())) {
            return;
        }
        TestWorld.resume(client);
        switch (stage) {
            case 1 -> {
                if (++ticks < 24 || BUILDER.equals(role) && !scratch.tick(ticks)) {
                    return;
                }

                require(world.isEmptyBlock(WEST) && world.isEmptyBlock(WEST.east()), "Expected empty test area");
                PortSmoke.checkCamera(client, client.player.blockPosition());
                signal("ready");
            }
            case 2, 4 -> {
                if (world.getBlockState(WEST).is(Blocks.GOLD_BLOCK)
                        && world.getBlockState(WEST.east()).is(Blocks.GOLD_BLOCK)) {
                    signal(stage == 2 ? "placed" : "redone");
                }
            }
            case 3 -> {
                if (world.isEmptyBlock(WEST) && world.isEmptyBlock(WEST.east())) {
                    signal("reverted");
                }
            }
            case 5 -> {
                if (world.isEmptyBlock(WEST) && world.isEmptyBlock(WEST.east())
                        && Files.isRegularFile(Path.of("verified"))) {
                    signal("undone");
                    LoggerFactory.getLogger("AtelierPeer").info("{} observed placement and undo, redo, cleanup", role);
                    client.stop();
                }
            }
        }
    }

    private void signal(String state) {
        try {
            Files.createFile(Path.of(state));
            stage++;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
