package me.bluefunny.atelier.test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonObject;
import com.moulberry.axiom.ClientEvents;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.buildertools.MirrorBuilderTool;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.PersistentNameChecks;
import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.preview.WindowProbe;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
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
        context.runOnClient(c -> {
            PersistentNameChecks.run(c.level);
            PreviewMotionChecks.run();
        });
        boolean shown = context.computeOnClient(c -> session.workspace().showRegions());
        for (boolean expected : new boolean[]{!shown, shown}) {
            context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.atelier.regions"));
            context.waitTicks(2);
            context.runOnClient(
                    c -> require(session.workspace().showRegions() == expected, "Region shortcut did not sync"));
        }

        gridStability(context, world);
        selectionControls(context, world);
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
            a.add(new BlockPos(14, 76, 5));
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
            a.add(new BlockPos(13, 75, 4));
            a.extend(new BlockPos(18, 81, 11));
            var overlap = new BlockPos(15, 78, 8);
            var regions = a.entries();
            require(regions.size() == 2 && regions.stream().allMatch(region -> region.bounds().contains(overlap)),
                    "Only one overlapping selection");
            require(regions.getLast().equals(SelectionTool.pointed(c)), "Details did not target the nearer outline");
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
            submitInstruction(context, mcp, "Mark the roof and wall, then propose birch planks for approval");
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
            denied(mcp.rejectedAction("{\"op\":\"start\",\"action\":\"%s\"}"
                    .formatted(preview.get("action").getAsString())), "Only the player");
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
            String acceptedId = mcp.call("build", staged).get("action").getAsString();
            DesignTest.approve(context, mcp);
            context.waitFor(c -> c.level.getBlockState(new BlockPos(14, 80, 4)).is(Blocks.BIRCH_PLANKS), 60);
            context.runOnClient(c -> {
                var roof = a.managed().get(1);
                require(a.locked(roof), "Construction did not lock its selection");
                a.remove(1);
                a.clear();
                require(a.managed().contains(roof) && !a.readOnly(roof), "Player removed a locked selection");
                a.permission(roof, Anchors.Permission.READ);
                require(!a.hasLocks() && a.readOnly(roof), "Downgrade did not release the whole claim immediately");
            });
            context.waitFor(c -> !session.stoppable() && a.activity(a.managed().get(1)).equals("failed"), 100);
            context.runOnClient(c -> require(a.activity(a.managed().get(1)).equals("failed"),
                    "Revocation did not remain interrupted"));
            context.takeScreenshot("atelier-interrupted");
            var status = mcp.call("action", "{\"op\":\"status\",\"action\":\"%s\"}".formatted(acceptedId));
            require("stopped".equals(Values.text(status, "phase", "")), "Not stopped after revocation " + status);
            var readback = mcp.call("context", "{}").getAsJsonObject("lastVerification");
            require(!readback.get("verified").getAsBoolean() && readback.get("remaining").getAsInt() == 2,
                    "Revocation lost the two unwritten cells " + readback);
            world.getServer().runOnServer(s -> {
                for (int x = 15; x <= 16; x++) {
                    require(s.overworld().getBlockState(new BlockPos(x, 80, 4)).isAir(),
                            "Partially applied blocked plan");
                }
            });

            context.runOnClient(c -> {
                require(!a.hasLocks(), "Interrupted job retained its selections");
                c.setScreen(new AtelierScreen(session, a));
            });
            submitInstruction(context, mcp, "Check the remaining selection restrictions");
            overlappingRestriction(context, mcp, a);
            context.runOnClient(c -> {
                var roof = a.managed().get(1);
                require(a.readOnly(roof), "Resuming work restored a downgraded permission");
                a.permission(roof, Anchors.Permission.WRITE);
                require(a.add(new BlockPos(14, 80, 4)) && a.extend(new BlockPos(16, 80, 4))
                        && a.rename(a.managed().size() - 1, "Secret"), "Could not draw the complete private range");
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
            });

            mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + context.computeOnClient(c -> a.lastId()) + "]}");
            mcp.call("build", plan);
            DesignTest.approve(context, mcp);
            context.waitFor(c -> c.level.getBlockState(new BlockPos(16, 80, 4)).is(Blocks.BIRCH_PLANKS), 120);
            mcp.call("action", "{\"op\":\"finish\"}");
            context.waitFor(c -> !a.hasLocks(), 80);
            denied(mcp.rejectedAction("{\"op\":\"undo\"}"), "Only the player");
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
                a.add(new BlockPos(13, 88, 7));
                a.extend(new BlockPos(15, 88, 7));
            });
            String claim = "{\"op\":\"claim\",\"regions\":[" + context.computeOnClient(c -> a.lastId()) + "]}";
            denied(mcp.raw("action", claim), "Construction paused");
            submitInstruction(context, mcp, "Continue with this selection");
            mcp.call("action", claim);
            mcp.call("build", """
                    {"parts":[{"from":[13,88,7],"to":[15,88,7],"block":"stone"}],"options":{"pace":1,"interval":120}}
                    """);
            DesignTest.approve(context, mcp);
            context.waitFor(c -> onePlacement(c.level, 88), 60);
            mcp.closeInputAndWait();
            context.waitFor(c -> a.activity(a.entries().getLast()).equals("failed"), 80);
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

    private static void overlappingRestriction(ClientGameTestContext context, StdioClient mcp, Anchors a) {
        var from = new BlockPos(13, 89, 7);
        int overlap = context.computeOnClient(c -> {
            require(a.add(from.east()), "Could not select the overlapping cell before the claim");
            return a.lastId();
        });
        int id = DesignTest.claimArea(context, mcp, from, from.east(2));
        var plan = mcp.call("build", """
                {"parts":[{"from":[13,89,7],"to":[15,89,7],"block":"stone"}],"options":{"pace":1,"interval":120}}
                """);
        DesignTest.approve(context, mcp);
        context.waitFor(c -> onePlacement(c.level, 89), 60);
        context.runOnClient(c -> {
            require(a.locked(a.find(id)) && !a.locked(a.find(overlap)), "The two claims are not independent");
            require(!a.add(from.east()), "A new selection entered a locked worksite");
            a.permission(a.find(overlap), Anchors.Permission.READ);
            require(a.readOnly(a.find(overlap)) && !a.readOnly(a.find(id)), "Wrong selection was downgraded");
        });
        context.waitFor(c -> !a.hasLocks() && a.activity(a.find(id)).equals("failed"), 100);
        var status = mcp.call("action",
                "{\"op\":\"status\",\"action\":\"%s\"}".formatted(Values.required(plan, "action")));
        require("stopped".equals(Values.text(status, "phase", "")) && status.get("changed").getAsInt() == 1,
                "A new overlapping read-only restriction failed to stop the running job: " + status);
        context.runOnClient(c -> {
            require(onePlacement(c.level, 89), "A blocked job continued placing blocks");
            DesignTest.removeArea(a, overlap);
            DesignTest.removeArea(a, id);
        });
    }

    private static void submitInstruction(ClientGameTestContext context, StdioClient mcp, String instruction) {
        context.getInput().typeChars(instruction);
        context.getInput().pressKey(GLFW.GLFW_KEY_ENTER);
        context.runOnClient(c -> c.screen.onClose());

        var reply = mcp.raw("context", "{}");
        require(!Values.flag(reply, "isError", false) && reply.getAsJsonArray("content").size() == 2
                && !StdioClient.read(reply, 0).get("constructionPaused").getAsBoolean(),
                "Player instruction did not resume dispatch: " + reply);
        var messages = StdioClient.read(reply, 1).getAsJsonArray("playerMessages");
        require(messages.size() == 1 && instruction.equals(Values.text(messages.get(0).getAsJsonObject(), "text", "")),
                "MCP did not receive the new player instruction: " + reply);
    }

    private static void gridStability(ClientGameTestContext context, TestSingleplayerContext world) {
        var base = new BlockPos(16, 116, 0);
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var workspace = session.workspace();
        var server = world.getServer();
        var home = context.computeOnClient(c -> c.player.position());
        float yaw = context.computeOnClient(c -> c.player.getYRot());
        float pitch = context.computeOnClient(c -> c.player.getXRot());
        boolean flying = context.computeOnClient(c -> c.player.getAbilities().flying);
        boolean tool = context.computeOnClient(c -> BuilderToolManager.isToolSlotActive());
        String through = context.computeOnClient(c -> WindowProbe.selectionPreference(
                workspace, "throughBlocks", "true"));
        String hide = context.computeOnClient(c -> WindowProbe.selectionPreference(workspace, "hideRegions", "false"));
        try {
            server.runOnServer(s -> {
                var player = s.getPlayerList().getPlayers().getFirst();
                player.getAbilities().flying = true;
                player.onUpdateAbilities();
                player.teleportTo(base.getX() - .04, base.getY(), base.getZ() + .5);
                player.setDeltaMovement(Vec3.ZERO);
            });
            context.waitFor(c -> c.player.getAbilities().flying && Math.abs(c.player.getY() - base.getY()) < .001, 60);
            context.runOnClient(c -> BuilderToolManager.setToolSlotActive(false, false));
            String[] angles = {"single-west", "single-east", "single-still",
                    "intersect-left", "intersect-right", "touch-left", "touch-right", "touch-still"};
            for (int i = 0; i < angles.length; i++) {
                final int view = i;
                double x = base.getX() + (view == 0 ? -.04 : view < 5 ? .04 : 0);
                context.runOnClient(c -> {
                    if (view == 2 || view == 7) {
                        return;
                    }
                    switch (view) {
                        case 0 -> gridBox(anchors, base.offset(-20, -2, 3), base.offset(19, 7, 52));
                        case 3 -> {
                            anchors.clear();
                            gridBox(anchors, base.offset(-12, -2, -2), base.offset(5, 5, 5));
                            gridBox(anchors, base.offset(-5, -3, -3), base.offset(12, 7, 9));
                        }
                        case 5 -> {
                            anchors.clear();
                            gridBox(anchors, base.offset(-10, -2, 3), base.offset(-1, 6, 19));
                            gridBox(anchors, base.offset(0, -2, 3), base.offset(9, 6, 19));
                        }
                        default -> {
                        }
                    }
                    c.player.setPos(x, base.getY(), base.getZ() + .5);
                    c.player.setXRot(0);
                    c.player.setYRot(view < 3 ? 0 : view == 3 || view == 5 ? .8f : -.8f);
                });
                context.waitTicks(5);
                context.runOnClient(c -> {
                    var entries = anchors.entries();
                    require(Math.abs(c.player.getX() - x) <= .001 && entries.size() == (view < 3 ? 1 : 2)
                            && entries.get(view >= 6 ? 1 : 0).equals(SelectionTool.pointed(c)),
                            "Unexpected reachable target in grid-" + angles[view]);
                });
                context.takeScreenshot("atelier-grid-" + angles[view]);
            }
        } finally {
            context.runOnClient(c -> {
                anchors.clear();
                BuilderToolManager.setToolSlotActive(tool, false);
                WindowProbe.selectionPreference(workspace, "throughBlocks", through);
                WindowProbe.selectionPreference(workspace, "hideRegions", hide);
            });
            server.runOnServer(s -> {
                var player = s.getPlayerList().getPlayers().getFirst();
                player.getAbilities().flying = flying;
                player.onUpdateAbilities();
                player.teleportTo(home.x, home.y, home.z);
            });
            context.waitFor(c -> c.player.position().distanceToSqr(home) < .04, 60);
            context.runOnClient(c -> {
                c.player.setYRot(yaw);
                c.player.setXRot(pitch);
            });
        }
    }

    private static void gridBox(Anchors anchors, BlockPos from, BlockPos to) {
        require(anchors.add(from) && anchors.extend(to), "Could not create grid selection " + from + " to " + to);
    }

    private static void selectionControls(ClientGameTestContext context, TestSingleplayerContext world) {
        var session = AtelierClient.session();
        var workspace = session.workspace();
        String savedReach = context.computeOnClient(c -> WindowProbe.selectionPreference(
                workspace, "selectionReach", null));
        String savedVisibility = context.computeOnClient(c -> WindowProbe.selectionPreference(
                workspace, "hideRegions", null));
        try {
            context.runOnClient(c -> {
                require(workspace.selectionReach() == 8, "Selection reach default is not eight blocks");
                BuilderToolManager.setToolSlotSelected(BuilderToolManager.getToolCount() - 1);
                BuilderToolManager.setToolSlotActive(true, false);
                var anchors = session.anchors();
                var origin = c.player.position();
                int floor = c.level.getMinY();
                var target = new BlockPos(15, floor, 2);
                var before = c.level.getBlockState(target);
                try {
                    c.level.setBlock(target, Blocks.BEDROCK.defaultBlockState(), 2);
                    c.player.setPos(15.5, floor - 42, 2.5);
                    look(c, target);
                    new SelectionTool().leftClick(null);
                    require(anchors.size() == 0, "Default reach selected a distant block below the world");

                    c.player.setPos(15.5, floor - 5, 2.5);
                    look(c, target);
                    new SelectionTool().leftClick(null);
                    require(anchors.size() == 1 && anchors.entries().getFirst().from().equals(target),
                            "Missed bottom bedrock");
                    anchors.clear();
                    new SelectionTool().leftClick(new BlockHitResult(
                            Vec3.atCenterOf(target.above()), Direction.DOWN, target.above(), false));
                    require(anchors.size() == 1 && anchors.entries().getFirst().from().equals(target),
                            "Skipped the first layer");
                } finally {
                    anchors.clear();
                    c.level.setBlock(target, before, 2);
                    c.player.setPos(origin);
                }
            });
            selectionReachWindow(context);
            shortReach(context, world);
            extendedReach(context, world, 45);
            extendedReach(context, world, 145);
            drag(context);
        } finally {
            context.runOnClient(c -> {
                WindowProbe.selectionPreference(workspace, "selectionReach", savedReach);
                WindowProbe.selectionPreference(workspace, "hideRegions", savedVisibility);
                session.anchors().clear();
                BuilderToolManager.setToolSlotActive(false, false);
                BuilderToolManager.setToolSlotSelected(0);
            });
        }
    }

    private static void selectionReachWindow(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var title = Component.translatable("atelier.selection.reach");
        try {
            context.runOnClient(c -> {
                c.setScreen(new ConnectionScreen(null, session));
                ConnectionScreenTest.press(c, "atelier.selections");
                ConnectionScreenTest.press(c, "atelier.advanced");
                ConnectionScreenTest.press(c, "atelier.selection.reach");
                var field = c.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
                        .filter(widget -> title.equals(widget.getMessage())).findFirst().orElseThrow();
                require(field.isFocused() && field.getValue().equals("8"), "Reach window did not start at eight");
            });
            context.getInput().holdControl();
            try {
                context.getInput().pressKey(GLFW.GLFW_KEY_A);
            } finally {
                context.getInput().releaseControl();
            }
            context.getInput().typeChars("0");
            context.getInput().pressKey(GLFW.GLFW_KEY_ENTER);
            context.runOnClient(c -> {
                require(c.screen instanceof ConnectionScreen && session.workspace().selectionReach() == 8,
                        "Editing reach did not return to settings or leaked into live controls");
                ConnectionScreenTest.press(c, "atelier.selection.reach");
                require(c.screen.children().stream().anyMatch(widget -> widget instanceof EditBox field
                        && title.equals(field.getMessage()) && field.getValue().equals("0")),
                        "Zero did not survive reopening the reach draft");
            });
        } finally {
            context.runOnClient(c -> c.setScreen(null));
        }
    }

    private static void look(Minecraft client, BlockPos pos) {
        client.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(pos));
    }

    private static void shortReach(ClientGameTestContext context, TestSingleplayerContext world) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var workspace = session.workspace();
        var origin = context.computeOnClient(c -> c.player.position());
        var platform = new BlockPos(15, 99, -2);
        var eyeLine = platform.above(10);
        var pastEight = eyeLine.east(2).above();
        var wall = eyeLine.below(2);
        var cells = List.of(platform, eyeLine, pastEight, wall);
        var before = world.getServer().computeOnServer(s -> cells.stream().map(s.overworld()::getBlockState).toList());
        double normal = context.computeOnClient(c -> c.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE)
                .getBaseValue());
        String through = context.computeOnClient(c -> WindowProbe.selectionPreference(
                workspace, "throughBlocks", null));
        try {
            world.getServer().runOnServer(s -> {
                for (var pos : cells.subList(0, 3)) {
                    s.overworld().setBlock(pos, Blocks.STONE.defaultBlockState(), 2);
                }
                s.getPlayerList().getPlayers().getFirst().teleportTo(15.5, 100, -1.5);
            });
            context.waitFor(c -> c.level.getBlockState(pastEight).is(Blocks.STONE) && c.player.getY() == 100, 60);
            for (double interaction : new double[]{1, 64}) {
                context.runOnClient(c -> {
                    c.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE).setBaseValue(interaction);
                    look(c, eyeLine);
                });
                context.waitTick();
                click(context, GLFW.GLFW_MOUSE_BUTTON_LEFT);
                context.waitFor(c -> anchors.size() == 1 && !anchors.dragging(), 10);
                context.runOnClient(c -> {
                    require(anchors.entries().getFirst().from().equals(eyeLine), "Reach depended on player attribute");
                    require(!new SelectionTool().setPos2(pastEight), "Second-point shortcut exceeded selection reach");
                    var placed = anchors.entries().getFirst();
                    look(c, pastEight);
                    new SelectionTool().leftClick(new BlockHitResult(
                            Vec3.atCenterOf(pastEight), Direction.DOWN, pastEight, false));
                    require(anchors.size() == 1 && anchors.entries().getFirst().equals(placed),
                            "Forwarded hit exceeded the tool reach");
                });
                context.waitTick();
                click(context, GLFW.GLFW_MOUSE_BUTTON_RIGHT);
                context.runOnClient(c -> {
                    require(anchors.size() == 1 && anchors.entries().getFirst().isPoint(),
                            "Second corner reached past eight");
                    anchors.clear();
                    require(!new SelectionTool().setPos1(pastEight), "First-point shortcut exceeded selection reach");
                });
            }

            world.getServer().runOnServer(s -> s.overworld().setBlock(wall, Blocks.STONE.defaultBlockState(), 2));
            context.waitFor(c -> c.level.getBlockState(wall).is(Blocks.STONE), 60);
            context.runOnClient(c -> {
                anchors.add(eyeLine);
                anchors.extend(eyeLine.above(2).east(2));
                c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atLowerCornerOf(eyeLine).add(.04, 0, .04));
            });
            var details = ConnectionScreenTest.binding(context, "key.atelier.details");
            for (String display : List.of("false", "true")) {
                context.runOnClient(c -> WindowProbe.selectionPreference(workspace, "throughBlocks", display));
                context.getInput().pressKey(details);
                context.runOnClient(c -> require(c.screen == null, "Through-wall display made the area interactive"));
                click(context, GLFW.GLFW_MOUSE_BUTTON_LEFT);
                context.waitFor(c -> !anchors.dragging(), 10);
                context.runOnClient(c -> {
                    require(anchors.size() == 2 && anchors.entries().getLast().from().equals(wall),
                            "Occluded selection took the wall click");
                    anchors.remove(1);
                });
            }

            world.getServer().runOnServer(s -> s.overworld().setBlock(wall, Blocks.AIR.defaultBlockState(), 2));
            context.waitFor(c -> c.level.isEmptyBlock(wall), 60);
            context.getInput().pressKey(details);
            context.waitFor(RegionTest::showingDetails, 20);
            context.runOnClient(c -> {
                c.screen.onClose();
                WindowProbe.selectionPreference(workspace, "hideRegions", "true");
            });
            context.getInput().pressKey(details);
            click(context, GLFW.GLFW_MOUSE_BUTTON_LEFT);
            context.runOnClient(c -> require(c.screen == null && anchors.size() == 1,
                    "Hidden selections allowed direct selection or details"));
            context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.atelier.manage"));
            context.waitForScreen(SelectionScreen.class);
            context.runOnClient(c -> {
                c.screen.onClose();
                WindowProbe.selectionPreference(workspace, "hideRegions", null);
                anchors.clear();
            });

            handleDrag(context, platform);
        } finally {
            context.runOnClient(c -> {
                c.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE).setBaseValue(normal);
                WindowProbe.selectionPreference(workspace, "throughBlocks", through);
                anchors.clear();
            });
            world.getServer().runOnServer(s -> {
                for (int i = 0; i < cells.size(); i++) {
                    s.overworld().setBlock(cells.get(i), before.get(i), 2);
                }

                s.getPlayerList().getPlayers().getFirst().teleportTo(origin.x, origin.y, origin.z);
            });
            context.waitFor(c -> c.player.position().distanceToSqr(origin) < .04, 50);
        }
    }

    private static boolean showingDetails(Minecraft client) {
        return client.screen != null && Component.translatable("atelier.details").equals(client.screen.getTitle());
    }

    private static void handleDrag(ClientGameTestContext context, BlockPos platform) {
        var anchors = AtelierClient.session().anchors();
        var corner = platform.above(6);
        int edited = context.computeOnClient(c -> {
            anchors.add(corner);
            anchors.extend(corner.offset(3, 3, 3));
            int id = anchors.lastId();
            anchors.add(corner.offset(2, 1, 1));
            anchors.extend(corner.offset(4, 4, 4));
            anchors.permission(anchors.entries().getLast(), Anchors.Permission.READ);
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atLowerCornerOf(corner).add(.04, 0, .04));
            return id;
        });
        context.getInput().holdMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
        try {
            context.waitFor(c -> anchors.editing() && anchors.sizing(), 15);
            context.runOnClient(c -> wheel(c, 1));
            context.waitFor(c -> anchors.find(edited).from().equals(corner.above()), 15);
        } finally {
            context.getInput().releaseMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
        }
        context.waitFor(c -> !anchors.dragging(), 15);
        context.runOnClient(c -> {
            var area = anchors.find(edited);
            var shared = corner.offset(2, 1, 1);
            var restriction = anchors.entries().getLast();
            require(area.from().equals(corner.above()) && area.to().equals(corner.offset(3, 3, 3))
                    && area.bounds().contains(shared) && restriction.bounds().contains(shared)
                    && anchors.permission(restriction) == Anchors.Permission.READ,
                    "Shrinking an overlap did not commit the shown corner");
            anchors.remove(1);
            c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atLowerCornerOf(area.from()).add(2, 0, .04));
        });
        context.getInput().holdMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
        try {
            context.waitFor(c -> anchors.editing() && !anchors.sizing(), 15);
            context.runOnClient(c -> require(!SelectionTool.wheel(1), "Plain move swallowed a useless wheel step"));
        } finally {
            context.getInput().releaseMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
        }
        context.waitFor(c -> !anchors.dragging(), 15);
    }

    private static void extendedReach(ClientGameTestContext context, TestSingleplayerContext world, int distance) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var first = new BlockPos(15, 81 + distance, 2);
        var second = first.east(6);
        world.getServer().runOnServer(s -> {
            for (var pos : List.of(first, second)) {
                s.overworld().setBlock(pos, Blocks.STONE.defaultBlockState(), 2);
            }
        });

        try {
            context.waitFor(c -> c.level.getBlockState(second).is(Blocks.STONE), 100);
            context.runOnClient(c -> look(c, first));
            context.waitTick();
            click(context, GLFW.GLFW_MOUSE_BUTTON_LEFT);
            context.runOnClient(c -> {
                require(anchors.size() == 0, "Game reach bypassed the eight-block selection limit");
                WindowProbe.selectionPreference(session.workspace(), "selectionReach", "0");
            });

            click(context, GLFW.GLFW_MOUSE_BUTTON_LEFT);
            context.waitFor(c -> anchors.size() == 1 && !anchors.dragging(), 15);
            context.runOnClient(c -> {
                require(anchors.entries().getFirst().from().equals(first), "Zero reach did not select a loaded block");
                look(c, second);
            });
            context.waitTick();
            click(context, GLFW.GLFW_MOUSE_BUTTON_RIGHT);
            context.runOnClient(c -> require(anchors.entries().getFirst().to().equals(second),
                    "Unlimited reach lost the second corner"));

            context.waitTicks(10);
            context.takeScreenshot("atelier-reach-" + distance);
            context.runOnClient(c -> anchors.clear());
            context.getInput().holdMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            try {
                context.waitFor(c -> anchors.dragging() && anchors.entries().getFirst().from().equals(second), 20);
                context.runOnClient(c -> look(c, first));
                context.waitFor(c -> anchors.dragging() && anchors.entries().getFirst().to().equals(first), 40);
            } finally {
                context.getInput().releaseMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            }
            context.waitFor(c -> !anchors.dragging(), 15);
            context.runOnClient(c -> {
                require(anchors.entries().getFirst().to().equals(first), "Unlimited drag did not commit on release");
                c.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atLowerCornerOf(first).add(.04, 0, .04));
                WindowProbe.selectionPreference(session.workspace(), "selectionReach", null);
            });

            var details = ConnectionScreenTest.binding(context, "key.atelier.details");
            context.getInput().pressKey(details);
            context.runOnClient(c -> require(c.screen == null, "Details reached farther than eight blocks"));
            context.getInput().holdMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            try {
                context.waitTick();
                context.runOnClient(c -> require(!anchors.dragging() && anchors.size() == 1,
                        "Handle reached farther than eight blocks"));
            } finally {
                context.getInput().releaseMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            }
            context.runOnClient(c -> WindowProbe.selectionPreference(session.workspace(), "selectionReach", "0"));
            context.getInput().pressKey(details);
            context.waitFor(RegionTest::showingDetails, 20);
            context.runOnClient(c -> c.screen.onClose());
            context.getInput().holdMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            try {
                context.waitFor(c -> anchors.editing() && anchors.sizing(), 15);
            } finally {
                context.getInput().releaseMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            }
            context.waitFor(c -> !anchors.dragging(), 15);
        } finally {
            context.runOnClient(c -> {
                anchors.clear();
                WindowProbe.selectionPreference(session.workspace(), "selectionReach", null);
            });
            world.getServer().runOnServer(s -> {
                for (var pos : List.of(first, second)) {
                    s.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                }
            });
            context.waitFor(c -> c.level.isEmptyBlock(second), 60);
        }
    }

    private static void click(ClientGameTestContext context, int button) {
        context.getInput().holdMouseFor(button, 1);
        context.waitTick();
    }

    private static void wheel(Minecraft c, double amount) {
        ((TestScrollInvoker) (Object) c.mouseHandler).atelier$scroll(c.getWindow().getWindow(), 0, amount);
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
            require(SelectionTool.cursorPreview(c) == null && !new SelectionTool().scroll(3),
                    "Air cursor or scroll active without Alt");
            BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
            require(a.size() == 0 && !a.dragging(), "Miss created an air selection");
        });

        context.runOnClient(c -> require(Arrays.stream(c.options.keyMappings)
                .noneMatch(k -> k.getName().equals("key.axiom_atelier.select")),
                "Standalone selection key was registered"));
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
                var air = SelectionTool.cursorPreview(c);
                require(air != null && c.level.isEmptyBlock(air), "Alt did not show air preview");

                boolean hidden = c.options.hideGui;
                c.options.hideGui = true;
                try {
                    require(SelectionTool.cursorPreview(c) == null, "Air cursor shown with hidden HUD");
                } finally {
                    c.options.hideGui = hidden;
                }

                var wheel = (TestScrollInvoker) (Object) c.mouseHandler;
                long window = c.getWindow().getWindow();
                int slot = c.player.getInventory().getSelectedSlot();
                wheel.atelier$scroll(window, 0, 40);
                var farther = SelectionTool.cursorPreview(c);
                require(farther != null && farther.distSqr(air) > 32 * 32, "Air target capped");
                wheel.atelier$scroll(window, 0, -40);
                require(air.equals(SelectionTool.cursorPreview(c)), "Air target scroll was not reversible");

                wheel.atelier$scroll(window, 0, 512);
                var outside = SelectionTool.cursorPreview(c);
                require(outside != null && !Anchors.selectable(outside), "Out-of-world air cursor was hidden");
                BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
                require(a.size() == 0, "Invalid air cursor created a region");
                wheel.atelier$scroll(window, 0, -512);
                require(air.equals(SelectionTool.cursorPreview(c)), "Out-of-world scroll was not reversible");

                wheel.atelier$scroll(window, 0, 3);
                var next = SelectionTool.cursorPreview(c);
                require(next != null && !air.equals(next), "Scroll did not move the air target");
                BuilderToolManager.callAction(UserAction.LEFT_MOUSE, null);
                require(a.size() == 1 && a.entries().getFirst().from().equals(next), "Axiom air click lost");
                wheel.atelier$scroll(window, 0, -3);
                require(air.equals(SelectionTool.cursorPreview(c))
                        && c.player.getInventory().getSelectedSlot() == slot, "Air wheel did not stay with the tool");
            });
        } finally {
            context.getInput().releaseKey(alt);
        }

        context.runOnClient(c -> {
            require(SelectionTool.cursorPreview(c) == null && !new SelectionTool().scroll(1),
                    "Alt release left air mode active");
            var origin = c.player.position();
            try {
                c.player.setPos(origin.x, c.level.getMaxY() + 2, origin.z);
                var outside = SelectionTool.cursorPreview(c);
                require(outside != null && !Anchors.selectable(outside), "Out-of-world cursor requires Alt");
            } finally {
                c.player.setPos(origin);
            }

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
            wheel(c, .75);
        });
        context.getInput().holdKey(alt);
        try {
            context.waitTicks(6);
            context.runOnClient(c -> {
                var target = SelectionTool.cursorPreview(c);
                require(target != null && a.dragging() && a.entries().getFirst().to().equals(target),
                        "Alt did not override a solid target");
                wheel(c, .5);
                require(target.equals(SelectionTool.cursorPreview(c)), "Sizing wheel remainder carried into Alt");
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
                require(a.size() == 1, "Ctrl+J changed the selection");
                var tool = new SelectionTool();
                boolean hidden = c.options.hideGui;
                c.options.hideGui = true;

                try {
                    tool.leftClick(null);
                    tool.rightClick(null);
                    require(!tool.scroll(1) && !tool.setPos1(c.player.blockPosition())
                            && !tool.setPos2(c.player.blockPosition()) && a.size() == 1, "Invisible scene edits");
                } finally {
                    c.options.hideGui = hidden;
                }

                a.remove(0);
            });
        } finally {
            context.getInput().releaseControl();
        }

        outOfBoundsRelease(context, alt);
        context.runOnClient(c -> {
            BuilderToolManager.setToolSlotActive(false, false);
            BuilderToolManager.setToolSlotSelected(0);
            a.clear();
        });
    }

    private static void outOfBoundsRelease(ClientGameTestContext context, int alt) {
        var anchors = AtelierClient.session().anchors();
        context.runOnClient(c -> c.player.lookAt(EntityAnchorArgument.Anchor.EYES,
                c.player.getEyePosition().add(0, 15, 0)));
        context.getInput().holdKey(alt);
        try {
            context.waitTick();
            context.runOnClient(c -> {
                var target = SelectionTool.cursorPreview(c);
                require(target != null && Anchors.selectable(target), "Missing initial Alt target");
                wheel(c, .5);
                require(target.equals(SelectionTool.cursorPreview(c)), "Released drag retained wheel remainder");
            });
            int depthChange = 0;
            try {
                context.getInput().holdMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
                try {
                    context.waitFor(c -> anchors.dragging() && anchors.airDrag(), 20);
                    context.runOnClient(c -> wheel(c, 2));
                    depthChange = 2;
                    context.waitFor(c -> !anchors.entries().getFirst().isPoint(), 15);
                    context.runOnClient(c -> wheel(c, 512));
                    depthChange += 512;
                    context.waitFor(c -> anchors.rejectedDrag() != null
                            && !Anchors.selectable(anchors.rejectedDrag().to()), 20);
                } finally {
                    context.getInput().releaseMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
                }
                context.waitFor(c -> !anchors.dragging(), 15);
                context.runOnClient(c -> require(anchors.size() == 0 && anchors.rejectedDrag() == null,
                        "Out-of-world release submitted a different location"));
            } finally {
                if (depthChange != 0) {
                    int restore = -depthChange;
                    context.runOnClient(c -> wheel(c, restore));
                }
            }
        } finally {
            context.getInput().releaseKey(alt);
        }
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
}
