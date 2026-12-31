package me.bluefunny.atelier.client;

import static me.bluefunny.atelier.port.CinemaSite.at;
import static me.bluefunny.atelier.port.CinemaSite.reached;
import static me.bluefunny.atelier.port.CinemaSite.signal;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.protocol.Values;

/** Exercises the builder's live consent queue and model receipts before the block survey. */
final class CinemaEntityPlayer {
    private static final Vec3 A = Vec3.atBottomCenterOf(at(22, 4, 20));
    private static final Vec3 B = A.add(4, 0, 0);
    private static final Vec3 C = B.add(0, 0, 3);
    private static final Vec3 D = Vec3.atBottomCenterOf(at(24, 8, 22));
    private static final String ORIGINAL_TEXT = "Cinema 01";
    private static final String EDITED_TEXT = "Screen 01";
    private static final Step[] STEPS = Step.values();
    private static final long STEP_TIMEOUT_NANOS = 60_000_000_000L;

    private final AtelierSession session;
    private final EnumMap<Step, UUID> actions = new EnumMap<>(Step.class);
    private Stage stage = Stage.REQUEST;
    private int index;
    private long started;
    private CompletableFuture<JsonObject> pending;
    private Team.Question question;
    private UUID questionId;
    private UUID copyId;
    private UUID displayId;

    private enum Stage {
        REQUEST,
        QUESTION,
        ANSWER,
        RECEIPT,
        VERIFY
    }

    // Source and destination below are the expected model receipt positions, not the request's selection box.
    private enum Step {
        DENY("copy", null, B, null),
        COPY("copy", null, B, null),
        MOVE("move", B, C, null),
        CREATE("create", null, D, ORIGINAL_TEXT),
        EDIT("edit", D, D, EDITED_TEXT),
        UNEDIT("undo", D, D, ORIGINAL_TEXT),
        UNCREATE("undo", D, null, ORIGINAL_TEXT),
        UNMOVE("undo", C, B, null),
        UNCOPY("undo", B, null, null);

        final String operation;
        final Vec3 from;
        final Vec3 to;
        final String text;
        final String pendingMarker;
        final String answerMarker;
        final String doneMarker;
        final String verifiedMarker;

        Step(String operation, Vec3 from, Vec3 to, String text) {
            this.operation = operation;
            this.from = from;
            this.to = to;
            this.text = text;
            String prefix = "entity-" + name().toLowerCase(Locale.ROOT) + "-";
            pendingMarker = prefix + "pending";
            answerMarker = prefix + "answer";
            doneMarker = prefix + "done";
            verifiedMarker = prefix + "verified";
        }

        String type() {
            return text == null ? "minecraft:armor_stand" : "minecraft:text_display";
        }
    }

    CinemaEntityPlayer(AtelierSession session) {
        this.session = session;
    }

    boolean tick() {
        var step = STEPS[index];
        if (stage != Stage.REQUEST && System.nanoTime() - started >= STEP_TIMEOUT_NANOS) {
            throw failure("Timed out waiting for " + stage);
        }
        switch (stage) {
            case REQUEST -> {
                require(session.team().question() == null, "Another question is already queued");
                started = System.nanoTime();
                pending = session.invoke("atelier_entity", request(step));
                stage = Stage.QUESTION;
            }
            case QUESTION -> {
                checkUnanswered();
                var head = session.team().question();
                if (head != null) {
                    questionId = checkQuestion(step, head);
                    question = head;
                    signal(step.pendingMarker);
                    stage = Stage.ANSWER;
                }
            }
            case ANSWER -> {
                checkUnanswered();
                require(session.team().question() == question, "Entity approval did not stay at the queue head");
                if (reached(step.answerMarker)) {
                    question.answer(step == Step.DENY ? 1 : 0);
                    question = null;
                    stage = Stage.RECEIPT;
                }
            }
            case RECEIPT -> {
                if (pending.isDone()) {
                    checkReceipt(step, reply());
                    pending = null;
                    signal(step.doneMarker);
                    stage = Stage.VERIFY;
                }
            }
            case VERIFY -> {
                if (reached(step.verifiedMarker)) {
                    stage = Stage.REQUEST;
                    return ++index == STEPS.length;
                }
            }
        }
        return false;
    }

