package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.moulberry.axiom.Axiom;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.StreamProbe;
import me.bluefunny.atelier.server.WorkOrigin;

/** Exercise real blueprint, projection, permission, trial and history paths together. */
public final class InheritanceProbe {
    private static final String NAME = "Inheritance Cargo";
    private static final String NAME_PATCH = """
            {"set":[{"path":["CustomName"],"value":"'\\\"Inheritance Cargo\\\"'"}]}
            """;
    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private Minecraft client;
    private AtelierSession session;
    private UUID player;
    private String previousScope;
    private boolean previousAutomatic;
    private boolean connected;
    private String stage = "startup";
    private int elapsed;
    private BooleanSupplier ready;
    private Runnable receive;
    private AssertionError failure;
    private boolean cleaning;
    private String blueprint;
    private Path file;
    private BlockPos source;
    private BlockPos rich;
    private BlockPos plain;
    private BlockPos projected;
    private BlockPos missing;
    private BlockPos paced;
    private GameType initialMode;
    private List<BlockPos> cells;
    private boolean fixture;
    private PermissionPolicy permissions;
    private JsonObject settings;
    private JsonArray projects;
    private boolean restoreNbt;
    private int restoreCapacity = -1;
    private String lease;
    private String action;
    private CompoundTag defaultBarrel;
    private CompoundTag editedBarrel;
    private CompletableFuture<JsonObject> liveTrial;
    private CompletableFuture<JsonObject> validationList;
    private String validationId;
    private CompletableFuture<JsonObject> actionPoll;

    public boolean tick(Minecraft client) {
        try {
            if (this.client == null) {
                if (client.player == null || client.level == null || client.getSingleplayerServer() == null
                        || !AtelierClient.session().accessReady().isDone()) {
                    return false;
                }
                start(client);
            }
            if (ready != null) {
                require(++elapsed <= 600, "timed out");
                if (!ready.getAsBoolean()) {
                    return false;
                }
                ready = null;
                var completed = receive;
                receive = null;
                if (completed != null) {
                    completed.run();
                    if (ready != null) {
                        return false;
                    }
                }
            }
            if (steps.isEmpty()) {
                if (failure != null) {
                    throw failure;
                }
                return true;
            }
            var next = steps.removeFirst();
            stage = next.label();
            elapsed = 0;
            next.run().run();
            return false;
        } catch (RuntimeException | AssertionError | LinkageError error) {
            if (cleaning) {
                if (error == failure) {
                    throw failure;
                }
                var cleanupFailure = new AssertionError("Inheritance probe cleanup: " + stage, error);
                if (failure == null) {
                    failure = cleanupFailure;
                } else {
                    failure.addSuppressed(cleanupFailure);
                }
                ready = null;
                receive = null;
                return false;
            }
            failure = new AssertionError("Inheritance probe: " + stage, error);
            steps.clear();
            ready = null;
            receive = null;
            cleanup();
            return false;
        }
    }

    private void start(Minecraft client) {
        this.client = client;
        session = AtelierClient.session();
        require(!session.connected() && !session.connecting() && session.conversations().all().isEmpty()
                && !session.design().hasDraft() && !session.anchors().hasSelection() && session.lines().isEmpty(),
                "expected an idle, isolated client session");
        session.accessReady().join();
        previousScope = session.scope;
        previousAutomatic = session.design().automatic();
        player = client.player.getUUID();
        var playerPos = client.player.blockPosition();
        source = new BlockPos(playerPos.getX() + 5, 170, playerPos.getZ() + 5);
        rich = source.south(3);
        plain = source.south(6);
        projected = source.south(9);
        missing = projected.east();
        paced = projected.south().west(3);
        var touched = new ArrayList<>(List.of(source, source.east(), rich, rich.east(), plain, plain.east(),
                projected, projected.west(), missing));
        for (int i = 0; i < 5; i++) {
            touched.add(paced.east(i));
        }
        cells = List.copyOf(touched);
        blueprint = "atelier-inheritance-" + UUID.randomUUID();
        var archive = Axiom.getInstance().getBlueprintDirectory().resolve(blueprint + ".bp");
        require(Files.notExists(archive), archive);
        file = archive;

        server("seed barrel fixtures and check baseline permissions", level -> {
            var owner = owner(level);
            require(owner.isCreative()
                    && level.getServer().isSingleplayerOwner(owner.getGameProfile()),
                    "expected the integrated creative owner");
            initialMode = owner.gameMode.getGameModeForPlayer();
            assertPermissions(owner, null);
            // This workflow loads the optional permission event provider; the baseline round trip does not.
            StreamProbe.verifyRecovery(owner);
            for (var pos : cells) {
                assertAir(level, pos);
            }
            fixture = true;
            place(level, source, Direction.NORTH, Items.DIAMOND, 4);
            place(level, source.east(), Direction.NORTH, null, 0);
            place(level, rich.east(), Direction.NORTH, Items.APPLE, 5);
            place(level, plain.east(), Direction.WEST, Items.APPLE, 7);
        });
        add("open isolated client session", () -> {
            permissions = new PermissionPolicy();
            PermissionCheckEvent.EVENT.register(permissions);
            session.connectApi(new FeedbackProbe());
            connected = true;
            session.design().automatic(false);
            var anchors = session.anchors();
            require(anchors.add(rich) && anchors.extend(missing), "could not select the destinations");
            session.conversations().syncInitial();
        });
        add("read the NBT setting", () -> settings(json("{\"op\":\"get\"}"), r -> {
            if (!flag(r.getAsJsonObject("limits"), "nbtEdit")) {
                restoreNbt = true;
                steps.addFirst(new Step("confirm and enable NBT editing", () -> updateNbt(true)));
            }
        }));
        tool("export real blueprint", "structure", """
                {"op":"export","name":"%s","from":%s,"to":%s,"options":{"contents":true}}
                """.formatted(blueprint, Values.point(source), Values.point(source.east())), r -> {
            ok(r);
            require(flag(r, "ready") && flag(r, "contents") && number(r, "blockEntities") == 2
                    && regularFile(file), r);
        });
        liveTrialOutage();
        mode(GameType.SURVIVAL);
        imported(true);
        mode(GameType.CREATIVE);
        imported(false);
        mode(GameType.SPECTATOR);
        projection();
        mode(GameType.CREATIVE);
        visitApproval();
        writeOutage();
        independentDraft();
        add("begin cleanup", this::cleanup);
    }

