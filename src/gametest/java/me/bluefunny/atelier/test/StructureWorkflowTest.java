package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

import com.google.gson.JsonElement;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import me.bluefunny.atelier.AtelierPaths;

/** Exercises a local structure file across distinct singleplayer and dedicated worlds. */
final class StructureWorkflowTest {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(StructureWorkflowTest.class);
    private static final String NAME = "workflow_" + UUID.randomUUID().toString().substring(0, 8);
    private static final String DISTRICT = "district_" + UUID.randomUUID().toString().substring(0, 8);
    private static final BlockPos SOURCE = new BlockPos(10, 116, 2);
    private static final BlockPos TARGET = new BlockPos(10, 116, 6);
    private static final BlockPos DISTRICT_ORIGIN = new BlockPos(32, 140, 32);
    private static final BlockPos AIR_MARKER = DISTRICT_ORIGIN.offset(0, 15, 0);
    private static final BlockState[] MATERIALS = {
            Blocks.STONE_BRICKS.defaultBlockState(), Blocks.MOSSY_STONE_BRICKS.defaultBlockState(),
            Blocks.CRACKED_STONE_BRICKS.defaultBlockState(), Blocks.BRICKS.defaultBlockState(),
            Blocks.OAK_PLANKS.defaultBlockState(), Blocks.SPRUCE_PLANKS.defaultBlockState(),
            Blocks.BIRCH_PLANKS.defaultBlockState(), Blocks.JUNGLE_PLANKS.defaultBlockState(),
            Blocks.ACACIA_PLANKS.defaultBlockState(), Blocks.DARK_OAK_PLANKS.defaultBlockState(),
            Blocks.COBBLESTONE.defaultBlockState(), Blocks.MOSSY_COBBLESTONE.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState(), Blocks.DIORITE.defaultBlockState(),
            Blocks.GRANITE.defaultBlockState(), Blocks.TUFF.defaultBlockState()
    };

    private StructureWorkflowTest() {
    }

