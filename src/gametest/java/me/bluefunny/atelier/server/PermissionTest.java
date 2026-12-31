package me.bluefunny.atelier.server;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.BlueprintUploads;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Binding;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.AtelierPermission.ProviderState;
import me.bluefunny.atelier.survey.WorldSurvey;
import me.bluefunny.atelier.test.TestAccess;

public final class PermissionTest {
    private PermissionTest() {
    }

    public static void run(ServerPlayer player) {
        var missing = new AtomicReference<AtelierPermission>();
        var failing = new AtomicReference<AtelierPermission>();
        var grants = new AtomicReference<>(TriState.DEFAULT);
        var id = player.getUUID();
        PermissionCheckEvent.EVENT.register((source, node) -> {
            if (!(source instanceof CommandSourceStack stack) || !(stack.getEntity() instanceof ServerPlayer target)
                    || !id.equals(target.getUUID())) {
                return TriState.DEFAULT;
            }
            var unavailable = failing.get();
            if (unavailable != null && unavailable.node.equals(node)) {
                throw new IllegalStateException("Permission query failed");
            }
            var denied = missing.get();
            if (denied != null && denied.node.equals(node)) {
                return TriState.FALSE;
            }

            return node.startsWith("atelier.") ? grants.get() : TriState.DEFAULT;
        });
        try {
            verifyOwner(player);
            for (var right : AtelierPermission.values()) {
                missing.set(right);
                require(right.decision(player) == Decision.DENIED, "Explicit denial ignored " + right);
                missing.set(null);
                failing.set(right);
                require(right.decision(player) == Decision.UNAVAILABLE && !right.allowed(player),
                        "Query failure did not fail closed for " + right);
                failing.set(null);
                require(right.allowed(player), "Recovered provider still blocks " + right);
            }

            missing.set(AtelierPermission.USE);
            require(!Atelier.canUse(player) && !WorldSurvey.canRead(player) && !NativeBatch.canBuild(player)
                    && !ScratchSpace.canUse(player), "Use denial");
            missing.set(AtelierPermission.READ);
            require(Atelier.canUse(player) && !WorldSurvey.canRead(player) && !NativeBatch.canBuild(player)
                    && ScratchSpace.canUse(player), "Live READ denial changed independent scratch authorization");
            var denied = new Worksite(player);
            reject("read access", () -> denied.action(player, new JsonObject()));
            var stop = new JsonObject();
            stop.addProperty("op", "stop");
            denied.action(player, stop);
            var tool = new JsonObject();
            tool.addProperty("op", AxiomTool.SHAPE.id());
            failing.set(AtelierPermission.BUILD);
            var masked = AxiomTool.catalog(player, tool);
            require(!Values.flag(masked, "allowed", true) && !Values.flag(masked, "accessPending", true),
                    "Explicit READ denial must take precedence over an unavailable BUILD grant: " + masked);
            missing.set(null);
            var pending = AxiomTool.catalog(player, tool);
            require(!Values.flag(pending, "allowed", true) && Values.flag(pending, "accessPending", false),
                    "Tool discovery called an unavailable grant a denial: " + pending);
            failing.set(null);
            missing.set(AtelierPermission.BUILD);
            var unavailable = AxiomTool.catalog(player, tool);
            require(WorldSurvey.canRead(player) && !NativeBatch.canBuild(player) && ScratchSpace.canUse(player)
                    && !Values.flag(unavailable, "allowed", true) && !Values.flag(unavailable, "accessPending", true),
                    "Build denial");
            missing.set(AtelierPermission.SCRATCH_USE);
            require(NativeBatch.canBuild(player) && !ScratchSpace.canUse(player), "Scratch denial");
            missing.set(null);
            grants.set(TriState.TRUE);
            TestAccess.deny(player, AxiomPermission.BUILD_SECTION);
            require(!NativeBatch.canBuild(player) && ScratchSpace.canUse(player),
                    "Axiom build denial should block live writes, not scratch work");
            TestAccess.restore();
            verifyStructure(player, missing);
            System.out.println(
                    "Atelier permissions: native checks, node overrides, read, build, scratch and revoked import passed");
        } finally {
            TestAccess.restore();
            missing.set(null);
            failing.set(null);
            grants.set(TriState.DEFAULT);
        }
    }

