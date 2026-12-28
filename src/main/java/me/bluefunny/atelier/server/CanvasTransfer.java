package me.bluefunny.atelier.server;

import java.util.ArrayList;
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
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Per-player, per-world transfer. Only the final packet can submit a plan. */
final class CanvasTransfer implements AutoCloseable {
    final UUID id = UUID.randomUUID();
    final JsonObject parameters;
    final String conversation;
    private final ServerPlayer owner;
    private final List<BlockBox> pages;
    private final List<String> revisions = new ArrayList<>();
    private final AxiomTool tool;
    private final Map<BlockPos, BlockState> overlay;
    private final BooleanSupplier stale;
    private final Set<AxiomTool> required;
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
        var area = Values.box(args);
        WorldSurvey.checkRegion(owner, area);
        required = AxiomCanvas.tools(args);
        required.forEach(t -> t.require(owner));
        if (tool.edit() && !NativeBatch.canBuild(owner)) {
            throw new IllegalStateException("Axiom building permission is required");
        }
        pages = CanvasPages.split(area);
        if (tool.edit()) {
            Values.id(args, "request");
            parameters.addProperty("instrument", tool.id());
        }
        watch = marks.new Inspection();
        touch();
    }

    private void touch() {
        expires = WorkOrigin.level(owner).getGameTime() + 1200;
    }

    boolean expired(long now) {
        return closed || !reading && now >= expires || stale.getAsBoolean() || !watch.changed.isEmpty()
                || tool.edit() && !NativeBatch.canBuild(owner) || required.stream().anyMatch(t -> !t.allowed(owner));
    }

    private void requireCurrent(ServerPlayer player) {
        if (player != owner || expired(WorkOrigin.level(player).getGameTime())) {
            throw new IllegalStateException("The Axiom workspace expired or changed. Read it again.");
        }
        WorldSurvey.checkRegion(player, Values.box(parameters));
    }

    private void checkPacket(ServerPlayer player, JsonObject packet) {
        requireCurrent(player);
        if (reading || !conversation.equals(Values.required(packet, "conversation"))) {
            throw new IllegalStateException("This Axiom transfer is busy or belongs to a different session");
        }
    }

    CompletableFuture<JsonObject> read(ServerPlayer player, JsonObject packet) {
        checkPacket(player, packet);
        int index = revisions.size();
        if (index >= pages.size() || index != Values.integer(packet, "partIndex", 0, 0, pages.size() - 1)) {
            throw new IllegalStateException("Out-of-order Axiom scene page");
        }

        reading = true;
        var bounds = pages.get(index);
        return WorldSurvey.readPage(player, bounds, () -> closed || stale.getAsBoolean() || !watch.changed.isEmpty())
                .thenApply(world -> {
                    requireCurrent(player);
                    var view = world.withProjection(overlay).inspect(watch::source);
                    var reply = AxiomCanvas.scene(bounds, tool, view);
                    if (reply.has("error") || reply.get("unknown").getAsInt() != 0) {
                        throw new IllegalStateException("Every Axiom page must be fully loaded before calculation");
                    }

                    revisions.add(tool.edit() ? AxiomCanvas.revision(bounds, view) : "");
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
            output = new BuildPlan.Workspace(parameters);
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
                WorldSurvey.checkRegion(player, Values.box(parameters));
                required.forEach(t -> t.require(player));
            }

            private CompletableFuture<Boolean> advance() {
                guard();
                var bounds = pages.get(next);
                return WorldSurvey.readPage(player, bounds, cancelled).thenApply(world -> {
                    guard();
                    var view = world.withProjection(overlay).inspect(inspection::source);
                    if (!revisions.get(next).equals(AxiomCanvas.revision(bounds, view))) {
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
            watch.close();
            watch = null;
        }
    }
}
