package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.HttpMcp;

/** Exercises the public scratch tool through a real, player-bound local Atelier session. */
final class PonderTest {
    // Both Create Fly release tags register ProcessingScenes.pressing first for this item.
    private static final String ITEM = "create:mechanical_press";
    private static final String LANG = "create.ponder.mechanical_press.";
    private static final String TOOL = "atelier_scratch";
    private static final String VERSION = "2026-07-28";
    private static final String STRAY = "15, 6, 15 minecraft:emerald_block";
    private static final String EDIT = "minecraft:diamond_block";
    private final Minecraft client;
    private final MinecraftServer server;
    private final BlockPos anchor;
    private final HttpClient http;
    private final URI endpoint;
    private final String caller = UUID.randomUUID().toString();
    private final CompletableFuture<Void> bound = new CompletableFuture<>();
    private volatile boolean awaitingBinding;
    private CompletableFuture<Void> finished;
    private int sequence;

    private PonderTest(Minecraft client, MinecraftServer server, BlockPos anchor, HttpClient http, URI endpoint) {
        this.client = client;
        this.server = server;
        this.anchor = anchor;
        this.http = http;
        this.endpoint = endpoint;
    }

    static void run(ClientGameTestContext context) {
        var session = AtelierClient.session();
        context.waitFor(c -> session.usageAllowed() && AtelierClient.workLevel() == c.level, 200);
        var probe = context.computeOnClient(PonderTest::start);
        context.waitFor(c -> probe.tick(), 2400);
    }

    private static PonderTest start(Minecraft client) {
        var session = AtelierClient.session();
        var server = client.getSingleplayerServer();
        require(server != null && !session.connected() && !session.connecting(), "Expected a fresh integrated session");
        var anchor = client.player.blockPosition();
        require(session.anchors().add(anchor), "Could not select the local fixture for MCP binding");
        try {
            session.connectMcp();
            session.startHttp(new HttpMcp.Settings("127.0.0.1", 0, false, ""));
        } catch (IOException failure) {
            session.disconnect();
            throw new UncheckedIOException("Could not open the loopback Ponder fixture", failure);
        }
        var probe = new PonderTest(client, server, anchor, HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .build(), URI.create(session.http().url()));
        probe.finished = CompletableFuture.runAsync(() -> {
            boolean present = FabricLoader.getInstance().isModLoaded("create");
            try (probe.http) {
                probe.verify(present);
            } finally {
                CompletableFuture.runAsync(() -> {
                    session.stopHttp();
                    session.disconnect();
                }, client).join();
            }
            LoggerFactory.getLogger(PonderTest.class).info("Atelier Ponder Create Fly {} passed",
                    present ? "present" : "absent");
        });
        return probe;
    }

    private boolean tick() {
        var book = AtelierClient.session().conversations();
        if (awaitingBinding && !bound.isDone() && book.canCreate()) {
            book.create();
            bound.complete(null);
        }
        if (!finished.isDone()) {
            return false;
        }
        finished.join();
        return true;
    }

