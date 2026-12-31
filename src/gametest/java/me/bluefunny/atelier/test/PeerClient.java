package me.bluefunny.atelier.test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.moulberry.axiom.AxiomClient;
import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.screen.AxiomIntroductionScreen;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

/** A second, isolated test client. Its stdin lifetime is owned by the first client. */
final class PeerClient implements AutoCloseable {
    static final BlockPos ANCHOR = new BlockPos(18, 108, 1);
    static final BlockPos RACE = new BlockPos(15, 108, 3);
    static final BlockPos LATER_EDIT = new BlockPos(8, 108, 10);
    static final BlockPos EFFECTS = new BlockPos(18, 108, 20);
    static final BlockPos STAMP = new BlockPos(3, 108, 34);
    static final BlockPos PROTECTION = new BlockPos(14, 109, 25);
    static final BlockBox TAIL = BlockBox.of(new BlockPos(6, 112, 34), new BlockPos(15, 112, 43));
    static final List<BlockBox> AREAS = List.of(BlockBox.of(ANCHOR, ANCHOR.south(15)),
            BlockBox.of(RACE, RACE.east()), BlockBox.of(LATER_EDIT), BlockBox.of(EFFECTS, EFFECTS.south(7)),
            BlockBox.of(STAMP, STAMP.offset(1, 0, 14)), BlockBox.of(PROTECTION, PROTECTION.east()), TAIL);
    private static final BlockPos SELECTION_END = ANCHOR.east();
    private final ClientGameTestContext context;
    private final Process process;
    private final Path directory;
    private final Path descriptor;

    private PeerClient(ClientGameTestContext context, Process process, Path directory) {
        this.context = context;
        this.process = process;
        this.directory = directory;
        this.descriptor = directory.resolve("config/atelier/runtime/bridge.json");
    }

    static PeerClient launch(ClientGameTestContext context, int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid test server port");
        }
        try {
            Path game = FabricLoader.getInstance().getGameDir().toAbsolutePath();
            Path project = game.getParent().getParent().getParent();
            Path directory = Files.createTempDirectory(Files.createDirectories(game.resolve("peer")), "client-");
            Files.writeString(directory.resolve("options.txt"),
                    "version:4440\nlang:en_us\npauseOnLostFocus:false\nsoundCategory_master:0.0\n");
            Path sourceConfig = project.resolve(".gradle/loom-cache/launch.cfg");
            List<String> source = Files.readAllLines(sourceConfig, StandardCharsets.UTF_8);
            List<String> args = new ArrayList<>();
            args.add("-Dfabric.dli.env=client");
            args.add("-Dfabric.dli.main=net.fabricmc.loader.impl.launch.knot.KnotClient");
            Path config = directory.resolve("launch.cfg");
            // The injector normally reads every setting in launch.cfg. Copy only the asset arguments;
            // identity and all other arguments are explicitly supplied below.
            List<String> safeConfig = new ArrayList<>(List.of("clientArgs"));
            for (int i = 0; i + 1 < source.size(); i++) {
                String line = source.get(i).trim();
                if (line.equals("--assetsDir") || line.equals("--assetIndex")) {
                    safeConfig.add("\t" + line);
                    safeConfig.add("\t" + source.get(++i).trim());
                }
            }

            Files.write(config, safeConfig, StandardCharsets.UTF_8);
            args.add("-Dfabric.dli.config=" + config);
            for (String key : List.of("fabric.development", "fabric.defaultModDistributionNamespace",
                    "fabric.defaultMixinRemapType", "fabric.remapClasspathFile", "fabric.gameJarPath",
                    "fabric.gameJarPath.client", "fabric.classPathGroups", "java.library.path")) {
                String value = System.getProperty(key);
                if (value != null) {
                    args.add("-D" + key + "=" + value);
                }
            }

            args.add("-Djava.awt.headless=true");
            args.add("-Datelier.test.peerPort=" + port);
            args.add("-Datelier.test.peerLostLabel=" + PeerTest.LOST_LABEL);
            args.add("-Dfabric.client.gametest=true");
            args.add("-Dfabric.client.gametest.disableNetworkSynchronizer=true");
            args.add("-cp");
            String classPath = Arrays.stream(System.getProperty("java.class.path")
                    .split(Pattern.quote(File.pathSeparator), -1))
                    .map(entry -> Path.of(entry.isEmpty() ? "." : entry).toAbsolutePath().normalize().toString())
                    .collect(Collectors.joining(File.pathSeparator));
            args.add(classPath);
            args.add("net.fabricmc.devlaunchinjector.Main");
            args.addAll(List.of("--gameDir", directory.toString(), "--version", "Fabric",
                    "--username", "AtelierPeer", "--uuid",
                    UUID.nameUUIDFromBytes("OfflinePlayer:AtelierPeer".getBytes(StandardCharsets.UTF_8)).toString(),
                    "--accessToken", "0", "--userType", "legacy"));
            Path argfile = directory.resolve("launch.args");
            Files.write(argfile, args.stream().map(PeerClient::quoteArgument).toList(), StandardCharsets.UTF_8);
            ProcessBuilder builder = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "@" + argfile).directory(directory.toFile()).redirectErrorStream(true)
                    .redirectOutput(directory.resolve("peer.log").toFile());