    private JsonObject request(Step step) {
        var args = switch (step) {
            case DENY, COPY -> destination(selection(step.type(), A, null), B);
            case MOVE -> destination(selection(step.type(), B, copyId), C);
            case CREATE -> {
                var create = new JsonObject();
                create.add("at", point(D));
                var config = new JsonObject();
                config.addProperty("kind", "text");
                config.addProperty("text", ORIGINAL_TEXT);
                create.add("config", config);
                yield create;
            }
            case EDIT -> {
                var edit = selection(step.type(), D, displayId);
                var config = new JsonObject();
                config.addProperty("text", EDITED_TEXT);
                config.addProperty("shadow", true);
                edit.add("config", config);
                yield edit;
            }
            case UNEDIT, UNCREATE, UNMOVE, UNCOPY -> {
                var undo = new JsonObject();
                undo.addProperty("action", actions.get(original(step)).toString());
                yield undo;
            }
        };
        args.addProperty("op", step.operation);
        return args;
    }

    private static JsonObject selection(String type, Vec3 position, UUID id) {
        var cell = BlockPos.containing(position);
        var args = Values.box(BlockBox.of(cell, cell));
        args.addProperty("type", type);
        if (id != null) {
            var ids = new JsonArray();
            ids.add(id.toString());
            args.add("ids", ids);
        }
        return args;
    }

    private static JsonObject destination(JsonObject args, Vec3 position) {
        args.add("destination", point(position));
        return args;
    }

    private UUID checkQuestion(Step step, Team.Question head) {
        require(head.actionApproval() && head.originalBounds() != null && head.approval() && !head.free()
                && !head.skippable()
                && head.choices().equals(List.of(I18n.get("atelier.prompt.accept"), I18n.get("atelier.prompt.deny"))),
                "Expected a live, approval-only entity question: " + head.text());
        String details = head.text();
        String title = I18n.get("atelier.entity.confirm", I18n.get("atelier.entity.op." + step.operation));
        String counts = I18n.get("atelier.entity.counts", 1, created(step), removed(step), changed(step));
        require(details.startsWith(title + "\n" + counts + "\n"), "Wrong question operation or counts: " + details);
        String samplePrefix = "\n" + I18n.get("atelier.entity.sample") + "\n" + step.type() + " ";
        int sample = details.indexOf(samplePrefix);
        require(sample >= 0, "Question did not identify the affected entity: " + details);
        int idStart = sample + samplePrefix.length();
        int idEnd = details.indexOf('\n', idStart);
        require(idEnd > idStart, "Question did not show the affected entity UUID: " + details);
        var id = UUID.fromString(details.substring(idStart, idEnd));
        boolean expectedId = switch (step) {
            case DENY, COPY -> true;
            case CREATE -> !id.equals(copyId);
            case MOVE, UNMOVE, UNCOPY -> id.equals(copyId);
            case EDIT, UNEDIT, UNCREATE -> id.equals(displayId);
        };
        require(expectedId, "Question listed the wrong entity ID: " + details);
        String position = step.from == null
                ? I18n.get("atelier.entity.to", coordinates(step.to))
                : step.to == null
                        ? I18n.get("atelier.entity.from", coordinates(step.from))
                        : coordinates(step.from) + " → " + coordinates(step.to);
        require(details.contains("\n" + position + "\n"), "Question listed the wrong position: " + details);
        if (step.text != null) {
            String shownText = I18n.get("atelier.entity.text", "\"" + step.text + "\"");
            require(details.lines().filter(shownText::equals).count() == 1,
                    "Question listed the wrong display text: " + details);
            if (step == Step.EDIT) {
                String shadow = I18n.get("atelier.entity.display.shadow", "true");
                require(details.lines().anyMatch(shadow::equals), "Question omitted the shadow change: " + details);
            }
        }
        return id;
    }