    private void verify(boolean present) {
        var list = ponder("list");
        list.addProperty("item", ITEM);
        var pending = rpc(list);
        require(pending.has("state") && "waiting_for_binding".equals(pending.get("state").getAsString()),
                "Loopback caller did not require explicit player binding: " + pending);
        awaitingBinding = true;
        bound.orTimeout(20, TimeUnit.SECONDS).exceptionally(failure -> {
            throw new AssertionError("Could not bind the offline Ponder caller", failure);
        }).join();
        noLeases();
        try {
            exercise(present, list);
        } catch (RuntimeException | AssertionError failure) {
            try {
                releaseOrphans();
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void exercise(boolean present, JsonObject list) {
        var worldBefore = overworld();
        var listing = ok(list);
        var scenes = listing.getAsJsonArray("scenes");
        require(listing.get("available").getAsBoolean() == present && ITEM.equals(listing.get("item").getAsString())
                && (present ? !scenes.isEmpty() : scenes.isEmpty()), "Incorrect Create Fly availability: " + listing);
        var inspect = ponder("inspect");
        inspect.addProperty("item", ITEM);
        var allocate = json("{\"op\":\"allocate\",\"chunks\":[1,1]}");
        String lease = ok(allocate).get("lease").getAsString();
        try (var owned = new Lease(this, lease)) {
            Snapshot empty = awaitPlot(owned.id());
            require(empty.blocks().isEmpty() && empty.ponder() == null,
                    "Allocation was not a normal empty scratch plot");
            ok(owned.args("{\"op\":\"write\",\"parts\":[{\"block\":\"emerald_block\",\"from\":[15,6,15]}]}"));
            Snapshot seed = read(lease);
            require(seed.blocks().equals(Set.of(STRAY)), "Scratch seed write did not land: " + seed);
            var load = owned.action("load");
            load.addProperty("item", ITEM);
            if (present) {
                var lesson = ok(inspect);
                // The outgoing live draft spans multiple sections, independently of the small incoming frame.
                ok(owned.args("""
                        {"op":"write","parts":[{"block":"lapis_block","from":[0,24,0],"to":[15,55,15]}]}
                        """));
                // Only this explicit run may produce a frame. Loading must discard its live result and tick history.
                var prior = ok(owned.args("{\"op\":\"run\",\"ticks\":2}"));
                require(prior.get("ticks").getAsInt() == 2 && prior.get("resultReady").getAsBoolean(),
                        "The initial scratch run did not produce a result to replace: " + prior);
                verifyLesson(owned, scenes, lesson, load, worldBefore);
            } else {
                missing(rejected(inspect));
                missing(rejected(load));
                require(read(lease).equals(seed), "Missing runtime partially changed the scratch plot");
            }
        }
        rejected(withLease(op("read"), lease));
        noLeases();
        require(worldBefore.equals(overworld()), "Ponder changed the disposable overworld outside scratch");
    }

    private void verifyLesson(Lease lease, JsonArray scenes, JsonObject lesson, JsonObject load,
            List<BlockState> worldBefore) {
        var firstScene = scenes.get(0).getAsJsonObject();
        var steps = lesson.getAsJsonArray("steps");
        int count = steps.size();
        String title = translated("header");
        require(count > 1 && lesson.get("scripted").getAsBoolean() && ITEM.equals(lesson.get("item").getAsString())
                && "create:mechanical_press".equals(lesson.get("id").getAsString())
                && lesson.get("id").equals(firstScene.get("id")) && firstScene.get("scene").getAsInt() == 1
                && lesson.get("scene").getAsInt() == 1 && title.equals(lesson.get("title").getAsString())
                && lesson.get("title").equals(firstScene.get("title")), "Incorrect localized press lesson: " + lesson);
        var instruction = new JsonPrimitive(translated("text_1"));
        var copper = new JsonPrimitive("minecraft:copper_ingot");
        boolean hasInstruction = false;
        boolean hasCopper = false;
        for (int i = 0; i < count; i++) {
            var step = steps.get(i).getAsJsonObject();
            require(step.get("step").getAsInt() == i + 1, "Non-consecutive Ponder steps");
            hasInstruction |= step.getAsJsonArray("text").contains(instruction);
            hasCopper |= step.getAsJsonArray("inputs").asList().stream()
                    .anyMatch(input -> copper.equals(input.getAsJsonObject().get("item")));
        }
        require(hasInstruction && hasCopper, "Missing real press instruction or copper input: " + steps);
        require(lesson.get("loadable").getAsBoolean() && !lesson.has("loadError"),
                "The real press lesson was not reported as loadable: " + lesson);

        Snapshot first = transition(lease, load, 1, count);
        require(worldBefore.equals(overworld()), "Ponder load placed blocks in the overworld");
        var frozen = rejected(lease.args("{\"op\":\"run\",\"ticks\":1}"));
        require(frozen.get("error").getAsString().toLowerCase(Locale.ROOT).contains("frozen"),
                "Run was not refused because Ponder froze the plot: " + frozen);
        require(read(lease.id()).equals(first), "An implicit run changed the loaded frame");
        Snapshot second = transition(lease, lease.action("next"), 2, count);
        var jump = lease.action("jump");
        jump.addProperty("step", count);
        Snapshot last = count == 2 ? second : transition(lease, jump, count, count);
        require(hasBlock(first, "create:depot") && !hasBlock(last, "create:depot") && hasBlock(last, "create:belt"),
                "The real press storyboard did not replace the depot with a belt: " + first + " / " + last);

        Snapshot changed = edit(lease, last);
        var invalid = lease.action("jump");
        invalid.addProperty("step", count + 1);
        rejected(invalid);
        rejected(lease.action("next"));
        var invalidLoad = load.deepCopy();
        invalidLoad.addProperty("scene", scenes.size() + 1);
        rejected(invalidLoad);
        require(read(lease.id()).equals(changed), "Invalid transitions altered the edited, resumed plot");
        restored(last, transition(lease, lease.action("reset"), count, count), "reset current step");
        var rewind = lease.action("jump");
        rewind.addProperty("step", 1);
        restored(first, transition(lease, rewind, 1, count), "jump back to first step");

        edit(lease, first);
        restored(second, transition(lease, lease.action("next"), 2, count), "next");
        edit(lease, second);
        restored(first, transition(lease, lease.action("previous"), 1, count), "previous");
        rejected(lease.action("previous"));
        require(read(lease.id()).equals(first), "Previous at the first step changed the plot");
        edit(lease, first);
        restored(last, transition(lease, jump, count, count), "jump");
    }

    private Snapshot transition(Lease lease, JsonObject request, int step, int count) {
        var receipt = ok(request);
        var plot = read(lease.id());
        var note = plot.ponder();
        require(note != null && ITEM.equals(note.get("item").getAsString()) && note.get("scene").getAsInt() == 1
                && note.get("step").getAsInt() == step && note.get("steps").getAsInt() == count
                && note.equals(receipt.get("ponder")) && "frozen".equals(plot.state()),
                "Incorrect Ponder cursor or hold after " + request + ": " + receipt + " / " + plot);
        require(!plot.blocks().contains(STRAY) && !hasBlock(plot, "minecraft:lapis_block") && hasBlock(plot, ITEM),
                "Missing real press or retained scratch debris at step " + step + ": " + plot);
        return plot;
    }

    private Snapshot edit(Lease lease, Snapshot pristine) {
        ok(withLease(op("resume"), lease.id()));
        var resumed = read(lease.id());
        require("ready".equals(resumed.state()) && resumed.blocks().equals(pristine.blocks()),
                "Explicit resume changed the design or left it frozen: " + resumed);
        String press = pristine.blocks().stream().filter(row -> row.contains(" " + ITEM)).findFirst().orElseThrow();
        String at = press.substring(0, press.indexOf(' ' + ITEM));
        ok(lease.args("""
                {"op":"write","parts":[{"block":"diamond_block","from":[%s]},
                                        {"block":"emerald_block","from":[15,6,15]}]}
                """.formatted(at)));
        var expected = new HashSet<>(pristine.blocks());
        expected.remove(press);
        expected.add(at + " " + EDIT);
        expected.add(STRAY);
        var changed = read(lease.id());
        require(changed.blocks().equals(expected) && "ready".equals(changed.state())
                && pristine.ponder().equals(changed.ponder()), "Ordinary scratch editing failed: " + changed);
        return changed;
    }

    private static boolean hasBlock(Snapshot plot, String block) {
        String key = " " + block;
        String withProperties = key + "[";
        return plot.blocks().stream().anyMatch(row -> row.endsWith(key) || row.contains(withProperties));
    }

    private static void restored(Snapshot expected, Snapshot actual, String action) {
        require(expected.equals(actual), "Ponder " + action + " did not restore the complete pristine step: " + actual);
    }

    private Snapshot awaitPlot(String id) {
        var request = withLease(op("read"), id);
        request.addProperty("source", "design");
        for (int i = 0; i < 80; i++) {
            var result = ok(request);
            if (!result.get("queued").getAsBoolean()) {
                return snapshot(result);
            }
        }
        throw new AssertionError("The normal scratch lease never received a plot");
    }

    private Snapshot read(String id) {
        var request = withLease(op("read"), id);
        request.addProperty("source", "design");
        return snapshot(ok(request));
    }

    private static Snapshot snapshot(JsonObject data) {
        require(data.has("source") && "design".equals(data.get("source").getAsString()) && !data.has("nextOffset")
                && data.get("ticks").getAsInt() == 0 && data.get("elapsed").getAsInt() == 0
                && !data.get("resultReady").getAsBoolean() && "not_run".equals(data.get("resultState").getAsString())
                && !data.has("remaining") && data.getAsJsonArray("updates").isEmpty()
                && (!data.has("entities") || data.getAsJsonArray("entities").isEmpty()),
                "Expected the entire unrun design: " + data);
        var rows = data.getAsJsonArray("blocks");
        var blocks = new HashSet<String>();
        rows.forEach(row -> blocks.add(row.getAsString()));
        require(blocks.size() == rows.size(), "Repeated scratch cells: " + rows);
        return new Snapshot(blocks, data.getAsJsonObject("ponder"), data.get("state").getAsString());
    }

    private record Snapshot(Set<String> blocks, JsonObject ponder, String state) {
    }

    private record Lease(PonderTest test, String id) implements AutoCloseable {
        JsonObject action(String action) {
            return withLease(ponder(action), id);
        }

        JsonObject args(String args) {
            return withLease(json(args), id);
        }

        @Override
        public void close() {
            test.ok(withLease(op("release"), id));
        }
    }

    private void noLeases() {
        var entries = drafts();
        require(entries.isEmpty(), "Expected no scratch leases in the isolated world: " + entries);
    }

    private JsonArray drafts() {
        var report = onClient(() -> AtelierClient.scratch(op("list"))).join();
        require(!report.has("error") && report.has("entries"), "Could not list fixture leases: " + report);
        return report.getAsJsonArray("entries");
    }

    private void releaseOrphans() {
        // The management list was empty before the test. This also covers an unconfirmed allocation.
        for (var entry : drafts()) {
            var draft = entry.getAsJsonObject();
            var request = withLease(op("destroy"), draft.get("lease").getAsString());
            request.add("destroyVersion", draft.get("destroyVersion"));
            var report = onClient(() -> AtelierClient.scratch(request)).join();
            require(!report.has("error") && !report.has("destroyConflict"),
                    "Could not release fixture lease: " + report);
        }
        noLeases();
    }

    private List<BlockState> overworld() {
        return server.submit(() -> {
            var world = server.overworld();
            require(server.getPlayerList().getPlayers().getFirst().level() == world,
                    "Ponder moved the fixture player out of the overworld");
            var states = new ArrayList<BlockState>();
            // Guard both unshifted scratch coordinates and placement relative to the player's selection.
            for (var pos : BlockPos.betweenClosed(BlockPos.ZERO, new BlockPos(15, 7, 15))) {
                states.add(world.getBlockState(pos));
            }
            for (var pos : BlockPos.betweenClosed(anchor.offset(-4, -2, -4), anchor.offset(15, 7, 15))) {
                states.add(world.getBlockState(pos));
            }
            return states;
        }).join();
    }

    private String translated(String suffix) {
        String key = LANG + suffix;
        String text = onClient(() -> I18n.get(key));
        require(!key.equals(text) && !text.isBlank(), "Missing Create Fly translation " + key);
        return text;
    }

    private <T> T onClient(Supplier<T> action) {
        return CompletableFuture.supplyAsync(action, client).join();
    }

    private JsonObject ok(JsonObject args) {
        var reply = rpc(args);
        var data = body(reply);
        require(!reply.has("isError") && !data.has("error") && !data.has("halted"), args + " failed: " + reply);
        require(!data.has("lesson") && !data.has("palette") && !data.has("frames"), "Leaked internal lesson: " + data);
        return data;
    }

    private JsonObject rejected(JsonObject args) {
        var reply = rpc(args);
        var data = body(reply);
        require(reply.has("isError") && reply.get("isError").getAsBoolean() && data.has("error"),
                "Expected a tool error for " + args + ": " + reply);
        String text = data.toString();
        require(Set.of("lesson", "palette", "frames", "ponder", "blocks", "updates", "entities", "snbt").stream()
                .noneMatch(data::has) && !text.contains(EDIT) && !text.contains(STRAY),
                "Scratch error exposed lesson or edited plot data: " + text);
        return data;
    }

    private static void missing(JsonObject error) {
        String message = error.get("error").getAsString().toLowerCase(Locale.ROOT);
        require((message.contains("create") || message.contains("ponder")) && (message.contains("unavailable")
                || message.contains("install") || message.contains("not loaded") || message.contains("requires")),
                "Missing runtime was not identified: " + error);
    }

    private JsonObject rpc(JsonObject args) {
        var params = new JsonObject();
        params.addProperty("name", TOOL);
        params.add("arguments", args);
        var metadata = new JsonObject();
        metadata.addProperty("sessionId", caller);
        metadata.addProperty("io.modelcontextprotocol/protocolVersion", VERSION);
        metadata.add("io.modelcontextprotocol/clientCapabilities", new JsonObject());
        params.add("_meta", metadata);
        int id = ++sequence;
        var request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", id);
        request.addProperty("method", "tools/call");
        request.add("params", params);
        var call = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/json").header("MCP-Protocol-Version", VERSION)
                .header("Mcp-Method", "tools/call").header("Mcp-Name", TOOL)
                .POST(HttpRequest.BodyPublishers.ofString(request.toString())).build();
        try {
            var reply = http.send(call, HttpResponse.BodyHandlers.ofString());
            require(reply.statusCode() == 200, "MCP HTTP " + reply.statusCode() + " for " + args + ": " + reply.body());
            var rpc = json(reply.body());
            require(request.get("id").equals(rpc.get("id")) && rpc.has("result"), args + ": " + rpc);
            return rpc.getAsJsonObject("result");
        } catch (IOException failure) {
            throw new UncheckedIOException("Ponder MCP request failed: " + args, failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Ponder MCP request interrupted: " + args, failure);
        }
    }

    private static JsonObject body(JsonObject result) {
        var content = result.getAsJsonArray("content");
        require(content != null && content.size() == 1, "Expected one scratch response: " + result);
        return json(content.get(0).getAsJsonObject().get("text").getAsString());
    }

    private static JsonObject json(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    private static JsonObject op(String op) {
        var args = new JsonObject();
        args.addProperty("op", op);
        return args;
    }

    private static JsonObject ponder(String action) {
        var args = op("ponder");
        args.addProperty("action", action);
        return args;
    }

    private static JsonObject withLease(JsonObject args, String lease) {
        args.addProperty("lease", lease);
        return args;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