    private static void verifyOwner(ServerPlayer player) {
        var server = player.level().getServer();
        var owner = player.getGameProfile();
        var guest = new GameProfile(UUID.randomUUID(), "AtelierGuest");
        require(server.isSingleplayerOwner(owner) && !server.isSingleplayerOwner(guest),
                "Expected the actual integrated server owner");
        var original = player.gameMode.getGameModeForPlayer();
        var noProvider = Binding.connect(false, false);
        try {
            for (var mode : new GameType[]{GameType.SURVIVAL, GameType.SPECTATOR}) {
                require(player.setGameMode(mode), "Could not enter " + mode);
                for (var right : AtelierPermission.values()) {
                    require(right.allowed(player), "Fabric DEFAULT removed " + right + " in " + mode);
                    require(right.decisionAt(player, null, noProvider) == Decision.ALLOWED,
                            "Absent API removed owner permission " + right);
                    require(right.resolve(ProviderState.UNDEFINED, server, owner) == Decision.DENIED,
                            "Managed unset node fell back to owner permission " + right);
                }
                require(Structures.canReadContents(player) && !WorkOrigin.canUseGameMasterBlocks(player),
                        "Atelier content reading and vanilla operator blocks incorrectly share a game-mode gate");
            }
            require(AtelierPermission.NBT_CONFIGURE.resolve(ProviderState.DEFAULT, server, guest) == Decision.DENIED,
                    "An integrated server guest inherited owner administration");
        } finally {
            player.setGameMode(original);
        }
    }

