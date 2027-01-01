package me.bluefunny.atelier.client;

import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.Anchors.Anchor;
import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.ui.AtelierScreen.Line;
import me.bluefunny.atelier.protocol.ConversationStore.Chat;
import me.bluefunny.atelier.protocol.Values;

public final class PersistentNameChecks {
    private static final String LOCAL = "minecraft:overworld";
    private static final String REMOTE = "minecraft:the_nether";
    private static final String COURTYARD = "Courtyard";
    private static final String PASSAGE = "Passage";
    private static final String LOOKOUT = "Lookout";

    private PersistentNameChecks() {
    }

    public static void run(ClientLevel level) {
        var source = inDimension(LOCAL);
        add(source, 0, COURTYARD, true);
        add(source, 1, PASSAGE, true);
        require(add(source, 2, "", true).number() == 1 && add(source, 3, "", true).number() == 2,
                "Original numbered fixtures must use 1 and 2");
        var original = saved(source, LOCAL);
        String courtyard = key(original, 0);
        String numbered = key(original, 2);

        var live = inDimension(REMOTE);
        add(live, 0, COURTYARD, true);
        add(live, 1, PASSAGE, false);
        require(add(live, 2, "", false).number() == 1 && add(live, 3, "", true).number() == 2,
                "Remote temporary and saved numbers must collide with the original numbers");
        add(live, 4, "Service", true);
        add(live, 5, "Beacon", true);
        var remote = saved(live, REMOTE);
        String service = key(remote, 4);
        String beacon = key(remote, 5);

        live.enter(LOCAL, () -> {
        });
        live.restorePersistent(onWire(original), level);
        require(saved(live, LOCAL).equals(original), "Remote conflicts changed persisted identities on restore");
        require(at(live, LOCAL, 0).title().equals(COURTYARD) && at(live, LOCAL, 1).title().equals(PASSAGE)
                && at(live, LOCAL, 2).number() == 1 && at(live, LOCAL, 3).number() == 2,
                "Remote conflicts changed the labels shown in the current dimension");
        var matches = SelectionPanelData.groups(live, COURTYARD);
        require(matches.size() == 2 && matches.stream().map(group -> group.root().dimension()).distinct().count() == 2,
                "Management lost one of the same-named regions");
        require(!live.rename(at(live, LOCAL, 0), "pASSAGE"), "Same-dimension rename accepted a duplicate");

        var changed = original.deepCopy();
        for (var selection : live.entries()) {
            live.permission(selection, Permission.READ);
        }
        for (var entry : changed.entrySet()) {
            entry.getValue().getAsJsonObject().addProperty("permission", "READ");
        }
        require(saved(live, LOCAL).equals(changed) && saved(live, REMOTE).equals(remote),
                "Permission update changed a label, key, creation order or different dimension");

        int numberedId = at(live, LOCAL, 2).id();
        var refreshed = changed.deepCopy();
        refreshed.getAsJsonObject(courtyard).addProperty("permission", "DENY");
        refreshed.getAsJsonObject(numbered).addProperty("permission", "WRITE");
        live.reconcilePersistent(onWire(changed), onWire(refreshed), level);
        require(live.permission(at(live, LOCAL, 0)) == Permission.DENY
                && live.permission(at(live, LOCAL, 2)) == Permission.WRITE
                && at(live, LOCAL, 2).id() == numberedId && saved(live, LOCAL).equals(refreshed),
                "Refreshing permissions changed a name, number or selection identity");

        require(live.availableName("Service") && !live.availableName(COURTYARD),
                "Name availability must distinguish a remote-only label from a local label");
        var mark = Values.box(BlockBox.of(point(7)));
        mark.addProperty("name", "Service");
        int markId = live.mark(mark).get("id").getAsInt();
        require(live.entries().stream().anyMatch(a -> a.id() == markId && a.ai() && a.name().equals("Service")),
                "Mark did not create a local selection when its name existed in the other dimension");
        require(live.rename(live.managed().indexOf(at(live, LOCAL, 0)), LOOKOUT), "Local rename failed");
        refreshed.getAsJsonObject(courtyard).addProperty("name", LOOKOUT);
        require(!live.rename(live.managed().indexOf(at(live, REMOTE, 4)), "cOURTYARD"),
                "Remote rename checked the current dimension instead of its own");
        require(live.rename(live.managed().indexOf(at(live, REMOTE, 4)), LOOKOUT),
                "Remote rename incorrectly used a local reservation");
        remote.getAsJsonObject(service).addProperty("name", LOOKOUT);
        require(add(live, 6, "", false).number() == 3, "Local numbering did not choose the first free number");
        require(live.rename(live.managed().indexOf(at(live, REMOTE, 5)), ""), "Could not clear the remote name");
        remote.getAsJsonObject(beacon).addProperty("name", "");
        remote.getAsJsonObject(beacon).addProperty("number", 3);
        var localWire = onWire(saved(live, LOCAL));
        var remoteWire = onWire(saved(live, REMOTE));
        require(localWire.equals(refreshed) && remoteWire.equals(remote),
                "Explicit rename changed another selection, original key or creation order");

        var reconnected = inDimension(LOCAL);
        reconnected.restorePersistent(localWire, level);
        reconnected.restorePersistent(remoteWire, REMOTE,
                point -> point.getY() >= 0 && point.getY() < 256 && level.isInWorldBounds(point));
        require(saved(reconnected, LOCAL).equals(refreshed) && saved(reconnected, REMOTE).equals(remote)
                && at(reconnected, REMOTE, 5).number() == 3 && at(reconnected, LOCAL, 0).name().equals(LOOKOUT),
                "Reading saved regions again failed to retain both dimensions' names and numbers");
        var deleted = refreshed.deepCopy();
        deleted.remove(numbered);
        reconnected.reconcilePersistent(localWire, deleted, level);
        require(reconnected.entries().stream().noneMatch(a -> a.from().equals(point(2)))
                && saved(reconnected, LOCAL).equals(deleted) && saved(reconnected, REMOTE).equals(remote),
                "Refreshing a deletion changed the other dimension");

        var sameDimension = inDimension(LOCAL);
        add(sameDimension, 4, "cOURTYARD", false);
        add(sameDimension, 5, "", false);
        sameDimension.restorePersistent(onWire(original), level);
        var fallback = at(sameDimension, LOCAL, 0);
        require(fallback.name().isEmpty() && fallback.number() == 2 && at(sameDimension, LOCAL, 2).number() == 3,
                "Same-dimension restore must still resolve a name and number collision");
    }

