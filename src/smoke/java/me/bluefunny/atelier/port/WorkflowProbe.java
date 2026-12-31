package me.bluefunny.atelier.port;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.client.AdjustmentProbe;
import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.ConversationProbe;
import me.bluefunny.atelier.client.InheritanceProbe;
import me.bluefunny.atelier.client.ReachProbe;
import me.bluefunny.atelier.client.ReviewReceiptProbe;
import me.bluefunny.atelier.client.ScopeProbe;
import me.bluefunny.atelier.client.SelectionProbe;
import me.bluefunny.atelier.client.SelectionSaveChecks;
import me.bluefunny.atelier.client.SelectionStopChecks;
import me.bluefunny.atelier.client.StructureProbe;
import me.bluefunny.atelier.client.ui.ConnectProbe;
import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.client.ui.OwnerPanelProbe;
import me.bluefunny.atelier.client.ui.SaveOrderProbe;
import me.bluefunny.atelier.server.CheckProbe;
import me.bluefunny.atelier.server.ContainerProbe;
import me.bluefunny.atelier.server.FootprintProbe;
import me.bluefunny.atelier.server.LinkProbe;
import me.bluefunny.atelier.server.LinkedOutcomeProbe;
import me.bluefunny.atelier.server.NbtLoadProbe;
import me.bluefunny.atelier.server.NbtReviewProbe;
import me.bluefunny.atelier.server.PersistProbe;
import me.bluefunny.atelier.server.RepairPageProbe;
import me.bluefunny.atelier.server.RewindProbe;
import me.bluefunny.atelier.server.SourceProbe;
import me.bluefunny.atelier.server.UpdateProbe;

/** Dispatches one scenario at a time, with server work bound to the integrated server that started it. */
final class WorkflowProbe {
    enum Scenario {
        SCOPE("scope"),
        CONNECT("connect"),
        INTRO("intro"),
        CONVERSATIONS("conversations"),
        LAYERS("layers"),
        GRID("grid"),
        VISIT("visit"),
        SELECTION("selection"),
        SELECTION_READ("selectionRead"),
        SELECTION_DENY("selectionDeny"),
        REACH("reach"),
        REVIEW_RECEIPT("reviewreceipt"),
        OWNER_PANEL("ownerpanel"),
        SAVE_ORDER("saveorder"),
        ADJUSTMENT("adjustment"),
        UPDATE("update"),
        INHERITANCE("inheritance"),
        REWIND("rewind"),
        LINKED("linked"),
        LINKED_OUTCOME("linkedoutcome"),
        REPAIR_PAGE("repairpage"),
        APPROVAL("approval"),
        NBT_LOAD("nbtLoad"),
        NBT_REVIEW("nbtReview"),
        CONTAINER("container"),
        SOURCE("source"),
        FOOTPRINT("footprint"),
        PERSIST("persist");

        final String label;

        Scenario(String label) {
            this.label = label;
        }

        private static Scenario named(String name) {
            for (var scenario : values()) {
                if (scenario.label.equalsIgnoreCase(name)) {
                    return scenario;
                }
            }
            throw new IllegalArgumentException("Unknown workflow: '" + name + "'");
        }

        boolean sharesWorldWith(Scenario next) {
            return switch (this) {
                // These leave approved blocks, a working selection, or a changed player/UI context behind.
                case REVIEW_RECEIPT, ADJUSTMENT, SCOPE, VISIT -> false;
                default -> canUseSharedWorld() && next.canUseSharedWorld();
            };
        }

        private boolean canUseSharedWorld() {
            return switch (this) {
                case SCOPE, CONNECT, LAYERS, VISIT, SELECTION, REACH, REVIEW_RECEIPT, ADJUSTMENT, UPDATE,
                        LINKED_OUTCOME, REPAIR_PAGE, APPROVAL ->
                    true;
                default -> false;
            };
        }
    }

    private volatile ServerTask active;

    static List<Scenario> parse(String names) {
        var entries = names.split(",", -1);
        var scenarios = new ArrayList<Scenario>(entries.length);
        var seen = EnumSet.noneOf(Scenario.class);
        for (var entry : entries) {
            var scenario = Scenario.named(entry.strip());
            if (!seen.add(scenario)) {
                throw new IllegalArgumentException("Duplicate workflow: " + scenario.label);
            }
            scenarios.add(scenario);
        }
        if (scenarios.size() > 1 && seen.contains(Scenario.PERSIST)) {
            throw new IllegalArgumentException("The persist workflow must run on its own");
        }
        return List.copyOf(scenarios);
    }