    private void mode(GameType mode) {
        server("switch the live owner to " + mode, level -> {
            var owner = owner(level);
            if (owner.gameMode.getGameModeForPlayer() != mode) {
                require(owner.setGameMode(mode), "could not enter " + mode);
            }
            assertPermissions(owner, null);
        });
    }

    private void liveTrialOutage() {
        mode(GameType.SURVIVAL);
        tool("read a real barrel in survival", "nbt", """
                {"op":"read","source":"world","at":%s}
                """.formatted(Values.point(source)), r -> inventory(data(r, "snbt"), Items.DIAMOND, 4));
        add("start live sourced simulation in survival", this::startLiveTrial);
        add("observe running trial before the mode transition", this::observeValidation);
        mode(GameType.SPECTATOR);
        server("make only content access unavailable",
                level -> permissions.unavailable(owner(level), "atelier.structure.contents"));
        add("leave the provider unavailable across validation frames", () -> ready = () -> elapsed >= 16);
        add("ensure the same live validation is retained", () -> {
            require(!liveTrial.isDone(), "live trial stopped on a temporary contents outage");
            String original = validationId;
            observeValidation();
            receive = () -> require(original.equals(validationId), "validation restarted during the outage");
        });
        server("restore content access in spectator mode", level -> permissions.restore());
        add("collect the same completed live trial", () -> track(liveTrial, result -> {
            var report = unwrap(result);
            require(flag(report, "accepted") && number(report, "reloadedAfterTicks") == 150, report);
            inventory(data(report, "reloaded"), Items.DIAMOND, 4);
        }));
        tool("read the unchanged live barrel in spectator mode", "nbt", """
                {"op":"read","source":"world","at":%s}
                """.formatted(Values.point(source)), r -> {
            var tag = data(r, "snbt");
            inventory(tag, Items.DIAMOND, 4);
            require(!tag.contains("CustomName"), r);
        });
        add("start a second live sourced simulation", this::startLiveTrial);
        add("observe second running trial", this::observeValidation);
        server("explicitly revoke live contents",
                level -> permissions.deny(owner(level), "atelier.structure.contents"));
        add("reject the second simulation without publishing data", () -> track(liveTrial, result -> {
            var report = unwrap(result);
            require(report.has("error") && !report.has("reloaded") && !report.has("accepted"), report);
        }));
        server("restore live contents", level -> permissions.restore());
    }

    private void startLiveTrial() {
        liveTrial = session.invoke("atelier_nbt", json("""
                {"op":"simulate","at":%s,"ticks":150,"nbt":%s}
                """.formatted(Values.point(source), NAME_PATCH)));
    }

    private void observeValidation() {
        ready = () -> {
            require(!liveTrial.isDone(), "expected a running live validation");
            if (validationList == null) {
                validationList = AtelierClient.scratch(json("{\"op\":\"list\"}"));
                return false;
            }
            if (!validationList.isDone()) {
                return false;
            }
            var report = validationList.join();
            validationList = null;
            var tasks = report.getAsJsonArray("validations");
            if (tasks != null && tasks.size() == 1) {
                var task = tasks.get(0).getAsJsonObject();
                if ("running".equals(Values.required(task, "state"))) {
                    validationId = Values.required(task, "id");
                    return true;
                }
            }
            return false;
        };
    }

