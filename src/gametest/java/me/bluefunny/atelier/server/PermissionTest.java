package me.bluefunny.atelier.server;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;
import me.bluefunny.atelier.test.TestAccess;

public final class PermissionTest {
    private PermissionTest() {
    }

    public static void run(ServerPlayer player) {
        var missing = new AtomicReference<AtelierPermission>();
        var grants = new AtomicReference<>(TriState.DEFAULT);
        PermissionCheckEvent.EVENT.register((source, node) -> {
            var denied = missing.get();
            if (denied != null && denied.node.equals(node)) {
                return TriState.FALSE;
            }

            return node.startsWith("atelier.") ? grants.get() : TriState.DEFAULT;
        });
        try {
            for (var right : AtelierPermission.values()) {
                require(right.allowed(player), "Singleplayer fallback " + right);
                missing.set(right);
                require(!right.allowed(player), "Explicit denial ignored " + right);
                missing.set(null);
            }

            missing.set(AtelierPermission.USE);
            require(!Atelier.canUse(player) && !WorldSurvey.canRead(player) && !NativeBatch.canBuild(player)
                    && !ScratchSpace.canUse(player), "Use denial");
            missing.set(AtelierPermission.READ);
            require(Atelier.canUse(player) && !WorldSurvey.canRead(player) && !NativeBatch.canBuild(player)
                    && !ScratchSpace.canUse(player), "Read denial");
            var denied = new Worksite(player);
            reject("read access", () -> denied.action(player, new JsonObject()));
            var stop = new JsonObject();
            stop.addProperty("op", "stop");
            denied.action(player, stop);
            missing.set(AtelierPermission.BUILD);
            require(WorldSurvey.canRead(player) && !NativeBatch.canBuild(player) && ScratchSpace.canUse(player)
                    && !AxiomTool.SHAPE.allowed(player), "Build denial");
            missing.set(AtelierPermission.SCRATCH_USE);
            require(NativeBatch.canBuild(player) && !ScratchSpace.canUse(player), "Scratch denial");
            missing.set(null);
            grants.set(TriState.TRUE);
            TestAccess.deny(player, AxiomPermission.BUILD_SECTION);
            require(!NativeBatch.canBuild(player) && !ScratchSpace.canUse(player), "Grant bypassed Axiom");
            TestAccess.restore();
            verifyStructure(player, missing);
            System.out.println(
                    "Atelier permissions: native checks, node overrides, read, build, scratch and revoked import passed");
        } finally {
            TestAccess.restore();
            missing.set(null);
            grants.set(TriState.DEFAULT);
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
            reject("structure access", () -> Structures.export(player, source));
            missing.set(AtelierPermission.STRUCTURE_CONTENTS);
            source.addProperty("contents", true);
            reject("contents", () -> Structures.export(player, source));
            source.remove("contents");
            var image = Structures.export(player, source).join();
            var payload = new JsonObject();
            payload.add("at", Values.point(target));
            payload.add("data", image.get("data"));
            missing.set(AtelierPermission.STRUCTURE_IMPORT);
            reject("structure access", () -> Structures.importPlan(player, payload));
            missing.set(null);

            var plan = Structures.importPlan(player, payload);
            AccessTest.claim(site, player, chat, UUID.randomUUID(), target);
            var args = new JsonObject();
            var version = UUID.randomUUID().toString();
            args.addProperty("review", version);
            args.addProperty("conversation", chat.toString());
            args.addProperty("agent", "MCP@" + chat);
            var staged = site.submit(player, args, () -> CompletableFuture.completedFuture(plan)).join();
            var review = new JsonObject();
            review.addProperty("version", version);
            review.addProperty("conversation", chat.toString());
            review.add("actions", AtelierPackets.designActions(Set.of(Values.required(staged, "action"))));
            require(site.design(player, "design_present", review).has("presented"), "Draft not presented");
            missing.set(AtelierPermission.STRUCTURE_IMPORT);
            reject("import permission", () -> site.design(player, "design_approve", review));
            require(level.getBlockState(target).isAir(), "Revoked import committed");
            site.design(player, "design_discard", review);
        } finally {
            site.stop("Test finished");
            level.setBlock(src, Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private static void reject(String message, Runnable request) {
        try {
            request.run();
        } catch (IllegalArgumentException | IllegalStateException denied) {
            require(denied.getMessage().contains(message), denied.toString());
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