    WorkflowProbe() {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var task = active;
            if (task != null && task.server() == server) {
                task.tick();
            }
        });
    }

    Predicate<Minecraft> start(Scenario scenario, Consumer<String> capture) {
        return switch (scenario) {
            case SCOPE -> new ScopeProbe(capture)::tick;
            case CONNECT -> new ConnectProbe(capture)::tick;
            case INTRO -> new IntroProbe(capture);
            case CONVERSATIONS -> {
                var chat = new ConversationProbe();
                yield client -> chat.tick(client, capture);
            }
            case LAYERS -> FeedbackWindows.visual(capture);
            case GRID -> {
                var grid = new GridProbe();
                yield client -> grid.tick(client, capture);
            }
            case VISIT -> {
                var probe = SimulationProbe.visit(capture);
                yield client -> probe.tick();
            }
            case SELECTION -> new SelectionProbe()::tick;
            case SELECTION_READ -> new SelectionStopChecks(Anchors.Permission.READ)::tick;
            case SELECTION_DENY -> new SelectionStopChecks(Anchors.Permission.DENY)::tick;
            case REACH -> new ReachProbe()::tick;
            case REVIEW_RECEIPT -> new ReviewReceiptProbe()::tick;
            case OWNER_PANEL -> new OwnerPanelProbe(capture)::tick;
            case SAVE_ORDER -> new SaveOrderProbe(capture)::tick;
            case ADJUSTMENT -> new AdjustmentProbe(capture)::tick;
            case UPDATE -> onServer(new UpdateProbe()::step);
            case INHERITANCE -> new InheritanceProbe()::tick;
            case REWIND -> onServer(new RewindProbe()::step);
            case LINKED -> onServer(new LinkProbe()::step);
            case LINKED_OUTCOME -> onServer(new LinkedOutcomeProbe()::step);
            case REPAIR_PAGE -> onServer(new RepairPageProbe()::step);
            case APPROVAL -> onServer(new CheckProbe()::step);
            case NBT_LOAD -> onServer(new NbtLoadProbe()::step);
            case NBT_REVIEW -> onServer(new NbtReviewProbe()::step);
            case CONTAINER -> {
                var containers = onServer(new ContainerProbe()::step);
                var files = new StructureProbe();
                yield client -> containers.test(client) && files.tick(client);
            }
            case SOURCE -> onServer(new SourceProbe()::step);
            case FOOTPRINT -> onServer(new FootprintProbe()::step);
            case PERSIST -> {
                var probe = new PersistProbe();
                yield new ServerWorkflow(probe::step, probe)::tick;
            }
        };
    }

    private Predicate<Minecraft> onServer(BiPredicate<ServerLevel, ServerPlayer> step) {
        return new ServerWorkflow(step, null)::tick;
    }

    private record ServerTask(MinecraftServer server, BiPredicate<ServerLevel, ServerPlayer> step,
            PersistProbe persist, CompletableFuture<Boolean> result) {
        void tick() {
            if (result.isDone()) {
                return;
            }
            try {
                if (step.test(server.overworld(), server.getPlayerList().getPlayers().getFirst())) {
                    result.complete(true);
                } else if (persist != null && persist.restart()) {
                    result.complete(false);
                }
            } catch (RuntimeException | AssertionError failure) {
                result.completeExceptionally(failure);
            }
        }
    }

    private final class ServerWorkflow {
        private final BiPredicate<ServerLevel, ServerPlayer> step;
        private final PersistProbe persist;
        private CompletableFuture<Integer> saving;
        private int previousSave;
        private boolean complete;

        ServerWorkflow(BiPredicate<ServerLevel, ServerPlayer> step, PersistProbe persist) {
            this.step = step;
            this.persist = persist;
        }

        boolean tick(Minecraft client) {
            if (complete) {
                return true;
            }
            var task = active;
            if (task != null) {
                if (!task.result().isDone()) {
                    return false;
                }
                active = null;
                if (task.result().join()) {
                    complete = true;
                    return true;
                }
                saving = SelectionSaveChecks.save(Integer.MAX_VALUE);
            }

            if (previousSave > 0) {
                if (saving == null) {
                    saving = SelectionSaveChecks.save(previousSave);
                }
                if (!saving.isDone()) {
                    return false;
                }
                saving.join();
                saving = null;
                previousSave = 0;
            } else if (saving != null) {
                if (!saving.isDone()) {
                    return false;
                }
                previousSave = saving.join();
                saving = null;
                String save = client.getSingleplayerServer().getWorldData().getLevelName();
                client.disconnectWithSavingScreen();
                client.createWorldOpenFlows().openWorld(save, () -> {
                    throw new AssertionError("Could not reopen " + save);
                });
                return false;
            }

            active = new ServerTask(client.getSingleplayerServer(), step, persist, new CompletableFuture<>());
            return false;
        }
    }
}