    private static void verifyStructure(ServerPlayer player, AtomicReference<AtelierPermission> missing) {
        var level = player.level();
        var src = new BlockPos(12, level.getMaxY() - 12, 4);
        var target = src.east();
        require(level.getBlockState(src).isAir() && level.getBlockState(target).isAir(), "Occupied test area");
        var site = new Worksite(player);
        var chat = UUID.randomUUID();

        try {
            level.setBlock(src, Blocks.STONE.defaultBlockState(), 2);
            var source = Values.box(BlockBox.of(src));
            missing.set(AtelierPermission.STRUCTURE_EXPORT);
            reject("structure export access", () -> Structures.export(player, source));
            missing.set(AtelierPermission.STRUCTURE_CONTENTS);
            source.addProperty("contents", true);
            reject("contents", () -> Structures.export(player, source));
            source.remove("contents");
            var image = Structures.export(player, source).join();
            var payload = new JsonObject();
            payload.add("at", Values.point(target));
            payload.add("data", image.get("data"));
            missing.set(AtelierPermission.STRUCTURE_IMPORT);
            reject("structure import access", () -> Structures.importPlan(player, payload));
            missing.set(null);

            verifySharing(player, missing, image);
            var plan = Structures.importPlan(player, payload);
            AccessTest.claim(site, player, chat, UUID.randomUUID(), target);
            var args = new JsonObject();
            var version = UUID.randomUUID().toString();
            args.addProperty("review", version);
            args.addProperty("conversation", chat.toString());
            args.addProperty("agent", "MCP@" + chat);
            var staged = AccessTest.await(site,
                    site.submit(player, args, () -> CompletableFuture.completedFuture(plan)));
            var review = new JsonObject();
            review.addProperty("version", version);
            review.addProperty("conversation", chat.toString());
            review.add("actions", AtelierPackets.designActions(Set.of(Values.required(staged, "action"))));
            require(AccessTest.await(site, site.prepareDesign(player, "design_present", review)).has("presented"),
                    "Draft not presented");
            missing.set(AtelierPermission.STRUCTURE_IMPORT);
            reject("structure import access",
                    () -> AccessTest.await(site, site.prepareDesign(player, "design_approve", review)));
            require(level.getBlockState(target).isAir(), "Revoked import committed");
            AccessTest.await(site, site.prepareDesign(player, "design_discard", review));
        } finally {
            site.stop("Test finished");
            level.setBlock(src, Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private static void verifySharing(ServerPlayer player, AtomicReference<AtelierPermission> missing,
            JsonObject image) {
        var pages = new BlueprintUploads();
        String path = "cinema/" + UUID.randomUUID();
        var query = new JsonObject();
        query.addProperty("op", "list");
        query.addProperty("directory", "cinema");
        var original = BlueprintRequests.read(player, query);
        var args = new JsonObject();
        String scope = UUID.randomUUID().toString();
        args.addProperty("conversation", scope);
        args.addProperty("shared", path);
        args.addProperty("contents", false);
        args.add("size", Values.point(new BlockPos(2, 1, 1)));
        args.add("data", image.get("data"));
        args.addProperty("request", UUID.randomUUID().toString());
        args.addProperty("lastPart", false);
        args.addProperty("partIndex", 0);
        args.add("partAt", Values.point(BlockPos.ZERO));
        var tail = args.deepCopy();
        tail.addProperty("lastPart", true);
        tail.addProperty("partIndex", 1);
        tail.add("partAt", Values.point(BlockPos.ZERO.east()));
        missing.set(AtelierPermission.STRUCTURE_SHARE);
        reject("sharing access", () -> pages.receive(player, args));
        missing.set(null);
        for (var interruption : new String[]{"stop", "revoked", "duplicate", "expiry"}) {
            String id = UUID.randomUUID().toString();
            args.addProperty("request", id);
            tail.addProperty("request", id);
            var pending = pages.receive(player, args);
            require(Values.flag(pending, "received", false) && !pending.has("revision")
                    && original.equals(BlueprintRequests.read(player, query)), "A partial upload was visible");
            String reason = switch (interruption) {
                case "stop" -> {
                    pages.stop(scope);
                    yield "upload was stopped";
                }
                case "revoked" -> {
                    missing.set(AtelierPermission.STRUCTURE_SHARE);
                    pages.recheck(player);
                    missing.set(null);
                    yield "upload access was revoked";
                }
                case "duplicate" -> {
                    var duplicate = tail.deepCopy();
                    duplicate.add("partAt", args.get("partAt"));
                    reject("Duplicate block", () -> pages.receive(player, duplicate));
                    yield "earlier blueprint page was rejected";
                }
                case "expiry" -> {
                    pages.expire(player.level().getGameTime() + 1200);
                    yield "upload expired between pages";
                }
                default -> throw new AssertionError(interruption);
            };
            reject(reason, () -> pages.receive(player, tail));
            require(original.equals(BlueprintRequests.read(player, query)), "Interrupted publication: " + interruption);
        }
        String id = UUID.randomUUID().toString();
        args.addProperty("request", id);
        tail.addProperty("request", id);
        pages.receive(player, args);
        pages.stop(UUID.randomUUID().toString());
        var published = pages.receive(player, tail);
        require(Values.flag(published, "published", false) && Values.whole(published, "blocks", 0) == 2,
                "Stopping another scope cancelled this upload");
        var build = new JsonObject();
        build.addProperty("shared", path);
        build.add("revision", published.get("revision"));
        build.add("at", Values.point(new BlockPos(5, 100, 2)));
        build.addProperty("partIndex", 0);
        build.addProperty("lastPart", true);
        reject("size changed", () -> BlueprintRequests.importPage(player, build));
        build.addProperty("lastPart", false);
        build.add("data", image.get("data"));
        reject("without local page data", () -> BlueprintRequests.checkImportPage(build));
        build.remove("data");
        build.addProperty("partIndex", 1);
        build.addProperty("lastPart", true);
        BlueprintRequests.importPage(player, build);
        require(Values.point(build, "partAt").equals(new BlockPos(6, 100, 2)) && build.has("data"),
                "Shared page offset changed");
    }

    private static void reject(String message, Runnable request) {
        try {
            request.run();
        } catch (IllegalArgumentException | IllegalStateException | CompletionException denied) {
            Throwable cause = denied;
            while (cause instanceof CompletionException) {
                cause = cause.getCause();
            }
            require((cause instanceof IllegalArgumentException || cause instanceof IllegalStateException)
                    && cause.getMessage().contains(message), denied.toString());
            if (cause instanceof Structures.AccessFailure access) {
                require("access_revoked".equals(access.code()), "Incorrect denial code: " + access.code());
            }
            return;
        }

        throw new AssertionError("Expected denial " + message);
    }

    private static void require(boolean result, String message) {
        if (!result) {
            throw new AssertionError(message);
        }
    }
}
