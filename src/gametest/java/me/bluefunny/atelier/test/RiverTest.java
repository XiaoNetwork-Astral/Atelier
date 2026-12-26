package me.bluefunny.atelier.test;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.screen.AxiomIntroductionScreen;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.ArchiveTest;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.client.EditorWriteTest;
import me.bluefunny.atelier.client.NativeToolTest;
import me.bluefunny.atelier.client.StageTest;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.server.AccessTest;
import me.bluefunny.atelier.server.ConnectionShapeTest;
import me.bluefunny.atelier.server.PermissionTest;
import me.bluefunny.atelier.server.RewindTest;
import me.bluefunny.atelier.server.StopReceiptTest;

public final class RiverTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(RiverTest.class);

    @Override
    public void runTest(ClientGameTestContext context) {
        context.runOnClient(client -> {
            ConnectionScreenTest.prepare();
            long handle = client.getWindow().getWindow();
            if (GLFW.glfwGetWindowAttrib(handle, GLFW.GLFW_VISIBLE) != GLFW.GLFW_FALSE) {
                throw new AssertionError("Game tests must not expose a foreground window");
            }
        });

        LOGGER.info("Atelier test window is hidden");
        int port = Integer.getInteger("atelier.test.peerPort", 0);
        if (port != 0) {
            PeerClient.join(context, port);
            return;
        }
        if (Boolean.getBoolean("atelier.test.peer")) {
            DedicatedTest.run(context);
            return;
        }

        var builder = context.worldBuilder().adjustSettings(settings -> {
            settings.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
            settings.setAllowCommands(true);
        });
        String workflow = System.getProperty("atelier.test.workflow", "");
        boolean dedicatedOnly = workflow.equals("dedicated");
        if (dedicatedOnly && !Boolean.getBoolean("atelier.test.dedicated")) {
            throw new IllegalArgumentException("Dedicated workflow requires the isolated server EULA");
        }

        TestWorldSave save;
        try (var world = builder.create()) {
            save = world.getWorldSave();
            world.getServer().runOnServer(server -> {
                RiverFixture.reset(server.overworld(), false);
                var player = server.getPlayerList().getPlayers().getFirst();
                player.teleportTo(15.5, 80, -1.5);
            });
            context.waitFor(client -> client.level.getBlockState(RiverFixture.PROTECTED).is(Blocks.GOLD_BLOCK), 200);
            awaitAxiom(context, world.getServer());
            // Fresh test profiles see the Axiom tutorial after the permission handshake.
            context.waitTicks(5);
            if (!Boolean.getBoolean("atelier.test.probe") && System.getProperty("atelier.test.codex") == null
                    && System.getProperty("atelier.test.creative") == null
                    && !Boolean.getBoolean("atelier.test.liveResume")) {
                boolean shown = context.computeOnClient(client -> client.screen instanceof AxiomIntroductionScreen);
                LOGGER.info("Atelier Axiom introduction already on screen: {}", shown);
                ConnectionScreenTest.introduction(context);
            } else {
                context.runOnClient(client -> {
                    if (client.screen instanceof AxiomIntroductionScreen tutorial) {
                        tutorial.onClose();
                    }
                });
            }
            // A resource reload started by the introduction can keep the integrated server paused.
            context.waitFor(client -> client.getOverlay() == null && !client.isPaused(), 160);
            if (workflow.equals("codex-child")) {
                CodexGameTest.run(context);
                return;
            }
            if (workflow.equals("editor") || workflow.startsWith("editor:")) {
                EditorWriteTest.run(context, world.getServer(), workflow);
                return;
            }
            if (!workflow.isEmpty() && !workflow.equals("resume") && !dedicatedOnly) {
                context.runOnClient(AnchorsTest::run);
                ConnectionScreenTest.run(context);
                checkRiver(context, world);

                switch (workflow) {
                    case "placement" -> placement(context, world);
                    case "large" -> LargeBuildTest.run(context, world);
                    case "provider" -> ProviderTest.run(context, world);
                    default -> WorkflowTest.run(context, world);
                }

                LOGGER.info("Atelier workflow test passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.native")) {
                NativeToolTest.run(context, world.getServer());
                LOGGER.info("Atelier native tool isolation passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.archive")) {
                ArchiveTest.run(context, world.getServer());
                LOGGER.info("Atelier native blueprint and schematic exchange passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.mega")) {
                MegaTest.run(context, world);
                LOGGER.info("Atelier million-cell design checks passed");
                return;
            }

            if (Boolean.getBoolean("atelier.test.windows")) {
                WindowTest.run(context, world);
                LOGGER.info("Atelier streaming projection and visibility checks passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.batches")) {
                BatchTest.run(context, world);
                ConnectionShapeTest.run(context, world);
                LOGGER.info("Atelier linked and chunk-local batches passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.stages")) {
                StageTest.run(context, world.getServer());
                LOGGER.info("Atelier stage and permission checks passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.access")) {
                world.getServer().runOnServer(server -> PermissionTest.run(
                        server.getPlayerList().getPlayers().getFirst()));
                world.getServer().runOnServer(server -> AccessTest.run(
                        server.getPlayerList().getPlayers().getFirst()));
                world.getServer().runOnServer(server -> StopReceiptTest.run(
                        server.getPlayerList().getPlayers().getFirst()));
                RewindTest.run(context, world);
                ChannelTest.stopBoundary(context);
                ScratchTest.revokeAccess(context, world.getServer());
                LOGGER.info("Atelier access checks passed");
                return;
            }

            if (Boolean.getBoolean("atelier.test.nbt")) {
                NbtTest.run(context, world);
                return;
            }
            if (Boolean.getBoolean("atelier.test.scratch")) {
                ScratchTest.run(context, world);
                return;
            }
            if (Boolean.getBoolean("atelier.test.materialize")) {
                PreviewTest.materialize(context, world.getServer());
                return;
            }
            if (Boolean.getBoolean("atelier.test.integrations")) {
                context.runOnClient(AnchorsTest::run);
                world.getServer().runOnServer(server -> SurveyTest.run(server.overworld()));
                ChannelTest.run(context, world.getServer());
                ConversationTest.conflicts(context, world.getServer());
                context.waitFor(client -> AtelierClient.session().link().idle(), 60);
                LOGGER.info("Atelier isolated selections, surveys, Channel and ordinary MCP passed");
                return;
            }

            if (Boolean.getBoolean("atelier.test.probe")) {
                ChannelTest.external(context);
                context.waitFor(client -> AtelierClient.session().link().idle(), 60);
                return;
            }
            if (System.getProperty("atelier.test.codex") != null) {
                CodexGameTest.run(context);
                context.waitFor(client -> AtelierClient.session().link().idle(), 60);
                return;
            }
            if (System.getProperty("atelier.test.creative") != null) {
                CreativeTest.prepare(context, world.getServer());
                if (!CreativeTest.requiresReopen()) {
                    return;
                }
            } else if (Boolean.getBoolean("atelier.test.liveResume")) {
                LiveResumeTest.prepare(context, world.getServer());
            } else {
                if (Boolean.getBoolean("atelier.test.conversations")) {
                    ConversationTest.run(context, world.getServer());
                } else if (Boolean.getBoolean("atelier.test.regions")) {
                    context.runOnClient(AnchorsTest::run);
                    ConnectionScreenTest.run(context);
                    RegionTest.run(context, world);
                    LOGGER.info("Atelier region and window tests passed");
                    return;
                } else {
                    if (dedicatedOnly) {
                        ConnectionScreenTest.run(context);
                        WorkflowTest.run(context, world);
                    } else if (workflow.equals("resume")) {
                        ConnectionScreenTest.run(context);
                        BrushTest.run(context, world);
                        ResumeTest.prepare(context, world.getServer());
                    } else {
                        integrated(context, world);
                    }
                }
            }

            context.waitFor(client -> AtelierClient.session().link().idle(), 60);
        }
        if (dedicatedOnly) {
            DedicatedTest.run(context);
            LOGGER.info("Atelier cross-world dedicated server workflow passed");
            return;
        }

        try (var reopened = save.open()) {
            awaitAxiom(context, reopened.getServer());
            if (System.getProperty("atelier.test.creative") != null) {
                CreativeTest.resume(context, reopened.getServer());
            } else if (Boolean.getBoolean("atelier.test.liveResume")) {
                LiveResumeTest.run(context, reopened.getServer());
            } else if (Boolean.getBoolean("atelier.test.conversations")) {
                ConversationTest.restored(context);
                LOGGER.info("Atelier concurrent session and selection restore tests passed");
            } else {
                ResumeTest.resume(context, reopened.getServer());
            }

            context.waitFor(client -> AtelierClient.session().link().idle(), 60);
        }
        if (Boolean.getBoolean("atelier.test.dedicated")) {
            DedicatedTest.run(context);
        }

        LOGGER.info("Atelier river test passed");
    }

    private static void integrated(ClientGameTestContext context, TestSingleplayerContext world) {
        context.runOnClient(AnchorsTest::run);
        ConnectionScreenTest.run(context);
        checkRiver(context, world);
        world.getServer().runOnServer(server -> {
            SurveyTest.run(server.overworld());
            SceneDataTest.run(server.getPlayerList().getPlayers().getFirst());
            StampTest.run(server.getPlayerList().getPlayers().getFirst());
            LinksTest.run(server.getPlayerList().getPlayers().getFirst());
            StructuresTest.run(server.getPlayerList().getPlayers().getFirst());
            TerrainTest.run(server.getPlayerList().getPlayers().getFirst());
            RevisionTest.run(server.overworld());
        });

        AxiomBaseline.run(context, world);
        NativeEditTest.run(context, world);
        RemoteSurveyTest.run(context, world);
        HistoryTest.run(context, world);
        CameraTest.run(context, world);
        if (Boolean.getBoolean("atelier.test.profile")) {
            CameraProfile.run(context, world.getServer());
        }

        WorkflowTest.run(context, world);
        placement(context, world);
        ResumeTest.prepare(context, world.getServer());
    }

    private static void placement(ClientGameTestContext context, TestSingleplayerContext world) {
        ChannelTest.run(context, world.getServer());
        context.runOnClient(client -> NativeShapeTest.run());
        BrushTest.run(context, world);
        LargeBuildTest.run(context, world);
        ProviderTest.run(context, world);
    }

    static void awaitAxiom(ClientGameTestContext context, TestServerContext serverContext) {
        for (int i = 0; i < 120; i++) {
            if (serverContext.computeOnServer(server -> !server.getPlayerList().getPlayers().isEmpty()
                    && NativeBatch.canBuild(server.getPlayerList().getPlayers().getFirst()))) {
                LOGGER.info("Atelier test player ready after {} ticks", i);
                return;
            }

            context.waitTick();
        }
        serverContext.runOnServer(server -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            throw new AssertionError("Axiom unavailable: creative=" + player.isCreative()
                    + ", active=" + AxiomServer.canUseAxiom(player)
                    + ", build=" + AxiomServer.hasPermission(player, AxiomPermission.BUILD_SECTION));
        });
    }

    private static void checkRiver(ClientGameTestContext context, TestSingleplayerContext world) {
        world.getServer().runOnServer(server -> checkTerrain(server.overworld()));
        context.runOnClient(client -> checkTerrain(client.level));
    }

    private static void checkTerrain(Level level) {
        if (!level.getBlockState(RiverFixture.NORTH).is(Blocks.GRASS_BLOCK)
                || !level.getBlockState(RiverFixture.SOUTH).is(Blocks.GRASS_BLOCK)
                || !level.getBlockState(new BlockPos(15, 72, 8)).is(Blocks.WATER)
                || level.getBlockState(RiverFixture.WEST) != RiverFixture.TARGET
                || !level.getBlockState(RiverFixture.EAST).isAir()
                || !level.getBlockState(RiverFixture.PROTECTED).is(Blocks.GOLD_BLOCK)) {
            throw new AssertionError("Unexpected river, bank or marker at chunk border");
        }

        for (var pos : BlockBox.of(new BlockPos(13, 65, -2), new BlockPos(17, 67, 18))) {
            if (!level.getBlockState(pos).isAir()) {
                throw new AssertionError("Tunnel obstructed at " + pos);
            }
        }
    }
}