    private void writeOutage() {
        var placed = new HashSet<BlockPos>();
        add("select the separate NBT construction row", () -> {
            session.anchors().clear();
            require(session.anchors().add(paced) && session.anchors().extend(paced.east(4)), "select paced row");
            claim();
        });
        tool("queue five paced NBT writes", "build", """
                {"options":{"pace":1,"interval":60},
                 "parts":[{"from":%s,"to":%s,"block":"barrel[facing=north]","nbt":%s}]}
                """.formatted(Values.point(paced), Values.point(paced.east(4)), NAME_PATCH), r -> {
            preview(r, 5);
            action = Values.required(r, "action");
        });
        present();
        approve();
        add("wait for the first confirmed batch", () -> observeWrite(1, "running"));
        server("fail only the NBT edit provider between batches",
                level -> permissions.unavailable(owner(level), "atelier.nbt.edit"));
        add("wait beyond the second batch's deadline", () -> ready = () -> elapsed >= 72);
        add("verify the same running action has not written again", () -> observeWrite(1, "running"));
        server("verify no mutation and restore NBT edits", level -> {
            checkPacedRow(level, placed, 1);
            permissions.restore();
        });
        add("wait for the original action's second batch", () -> observeWrite(2, "running"));
        server("explicitly revoke the NBT edit node", level -> permissions.deny(owner(level), "atelier.nbt.edit"));
        add("wait for terminal ACCESS without another batch", () -> observeWrite(2, "stopped"));
        server("restore provider after the action stops", level -> permissions.restore());
        add("wait long enough that stopped work would have restarted", () -> ready = () -> elapsed >= 72);
        add("verify the stopped receipt did not resume", () -> observeWrite(2, "stopped"));
        server("check exactly two NBT writes reached the world", level -> checkPacedRow(level, placed, 2));
        add("match the two confirmed positions to the stopped receipt", () -> {
            var args = json("{\"op\":\"details\"}");
            args.addProperty("action", action);
            call("action", args, r -> {
                ok(r);
                var changes = r.getAsJsonArray("changes");
                require(changes.size() == 2 && !r.has("nextOffset"), r);
                for (var change : changes) {
                    require(placed.remove(Values.point(change.getAsJsonObject(), "at")), r);
                }
            });
        });
        finish();
    }

    private void checkPacedRow(ServerLevel level, Set<BlockPos> placed, int expected) {
        for (int i = 0; i < 5; i++) {
            var pos = paced.east(i);
            if (level.getBlockState(pos).isAir()) {
                require(!placed.contains(pos), "A confirmed write disappeared at " + pos);
                assertAir(level, pos);
            } else {
                assertBarrel(level, pos, Direction.NORTH, null, 0, NAME);
                placed.add(pos);
            }
        }
        require(placed.size() == expected, "Unexpected NBT writes: " + placed);
    }

    private void observeWrite(int expected, String phase) {
        ready = () -> {
            if (actionPoll == null) {
                var args = json("{\"op\":\"status\"}");
                args.addProperty("action", action);
                args.addProperty("conversation", session.scope);
                actionPoll = session.link().call("atelier_action", args);
                return false;
            }
            if (!actionPoll.isDone()) {
                return false;
            }
            var status = actionPoll.join();
            actionPoll = null;
            ok(status);
            int changes = number(status, "changed");
            String actual = Values.required(status, "phase");
            require(changes <= expected && number(status, "skipped") == 0
                    && (phase.equals(actual) || !"stopped".equals(actual)), status);
            if ("stopped".equals(phase) && phase.equals(actual)) {
                require(changes == expected, status);
            }
            return changes == expected && phase.equals(actual) && number(status, "unconfirmed") == 0;
        };
    }

    private void imported(boolean contents) {
        var target = contents ? rich : plain;
        String kind = contents ? "with contents" : "without contents";
        Item first = contents ? Items.DIAMOND : null;
        int firstCount = contents ? 4 : 0;
        Item second = contents ? null : Items.APPLE;
        int secondCount = contents ? 0 : 7;
        int oldCount = contents ? 5 : 7;
        var oldFacing = contents ? Direction.NORTH : Direction.WEST;
        add("claim for import " + kind, this::claim);
        tool("import blueprint " + kind, "structure", """
                {"op":"import","name":"%s","at":%s,"options":{"contents":%s}}
                """.formatted(blueprint, Values.point(target), contents), r -> preview(r, 2));
        readBarrel(target, "north", first, firstCount, contents);
        readBarrel(target.east(), "north", second, secondCount, true);
        permission("deny NBT editing for rotation", AtelierPermission.NBT_EDIT, true);
        tool("rotate imported barrels " + kind, "build", """
                {"parts":[{"from":%s,"to":%s,"block":"barrel[facing=east]"}]}
                """.formatted(Values.point(target), Values.point(target.east())), r -> {
            preview(r, 2);
            require(!r.has("feedback") || !r.getAsJsonObject("feedback").has("nbtTrial"), r);
            action = Values.required(r, "action");
        });
        permission("restore NBT editing after rotation", AtelierPermission.NBT_EDIT, false);
        readBarrel(target, "east", first, firstCount, contents);
        readBarrel(target.east(), "east", second, secondCount, true);
        if (contents) {
            simulate(target, first, firstCount);
        } else {
            tool("distinguish a state-only barrel from its default template", "nbt", """
                    {"op":"simulate","at":%s,"nbt":%s}
                    """.formatted(Values.point(target), NAME_PATCH),
                    r -> rejected(r, "No saved block entity data here"));
            tool("simulate the explicit empty barrel template", "nbt", """
                    {"op":"simulate","block":"barrel[facing=east]","nbt":%s}
                    """.formatted(NAME_PATCH), r -> checkTrial(r, null, 0));
        }
        simulate(target.east(), second, secondCount);

        if (contents) {
            permission("revoke content transfer before presenting", AtelierPermission.STRUCTURE_CONTENTS, true);
            tool("reject the inherited contents at presentation", "action", "{\"op\":\"present\"}",
                    r -> {
                        rejected(r, "Importing block entity contents requires structure contents");
                        require("access_revoked".equals(Values.text(r, "code", "")), r);
                    });
            baseline(target, oldFacing, oldCount);
            permission("restore content transfer for presentation", AtelierPermission.STRUCTURE_CONTENTS, false);
            present();
            permission("revoke content transfer after presentation", AtelierPermission.STRUCTURE_CONTENTS, true);
            approve();
            add("wait for denied approval", () -> ready = () -> {
                require(session.design().hasDraft(), "revoked approval consumed the draft");
                return session.design().canApprove() && !session.results().building();
            });
            baseline(target, oldFacing, oldCount);
            permission("restore content transfer for retry", AtelierPermission.STRUCTURE_CONTENTS, false);
        } else {
            permission("revoke content transfer for state-only approval", AtelierPermission.STRUCTURE_CONTENTS, true);
            present();
        }
        approve();
        awaitDraftConsumed();
        add("check rotated import receipt " + kind, () -> waitForAction(action, 2));
        server("check exact applied barrels " + kind, level -> {
            assertBarrel(level, target, Direction.EAST, first, firstCount, null);
            assertBarrel(level, target.east(), Direction.EAST, second, secondCount, null);
        });
        if (!contents) {
            permission("restore content transfer after state-only approval", AtelierPermission.STRUCTURE_CONTENTS,
                    false);
        }
        awaitVerified();
        add("undo rotated import " + kind, () -> {
            var args = json("{\"op\":\"undo\"}");
            args.addProperty("conversation", session.scope);
            args.addProperty("agent", "Player@" + session.scope);
            args.addProperty("action", action);
            args.addProperty("request", UUID.randomUUID().toString());
            session.team().guard(null, args);
            track(session.link().call("atelier_action", args), r -> {
                ok(r);
                String inverse = Values.required(r, "action");
                require(!action.equals(inverse), r);
                waitForAction(inverse, 2);
            });
        });
        baseline(target, oldFacing, oldCount);
        finish();
    }

