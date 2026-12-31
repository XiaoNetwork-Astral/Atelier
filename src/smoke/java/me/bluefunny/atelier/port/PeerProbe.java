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
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.annotations.data.AnnotationData;
import com.moulberry.axiom.annotations.data.TextAnnotationData;
import com.moulberry.axiom.render.annotations.Annotations;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.CinemaBuilder;
import me.bluefunny.atelier.client.PeerOutlineActions;
import me.bluefunny.atelier.client.PeerOutlines.Outline;
import me.bluefunny.atelier.client.SelectionSyncChecks;
import me.bluefunny.atelier.client.ui.GuideScreen;
import me.bluefunny.atelier.client.ui.SaveOrderProbe;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionRestrictionChecks;

/** The marker files only synchronize the tests. Observe edits through each client's actual level. */
final class PeerProbe {
    private static final BlockPos OFFLINE_POINT = SelectionRestrictionChecks.POINT.east(3);
    private final boolean cinema = Boolean.getBoolean("atelier.cinema");
    private final long deadline = System.nanoTime() + (cinema ? 480_000_000_000L : 180_000_000_000L);
    private final String role = System.getProperty("atelier.peer");
    private final ScratchProbe scratch = new ScratchProbe();
    private final PeerOutlineProbe outlines = new PeerOutlineProbe(BUILDER.equals(role));
    private final CinemaBuilder cinemaBuilder = cinema && BUILDER.equals(role) ? new CinemaBuilder() : null;
    private final BlueprintProbe.Observer blueprints = cinema && OBSERVER.equals(role)
            ? new BlueprintProbe.Observer()
            : null;
    private boolean scratchComplete;
    private boolean cinemaObserved;
    private int notePhase;
    private AnnotationData lastNote;
    private Runnable restoreNoteDisplay;
    private JsonObject wireNote;
    private JsonObject movedNote;
    private JsonObject replayedNote;
    private boolean notePulseSent;
    private CompletableFuture<Void> noteReadOnly;
    private boolean noteReadLost;
    private boolean noteReadRestored;
    private int stage;
    private int ticks;
    private int intervention;
    private int syncStep;
    private int waitingForOutlines;
    private CompletableFuture<Void> selection;
    private Outline offlineSaved;
    private SaveOrderProbe.ScratchPopupPeer popup;

    void tick(Minecraft client) {
        require(System.nanoTime() < deadline, "Timed out waiting for peer at stage " + stage + "/" + syncStep);
        if (!TestWorld.ready(client)) {
            return;
        }
        if (stage == 0 && TestWorld.screen(client) instanceof TitleScreen title) {
            require((BUILDER.equals(role) || OBSERVER.equals(role)) && role.equals(client.getUser().getName()),
                    "Unexpected test player");
            if (syncStep == 2 && !CinemaSite.reached("return")) {
                return;
            }
            String address = "127.0.0.1:" + Integer.getInteger("atelier.serverPort");
            var data = new ServerData("Atelier test", address, ServerData.Type.OTHER);
            ConnectScreen.startConnecting(title, client, ServerAddress.parseString(address), data, false, null);
            stage = 1;
            return;
        }

        var world = client.level;
        if (world == null || client.player == null) {
            return;
        }
        if (TestWorld.screen(client) instanceof GuideScreen guide) {
            guide.onClose();
            return;
        }
        if (cinema && stage == 6) {
            TestWorld.resume(client);
            if (!cinemaObserved && (cinemaBuilder != null ? cinemaBuilder.tick(client) : interfere(client))) {
                CinemaSite.signal("cleanup-observed");
                cinemaObserved = true;
            }
            if (cinemaObserved && Files.isRegularFile(Path.of("verified"))) {
                finish(client);
            }
            return;
        }
        if (stage == 1 && !outlines.tick(client)) {
            return;
        }
        boolean testAreaLoaded = world.hasChunkAt(WEST) && world.hasChunkAt(WEST.east());
        if (stage == 1 && cinema && (!testAreaLoaded || !syncChecks(client))) {
            return;
        }
        if (stage == 1 && BUILDER.equals(role) && !scratchComplete) {
            var peer = client.player.connection.getPlayerInfo(OBSERVER);
            if (ticks == 0) {
                if (!testAreaLoaded || peer == null) {
                    return;
                }
                TestWorld.resume(client);
            }
            require(peer != null, "Observer disconnected during the picker check");
            if (++ticks < 24 || !scratch.tick(ticks, client, peer.getProfile().getName())) {
                return;
            }
            scratchComplete = true;
            LoggerFactory.getLogger("AtelierPeer").info("Atelier picker targets verified with online peer");
        }

        if (!testAreaLoaded) {
            return;
        }
        TestWorld.resume(client);
        switch (stage) {
            case 1 -> {
                if (!BUILDER.equals(role) && ++ticks < 24) {
                    return;
                }

                require(world.isEmptyBlock(WEST) && world.isEmptyBlock(WEST.east()), "Expected empty test area");
                PortSmoke.checkCamera(client, client.player.blockPosition());
                signal("ready");
            }
            case 2, 4 -> {
                if (world.getBlockState(WEST).is(Blocks.GOLD_BLOCK)
                        && world.getBlockState(WEST.east()).is(Blocks.GOLD_BLOCK)) {
                    if (stage == 4 && cinema && OBSERVER.equals(role)) {
                        restoreNoteDisplay = watchNoteDisplay();
                    }
                    signal(stage == 2 ? "placed" : "redone");
                }
            }
            case 3 -> {
                if (world.isEmptyBlock(WEST) && world.isEmptyBlock(WEST.east())) {
                    signal("reverted");
                }
            }
            case 5 -> {
                if (cinema && OBSERVER.equals(role)) {
                    observeNote();
                }
                if (world.isEmptyBlock(WEST) && world.isEmptyBlock(WEST.east())) {
                    if (cinema && CinemaSite.reached("round-trip")) {
                        signal("cinema-round-trip-observed");
                    } else if (!cinema && Files.isRegularFile(Path.of("verified"))) {
                        finish(client);
                    }
                }
            }
        }
    }

