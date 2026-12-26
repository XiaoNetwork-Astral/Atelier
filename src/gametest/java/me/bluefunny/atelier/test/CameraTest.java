package me.bluefunny.atelier.test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.imageio.ImageIO;

import com.moulberry.axiom.clipboard.Clipboard;
import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.mask.MaskManager;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.ToolManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import me.bluefunny.atelier.camera.RasterCamera;
import me.bluefunny.atelier.client.camera.WorldMesh;

final class CameraTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(CameraTest.class);
    private static final BlockBox BOUNDS = BlockBox.of(new BlockPos(10, 64, -3), new BlockPos(21, 82, 19));

    private CameraTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var states = world.getServer().computeOnServer(server -> {
            var level = server.overworld();
            Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
            for (var pos : BOUNDS) {
                var state = level.getBlockState(pos);
                if (!state.isAir()) {
                    blocks.put(pos.immutable(), state);
                }
            }

            return blocks;
        });
        context.runOnClient(client -> {
            var frame = new ChunkedBlockRegion();
            frame.addBlock(BlockPos.ZERO, Blocks.OAK_STAIRS.defaultBlockState());
            Clipboard.INSTANCE.setClipboard(frame, new Long2ObjectOpenHashMap<>(), List.of(), "Window frame", 0, false);
            Selection.setBufferWithHistory(new SelectionBuffer.AABB(RiverFixture.NORTH, RiverFixture.NORTH.east()));
        });
        var mesh = context.computeOnClient(client -> captureWithoutSideEffects(client, states));
        var view = new RasterCamera.View(30, 98, -4, 15.5, 76, 8, 43, 0, 640, 432);
        var image = mesh.render(view);
        context.runOnClient(client -> {
            client.player.setYRot(client.player.getYRot() + 65);
            ToolManager.setCurrentToolIndex((ToolManager.getCurrentToolIndex() + 1) % ToolManager.getTools().size());
            Selection.addAABB(RiverFixture.SOUTH, RiverFixture.SOUTH);
        });

        var again = context.computeOnClient(client -> captureWithoutSideEffects(client, states)).render(view);
        var first = image.getRGB(0, 0, 640, 432, null, 0, 640);
        if (!Arrays.equals(first, again.getRGB(0, 0, 640, 432, null, 0, 640))) {
            throw new AssertionError("Player movement changed the independent camera");
        }
        if (mesh.quadCount() < 100 || Arrays.stream(first).distinct().count() < 100) {
            throw new AssertionError("Missing scene geometry or texture");
        }

        long grassPixels = Arrays.stream(first).filter(pixel -> {
            int red = (pixel >>> 16) & 255;
            int green = (pixel >>> 8) & 255;
            int blue = pixel & 255;
            return green > 70 && green > red + 8 && green > blue + 8;
        }).count();
        if (grassPixels < 500) {
            throw new AssertionError("River banks are not recognizable: " + grassPixels + " lit grass pixels");
        }

        try {
            ImageIO.write(image, "png", Path.of("atelier-river.png").toFile());
        } catch (IOException e) {
            throw new AssertionError(e);
        }

        LOGGER.info("Atelier A6 rendered {} quads from the same viewpoint twice", mesh.quadCount());
    }

    private static WorldMesh captureWithoutSideEffects(Minecraft client, Map<BlockPos, BlockState> states) {
        var camera = client.getCameraEntity();
        var position = client.player.position();
        var yaw = client.player.getYRot();
        var clipboard = Clipboard.INSTANCE.getClipboard();
        var selection = AxiomBaseline.SelectionSnapshot.capture();
        var mask = MaskManager.getDestMask().getClass();
        int tool = ToolManager.getCurrentToolIndex();
        var mesh = WorldMesh.capture(client.level, states);
        if (camera != client.getCameraEntity() || !position.equals(client.player.position())
                || yaw != client.player.getYRot()
                || clipboard == null || clipboard != Clipboard.INSTANCE.getClipboard()
                || !selection.equals(AxiomBaseline.SelectionSnapshot.capture())
                || mask != MaskManager.getDestMask().getClass() || tool != ToolManager.getCurrentToolIndex()) {
            throw new AssertionError("Camera capture replaced client state");
        }

        return mesh;
    }
}