    private void projection() {
        add("claim projected barrel", this::claim);
        tool("inspect canonical default barrel", "nbt", "{\"op\":\"inspect\",\"block\":\"barrel\"}", r -> {
            ok(r);
            defaultBarrel = data(r, "snbt");
            inventory(defaultBarrel, null, 0);
            require(!defaultBarrel.contains("CustomName"), r);
        });
        tool("stage an unmaterialized barrel", "build", """
                {"parts":[{"from":%s,"block":"barrel[facing=north]"}]}
                """.formatted(Values.point(projected)), r -> preview(r, 1));
        tool("allocate a scratch cell", "scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}", r -> {
            ok(r);
            require("ready".equals(Values.required(r, "state")), r);
            lease = Values.required(r, "lease");
        });
        visitOutage();
        scratch("copy the projected default barrel", """
                {"op":"import","from":%s,"target":[0,0,0],"contents":true}
                """.formatted(Values.point(projected)), r -> {
            ok(r);
            require(!r.has("sourceBlocks"), r);
        });
        scratch("read the comparable default baseline", scratchRead(), this::assertProjectedDefault);
        server("place a genuine barrel", level -> place(level, missing, Direction.SOUTH, null, 0));
        // Let the normal block update reach the client before removing the server-side entity.
        add("wait for barrel placement", () -> ready = () -> client.level.getBlockState(missing).is(Blocks.BARREL));
        server("make a genuine barrel with missing data", level -> {
            level.removeBlockEntity(missing);
            assertMissing(level);
            assertAir(level, projected);
        });
        scratch("reject copying missing real data", """
                {"op":"import","source":"world","from":%s,"target":[0,0,0],"contents":true}
                """.formatted(Values.point(missing)),
                r -> rejected(r, "Missing block entity at " + missing.toShortString()));
        scratch("keep the projected default after failed import", scratchRead(), this::assertProjectedDefault);
        scratch("edit copied contents in place", """
                {"op":"write","parts":[{"from":[0,0,0],"block":"barrel[facing=north]","nbt":%s}]}
                """.formatted(NAME_PATCH), this::ok);
        scratch("read exact edited contents", scratchRead(), r -> {
            ok(r);
            editedBarrel = data(r, "snbt");
            inventory(editedBarrel, null, 0);
            require(editedBarrel.toString().contains(NAME), r);
        });
        scratch("export edited contents to the same projected coordinate", """
                {"op":"export","from":[0,0,0],"target":%s,"contents":true}
                """.formatted(Values.point(projected)), r -> {
            preview(r, 1);
            acceptedTrial(r.getAsJsonObject("feedback").getAsJsonObject("nbtTrial"));
            action = Values.required(r, "action");
        });
        tool("read exported contents in the review", "nbt", """
                {"op":"read","at":%s}
                """.formatted(Values.point(projected)), r -> {
            ok(r);
            require("design".equals(Values.required(r, "source")) && editedBarrel.equals(data(r, "snbt")), r);
        });
        server("prove preview did not write the world", level -> {
            assertAir(level, projected);
            assertMissing(level);
        });
        present();
        add("disable new trial admission after the export is validated", () -> {
            restoreCapacity = number(settings.getAsJsonObject("limits"), "perPlayer");
            require(restoreCapacity > 0, settings);
            changeCapacity(0);
        });
        tool("distinguish validated writes from disabled new validation", "scratch", "{\"op\":\"limits\"}", r -> {
            ok(r);
            var nbt = r.getAsJsonObject("nbt");
            require(flag(nbt.getAsJsonObject("writeAuthorization"), "allowed")
                    && flag(nbt.getAsJsonObject("writeWorld"), "allowed")
                    && !flag(nbt.getAsJsonObject("submitNbtWrite"), "allowed")
                    && !flag(nbt.getAsJsonObject("simulate"), "allowed")
                    && number(nbt.getAsJsonObject("validation"), "capacity") == 0, r);
        });
        approve();
        awaitDraftConsumed();
        add("check in-place export receipt", () -> waitForAction(action, 1));
        add("restore the original validation capacity", () -> changeCapacity(restoreCapacity));
        server("check loaded exported contents", level -> {
            assertBarrel(level, projected, Direction.NORTH, null, 0, NAME);
            assertMissing(level);
        });
        awaitVerified();
        finish();
    }