    static void exportArea(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        Path path = path(context);
        require(Files.notExists(path), "Structure fixture file must not already exist");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(SOURCE).isAir() && level.getBlockState(SOURCE.east()).isAir(),
                    "Structure source must be empty");
            level.setBlock(SOURCE, Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST),
                    2);
            level.setBlock(SOURCE.east(), Blocks.CHEST.defaultBlockState(), 2);
            ((ChestBlockEntity) level.getBlockEntity(SOURCE.east())).setItem(0, new ItemStack(Items.DIAMOND, 3));
        });
        try {
            String args = """
                    {"op":"export","name":"%s","from":[10,116,2],"to":[11,116,2],
                     "options":{"contents":true}}
                    """.formatted(NAME);
            var preview = mcp.call("structure", """
                    {"op":"export","name":"%s","from":[10,116,2],"to":[11,116,2],
                     "options":{"preview":true}}
                    """.formatted(NAME));
            noData(preview);
            require(preview.getAsJsonObject().get("preview").getAsBoolean() && Files.notExists(path),
                    "Preview must not write a structure file");
            var result = mcp.call("structure", args);
            noData(result);
            require(Files.isRegularFile(path), "Structure export did not create the local file");
            byte[] original = read(path);
            server.runOnServer(game -> {
                try {
                    var nbt = NbtIo.readCompressed(path, NbtAccounter.create(16 * 1024 * 1024));
                    var template = new StructureTemplate();
                    template.load(game.overworld().registryAccess().lookupOrThrow(Registries.BLOCK), nbt);
                    require(template.getSize().getX() == 2 && template.getSize().getY() == 1
                            && template.getSize().getZ() == 1, "Vanilla template dimensions differ");
                    require(nbt.getListOrEmpty("blocks").size() == 2, "Vanilla template block list differs");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            var duplicate = mcp.raw("structure", args);
            require(duplicate.has("isError") && duplicate.get("isError").getAsBoolean(),
                    "Export unexpectedly overwrote an existing file");
            noData(duplicate);
            require(Arrays.equals(original, read(path)), "Rejected overwrite changed structure file");
            var traversal = mcp.raw("structure", """
                    {"op":"export","name":"../escape","from":[10,116,2],"to":[11,116,2]}
                    """);
            require(traversal.has("isError") && traversal.get("isError").getAsBoolean(),
                    "Structure path traversal was accepted");
        } finally {
            server.runOnServer(game -> {
                if (game.overworld().getBlockEntity(SOURCE.east()) instanceof ChestBlockEntity chest) {
                    chest.clearContent();
                }
                game.overworld().setBlock(SOURCE, Blocks.AIR.defaultBlockState(), 2);
                game.overworld().setBlock(SOURCE.east(), Blocks.AIR.defaultBlockState(), 2);
            });
        }
        exportDistrict(context, server, mcp);
    }

    static void importArea(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        Path path = path(context);
        require(Files.isRegularFile(path), "Singleplayer structure file is unavailable to the dedicated client");
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(TARGET).isAir() && level.getBlockState(TARGET.east()).isAir(),
                    "Structure destination must be empty");
        });
        try {
            var result = mcp.call("structure", """
                    {"op":"import","name":"%s","at":[10,116,6],"options":{"contents":true}}
                    """.formatted(NAME));
            noData(result);
            String id = result.get("action").getAsString();
            await(context, mcp, id, 2);
            parameters(mcp, id);
            server.runOnServer(game -> {
                var level = game.overworld();
                var state = level.getBlockState(TARGET);
                require(state.is(Blocks.OAK_STAIRS) && state.getValue(StairBlock.FACING) == Direction.EAST,
                        "Imported stair orientation differs");
                require(level.getBlockState(TARGET.east()).is(Blocks.CHEST), "Imported chest is missing");
                var entity = level.getBlockEntity(TARGET.east());
                require(entity instanceof ChestBlockEntity, "Imported chest entity is missing");
                var item = ((ChestBlockEntity) entity).getItem(0);
                require(item.is(Items.DIAMOND) && item.getCount() == 3, "Imported chest contents differ");
            });
            var inverse = mcp.call("action", """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            noData(inverse);
            await(context, mcp, inverse.get("action").getAsString(), 2);
            server.runOnServer(game -> require(game.overworld().getBlockState(TARGET).isAir()
                    && game.overworld().getBlockState(TARGET.east()).isAir(), "Undo did not restore destination"));
        } finally {
            server.runOnServer(game -> {
                if (game.overworld().getBlockEntity(TARGET.east()) instanceof ChestBlockEntity chest) {
                    chest.clearContent();
                }
                game.overworld().setBlock(TARGET, Blocks.AIR.defaultBlockState(), 2);
                game.overworld().setBlock(TARGET.east(), Blocks.AIR.defaultBlockState(), 2);
            });
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        importDistrict(context, server, mcp);
    }

    private static void exportDistrict(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        Path file = path(context, DISTRICT);
        require(Files.notExists(file), "District fixture file must not already exist");
        server.runOnServer(game -> {
            var level = game.overworld();
            for (int x = 0; x < 32; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 32; z++) {
                        var pos = DISTRICT_ORIGIN.offset(x, y, z);
                        require(level.getBlockState(pos).isAir(), "District source must be empty: " + pos);
                    }
                }
            }
            require(level.getBlockState(new BlockPos(66, 140, 32)).isAir(), "Independent build must start empty");
            for (int x = 0; x < 32; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 32; z++) {
                        var state = districtState(x, y, z);
                        if (!state.isAir()) {
                            level.setBlock(DISTRICT_ORIGIN.offset(x, y, z), state, 2);
                        }
                    }
                }
            }
        });
        try {
            String args = """
                    {"op":"export","name":"%s","from":[32,140,32],"to":[63,155,63]}
                    """.formatted(DISTRICT);
            var result = mcp.call("structure", args);
            noData(result);
            byte[] original = read(file);
            require(original.length >= 32_768, "District export did not exercise a large compressed payload: "
                    + original.length);
            var duplicate = mcp.raw("structure", args);
            require(duplicate.has("isError") && duplicate.get("isError").getAsBoolean(),
                    "District export overwrote an existing file");
            require(Arrays.equals(original, read(file)), "District overwrite rejection changed the file");
            var independent = mcp.call("build", """
                    {"parts":[{"from":[66,140,32],"block":"gold_block"}],"options":{"pace":2048}}
                    """);
            String id = independent.get("action").getAsString();
            await(context, mcp, id, 1);
            server.runOnServer(game -> require(game.overworld().getBlockState(new BlockPos(66, 140, 32))
                    .is(Blocks.GOLD_BLOCK), "Unrelated area could not continue construction"));
            var inverse = mcp.call("action", """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            await(context, mcp, inverse.get("action").getAsString(), 1);
        } finally {
            clearDistrict(server);
            server.runOnServer(game -> game.overworld().setBlock(new BlockPos(66, 140, 32),
                    Blocks.AIR.defaultBlockState(), 2));
        }
    }

    private static void importDistrict(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        Path file = path(context, DISTRICT);
        require(Files.isRegularFile(file), "District file is unavailable to the dedicated client");
        server.runOnServer(game -> {
            var level = game.overworld();
            for (int x = 0; x < 32; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 32; z++) {
                        var pos = DISTRICT_ORIGIN.offset(x, y, z);
                        require(level.getBlockState(pos).isAir(), "District target must be empty: " + pos);
                    }
                }
            }
            level.setBlock(AIR_MARKER, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
        });
        try {
            long start = System.nanoTime();
            var result = mcp.call("structure", """
                    {"op":"import","name":"%s","at":[32,140,32],"options":{"pace":2048}}
                    """.formatted(DISTRICT));
            noData(result);
            String id = result.get("action").getAsString();
            int expected = 0;
            for (int x = 0; x < 32; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 32; z++) {
                        if (!districtState(x, y, z).isAir()) {
                            expected++;
                        }
                    }
                }
            }
            require(expected > 0 && expected < 32 * 16 * 32, "District must contain both blocks and air");
            await(context, mcp, id, expected);
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            parameters(mcp, id);
            server.runOnServer(game -> {
                var level = game.overworld();
                for (int x = 0; x < 32; x++) {
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 32; z++) {
                            var pos = DISTRICT_ORIGIN.offset(x, y, z);
                            var expectedState = pos.equals(AIR_MARKER)
                                    ? Blocks.GOLD_BLOCK.defaultBlockState()
                                    : districtState(x, y, z);
                            require(level.getBlockState(pos) == expectedState, "District mismatch at " + pos);
                        }
                    }
                }
            });
            LOGGER.info("Atelier F verified all 16384 district cells, {} writes, {} compressed bytes in {} ms",
                    expected, read(file).length, elapsed);
        } finally {
            clearDistrict(server);
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static BlockState districtState(int x, int y, int z) {
        int dx = x % 8;
        int dz = z % 8;
        boolean footprint = dx >= 1 && dx <= 6 && dz >= 1 && dz <= 6;
        if (footprint && y == 0 || footprint && y <= 5 && y > 0
                && (dx == 1 || dx == 6 || dz == 1 || dz == 6)) {
            int hash = x * 73856093 ^ y * 19349663 ^ z * 83492791;
            return MATERIALS[(hash ^ hash >>> 16) & 15];
        }
        if (footprint && y == 6) {
            return Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING,
                    dx <= 3 ? Direction.EAST : Direction.WEST);
        }
        return Blocks.AIR.defaultBlockState();
    }

    private static void clearDistrict(TestServerContext server) {
        server.runOnServer(game -> {
            var level = game.overworld();
            for (int x = 0; x < 32; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 32; z++) {
                        var pos = DISTRICT_ORIGIN.offset(x, y, z);
                        if (!level.getBlockState(pos).isAir()) {
                            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                        }
                    }
                }
            }
        });
    }

    private static void parameters(StdioClient mcp, String id) {
        noData(mcp.call("action", """
                {"op":"parameters","action":"%s"}
                """.formatted(id)));
    }

    private static void await(ClientGameTestContext context, StdioClient mcp, String id, int expected) {
        for (int attempt = 0; attempt < 300; attempt++) {
            var status = mcp.call("action", """
                    {"op":"status","action":"%s"}
                    """.formatted(id));
            noData(status);
            String phase = status.get("phase").getAsString();
            if (!phase.equals("running") && !phase.equals("queued")) {
                require(phase.equals("complete") && status.get("changed").getAsInt() == expected
                        && status.get("unconfirmed").getAsInt() == 0, "Structure action failed: " + status);
                return;
            }
            context.waitTicks(2);
        }
        throw new AssertionError("Structure action timed out: " + id);
    }

    private static Path path(ClientGameTestContext context) {
        return path(context, NAME);
    }

    private static Path path(ClientGameTestContext context, String name) {
        return context.computeOnClient(client -> AtelierPaths.directory(client.gameDirectory.toPath())
                .resolve("structures").resolve(name + ".nbt"));
    }

    private static byte[] read(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void noData(JsonElement value) {
        if (value.isJsonObject()) {
            require(!value.getAsJsonObject().has("data"), "Raw structure data leaked into model response");
            value.getAsJsonObject().entrySet().forEach(entry -> noData(entry.getValue()));
        } else if (value.isJsonArray()) {
            value.getAsJsonArray().forEach(StructureWorkflowTest::noData);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
