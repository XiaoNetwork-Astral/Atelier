package me.bluefunny.atelier.client;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

/** Real resize cards and world edits in the disposable PortSmoke work world. */
public final class AdjustmentProbe {
    private static final Component SELECTED = Component.translatable("atelier.decision.approve_selected");
    private static final Component ALL = Component.translatable("atelier.decision.approve_all");
    private static final int COUNT = 8;
    private static final int TOWER = COUNT - 1;

    private enum Step {
        START,
        AIRBORNE,
        CONNECT,
        BASE_REVIEW,
        BASE_LIVE,
        BEFORE,
        PENDING,
        CARD,
        TOP,
        SCROLL,
        SCROLLED,
        SUBSET,
        REMAINDER,
        BULK,
        CAP_REVIEW,
        CAP_LIVE,
        AFTER,
        WITHDRAW,
        STOP,
        WITHDRAWN,
        DONE
    }

    private record Change(Anchors.Anchor original, BlockBox proposal) {
        int id() {
            return original.id();
        }
    }

    private final Consumer<String> capture;
    private final List<Change> changes = new ArrayList<>(COUNT);
    private final Fixture model = new Fixture();
    private Step step = Step.START;
    private long since = System.nanoTime();
    private AtelierSession root;
    private AtelierSession session;
    private AtelierScreen chat;
    private Vec3 station;
    private BlockPos tower;
    private BlockPos top;
    private BlockState copper;
    private CompletableFuture<?> serverWork;
    private FrameSample frames;
    private List<Team.Question> batch;
    private Team.Question withdrawn;

    public AdjustmentProbe(Consumer<String> capture) {
        this.capture = capture;
    }