    private void independentDraft() {
        add("release the completed site-sourced draft", () -> sendDraft("{\"op\":\"release\"}", r -> {
            ok(r);
            lease = null;
        }));
        tool("read the active project identifiers", "project", "{\"op\":\"projects\"}", r -> {
            ok(r);
            projects = r.getAsJsonArray("projects");
            require(!projects.isEmpty(), r);
        });
        permission("deny world READ while keeping local scratch", AtelierPermission.READ, true);
        add("accept the world read change before submitting fresh independent work",
                () -> ready = () -> !session.siteReadable());
        tool("only project identifiers remain readable", "project", "{\"op\":\"projects\"}", r -> {
            ok(r);
            var visible = r.getAsJsonArray("projects");
            require(projects.equals(visible) && visible.asList().stream()
                    .allMatch(row -> row.getAsJsonObject().keySet().equals(Set.of("region", "members"))), r);
        });
        tool("deny project history without world READ", "project", "{\"op\":\"history\"}",
                r -> require(r.has("error") && !r.has("history"), r));
        add("allocate a fresh independent lease without world READ",
                () -> sendDraft("{\"op\":\"allocate\",\"chunks\":[1,1]}", r -> {
                    ok(r);
                    lease = Values.required(r, "lease");
                    require("ready".equals(Values.required(r, "state")), r);
                }));
        add("write a local independent draft", () -> sendDraft("""
                {"op":"write","parts":[{"from":[0,0,0],"block":"barrel"}]}
                """, this::ok));
        add("read independent scratch contents without world READ", () -> sendDraft(scratchRead(), r -> {
            ok(r);
            require("default".equals(Values.required(r, "contentsSource")), r);
            inventory(data(r, "snbt"), null, 0);
        }));
        add("reject real data with world READ revoked", () -> sendRaw("atelier_nbt", json("""
                {"op":"read","source":"world","at":%s}
                """.formatted(Values.point(source))), r -> require(r.has("error") && !r.has("snbt"), r)));
        add("simulate a template without world READ", () -> sendRaw("atelier_nbt", json("""
                {"op":"simulate","block":"barrel","nbt":%s}
                """.formatted(NAME_PATCH)), r -> checkTrial(r, null, 0)));
        add("release the independent lease before restoring world READ", () -> sendDraft("{\"op\":\"release\"}", r -> {
            ok(r);
            lease = null;
        }));
        permission("restore world READ after the independent operations", AtelierPermission.READ, false);
    }

    private void sendDraft(String request, Consumer<JsonObject> check) {
        var args = json(request);
        if (lease != null) {
            args.addProperty("lease", lease);
        }
        sendRaw("atelier_scratch", args, check);
    }

    private void sendRaw(String tool, JsonObject args, Consumer<JsonObject> check) {
        args.addProperty("conversation", session.scope);
        track(session.link().call(tool, args), check);
    }

    private void visitApproval() {
        var marker = projected.west();
        add("claim a separate original-world cell", () -> {
            session.anchors().clear();
            require(session.anchors().add(marker), "select the visit marker");
            claim();
        });
        visitDraft();
        tool("submit one home edit while visiting", "build", """
                {"parts":[{"from":%s,"block":"gold_block"}]}
                """.formatted(Values.point(marker)), r -> {
            preview(r, 1);
            action = Values.required(r, "action");
        });
        present();
        server("confirm the original cell is still empty before approval", level -> {
            visitor(level);
            assertAir(level, marker);
        });
        add("keep non-construction consent in the original world", () -> require(!session.consentReady(),
                "the draft camera allowed non-construction approvals"));
        approve();
        awaitDraftConsumed();
        add("check the visit approval receipt", () -> waitForAction(action, 1));
        server("check only the home world received the approved write", level -> {
            var camera = visitor(level).serverLevel().getChunkSource().getChunkNow(marker.getX() >> 4,
                    marker.getZ() >> 4);
            require(level.getBlockState(marker).is(Blocks.GOLD_BLOCK)
                    && (camera == null || camera.getBlockState(marker).isAir()), "misdirected visit edit");
        });
        add("return to the original world", () -> track(AtelierClient.scratch(json("{\"op\":\"back\"}")), this::ok));
        add("wait for the original creative world and its access rules",
                () -> ready = () -> client.player.isCreative() && homeReady());
        awaitVerified();
        finish();
    }

    private boolean homeReady() {
        return !ScratchSpace.isScratch(client.level.dimension()) && AtelierClient.workLevel() == client.level
                && session.reviewAccessible();
    }

    private void visitDraft() {
        add("visit the existing draft", () -> {
            var args = json("{\"op\":\"visitDraft\"}");
            args.addProperty("lease", lease);
            track(AtelierClient.scratch(args), this::ok);
        });
        add("wait for the server's draft camera", () -> ready = () -> ScratchSpace.isScratch(client.level.dimension())
                && AtelierClient.workLevel() != client.level && AtelierClient.visitOrigin() != null);
    }

