package me.bluefunny.atelier.test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonObject;
import com.moulberry.axiom.ClientEvents;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.buildertools.MirrorBuilderTool;
import com.moulberry.axiom.capabilities.Capability;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.CloudStatus;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.SelectionScreen;
import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.test.mixin.TestScrollInvoker;

final class RegionTest {
    private RegionTest() {
    }

    private static void require(boolean success, String detail) {
        if (!success) {
            throw new AssertionError(detail);
        }
    }

    private static void denied(JsonObject response, String expected) {
        require(Values.flag(response, "isError", false) && response.toString().contains(expected),
                "Expected " + expected + " but got " + response);
    }

    private static boolean onePlacement(Level level, int y) {
        int count = 0;
        for (int x = 13; x <= 15; x++) {
            if (level.getBlockState(new BlockPos(x, y, 7)).is(Blocks.STONE)) {
                count++;
            }
        }
        return count == 1;
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var session = AtelierClient.session();
        var a = session.anchors();
        context.runOnClient(c -> PreviewMotionChecks.run());
        boolean shown = context.computeOnClient(c -> session.workspace().showRegions());
        for (boolean expected : new boolean[]{!shown, shown}) {
            context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.atelier.regions"));
            context.waitTicks(2);
            context.runOnClient(
                    c -> require(session.workspace().showRegions() == expected, "Region shortcut did not sync"));
        }

        context.runOnClient(c -> {
            var origin = c.player.position();
            int floor = c.level.getMinY();
            var target = new BlockPos(15, floor, 2);
            var before = c.level.getBlockState(target);
            try {
                c.level.setBlock(target, Blocks.BEDROCK.defaultBlockState(), 2);
                c.player.setPos(15.5, floor - 42, 2.5);
                c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(target));
                new SelectionTool().leftClick(null);
                if (!Capability.INFINITE_REACH.isEnabled()) {
                    require(a.size() == 0, "Reached past normal range");
                }

                a.clear();
                c.player.setPos(15.5, floor - 5, 2.5);
                c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(target));
                new SelectionTool().leftClick(null);
                require(a.size() == 1 && a.entries().getFirst().from().equals(target), "Missed bottom bedrock");
                a.clear();
                new SelectionTool().leftClick(new BlockHitResult(
                        Vec3.atCenterOf(target.above()), Direction.DOWN, target.above(), false));
                require(a.entries().getFirst().from().equals(target), "Skipped the first layer");
            } finally {
                a.clear();
                c.level.setBlock(target, before, 2);
                c.player.setPos(origin);
            }
        });

        extendedReach(context, world, 45);
        extendedReach(context, world, 145);
        drag(context);
        movement(context, world);
        var clouds = context.computeOnClient(c -> c.options.cloudStatus().get());
        context.runOnClient(c -> c.options.cloudStatus().set(CloudStatus.FANCY));
        context.runOnClient(c -> {
            a.add(new BlockPos(12, 86, -4));
            a.extend(new BlockPos(29, 110, 24));
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(16, 94, 9));
        });

        context.waitTicks(12);
        context.takeScreenshot("atelier-cloud-clipped");
        context.runOnClient(c -> {
            a.clear();
            a.add(new BlockPos(11, 90, 7));
            a.extend(new BlockPos(24, 113, 18));
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(16, 101, 12));
        });
        context.waitTicks(10);
        context.takeScreenshot("atelier-cloud-tall");
        context.runOnClient(c -> c.options.cloudStatus().set(clouds));
        context.runOnClient(c -> a.clear());
        context.runOnClient(c -> {
            a.add(new BlockPos(14, 76, 6));
            a.extend(new BlockPos(17, 80, 10));
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(15.5, 78, 8));
        });

        context.waitTicks(18);
        context.takeScreenshot("atelier-water");
        var eyeCell = context.computeOnClient(c -> BlockPos.containing(c.player.getEyePosition()));
        var original = context.computeOnClient(c -> c.level.getBlockState(eyeCell));
        boolean through = context.computeOnClient(c -> session.workspace().throughBlocks());
        ConnectionScreenTest.through(context, true);
        for (var fluid : List.of(Blocks.WATER, Blocks.LAVA)) {
            context.runOnClient(c -> {
                c.level.setBlock(eyeCell, fluid.defaultBlockState(), 2);
            });

            context.waitTicks(6);
            context.takeScreenshot(fluid == Blocks.LAVA ? "atelier-inside-lava" : "atelier-inside-water");
        }
        context.runOnClient(c -> {
            c.level.setBlock(eyeCell, original, 2);
        });
        ConnectionScreenTest.through(context, through);
        ConnectionScreenTest.inspectNearby(context);
        context.runOnClient(c -> {
            a.add(new BlockPos(13, 75, 5));
            a.extend(new BlockPos(18, 81, 11));
            var eye = c.player.getEyePosition();
            require(a.pointedRegions(eye, eye.add(c.player.getViewVector(1f).scale(24))).size() == 2,
                    "Only one overlapping selection");
        });

        context.waitTicks(8);
        context.takeScreenshot("atelier-overlap");
        context.runOnClient(c -> {
            c.setScreen(new AtelierScreen(session, a));
            c.screen.onClose();
            require(session.workspace().chatBounds(c.getWindow().getGuiScaledWidth(),
                    c.getWindow().getGuiScaledHeight()) != null,
                    "Passive chat did not reserve space");
        });

        context.waitTicks(9);
        context.takeScreenshot("atelier-overlap-chat");
        context.runOnClient(c -> session.workspace().leave());
        world.getServer().runOnServer(s -> s.overworld().setDayTime(18000));
        context.waitFor(c -> c.level.getDayTime() % 24000 >= 18000, 60);
        context.waitTicks(10);
        context.takeScreenshot("atelier-water-night");
        context.runOnClient(c -> {
            a.clear();
            var center = BlockPos.containing(c.player.getEyePosition());
            a.add(center.offset(-5, -3, -5));
            a.extend(center.offset(5, 4, 5));
        });

        context.waitTicks(9);
        context.takeScreenshot("atelier-inside");
        world.getServer().runOnServer(s -> {
            s.overworld().setDayTime(1000);
            for (int x = 11; x <= 20; x++) {
                for (int z = -3; z <= 0; z++) {
                    s.overworld().setBlock(new BlockPos(x, 79, z), Blocks.SAND.defaultBlockState(), 2);
                }
            }
        });

        context.waitFor(
                c -> c.level.getDayTime() % 24000 < 2000 && c.level.getBlockState(RiverFixture.NORTH).is(Blocks.SAND),
                60);
        context.runOnClient(c -> {
            a.clear();
            a.add(RiverFixture.NORTH.west());
            a.extend(RiverFixture.NORTH.east().north());
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(RiverFixture.NORTH));
        });

        context.waitTicks(12);
        context.takeScreenshot("atelier-sand");
        context.runOnClient(c -> {
            a.clear();
            a.add(new BlockPos(12, 78, 0));
            a.extend(new BlockPos(19, 80, 7));
            a.permission(a.entries().getFirst(), Anchors.Permission.DENY);
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(15.5, 79, 1));
        });

        context.waitTicks(10);
        context.takeScreenshot("atelier-sand-pit");
        ConnectionScreenTest.through(context, true);
        context.waitTicks(9);
        context.takeScreenshot("atelier-sand-pit-same-view");
        context.runOnClient(c -> c.player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(16, 80, 7)));
        context.waitTicks(10);
        context.takeScreenshot("atelier-sand-pit-through");
        ConnectionScreenTest.through(context, false);
        context.runOnClient(c -> {
            a.clear();
            a.add(new BlockPos(14, 67, 0));
            a.extend(new BlockPos(16, 75, 2));
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(15.5, 72, 0));
        });

        context.waitTicks(12);
        context.takeScreenshot("atelier-depth");
        ConnectionScreenTest.through(context, true);
        context.waitTicks(9);
        context.takeScreenshot("atelier-through");
        ConnectionScreenTest.through(context, false);
        context.waitTicks(9);
        context.takeScreenshot("atelier-depth-restored");
        var path = context.computeOnClient(c -> {
            a.clear();
            a.add(new BlockPos(14, 80, 4));

            try {
                session.connectMcp();
                return session.descriptor();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        try (var mcp = new StdioClient(context, path)) {
            mcp.call("context", "{}");
            ConnectionScreenTest.startTour(context);
            context.runOnClient(c -> c.screen.onClose());
            String area = "{\"from\":[14,80,4],\"to\":[16,80,4]}";
            String first = "{\"name\":\"Roof\",\"from\":[15,80,4]}";
            String plan = "{\"parts\":[{\"from\":[14,80,4],\"to\":[16,80,4],\"block\":\"birch_planks\"}]}";
            var marked = mcp.call("mark", first);
            require(marked.get("readOnly").getAsBoolean() && marked.equals(mcp.call("mark", first)),
                    "AI selection not read-only or retried twice");
            mcp.call("mark", "{\"name\":\"Wall\",\"from\":[15,80,4],\"to\":[16,80,4]}");
            mcp.call("survey", area);

            String staged = plan.replace("{\"parts\"", "{\"options\":{\"pace\":1,\"interval\":80},\"parts\"");
            var preview = mcp.call("build", staged);
            String start = "{\"op\":\"start\",\"action\":\"" + preview.get("action").getAsString() + "\"}";
            denied(mcp.rejectedAction(start), "Only the player");
            blockedApproval(context, mcp);
            context.runOnClient(c -> c.setScreen(new SelectionScreen(null, a, null)));
            context.waitTicks(8);
            context.takeScreenshot("atelier-access");
            ConnectionScreenTest.approve(context, "Roof");
            mcp.call("build", staged);
            blockedApproval(context, mcp);
            ConnectionScreenTest.approve(context, "Wall");
            world.getServer().runOnServer(server -> {
                for (int x = 14; x <= 16; x++) {
                    require(server.overworld().getBlockState(new BlockPos(x, 80, 4)).isAir(),
                            "Partial write without approval");
                }
            });

            mcp.call("action", "{\"op\":\"claim\",\"regions\":"
                    + context.computeOnClient(c -> a.managed().stream().map(item -> item.id()).toList()) + "}");
            var accepted = mcp.call("build", staged);
            DesignTest.approve(context, mcp);
            context.waitFor(c -> c.level.getBlockState(new BlockPos(14, 80, 4)).is(Blocks.BIRCH_PLANKS), 60);
            context.runOnClient(c -> {
                var roof = a.managed().get(1);
                require(a.locked(roof), "Construction did not lock its selection");
                a.permission(roof, Anchors.Permission.READ);
                a.remove(1);
                a.clear();
                require(a.managed().contains(roof) && !a.readOnly(roof), "Player modified a locked selection");
                // A new overlapping restriction must still stop work even while the target is locked.
                a.add(roof.from());
                a.permission(a.managed().getLast(), Anchors.Permission.READ);
            });
            context.waitTicks(12);
            context.runOnClient(c -> require(a.activity(a.managed().get(1), System.nanoTime()).equals("failed"),
                    "Revocation did not remain interrupted"));
            context.takeScreenshot("atelier-interrupted");
            var status = mcp.call("action", start.replace("start", "status")
                    .replace(preview.get("action").getAsString(), accepted.get("action").getAsString()));
            require("stopped".equals(Values.text(status, "phase", "")), "Not stopped after revocation " + status);
            world.getServer().runOnServer(s -> {
                for (int x = 15; x <= 16; x++) {
                    require(s.overworld().getBlockState(new BlockPos(x, 80, 4)).isAir(),
                            "Partially applied blocked plan");
                }
            });

            context.runOnClient(c -> {
                require(!a.hasLocks(), "Interrupted job retained its selections");
                a.remove(a.size() - 1);
                a.add(new BlockPos(14, 80, 4));
                a.extend(new BlockPos(16, 80, 4));
                a.rename(a.managed().size() - 1, "Secret");
                a.permission(a.managed().getLast(), Anchors.Permission.DENY);
            });
            require(!mcp.call("context", "{}").toString().contains("Secret"), "Private name in context");
            denied(mcp.raw("survey", area), "Private");
            denied(mcp.raw("mark", first), "private");
            denied(mcp.raw("build", plan), "Private");
            denied(mcp.raw("capture", area), "Private");
            denied(mcp.raw("stamp", "{\"source\":" + area + ",\"at\":[11,80,8]}"), "Private");
            mcp.call("survey", "{\"from\":[15,79,0]}");
            context.runOnClient(c -> {
                a.permission(a.managed().getLast(), Anchors.Permission.WRITE);
                a.permission(a.managed().get(1), Anchors.Permission.WRITE);
            });

            mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + context.computeOnClient(c -> a.lastId()) + "]}");
            mcp.call("build", plan);
            DesignTest.approve(context, mcp);
            context.waitFor(c -> c.level.getBlockState(new BlockPos(16, 80, 4)).is(Blocks.BIRCH_PLANKS), 120);
            mcp.call("action", "{\"op\":\"finish\"}");
            context.waitFor(c -> !a.hasLocks(), 80);
            deniedUndo(context, mcp);
            DesignTest.run(context, world, mcp);
            DesignTest.claimArea(context, mcp, new BlockPos(13, 90, 7), new BlockPos(15, 90, 7));
            var active = mcp.call("build", """
                    {"parts":[{"from":[13,90,7],"to":[15,90,7],"block":"stone"}],"options":{"pace":1,"interval":120}}
                    """);
            DesignTest.approve(context, mcp);
            context.waitFor(c -> onePlacement(c.level, 90), 60);
            context.runOnClient(c -> c.setScreen(new AtelierScreen(session, a)));
            context.waitTicks(7);
            context.takeScreenshot("atelier-stop-button");
            context.runOnClient(ConnectionScreenTest::stop);
            context.waitFor(c -> !session.stoppable(), 80);
            var stopped = mcp.call("action",
                    "{\"op\":\"status\",\"action\":\"" + active.get("action").getAsString() + "\"}");
            require("stopped".equals(Values.text(stopped, "phase", "")) && stopped.get("changed").getAsInt() == 1,
                    "Stop button failed to interrupt direct construction");
            context.runOnClient(c -> {
                require(session.send("Continue with a different selection"), "Could not resume after stop");
                c.screen.onClose();
            });

            mcp.call("context", "{}");
            context.runOnClient(c -> {
                a.add(new BlockPos(13, 88, 7));
                a.extend(new BlockPos(15, 88, 7));
            });
            mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + context.computeOnClient(c -> a.lastId()) + "]}");
            mcp.call("build", """
                    {"parts":[{"from":[13,88,7],"to":[15,88,7],"block":"stone"}],"options":{"pace":1,"interval":120}}
                    """);
            DesignTest.approve(context, mcp);
            context.waitFor(c -> onePlacement(c.level, 88), 60);
            mcp.closeInputAndWait();
            context.waitFor(c -> a.activity(a.entries().getLast(), System.nanoTime()).equals("failed"), 80);
            context.runOnClient(c -> require(!session.results().problem(a.entries().getLast()).isBlank(),
                    "No disconnection reason"));
        } finally {
            context.runOnClient(c -> {
                session.disconnect();
                a.clear();
            });
        }

        context.runOnClient(c -> {
            a.add(RiverFixture.NORTH);
            a.permission(a.managed().getFirst(), Anchors.Permission.DENY);
        });
        context.waitFor(c -> session.link().idle(), 60);
        world.getServer().runOnServer(s -> {
            var p = s.getPlayerList().getPlayers().getFirst();
            p.teleportTo(s.getLevel(Level.NETHER), 10.5, 94, 10.5, Set.of(), 0, 0, true);
        });

        context.waitFor(c -> c.level != null && c.level.dimension() == Level.NETHER, 300);
        context.waitTicks(10);
        context.runOnClient(c -> {
            require(a.entries().isEmpty() && a.managed().size() == 1, "Session lost on dimension change");
            ConnectionScreenTest.visitFirst(c);
        });
        context.waitFor(c -> c.level != null && c.level.dimension() == Level.OVERWORLD, 300);
        context.waitTicks(10);
        context.runOnClient(c -> {
            require(a.entries().size() == 1 && a.hasHidden(), "Lost privacy on return");
            require(c.player.blockPosition().distSqr(RiverFixture.NORTH) < 196, "Not teleported nearby");
            a.clear();
        });
    }

    private static void extendedReach(ClientGameTestContext context, TestSingleplayerContext world, int distance) {
        var anchors = AtelierClient.session().anchors();
        var first = new BlockPos(15, 81 + distance, 2);
        var second = first.east(6);
        world.getServer().runOnServer(s -> {
            for (var pos : List.of(first, second)) {
                s.overworld().setBlock(pos, Blocks.STONE.defaultBlockState(), 2);
            }
        });

        context.waitFor(c -> c.level.getBlockState(second).is(Blocks.STONE), 100);
        context.runOnClient(c -> {
            BuilderToolManager.setToolSlotSelected(BuilderToolManager.getToolCount() - 1);
            BuilderToolManager.setToolSlotActive(true, false);
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(first));
        });
        context.waitFor(c -> c.hitResult instanceof BlockHitResult hit
                && hit.getBlockPos().equals(first), 60);
        context.runOnClient(c -> {
            BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
            if (!Capability.INFINITE_REACH.isEnabled()) {
                require(anchors.size() == 0, "Extended reach without Axiom");
                return;
            }

            require(anchors.size() == 1 && anchors.entries().getFirst().from().equals(first), "Extended reach click");
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(second));
        });
        if (context.computeOnClient(c -> Capability.INFINITE_REACH.isEnabled())) {
            context.waitFor(c -> c.hitResult instanceof BlockHitResult hit
                    && hit.getBlockPos().equals(second), 60);
            context.runOnClient(c -> {
                BuilderToolManager.callAction(UserAction.RIGHT_MOUSE, null);
                require(anchors.entries().getFirst().to().equals(second), "Extended reach second corner");
            });

            context.waitTicks(10);
            context.takeScreenshot("atelier-reach-" + distance);
            context.runOnClient(c -> anchors.clear());
            context.runOnClient(c -> BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null));
            context.waitFor(c -> anchors.size() == 1 && anchors.entries().getFirst().from().equals(second), 20);
            context.runOnClient(c -> {
                anchors.clear();
                c.options.keyAttack.setDown(true);
                BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
                c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(first));
            });

            context.waitFor(c -> anchors.dragging() && anchors.entries().getFirst().to().equals(first), 40);
            context.runOnClient(c -> {
                c.options.keyAttack.setDown(false);
                anchors.clear();
            });
        }

        world.getServer().runOnServer(s -> {
            for (var pos : List.of(first, second)) {
                s.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            }
        });
        context.waitFor(c -> c.level.isEmptyBlock(second), 60);
    }

    // Exercise the same in-game key events for both tools. This does not emulate the OS input method.
    private static void movement(ClientGameTestContext context, TestSingleplayerContext world) {
        var origin = context.computeOnClient(c -> c.player.position());
        int mirror = context.computeOnClient(c -> {
            for (int i = 0; i < BuilderToolManager.getToolCount(); i++) {
                if (BuilderToolManager
                        .getToolForIndex(i) instanceof MirrorBuilderTool) {
                    return i;
                }
            }

            throw new AssertionError("Mirror tool missing");
        });
        int atelier = context.computeOnClient(c -> BuilderToolManager.getToolCount() - 1);
        try {
            for (int slot : new int[]{-1, mirror, atelier, atelier, mirror, -1}) {
                context.runOnClient(c -> {
                    if (slot >= 0) {
                        BuilderToolManager.setToolSlotSelected(slot);
                    }

                    BuilderToolManager.setToolSlotActive(slot >= 0, false);
                    c.player.lookAt(EntityAnchorArgument.Anchor.EYES, c.player.getEyePosition().add(0, 0, 5));
                });
                context.waitTicks(4);
                int key = GLFW.GLFW_KEY_S;
                context.getInput().holdKey(key);
                GameMeasurements.begin(slot < 0 ? "move-no-tool" : slot == mirror ? "move-mirror" : "move-atelier");

                try {
                    context.waitTicks(22);
                    require(context.computeOnClient(c -> c.player.position().distanceToSqr(origin) > .2),
                            "Synthetic movement did not reach the game");
                } finally {
                    GameMeasurements.end();
                    context.getInput().releaseKey(key);
                }

                context.waitTicks(6);
                world.getServer().runOnServer(
                        s -> s.getPlayerList().getPlayers().getFirst().teleportTo(origin.x, origin.y, origin.z));
                context.waitFor(c -> c.player.position().distanceToSqr(origin) < .04, 50);
            }
        } finally {
            context.runOnClient(c -> {
                BuilderToolManager.setToolSlotActive(false, false);
                BuilderToolManager.setToolSlotSelected(0);
            });
        }
    }

    private static void drag(ClientGameTestContext context) {
        var a = AtelierClient.session().anchors();
        context.runOnClient(c -> {
            BuilderToolManager.setToolSlotSelected(BuilderToolManager.getToolCount() - 1);
            BuilderToolManager.setToolSlotActive(true, false);
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, c.player.getEyePosition().add(0, 15, 2));
        });
        context.waitTicks(8);
        context.takeScreenshot("atelier-hint-first");
        context.runOnClient(c -> {
            require(SelectionTool.airPreview(c) == null && !new SelectionTool().scroll(3),
                    "Air cursor or scroll active without Alt");
            BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
            require(a.size() == 0 && !a.dragging(), "Miss created an air selection");
        });

        context.runOnClient(c -> require(Arrays.stream(c.options.keyMappings)
                .noneMatch(k -> k.getName().equals("key.axiom_atelier.select")), "Retired key remains registered"));
        context.waitTicks(2);
        int alt = context.computeOnClient(c -> ClientEvents.contextMenuKeyBind
                .matches(GLFW.GLFW_KEY_LEFT_ALT, 0)
                        ? GLFW.GLFW_KEY_RIGHT_ALT
                        : GLFW.GLFW_KEY_LEFT_ALT);
        context.getInput().holdKey(alt);

        try {
            context.waitTicks(4);
            context.takeScreenshot("atelier-air-preview");
            context.runOnClient(c -> {
                require(a.size() == 0, "Selection shortcut created an air selection");
                var tool = new SelectionTool();
                var air = SelectionTool.airPreview(c);
                require(air != null && c.level.isEmptyBlock(air), "Alt did not show air preview");
                require(tool.scroll(40) && SelectionTool.airPreview(c).distSqr(air) > 32 * 32 && tool.scroll(-40),
                        "Air target capped or not reversible");
                require(tool.scroll(512) && SelectionTool.airPreview(c) != null
                        && !Anchors.selectable(SelectionTool.airPreview(c)),
                        "Out-of-world air cursor was hidden");
                BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
                require(a.size() == 0 && tool.scroll(-512), "Invalid air cursor created a region");
                require(tool.scroll(3), "Scroll ignored in air");

                var next = SelectionTool.airPreview(c);
                require(!air.equals(next), "Scroll did not move the air target");
                BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
                require(a.size() == 1 && a.entries().getFirst().from().equals(next), "Axiom air click lost");
                tool.scroll(-3);
            });
        } finally {
            context.getInput().releaseKey(alt);
        }

        context.runOnClient(c -> {
            require(SelectionTool.airPreview(c) == null && !new SelectionTool().scroll(1),
                    "Alt release left air mode active");
            var saved = a.entries().getFirst();
            BuilderToolManager.callAction(UserAction.RIGHT_MOUSE, null);
            require(saved.equals(a.entries().getFirst()), "Miss changed opposite corner");
        });
        context.waitTicks(8);
        context.takeScreenshot("atelier-hint-point");
        context.runOnClient(c -> {
            require(a.extendablePoint() != null, "Missing second corner after a single click");
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(RiverFixture.NORTH));
            BuilderToolManager.callAction(UserAction.RIGHT_MOUSE, null);
            require(a.size() == 1 && a.extendablePoint() == null && !a.entries().getFirst().isPoint(),
                    "Right click failed to finish the area");
        });

        context.waitTicks(8);
        context.takeScreenshot("atelier-hint-extended");
        context.runOnClient(c -> {
            a.clear();
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(RiverFixture.NORTH));
            c.options.keyAttack.setDown(true);
            BuilderToolManager.callAction(UserAction.LEFT_MOUSE,
                    null);
            require(a.dragging() && !a.dragHints(), "Initial press should not show modifiers");
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(RiverFixture.NORTH.east(3)));
        });

        for (int i = 0; i < 5; i++) {
            context.waitTick();
            context.takeScreenshot("atelier-drag-" + i);
        }
        context.runOnClient(c -> {
            require(a.dragHints(), "Drag did not switch hints");
            var wheel = (TestScrollInvoker) (Object) c.mouseHandler;
            int slot = c.player.getInventory().getSelectedSlot();
            var original = a.entries().getFirst();
            var window = c.getWindow().getWindow();
            wheel.atelier$scroll(window, 0, 1);
            var changed = a.entries().getFirst();
            var move = changed.to().subtract(original.to());
            require(changed.from().equals(original.from()) && changed.to().distSqr(original.to()) == 1
                    && Vec3.atLowerCornerOf(move).dot(c.player.getViewVector(1)) > 0
                    && c.player.getInventory().getSelectedSlot() == slot && SelectionTool.active(c),
                    "Wheel must move the selected endpoint along the view without changing the hotbar");
            wheel.atelier$scroll(window, 0, -1);
            require(a.entries().getFirst().equals(original)
                    && c.player.getInventory().getSelectedSlot() == slot, "Reverse scroll failed");

        });
        context.getInput().holdKey(alt);
        try {
            context.waitTicks(6);
            context.runOnClient(c -> {
                var target = SelectionTool.airPreview(c);
                require(target != null && a.dragging() && a.entries().getFirst().to().equals(target),
                        "Alt did not override a solid target");
            });

            context.takeScreenshot("atelier-drag-alt");
        } finally {
            context.getInput().releaseKey(alt);
        }
        context.waitTicks(3);
        var last = context.computeOnClient(c -> {
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, c.player.getEyePosition().add(0, 15, 2));
            return a.entries().getFirst().to();
        });

        context.waitTicks(3);
        context.runOnClient(c -> {
            require(a.dragging() && a.airDrag() && !last.equals(a.entries().getFirst().to()),
                    "Air drag did not follow after releasing Alt");
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(RiverFixture.NORTH.east(3)));
            c.options.keyAttack.setDown(false);
            require(a.size() == 1 && !a.entries().getFirst().isPoint(), "Dragging failed to extend selection");
        });
        context.waitTicks(6);
        context.takeScreenshot("atelier-hint-range");
        context.runOnClient(c -> {
            require(!a.dragging(), "Drag did not finish on release");
        });

        context.getInput().holdControl();
        try {
            context.getInput().pressKey(GLFW.GLFW_KEY_J);
            context.waitTicks(2);
            context.runOnClient(c -> {
                require(a.size() == 1, "Retired clear shortcut still changes the world");
                var tool = new SelectionTool();
                c.options.hideGui = true;

                try {
                    tool.leftClick(null);
                    tool.rightClick(null);
                    require(!tool.scroll(1) && !tool.setPos1(c.player.blockPosition())
                            && !tool.setPos2(c.player.blockPosition()) && a.size() == 1, "Invisible scene edits");
                } finally {
                    c.options.hideGui = false;
                }

                a.remove(0);
            });
        } finally {
            context.getInput().releaseControl();
        }

        context.runOnClient(c -> {
            BuilderToolManager.setToolSlotActive(false, false);
            BuilderToolManager.setToolSlotSelected(0);
            a.clear();
        });
    }

    private static void blockedApproval(ClientGameTestContext context, StdioClient mcp) {
        var session = AtelierClient.session();
        denied(mcp.raw("action", "{\"op\":\"present\"}"), "read-only");
        context.waitFor(c -> !session.design().locked() && session.link().idle(), 80);
        context.runOnClient(c -> {
            require(!session.design().ready() && c.level.isEmptyBlock(new BlockPos(14, 80, 4)),
                    "Read-only area accepted");
            session.design().discard();
        });
    }

    private static void deniedUndo(ClientGameTestContext context, StdioClient mcp) {
        var a = AtelierClient.session().anchors();
        context.runOnClient(c -> a.permission(a.managed().get(1), Anchors.Permission.READ));
        denied(mcp.rejectedAction("{\"op\":\"undo\"}"), "Only the player");
    }
}
