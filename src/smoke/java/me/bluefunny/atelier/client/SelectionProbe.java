package me.bluefunny.atelier.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.client.Minecraft;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.chunk.LevelChunkSection;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.axiom.AxiomRunner;
import me.bluefunny.atelier.client.axiom.ToolBehaviorChecks;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;

/** Exercise the real client canvas, its server projection, and the approved world writes. */
public final class SelectionProbe {
    private static final int LIMIT = 65_536;
    private static final int CLASSES = 50;
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState FENCE = Blocks.OAK_FENCE.defaultBlockState();
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState BASALT = Blocks.BASALT.defaultBlockState();
    private static final BlockState WHITE = Blocks.WHITE_CONCRETE.defaultBlockState();
    private static final BlockState BLUE = Blocks.BLUE_CONCRETE.defaultBlockState();
    private static final String SPLIT = "Protection would split a grouped Axiom edit. No changes staged.";
    private static final int FIXTURE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    private final UUID claim = UUID.randomUUID();
    private final ScopeProbe.FixtureModel model = new ScopeProbe.FixtureModel();
    private final ReplayProbe replay = new ReplayProbe();
    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private final Map<LevelChunkSection, List<Holder<Biome>>> biomesBefore = new HashMap<>();
    private final Map<String, Integer> expectedStates = new HashMap<>();
    private final Map<String, Integer> expectedBiomes = new HashMap<>();
    private final Map<String, Integer> expectedBlocks = new HashMap<>();
    private AtelierSession session;
    private MinecraftServer server;
    private CompletableFuture<?> pending;
    private String label = "startup";
    private String conversation;
    private BlockPos base;
    private BlockBox work;
    private BlockBox stats;
    private boolean workOwned;
    private boolean statsOwned;
    private boolean complete;
    private int ticks;
    private Review currentReview;
    private BlockPos chestFixture;
    private int projectAnchor;
    private JsonObject strokeSelector;
    private JsonObject connectedSelector;

    private record Step(String label, BooleanSupplier run) {
    }

    private enum Abandonment {
        DISCARD,
        INTERRUPT,
        DENY
    }

    private static final class Review {
        String version;
        String action;
        boolean complete;

        JsonObject control() {
            var args = new JsonObject();
            args.addProperty("version", version);
            args.add("actions", AtelierPackets.designActions(Set.of(action)));
            return args;
        }
    }

    private static final class Rejection {
        final Review review = new Review();
        JsonObject edit;
        JsonObject presentation;

        void verify(String error) {
            failed(edit, error);
            failed(presentation, "Wait for the current design changes before reviewing it");
            review.complete = true;
        }
    }

    public boolean tick(Minecraft client) {
        try {
            require(client.isSameThread(), "Not on the client thread");
            if (complete) {
                return true;
            }
            if (++ticks >= 1200) {
                throw new AssertionError("Timed out at " + label + (session == null
                        ? ""
                        : ": busy=" + session.busy()
                                + ", building=" + session.results().building() + ", verifying="
                                + session.results().verifying()
                                + ", draft=" + session.design().hasDraft() + ", claimed=" + session.results().claimed()
                                + ", task=" + session.tasks().running() + ", phase=" + session.results().phase()
                                + ", readable=" + session.reviewAccessible() + ", paused=" + client.isPaused()
                                + ", linkIdle=" + session.link().idle() + ", stepsLeft=" + steps.size()));
            }
            if (session == null) {
                if (client.getSingleplayerServer() == null || client.player == null || client.level == null
                        || AtelierClient.workLevel() != client.level) {
                    return false;
                }

                var active = AtelierClient.session();
                if (!active.link().idle() || active.busy() || active.results().active()) {
                    return false;
                }

                require(!active.design().hasDraft() && !active.constructionPaused(), "Selection needs an idle design");
                require(!active.ready(), "Selection probe needs its own local connection");
                active.connectApi(model);
                start(client, active);
            }
            // The local model must end notification turns; it cannot answer a player question.
            if (model.waiting()) {
                model.answer();
            }
            if (pending != null) {
                if (!pending.isDone()) {
                    return false;
                }
                pending.join();
                pending = null;
            }
            if (steps.isEmpty()) {
                session.disconnect();
                complete = true;
                return true;
            }

            var next = steps.getFirst();
            label = next.label();
            if (next.run().getAsBoolean()) {
                steps.removeFirst();
            }
            return false;
        } catch (RuntimeException | AssertionError failure) {
            if (session != null) {
                server.execute(() -> {
                    restoreStats(server.overworld());
                    clearChestFixture(server.overworld());
                    if (workOwned) {
                        put(server.overworld(), work, Map.of());
                    }
                });
                if (conversation.equals(session.scope)) {
                    session.design().discard();
                    if (currentReview != null && currentReview.version != null && !currentReview.complete) {
                        var discard = new JsonObject();
                        discard.addProperty("version", currentReview.version);
                        discard.addProperty("conversation", conversation);
                        session.link().call("design_discard", discard);
                    }
                }
                session.link().call("selection_claim", claim(false));
                session.disconnect();
            }
            throw new AssertionError("Selection probe: " + label, failure);
        }
    }

    private Runnable verifyEntityTick;
    private long earliestEntityTick;

    private void start(Minecraft client, AtelierSession active) {
        session = active;
        conversation = session.scope;
        server = client.getSingleplayerServer();
        var player = client.player.blockPosition();
        var origin = new BlockPos(player.getX() & ~15, 206, player.getZ() & ~15);
        base = origin.offset(2, 0, 2);
        work = BlockBox.of(base.below(6), base.offset(14, 4, 10));
        var statsOrigin = origin.above(6);
        stats = BlockBox.of(statsOrigin, statsOrigin.offset(31, 0, 27));

        var independent = new AssertionError("Independent tool behavior assertions");
        step("verify editor operations against independent cell and state fixtures", () -> {
            try {
                ToolBehaviorChecks.run();
            } catch (AssertionError | RuntimeException failure) {
                // These checks use in-memory canvases. Still exercise the live server in the same launch.
                failure.printStackTrace();
                independent.addSuppressed(failure);
            }
        });
        step("check blueprint fidelity", ArchiveFidelityChecks::run);
        step("check ordinary and display entity approvals", () -> onServer(level -> {
            try {
                verifyEntityTick = me.bluefunny.atelier.server.EntityScenarios.begin(
                        server.getPlayerList().getPlayers().getFirst(), origin.offset(8, 22, 8));
                earliestEntityTick = level.getGameTime() + 2;
            } catch (RuntimeException | AssertionError failure) {
                // This fixture owns a different site and conversation from the block tests below.
                failure.printStackTrace();
                independent.addSuppressed(failure);
            }
        }));
        steps.add(new Step("check display group after entity ticks", () -> {
            if (verifyEntityTick == null) {
                return true;
            }
            onServer(level -> {
                if (level.getGameTime() >= earliestEntityTick) {
                    verifyEntityTick.run();
                    verifyEntityTick = null;
                }
            });
            return false;
        }));
        step("check persistent names across dimensions", () -> PersistentNameChecks.run(client.level));
        step("check persistence decision cards",
                () -> pending = PersistentNameChecks.verifyDecisionCards(session, origin.offset(36, 13, 30)));
        step("check idle read-only decisions", () -> pending = idleReadOnly(base));
        step("check clear work area", () -> onServer(level -> {
            checkWorld(level, work, Map.of());
            workOwned = true;
        }));
        packet("claim construction area", "selection_claim", () -> claim(true), SelectionProbe::ok);
        connectionShape("air only", "'air'", false);
        connectionShape("nonmatching fence property", "['air','oak_fence[west=true]']", false);
        connectionShape("matching fence property", "['air','oak_fence[west=false]']", true);
        shapes();
        stroke();
        morphology();
        floodCheck();
        updateBlocks();
        colourOperations();
        terrainBrushes();
        gravity();
        snowAndFluid();
        statistics();
        connected(origin);
        step("check construction fixture cleanup", () -> onServer(level -> checkWorld(level, work, Map.of())));
        packet("release construction area", "selection_claim", () -> claim(false), SelectionProbe::ok);
        steps.add(new Step("read-only replay in the active conversation", () -> replay.tick(client, session)));
        for (var mode : Abandonment.values()) {
            abandonReadOnly(client, mode);
        }
        step("check independent assertions", () -> {
            if (independent.getSuppressed().length != 0) {
                throw independent;
            }
        });
    }