    private boolean syncChecks(Minecraft client) {
        boolean editor = BUILDER.equals(role);
        if (syncStep == 0) {
            if (client.player.connection.getPlayerInfo(editor ? OBSERVER : BUILDER) == null) {
                return false;
            }
            TestWorld.resume(client);
            if (!editor) {
                selection = SelectionSyncChecks.prepare();
            }
            syncStep++;
        }
        if (syncStep == 1) {
            if (!editor) {
                if (selection == null) {
                    if (CinemaSite.reached("leave")) {
                        PeerOutlineActions.requireLostReceipt();
                        client.level.disconnect();
                        client.disconnect();
                        TestWorld.show(client, new TitleScreen());
                        stage = 0;
                        syncStep++;
                    }
                } else if (selection.isDone()) {
                    selection.join();
                    selection = null;
                    PeerOutlineActions.requireLostReceipt();
                    require(AtelierClient.session().anchors().add(OFFLINE_POINT),
                            "Could not add temporary offline probe");
                    CinemaSite.signal("restricted");
                }
                return false;
            }
            if (!CinemaSite.reached("listed")) {
                if (!CinemaSite.reached(Path.of("..", OBSERVER).toString(), "restricted")) {
                    return false;
                }
                if (selection == null) {
                    var owner = client.player.connection.getPlayerInfo(OBSERVER);
                    require(owner != null, "Owner left before the first administrator query");
                    var temporary = syncOutline(OFFLINE_POINT);
                    offlineSaved = syncOutline(SelectionRestrictionChecks.POINT);
                    if (temporary == null || offlineSaved == null) {
                        if (++waitingForOutlines > 400) {
                            throw new AssertionError("Missing outlines after lost save: temporary=" + temporary
                                    + ", persistent=" + offlineSaved + ", " + PeerOutlineActions.status());
                        }
                        return false;
                    }
                    require(owner.getProfile().getId().equals(temporary.owner())
                            && temporary.owner().equals(offlineSaved.owner())
                            && !temporary.key().equals(offlineSaved.key()), "Wrong online outline owners or keys");
                    selection = SelectionSyncChecks.queryUnconfirmed(owner.getProfile().getId());
                }
                if (selection.isDone()) {
                    selection.join();
                    CinemaSite.signal("listed");
                }
                return false;
            }
            if (CinemaSite.reached("outline-offline-check") && !CinemaSite.reached("outline-offline-observed")) {
                if (syncOutline(OFFLINE_POINT) == null) {
                    require(offlineSaved.equals(syncOutline(SelectionRestrictionChecks.POINT)),
                            "A persistent outline disappeared or changed after creator logout");
                    CinemaSite.signal("outline-offline-observed");
                }
                return false;
            }
            if (!CinemaSite.reached("manage")) {
                return false;
            }
            var owner = client.player.connection.getPlayerInfo(OBSERVER);
            if (owner == null) {
                return false;
            }
            require(offlineSaved.equals(syncOutline(SelectionRestrictionChecks.POINT)),
                    "Persistent outline changed after creator reconnect");
            selection = SelectionSyncChecks.manage(owner.getProfile().getId());
            syncStep++;
        }
        if (syncStep == 2) {
            if (selection == null) {
                TestWorld.resume(client);
                selection = SelectionSyncChecks.rejoined().thenRun(() -> {
                    var anchors = AtelierClient.session().anchors();
                    var rows = anchors.managed();
                    for (int i = 0; i < rows.size(); i++) {
                        if (rows.get(i).bounds().equals(BlockBox.of(OFFLINE_POINT))) {
                            anchors.remove(i);
                            break;
                        }
                    }
                });
            }
            if (!selection.isDone()) {
                return false;
            }
            selection.join();
            selection = null;
            CinemaSite.signal(editor ? "managed" : "rejoined");
            syncStep++;
        }
        if (syncStep == 3) {
            if (!CinemaSite.reached("settings") || editor && syncOutline(SelectionRestrictionChecks.POINT) != null) {
                return false;
            }
            TestWorld.resume(client);
            popup = new SaveOrderProbe.ScratchPopupPeer(editor, CinemaSite::signal,
                    name -> CinemaSite.reached(Path.of("..", editor ? OBSERVER : BUILDER).toString(), name));
            if (!editor) {
                selection = SelectionSyncChecks.removed();
            }
            syncStep++;
        }
        if (syncStep == 4) {
            if (selection != null) {
                if (!selection.isDone()) {
                    return false;
                }
                selection.join();
                selection = null;
            }
            if (!popup.tick(client)) {
                return false;
            }
            CinemaSite.signal("settings-done");
            popup = null;
            syncStep++;
        }
        if (syncStep == 5 && blueprints != null) {
            blueprints.tick();
        }
        return CinemaSite.reached("guest-restored");
    }

