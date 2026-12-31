package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.HistoryStorageProbe;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.network.ProjectionWire;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class AccessTest {
    private AccessTest() {
    }

    public static void leaveBeforePoll(ServerPlayer player) {
        require(WorkOrigin.finishDeparture(player), "The forced visit did not return synchronously");
    }

    public static void run(ServerPlayer player) {
        verifyProjectionRecovery(player);
        var peers = new HashMap<UUID, Worksite>();
        var site = new Worksite(player, peers);
        peers.put(player.getUUID(), site);
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var task = UUID.randomUUID();
        var target = new BlockPos(12, player.level().getMaxY() - 8, 4);

        try {
            read(site, player, first, target);
            denied("claim", () -> build(site, player, first, target, target, null));
            claim(site, player, first, task, target);
            denied("overlap", () -> claim(site, player, second, UUID.randomUUID(), target));
            // A different player's site must contend even if the conversation ID is identical.
            var other = new Worksite(player, peers);
            peers.put(UUID.randomUUID(), other);
            denied("overlap", () -> claim(other, player, first, task, target));
            denied("claim", () -> build(site, player, first, target, target.east(), null));
            HistoryStorageProbe.run(player);
            verifyPagedTargets(player);
            verifyPageProtections(player);
            verifyUpdatePreflight(site, player, target.south(4));
            verifyCancellation(site, player, first, task, target);
            var version = UUID.randomUUID();
            var draft = build(site, player, first, target, target.east(), version);
            var review = new JsonObject();
            review.addProperty("version", version.toString());
            review.addProperty("conversation", first.toString());
            review.add("actions", AtelierPackets.designActions(Set.of(Values.required(draft, "action"))));
            var foreign = new JsonObject();
            foreign.addProperty("conversation", second.toString());
            foreign.add("action", draft.get("action"));
            foreign.addProperty("review", version.toString());
            denied("conversation", () -> site.action(player, foreign));
            denied("conversation", () -> site.projection(foreign));

            var roots = new JsonArray();
            roots.add(new ProjectRegions.Root(42, UUID.randomUUID(), BlockBox.of(target)).encode());
            roots.add(new ProjectRegions.Root(3, UUID.randomUUID(), BlockBox.of(target.west())).encode());
            var bridge = new ProjectRegions.Root(13, UUID.randomUUID(), BlockBox.of(target.west(), target)).encode();
            var protect = new JsonObject();
            protect.addProperty("op", "put");
            protect.addProperty("name", "foreign");
            protect.addProperty("kind", "protect");
            protect.addProperty("conversation", second.toString());
            protect.addProperty("region", 42);
            protect.add("projectRoots", roots);
            protect.add("area", Values.box(BlockBox.of(target)));
            denied("overlap", () -> site.project(player, protect));
            foreign.add("request", draft.get("action"));
            denied("conversation", () -> site.submit(player, foreign, () -> null));
            denied("claim", () -> await(site, site.prepareDesign(player, "design_present", review)));
            claim(site, player, first, task, target, target.east());
            require(await(site, site.prepareDesign(player, "design_present", review)).has("presented"),
                    "Union of claimed cells");
            claim(site, player, first, task);
            denied("claim", () -> await(site, site.prepareDesign(player, "design_approve", review)));
            claim(site, player, first, task, target, target.east());
            require(await(site, site.prepareDesign(player, "design_approve", review)).has("started"),
                    "Valid approval");
            claim(site, player, first, task);

            var status = new JsonObject();
            status.addProperty("conversation", first.toString());
            status.add("action", draft.get("action"));
            require("stopped".equals(Values.text(site.action(player, status), "phase", "")), "Late queued write");
            require(player.level().getBlockState(target).isAir(), "Unexpected mutation");

            var masks = new JsonObject();
            masks.add("read_only", new JsonArray());
            var denied = new JsonArray();
            denied.add(Values.box(BlockBox.of(target.below(), target.above())));
            masks.add("private", denied);
            SelectionAccess.install(player.level(), player.getUUID(), masks);
            denied("private", () -> read(site, player, first, target));
            denied("private", () -> claim(site, player, second, task, target));
            roots.add(bridge);
            var list = new JsonObject();
            list.addProperty("op", "projects");
            list.add("projectRoots", roots);
            var visible = site.project(player, list).getAsJsonArray("projects");
            require(visible.size() == 1 && visible.get(0).getAsJsonObject().get("region").getAsInt() == 3
                    && visible.get(0).getAsJsonObject().getAsJsonArray("members").size() == 1,
                    "A private root or bridge affected visible project grouping");
            roots.remove(2);
            read(site, player, first, target.east());
            claim(site, player, first, task, target.west(), target.east());
            var sparse = UUID.randomUUID();
            var sparseDraft = build(site, player, first, target.west(), target.east(), sparse, true);
            review.addProperty("version", sparse.toString());
            review.add("actions", AtelierPackets.designActions(Set.of(Values.required(sparseDraft, "action"))));
            require(await(site, site.prepareDesign(player, "design_present", review)).has("presented"),
                    "Private hole blocked sparse design");
            await(site, site.prepareDesign(player, "design_discard", review));
            claim(site, player, first, task);
            SelectionAccess.leave(player.getUUID());
            claim(site, player, second, task, target);
            read(site, player, second, target);
            verifyProjects(site, player, second, target, Values.id(sparseDraft, "action"), roots, bridge);
            verifyStops(site, player, second, target);
            verifyReads(site, player, first, second, target);
        } finally {
            SelectionAccess.leave(player.getUUID());
            site.stop("End test");
        }
        verifyLanding(player);
    }

    private static void verifyProjectionRecovery(ServerPlayer player) {
        var access = new AtomicReference<>(Decision.ALLOWED);
        var owner = player.getUUID();
        PermissionCheckEvent.EVENT.register((source, node) -> {
            if (!AtelierPermission.READ.node.equals(node) || !(source instanceof CommandSourceStack stack)
                    || !(stack.getEntity() instanceof ServerPlayer target) || !owner.equals(target.getUUID())) {
                return TriState.DEFAULT;
            }
            return switch (access.get()) {
                case ALLOWED -> TriState.DEFAULT;
                case DENIED -> TriState.FALSE;
                case UNAVAILABLE -> throw new IllegalStateException("Projection test read provider unavailable");
            };
        });

        Worksite site = null;
        var eye = BlockPos.containing(WorkOrigin.eye(player));
        var origin = new BlockPos(eye.getX() & ~15, eye.getY() & ~15, eye.getZ() & ~15);
        int sign = eye.getY() < (player.level().getMinY() + player.level().getMaxY()) / 2 ? 1 : -1;
        float pitch = player.getXRot();
        var conversation = UUID.randomUUID();
        var background = projectionDraft(player, conversation, origin.above(sign * 48));
        var focused = projectionDraft(player, conversation, origin.above(sign * 80));
        var ids = Set.of(background.id().toString(), focused.id().toString());

        try (var wire = new ProjectionCapture(player, ids)) {
            var coordinator = new AtelierServer();
            var open = AtelierServer.class.getDeclaredMethod("site", ServerPlayer.class);
            var refresh = AtelierServer.class.getDeclaredMethod("refresh", ServerPlayer.class);
            open.setAccessible(true);
            refresh.setAccessible(true);
            site = (Worksite) open.invoke(coordinator, player);
            refresh.invoke(coordinator, player);
            player.setXRot(90);
            var history = member(site, BuildHistory.class);
            var book = member(site, ProjectBook.class);
            var stream = member(site, ProjectionStream.class);
            var view = new JsonObject();
            view.addProperty("conversation", conversation.toString());
            view.addProperty("visible", true);
            for (var action : List.of(background, focused)) {
                history.add(action);
                book.accept(action, new JsonObject());
                stream.describe(player, action, Map.of());
                view.addProperty("version", action.design().toString());
                view.addProperty("focused", action == focused);
                site.design(player, "projection_view", view);
            }

            site.tick();
            var first = wire.drain();
            require(first.size() == 3 && first.getLast().has("runs")
                    && focused.id().toString().equals(Values.required(first.getLast(), "action")),
                    "The current draft did not win the stream's first detail budget");
            site.tick();
            var second = wire.drain();
            require(second.stream().anyMatch(event -> event.has("runs")
                    && background.id().toString().equals(Values.required(event, "action"))),
                    "The competing draft was not delivered before the outage");

            var game = WorkOrigin.level(player).getServer();
            for (boolean siteSeesRecoveryFirst : List.of(false, true)) {
                int tick = game.getTickCount();
                access.set(Decision.UNAVAILABLE);
                refresh.invoke(coordinator, player);
                access.set(Decision.ALLOWED);
                if (siteSeesRecoveryFirst) {
                    site.tick();
                    // The client still considers the site unreadable until the next refresh.
                    wire.drain();
                }
                refresh.invoke(coordinator, player);
                require(game.getTickCount() == tick, "The read pulse crossed a server tick");
                site.design(player, "projection_view", view);
                site.tick();
                require(wire.drain().equals(first),
                        "Recovery did not replay both manifests and focused detail after the access event");
                site.tick();
                require(wire.drain().equals(second) && focused.phase() == BuildAction.Phase.PREVIEW
                        && background.phase() == BuildAction.Phase.PREVIEW,
                        "Same-tick recovery lost the competing detail or authorized construction");
            }

            access.set(Decision.UNAVAILABLE);
            site.tick();
            var removed = wire.drain();
            require(removed.size() == 2 && removed.stream().allMatch(event -> event.has("section")
                    && !event.has("runs") && !event.has("coverage"))
                    && removed.stream().map(event -> Values.required(event, "action")).collect(Collectors.toSet())
                            .equals(ids),
                    "A pending read decision did not immediately remove both drafts");
            site.tick();
            require(wire.drain().isEmpty() && focused.phase() == BuildAction.Phase.PREVIEW,
                    "The suspended draft sent detail or resumed construction");

            access.set(Decision.ALLOWED);
            site.tick();
            var resumed = wire.drain();
            require(resumed.size() == 3 && resumed.get(0).equals(first.get(0))
                    && resumed.get(1).equals(first.get(1)) && resumed.getLast().equals(first.getLast()),
                    "Recovery did not replay the authorized manifests before the focused detail");
            require(focused.phase() == BuildAction.Phase.PREVIEW && background.phase() == BuildAction.Phase.PREVIEW,
                    "Projection recovery changed construction state");

            access.set(Decision.UNAVAILABLE);
            site.tick();
            wire.drain();
            access.set(Decision.ALLOWED);
            var narrowed = new SelectionAccess(List.of(BlockBox.of(focused.bounds().min())), List.of());
            stream.tick(player, narrowed, true);
            var permitted = wire.drain();
            require(permitted.size() == 2 && permitted.getFirst().equals(first.getFirst())
                    && permitted.getLast().has("runs")
                    && permitted.stream().allMatch(event -> background.id().toString().equals(
                            Values.required(event, "action"))),
                    "Privacy narrowed during the outage but recovery replayed the private draft");
            stream.setVisible(focused.design(), true, 0, true);

            access.set(Decision.UNAVAILABLE);
            site.tick();
            wire.drain();
            access.set(Decision.ALLOWED);
            focused.replaceRemaining(BlockImage.of(Blocks.GOLD_BLOCK.defaultBlockState()));
            stream.describe(player, focused, Map.of());
            var manifest = wire.drain().getFirst();
            require(!manifest.get("stream").equals(first.getLast().get("stream")),
                    "The replacement kept the original stream identity");
            site.tick();
            var replaced = wire.drain();
            require(replaced.size() == 3 && replaced.get(1).equals(manifest)
                    && replaced.getLast().has("runs")
                    && background.id().toString().equals(Values.required(replaced.getLast(), "action")),
                    "A replacement replayed the old revision or inherited its priority");

            access.set(Decision.UNAVAILABLE);
            site.tick();
            wire.drain();
            access.set(Decision.DENIED);
            site.tick();
            access.set(Decision.ALLOWED);
            site.tick();
            require(wire.drain().isEmpty() && focused.finished() && background.finished(),
                    "A real revocation left a draft or resent its projection");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        } finally {
            access.set(Decision.ALLOWED);
            player.setXRot(pitch);
            if (site != null) {
                site.stop("End projection test");
            }
            background.releaseStorage();
            focused.releaseStorage();
        }
    }

    private static BuildAction projectionDraft(ServerPlayer player, UUID conversation, BlockPos origin) {
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var target = BlockImage.of(Blocks.QUARTZ_BLOCK.defaultBlockState());
        var edits = new ArrayList<NativeBatch.Edit>(4096);
        for (var pos : BlockPos.betweenClosed(origin, origin.offset(15, 15, 15))) {
            edits.add(new NativeBatch.Edit(pos.immutable(), before, target));
        }
        var action = new BuildAction(UUID.randomUUID(), player.getUUID(), "Codex@" + conversation, "Projection", 1,
                EditPages.store(edits), Map.of());
        action.stage(UUID.randomUUID());
        return action;
    }

    private static final class ProjectionCapture extends ChannelOutboundHandlerAdapter implements AutoCloseable {
        private final Channel channel;
        private final Set<String> actions;
        private final List<JsonObject> packets = new ArrayList<>();

        ProjectionCapture(ServerPlayer player, Set<String> actions) throws ReflectiveOperationException {
            this.actions = actions;
            channel = member(member(player.connection, Connection.class), Channel.class);
            channel.pipeline().addLast(this);
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            if (message instanceof ClientboundCustomPayloadPacket packet
                    && packet.payload() instanceof AtelierPackets.Display display) {
                var event = JsonParser.parseString(display.json()).getAsJsonObject();
                if (event.has("stream") && actions.contains(Values.required(event, "action"))) {
                    packets.add(event);
                }
            }
            context.write(message, promise);
        }

        List<JsonObject> drain() {
            try {
                return channel.eventLoop().submit(() -> {
                    var delivered = List.copyOf(packets);
                    packets.clear();
                    return delivered;
                }).get(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            } catch (ExecutionException | TimeoutException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public void close() {
            channel.pipeline().remove(this);
        }
    }

    private static <T> T member(Object owner, Class<T> memberType) throws ReflectiveOperationException {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            for (var field : type.getDeclaredFields()) {
                if (field.getType() == memberType) {
                    field.setAccessible(true);
                    return memberType.cast(field.get(owner));
                }
            }
        }
        throw new NoSuchFieldException(memberType.getName() + " in " + owner.getClass().getName());
    }

    private static void verifyUpdatePreflight(Worksite site, ServerPlayer player, BlockPos first) {
        var level = player.level();
        var second = first.east(3);
        var neighbor = first.east();
        var points = List.of(first, second);
        var chain = List.of(first, neighbor);
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        var task = UUID.randomUUID();
        var conversation = UUID.randomUUID();
        var args = Values.box(BlockBox.of(first, second));
        args.addProperty("task", task.toString());
        args.addProperty("conversation", conversation.toString());

        setUnsupportedWires(player, points, flags);
        try {
            denied("claim", () -> await(site, site.updateSelection(player, args)));
            claimAreas(site, player, conversation, task, BlockBox.of(first, second.west()));
            rejectUpdate(site, player, args, points, "missing claim");

            claimAreas(site, player, conversation, task, BlockBox.of(first, second));
            var masks = new JsonObject();
            var readOnly = new JsonArray();
            var hidden = new JsonArray();
            readOnly.add(Values.box(BlockBox.of(second)));
            masks.add("read_only", readOnly);
            masks.add("private", hidden);
            SelectionAccess.install(level, player.getUUID(), masks);
            rejectUpdate(site, player, args, points, "read-only overlap");

            readOnly.remove(0);
            hidden.add(Values.box(BlockBox.of(second)));
            SelectionAccess.install(level, player.getUUID(), masks);
            rejectUpdate(site, player, args, points, "private overlap");

            SelectionAccess.leave(player.getUUID());
            var receipt = await(site, site.updateSelection(player, args));
            require(receipt.has("notified") && receipt.get("notified").getAsInt() == 2
                    && points.stream().allMatch(level::isEmptyBlock), "Writable full claim did not update: " + receipt);

            claim(site, player, conversation, task, first);
            args.remove("from");
            args.remove("to");
            args.add("at", Values.point(first));
            setUnsupportedWires(player, chain, flags);
            var visible = await(site, site.updateSelection(player, args));
            require(visible.get("notified").getAsInt() == 1 && chain.stream().allMatch(level::isEmptyBlock)
                    && visible.has("outsideChanges")
                    && visible.getAsJsonArray("outsideChanges").contains(Values.point(neighbor)),
                    "Missing the vanilla update or its observed boundary change: " + visible);

            setUnsupportedWires(player, chain, flags);
            hidden.set(0, Values.box(BlockBox.of(neighbor)));
            SelectionAccess.install(level, player.getUUID(), masks);
            var redacted = await(site, site.updateSelection(player, args));
            require(redacted.get("notified").getAsInt() == 1 && chain.stream().allMatch(level::isEmptyBlock)
                    && (!redacted.has("outsideChanges")
                            || !redacted.getAsJsonArray("outsideChanges").contains(Values.point(neighbor))),
                    "A private overlap stopped vanilla propagation or exposed its change: " + redacted);

            var cold = first.east(4096);
            require(!level.hasChunkAt(cold), "Expected an unloaded chunk");
            claim(site, player, conversation, task, cold);
            args.add("at", Values.point(cold));
            denied("loaded", () -> await(site, site.updateSelection(player, args)));
            require(!level.hasChunkAt(cold), "The live update loaded an unsurveyed chunk");
        } finally {
            SelectionAccess.leave(player.getUUID());
            claim(site, player, conversation, task);
            for (var pos : List.of(first, second, neighbor)) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), flags);
            }
        }
    }

    private static void setUnsupportedWires(ServerPlayer player, List<BlockPos> points, int flags) {
        var level = player.level();
        for (var pos : points) {
            require(level.isEmptyBlock(pos) && level.isEmptyBlock(pos.below()), "Update fixture occupied at " + pos);
            level.setBlock(pos.below(), Blocks.STONE.defaultBlockState(), flags);
            level.setBlock(pos, Blocks.REDSTONE_WIRE.defaultBlockState(), flags);
        }
        for (var pos : points) {
            level.setBlock(pos.below(), Blocks.AIR.defaultBlockState(), flags);
        }
    }

    private static void rejectUpdate(Worksite site, ServerPlayer player, JsonObject args, List<BlockPos> points,
            String reason) {
        try {
            var result = await(site, site.updateSelection(player, args));
            throw new AssertionError("Expected rejection for " + reason + ": " + result);
        } catch (IllegalArgumentException | IllegalStateException | CompletionException failure) {
            var cause = failure instanceof CompletionException ? failure.getCause() : failure;
            require(cause instanceof IllegalArgumentException || cause instanceof IllegalStateException,
                    "Unexpected failure for " + reason + ": " + cause);
        }
        require(points.stream().allMatch(pos -> player.level().getBlockState(pos).is(Blocks.REDSTONE_WIRE)),
                "Update rejected for " + reason + " still changed the world");
    }

    private static void verifyLanding(ServerPlayer player) {
        var level = player.level();
        var selection = new BlockPos(4, level.getMaxY() - 36, 4);
        var landing = selection.east(9);
        var args = Values.box(BlockBox.of(selection));
        args.addProperty("dimension", level.dimension().location().toString());
        var origin = player.position();
        float yaw = player.getYRot();
        float pitch = player.getXRot();
        var abilities = player.getAbilities();
        boolean flying = abilities.flying;
        var mount = EntityType.MINECART.create(level, EntitySpawnReason.COMMAND);
        require(mount != null, "Could not create the visit fixture mount");
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                level.getChunk(x, z);
            }
        }
        require(level.isEmptyBlock(landing.below()), "Landing fixture occupied");

        try {
            abilities.flying = false;
            player.onUpdateAbilities();
            mount.setPos(origin.x, origin.y, origin.z);
            require(level.addFreshEntity(mount) && player.startRiding(mount), "Could not mount the test player");
            denied("riding", () -> SelectionVisit.teleport(player, args));
            require(player.getVehicle() == mount, "A denied visit dismounted the player");
            player.stopRiding();

            var before = player.position();
            denied("unsafe", () -> SelectionVisit.teleport(player, args));
            require(player.position().equals(before), "An unsafe visit moved the player");

            level.setBlock(landing.below(), Blocks.STONE_SLAB.defaultBlockState(), Block.UPDATE_CLIENTS);
            var expected = Vec3.atBottomCenterOf(landing).add(0, -.5, 0);
            var visited = SelectionVisit.teleport(player, args);
            require(Values.flag(visited, "visited", false) && player.position().distanceToSqr(expected) < .01,
                    "Visit did not widen its grounded search to the safe slab surface: " + visited);
        } finally {
            if (player.getVehicle() == mount) {
                player.stopRiding();
            }
            mount.discard();
            level.setBlock(landing.below(), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            player.teleportTo(level, origin.x, origin.y, origin.z, Set.of(), yaw, pitch, true);
            abilities.flying = flying;
            player.onUpdateAbilities();
        }
    }

    private static void verifyPagedTargets(ServerPlayer player) {
        var owner = player.getUUID();
        var history = new BuildHistory(owner);
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var edits = new ArrayList<NativeBatch.Edit>();
        for (var pos : BlockPos.betweenClosed(0, 100, 0, 31, 115, 15)) {
            edits.add(new NativeBatch.Edit(pos.immutable(), air, stone));
        }

        var door = new BlockPos(32, 100, 0);
        var top = BlockImage.of(Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
        var paired = List.of(new NativeBatch.Edit(door, air, BlockImage.of(Blocks.OAK_DOOR.defaultBlockState())),
                new NativeBatch.Edit(door.above(), new ObservedBlock(top, 1), top));
        var preview = ActionReport.projection(new BuildAction(UUID.randomUUID(), owner, "test", "pair", 1, paired,
                Map.of()), 0);
        require(preview.getAsJsonArray("projection").size() == 1 && preview.get("planned").getAsInt() == 1
                && preview.get("nextOffset").getAsInt() == 2 && preview.get("slots").getAsInt() == 2,
                "A companion must advance the cursor without becoming a visible edit");
        try (var pages = EditPages.store(paired)) {
            var page = pages.pages().getFirst();
            var visible = new SectionCells();
            ProjectionWire.decode(ProjectionWire.encode(pages, page), (cell, target, source) -> visible
                    .add(net.minecraft.core.SectionPos.of(page.section()).relativeToBlockPos(cell)));
            require(visible.equals(Set.of(door)) && ProjectionWire.coverage(pages, page).cardinality() == 1
                    && page.contains(door.above()), "Projection leaked a guard or removed an authorization check");
        }
        for (var half : DoubleBlockHalf.values()) {
            edits.add(new NativeBatch.Edit(
                    half == DoubleBlockHalf.LOWER
                            ? door
                            : door.above(),
                    air, BlockImage.of(Blocks.OAK_DOOR.defaultBlockState()
                            .setValue(DoorBlock.HALF, half))));
        }

        var goal = history.add(new BuildAction(UUID.randomUUID(), owner, "test", "door", 1,
                edits, Map.of()));
        goal.stage(UUID.randomUUID());
        var occupied = goal.targetsFrom(0);
        BuildAction.approveDesign(List.of(goal), 0);
        require(goal.pages().size() == 8192 && goal.edits().size() == 8194 && goal.targetsFrom(8192).contains(door),
                "Door not in linked tail");
        var remaining = goal.targetsFrom(1);
        require(remaining.size() == 8193 && !remaining.contains(goal.edits().getFirst().pos())
                && remaining.contains(goal.edits().get(1).pos()) && goal.targetsFrom(8193).size() == 1,
                "Cursor page or linked tail omitted");
        var far = List.of(BlockBox.of(door.offset(800, 0, 0)));
        var masked = List.of(BlockBox.of(door));
        require(!new SelectionAccess(far, far).privateAction(goal) && !new SelectionAccess(far, far).restricted(goal)
                && new SelectionAccess(masked, far).privateAction(goal)
                && new SelectionAccess(far, masked).restricted(goal),
                "Wrong access for a paged action");

        var cycle = new RepairCycle(List.of(goal), Map.of(), occupied);
        var changed = new SectionCells();
        changed.add(door);
        var extra = new BuildAction(UUID.randomUUID(), owner, "test", "extra", 1,
                List.of(new NativeBatch.Edit(door, air, stone)), Map.of());
        denied("original targets", () -> cycle.checkAddition(extra, changed));
        verifyReplannedDoor(player, cycle, goal, door);
        goal.stop("Test complete");
        require(goal.intersects(changed), "Archived door lost");
    }

    private static void verifyReplannedDoor(ServerPlayer player, RepairCycle cycle, BuildAction goal, BlockPos door) {
        var top = door.above();
        var both = Set.of(door, top);
        var mask = new SelectionAccess(List.of(), List.of());
        player.level().getChunkAt(door);
        var view = WorldSurvey.read(player, BlockBox.of(door, top), false).join();
        var halves = goal.edits().subList(goal.pages().size(), goal.edits().size());
        cycle.inspect(player, goal, halves, view, mask, p -> false, both, Set.of(), Set.of(), false);
        var decision = cycle.finish(player);
        var positions = new JsonArray();
        positions.add(Values.point(door));
        positions.add(Values.point(top));
        decision.add("positions", positions);
        decision.addProperty("reason", "Replace both oak halves with spruce");
        var version = UUID.randomUUID();
        cycle.decide(player, decision, version);

        var replacements = halves.stream().map(e -> new NativeBatch.Edit(e.pos(), e.before(),
                BlockImage.of(Blocks.SPRUCE_DOOR.defaultBlockState().setValue(DoorBlock.HALF,
                        e.target().state().getValue(DoorBlock.HALF)))))
                .toList();
        var correction = new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "spruce", 1,
                EditPages.store(replacements), Map.of());
        try {
            correction.stage(version);
            var occupied = correction.targetsFrom(0);
            var references = BuildAction.approveDesign(List.of(correction), 0);
            require(correction.pages() != null && correction.pages().isEmpty(), "Expected a detached pair");
            cycle.start(List.of(correction), references, occupied);
            cycle.inspect(player, goal, halves, view, mask, p -> false, both, Set.of(), Set.of(), false);
            cycle.inspect(player, correction, correction.edits(), view, mask, p -> false, both, Set.of(), Set.of(),
                    false);
            var result = cycle.finish(player);
            require(result.get("remaining").getAsInt() == 2 && result.get("blocked").getAsInt() == 2,
                    result.toString());
            for (var entry : result.getAsJsonArray("differences")) {
                require(entry.getAsJsonObject().get("target").getAsString().contains("spruce_door"), result.toString());
            }
        } finally {
            correction.stop("Test complete");
            correction.releaseStorage();
            cycle.clear();
        }
    }

    private static void verifyPageProtections(ServerPlayer player) {
        var start = new BlockPos(2, 200, 2);
        var next = start.above(16);
        var part = Values.box(BlockBox.of(start, start.offset(15, 33, 15)));
        part.addProperty("block", "stone");
        var args = new JsonObject();
        var parts = new JsonArray();
        parts.add(part);
        args.add("parts", parts);
        var plan = BuildPlan.request(player.level(), args);
        require(plan.paged(), "Need multiple pages");

        var protectedAreas = Map.of("A", BlockBox.of(start), "B", BlockBox.of(next), "C", BlockBox.of(next));
        while (plan.nextPage()) {
            var draft = plan.prepare(player, plan.survey(player).join(), protectedAreas);
            require(draft.edits().stream().noneMatch(e -> e.pos().equals(start) || e.pos().equals(next)),
                    "Protected target not excluded");
        }

        require(plan.feedback().getAsJsonObject("projectProtection").getAsJsonArray("entries").size() == 3,
                "Cross-page overlapping protection missing");
    }

    private static void verifyCancellation(Worksite site, ServerPlayer player, UUID first, UUID task, BlockPos target) {
        var version = UUID.randomUUID();
        claim(site, player, first, task, target, target.east());
        var left = build(site, player, first, target, target, version);
        var right = build(site, player, first, target.east(), target.east(), version);
        var review = new JsonObject();
        review.addProperty("version", version.toString());
        review.addProperty("conversation", first.toString());
        review.add("actions", AtelierPackets
                .designActions(Set.of(Values.required(left, "action"), Values.required(right, "action"))));
        require(await(site, site.prepareDesign(player, "design_present", review)).has("presented"),
                "Two-action review");
        review.addProperty("automaticApproval", UUID.randomUUID().toString());
        var pending = site.prepareDesign(player, "design_approve", review);
        require(!pending.isDone(), "Expected deferred approval");

        var stale = review.deepCopy();
        stale.addProperty("automaticApproval", UUID.randomUUID().toString());
        require(!site.prepareDesign(player, "design_cancel_approval", stale).join().has("cancelled"), "Stale cancel");
        require(site.prepareDesign(player, "design_cancel_approval", review).join().has("cancelled"), "Cancel failed");
        require(await(site, pending).has("awaitingPlayer") && player.level().isEmptyBlock(target),
                "Cancelled preflight mutated world");
        review.remove("automaticApproval");
        require(await(site, site.prepareDesign(player, "design_approve", review)).has("started"),
                "Manual approval unavailable");
        require(!site.prepareDesign(player, "design_cancel_approval", stale).join().has("cancelled"),
                "Late cancellation");
        claim(site, player, first, task, target);
        claim(site, player, first, task);
        claim(site, player, first, task, target);
    }

    private static void verifyProjects(Worksite site, ServerPlayer player, UUID caller, BlockPos target, UUID sparse,
            JsonArray roots, JsonObject bridge) {
        var args = new JsonObject();
        args.addProperty("conversation", caller.toString());
        args.addProperty("op", "history");
        args.add("projectRoots", roots);
        args.addProperty("region", 42);
        require(!hasReceipt(site.project(player, args), sparse), "Sparse hole counted as construction");
        args.addProperty("region", 3);
        var result = site.project(player, args);
        require(hasReceipt(result, sparse) && result.getAsJsonArray("history").asList().stream()
                .noneMatch(item -> item.getAsJsonObject().has("agent")), "Missing shared receipt or leaked agent");
        roots.add(bridge);

        var merged = site.project(player, args);
        var project = merged.getAsJsonObject("project");
        require(project.get("region").getAsInt() == 42 && project.getAsJsonArray("members").size() == 3
                && hasReceipt(merged, sparse), "Visible bridge did not merge under the oldest project root");
        args.addProperty("op", "put");
        args.addProperty("kind", "protect");
        args.addProperty("name", "watch");
        args.add("area", Values.box(BlockBox.of(target.west())));
        var proposal = site.project(player, args);
        require(proposal.has("protectionVersion") && proposal.has("proposed") && !proposal.has("previous"),
                "Protection was created without approval");
        args.add("protectionVersion", proposal.get("protectionVersion"));
        var applied = site.project(player, args);
        require(args.get("area").equals(applied.get("area")), "Confirmed protection did not match the proposed area");
        args.remove("protectionVersion");
        args.addProperty("op", "remove");
        var request = site.project(player, args);
        require(request.has("protectionVersion") && !request.has("removed"), "Silent removal");
        args.add("protectionVersion", request.get("protectionVersion"));
        require(Values.flag(site.project(player, args), "removed", false), "Approval did not apply");
    }

    private static boolean hasReceipt(JsonObject project, UUID id) {
        return project.getAsJsonArray("history").asList().stream()
                .anyMatch(item -> id.equals(Values.id(item.getAsJsonObject(), "action")));
    }

    private static void verifyStops(Worksite site, ServerPlayer player, UUID conversation, BlockPos target) {
        var stop = new JsonObject();
        stop.addProperty("conversation", conversation.toString());
        stop.addProperty("op", "stop");
        var status = new JsonObject();
        status.addProperty("conversation", conversation.toString());
        for (var source : List.of("model", "player")) {
            var action = build(site, player, conversation, target, target, null).get("action");
            status.add("action", action);
            if (source.equals("model")) {
                stop.add("action", action);
            } else {
                stop.remove("action");
                stop.addProperty("stopSource", source);
            }

            site.action(player, stop);
            var receipt = site.action(player, status);
            require(("Stopped by " + source).equals(Values.text(receipt, "reason", "")), receipt.toString());
        }
        require(player.level().getBlockState(target).isAir(), "Stopped work was committed");
    }

    private static void verifyReads(Worksite site, ServerPlayer player, UUID first, UUID second, BlockPos target) {
        var level = player.level();
        var marks = SiteMarks.get(level);
        var scope = new SiteMarks.Scope(player.getUUID(), ProjectBook.get(level, player.getUUID()).actionNamespace());
        var chunk = level.getChunkAt(target);
        var before = ObservedBlock.read(chunk, target);
        level.setBlock(target, Blocks.STONE.defaultBlockState(), 2);
        var change = new NativeBatch.Change(target, before, ObservedBlock.read(chunk, target), null);
        marks.confirm(scope, second.toString(), level, change);
        require(!marks.stale(scope, second.toString(), target), "Writer did not receive the resulting state");
        require(marks.stale(scope, first.toString(), target), "Receipt silently refreshed a different reader");
        read(site, player, second, target);
        require(!marks.stale(scope, second.toString(), target), "A real read did not acknowledge the cell");
        require(marks.stale(scope, first.toString(), target), "Another reader's survey counted");
        read(site, player, first, target);
        require(!marks.stale(scope, first.toString(), target), "First reader still stale");
        level.setBlock(target, Blocks.AIR.defaultBlockState(), 2);
        require(marks.stale(scope, first.toString(), target), "Missed next edit");
    }

    static void claim(Worksite site, ServerPlayer player, UUID conversation, UUID task, BlockPos... cells) {
        var areas = new BlockBox[cells.length];
        for (int i = 0; i < cells.length; i++) {
            areas[i] = BlockBox.of(cells[i]);
        }
        claimAreas(site, player, conversation, task, areas);
    }

    static void claimAreas(Worksite site, ServerPlayer player, UUID conversation, UUID task, BlockBox... areas) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.addProperty("task", task.toString());
        var regions = new JsonArray();
        for (var area : areas) {
            var region = Values.box(area);
            region.addProperty("id", regions.size() + 1);
            regions.add(region);
        }

        args.add("regions", regions);
        site.claimSelection(player, args);
    }

    // These fixtures own a worksite in already loaded chunks. Joining on the server thread
    // before advancing its queue would block the very slices the request is waiting for.
    static JsonObject await(Worksite site, CompletableFuture<JsonObject> request) {
        for (int i = 0; i < 100 && !request.isDone(); i++) {
            site.tick();
        }
        require(request.isDone(), "Local worksite did not finish the request");
        return request.join();
    }

    static void read(Worksite site, ServerPlayer player, UUID conversation, BlockPos pos) {
        var args = Values.box(BlockBox.of(pos));
        args.addProperty("conversation", conversation.toString());
        args.addProperty("mode", "section");
        var result = await(site, site.measure(player, args));
        require(!result.has("error"), result.toString());
    }

    private static JsonObject build(Worksite site, ServerPlayer player, UUID conversation, BlockPos from, BlockPos to,
            UUID version) {
        return build(site, player, conversation, from, to, version, false);
    }

    private static JsonObject build(Worksite site, ServerPlayer player, UUID conversation, BlockPos from, BlockPos to,
            UUID version, boolean sparse) {
        var args = new JsonObject();
        var parts = new JsonArray();
        for (var box : sparse
                ? List.of(BlockBox.of(from), BlockBox.of(to))
                : List.of(BlockBox.of(from, to))) {
            var part = Values.box(box);
            part.addProperty("block", "stone");
            parts.add(part);
        }

        args.add("parts", parts);
        args.addProperty("agent", "Codex@" + conversation);
        args.addProperty("conversation", conversation.toString());
        args.addProperty("request", UUID.randomUUID().toString());
        if (version != null) {
            args.addProperty("review", version.toString());
        }

        return await(site, site.submit(player, args,
                () -> CompletableFuture.completedFuture(BuildPlan.request(player.level(), args))));
    }

    private static void denied(String reason, Runnable request) {
        try {
            request.run();
        } catch (RuntimeException failure) {
            var cause = failure instanceof CompletionException ? failure.getCause() : failure;
            if (cause.getMessage().toLowerCase(Locale.ROOT).contains(reason)) {
                return;
            }

            throw failure;
        }
        throw new AssertionError("Expected rejection for " + reason);
    }

    private static void require(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