    private CompletableFuture<Void> idleReadOnly(BlockPos point) {
        var anchors = session.anchors();
        require(anchors.add(point), "Could not create an idle writable selection");
        var original = anchors.find(anchors.lastId());
        require(anchors.add(point.south()), "Could not create an unrelated writable selection");
        var other = anchors.find(anchors.lastId());
        return session.accessReady().thenCompose(ignored -> {
            var refusal = ReadOnlyDecisionChecks.request(session, original);
            ReadOnlyDecisionChecks.pending(session, original, refusal).answer(1);
            ReadOnlyDecisionChecks.receipt(refusal.join(), original, false, false);
            var expired = ReadOnlyDecisionChecks.request(session, original);
            var stale = ReadOnlyDecisionChecks.pending(session, original, expired);
            require(anchors.rename(original, "Revised read-only request fixture"),
                    "Could not revise the idle selection");
            stale.answer(0);
            require(expired.isDone() && expired.join().has("isError") && session.team().question() == null
                    && session.lines().getLast().status().equals("expired")
                    && anchors.permission(anchors.find(original.id())) == Anchors.Permission.WRITE,
                    "The expired idle request was applied or remained pending");
            return session.accessReady();
        }).thenCompose(ignored -> {
            var region = anchors.find(original.id());
            var approval = ReadOnlyDecisionChecks.request(session, region);
            ReadOnlyDecisionChecks.pending(session, region, approval).answer(0);
            return approval.thenAccept(reply -> {
                ReadOnlyDecisionChecks.receipt(reply, region, true, false);
                require(anchors.permission(region) == Anchors.Permission.READ && !anchors.locked(region)
                        && anchors.permission(other) == Anchors.Permission.WRITE && !session.constructionPaused(),
                        "Idle approval did not change exactly its named selection");
            });
        }).thenCompose(ignored -> {
            anchors.removeAnchor(anchors.find(original.id()));
            anchors.removeAnchor(other);
            return session.accessReady();
        });
    }

    private void abandonReadOnly(Minecraft client, Abandonment mode) {
        String name = "scheduled read-only / " + mode;
        var area = BlockBox.of(base, base.east(4));
        var fixture = new Object() {
            Anchors.Anchor region;
            Anchors.Anchor unrelated;
        };
        step(name + ": confirm a clear fixture", () -> onServer(level -> checkWorld(level, area, Map.of())));
        step(name + ": select a disposable writable site", () -> {
            var anchors = session.anchors();
            session.design().automatic(false);
            require(anchors.add(area.min()) && anchors.extend(area.max()), "Could not select the paced row");
            fixture.region = anchors.find(anchors.lastId());
            require(anchors.add(base.south()), "Could not add an unrelated selection");
            fixture.unrelated = anchors.find(anchors.lastId());
            pending = session.accessReady();
        });
        step(name + ": claim the real selection", () -> pending = session.invoke("atelier_action",
                json("{'op':'claim','regions':[" + fixture.region.id() + "]}")).thenAccept(reply -> {
                    ok(body(reply));
                    require(session.results().owns(fixture.region.id()), "Claim receipt did not lock the worksite");
                }));
        confirmWorld(name, area);
        step(name + ": stage a paced work plan", () -> pending = session.invoke("atelier_build", json("""
                {"options":{"pace":1,"interval":60},"parts":[{"from":%s,"to":%s,"block":"stone"}]}
                """.formatted(Values.point(area.min()), Values.point(area.max())))).thenAccept(reply -> {
            var edit = body(reply);
            ok(edit);
            require("preview".equals(Values.required(edit, "phase")), edit);
        }));
        step(name + ": present for the player", () -> pending = session.invoke("atelier_action",
                json("{'op':'present'}")).thenAccept(
                        reply -> require(Values.flag(body(reply), "awaitingPlayer", false),
                                reply)));
        step(name + ": approve the design only for a real stop", () -> {
            require(session.design().canApprove(), "No player design review");
            if (mode != Abandonment.DISCARD) {
                session.design().approve();
            }
        });
        steps.add(new Step(name + ": approve the separate permission request", () -> {
            if (!session.consentReady() || mode != Abandonment.DISCARD
                    && (!session.results().building() || placed(client, area) == 0)) {
                return false;
            }
            var receipt = ReadOnlyDecisionChecks.request(session, fixture.region);
            var question = ReadOnlyDecisionChecks.pending(session, fixture.region, receipt);
            pending = receipt.thenAccept(reply -> ReadOnlyDecisionChecks.receipt(reply, fixture.region, false, true));
            question.answer(0);
            return true;
        }));
        step(name + ": abandon without a successful verification", () -> {
            var anchors = session.anchors();
            require(anchors.permission(fixture.region) == Anchors.Permission.WRITE && anchors.locked(fixture.region)
                    && !session.constructionPaused(), "The appointment changed access or stopped work early");
            int written = placed(client, area);
            if (mode == Abandonment.DISCARD) {
                require(written == 0 && session.design().canApprove(), "Unaccepted design already wrote to the world");
                session.design().discard();
            } else {
                require(written > 0 && written < 5 && session.results().building(), "No running write to stop");
                if (mode == Abandonment.DENY) {
                    anchors.permission(fixture.region, Anchors.Permission.DENY);
                    require(anchors.permission(fixture.region) == Anchors.Permission.DENY,
                            "The live permission change to DENY did not take effect");
                } else {
                    session.interrupt();
                }
                require(session.constructionPaused(), "Player stop did not immediately pause construction");
            }
        });
        steps.add(new Step(name + ": verify release without applying the old appointment", () -> {
            var anchors = session.anchors();
            if (session.busy() || session.results().active() || session.design().hasDraft()
                    || anchors.hasLocks() || !session.link().idle()) {
                return false;
            }
            var expected = mode == Abandonment.DENY ? Anchors.Permission.DENY : Anchors.Permission.WRITE;
            require(anchors.permission(fixture.region) == expected
                    && anchors.permission(fixture.unrelated) == Anchors.Permission.WRITE,
                    "An abandoned appointment weakened DENY or changed a writable selection");
            onServer(level -> {
                int written = 0;
                for (var cell : BlockPos.betweenClosed(area.min(), area.max())) {
                    var state = level.getBlockState(cell);
                    if (state == STONE) {
                        written++;
                    } else {
                        require(state == AIR, "Unexpected state after abandonment at " + cell);
                    }
                }
                require(mode == Abandonment.DISCARD ? written == 0 : written > 0 && written < 5,
                        "Abandoned work reached an unexpected total: " + written);
                put(level, area, Map.of());
            });
            return true;
        }));
        steps.add(new Step(name + ": remove the two disposable selections", () -> {
            var anchors = session.anchors();
            anchors.removeAnchor(fixture.region);
            anchors.removeAnchor(fixture.unrelated);
            pending = session.accessReady();
            return true;
        }));
        if (mode != Abandonment.DISCARD) {
            steps.add(new Step(name + ": start a fresh player instruction", () -> {
                require(session.send("The stopped fixture has been removed."), "Could not send fresh player input");
                return true;
            }));
            steps.add(new Step(name + ": wait for the new instruction to clear the pause",
                    () -> !session.constructionPaused() && !session.busy()));
        }
    }

    private static int placed(Minecraft client, BlockBox area) {
        int count = 0;
        for (var cell : BlockPos.betweenClosed(area.min(), area.max())) {
            if (client.level.getBlockState(cell).is(Blocks.STONE)) {
                count++;
            }
        }
        return count;
    }

    private JsonObject claim(boolean acquire) {
        var args = new JsonObject();
        args.addProperty("task", claim.toString());
        args.addProperty("conversation", conversation);
        var regions = new JsonArray();
        if (acquire) {
            var region = Values.box(work);
            region.addProperty("id", 1);
            regions.add(region);
        }
        args.add("regions", regions);
        return args;
    }

    private void connectionShape(String name, String only, boolean allowFence) {
        var target = base.offset(2, 1, 2);
        var fence = target.east();
        var area = BlockBox.of(target.west(), fence.east());
        var config = shape(target, 1, 1);
        config.add("only", JsonParser.parseString(only));
        Map<BlockPos, BlockState> before = Map.of(fence, FENCE);
        var after = Map.of(target, GOLD, fence, FENCE.setValue(FenceBlock.WEST, allowFence));
        build("shape beside a fence: " + name, "axiom_edit", () -> canvas("shape", area, config), area, before, after);
    }

