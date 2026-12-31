package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.axiom.CanvasPages;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.ObservedBlock.Fields;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Per-player, per-world transfer. Only the final packet can submit a plan. */
final class CanvasTransfer implements AutoCloseable {
    enum End {
        EXPIRED("The Axiom workspace expired between pages. Read it again."),
        CHANGED("The Axiom workspace or its permissions changed. Read it again."),
        CANCELLED("The Axiom workspace was closed."),
        FAILED("The Axiom workspace was discarded after a processing failure."),
        COMPLETE("The Axiom transfer already finished. Read it again for a new calculation.");

        private final String message;

        End(String message) {
            this.message = message;
        }

        IllegalStateException failure() {
            return new IllegalStateException(message);
        }
    }

    final UUID id = UUID.randomUUID();
    final JsonObject parameters;
    final String conversation;
    private final ServerPlayer owner;
    private final BlockBox area;
    private final List<BlockBox> pages;
    private final List<String> revisions = new ArrayList<>();
    private final AxiomTool tool;
    private final boolean metadataOnly;
    private final boolean writesBiomes;
    private Set<String> analyzed;
    private final Map<BlockPos, BlockState> overlay;
    private final BooleanSupplier stale;
    final AxiomTool.Instruments required;
    private SiteMarks.Inspection watch;
    private BuildPlan.Workspace output;
    private long expires;
    private int received;
    private int lastPage = -1;
    private boolean reading;
    private boolean closed;

    CanvasTransfer(ServerPlayer owner, JsonObject args, Map<BlockPos, BlockState> overlay, SiteMarks marks,
            BooleanSupplier stale) {
        this.owner = owner;
        this.overlay = overlay;
        this.stale = stale;
        parameters = args.deepCopy();
        conversation = Values.required(args, "conversation");
        tool = AxiomTool.check(args, AxiomTool.find(Values.required(args, "op")).edit());
        metadataOnly = tool.metadataOnly(args);
        writesBiomes = tool == AxiomTool.BIOME_PAINTER || tool == AxiomTool.SET_BIOME;
        if (tool == AxiomTool.ANALYZE && !args.has("review") && !args.has("selector")
                && !(args.has("config") && Values.flag(args.getAsJsonObject("config"), "blockEntitiesOnly", false))
                && Values.integer(args, "biomeOffset", 0, 0, Integer.MAX_VALUE) == 0) {
            analyzed = new HashSet<>();
        }
        required = AxiomTool.instruments(args);
        required.require(owner);
        if (metadataOnly) {
            area = null;
            pages = List.of();
        } else {
            area = Values.box(args);
            WorldSurvey.checkRegion(owner, area);
            pages = CanvasPages.split(area);
        }
        if (tool.edit()) {
            Values.id(args, "request");
            parameters.addProperty("instrument", tool.id());
        }
        if (!metadataOnly) {
            watch = marks.new Inspection();
        }
        touch();
    }

    private WorldSurvey inspect(WorldSurvey world, SiteMarks.Inspection inspection) {
        int fields = writesBiomes
                ? Fields.ALL
                : tool == AxiomTool.ANALYZE ? Fields.STATE | Fields.BIOME : tool.edit() ? Fields.BLOCK : Fields.STATE;
        return world.withProjection(overlay).inspect((chunk, pos) -> inspection.source(chunk, pos, fields));
    }

    private static String entityPresence(BlockBox page, WorldSurvey view) {
        var bits = new BitSet();
        int offset = 0;
        for (var pos : BlockPos.betweenClosed(page.min(), page.max())) {
            int presence = entityPresence(view, pos);
            if ((presence & 1) != 0) {
                bits.set(offset);
            }
            if ((presence & 2) != 0) {
                bits.set(offset + 1);
            }
            offset += 2;
        }
        return Base64.getEncoder().encodeToString(bits.toByteArray());
    }

    private static int entityPresence(WorldSurvey view, BlockPos pos) {
        var chunk = view.chunk(pos);
        if (chunk == null) {
            return 3;
        }

        try {
            var live = chunk.getBlockState(pos);
            var edit = view.planned(pos);
            if (edit == null) {
                return BlockImage.liveEntity(chunk, pos, live) == null ? 0 : 1;
            }

            var target = edit.target();
            if (target.entityIssue() != null) {
                return target.entityIssue() == BlockImage.EntityIssue.MISSING ? 2 : 3;
            }
            if (target.data() != null) {
                return 1;
            }
            if (target.state().getBlock() == live.getBlock()) {
                var entity = BlockImage.liveEntity(chunk, pos, live);
                if (target.state() == live
                        || entity != null && BlockImage.compatibleEntity(entity, pos, target.state())) {
                    return entity == null ? 0 : 1;
                }
            }
            return BlockImage.createEntity(pos, target.state()) == null ? 0 : 1;
        } catch (BlockImage.EntityUnavailable unavailable) {
            return unavailable.issue() == BlockImage.EntityIssue.MISSING ? 2 : 3;
        }
    }

    private String revision(BlockBox bounds, WorldSurvey view, String presence) {
        return AxiomCanvas.revision(bounds, view, writesBiomes).concat(presence);
    }

    void finishAnalysis(SiteMarks marks, SiteMarks.Scope scope) {
        if (analyzed != null && queryComplete() && !watch.sourceChanged()) {
            marks.observeBiomes(scope, conversation, watch.read);
        }
    }