    private static Outline syncOutline(BlockPos pos) {
        var bounds = BlockBox.of(pos);
        return AtelierClient.outlines().entries().stream()
                .filter(outline -> OBSERVER.equals(outline.creator()) && bounds.equals(outline.bounds()))
                .findFirst().orElse(null);
    }

    private void observeNote() {
        if (notePhase > 3 || !CinemaSite.reached("note-" + notePhase)) {
            return;
        }
        var displayed = Annotations.getData(CinemaSite.NOTE);
        switch (notePhase) {
            case 0, 1 -> {
                if (!(displayed instanceof TextAnnotationData) || displayed == lastNote) {
                    return;
                }
                require(wireNote != null && Values.whole(wireNote, "revision", 0) > 0,
                        "Missing the shared annotation's observed revision");
                if (notePhase == 1) {
                    if (noteReadOnly == null) {
                        var config = wireNote.getAsJsonObject("config");
                        require(config.getAsJsonArray("points").get(0).equals(Values.point(WEST.east())),
                                "The observer did not receive the moved annotation");
                        movedNote = wireNote;
                        noteReadOnly = checkReadOnly(Values.whole(movedNote, "revision", 0), config);
                    }
                    if (!noteReadOnly.isDone()) {
                        return;
                    }
                    noteReadOnly.join();
                }
            }
            case 2 -> {
                if (!notePulseSent) {
                    require(displayed == lastNote && displayed instanceof TextAnnotationData
                            && movedNote.equals(wireNote),
                            "The observer lost the unchanged annotation before the read pulse");
                    notePulseSent = true;
                    var link = AtelierClient.session().link();
                    // Both queries are real requests; their replies may be invalidated by the access transition.
                    link.call("annotation_shared", noteCommand("get", CinemaSite.NOTE));
                    link.call("annotation_shared", noteCommand("get", CinemaSite.NOTE));
                    return;
                }
                if (!noteReadLost || !noteReadRestored || replayedNote == null
                        || !(displayed instanceof TextAnnotationData) || displayed == lastNote) {
                    return;
                }
                require(movedNote.equals(replayedNote),
                        "Read recovery replayed a different annotation revision or shape");
            }
            case 3 -> {
                if (displayed != null) {
                    return;
                }
                restoreNoteDisplay.run();
                restoreNoteDisplay = null;
            }
        }
        lastNote = displayed;
        CinemaSite.signal("note-seen-" + notePhase++);
    }