    private void visitOutage() {
        visitDraft();
        server("make only the secondary visit node unavailable in the camera",
                level -> permissions.unavailable(visitor(level), "atelier.scratch.visit"));
        add("let the server poll unavailable visit access", () -> ready = () -> elapsed >= 16);
        server("verify the same camera and restore its visit node", level -> {
            visitor(level);
            permissions.restore();
        });
        add("let the original camera resume", () -> ready = () -> elapsed >= 8);
        server("revoke the visit node explicitly", level -> permissions.deny(visitor(level), "atelier.scratch.visit"));
        add("wait for return after explicit visit revocation",
                () -> ready = () -> client.player.isSpectator() && homeReady());
        server("keep the real spectator world's mode after returning", level -> {
            require(owner(level).isSpectator(), "the visit changed the player's original game mode");
            permissions.restore();
        });
    }

    private ServerPlayer visitor(ServerLevel level) {
        var visitor = level.getServer().getPlayerList().getPlayer(player);
        require(visitor != null && ScratchSpace.temporary(visitor.serverLevel()) && visitor.isSpectator()
                && WorkOrigin.level(visitor) == level, "the camera or original work bounds changed");
        return visitor;
    }

    private void claim() {
        call("action", json("{\"op\":\"claim\",\"regions\":[" + session.anchors().lastId() + "]}"), r -> {
            ok(r);
            require(r.getAsJsonArray("regions").size() == 1, r);
        });
    }

    private void present() {
        tool("present the complete draft", "action", "{\"op\":\"present\"}", r -> {
            ok(r);
            require(flag(r, "presented") && flag(r, "awaitingPlayer"), r);
        });
    }

    private void approve() {
        add("confirm the presented draft as the player", () -> {
            require(session.design().canApprove(), "draft is not awaiting player confirmation");
            session.design().approve();
        });
    }

    private void awaitDraftConsumed() {
        add("wait for authorized confirmation", () -> ready = () -> !session.design().hasDraft());
    }

    private void awaitVerified() {
        add("wait for world readback", () -> ready = () -> !session.results().building()
                && !session.results().verifying());
    }

    private void finish() {
        tool("release the completed selection claim", "action", "{\"op\":\"finish\"}", this::ok);
        add("wait for selection unlock", () -> ready = () -> !session.anchors().hasLocks());
    }

    private void waitForAction(String id, int changed) {
        track(session.link().waitForAction(id), r -> {
            ok(r);
            require(id.equals(Values.required(r, "action")) && "complete".equals(Values.required(r, "phase"))
                    && number(r, "changed") == changed && number(r, "skipped") == 0
                    && number(r, "unconfirmed") == 0, r);
        });
    }

    private void baseline(BlockPos target, Direction facing, int apples) {
        server("check original world and inventory baseline", level -> {
            assertAir(level, target);
            assertBarrel(level, target.east(), facing, Items.APPLE, apples, null);
            assertBarrel(level, source, Direction.NORTH, Items.DIAMOND, 4, null);
            assertBarrel(level, source.east(), Direction.NORTH, null, 0, null);
        });
    }

    private void readBarrel(BlockPos pos, String facing, Item item, int count, boolean materialized) {
        tool("read inherited contents at " + pos.toShortString(), "nbt", """
                {"op":"read","at":%s}
                """.formatted(Values.point(pos)), r -> {
            ok(r);
            require("design".equals(Values.required(r, "source"))
                    && Values.required(r, "block").contains("[facing=" + facing + ","), r);
            if (materialized) {
                inventory(data(r, "snbt"), item, count);
            } else {
                require("not_materialized".equals(Values.required(r, "contentsSource")) && flag(r, "partial")
                        && !r.has("snbt") && !r.has("hasBlockEntity") && r.getAsJsonArray("nbtFields").isEmpty(), r);
            }
        });
    }

    private void simulate(BlockPos pos, Item item, int count) {
        tool("trial inherited contents at " + pos.toShortString(), "nbt", """
                {"op":"simulate","at":%s,"nbt":%s}
                """.formatted(Values.point(pos), NAME_PATCH), r -> checkTrial(r, item, count));
    }

    private void checkTrial(JsonObject r, Item item, int count) {
        acceptedTrial(r);
        require(flag(r, "stable") && flag(r, "retained"), r);
        var reloaded = data(r, "reloaded");
        require(reloaded.toString().contains(NAME), r);
        inventory(reloaded, item, count);
    }

    private void assertProjectedDefault(JsonObject r) {
        ok(r);
        require(r.get("blocks").toString().contains("minecraft:barrel[facing=north")
                && defaultBarrel.equals(data(r, "snbt")), r);
    }

    private static String scratchRead() {
        return "{\"op\":\"read\",\"source\":\"design\",\"at\":[0,0,0]}";
    }

    private void scratch(String label, String request, Consumer<JsonObject> check) {
        add(label, () -> {
            var args = json(request);
            args.addProperty("lease", lease);
            call("scratch", args, check);
        });
    }

    private void tool(String label, String name, String request, Consumer<JsonObject> check) {
        add(label, () -> call(name, json(request), check));
    }

    private void call(String name, JsonObject request, Consumer<JsonObject> check) {
        track(session.invoke("atelier_" + name, request), wrapped -> check.accept(unwrap(wrapped)));
    }

    private static JsonObject unwrap(JsonObject wrapped) {
        var text = wrapped.getAsJsonArray("content").get(0).getAsJsonObject();
        return json(Values.required(text, "text"));
    }