    private void shapes() {
        var center = base.offset(8, 1, 5);
        var area = BlockBox.of(center.offset(-4, 0, -3), center.offset(4, 0, 3));
        var config = shape(center, 6, 4);
        config.addProperty("centerEvenDiameters", false);
        config.add("only", json("{'only':['oak_stairs[facing=east,half=top]','stone','air']}").get("only"));
        var off = Set.copyOf(NativeShape.calculate(config));
        var centered = config.deepCopy();
        centered.remove("centerEvenDiameters");
        var on = Set.copyOf(NativeShape.calculate(centered));
        var shared = off.stream().filter(on::contains).sorted().toList();
        require(shared.size() >= 4 && !off.equals(on), "Even shape did not offer distinct placements");

        var stair = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
        var top = stair.setValue(StairBlock.HALF, Half.TOP);
        var before = Map.of(shared.get(0), top, shared.get(1), top.setValue(StairBlock.FACING, Direction.WEST),
                shared.get(2), stair, shared.get(3), Blocks.STONE.defaultBlockState());
        var expected = new HashMap<>(before);
        for (var pos : off) {
            if (!pos.equals(shared.get(1)) && !pos.equals(shared.get(2))) {
                expected.put(pos, GOLD);
            }
        }
        build("Axiom shape using even alignment and explicit state alternatives", "axiom_edit",
                () -> canvas("shape", area, config), area, before, expected);

        var standalone = config.deepCopy();
        var options = new JsonObject();
        options.add("only", standalone.remove("only"));
        options.add("centerEvenDiameters", standalone.remove("centerEvenDiameters"));
        standalone.add("options", options);
        build("standalone shape with the same options", "shape", standalone::deepCopy, area, before, expected);

        var plane = shape(center, 5, 5);
        plane.addProperty("type", "disk");
        var planeArea = BlockBox.of(center.offset(-2, -1, -2), center.offset(2, 1, 2));
        var disk = new HashMap<BlockPos, BlockState>();
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                if (Math.abs(x) != 2 || Math.abs(z) != 2) {
                    disk.put(center.offset(x, 0, z), GOLD);
                }
            }
        }
        build("E19: land a flat disk without corners", "axiom_edit", () -> canvas("shape", planeArea, plane),
                planeArea, Map.of(), disk);

        var pivot = base.offset(6, -1, 5);
        var terrain = pivot.east(3);
        var surrounding = BlockBox.of(pivot.offset(-5, -5, -5), pivot.offset(5, 5, 5));
        var fusion = shape(pivot, 3, 3);
        fusion.add("size", Values.point(new BlockPos(3, 3, 3)));
        fusion.addProperty("metaballRange", 2);
        var fused = new HashMap<BlockPos, BlockState>();
        for (var pos : BlockPos.betweenClosed(pivot.offset(-1, -1, -1), pivot.offset(1, 1, 1))) {
            fused.put(pos.immutable(), GOLD);
        }
        var bridge = pivot.east(2);
        for (var pos : List.of(bridge, bridge.north(), bridge.south(), bridge.above(), bridge.below())) {
            fused.put(pos, GOLD);
        }
        fused.put(terrain, STONE);
        build("E19: fuse a cube with nearby terrain and undo just the 32 new cells", "axiom_edit",
                () -> canvas("shape", surrounding, fusion), surrounding, Map.of(terrain, STONE), fused, true);

        var occupied = new HashMap<>(fused);
        occupied.put(pivot, Blocks.BEDROCK.defaultBlockState());
        build("E19: keep a different material inside the fused shape", "axiom_edit",
                () -> canvas("shape", surrounding, fusion), surrounding,
                Map.of(terrain, STONE, pivot, Blocks.BEDROCK.defaultBlockState()), occupied, true);
        var mirror = json("{op:'task_symmetry',config:{mode:'set',axes:'x'}}");
        var settings = mirror.getAsJsonObject("config");
        settings.add("area", Values.box(surrounding));
        var axis = new JsonArray();
        axis.add(pivot.getX() + 2);
        axis.add(pivot.getY() + .5);
        axis.add(pivot.getZ() + .5);
        settings.add("center", axis);
        step("E19: enable a mirror into existing terrain", () -> pending = session.invoke("atelier_axiom_query", mirror)
                .thenAccept(reply -> require(body(reply).get("active").getAsBoolean(), reply)));
        rejectFixture("E19: a mirrored fusion cannot replace terrain", surrounding, Map.of(terrain, STONE),
                () -> canvas("shape", surrounding, fusion),
                "blocked by the destination filter at " + terrain.toShortString());
        step("E19: clear the mirror", () -> pending = session.invoke("atelier_axiom_query",
                json("{op:'task_symmetry',config:{mode:'clear'}}"))
                .thenAccept(reply -> require(!body(reply).get("active").getAsBoolean(), reply)));
    }

    private void stroke() {
        var row = base.offset(0, 3, 2);
        var area = BlockBox.of(row, row.east(12));
        var initial = selector("freehand_select", stroke(row, row.east(5)));
        var add = combine("add", selector("freehand_select", stroke(row.east(7), row.east(11))));
        var remove = combine("subtract", boxSelector(row.east(3), row.east(8)));
        var invert = combine("intersect", boxSelector(row.east(10), row.east(10)));
        invert.addProperty("invert", true);
        var noop = combine("add", boxSelector(row, row));
        int padding = AxiomTool.MAX_SELECTOR_STEPS - 4;
        var full = boxSelector(row.east(12), row.east(12));
        var fullSteps = new JsonArray();
        for (int i = 0; i < padding; i++) {
            fullSteps.add(noop);
        }
        fullSteps.add(combine("replace", initial.deepCopy()));
        fullSteps.add(add);
        fullSteps.add(remove);
        fullSteps.add(invert);
        full.add("steps", fullSteps);

        var query = canvas("freehand_select", area, stroke(row.east(1), row.east(10)));
        query.add("selector", full);
        var cells = Set.of(row.east(1), row.east(2), row.east(9));
        step("composed strokes and inverted intersection", () -> pending = query(query).thenAccept(reply -> {
            smallSelection(reply, cells);
            strokeSelector = reply.getAsJsonObject("selector");
            require(strokeSelector != null, reply);
        }));
        step("refill the returned selector", () -> {
            var replay = canvas("box_select", area, new JsonObject());
            replay.add("selector", strokeSelector);
            pending = query(replay).thenAccept(reply -> smallSelection(reply, cells));
        });

        var saturated = initial.deepCopy();
        var saturatedSteps = new JsonArray();
        for (int i = 0; i <= padding; i++) {
            saturatedSteps.add(noop);
        }
        saturatedSteps.add(add);
        saturatedSteps.add(remove);
        saturatedSteps.add(invert);
        saturated.add("steps", saturatedSteps);
        var unavailable = query.deepCopy();
        unavailable.add("selector", saturated);
        step("intersection that cannot be appended", () -> pending = query(unavailable).thenAccept(reply -> {
            smallSelection(reply, cells);
            require(!reply.has("selector") && reply.has("selectorUnavailable"), reply);
        }));

        var changes = new HashMap<BlockPos, BlockState>();
        cells.forEach(pos -> changes.put(pos, GOLD));
        build("construction with the returned stroke selector", "axiom_edit", () -> {
            var fill = canvas("fill", area, json("{'block':'gold_block'}"));
            fill.add("selector", strokeSelector);
            return fill;
        }, area, Map.of(), changes);
    }

    private void morphology() {
        var center = base.offset(4, 2, 4);
        var area = BlockBox.of(center.offset(-2, -2, -2), center.offset(2, 2, 2));
        var query = canvas("expand", area, json("{'amount':1}"));
        query.add("selector", boxSelector(center, center));
        var expected = new HashMap<BlockPos, BlockState>();
        for (var p : BlockPos.betweenClosed(center.offset(-1, -1, -1), center.offset(1, 1, 1))) {
            if (p.getX() == center.getX() || p.getY() == center.getY() || p.getZ() == center.getZ()) {
                expected.put(p.immutable(), GOLD);
            }
        }
        var fill = canvas("fill", area, json("{'block':'gold_block'}"));
        step("query spherical selection as a read-only expression", () -> pending = query(query).thenAccept(reply -> {
            ok(reply);
            require(reply.get("count").getAsInt() == 19 && !reply.has("data") && reply.has("snapshot"), reply);
            fill.add("selector", reply.getAsJsonObject("selector"));
        }));
        build("reuse spherical selection without filling the eight corners", "axiom_edit", fill::deepCopy,
                area, Map.of(), expected);

        var hit = center.below();
        var extrusion = pointConfig(hit, "{'direction':'up','count':3}");
        build("stop an extruded column at the wall", "axiom_edit", () -> canvas("extrude", area, extrusion), area,
                Map.of(hit, STONE, center.above(), GOLD), Map.of(hit, STONE, center, STONE, center.above(), GOLD));

        // Seed a non-air state in this same section before writing void air. The row below
        // the section boundary cannot keep this section nonempty during installation or cleanup.
        var sentinel = BlockBox.of(center, center.above(2));
        rejectFixture("B05: reject a real void-air destination", sentinel,
                Map.of(center, STONE, center.above(), Blocks.VOID_AIR.defaultBlockState(), center.above(2), GOLD),
                () -> canvas("builder_extrude", sentinel, pointConfig(center, "{'direction':'up'}")),
                "The requested extrusion face is not exposed at " + center.toShortString());
    }

    private void floodCheck() {
        var start = base.offset(8, 2, 5);
        var outlet = start.east(2);
        var area = BlockBox.of(start.offset(-1, -1, -1), outlet.south());
        var fixture = new HashMap<BlockPos, BlockState>();
        fixture.put(start.west(), STONE);
        fixture.put(start.east(), Blocks.SHORT_GRASS.defaultBlockState());
        fixture.put(start.east().below(), Blocks.DIRT.defaultBlockState());
        for (int x = 0; x <= 2; x++) {
            fixture.put(start.east(x).north(), STONE);
            fixture.put(start.east(x).south(), STONE);
        }

        String name = "E22: read-only flood check crosses short grass to the boundary";
        step(name + ": install fixture", () -> onServer(level -> installFixture(level, area, fixture)));
        var list = json("{'op':'list'}");
        list.addProperty("conversation", conversation);
        step(name, () -> {
            require(!session.design().hasDraft(), "Flood check requires an idle design");
            pending = session.link().call("atelier_action", list).thenCompose(before -> {
                ok(before);
                require(before.get("planning").getAsInt() == 0, before);
                var args = canvas("flood_check", area,
                        pointConfig(start, "{'block':'stone','down':false,'up':false,'horizontal':true}"));
                return query(args).thenCompose(reply -> {
                    ok(reply);
                    require("open".equals(Values.required(reply, "status"))
                            && reply.get("reached").getAsInt() == 3 && reply.get("touchesBoundary").getAsBoolean()
                            && !reply.get("truncated").getAsBoolean() && !reply.get("unknown").getAsBoolean()
                            && Values.points(reply, "boundarySample").equals(List.of(outlet))
                            && !reply.has("design") && !reply.has("action") && !session.design().hasDraft(), reply);
                    return session.link().call("atelier_action", list);
                }).thenAccept(after -> {
                    ok(after);
                    require(after.get("planning").getAsInt() == 0 && before.get("total").equals(after.get("total")),
                            after);
                });
            });
        });
        step(name + ": verify world and clean up", () -> onServer(level -> checkAndClear(level, area, fixture)));

        var room = BlockBox.of(start.offset(-1, -1, -1), start.offset(1, 1, 1));
        var walls = new HashMap<BlockPos, BlockState>();
        for (var face : Direction.values()) {
            walls.put(start.relative(face), STONE);
        }
        walls.put(start.east(), Blocks.VOID_AIR.defaultBlockState());
        step("E22: install a room with an unreadable east outlet",
                () -> onServer(level -> installFixture(level, room, walls)));
        for (var scope : List.of("unrestricted", "center", "both", "intersection")) {
            step("E22: check unknown outlet with scope " + scope, () -> {
                var args = canvas("flood_check", room, pointConfig(start, "{'block':'stone'}"));
                boolean unknown = scope.equals("unrestricted") || scope.equals("both");
                if (!scope.equals("unrestricted")) {
                    var box = boxSelector(start, unknown ? start.east() : start);
                    if (scope.equals("intersection")) {
                        var steps = new JsonArray();
                        steps.add(combine("intersect", selector("mask", json("{match:'minecraft:air'}"))));
                        box.add("steps", steps);
                    }
                    args.add("selector", box);
                }
                pending = query(args).thenAccept(reply -> {
                    ok(reply);
                    require((unknown ? "indeterminate" : "contained_in_workspace")
                            .equals(Values.required(reply, "status"))
                            && reply.get("reached").getAsInt() == 1 && reply.get("unknown").getAsBoolean() == unknown
                            && !reply.get("truncated").getAsBoolean() && !reply.get("touchesBoundary").getAsBoolean()
                            && !reply.has("design") && !reply.has("action") && !session.design().hasDraft(), reply);
                });
            });
        }
        step("E22: restore the unchanged room", () -> onServer(level -> checkAndClear(level, room, walls)));
    }

    private void updateBlocks() {
        var center = base.offset(8, 2, 5);
        var area = BlockBox.of(center.offset(-1, -1, -1), center.offset(1, 1, 1));
        var before = Map.of(center.west(), FENCE, center, FENCE, center.east(), FENCE);
        var connected = FENCE.setValue(FenceBlock.WEST, true).setValue(FenceBlock.EAST, true);
        var after = Map.of(center.west(), FENCE, center, connected, center.east(), FENCE);
        build("O19: update only the selected fence", "axiom_edit", () -> {
            var args = canvas("update_blocks", area, new JsonObject());
            args.add("selector", boxSelector(center, center));
            return args;
        }, area, before, after, true);
    }

    private void colourOperations() {
        var center = base.offset(8, 2, 5);
        var single = BlockBox.of(center);
        build("O10: place a single white colour in the field", "axiom_edit",
                () -> canvas("generate_colour_field", single, json("{'block':'white_concrete'}")),
                single, Map.of(center, STONE), Map.of(center, WHITE));

        var right = center.east();
        var pair = BlockBox.of(center, right);
        var pairBefore = Map.of(center, STONE, right, Blocks.DIRT.defaultBlockState());
        Supplier<JsonObject> field = () -> canvas("generate_colour_field", pair, json("{'block':'white_concrete'}"));
        build("O10: replace dirt with white and clear unassigned stone", "axiom_edit",
                field, pair, pairBefore, Map.of(right, WHITE));
        rejectFixture("O10: material protection cannot leave a clearing-only field", pair, pairBefore,
                () -> withOption(field.get(), "protect", JsonParser.parseString("['dirt']")), SPLIT);

        var shadow = center.east(4);
        var lightCorner = center.offset(1, 1, 1);
        var darkCorner = shadow.offset(1, 1, 1);
        var otherCorner = shadow.offset(-1, 1, -1);
        var area = BlockBox.of(center.offset(-1, -1, -1), shadow.offset(1, 1, 1));
        var before = Map.of(center, STONE, shadow, STONE, lightCorner, STONE, darkCorner, STONE, otherCorner, STONE);
        var after = Map.of(center, WHITE, shadow, BLUE, lightCorner, STONE, darkCorner, STONE, otherCorner, STONE);
        build("O12: shade stone from unselected halo blocks", "axiom_edit", () -> {
            // One blocked halo cell leaves 25/26 light; two leave 24/26. The cutoff lies between them.
            var args = canvas("autoshade", area, json("""
                    {'palette':['blue_concrete','white_concrete'],'paletteWeights':[0.95,0.05],
                     'sunlight':false,'ambientOcclusion':true,'dither':0}
                    """));
            var selection = boxSelector(center, center);
            var extras = new JsonArray();
            extras.add(combine("add", boxSelector(shadow, shadow)));
            selection.add("steps", extras);
            args.add("selector", selection);
            return args;
        }, area, before, after);
    }

    private void terrainBrushes() {
        var center = base.offset(8, 2, 5);
        var area = BlockBox.of(center.offset(-2, -2, -2), center.offset(2, 2, 2));
        build("E14: place basalt at the single rock brush point", "axiom_edit",
                () -> rock(area, center), area, Map.of(), Map.of(center, BASALT));

        var log = Blocks.OAK_LOG.defaultBlockState();
        build("E13: sculpt one voxel from the neighboring log", "axiom_edit",
                () -> canvas("sculpt_draw", area,
                        stroke(center, 1, "{'strength':1.5,'denoise':false}")),
                area, Map.of(center.west(), log), Map.of(center.west(), log, center, log));

        var rough = new HashMap<BlockPos, BlockState>();
        rough.put(center, STONE);
        for (var side : Direction.values()) {
            rough.put(center.relative(side), STONE);
        }
        build("E28: roughen one stone into its six face neighbors", "axiom_edit",
                () -> canvas("roughen", area,
                        stroke(center, 0, "{'ratio':1,'minFaces':1,'addBlocks':true,'removeBlocks':false}")),
                area, Map.of(center, STONE), rough);

        var right = center.east();
        var outside = right.east();
        var red = Blocks.RED_CONCRETE.defaultBlockState();
        var before = Map.of(center, red, right, BLUE, outside, WHITE);
        var after = Map.of(center, BLUE, right, red, outside, WHITE);
        Supplier<JsonObject> spread = () -> {
            var settings = stroke(center, 0, "{'mode':'spread','seed':0,'distance':1,'spreadPower':16}");
            settings.getAsJsonArray("points").add(Values.point(right));
            return canvas("blend", area, settings);
        };
        build("E29: swap the red and blue pair without touching the white neighbor", "axiom_edit",
                spread, area, before, after);

        rejectFixture("E29: options.protect cannot split the swap", area, before,
                () -> withOption(spread.get(), "protect", singleCellMask(right)), SPLIT);
        rejectFixture("E29: options.tile containing only the red cell cannot split the swap", area, before,
                () -> withOption(spread.get(), "tile", Values.box(BlockBox.of(center))), SPLIT);
        rejectFixture("E29: options.select containing only the blue cell cannot split the swap", area, before,
                () -> withOption(spread.get(), "select", singleCellMask(right)), SPLIT);
    }

    private static JsonObject rock(BlockBox area, BlockPos point) {
        return canvas("rock", area, stroke(point, 0, """
                {'block':'basalt','noisiness':0,'smoothingStddev':0,'solidBlockInfluence':0,'replaceSolidBlocks':true}
                """));
    }

    private void gravity() {
        var landing = base.offset(8, 2, 5);
        var support = landing.below();
        var source = landing.above();
        var area = BlockBox.of(support, source);
        var before = Map.of(support, STONE, source, BASALT);
        Supplier<JsonObject> fall = () -> canvas("simulate_gravity", area, json("{'sourceMatch':'basalt'}"));
        String name = "O14: project protection cannot split a fall";
        step(name + ": install fixture and select a project", () -> {
            var anchors = session.anchors();
            require(anchors.add(landing), "Cannot create gravity project selection");
            projectAnchor = anchors.lastId();
            pending = session.accessReady()
                    .thenCompose(ignored -> server.submit(() -> installFixture(server.overworld(), area, before)));
        });
        projectProtection("put", landing);
        var protectedFall = rejectProposal(name, fall);
        projectProtection("remove", landing);
        step(name + ": release the fixture selection", () -> {
            var anchors = session.anchors();
            anchors.removeAnchor(anchors.find(projectAnchor));
            require(anchors.find(projectAnchor) == null, "Cannot remove gravity project selection");
            projectAnchor = 0;
            pending = session.accessReady();
        });
        step(name + ": verify rejection and unchanged column", () -> {
            protectedFall.verify(SPLIT);
            onServer(level -> checkAndClear(level, area, before));
        });
        build("O14: fall to the former protected cell after removal", "axiom_edit",
                fall, area, before, Map.of(support, STONE, landing, BASALT));

        var chest = Map.of(support, STONE, source, Blocks.CHEST.defaultBlockState());
        step("install a real chest with inventory", () -> onServer(level -> {
            installFixture(level, area, chest);
            chestFixture = source;
            var entity = chest(level, source);
            entity.setItem(0, new ItemStack(Items.DIAMOND, 3));
            entity.setChanged();
        }));
        var blockedRock = rejectProposal("E14: actual chest blocks a rock brush", () -> rock(area, source));
        step("E14: verify the rejection preserved the inventory and column", () -> {
            blockedRock.verify("Cannot preserve block entity data at " + source.toShortString());
            onServer(level -> checkChestFixture(level, area, chest, source));
        });
        var blockedEntity = rejectProposal("O14: actual chest blocks a state-only move",
                () -> canvas("simulate_gravity", area, json("{'sourceMatch':'chest'}")));
        step("O14: distinguish a present entity from missing or unknown data", () -> {
            blockedEntity.verify("has a block entity whose data cannot be moved");
            onServer(level -> {
                checkChestFixture(level, area, chest, source);
                clearChestFixture(level);
                put(level, area, Map.of());
            });
        });
    }

    private void snowAndFluid() {
        var support = base.offset(8, 1, 5);
        var snow = support.above();
        var area = BlockBox.of(support.offset(-1, 0, -1), snow.offset(1, 0, 1));
        var snowy = Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, true);
        build("O17: place snow without changing protected, already snowy ground", "axiom_edit",
                () -> withOption(canvas("smooth_snow", area, new JsonObject()), "protect", singleCellMask(support)),
                area, Map.of(support, snowy), Map.of(support, snowy, snow, Blocks.SNOW.defaultBlockState()));

        var top = snow.above();
        var column = BlockBox.of(support, top);
        var floor = Map.of(support, STONE);
        Supplier<JsonObject> finite = () -> {
            // Twelve units in two seeds settle as eight in the lower cell and four in the upper one.
            var config = stroke(snow, 0, """
                    {'block':'water','amount':6,'infiniteSources':false,'removeFluidsWithoutSource':false}
                    """);
            config.getAsJsonArray("points").add(Values.point(top));
            return canvas("fluid_ball", column, config);
        };
        rejectFixture("E23: protecting the upper cell cannot split a finite fluid column", column, floor,
                () -> withOption(finite.get(), "protect", singleCellMask(top)), SPLIT);
        rejectFixture("E23: protecting the lower cell cannot split a finite fluid column", column, floor,
                () -> withOption(finite.get(), "protect", singleCellMask(snow)), SPLIT);
    }

    private void projectProtection(String operation, BlockPos cell) {
        var name = "SelectionProbe-" + claim;
        var state = new Object() {
            CompletableFuture<JsonObject> result;
            boolean approved;
        };
        steps.add(new Step(operation + " project protection", () -> {
            require(live(), "Conversation changed");
            if (state.result == null) {
                require(session.consentReady(), "No active session for project consent");
                require(session.team().question() == null, "An unrelated player question is pending");
                var args = json("{'kind':'protect'}");
                args.addProperty("op", operation);
                args.addProperty("name", name);
                args.addProperty("region", projectAnchor);
                if (operation.equals("put")) {
                    args.add("area", Values.box(BlockBox.of(cell)));
                }
                state.result = session.invoke("atelier_project", args);
            } else if (state.result.isDone()) {
                var reply = body(state.result.join());
                ok(reply);
                require(state.approved && name.equals(Values.required(reply, "name"))
                        && Values.box(reply.getAsJsonObject("area")).equals(BlockBox.of(cell))
                        && Values.flag(reply, "removed", false) == operation.equals("remove"), reply);
                return true;
            } else {
                var question = session.team().question();
                if (question != null) {
                    require(question.text().contains(name), "Unexpected player question");
                    state.approved = true;
                    question.answer(0);
                }
            }
            return false;
        }));
    }

    private void rejectFixture(String name, BlockBox area, Map<BlockPos, BlockState> before,
            Supplier<JsonObject> edit, String error) {
        step(name + ": install fixture", () -> onServer(level -> installFixture(level, area, before)));
        var rejection = rejectProposal(name, edit);
        step(name + ": verify rejection and unchanged world", () -> {
            rejection.verify(error);
            onServer(level -> checkAndClear(level, area, before));
        });
    }

    private Rejection rejectProposal(String name, Supplier<JsonObject> edit) {
        var result = new Rejection();
        step(name + ": submit the real canvas edit",
                () -> pending = stageCanvas(result.review, edit.get()).thenAccept(reply -> result.edit = reply));
        packet(name + ": check that no proposal can be presented", "design_present", result.review::control,
                reply -> result.presentation = reply);
        return result;
    }

    private static void failed(JsonObject reply, String error) {
        require(Values.text(reply, "error", "").contains(error), reply);
    }

    private static void checkChestFixture(ServerLevel level, BlockBox area, Map<BlockPos, BlockState> fixture,
            BlockPos source) {
        checkWorld(level, area, fixture);
        var item = chest(level, source).getItem(0);
        require(item.is(Items.DIAMOND) && item.getCount() == 3, "The chest inventory changed");
    }

    private static ChestBlockEntity chest(ServerLevel level, BlockPos pos) {
        if (level.getBlockEntity(pos) instanceof ChestBlockEntity chest) {
            return chest;
        }
        throw new AssertionError("Missing vanilla chest entity at " + pos);
    }

    private void clearChestFixture(ServerLevel level) {
        if (chestFixture != null) {
            if (level.getBlockEntity(chestFixture) instanceof ChestBlockEntity chest) {
                chest.clearContent();
            }
            chestFixture = null;
        }
    }

    private void statistics() {
        step("install independent state and biome classes", () -> onServer(this::placeStats));
        var query = canvas("analyze", stats, new JsonObject());
        step("first statistics and sample page", () -> pending = query(query).thenAccept(reply -> {
            statsPage(reply, 0, 16, 0);
            blockPage(reply, 0);
            require(reply.get("sampleNextOffset").getAsInt() == 16
                    && reply.get("stateNextOffset").getAsInt() == 48
                    && reply.get("biomeNextOffset").getAsInt() == 48
                    && reply.get("blockNextOffset").getAsInt() == 48, reply);
            query.addProperty("sampleOffset", reply.get("sampleNextOffset").getAsInt());
            query.addProperty("stateOffset", reply.get("stateNextOffset").getAsInt());
            query.addProperty("biomeOffset", reply.get("biomeNextOffset").getAsInt());
            query.addProperty("blockOffset", reply.get("blockNextOffset").getAsInt());
            query.addProperty("analysisVersion", Values.required(reply, "analysisVersion"));
        }));
        step("continue block classes without advancing the other cursors", () -> {
            var blocks = canvas("analyze", stats, new JsonObject());
            blocks.add("blockOffset", query.get("blockOffset"));
            blocks.add("analysisVersion", query.get("analysisVersion"));
            pending = query(blocks).thenAccept(reply -> {
                statsPage(reply, 0, 16, 0);
                blockPage(reply, 48);
                require(!reply.has("blockNextOffset") && reply.get("stateNextOffset").getAsInt() == 48
                        && reply.get("biomeNextOffset").getAsInt() == 48
                        && query.get("analysisVersion").equals(reply.get("analysisVersion")), reply);
            });
        });
        step("warn when paginating block classes without a version", () -> {
            var page = canvas("analyze", stats, new JsonObject());
            page.add("blockOffset", query.get("blockOffset"));
            pending = query(page).thenAccept(reply -> {
                statsPage(reply, 0, 16, 0);
                blockPage(reply, 48);
                require(!reply.has("blockNextOffset") && Values.flag(reply, "independentPage", false)
                        && !Values.required(reply, "pageNotice").isBlank(), reply);
            });
        });
        step("continue all four independent cursors", () -> pending = query(query).thenAccept(reply -> {
            statsPage(reply, 16, 16, 48);
            blockPage(reply, 48);
            require(reply.get("sampleNextOffset").getAsInt() == 32
                    && !reply.has("stateNextOffset") && !reply.has("biomeNextOffset") && !reply.has("blockNextOffset")
                    && query.get("analysisVersion").equals(reply.get("analysisVersion")), reply);
            query.addProperty("sampleOffset", stats.sizeX() * stats.sizeZ() - 3);
            query.addProperty("stateOffset", CLASSES + 1);
            query.addProperty("biomeOffset", CLASSES);
            query.addProperty("blockOffset", CLASSES + 1);
        }));
        step("last sample page and exhausted histograms", () -> pending = query(query).thenAccept(reply -> {
            int offset = stats.sizeX() * stats.sizeZ() - 3;
            statsPage(reply, offset, 3, CLASSES + 1);
            blockPage(reply, CLASSES + 1);
            require(!reply.has("sampleNextOffset") && !reply.has("stateNextOffset") && !reply.has("biomeNextOffset")
                    && !reply.has("blockNextOffset")
                    && query.get("analysisVersion").equals(reply.get("analysisVersion")), reply);
        }));
        step("change one observed block before reusing the first version", () -> onServer(level -> {
            var changed = stats.min();
            require(level.getBlockState(changed) == AIR
                    && level.setBlock(changed, Blocks.BEDROCK.defaultBlockState(), FIXTURE_FLAGS),
                    "Couldn't change the statistics fixture");
        }));
        step("reject block pagination after the live statistics change", () -> {
            var stale = canvas("analyze", stats, new JsonObject());
            stale.addProperty("blockOffset", 48);
            stale.add("analysisVersion", query.get("analysisVersion"));
            pending = query(stale).thenAccept(reply -> failed(reply, "Analysis changed. Restart pagination."));
        });
        step("report a fresh histogram without a version", () -> {
            var fresh = canvas("analyze", stats, new JsonObject());
            pending = query(fresh).thenAccept(reply -> {
                ok(reply);
                require(reply.get("distinctBlocks").getAsInt() == expectedBlocks.size() + 1
                        && reply.getAsJsonObject("blocks").get("minecraft:bedrock").getAsInt() == 1
                        && !Values.required(query, "analysisVersion").equals(Values.required(reply, "analysisVersion")),
                        reply);
            });
        });
        step("restore statistics fixture", () -> onServer(this::restoreStats));
    }

    private void placeStats(ServerLevel level) {
        checkWorld(level, stats, Map.of());
        statsOwned = true;
        var biomeTypes = level.registryAccess().lookupOrThrow(Registries.BIOME).listElements()
                .sorted(Comparator.comparing(biome -> biome.key().location().toString())).limit(CLASSES).toList();
        require(biomeTypes.size() == CLASSES, "Missing vanilla biome classes");
        var blocks = new ArrayList<BlockState>();
        for (String material : List.of("wool", "concrete", "terracotta")) {
            for (var dye : DyeColor.values()) {
                var id = ResourceLocation.withDefaultNamespace(dye.name().toLowerCase(Locale.ROOT) + "_" + material);
                blocks.add(BuiltInRegistries.BLOCK.get(id).defaultBlockState());
            }
        }
        blocks.add(Blocks.STONE.defaultBlockState());
        blocks.add(Blocks.GLASS.defaultBlockState());
        require(new HashSet<>(blocks).size() == CLASSES && !blocks.contains(AIR), "Missing block classes");

        var origin = stats.min();
        var sampler = level.getChunkSource().randomState().sampler();
        int cols = stats.sizeX() / 4;
        int rows = stats.sizeZ() / 4;
        int air = stats.sizeX() * stats.sizeZ() - cols * rows;
        expectedStates.put("minecraft:air", air);
        expectedBlocks.put("minecraft:air", air);
        for (int z = 0; z < rows; z++) {
            for (int x = 0; x < cols; x++) {
                int kind = (z * cols + x) % CLASSES;
                var state = blocks.get(kind);
                level.setBlock(origin.offset(4 * x + 1, 0, 4 * z + 1), state, FIXTURE_FLAGS);
                expectedStates.merge(BlockStateParser.serialize(state), 1, Integer::sum);
                expectedBlocks.merge(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(), 1, Integer::sum);
                expectedBiomes.merge(biomeTypes.get(kind).key().location().toString(), 16, Integer::sum);
            }
        }
        for (int z = 0; z < rows; z += 4) {
            for (int x = 0; x < cols; x += 4) {
                int qx = x;
                int qz = z;
                var chunk = level.getChunkAt(origin.offset(4 * x, 0, 4 * z));
                var section = chunk.getSection(chunk.getSectionIndex(origin.getY()));
                var prior = new ArrayList<Holder<Biome>>(64);
                for (int i = 0; i < 64; i++) {
                    prior.add(section.getNoiseBiome(i & 3, i >> 4, (i >> 2) & 3));
                }
                biomesBefore.put(section, prior);
                section.fillBiomesFromNoise(
                        (bx, by, bz, climate) -> by != ((origin.getY() & 15) >> 2) || qz + bz >= rows
                                ? prior.get((by << 4) | (bz << 2) | bx)
                                : biomeTypes.get(((qz + bz) * cols + qx + bx) % CLASSES),
                        sampler, 0, 0, 0);
            }
        }
    }

    private void restoreStats(ServerLevel level) {
        if (statsOwned) {
            put(level, stats, Map.of());
            var sampler = level.getChunkSource().randomState().sampler();
            biomesBefore.forEach((section, prior) -> section.fillBiomesFromNoise(
                    (x, y, z, climate) -> prior.get((y << 4) | (z << 2) | x), sampler, 0, 0, 0));
            biomesBefore.clear();
            statsOwned = false;
        }
    }

    private void statsPage(JsonObject reply, int offset, int size, int classesOffset) {
        ok(reply);
        require(reply.get("count").getAsInt() == stats.sizeX() * stats.sizeZ()
                && reply.getAsJsonObject("bounds").equals(Values.box(stats)) && !reply.get("truncated").getAsBoolean()
                && reply.get("distinct").getAsInt() == expectedStates.size()
                && reply.get("distinctBiomes").getAsInt() == expectedBiomes.size()
                && !reply.has("unknownBiomes"), reply);
        var expected = new ArrayList<BlockPos>(size);
        for (int i = offset; i < offset + size; i++) {
            expected.add(stats.min().offset(i % stats.sizeX(), 0, i / stats.sizeX()));
        }
        require(Values.points(reply, "sample").equals(expected), reply);
        var states = Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey);
        require(reply.getAsJsonObject("states").equals(classPage(expectedStates, classesOffset, states))
                && reply.getAsJsonObject("biomes").equals(classPage(expectedBiomes, classesOffset,
                        Map.Entry.comparingByKey())),
                reply);
    }

    private void blockPage(JsonObject reply, int offset) {
        var order = Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey);
        require(reply.get("distinctBlocks").getAsInt() == expectedBlocks.size()
                && reply.getAsJsonObject("blocks").equals(classPage(expectedBlocks, offset, order)), reply);
    }

    private static JsonObject classPage(Map<String, Integer> all, int offset,
            Comparator<Map.Entry<String, Integer>> order) {
        var result = new JsonObject();
        all.entrySet().stream().sorted(order).skip(offset).limit(48)
                .forEach(entry -> result.addProperty(entry.getKey(), entry.getValue()));
        return result;
    }

    private void connected(BlockPos origin) {
        // Use air in nearby chunks so the exact limit needs no mass fixture writes.
        var seed = origin.offset(-64, 0, -32);
        var exact = BlockBox.of(seed, seed.offset(63, 15, 63));
        var over = BlockBox.of(seed, exact.max().east());
        var config = new JsonObject();
        config.add("at", Values.point(seed));
        config.addProperty("limit", LIMIT);
        var atLimit = canvas("magic_select", exact, config);
        step("exactly 65,536 connected cells", () -> pending = query(atLimit).thenAccept(reply -> {
            connectedCount(reply, exact, false);
            require(reply.getAsJsonObject("bounds").equals(Values.box(exact)), reply);
            connectedSelector = reply.getAsJsonObject("selector");
            require(connectedSelector != null && !reply.has("selectorUnavailable"), reply);
        }));
        step("reuse the exact-limit description", () -> {
            var replay = canvas("box_select", exact, new JsonObject());
            replay.add("selector", connectedSelector);
            pending = query(replay).thenAccept(reply -> {
                connectedCount(reply, exact, false);
                require(reply.getAsJsonObject("bounds").equals(Values.box(exact)), reply);
            });
        });
        step("truncated connected selection returns no descriptor",
                () -> pending = query(canvas("magic_select", over, config)).thenAccept(reply -> {
                    connectedCount(reply, over, true);
                    require(!reply.has("selector") && reply.get("selectorUnavailable").getAsString()
                            .contains("exceeds limit " + LIMIT), reply);
                }));
        step("default flood stops on the lowest layer", () -> {
            var flood = config.deepCopy();
            flood.addProperty("block", "gold_block");
            pending = query(canvas("flood_check", over, flood)).thenAccept(reply -> {
                ok(reply);
                require(reply.get("reached").getAsInt() == 65 * 64 && !reply.get("truncated").getAsBoolean()
                        && !reply.get("unknown").getAsBoolean() && !reply.has("action"), reply);
            });
        });
        step("reject filling a truncated connected selection", () -> {
            var flood = config.deepCopy();
            flood.addProperty("block", "gold_block");
            flood.addProperty("up", true);
            pending = rejected(canvas("floodfill", over, flood));
        });
        step("reject inversion of a truncated connected selection", () -> {
            var invert = selector("magic_select", config);
            invert.addProperty("invert", true);
            var fill = canvas("fill", over, json("{'block':'gold_block'}"));
            fill.add("selector", invert);
            pending = rejected(fill);
        });
    }

    private CompletableFuture<Void> rejected(JsonObject args) {
        editMetadata(args);
        args.addProperty("review", UUID.randomUUID().toString());
        args.addProperty("preview", true);
        return AxiomRunner.edit(session.link(), args, session.editorOverlays(), this::live).thenAccept(
                reply -> require(Values.text(reply, "error", "").contains("exceeds limit " + LIMIT), reply));
    }

    private static void connectedCount(JsonObject reply, BlockBox area, boolean truncated) {
        ok(reply);
        var samples = Values.points(reply, "sample");
        require(reply.get("count").getAsInt() == LIMIT && reply.get("truncated").getAsBoolean() == truncated
                && reply.getAsJsonObject("states").equals(json("{'minecraft:air':65536}"))
                && reply.get("sampleNextOffset").getAsInt() == 16 && Set.copyOf(samples).size() == 16
                && samples.stream().allMatch(area::contains), reply);
    }

    private void build(String name, String tool, Supplier<JsonObject> edit, BlockBox area,
            Map<BlockPos, BlockState> before, Map<BlockPos, BlockState> after) {
        build(name, tool, edit, area, before, after, false);
    }

    private void build(String name, String tool, Supplier<JsonObject> edit, BlockBox area,
            Map<BlockPos, BlockState> before, Map<BlockPos, BlockState> after, boolean undo) {
        var writes = new HashMap<BlockPos, BlockState>();
        var expected = new HashMap<BlockState, Set<BlockPos>>();
        for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
            var target = after.getOrDefault(pos, AIR);
            if (target != before.getOrDefault(pos, AIR)) {
                writes.put(pos.immutable(), target);
                expected.computeIfAbsent(target, ignored -> new HashSet<>());
            }
        }
        // Projection includes unchanged world cells that already match the written states.
        for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
            var matching = expected.get(after.getOrDefault(pos, AIR));
            if (matching != null) {
                matching.add(pos.immutable());
            }
        }
        int planned = writes.size();
        var review = new Review();
        boolean standalone = "shape".equals(tool);
        step(name + ": install fixture", () -> onServer(level -> installFixture(level, area, before)));
        confirmWorld(name, area);
        step(name + ": stage real edit", () -> {
            var args = edit.get();
            CompletableFuture<JsonObject> receipt;
            if (standalone) {
                currentReview = review;
                receipt = session.invoke("atelier_shape", args).thenApply(SelectionProbe::body);
            } else {
                receipt = stageCanvas(review, args);
            }
            pending = receipt.thenAccept(reply -> {
                ok(reply);
                if (standalone) {
                    review.version = session.design().readVersion(new JsonObject());
                    review.action = Values.required(reply, "action");
                } else {
                    require(review.version.equals(Values.required(reply, "design")), reply);
                }
                require(review.version != null && "preview".equals(Values.required(reply, "phase"))
                        && review.action.equals(Values.required(reply, "action"))
                        && reply.get("planned").getAsInt() == planned, reply);
            });
        });
        packet(name + ": present", "design_present", review::control, reply -> {
            ok(reply);
            require(Values.flag(reply, "presented", false), reply);
        });
        expected.forEach((state, cells) -> step(name + ": compare projected " + BlockStateParser.serialize(state),
                () -> pending = projection(review.version, area, state, cells)));
        if (undo) {
            packet(name + ": compare exact proposed writes", "atelier_action",
                    () -> action("details", review.action), reply -> checkWrites(reply, "proposed", before, writes));
        }
        step(name + ": no pre-approval writes", () -> onServer(level -> checkWorld(level, area, before)));
        packet(name + ": player approval", "design_approve", review::control, reply -> {
            ok(reply);
            require(Values.flag(reply, "started", false), reply);
            // This fixture sends design_approve directly. Register the real receipt just as
            // Design.start does, rather than waiting for an unsealed background job to age out.
            session.results().approved(review.version, null, reply);
            if (standalone) {
                session.design().reset();
            }
        });
        awaitAction(name, review, planned);
        steps.add(new Step(name + ": confirm the completed world readback", () -> {
            if (session.results().active()) {
                return false;
            }
            var report = new JsonObject();
            session.results().describe(report);
            var verification = report.getAsJsonObject("lastVerification");
            require(verification != null && review.version.equals(Values.required(verification, "stage"))
                    && Values.flag(verification, "verified", false) && !Values.flag(verification, "interrupted", false)
                    && verification.get("remaining").getAsInt() == 0, report);
            System.out.println("Atelier selection world readback passed: " + name);
            return true;
        }));
        if (undo) {
            packet(name + ": compare exact confirmed writes", "atelier_action",
                    () -> action("details", review.action), reply -> checkWrites(reply, "changes", before, writes));
            step(name + ": check the approved world before undo",
                    () -> onServer(level -> checkWorld(level, area, after)));
            var reverse = new Review();
            packet(name + ": undo the approved edit", "atelier_action", () -> {
                var request = action("undo", review.action);
                request.addProperty("agent", "Player@" + conversation);
                reverse.action = UUID.randomUUID().toString();
                request.addProperty("request", reverse.action);
                return request;
            }, reply -> {
                ok(reply);
                require(reverse.action.equals(Values.required(reply, "action")), reply);
            });
            awaitAction(name + ": undo", reverse, planned);
            var restored = new HashMap<BlockPos, BlockState>();
            writes.keySet().forEach(pos -> restored.put(pos, before.getOrDefault(pos, AIR)));
            packet(name + ": compare exact undo writes", "atelier_action",
                    () -> action("details", reverse.action), reply -> checkWrites(reply, "changes", after, restored));
        }
        step(name + ": check actual world and clear fixture",
                () -> onServer(level -> checkAndClear(level, area, undo ? before : after)));
    }

    private CompletableFuture<JsonObject> stageCanvas(Review review, JsonObject args) {
        currentReview = review;
        editMetadata(args);
        review.version = UUID.randomUUID().toString();
        review.action = Values.required(args, "request");
        args.addProperty("review", review.version);
        args.addProperty("preview", true);
        return AxiomRunner.edit(session.link(), args, session.editorOverlays(), this::live);
    }

    private static JsonObject action(String op, String id) {
        var args = new JsonObject();
        args.addProperty("op", op);
        args.addProperty("action", id);
        return args;
    }

    private void awaitAction(String name, Review review, int planned) {
        steps.add(new Step(name + ": compare execution receipt", () -> {
            if (review.complete) {
                return true;
            }
            pending = session.link().call("atelier_action", action("status", review.action)).thenAccept(reply -> {
                ok(reply);
                String phase = Values.required(reply, "phase");
                if (!Set.of("queued", "running").contains(phase)) {
                    require("complete".equals(phase) && reply.get("planned").getAsInt() == planned
                            && reply.get("changed").getAsInt() == planned && reply.get("skipped").getAsInt() == 0
                            && reply.get("unconfirmed").getAsInt() == 0, reply);
                    review.complete = true;
                }
            });
            return false;
        }));
    }

    private static void checkWrites(JsonObject reply, String field, Map<BlockPos, BlockState> before,
            Map<BlockPos, BlockState> writes) {
        ok(reply);
        var rows = reply.getAsJsonArray(field);
        require(rows != null && rows.size() == writes.size() && !reply.has("nextOffset"), reply);
        var seen = new HashSet<BlockPos>();
        for (var row : rows) {
            var change = row.getAsJsonObject();
            var pos = Values.point(change, "at");
            var target = writes.get(pos);
            require(target != null && seen.add(pos)
                    && BlockStateParser.serialize(before.getOrDefault(pos, AIR)).equals(Values.required(change, "from"))
                    && BlockStateParser.serialize(target).equals(Values.required(change, "to")), reply);
        }
    }

    private CompletableFuture<Void> projection(String version, BlockBox area, BlockState state, Set<BlockPos> cells) {
        var config = new JsonObject();
        config.addProperty("match", BlockStateParser.serialize(state));
        var args = canvas("mask", area, config);
        args.addProperty("source", "design");
        return projectedPage(version, args, cells, new HashSet<>(), 0);
    }

    private CompletableFuture<Void> projectedPage(String version, JsonObject args, Set<BlockPos> cells,
            Set<BlockPos> seen, int offset) {
        args.addProperty("sampleOffset", offset);
        return query(args, version).thenCompose(reply -> {
            ok(reply);
            require(reply.get("count").getAsInt() == cells.size() && !reply.get("truncated").getAsBoolean(), reply);
            for (var sample : Values.points(reply, "sample")) {
                require(cells.contains(sample) && seen.add(sample), reply);
            }
            if (reply.has("sampleNextOffset")) {
                int next = reply.get("sampleNextOffset").getAsInt();
                require(next == seen.size() && next > offset && next < cells.size(), reply);
                return projectedPage(version, args, cells, seen, next);
            }
            require(seen.equals(cells), reply);
            return CompletableFuture.completedFuture(null);
        });
    }

    private CompletableFuture<JsonObject> query(JsonObject args) {
        return query(args, null);
    }

    private CompletableFuture<JsonObject> query(JsonObject args, String version) {
        var request = args.deepCopy();
        ToolCatalog.expandOptions("atelier_axiom_query", request);
        request.addProperty("conversation", conversation);
        if (version != null) {
            request.addProperty("review", version);
        }
        return AxiomRunner.query(session.link(), request, null, this::live);
    }

    private boolean live() {
        return conversation.equals(session.scope) && !session.constructionPaused();
    }

    private void editMetadata(JsonObject args) {
        args.remove("source");
        ToolCatalog.expandOptions("atelier_axiom_edit", args);
        args.addProperty("request", UUID.randomUUID().toString());
        args.addProperty("conversation", conversation);
        args.addProperty("agent", "SelectionProbe@" + conversation);
    }

    private void step(String name, Runnable run) {
        steps.add(new Step(name, () -> {
            require(live(), "Conversation changed");
            run.run();
            return true;
        }));
    }

    private void confirmWorld(String name, BlockBox area) {
        packet(name + ": confirm current world", "atelier_survey", () -> {
            var args = Values.box(area);
            args.addProperty("mode", "section");
            args.addProperty("source", "world");
            return args;
        }, SelectionProbe::ok);
    }

    private void packet(String name, String tool, Supplier<JsonObject> arguments, Consumer<JsonObject> check) {
        step(name, () -> {
            var args = arguments.get();
            args.addProperty("conversation", conversation);
            pending = session.link().call(tool, args).thenAccept(check);
        });
    }

    private void onServer(Consumer<ServerLevel> operation) {
        pending = server.submit(() -> operation.accept(server.overworld()));
    }

    private static void installFixture(ServerLevel level, BlockBox area, Map<BlockPos, BlockState> states) {
        checkWorld(level, area, Map.of());
        put(level, area, states);
    }

    private static void checkAndClear(ServerLevel level, BlockBox area, Map<BlockPos, BlockState> expected) {
        checkWorld(level, area, expected);
        put(level, area, Map.of());
    }

    private static void checkWorld(ServerLevel level, BlockBox area, Map<BlockPos, BlockState> expected) {
        for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
            var actual = level.getBlockState(pos);
            var state = expected.getOrDefault(pos, AIR);
            require(actual == state, pos.toShortString() + ": expected " + state + ", got " + actual);
        }
    }

    private static void put(ServerLevel level, BlockBox area, Map<BlockPos, BlockState> states) {
        for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
            var state = states.getOrDefault(pos, AIR);
            if (level.getBlockState(pos) != state) {
                require(level.setBlock(pos, state, FIXTURE_FLAGS), "Couldn't set fixture at " + pos.toShortString());
            }
        }
    }

    private static JsonObject canvas(String op, BlockBox box, JsonObject config) {
        var args = Values.box(box);
        args.addProperty("op", op);
        args.addProperty("source", "world");
        args.add("config", config);
        return args;
    }

    private static JsonObject withOption(JsonObject args, String key, JsonElement value) {
        var options = new JsonObject();
        options.add(key, value);
        args.add("options", options);
        return args;
    }

    private static JsonArray singleCellMask(BlockPos pos) {
        var result = new JsonArray();
        result.add(Values.box(BlockBox.of(pos)));
        return result;
    }

    private static JsonObject pointConfig(BlockPos pos, String settings) {
        var config = json(settings);
        config.add("at", Values.point(pos));
        return config;
    }

    private static JsonObject shape(BlockPos center, int x, int z) {
        var config = json("{'type':'cuboid','block':'gold_block'}");
        config.add("center", Values.point(center));
        config.add("size", Values.point(new BlockPos(x, 1, z)));
        return config;
    }

    private static JsonObject stroke(BlockPos from, BlockPos to) {
        var config = json("{'brush':'cube','radius':0}");
        var points = new JsonArray();
        points.add(Values.point(from));
        points.add(Values.point(to));
        config.add("points", points);
        return config;
    }

    private static JsonObject stroke(BlockPos center, int radius, String settings) {
        var config = json(settings);
        config.addProperty("radius", radius);
        var points = new JsonArray();
        points.add(Values.point(center));
        config.add("points", points);
        return config;
    }

    private static JsonObject boxSelector(BlockPos from, BlockPos to) {
        var config = new JsonObject();
        config.add("box", Values.box(BlockBox.of(from, to)));
        return selector("box_select", config);
    }

    private static JsonObject selector(String op, JsonObject config) {
        var result = new JsonObject();
        result.addProperty("op", op);
        result.add("config", config);
        return result;
    }

    private static JsonObject combine(String combine, JsonObject selector) {
        selector.addProperty("combine", combine);
        return selector;
    }

    private static void smallSelection(JsonObject reply, Set<BlockPos> cells) {
        ok(reply);
        var samples = Values.points(reply, "sample");
        require(reply.get("count").getAsInt() == cells.size() && !reply.get("truncated").getAsBoolean()
                && samples.size() == cells.size() && Set.copyOf(samples).equals(cells)
                && !reply.has("sampleNextOffset"), reply);
    }

    private static JsonObject body(JsonObject response) {
        require(!response.has("isError"), response);
        return json(response.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static void ok(JsonObject reply) {
        require(!reply.has("error") && Values.flag(reply, "ok", true), reply);
    }

    private static void require(boolean condition, Object detail) {
        if (!condition) {
            throw new AssertionError(detail);
        }
    }
}