    private void touch() {
        expires = WorkOrigin.level(owner).getGameTime() + 1200;
    }

    private End inactiveReason(long now) {
        if (closed) {
            return End.CANCELLED;
        }
        if (stale.getAsBoolean() || watch != null && !watch.changed.isEmpty()) {
            return End.CHANGED;
        }
        return !reading && now >= expires ? End.EXPIRED : null;
    }

    End endReason(long now) {
        var end = inactiveReason(now);
        if (end == null && !required.allowed(owner)) {
            return End.CHANGED;
        }
        return end;
    }

    private void requireCurrent(ServerPlayer player) {
        if (player != owner) {
            throw new IllegalStateException("The Axiom workspace belongs to a different player");
        }
        if (!metadataOnly) {
            WorldSurvey.checkRegion(player, area);
        }
        required.require(player);
        var end = inactiveReason(WorkOrigin.level(player).getGameTime());
        if (end != null) {
            throw end.failure();
        }
    }

    private void checkPacket(ServerPlayer player, JsonObject packet) {
        requireCurrent(player);
        if (reading || !conversation.equals(Values.required(packet, "conversation"))) {
            throw new IllegalStateException("This Axiom transfer is busy or belongs to a different session");
        }
    }

    CompletableFuture<JsonObject> read(ServerPlayer player, JsonObject packet) {
        checkPacket(player, packet);
        if (metadataOnly) {
            var reply = new JsonObject();
            reply.addProperty("metadataOnly", true);
            return CompletableFuture.completedFuture(reply);
        }

        int index = revisions.size();
        if (index >= pages.size() || index != Values.integer(packet, "partIndex", 0, 0, pages.size() - 1)) {
            throw new IllegalStateException("Out-of-order Axiom scene page");
        }

        reading = true;
        var bounds = pages.get(index);
        return WorldSurvey.readPage(player, bounds, () -> closed || stale.getAsBoolean() || !watch.changed.isEmpty())
                .thenApply(world -> {
                    requireCurrent(player);
                    var view = inspect(world, watch);
                    var reply = AxiomCanvas.scene(bounds, tool, view);
                    if (reply.has("error") || reply.get("unknown").getAsInt() != 0) {
                        throw new IllegalStateException("Every Axiom page must be fully loaded before calculation");
                    }

                    if (analyzed != null) {
                        reply.getAsJsonObject("biomeNames").entrySet()
                                .forEach(e -> analyzed.add(e.getValue().getAsString()));
                        if (analyzed.size() > AxiomCanvas.CLASS_PAGE
                                || reply.getAsJsonArray("biomes").asList().stream().anyMatch(b -> b.getAsInt() < 0)) {
                            analyzed = null;
                        }
                    }
                    var presence = "";
                    if (tool.stateOnlyTransform(parameters)) {
                        presence = entityPresence(bounds, view);
                        reply.addProperty("entityPresence", presence);
                    }
                    revisions.add(tool.edit() ? revision(bounds, view, presence) : "");
                    reply.addProperty("canvas", id.toString());
                    reply.addProperty("partIndex", index);
                    reply.addProperty("lastPart", pages.size() == revisions.size());
                    reading = false;
                    touch();
                    return reply;
                });
    }

    boolean queryComplete() {
        return !tool.edit() && revisions.size() == pages.size();
    }

    void receive(ServerPlayer player, JsonObject packet) {
        checkPacket(player, packet);
        if (!tool.edit() || revisions.size() != pages.size()
                || !Values.id(parameters, "request").equals(Values.id(packet, "request"))
                || received != Values.integer(packet, "partIndex", -1, 0, pages.size() - 1)) {
            throw new IllegalArgumentException("Incomplete or out-of-order Axiom tool result");
        }
        int index = Values.integer(packet, "window", -1, 0, pages.size() - 1);
        if (index <= lastPage) {
            throw new IllegalArgumentException("Duplicate or out-of-order Axiom output window");
        }

        if (output == null) {
            output = new BuildPlan.Workspace(WorkOrigin.level(player), parameters);
        }
        output.append(pages.get(index), Values.required(packet, "data"));
        received++;
        lastPage = index;
        touch();
    }

    /** Re-read every input window, including those with no output such as a copy source. */
    CompletableFuture<BuildPlan> verify(ServerPlayer player, WorkSlices slices, BooleanSupplier cancelled,
            SiteMarks.Inspection inspection) {
        var task = new Object() {
            private int next;

            private void guard() {
                if (cancelled.getAsBoolean() || stale.getAsBoolean()) {
                    throw new IllegalStateException("Axiom projection or permissions changed during submission");
                }
                WorldSurvey.checkRegion(player, area);
                required.require(player);
            }

            private CompletableFuture<Boolean> advance() {
                guard();
                var bounds = pages.get(next);
                return WorldSurvey.readPage(player, bounds, cancelled).thenApply(world -> {
                    guard();
                    var view = inspect(world, inspection);
                    var presence = tool.stateOnlyTransform(parameters) ? entityPresence(bounds, view) : "";
                    if (!revisions.get(next).equals(revision(bounds, view, presence))) {
                        throw new IllegalStateException("Axiom workspace changed during calculation. Read it again.");
                    }
                    return ++next < pages.size();
                });
            }
        };
        return slices.run(task::advance, output::finish);
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            if (watch != null) {
                watch.close();
                watch = null;
            }
        }
    }
}