    private void settings(JsonObject request, Consumer<JsonObject> check) {
        track(AtelierClient.scratch(request), r -> {
            ok(r);
            require(flag(r, "allowed") && r.has("limits") && r.has("revision"), r);
            settings = r;
            check.accept(r);
        });
    }

    private void updateNbt(boolean enabled) {
        var args = settings.getAsJsonObject("limits").deepCopy();
        args.addProperty("op", "save");
        args.add("revision", settings.get("revision"));
        args.addProperty("nbtEdit", enabled);
        if (enabled && !flag(settings, "nbtAcknowledged")) {
            args.addProperty("acceptNbtRisk", true);
        }
        settings(args, r -> require(flag(r.getAsJsonObject("limits"), "nbtEdit") == enabled, r));
    }

    private void changeCapacity(int capacity) {
        var args = settings.getAsJsonObject("limits").deepCopy();
        args.addProperty("op", "save");
        args.add("revision", settings.get("revision"));
        args.addProperty("perPlayer", capacity);
        settings(args, r -> {
            require(number(r.getAsJsonObject("limits"), "perPlayer") == capacity, r);
            if (capacity == restoreCapacity) {
                restoreCapacity = -1;
            }
        });
    }

    private void cleanup() {
        cleaning = true;
        if (permissions != null) {
            permissions.close();
            if (client.level != null && ScratchSpace.isScratch(client.level.dimension())) {
                add("return the visitor before cleanup",
                        () -> track(AtelierClient.scratch(json("{\"op\":\"back\"}")), this::ok));
                add("wait for the original world before cleanup",
                        () -> ready = () -> !ScratchSpace.isScratch(client.level.dimension()));
            }
            server("check restored Atelier permissions and mode", level -> {
                var owner = owner(level);
                if (initialMode != null && owner.gameMode.getGameModeForPlayer() != initialMode) {
                    require(owner.setGameMode(initialMode), "could not restore the original game mode");
                }
                assertPermissions(owner, null);
            });
        }
        if (lease != null && connected) {
            add("release scratch lease", () -> sendDraft("{\"op\":\"release\"}", this::ok));
        }
        if (restoreCapacity > 0) {
            add("refresh settings before restoring validation capacity", () -> settings(json("{\"op\":\"get\"}"),
                    r -> steps.addFirst(new Step("restore validation capacity in cleanup",
                            () -> changeCapacity(restoreCapacity)))));
        }
        if (restoreNbt) {
            add("refresh settings before restoring the NBT switch", () -> settings(json("{\"op\":\"get\"}"),
                    r -> {
                        if (flag(r.getAsJsonObject("limits"), "nbtEdit")) {
                            steps.addFirst(new Step("restore the original NBT switch", () -> updateNbt(false)));
                        }
                    }));
        }
        if (connected) {
            add("restore the clean client session", () -> {
                session.disconnect();
                session.clearConversation();
                session.scope = previousScope;
                session.design().automatic(previousAutomatic);
                session.anchors().clear();
                require(!session.anchors().hasSelection() && !session.anchors().hasLocks(), "selection remained held");
            });
        }
        if (cells != null) {
            server("clear only the probe's cells", level -> {
                if (fixture) {
                    for (var pos : cells) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                        assertAir(level, pos);
                    }
                }
            });
        }
        if (file != null) {
            add("delete the temporary blueprint", () -> {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException error) {
                    throw new AssertionError(file.toString(), error);
                }
            });
        }
    }

    private void permission(String label, AtelierPermission right, boolean denied) {
        server(label, level -> {
            var owner = owner(level);
            if (denied) {
                assertPermissions(owner, null);
                permissions.deny(owner, switch (right) {
                    case STRUCTURE_CONTENTS -> "atelier.structure.contents";
                    case NBT_EDIT -> "atelier.nbt.edit";
                    case READ -> "atelier.read";
                    default -> throw new AssertionError(right);
                });
            } else {
                permissions.restore();
            }
            assertPermissions(owner, denied ? right : null);
        });
    }

    private static void assertPermissions(ServerPlayer owner, AtelierPermission denied) {
        require(AtelierPermission.NBT_EDIT.allowed(owner) == (denied != AtelierPermission.NBT_EDIT),
                "unexpected effective NBT edit permission");
        require(AtelierPermission.STRUCTURE_CONTENTS.allowed(owner) == (denied != AtelierPermission.STRUCTURE_CONTENTS),
                "unexpected effective structure contents permission");
        require(AtelierPermission.BUILD.allowed(owner), "unexpected effective build permission");
        require(AtelierPermission.READ.allowed(owner) == (denied != AtelierPermission.READ),
                "unexpected effective world read permission");
    }

    private void server(String label, Consumer<ServerLevel> check) {
        add(label, () -> {
            var server = client.getSingleplayerServer();
            track(server.submit(() -> check.accept(server.overworld())), ignored -> {
            });
        });
    }

    private ServerPlayer owner(ServerLevel level) {
        var owner = level.getServer().getPlayerList().getPlayer(player);
        require(owner != null && owner.serverLevel() == level, "missing integrated overworld player");
        return owner;
    }

    private void add(String label, Runnable run) {
        steps.addLast(new Step(label, run));
    }

    private <T> void track(CompletableFuture<T> future, Consumer<T> check) {
        ready = future::isDone;
        receive = () -> check.accept(future.join());
    }

    private void assertMissing(ServerLevel level) {
        require(level.getBlockState(missing).is(Blocks.BARREL)
                && level.getChunkAt(missing).getBlockEntity(missing, LevelChunk.EntityCreationType.CHECK) == null,
                "the missing-data fixture was materialized or removed");
    }

    private void place(ServerLevel level, BlockPos pos, Direction direction, Item item, int count) {
        require(level.setBlock(pos, Blocks.BARREL.defaultBlockState().setValue(BarrelBlock.FACING, direction),
                Block.UPDATE_CLIENTS), "could not place fixture at " + pos);
        if (item != null) {
            barrel(level, pos).setItem(0, new ItemStack(item, count));
        }
    }

    private void assertAir(ServerLevel level, BlockPos pos) {
        require(level.getBlockState(pos).isAir()
                && level.getChunkAt(pos).getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) == null,
                "expected no block or entity at " + pos);
    }

    private BarrelBlockEntity barrel(ServerLevel level, BlockPos pos) {
        var entity = level.getChunkAt(pos).getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
        require(entity instanceof BarrelBlockEntity, "expected a real barrel entity at " + pos);
        return (BarrelBlockEntity) entity;
    }

    private void assertBarrel(ServerLevel level, BlockPos pos, Direction direction, Item item, int count, String name) {
        var state = level.getBlockState(pos);
        require(state.is(Blocks.BARREL) && state.getValue(BarrelBlock.FACING) == direction, "wrong state at " + pos);
        var barrel = barrel(level, pos);
        var stack = barrel.getItem(0);
        require(item == null ? stack.isEmpty() : stack.is(item) && stack.getCount() == count,
                "wrong inventory at " + pos + ": " + stack);
        for (int slot = 1; slot < barrel.getContainerSize(); slot++) {
            require(barrel.getItem(slot).isEmpty(), "unexpected item at " + pos + " slot " + slot);
        }
        var label = barrel.getCustomName();
        require(name == null ? label == null : label != null && name.equals(label.getString()), "wrong name at " + pos);
    }

    private void inventory(CompoundTag tag, Item item, int count) {
        var raw = tag.get("Items");
        if (item == null) {
            require(raw == null || raw instanceof ListTag items && items.isEmpty(), tag);
            return;
        }
        String id = BuiltInRegistries.ITEM.getKey(item).toString();
        require(raw instanceof ListTag items && items.size() == 1 && items.get(0) instanceof CompoundTag stack
                && stack.contains("Slot", Tag.TAG_ANY_NUMERIC) && stack.getInt("Slot") == 0
                && id.equals(stack.getString("id")) && stack.getInt("count") == count, tag);
    }

    private static CompoundTag data(JsonObject report, String key) {
        try {
            return TagParser.parseTag(Values.required(report, key));
        } catch (CommandSyntaxException error) {
            throw new AssertionError("invalid SNBT in " + key + ": " + report, error);
        }
    }

    private void acceptedTrial(JsonObject r) {
        ok(r);
        require(flag(r, "accepted") && number(r, "ticks") >= 100 && number(r, "samples") == 1, r);
    }

    private void preview(JsonObject r, int planned) {
        ok(r);
        require("preview".equals(Values.required(r, "phase")) && number(r, "planned") == planned, r);
    }

    private void rejected(JsonObject r, String reason) {
        require(!r.has("action") && Values.text(r, "error", "").contains(reason), r);
    }

    private void ok(JsonObject r) {
        require(!r.has("error") && !r.has("halted"), r);
    }

    private static boolean regularFile(Path path) {
        try {
            return Files.isRegularFile(path) && Files.size(path) > 0;
        } catch (IOException error) {
            throw new AssertionError(path.toString(), error);
        }
    }

    private static JsonObject json(String request) {
        return JsonParser.parseString(request).getAsJsonObject();
    }

    private static boolean flag(JsonObject result, String key) {
        return Values.flag(result, key, false);
    }

    private static int number(JsonObject result, String key) {
        return result.has(key) ? result.get(key).getAsInt() : -1;
    }

    private static void require(boolean success, Object details) {
        if (!success) {
            throw new AssertionError(details);
        }
    }

    private record Step(String label, Runnable run) {
    }

    private static final class PermissionPolicy implements PermissionCheckEvent {
        private volatile Denial denial;
        private boolean closed;

        @Override
        public TriState onPermissionCheck(SharedSuggestionProvider source, String permission) {
            var current = denial;
            if (current == null || !(source instanceof CommandSourceStack stack)
                    || stack.getEntity() != current.owner() || !current.node().equals(permission)) {
                return TriState.DEFAULT;
            }
            if (current.unavailable()) {
                throw new IllegalStateException("Secondary provider query unavailable");
            }
            return TriState.FALSE;
        }

        synchronized void deny(ServerPlayer owner, String node) {
            change(owner, node, false);
        }

        synchronized void unavailable(ServerPlayer owner, String node) {
            change(owner, node, true);
        }

        private void change(ServerPlayer owner, String node, boolean unavailable) {
            require(!closed && denial == null, "permission override already active or policy closed");
            denial = new Denial(owner, node, unavailable);
        }

        void restore() {
            denial = null;
        }

        // Fabric retains the listener; prevent a pending server step from reactivating it after cleanup.
        synchronized void close() {
            closed = true;
            restore();
        }

        private record Denial(ServerPlayer owner, String node, boolean unavailable) {
        }
    }
}