    public boolean tick(Minecraft client) {
        if (System.nanoTime() - since >= 30_000_000_000L) {
            String state = session == null
                    ? ""
                    : ": " + session.status() + ", draft=" + session.design().hasDraft()
                            + ", active=" + session.results().active() + ", locked=" + session.anchors().hasLocks();
            if (step == Step.CAP_LIVE && client.level != null) {
                state += ", crown=" + client.level.getBlockState(top);
            }
            throw new AssertionError("Timed out at " + step + state);
        }
        if (model.active().failure != null) {
            throw model.active().failure;
        }
        if (serverWork != null) {
            if (!serverWork.isDone()) {
                return false;
            }
            serverWork.join();
            serverWork = null;
        }

        switch (step) {
            case START -> {
                if (client.player == null || client.getSingleplayerServer() == null || client.level == null) {
                    return false;
                }
                root = AtelierClient.session();
                if (!root.reviewAccessible()) {
                    return false;
                }
                start(client);
            }
            case AIRBORNE -> {
                if (!client.player.getAbilities().flying || client.player.position().distanceToSqr(station) >= 4) {
                    return false;
                }
                serverWork = ReachProbe.alignStation(client, station);
            }
            case CONNECT -> {
                if (root.conversations().opening() || !client.player.getAbilities().flying
                        || client.player.position().distanceToSqr(station) > .01) {
                    return false;
                }
                session = root.conversations().active();
                require(session != root && session.ready() && model.fork != null, "Missing fixture chat");
                session.design().automatic(false);
                client.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(tower.offset(-4, 1, -2)));
                claim("base-claim", List.of(changes.getLast()));
                model.active().queue.add(history -> {
                    receipt(history, "base-claim");
                    return response(call("build-base", "atelier_build", construction(false)));
                });
                present(false);
                send("Build a short stone tower with a gold center column.");
            }
            case BASE_REVIEW, CAP_REVIEW -> {
                if (!session.design().canApprove() || session.busy()) {
                    return false;
                }
                if (step == Step.CAP_REVIEW) {
                    require(session.team().question() == null, "Bulk approval left a selection pending");
                    checkRanges(true, true);
                }
                require(session.design().size() == (step == Step.BASE_REVIEW ? 5 : 3), "Wrong construction draft size");
                session.design().approve();
            }
            case BASE_LIVE, CAP_LIVE -> {
                boolean expanded = step == Step.CAP_LIVE;
                if (session.design().hasDraft() || session.results().active() || !levelMatches(client, expanded)) {
                    return false;
                }
                checkServer(client, expanded);
            }
            case BEFORE -> {
                if (!settled()) {
                    return false;
                }
                capture.accept("adjustment-model-before");
                claim("resize-claim", changes);
                var requests = new JsonArray();
                for (int i = 0; i < COUNT; i++) {
                    var change = changes.get(i);
                    requests.add(resize("resize-" + i, change, change.proposal()));
                }
                model.active().queue.add(history -> {
                    receipt(history, "resize-claim");
                    return response(requests);
                });
                model.active().queue.add(history -> {
                    for (int i = 0; i < COUNT; i++) {
                        var approved = receipt(history, "resize-" + i);
                        require(Values.flag(approved, "allowed", false) && approved.has("selection"),
                                "Missing accepted resize receipt: " + approved);
                    }
                    return response(call("build-cap", "atelier_build", construction(true)));
                });
                present(true);
                send("Shrink the first four selections and raise the other four, then add a copper crown to the tower.");
            }
            case PENDING -> {
                var head = session.team().question();
                if (head == null) {
                    return false;
                }
                if (batch == null) {
                    batch = head.batch();
                    require(batch.size() == COUNT && session.lines().stream()
                            .filter(line -> "question".equals(line.status())).count() == 1,
                            "The parallel changes did not make one review");
                    for (int i = 0; i < COUNT; i++) {
                        var item = batch.get(i);
                        var change = changes.get(i);
                        require(item.region() == change.id() && item.originalBounds().equals(change.original().bounds())
                                && item.proposedBounds().equals(change.proposal()),
                                "Wrong preview bounds for " + change.id());
                    }
                    frames = new FrameSample(session);
                    since = System.nanoTime();
                }
                checkRanges(false, false);
                frames.sample(client, session);
                if (!settled()) {
                    return false;
                }
                frames.expect(client, batch);
                capture.accept("adjustment-pending-bounds");
                chat = new AtelierScreen(session, root.anchors());
                client.gui.setScreen(chat);
            }
            case CARD -> {
                if (!settled()) {
                    return false;
                }
                require(client.gui.screen() == chat, "Resize card lost its chat");
                click(client, batch.getFirst().label());
                require(client.gui.screen() != chat && button(client, ALL) != null, "Batch card did not open a review");
            }
            case TOP -> {
                if (!settled()) {
                    return false;
                }
                var first = batch.getFirst().itemLabel();
                var last = batch.getLast().itemLabel();
                require(!button(client, SELECTED).active && button(client, last) == null,
                        "Expected an unchecked review with rows below the viewport");
                click(client, first);
                require(button(client, SELECTED).active, "Checking a row did not enable selected approval");
                click(client, first);
                require(!button(client, SELECTED).active, "Unchecking the row left selected approval enabled");
                click(client, first);
            }
            case SCROLL -> {
                capture.accept("adjustment-batch-top");
                var first = button(client, batch.getFirst().itemLabel());
                require(first != null, "Expected the first item before scrolling");
                var screen = client.gui.screen();
                for (int i = 0; i < 24; i++) {
                    require(screen.mouseScrolled(centerX(first), centerY(first), 0, -1),
                            "Review ignored list scrolling");
                }
                require(button(client, batch.getFirst().itemLabel()) == null,
                        "Scrolling did not replace the first choice");
                click(client, batch.getLast().itemLabel());
            }
            case SCROLLED -> {
                if (!settled()) {
                    return false;
                }
                capture.accept("adjustment-batch-scrolled");
            }
            case SUBSET -> {
                checkRanges(false, false);
                click(client, SELECTED);
                require(client.gui.screen() == chat, "Selected approval did not close the review");
            }
            case REMAINDER -> {
                var head = session.team().question();
                require(head != null, "Selected approval consumed unchecked changes");
                if (head.batchSubmitting() || !settled()) {
                    return false;
                }
                checkRanges(true, false);
                require(head.batch().equals(batch.subList(1, TOWER)), "Unchecked choices were not retained");
                click(client, head.label());
                require(client.gui.screen() != chat && button(client, ALL) != null,
                        "Remainder did not reopen its batch review");
            }
            case BULK -> {
                if (!settled()) {
                    return false;
                }
                click(client, ALL);
                require(client.gui.screen() == chat, "Bulk approval did not close the review");
                client.gui.setScreen(null);
            }
            case AFTER -> {
                if (!settled()) {
                    return false;
                }
                checkRanges(true, true);
                capture.accept("adjustment-model-after");
                claim("withdraw-claim", List.of(changes.getLast()));
                var change = changes.getLast();
                model.active().queue.add(history -> {
                    receipt(history, "withdraw-claim");
                    return response(resize("withdraw", change, change.original().bounds()));
                });
                send("Show what shrinking the crown selection back would look like before changing it.");
            }
            case WITHDRAW -> {
                var head = session.team().question();
                if (head == null) {
                    return false;
                }
                if (withdrawn == null) {
                    withdrawn = head;
                    require(head.batch().equals(List.of(head)) && head.region() == changes.getLast().id()
                            && head.originalBounds().equals(changes.getLast().proposal())
                            && head.proposedBounds().equals(changes.getLast().original().bounds()),
                            "Withdrawal fixture did not ask to restore the exact original range");
                    PreviewMotionChecks.currentAdjustment(client, session, root, head);
                    frames = new FrameSample(session);
                    since = System.nanoTime();
                }
                frames.sample(client, session);
                if (!settled()) {
                    return false;
                }
                frames.expect(client, List.of(head));
                checkRanges(true, true);
                capture.accept("adjustment-withdraw-pending");
            }
            case STOP -> {
                require(withdrawn.adjustmentState() == Team.AdjustmentState.PENDING, "Preview expired before stopping");
                session.interrupt();
                frames.sample(client, session);
                frames.expect(client, List.of());
            }
            case WITHDRAWN -> {
                if (!settled() || !session.link().idle()) {
                    return false;
                }
                require(session.team().question() == null && withdrawn.adjustmentState() == Team.AdjustmentState.INVALID
                        && session.lines().stream().anyMatch(line -> "expired".equals(line.status())),
                        "Stopping did not withdraw the resize and expire its card");
                frames.sample(client, session);
                frames.expect(client, List.of());
                checkRanges(true, true);
                require(levelMatches(client, true), "Withdrawing the proposal changed the model");
                capture.accept("adjustment-withdrawn");
            }
            case DONE -> {
                return true;
            }
        }
        next(Step.values()[step.ordinal() + 1]);
        return false;
    }

    private void next(Step next) {
        step = next;
        since = System.nanoTime();
    }

    private boolean settled() {
        return System.nanoTime() - since >= 550_000_000L;
    }

    private void start(Minecraft client) {
        require(!root.connected() && !root.connecting() && root.anchors().size() == 0
                && client.player.isCreative() && client.gui.screen() == null && !client.gui.hud.isHidden()
                && root.workspace().showRegions(), "Expected the fresh, visible creative worksite");
        FeedbackWindows.dismissIntro(root);
        copper = Values.state(client.level, "minecraft:waxed_copper_block");
        var pos = client.player.blockPosition();
        var base = new BlockPos(pos.getX() & ~15, 174, pos.getZ() & ~15);
        var anchors = root.anchors();
        for (int i = 0; i < COUNT; i++) {
            var min = base.offset(1 + 4 * (i % 4), 0, 2 + 6 * (i / 4));
            var max = min.offset(2, 2, 1);
            require(anchors.add(min) && anchors.extend(max), "Could not frame workshop bay " + (i + 1));
            var anchor = anchors.find(anchors.lastId());
            require(anchors.rename(anchor, "Workshop bay " + (i + 1)), "Could not name workshop bay");
            anchor = anchors.find(anchor.id());
            anchors.permission(anchor, Anchors.Permission.WRITE);
            changes.add(new Change(anchor, BlockBox.of(min, i < 4 ? max.west() : max.above(2))));
        }
        tower = changes.getLast().original().bounds().min();
        top = tower.above(3);
        station = Vec3.atBottomCenterOf(base.offset(12, 6, -8));
        var server = client.getSingleplayerServer();
        var playerId = client.player.getUUID();
        serverWork = server.submit(() -> {
            var level = server.overworld();
            for (var posInModel : BlockPos.betweenClosed(tower, top.east(2))) {
                require(level.getBlockState(posInModel).isAir(), "Construction overlapped existing terrain");
            }
            var player = server.getPlayerList().getPlayer(playerId);
            require(player != null, "Integrated player disappeared");
            // Send the new airborne position before enabling flight: the old ground tick can cancel it.
            player.setDeltaMovement(Vec3.ZERO);
            player.teleportTo(station.x, station.y, station.z);
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
        });
        root.connectApi(model);
        root.conversations().create();
    }

    private JsonObject construction(boolean expanded) {
        var parts = new JsonArray();
        if (expanded) {
            parts.add(part(top, top.east(2), "copper_block"));
        } else {
            parts.add(part(tower, tower.east(2), "polished_deepslate"));
            parts.add(part(tower.east().above(), tower.east().above(2), "gold_block"));
        }
        var args = new JsonObject();
        args.add("parts", parts);
        return args;
    }

    private static JsonObject part(BlockPos from, BlockPos to, String block) {
        var part = Values.box(BlockBox.of(from, to));
        part.addProperty("block", block);
        return part;
    }

    private void checkRanges(boolean subset, boolean all) {
        for (int i = 0; i < COUNT; i++) {
            var change = changes.get(i);
            var live = root.anchors().find(change.id());
            boolean accepted = all || subset && (i == 0 || i == TOWER);
            require(live != null && (accepted ? live.bounds().equals(change.proposal()) : live == change.original())
                    && root.anchors().permission(live) == Anchors.Permission.WRITE,
                    "Unexpected live bounds or permissions for " + change.id() + " at " + step);
        }
    }

    private boolean levelMatches(Minecraft client, boolean expanded) {
        return matches(client.level::getBlockState, expanded);
    }

    private void checkServer(Minecraft client, boolean expanded) {
        var server = client.getSingleplayerServer();
        serverWork = server.submit(() -> {
            require(matches(server.overworld()::getBlockState, expanded), "Server model does not match the snapshot");
        });
    }

    private boolean matches(Function<BlockPos, BlockState> state, boolean expanded) {
        for (var pos : BlockPos.betweenClosed(tower, top.east(2))) {
            var actual = state.apply(pos);
            boolean matches = pos.getY() == tower.getY()
                    ? actual.is(Blocks.POLISHED_DEEPSLATE)
                    : pos.getY() == top.getY()
                            ? expanded ? actual == copper : actual.is(Blocks.AIR)
                            : pos.getX() == tower.getX() + 1 ? actual.is(Blocks.GOLD_BLOCK) : actual.is(Blocks.AIR);
            if (!matches) {
                return false;
            }
        }
        return true;
    }

    private void send(String message) {
        require(session.send(message), "Could not deliver the workshop instruction");
    }

    private void claim(String id, List<Change> selected) {
        var ids = new JsonArray();
        selected.forEach(change -> ids.add(change.id()));
        var args = action("claim");
        args.add("regions", ids);
        model.active().queue.add(ignored -> response(call(id, "atelier_action", args)));
    }

    private void present(boolean expanded) {
        String id = expanded ? "present-cap" : "present-base";
        model.active().queue.add(history -> {
            var built = receipt(history, expanded ? "build-cap" : "build-base");
            require(built.has("planned") && built.get("planned").getAsInt() == (expanded ? 3 : 5),
                    "Wrong planned model: " + built);
            return response(call(id, "atelier_action", action("present")));
        });
        model.active().queue.add(history -> {
            require(Values.flag(receipt(history, id), "presented", false), "Draft was not presented");
            var reply = assistant();
            reply.addProperty("content", expanded ? "The copper crown is ready." : "The tower base is ready.");
            return reply;
        });
    }

    private static JsonObject resize(String id, Change change, BlockBox box) {
        var args = action("resize");
        args.addProperty("region", change.id());
        args.add("area", Values.box(box));
        return call(id, "atelier_team", args);
    }

    private static JsonObject action(String op) {
        var args = new JsonObject();
        args.addProperty("op", op);
        return args;
    }

    private static JsonObject call(String id, String name, JsonObject args) {
        var function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", args.toString());
        var call = new JsonObject();
        call.addProperty("id", id);
        call.addProperty("type", "function");
        call.add("function", function);
        return call;
    }

    private static JsonObject assistant() {
        var reply = new JsonObject();
        reply.addProperty("role", "assistant");
        return reply;
    }

    private static JsonObject response(JsonObject call) {
        var calls = new JsonArray();
        calls.add(call);
        return response(calls);
    }

    private static JsonObject response(JsonArray calls) {
        var reply = assistant();
        reply.add("tool_calls", calls);
        return reply;
    }

    private static JsonObject receipt(JsonArray history, String id) {
        for (int i = history.size() - 1; i >= 0; i--) {
            var message = history.get(i).getAsJsonObject();
            if (id.equals(Values.text(message, "tool_call_id", ""))) {
                var body = JsonParser.parseString(message.get("content").getAsString()).getAsJsonObject();
                require(!body.has("error") && Values.flag(body, "ok", true), id + " failed: " + body);
                return body;
            }
        }
        throw new AssertionError("Missing tool result: " + id);
    }

    private static Button button(Minecraft client, Component label) {
        return client.gui.screen().children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(widget -> widget.visible && label.getString().equals(widget.getMessage().getString()))
                .findFirst().orElse(null);
    }

    private static double centerX(Button button) {
        return button.getX() + button.getWidth() / 2.0;
    }

    private static double centerY(Button button) {
        return button.getY() + button.getHeight() / 2.0;
    }

    private static void click(Minecraft client, Component label) {
        var button = button(client, label);
        require(button != null && button.active, "Missing decision input: " + label.getString());
        var event = new MouseButtonEvent(centerX(button), centerY(button),
                new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        var screen = client.gui.screen();
        require(screen.mouseClicked(event, false), "Ignored decision click: " + label.getString());
        if (client.gui.screen() != null) {
            client.gui.screen().mouseReleased(event);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class Fixture implements ModelConnection {
        final ArrayDeque<Function<JsonArray, JsonObject>> queue = new ArrayDeque<>();
        Fixture fork;
        AssertionError failure;

        Fixture active() {
            return fork == null ? this : fork;
        }

        @Override
        public String provider() {
            return "Workshop fixture";
        }

        @Override
        public Fixture fork() {
            fork = new Fixture();
            return fork;
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            try {
                require(!queue.isEmpty(), "Unexpected model request");
                return CompletableFuture.completedFuture(queue.removeFirst().apply(history));
            } catch (RuntimeException | AssertionError error) {
                failure = new AssertionError("Workshop tool exchange", error);
                return CompletableFuture.failedFuture(failure);
            }
        }

        @Override
        public void close() {
            queue.clear();
        }
    }

    /** Samples the production frame generator without registering extra world render callbacks. */
    private static final class FrameSample {
        private final PreviewRenderer renderer;
        private final Method frames;
        private final Constructor<?> frame;

        FrameSample(AtelierSession session) {
            renderer = new PreviewRenderer(session.anchors(), session.workspace());
            try {
                frames = PreviewRenderer.class.getDeclaredMethod("adjustmentFrames", Minecraft.class, long.class);
                frames.setAccessible(true);
                frame = Class.forName(PreviewRenderer.class.getPackageName() + ".RegionOverlay$BoundsPreview")
                        .getDeclaredConstructor(int.class, AABB.class, AABB.class, float.class, float.class);
                frame.setAccessible(true);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }

        void sample(Minecraft client, AtelierSession source) {
            renderer.selectionAdjustments(source);
            at(client);
        }

        void expect(Minecraft client, List<Team.Question> expected) {
            var actual = at(client);
            require(actual.size() == expected.size(), "Unexpected selection preview count: " + actual);
            for (var question : expected) {
                try {
                    require(actual.contains(frame.newInstance(question.region(), question.originalBounds().aabb(),
                            question.proposedBounds().aabb(), 1f, 0f)), "Wrong selection preview: " + actual);
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError(failure);
                }
            }
        }

        private List<?> at(Minecraft client) {
            try {
                return (List<?>) frames.invoke(renderer, client, System.nanoTime());
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }
    }
}
