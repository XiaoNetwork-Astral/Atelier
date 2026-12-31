package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.LoggerFactory;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.network.ProjectionWire;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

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
            stream.describe(player, action, Map.of());
            var unrestricted = SelectionAccess.current(player);
            stream.setVisible(version, true, 0, false);
            stream.tick(player, unrestricted, true);
            check(stream, 0);
            stream.setVisible(version, true, 1536, false);
            stream.tick(player, new SelectionAccess(List.of(BlockBox.of(pos, pos.above())), List.of()), true);
            check(stream, 0);
            stream.setVisible(version, true, 1500, false);
            stream.tick(player, unrestricted, true);
            check(stream, pages.pages().size());
            stream.setVisible(version, true, 0, false);
            stream.tick(player, unrestricted, true);
            check(stream, 0);
            stream.remove(action);
        }

        if (world.hasChunkAt(pos)) {
            throw new AssertionError("The overview loaded terrain");
        }
        LoggerFactory.getLogger("AtelierProjection").info("Remote mask delivery, privacy and eviction passed");
    }

    public static void verifyRecovery(ServerPlayer player) {
        var access = new AtomicReference<>(Decision.ALLOWED);
        var owner = player.getUUID();
        PermissionCheckEvent.EVENT.register((source, node) -> {
            if (!AtelierPermission.READ.node.equals(node)
                    || !(source instanceof CommandSourceStack stack)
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
        int sign = eye.getY() < (player.level().getMinBuildHeight() + player.level().getMaxBuildHeight() - 1) / 2
                ? 1
                : -1;
        float pitch = player.getXRot();
        var conversation = UUID.randomUUID();
        var background = projectionDraft(player, conversation, origin.above(sign * 48));
        var focused = projectionDraft(player, conversation, origin.above(sign * 80));
        var ids = Set.of(background.id().toString(), focused.id().toString());
        Capture capture = null;
        try {
            capture = new Capture(player);
            var coordinator = new AtelierServer();
            var open = AtelierServer.class.getDeclaredMethod("site", ServerPlayer.class);
            var refresh = AtelierServer.class.getDeclaredMethod("refresh", ServerPlayer.class);
            open.setAccessible(true);
            refresh.setAccessible(true);
            site = (Worksite) open.invoke(coordinator, player);
            refresh.invoke(coordinator, player);
            player.setXRot(90);
            var history = Capture.member(site, BuildHistory.class);
            var book = Capture.member(site, ProjectBook.class);
            var stream = Capture.member(site, ProjectionStream.class);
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
            var first = capture.drain(ids);
            require(first.size() == 3 && first.getLast().has("runs")
                    && focused.id().toString().equals(Values.required(first.getLast(), "action")),
                    "The current draft did not win the stream's first detail budget");
            site.tick();
            var second = capture.drain(ids);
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
                    capture.drain(ids);
                }
                refresh.invoke(coordinator, player);
                require(game.getTickCount() == tick, "The read pulse crossed a server tick");
                site.design(player, "projection_view", view);
                site.tick();
                require(capture.drain(ids).equals(first),
                        "Recovery did not replay both manifests and focused detail after the access event");
                site.tick();
                require(capture.drain(ids).equals(second) && focused.phase() == BuildAction.Phase.PREVIEW
                        && background.phase() == BuildAction.Phase.PREVIEW,
                        "Same-tick recovery lost the competing detail or authorized construction");
            }

            access.set(Decision.UNAVAILABLE);
            site.tick();
            var removed = capture.drain(ids);
            require(removed.size() == 2 && removed.stream().allMatch(event -> event.has("section")
                    && !event.has("runs") && !event.has("coverage"))
                    && removed.stream().map(event -> Values.required(event, "action")).collect(Collectors.toSet())
                            .equals(ids),
                    "A pending read decision did not immediately remove both drafts");
            site.tick();
            require(capture.drain(ids).isEmpty() && focused.phase() == BuildAction.Phase.PREVIEW,
                    "The suspended draft sent detail or resumed construction");

            access.set(Decision.ALLOWED);
            site.tick();
            require(capture.drain(ids).equals(first),
                    "Recovery did not replay the authorized manifests before the focused detail");
            require(focused.phase() == BuildAction.Phase.PREVIEW && background.phase() == BuildAction.Phase.PREVIEW,
                    "Projection recovery changed construction state");

            access.set(Decision.UNAVAILABLE);
            site.tick();
            capture.drain(ids);
            access.set(Decision.ALLOWED);
            var narrowed = new SelectionAccess(List.of(BlockBox.of(focused.bounds().min())), List.of());
            stream.tick(player, narrowed, true);
            var permitted = capture.drain(ids);
            require(permitted.size() == 2 && permitted.getFirst().equals(first.getFirst())
                    && permitted.getLast().has("runs")
                    && permitted.stream().allMatch(event -> background.id().toString().equals(
                            Values.required(event, "action"))),
                    "Privacy narrowed during the outage but recovery replayed the private draft");
            stream.setVisible(focused.design(), true, 0, true);

            access.set(Decision.UNAVAILABLE);
            site.tick();
            capture.drain(ids);
            access.set(Decision.ALLOWED);
            focused.replaceRemaining(BlockImage.of(Blocks.GOLD_BLOCK.defaultBlockState()));
            stream.describe(player, focused, Map.of());
            var manifest = capture.drain(ids).getFirst();
            require(!manifest.get("stream").equals(first.getLast().get("stream")),
                    "The replacement kept the original stream identity");
            site.tick();
            var replaced = capture.drain(ids);
            require(replaced.size() == 3 && replaced.get(1).equals(manifest)
                    && replaced.getLast().has("runs")
                    && background.id().toString().equals(Values.required(replaced.getLast(), "action")),
                    "A replacement replayed the old revision or inherited its priority");

            access.set(Decision.UNAVAILABLE);
            site.tick();
            capture.drain(ids);
            access.set(Decision.DENIED);
            site.tick();
            access.set(Decision.ALLOWED);
            site.tick();
            require(capture.drain(ids).isEmpty() && focused.finished() && background.finished(),
                    "A real revocation left a draft or resent its projection");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        } finally {
            if (capture != null) {
                capture.close();
            }
            access.set(Decision.ALLOWED);
            player.setXRot(pitch);
            if (site != null) {
                site.stop("End projection test");
            }
            background.releaseStorage();
            focused.releaseStorage();
        }
        LoggerFactory.getLogger("AtelierProjection").info("Projection access recovery and focus checks passed");
    }

    private static BuildAction projectionDraft(ServerPlayer player, UUID conversation, BlockPos origin) {
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var target = BlockImage.of(Blocks.QUARTZ_BLOCK.defaultBlockState());
        var edits = new ArrayList<Edit>(4096);
        for (var pos : BlockPos.betweenClosed(origin, origin.offset(15, 15, 15))) {
            edits.add(new Edit(pos.immutable(), before, target));
        }
        var action = new BuildAction(UUID.randomUUID(), player.getUUID(), "Codex@" + conversation, "Projection", 1,
                EditPages.store(edits), Map.of());
        action.stage(UUID.randomUUID());
        return action;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    record Delivery(List<AtelierPackets.Display> packets, int overviewStart) {
    }

    static final class Capture extends ChannelOutboundHandlerAdapter {
        private final Channel channel;
        private final List<AtelierPackets.Display> packets = new ArrayList<>();
        private int overviewStart;

        Capture(ServerPlayer player) throws ReflectiveOperationException {
            var connection = member(player.connection, Connection.class);
            channel = member(connection, Channel.class);
            channel.pipeline().addLast(this);
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            if (message instanceof ClientboundCustomPayloadPacket packet
                    && packet.payload() instanceof AtelierPackets.Display display) {
                packets.add(display);
            }
            context.write(message, promise);
        }

        List<JsonObject> drain(Set<String> actions) {
            try {
                return channel.eventLoop().submit(() -> {
                    var result = new ArrayList<JsonObject>();
                    for (var packet : packets) {
                        var event = JsonParser.parseString(packet.json()).getAsJsonObject();
                        if (event.has("stream") && actions.contains(Values.required(event, "action"))) {
                            result.add(event);
                        }
                    }
                    packets.clear();
                    return result;
                }).get(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            } catch (ExecutionException | TimeoutException e) {
                throw new AssertionError(e);
            }
        }

        // Queue the boundary after the detail writes and before the overview writes.
        void beginOverview() {
            channel.eventLoop().execute(() -> overviewStart = packets.size());
        }

        CompletableFuture<Delivery> finish() {
            var result = new CompletableFuture<Delivery>();
            channel.eventLoop().execute(() -> {
                detach();
                result.complete(new Delivery(packets, overviewStart));
            });
            return result;
        }

        void close() {
            channel.eventLoop().execute(this::detach);
        }

        private void detach() {
            var pipeline = channel.pipeline();
            if (pipeline.context(this) != null) {
                pipeline.remove(this);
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
    }

    record Writes(Set<BlockPos> runs, Set<BlockPos> coverage) {
    }

    static Writes decode(UUID design, Delivery delivery) {
        var manifests = new HashMap<String, JsonObject>();
        var runs = new HashSet<BlockPos>();
        var coverage = new HashSet<BlockPos>();
        var version = design.toString();
        for (int i = 0; i < delivery.packets().size(); i++) {
            var event = JsonParser.parseString(delivery.packets().get(i).json()).getAsJsonObject();
            if (!event.has("stream") || !version.equals(Values.text(event, "design", ""))) {
                continue;
            }
            var action = Values.required(event, "action");
            if (!event.has("section")) {
                manifests.put(action, event);
                continue;
            }

            var manifest = manifests.get(action);
            if (manifest == null || !manifest.get("stream").equals(event.get("stream"))
                    || manifest.get("planned").getAsInt() <= 0) {
                throw new AssertionError("Stream section has no matching drawable manifest: " + action);
            }

            boolean hasRuns = event.has("runs");
            boolean hasCoverage = event.has("coverage");
            if (!hasRuns && !hasCoverage) {
                continue;
            }
            if (hasRuns == hasCoverage || hasRuns != (i < delivery.overviewStart())) {
                throw new AssertionError("Unexpected encoding for streamed section of " + action);
            }

            var section = SectionPos.of(event.get("section").getAsLong());
            if (hasRuns) {
                ProjectionWire.decode(event.get("runs").getAsString(),
                        (local, target, before) -> add(runs, section, local));
            } else {
                if (!mask(event, "removed").isEmpty()) {
                    throw new AssertionError("Non-removal projection showed removed blocks");
                }
                var mask = mask(event, "coverage");
                for (int local = mask.nextSetBit(0); local >= 0; local = mask.nextSetBit(local + 1)) {
                    add(coverage, section, (short) local);
                }
            }
        }
        return new Writes(runs, coverage);
    }

    private static BitSet mask(JsonObject event, String field) {
        var data = event.get(field).getAsString();
        if (data.length() > 684) {
            throw new AssertionError("Oversized projection mask: " + field);
        }
        var bits = BitSet.valueOf(Base64.getDecoder().decode(data));
        if (bits.length() > 4096) {
            throw new AssertionError("Invalid projection mask: " + field);
        }
        return bits;
    }

    private static void add(Set<BlockPos> cells, SectionPos section, short local) {
        var pos = section.relativeToBlockPos(local);
        if (!cells.add(pos)) {
            throw new AssertionError("Duplicate streamed write at " + pos);
        }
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
                if (!(tile instanceof ProjectionStream.Tile sent) || sent.mode() != ProjectionStream.Mode.DISTANT) {
                    throw new AssertionError("Expected the distant overview outside view distance");
                }
            }
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }
}
