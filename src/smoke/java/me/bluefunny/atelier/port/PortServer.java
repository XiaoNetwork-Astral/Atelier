package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.BUILDER;
import static me.bluefunny.atelier.port.PortChecks.OBSERVER;
import static me.bluefunny.atelier.port.PortChecks.WEST;
import static me.bluefunny.atelier.port.PortChecks.require;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;

import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.ScratchQueueProbe;

/** The test mod never starts a server or accepts a license. The isolated test runner owns its lifetime. */
public final class PortServer implements DedicatedServerModInitializer {
    private final RoundTrip trip = new RoundTrip();
    private boolean done;
    private int ticks;

    @Override
    public void onInitializeServer() {
        require(Boolean.getBoolean("atelier.portSmoke"), "Expected an isolated server");
        var id = UUID.fromString(System.getProperty("atelier.portWorld"));
        ServerTickEvents.END_SERVER_TICK.register(server -> tick(server, "atelier-port-" + id));
    }

    private void tick(MinecraftServer server, String name) {
        if (done) {
            return;
        }
        require(++ticks <= 4800, "Local peer test timed out");
        require("127.0.0.1".equals(server.getLocalIp()) && name.equals(server.getWorldData().getLevelName()),
                "Expected a dedicated loopback test world");
        if (!both("ready")) {
            return;
        }

        var builder = server.getPlayerList().getPlayerByName(BUILDER);
        var observer = server.getPlayerList().getPlayerByName(OBSERVER);
        require(builder != null && observer != null, "Peer disconnected");
        require(AtelierPermission.SELECTION_CONFIGURE.allowed(builder)
                && !AtelierPermission.SELECTION_CONFIGURE.allowed(observer), "Unexpected operator grants");
        boolean observed = switch (trip.stage) {
            case 1 -> both("placed");
            case 2 -> both("reverted");
            case 3 -> both("redone");
            default -> trip.stage > 3;
        };
        if (trip.step(server.overworld(), builder, WEST, observed)) {
            ScratchQueueProbe.check(builder, observer);
            // Keep both clients online until the last receipt and both permission checks arrive.
            try {
                Files.createFile(Path.of(BUILDER, "verified"));
                Files.createFile(Path.of(OBSERVER, "verified"));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            done = true;
            LoggerFactory.getLogger("AtelierPortServer").info("Dedicated server round trip and permissions passed");
        }
    }

    private static boolean both(String state) {
        return Files.isRegularFile(Path.of(BUILDER, state)) && Files.isRegularFile(Path.of(OBSERVER, state));
    }
}