    static CompletableFuture<Void> verifyDecisionCards(AtelierSession session, BlockPos point) {
        var anchors = session.anchors();
        String name = "Receipt landmark";
        require(anchors.add(point), "Could not add persistence decision fixture");
        int id = anchors.lastId();
        require(anchors.rename(anchors.find(id), "Original receipt landmark"), "Could not name the original fixture");
        anchors.permission(anchors.find(id), Permission.READ);

        return session.accessReady().thenCompose(ignored -> {
            var response = requestPersistence(session, id);
            var request = session.lines().getLast();
            require(request.persistence() != null, "Missing identity for a live persistence request");
            session.questionLine(null, request.completed(""));
            var question = session.team().question();
            require(anchors.rename(anchors.find(id), name), "Could not invalidate the original request");
            question.answer(0);
            require(response.isDone() && response.join().has("error"), "An outdated request was approved");
            var expired = copies(session, request).toList();
            require(expired.size() == 2 && expired.stream().allMatch(line -> line.status().equals("expired")),
                    "Two copies of the same outdated request must both expire");
            return session.accessReady().thenApply(ready -> expired.getFirst());
        }).thenCompose(expired -> {
            var refusal = requestPersistence(session, id);
            var refusalCard = session.lines().getLast();
            session.team().question().answer(1);
            require(!Values.flag(refusal.join(), "persistent", true)
                    && !anchors.persistent(anchors.find(id)), "A refusal kept the selection");
            var denied = copies(session, refusalCard).findFirst().orElseThrow();
            require(denied.status().equals("denied"), "The refused card looked like an approval");

            var answer = requestPersistence(session, id);
            var fresh = session.lines().getLast();
            var choice = session.team().question().choices().getFirst();
            require(choice.equals(I18n.get("atelier.team.persist.accept"))
                    && !choice.equals(I18n.get("atelier.team.deny")), "Persistence looked like refusing write access");
            session.questionLine(null, fresh.completed(""));
            session.team().question().answer(0);
            require(!answer.isDone()
                    && copies(session, fresh).allMatch(line -> line.status().equals("question"))
                    && !keptReadOnly(session, expired), "The cards claimed success before server acknowledgement");

            return answer.thenCompose(result -> {
                require(Values.flag(result, "persistent", false), result.toString());
                var approved = copies(session, fresh).toList();
                String receipt = I18n.get("atelier.team.persist.confirmed");
                require(anchors.readOnly(anchors.find(id)) && anchors.persistent(anchors.find(id))
                        && !receipt.equals(choice) && approved.size() == 2 && approved.stream().allMatch(
                                line -> line.status().equals("decision") && line.author().equals(receipt))
                        && copies(session, expired).allMatch(line -> line.status().equals("expired"))
                        && keptReadOnly(session, expired) && !keptReadOnly(session, denied),
                        "Later confirmed persistence must annotate, not approve, the earlier expired receipt");
                var gson = new Gson();
                var archive = gson.fromJson(gson.toJson(session.snapshot()), Chat.class);
                require(archive.messages().stream()
                        .anyMatch(message -> expired.persistence().equals(message.persistence())
                                && message.card().equals("expired"))
                        && archive.messages().stream()
                                .anyMatch(message -> fresh.persistence().equals(message.persistence())
                                        && message.card().equals("decision") && message.author().equals(receipt))
                        && !keptReadOnly(session,
                                new Line(expired.author(), expired.text(), "expired", false, 0, 0, true)),
                        "The archive lost a stable receipt or linked a legacy card without identity");

                var displayed = session.persistenceStatus();
                require(anchors.setPersistent(anchors.find(id), false), "Could not stop keeping the selection");
                require(!keptReadOnly(session, expired), "Unmarking left a current read-only badge");
                return session.accessReady().thenCompose(done -> {
                    require(!keptReadOnly(session, expired) && !displayed.keptReadOnly(expired),
                            "Unmarked selection still looked kept after acknowledgement");
                    require(anchors.setPersistent(anchors.find(id), true), "Could not keep the selection again");
                    return session.accessReady();
                }).thenCompose(done -> {
                    require(keptReadOnly(session, expired) && anchors.extend(point.east()),
                            "Could not move the confirmed kept selection to a new footprint");
                    return session.accessReady();
                }).thenCompose(done -> {
                    require(!keptReadOnly(session, expired), "Moved selection still matched the old footprint");
                    anchors.removeAnchor(anchors.find(id));
                    require(anchors.add(point), "Could not recreate the selection at its original position");
                    int replacement = anchors.lastId();
                    require(anchors.rename(anchors.find(replacement), name),
                            "Could not reuse the deleted selection name");
                    var anchor = anchors.find(replacement);
                    anchors.permission(anchor, Permission.READ);
                    require(anchors.setPersistent(anchor, true), "Could not keep the replacement selection");
                    return session.accessReady().thenAccept(saved -> require(!keptReadOnly(session, expired),
                            "A different kept selection with the same name and bounds matched the old receipt"))
                            .whenComplete((saved, failure) -> anchors.removeAnchor(anchors.find(replacement)));
                });
            });
        }).whenComplete((done, failure) -> {
            var original = anchors.find(id);
            if (original != null) {
                anchors.removeAnchor(original);
            }
        }).thenCompose(done -> session.accessReady());
    }

