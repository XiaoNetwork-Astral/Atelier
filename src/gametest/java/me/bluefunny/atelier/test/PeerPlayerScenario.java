package me.bluefunny.atelier.test;

import static me.bluefunny.atelier.test.PeerTest.require;

import java.util.HashMap;
import java.util.Map;

import com.google.gson.JsonArray;
import com.moulberry.axiom.clipboard.Clipboard;
import com.moulberry.axiom.clipboard.ClipboardObject;
import com.moulberry.axiom.clipboard.Placement;
import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.editor.EditorWindowType;
import com.moulberry.axiom.mask.MaskContext;
import com.moulberry.axiom.mask.MaskElement;
import com.moulberry.axiom.mask.MaskManager;
import com.moulberry.axiom.mask.elements.CoordMaskElement;
import com.moulberry.axiom.tools.ToolManager;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.AtelierClient;

/** Runs a native copy and paste on one client while the other stamps through MCP. */
final class PeerPlayerScenario {
    private static final BlockPos SOURCE = new BlockPos(10, 108, 6);
    private static final BlockPos PASTE = new BlockPos(10, 108, 10);
    private static final BlockPos SELECTION = new BlockPos(10, 108, 12);
    private static final BlockState FRAME = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING,
            Direction.EAST);
    private static final BlockState GLASS = Blocks.TINTED_GLASS.defaultBlockState();

    private PeerPlayerScenario() {
    }

    static void run(ClientGameTestContext context, TestDedicatedServerContext server, StdioClient owner,
            StdioClient peer) {
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(SOURCE, FRAME, 2);
            level.setBlock(SOURCE.east(), GLASS, 2);
        });
        context.waitFor(client -> client.level.getBlockState(SOURCE).equals(FRAME)
                && client.level.getBlockState(SOURCE.east()).equals(GLASS), 200);
        var previousClipboard = context.computeOnClient(client -> {
            var clipboard = Clipboard.INSTANCE.getClipboard();
            Selection.setBufferWithHistory(new SelectionBuffer.AABB(SOURCE, SOURCE.east()));
            Selection.callCopy(false, false);
            return clipboard;
        });

        context.waitFor(client -> Clipboard.INSTANCE.getClipboard() != null
                && Clipboard.INSTANCE.getClipboard() != previousClipboard, 200);
        var clip = context.computeOnClient(client -> {
            var copied = Clipboard.INSTANCE.getClipboard();
            requireFrame(copied);
            return copied;
        });

        PeerTest.claim(peer, PeerClient.STAMP);
        var stamp = peer.call("stamp", """
                {"source":{"from":[10,108,6],"to":[11,108,6]},"at":[3,108,34],
                 "options":{"count":8,"step":[0,0,2],"pace":1,"interval":35}}
                """);
        String id = stamp.get("action").getAsString();
        require(stamp.get("planned").getAsInt() == 16, "Unexpected stamp plan: " + stamp);
        PeerTest.commitPeer(peer);
        PeerTest.awaitProgress(context, peer, id, 16);
        String before = capture(owner);
        String ownerName = context.computeOnClient(client -> client.player.getScoreboardName());
        server.runOnServer(game -> game.getPlayerList().getPlayerByName(ownerName).teleportTo(13.5, 80, -1.5));
        context.waitFor(client -> Math.abs(client.player.getX() - 13.5) < 0.1, 100);

        var session = AtelierClient.session();
        String privateMessage = "Owner window frame instruction";
        var originalTool = context.computeOnClient(client -> {
            Selection.setBufferWithHistory(new SelectionBuffer.AABB(SELECTION, SELECTION.east()));
            session.anchors().clear();
            session.anchors().add(SELECTION);
            session.send(privateMessage);
            client.player.setYRot(client.player.getYRot() + 55);
            int tool = ToolManager.getCurrentToolIndex();
            ToolManager.setCurrentToolIndex((tool + 1) % ToolManager.getTools().size());
            return tool;
        });

        var peerContext = peer.raw("context", "{}");
        var ownerContext = owner.raw("context", "{}");
        require(!peerContext.toString().contains(privateMessage) && ownerContext.toString().contains(privateMessage),
                "An instruction did not stay within the originating player's MCP session");
        var peerPoints = StdioClient.read(peerContext, 0).getAsJsonArray("points");
        require(peerPoints.size() == PeerClient.AREAS.size()
                && PeerClient.AREAS.stream().allMatch(box -> PeerTest.region(peerPoints, box.min()) > 0),
                "Other player's selections leaked into the peer's context");
        requireAnchor(StdioClient.read(ownerContext, 0).getAsJsonArray("points"), SELECTION);

        var selection = context.computeOnClient(client -> AxiomBaseline.SelectionSnapshot.capture());
        var camera = context.computeOnClient(client -> client.getCameraEntity());
        var heading = context.computeOnClient(client -> client.player.getYRot());
        var tool = context.computeOnClient(client -> ToolManager.getCurrentToolIndex());
        require(selection.min().equals(SELECTION) && selection.max().equals(SELECTION.east()) && tool != originalTool,
                "The player did not change their Axiom selection and brush");
        require(before.equals(capture(owner)), "The player's turn changed the independent camera image");
        context.runOnClient(client -> {
            require(camera == client.player && camera == client.getCameraEntity() && heading == client.player.getYRot()
                    && tool == ToolManager.getCurrentToolIndex()
                    && selection.equals(AxiomBaseline.SelectionSnapshot.capture())
                    && clip == Clipboard.INSTANCE.getClipboard(),
                    "Atelier capture changed the player camera, heading, Axiom selection, brush or clipboard");
            requireFrame(clip);
            var placement = Placement.INSTANCE;
            var region = clip.blockRegion();
            var center = PASTE.offset(region.center().subtract(region.min()));
            placement.startPlacement(center, region, clip.blockEntities(), clip.entities(), clip.containsAir(),
                    clip.placementDescription());
            require(placement.isPlacing(), "Axiom did not start placement from the original clipboard");

            boolean appliedMask = placement.applyToolMask;
            try {
                placement.applyToolMask = false;
                placement.pastePlacement();
            } finally {
                placement.applyToolMask = appliedMask;
            }
        });
        context.waitFor(client -> client.level.getBlockState(PASTE).equals(FRAME)
                && client.level.getBlockState(PASTE.east()).equals(GLASS), 200);
        PeerTest.awaitProgress(context, peer, id, 16);
        checkMask(context, owner);
        PeerTest.awaitProgress(context, peer, id, 16);
        PeerTest.await(context, peer, id, 16, 0);
        server.runOnServer(game -> {
            var level = game.overworld();
            require(game.getPlayerList().getPlayers().size() == 2, "Atelier added a player to the world");
            require(level.getBlockState(PASTE).equals(FRAME) && level.getBlockState(PASTE.east()).equals(GLASS),
                    "Axiom did not paste the original frame, glass and orientation");

            for (int z = 34; z <= 48; z += 2) {
                require(level.getBlockState(new BlockPos(3, 108, z)).equals(FRAME)
                        && level.getBlockState(new BlockPos(4, 108, z)).equals(GLASS),
                        "The independent Atelier stamp differs at z=" + z);
            }
        });
    }

    private static void checkMask(ClientGameTestContext context, StdioClient owner) {
        context.runOnClient(client -> EditorUI.enable());
        context.waitFor(client -> EditorUI.isActive(), 100);
        boolean wasOpen = context.computeOnClient(client -> EditorWindowType.TOOL_MASKS.isOpen());
        int previousMode = context.computeOnClient(client -> MaskManager.mode[0]);
        try {
            context.runOnClient(client -> {
                EditorWindowType.TOOL_MASKS.setOpen(true);
                MaskManager.mode[0] = 0;
                MaskManager.setConfiguredMask(new CoordMaskElement(Direction.Axis.X, PASTE.getX(), MaskElement.EQ),
                        false, false);
                requireMask(client.level);
            });

            capture(owner);
            context.runOnClient(client -> requireMask(client.level));
        } finally {
            context.runOnClient(client -> {
                MaskManager.setConfiguredMask(null, false, false);
                MaskManager.mode[0] = previousMode;
                EditorWindowType.TOOL_MASKS.setOpen(wasOpen);
                EditorUI.disable();
            });

            context.waitFor(client -> client.player.isCreative(), 100);
        }
    }

    private static void requireMask(Level level) {
        var mask = MaskManager.getDestMaskWithoutDefaultSelection();
        var probe = new MaskContext(level);
        probe.setPosition(PASTE.getX(), PASTE.getY(), PASTE.getZ());
        require(mask.test(probe), "The brush mask rejected its configured coordinate");
        probe.setPosition(PASTE.getX() + 1, PASTE.getY(), PASTE.getZ());
        require(!mask.test(probe), "The brush mask accepted its excluded coordinate");
    }

    private static String capture(StdioClient client) {
        var shot = client.raw("capture", """
                {"from":[10,108,6],"to":[11,108,6],
                 "options":{"eye":[14,112,1],"target":[11,108.5,6.5],"width":160,"height":112,"quality":"draft"}}
                """);
        require(!shot.has("isError") && shot.getAsJsonArray("content").size() == 2, "Camera capture failed: " + shot);
        var image = shot.getAsJsonArray("content").get(1).getAsJsonObject();
        String data = image.get("data").getAsString();
        require("image/png".equals(image.get("mimeType").getAsString()) && data.length() > 300,
                "Missing camera image");
        return data;
    }

    private static void requireAnchor(JsonArray points, BlockPos expected) {
        String coordinate = "[" + expected.getX() + "," + expected.getY() + "," + expected.getZ() + "]";
        require(points.size() == 1 && coordinate.equals(points.get(0).getAsJsonObject().get("from").toString()),
                "An MCP session read another player's anchor: " + points);
    }

    private static void requireFrame(ClipboardObject clipboard) {
        Map<BlockPos, BlockState> cells = new HashMap<>();
        var min = clipboard.blockRegion().min();
        clipboard.blockRegion().forEachEntry((x, y, z, state) -> cells.put(new BlockPos(x, y, z).subtract(min), state));
        require(cells.equals(Map.of(BlockPos.ZERO, FRAME, BlockPos.ZERO.east(), GLASS)),
                "Axiom's native copy did not preserve the frame contents: " + cells);
    }
}