            var environment = builder.environment();
            environment.keySet().removeIf(key -> !List.of("SystemRoot", "WINDIR", "TEMP", "TMP", "DISPLAY",
                    "WAYLAND_DISPLAY", "XDG_RUNTIME_DIR").stream().anyMatch(key::equalsIgnoreCase));
            environment.put("HOME", directory.toString());
            environment.put("USERPROFILE", directory.toString());
            return new PeerClient(context, builder.start(), directory);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String quoteArgument(String argument) {
        return "\"" + argument.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    Path descriptor() {
        return descriptor;
    }

    boolean isAlive() {
        return process.isAlive();
    }

    void checkOutlines(TestDedicatedServerContext server) {
        PeerOutlineChecks.publish(context, server, this, directory);
        context.waitFor(client -> Files.isRegularFile(directory.resolve("peer-selections-ready")), 200);
    }

    void resumeIfPaused(StdioClient peer) {
        if (!peer.call("context", "{}").get("constructionPaused").getAsBoolean()) {
            return;
        }
        signal('R');
        for (int i = 0; i < 40; i++) {
            context.waitTicks(2);
            if (!peer.call("context", "{}").get("constructionPaused").getAsBoolean()) {
                return;
            }
        }
        throw new AssertionError("The peer player's fresh instruction did not release the pause");
    }

    void approveProtectionChange() {
        signal('P');
    }

    void discardRejected(StdioClient mcp, String id) {
        signal('D');
        for (int i = 0; i < 40; i++) {
            var result = mcp.raw("action", "{\"op\":\"status\",\"action\":\"" + id + "\"}");
            var status = StdioClient.read(result, 0);
            if (!result.has("isError") && "stopped".equals(Values.text(status, "phase", ""))
                    && status.get("changed").getAsInt() == 0) {
                return;
            }

            context.waitTicks(2);
        }
        throw new AssertionError("Peer did not discard the rejected draft");
    }

    private void signal(int command) {
        try {
            process.getOutputStream().write(command);
            process.getOutputStream().flush();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    static void join(ClientGameTestContext context, int port) {
        String address = "127.0.0.1:" + port;
        context.runOnClient(client -> ConnectScreen.startConnecting(client.screen, client,
                ServerAddress.parseString(address), new ServerData("Atelier test", address, ServerData.Type.OTHER),
                false, null));
        context.waitFor(client -> client.level != null && client.player != null, 1200);
        context.waitFor(c -> AxiomClient.serverConfig != null
                && AxiomClient.hasPermission(AxiomPermission.BUILD_SECTION), 400);
        context.waitTicks(5);
        Path folder = FabricLoader.getInstance().getGameDir();
        context.runOnClient(client -> {
            if (client.screen instanceof AxiomIntroductionScreen tutorial) {
                tutorial.onClose();
            }
            try {
                AtelierClient.session().connectMcp();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        PeerOutlineChecks.observe(context, folder);
        context.runOnClient(client -> {
            var session = AtelierClient.session();
            for (var bounds : AREAS) {
                session.anchors().add(bounds.min());
                if (!bounds.min().equals(bounds.max()) && !session.anchors().extend(bounds.max())) {
                    throw new AssertionError("Could not add a peer selection " + bounds);
                }
            }

            Selection.setBufferWithHistory(new SelectionBuffer.AABB(ANCHOR, SELECTION_END));
            session.design().automatic(true);
        });
        try {
            Files.createFile(folder.resolve("peer-selections-ready"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var commandPending = new AtomicInteger();
        var closed = CompletableFuture.runAsync(() -> {
            try {
                // EOF terminates this client.
                for (int command; (command = System.in.read()) != -1;) {
                    if ((command != 'P' && command != 'D' && command != 'R')
                            || !commandPending.compareAndSet(0, command)) {
                        throw new AssertionError("Unexpected peer command");
                    }
                }
            } catch (IOException ignored) {
                // A broken pipe is also a shutdown signal.
            }
        });
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        try {
            while (!closed.isDone() && System.nanoTime() < deadline
                    && context.computeOnClient(client -> client.level != null)) {
                context.waitTick();
                if (commandPending.get() != 0) {
                    context.runOnClient(c -> {
                        if (commandPending.compareAndSet('R', 0)) {
                            if (!AtelierClient.session().send("Continue the next peer action")) {
                                throw new AssertionError("The peer could not send a new instruction");
                            }
                            return;
                        }
                        if (commandPending.compareAndSet('D', 0)) {
                            AtelierClient.session().design().discard();
                            return;
                        }

                        var prompt = AtelierClient.session().team().question();
                        if (prompt != null) {
                            if (!prompt.approval() || prompt.nativeRequest()) {
                                throw new AssertionError("Expected a protection decision");
                            }
                            if (commandPending.compareAndSet('P', 0)) {
                                prompt.answer(0);
                            }
                        }
                    });
                }
            }

            if (closed.isDone()) {
                closed.join();
            }
            if (commandPending.get() != 0) {
                throw new AssertionError("Peer did not process a pending command");
            }
            if (!closed.isDone() && System.nanoTime() >= deadline) {
                throw new AssertionError("Peer client timed out waiting for parent");
            }

            context.runOnClient(client -> {
                var selection = Selection.getSelectionBuffer();
                if (!selection.min().equals(ANCHOR) || !selection.max().equals(SELECTION_END)
                        || selection.size() != 2) {
                    throw new AssertionError("The peer's Axiom selection changed during independent edits");
                }
            });
        } finally {
            try {
                context.runOnClient(client -> AtelierClient.session().disconnect());
                context.waitFor(client -> AtelierClient.session().link().idle(), 60);
            } finally {
                context.runOnClient(client -> {
                    if (client.level != null) {
                        client.level.disconnect(Component.literal("Peer test finished"));
                        client.disconnectWithProgressScreen();
                    }
                });

                context.waitFor(client -> client.level == null);
                context.setScreen(TitleScreen::new);
            }
        }
    }

    @Override
    public void close() {
        try {
            process.getOutputStream().close();
            // The server only progresses while the parent test yields ticks to it.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (process.isAlive() && System.nanoTime() < deadline) {
                context.waitTick();
            }
            if (process.isAlive() || process.exitValue() != 0) {
                throw new AssertionError("Peer shutdown failed. Check peer/client-*/peer.log");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