    private static CompletableFuture<JsonObject> requestPersistence(AtelierSession session, int region) {
        var request = new JsonObject();
        request.addProperty("op", "persist");
        request.addProperty("region", region);
        return session.team().call(null, request);
    }

    private static Stream<Line> copies(AtelierSession session, Line request) {
        return session.lines().stream().filter(line -> request.persistence().equals(line.persistence()));
    }

    private static boolean keptReadOnly(AtelierSession session, Line line) {
        var state = session.persistenceStatus();
        return state != null && state.keptReadOnly(line);
    }

    private static Anchors inDimension(String dimension) {
        var anchors = new Anchors();
        anchors.enter(dimension, () -> {
        });
        return anchors;
    }

    private static Anchor add(Anchors anchors, int offset, String name, boolean persistent) {
        require(anchors.add(point(offset)), "Could not create selection fixture at " + offset);
        int id = anchors.lastId();
        require(name.isEmpty() || anchors.rename(anchors.find(id), name), "Could not name fixture " + name);
        var anchor = anchors.find(id);
        anchors.permission(anchor, Permission.WRITE);
        require(!persistent || anchors.setPersistent(anchor, true), "Could not persist fixture " + offset);
        return anchor;
    }

    private static Anchor at(Anchors anchors, String dimension, int offset) {
        return anchors.managed().stream().filter(a -> a.dimension().equals(dimension) && a.from().equals(point(offset)))
                .findFirst().orElseThrow(() -> new AssertionError("Missing fixture " + dimension + ": " + offset));
    }

    private static BlockPos point(int offset) {
        return new BlockPos(96 + offset, 94, 96);
    }

    private static JsonObject saved(Anchors anchors, String dimension) {
        return anchors.restrictions(dimension).getAsJsonObject("persistent");
    }

    private static String key(JsonObject rows, int offset) {
        for (var entry : rows.entrySet()) {
            if (Values.point(entry.getValue().getAsJsonObject(), "from").equals(point(offset))) {
                return entry.getKey();
            }
        }
        throw new AssertionError("Missing persisted fixture " + offset);
    }

    private static JsonObject onWire(JsonObject entries) {
        return JsonParser.parseString(entries.toString()).getAsJsonObject();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