    private static CompletableFuture<Void> checkReadOnly(long revision, JsonObject expected) {
        var link = AtelierClient.session().link();
        var scope = UUID.randomUUID();
        return link.call("annotation_shared", noteCommand("list", scope)).thenCompose(listing -> {
            var entries = listing.getAsJsonArray("entries");
            require(!listing.has("error") && entries != null && entries.asList().stream()
                    .map(entry -> entry.getAsJsonObject()).anyMatch(entry -> matchesNote(entry, revision)),
                    "Read-only observer could not list the moved annotation: " + listing);
            return link.call("annotation_shared", noteCommand("get", scope));
        }).thenCompose(detail -> {
            var config = detail.getAsJsonObject("config");
            require(!detail.has("error") && matchesNote(detail, revision) && config != null
                    && config.equals(expected),
                    "Read-only observer could not get the moved annotation: " + detail);
            var write = noteCommand("text", scope);
            var shape = write.getAsJsonObject("config");
            shape.addProperty("text", "Read-only observer must not create a note");
            var points = new JsonArray();
            points.add(Values.point(WEST.east(2)));
            shape.add("points", points);
            return link.call("annotation_shared", write);
        }).thenAccept(rejected -> require("access_revoked".equals(Values.text(rejected, "code", ""))
                && "rejected".equals(Values.text(rejected, "submission", ""))
                && rejected.has("error")
                && !rejected.has("annotationTicket"), "Read-only observer submitted an annotation: " + rejected));
    }

    private static boolean matchesNote(JsonObject entry, long revision) {
        return CinemaSite.NOTE.toString().equals(Values.text(entry, "id", ""))
                && revision == Values.whole(entry, "revision", 0)
                && entry.has("mine") && !entry.get("mine").getAsBoolean();
    }

    private static JsonObject noteCommand(String mode, UUID scope) {
        var args = new JsonObject();
        args.addProperty("op", "annotation");
        args.addProperty("conversation", scope.toString());
        var config = new JsonObject();
        config.addProperty("scope", "shared");
        config.addProperty("mode", mode);
        if (mode.equals("get")) {
            config.addProperty("id", CinemaSite.NOTE.toString());
        }
        args.add("config", config);
        return args;
    }

    @SuppressWarnings("unchecked")
    private Runnable watchNoteDisplay() {
        var type = AtelierPackets.DISPLAY_TYPE;
        var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Display>) ClientPlayNetworking
                .unregisterReceiver(type.id());
        require(original != null, "Missing Atelier display receiver");
        ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
            original.receive(packet, handler);
            var event = JsonParser.parseString(packet.json()).getAsJsonObject();
            if (event.has("annotationSync")) {
                for (var item : event.getAsJsonArray("entries")) {
                    var entry = item.getAsJsonObject();
                    if (CinemaSite.NOTE.toString().equals(Values.text(entry, "id", ""))) {
                        wireNote = entry;
                        if (noteReadLost) {
                            replayedNote = entry;
                        }
                    }
                }
            } else if (notePhase == 2 && notePulseSent && event.has("usageAllowed")) {
                boolean allowed = Values.flag(event.getAsJsonObject("capabilities").getAsJsonObject("readWorld"),
                        "allowed", false);
                if (!allowed) {
                    require(!noteReadLost && Annotations.getData(CinemaSite.NOTE) == null,
                            "Publishing read loss did not clear the observer's annotation");
                    noteReadLost = true;
                } else if (noteReadLost) {
                    noteReadRestored = true;
                }
            }
        });
        return () -> {
            ClientPlayNetworking.unregisterReceiver(type.id());
            ClientPlayNetworking.registerReceiver(type, original);
        };
    }

    private boolean interfere(Minecraft client) {
        var target = CinemaSite.ALTERED;
        var support = target.below();
        var world = client.level;
        var player = client.player;
        if (!world.hasChunkAt(target) || client.gameMode == null) {
            return false;
        }
        switch (intervention) {
            case 0 -> {
                if (!CinemaSite.reached("intervene") || !player.blockPosition().equals(CinemaSite.INTERVENTION_STATION)
                        || !player.getMainHandItem().is(Items.EMERALD_BLOCK)) {
                    return false;
                }
                require(player.isCreative() && !world.isEmptyBlock(target), "Atelier cinema intervention unavailable");
                require(client.gameMode.startDestroyBlock(target, Direction.NORTH), "Cinema observer could not break");
                intervention++;
            }
            case 1 -> {
                if (world.isEmptyBlock(target)) {
                    var hit = new BlockHitResult(Vec3.atCenterOf(support).add(0, .5, 0), Direction.UP, support, false);
                    client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
                    intervention++;
                }
            }
            case 2 -> {
                if (world.getBlockState(target).is(Blocks.EMERALD_BLOCK)) {
                    CinemaSite.signal("intervened");
                    intervention++;
                }
            }
            case 3 -> {
                return CinemaSite.reached("restored") && world.isEmptyBlock(support)
                        && world.getBlockState(target).is(Blocks.EMERALD_BLOCK);
            }
        }
        return false;
    }

    private void finish(Minecraft client) {
        signal("undone");
        LoggerFactory.getLogger("AtelierPeer").info("{} observed placement and undo, redo, cleanup", role);
        client.stop();
    }

    private void signal(String state) {
        try {
            Files.createFile(Path.of(state));
            stage++;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