    private void checkReceipt(Step step, JsonObject receipt) {
        if (step == Step.DENY) {
            require(!Values.flag(receipt, "allowed", true) && !receipt.has("applied") && !receipt.has("action")
                    && I18n.get("atelier.prompt.deny").equals(Values.text(receipt, "answer", "")),
                    "Expected a player denial receipt: " + receipt);
            return;
        }

        var ids = receipt.getAsJsonArray("ids");
        var sample = receipt.getAsJsonArray("sample");
        var kinds = receipt.getAsJsonObject("kinds");
        require(Values.flag(receipt, "applied", false) && step.operation.equals(Values.text(receipt, "op", ""))
                && count(receipt, "affected") == 1 && count(receipt, "created") == created(step)
                && count(receipt, "removed") == removed(step) && count(receipt, "changed") == changed(step)
                && ids != null && ids.size() == 1 && questionId.toString().equals(ids.get(0).getAsString())
                && sample != null && sample.size() == 1 && kinds != null && kinds.size() == 1
                && count(kinds, step.type()) == 1, "Unexpected entity tool receipt: " + receipt);
        var row = sample.get(0).getAsJsonObject();
        require(questionId.equals(Values.id(row, "id")) && step.type().equals(Values.text(row, "type", ""))
                && positionEquals(row, "from", step.from) && positionEquals(row, "to", step.to)
                && (step.text == null ? !row.has("text") : step.text.equals(Values.text(row, "text", ""))),
                "Unexpected entity receipt sample: " + row);

        var original = original(step);
        if (original == null) {
            var action = Values.id(receipt, "action");
            require(!receipt.has("undone") && !actions.containsValue(action), "Unexpected action ID: " + receipt);
            actions.put(step, action);
        } else {
            require(!receipt.has("action") && actions.get(original).equals(Values.id(receipt, "undone")),
                    "Undo did not confirm the original action: " + receipt);
        }
        if (step == Step.COPY) {
            copyId = questionId;
        } else if (step == Step.CREATE) {
            displayId = questionId;
        }
    }

    private void checkUnanswered() {
        if (pending.isDone()) {
            throw failure("Tool completed before the player answered: " + reply());
        }
    }

    private JsonObject reply() {
        JsonObject envelope;
        try {
            envelope = pending.join();
        } catch (CompletionException failed) {
            throw new AssertionError("Atelier cinema entity " + STEPS[index] + " tool failed in " + stage, failed);
        }
        var data = JsonParser.parseString(envelope.getAsJsonArray("content").get(0).getAsJsonObject()
                .get("text").getAsString()).getAsJsonObject();
        require(!envelope.has("isError") && !data.has("error"), "Entity tool failed: " + data);
        return data;
    }

    private static Step original(Step step) {
        return switch (step) {
            case UNEDIT -> Step.EDIT;
            case UNCREATE -> Step.CREATE;
            case UNMOVE -> Step.MOVE;
            case UNCOPY -> Step.COPY;
            default -> null;
        };
    }

    private static int created(Step step) {
        return step.from == null ? 1 : 0;
    }

    private static int removed(Step step) {
        return step.to == null ? 1 : 0;
    }

    private static int changed(Step step) {
        return step.from != null && step.to != null ? 1 : 0;
    }

    private static int count(JsonObject object, String key) {
        return Values.integer(object, key, -1, -1, Integer.MAX_VALUE);
    }

    private static JsonArray point(Vec3 pos) {
        var point = new JsonArray();
        point.add(pos.x);
        point.add(pos.y);
        point.add(pos.z);
        return point;
    }

    private static String coordinates(Vec3 pos) {
        return "[" + pos.x + ", " + pos.y + ", " + pos.z + "]";
    }

    private static boolean positionEquals(JsonObject row, String key, Vec3 pos) {
        if (pos == null) {
            return !row.has(key);
        }
        return row.get(key) instanceof JsonArray coordinates && coordinates.size() == 3
                && coordinateEquals(coordinates.get(0), pos.x) && coordinateEquals(coordinates.get(1), pos.y)
                && coordinateEquals(coordinates.get(2), pos.z);
    }

    private static boolean coordinateEquals(JsonElement value, double expected) {
        return value instanceof JsonPrimitive coordinate && coordinate.isNumber()
                && coordinate.getAsDouble() == expected;
    }

    private void require(boolean condition, String message) {
        if (!condition) {
            throw failure(message);
        }
    }

    private AssertionError failure(String message) {
        return new AssertionError("Atelier cinema entity " + STEPS[index] + " / " + stage + ": " + message);
    }
}
