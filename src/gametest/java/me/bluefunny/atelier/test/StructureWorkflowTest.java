package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.blueprint.BlueprintIo;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Exercises a local structure file across distinct singleplayer and dedicated worlds. */
final class StructureWorkflowTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(StructureWorkflowTest.class);
    private static final String NAME = "workflow_" + UUID.randomUUID().toString().substring(0, 8);
    private static final String DISTRICT = "district_" + UUID.randomUUID().toString().substring(0, 8);
    private static final String VANILLA = "vanilla_" + UUID.randomUUID().toString().substring(0, 8);
    private static final String DISPLAY_NAME = "Jigsaw and command_block workshop";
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
            var item = new ItemStack(Items.DIAMOND, 3);
            item.set(DataComponents.CUSTOM_NAME, Component.literal(DISPLAY_NAME));
            ((ChestBlockEntity) level.getBlockEntity(SOURCE.east())).setItem(0, item);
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
            require(preview.get("preview").getAsBoolean() && preview.get("transportReady").getAsBoolean()
                    && !preview.get("saved").getAsBoolean() && !preview.get("targetVerified").getAsBoolean()
                    && preview.getAsJsonObject("omittedBlockEntityTypes").get("minecraft:chest").getAsInt() == 1
                    && Files.notExists(path), "Preview must report the omitted contents without writing the file");
            var result = mcp.call("structure", args);
            noData(result);
            require(Files.isRegularFile(path), "Structure export did not create the local file");
            byte[] original = read(path);
            var info = mcp.call("structure", """
                    {"op":"inspect","name":"%s"}
                    """.formatted(NAME));
            noData(info);
            require(info.get("formatReadable").getAsBoolean() && info.get("formatWritable").getAsBoolean()
                    && !info.get("payloadChecked").getAsBoolean() && info.get("blocks").getAsInt() == 2
                    && info.get("fileBytes").getAsLong() == original.length
                    && Arrays.equals(original, read(path)), "Blueprint inspection did not return an unchanged header");
            context.runOnClient(game -> {
                try (var in = Files.newInputStream(path);
                        var bp = BlueprintIo.readBlueprint(in)) {
                    require(bp.blockRegion().count() == 2 && bp.blockEntities().size() == 1,
                            "Axiom blueprint payload differs");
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
            DesignTest.claimArea(context, mcp, TARGET, TARGET.east());
            String args = """
                    {"op":"import","name":"%s","at":[10,116,6],"options":{"contents":true}}
                    """.formatted(NAME);
            var denial = denial(server);
            denial.set("atelier.structure.contents");
            try {
                var denied = StdioClient.read(mcp.raw("structure", args), 0);
                require("access_revoked".equals(Values.text(denied, "code", "")) && !denied.has("action"),
                        "Carried contents were not denied at the live import endpoint: " + denied);
                server.runOnServer(game -> require(game.overworld().isEmptyBlock(TARGET)
                        && game.overworld().isEmptyBlock(TARGET.east()), "Denied import changed its destination"));
            } finally {
                denial.set(null);
            }
            var result = mcp.call("structure", args);
            noData(result);
            String id = result.get("action").getAsString();
            DesignTest.approve(context, mcp);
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
                require(item.getHoverName().getString().equals(DISPLAY_NAME), "Display text lost during transfer");
            });
            HistoryProbe.awaitVerified(context);
            var inverse = HistoryProbe.playerAction(context, """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            noData(inverse);
            await(context, mcp, inverse.get("action").getAsString(), 2);
            server.runOnServer(game -> require(game.overworld().getBlockState(TARGET).isAir()
                    && game.overworld().getBlockState(TARGET.east()).isAir(), "Undo did not restore destination"));
            sharedBlueprint(context, server, mcp, denial);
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
        importVanilla(context, server, mcp);
        mixedMissingPreview(context, server, mcp);
    }

    private static void sharedBlueprint(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            AtomicReference<String> denial) {
        String directory = "cinema/" + NAME;
        String shared = directory + "/entrance";
        String downloadName = NAME + "_copy";
        Path copy = path(context, downloadName);
        require(Files.notExists(copy), "Shared blueprint fixture already exists");
        String upload = """
                {"op":"upload","shared":"%s","name":"%s","options":{"contents":true}}
                """.formatted(shared, NAME);
        String list = """
                {"op":"list","directory":"%s"}
                """.formatted(directory);
        String inspect = """
                {"op":"inspect","shared":"%s"}
                """.formatted(shared);
        var declined = transfer(mcp, upload, shared, NAME, false);
        require(!Values.flag(declined, "allowed", true)
                && mcp.call("structure", list).getAsJsonArray("entries").isEmpty(),
                "A declined file was published");
        var published = transfer(mcp, upload, shared, NAME, true);
        long revision = Values.whole(published, "revision", 0);
        require(Values.flag(published, "published", false) && revision > 0 && !published.has("action"),
                "Missing publication receipt: " + published);
        var catalog = mcp.call("structure", list);
        noData(catalog);
        var rows = catalog.getAsJsonArray("entries");
        require(Values.flag(catalog, "replace", false) && rows.size() == 1
                && Values.required(rows.get(0).getAsJsonObject(), "shared").equals(shared),
                "Wrong directory: " + catalog);
        var info = mcp.call("structure", inspect);
        noData(info);
        require(info.getAsJsonArray("rows").size() == 1 && Values.flag(info, "contents", false)
                && Values.whole(info, "revision", 0) == revision && Values.flag(info, "mine", false)
                && Values.flag(info, "compatible", false), "Shared item lost its thumbnail or contents: " + info);
        var picture = mcp.raw("structure", """
                {"op":"inspect","shared":"%s","image":true,"revision":%d}
                """.formatted(shared, revision)).getAsJsonArray("content");
        require(picture.size() == 2 && "image".equals(Values.required(picture.get(1).getAsJsonObject(), "type"))
                && !picture.get(1).getAsJsonObject().get("data").getAsString().isEmpty(), "No shared thumbnail");
        String download = """
                {"op":"download","shared":"%s","revision":%d,"name":"%s"}
                """.formatted(shared, revision, downloadName);
        String build = """
                {"op":"import","shared":"%s","revision":%d,"at":[10,116,6],"options":{"contents":true}}
                """.formatted(shared, revision);
        try {
            denial.set("atelier.structure.export");
            require(Values.flag(mcp.raw("structure", list), "isError", false), "Shared list ignored export denial");
            denial.set("atelier.structure.contents");
            var rejected = StdioClient.read(mcp.raw("structure", build), 0);
            require("access_revoked".equals(Values.text(rejected, "code", "")) && !rejected.has("action"),
                    "Shared import ignored denied contents: " + rejected);
            denial.set(null);
            transfer(mcp, download, shared, downloadName, false);
            require(Files.notExists(copy), "A declined download was written");
            var received = transfer(mcp, download, shared, downloadName, true);
            require(!received.has("error") && Files.isRegularFile(copy), "Missing downloaded .bp: " + received);
            var file = mcp.call("structure", """
                    {"op":"inspect","name":"%s"}
                    """.formatted(downloadName));
            require(Values.whole(file, "blocks", 0) == 2, "Downloaded .bp lost its two cells: " + file);
            // The earlier local placement finished its claim. This shared placement is a new task.
            DesignTest.reclaim(context, mcp);
            var staged = mcp.call("structure", build);
            noData(staged);
            String id = Values.required(staged, "action");
            server.runOnServer(game -> require(game.overworld().isEmptyBlock(TARGET)
                    && game.overworld().isEmptyBlock(TARGET.east()), "Shared import escaped approval"));
            DesignTest.approve(context, mcp);
            await(context, mcp, id, 2);
            parameters(mcp, id);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.getBlockState(TARGET).is(Blocks.OAK_STAIRS)
                        && level.getBlockState(TARGET).getValue(StairBlock.FACING) == Direction.EAST
                        && level.getBlockEntity(TARGET.east()) instanceof ChestBlockEntity chest
                        && chest.getItem(0).is(Items.DIAMOND) && chest.getItem(0).getCount() == 3
                        && chest.getItem(0).getHoverName().getString().equals(DISPLAY_NAME),
                        "Shared placement lost stair facing or named inventory contents");
            });
            HistoryProbe.awaitVerified(context);
            var undo = HistoryProbe.playerAction(context, """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            await(context, mcp, Values.required(undo, "action"), 2);
            server.runOnServer(game -> require(game.overworld().isEmptyBlock(TARGET)
                    && game.overworld().isEmptyBlock(TARGET.east()), "Shared import did not undo"));
        } finally {
            denial.set(null);
            try {
                Files.deleteIfExists(copy);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static JsonObject transfer(StdioClient mcp, String args, String shared, String local, boolean accept) {
        var result = mcp.withDecision("structure", args, client -> {
            var q = AtelierClient.session().team().question();
            if (q == null) {
                return false;
            }
            String prompt = q.itemLabel().getString();
            require(q.approval() && q.actionApproval() && !q.free() && !q.skippable() && q.originalBounds() == null
                    && prompt.contains(shared) && prompt.contains(local), "Wrong transfer approval: " + prompt);
            q.answer(accept ? 0 : 1);
            return true;
        });
        noData(result);
        return StdioClient.read(result, 0);
    }

    private static void importVanilla(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var directory = context.computeOnClient(game -> AtelierPaths.directory(game.gameDirectory.toPath())
                .resolve("structures"));
        var file = directory.resolve(VANILLA + ".nbt");
        var newerName = VANILLA + "_newer";
        var newer = directory.resolve(newerName + ".nbt");
        require(Files.notExists(file) && Files.notExists(newer), "Vanilla fixture filenames must be unused");
        var first = TARGET.east();
        var second = TARGET.offset(17, 0, 0);
        var denial = denial(server);
        server.runOnServer(game -> require(game.overworld().isEmptyBlock(TARGET)
                && game.overworld().isEmptyBlock(first) && game.overworld().isEmptyBlock(second),
                "Sparse vanilla fixture must start empty"));
        try {
            Files.createDirectories(directory);
            writeTemplate(file, Structures.currentVersion());
            writeTemplate(newer, Structures.currentVersion() + 1);
            byte[] original = read(newer);
            var inspect = mcp.call("structure", """
                    {"op":"inspect","name":"%s","format":"nbt"}
                    """.formatted(newerName));
            require(!inspect.get("formatReadable").getAsBoolean() && !inspect.get("formatWritable").getAsBoolean()
                    && inspect.get("dataVersion").getAsInt() == Structures.currentVersion() + 1,
                    "Newer vanilla data version was not reported");
            DesignTest.claimArea(context, mcp, TARGET, second);
            var rejected = mcp.raw("structure", """
                    {"op":"import","name":"%s","format":"nbt","at":[10,116,6]}
                    """.formatted(newerName));
            require(rejected.has("isError") && rejected.get("isError").getAsBoolean()
                    && Arrays.equals(original, read(newer)), "Incompatible source was accepted or changed");
            server.runOnServer(game -> require(game.overworld().isEmptyBlock(TARGET)
                    && game.overworld().isEmptyBlock(first) && game.overworld().isEmptyBlock(second),
                    "Incompatible source altered the destination"));

            denial.set("atelier.structure.contents");
            var result = mcp.call("structure", """
                    {"op":"import","name":"%s","format":"nbt","at":[10,116,6],"options":{"contents":true}}
                    """.formatted(VANILLA));
            noData(result);
            require(result.get("uploadedParts").getAsInt() == 2,
                    "Sparse vanilla structure was not transferred in pages");
            String id = result.get("action").getAsString();
            DesignTest.approve(context, mcp);
            await(context, mcp, id, 2);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.isEmptyBlock(TARGET) && level.getBlockState(first).is(Blocks.STONE_BRICKS)
                        && level.getBlockState(second).is(Blocks.STONE_BRICKS),
                        "Sparse vanilla coordinates changed during paging");
            });
            HistoryProbe.awaitVerified(context);
            DesignTest.release(context, mcp);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            denial.set(null);
            server.runOnServer(game -> {
                game.overworld().setBlock(TARGET, Blocks.AIR.defaultBlockState(), 2);
                game.overworld().setBlock(first, Blocks.AIR.defaultBlockState(), 2);
                game.overworld().setBlock(second, Blocks.AIR.defaultBlockState(), 2);
            });
            try {
                Files.deleteIfExists(file);
                Files.deleteIfExists(newer);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static AtomicReference<String> denial(TestServerContext server) {
        var owner = server.computeOnServer(game -> game.getPlayerList().getPlayers().getFirst().getUUID());
        var node = new AtomicReference<String>();
        PermissionCheckEvent.EVENT.register((source,
                permission) -> source instanceof CommandSourceStack stack && stack.getEntity() != null
                        && owner.equals(stack.getEntity().getUUID()) && permission.equals(node.get())
                                ? TriState.FALSE
                                : TriState.DEFAULT);
        return node;
    }

    private static void mixedMissingPreview(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        // The edge of a player's view can move while the client is processing a page.
        var pos = new BlockPos(1536, 180, 1544);
        var ticket = new TicketType(600, false, TicketType.TicketUse.LOADING);
        var chunk = new ChunkPos(pos);
        String name = DISTRICT + "_cold";
        var file = path(context, name);
        var args = """
                {"op":"export","name":"%s","from":%s,"to":%s,"options":{"preview":true,"contents":true}}
                """.formatted(name, Values.point(pos.west()), Values.point(pos));
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.isEmptyBlock(pos), "Mixed preview fixture is occupied");
            level.getChunkSource().addTicketWithRadius(ticket, chunk, 0);
        });
        try {
            server.runOnServer(game -> {
                var level = game.overworld();
                level.setBlock(pos, Blocks.FURNACE.defaultBlockState(),
                        Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                var player = game.getPlayerList().getPlayers().getFirst();
                TestAccess.deny(player, AxiomPermission.CHUNK_REQUEST);
                require(WorldSurvey.canRead(player) && !WorldSurvey.canRequestChunks(player),
                        "Expected a world reader without chunk request permission");
                require(!game.overworld().hasChunkAt(pos.west()), "Cold page loaded before preview");
            });
            checkMixedPreview(mcp.call("structure", args), pos, file);
            server.runOnServer(game -> {
                require(!game.overworld().hasChunkAt(pos.west()), "Restricted preflight loaded the missing chunk");
                TestAccess.restore();
            });

            context.runOnClient(game -> AtelierClient.session().interrupt());
            require(mcp.call("context", "{}").get("constructionPaused").getAsBoolean(),
                    "Fixture did not enter a player stop");
            server.runOnServer(
                    game -> require(WorldSurvey.canRequestChunks(game.getPlayerList().getPlayers().getFirst()),
                            "The stopped preflight must prove that it doesn't use the available chunk permission"));
            checkMixedPreview(mcp.call("structure", args), pos, file);
            server.runOnServer(game -> require(!game.overworld().hasChunkAt(pos.west()),
                    "Stopped preflight loaded the missing chunk"));
            var real = mcp.raw("structure", args.replace("\"preview\":true,", ""));
            require(Values.flag(real, "isError", false) && Files.notExists(file)
                    && mcp.call("context", "{}").get("constructionPaused").getAsBoolean(),
                    "Player stop allowed a real export or was cleared by a preview");
            server.runOnServer(game -> require(game.overworld().getChunkSource()
                    .getChunkNow(pos.west().getX() >> 4, pos.getZ() >> 4) == null,
                    "Refused export loaded the missing chunk"));
            context.runOnClient(game -> require(AtelierClient.session().send("Continue after the structure check"),
                    "Could not restore the active workflow"));
            require(!mcp.call("context", "{}").get("constructionPaused").getAsBoolean(),
                    "Player instruction did not resume the workflow");
        } finally {
            server.runOnServer(game -> {
                TestAccess.restore();
                var level = game.overworld();
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                level.getChunkSource().removeTicketWithRadius(ticket, chunk, 0);
            });
        }
    }

    private static void checkMixedPreview(JsonObject result, BlockPos furnace, Path file) {
        noData(result);
        require(!Values.flag(result, "coverageComplete", true) && !Values.flag(result, "aborted", false)
                && !Values.flag(result, "saved", true) && result.get("missingPartCount").getAsInt() == 1
                && result.get("blockedPartCount").getAsInt() == 2
                && result.getAsJsonObject("unsupportedBlockEntityTypes").get("minecraft:furnace").getAsInt() == 1
                && Values.box(result.getAsJsonObject("nextPart")).min().equals(furnace.west())
                && Files.notExists(file), "Preflight stopped before inspecting the readable page: " + result);
    }

    private static void writeTemplate(Path file, int version) throws IOException {
        var root = new CompoundTag();
        root.putInt("DataVersion", version);
        root.put("size", Structures.vector(new BlockPos(32, 9, 128)));
        var palette = new ListTag();
        palette.add(NbtUtils.writeBlockState(Blocks.STONE_BRICKS.defaultBlockState()));
        root.put("palette", palette);
        var blocks = new ListTag();
        for (int x : new int[]{1, 17}) {
            var block = new CompoundTag();
            block.put("pos", Structures.vector(new BlockPos(x, 0, 0)));
            block.putInt("state", 0);
            blocks.add(block);
        }
        root.put("blocks", blocks);
        root.put("entities", new ListTag());
        try (var output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            NbtIo.writeCompressed(root, output);
        }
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
            mixedContentsPreview(server, mcp, file);
            String args = """
                    {"op":"export","name":"%s","from":[32,140,32],"to":[63,155,63]}
                    """.formatted(DISTRICT);
            var result = mcp.call("structure", args);
            noData(result);
            byte[] original = read(file);
            require(original.length > 0, "Missing district archive");
            var existing = mcp.call("structure", """
                    {"op":"export","name":"%s","from":[32,140,32],"to":[63,155,63],"options":{"preview":true}}
                    """.formatted(DISTRICT));
            require(existing.get("fileConflict").getAsBoolean() && existing.get("transportReady").getAsBoolean()
                    && existing.get("blocks").getAsInt() == 16384 && existing.get("parts").getAsInt() > 1
                    && !existing.get("saved").getAsBoolean() && Arrays.equals(original, read(file)),
                    "An existing filename must not prevent a complete read-only preview");
            var duplicate = mcp.raw("structure", args);
            require(duplicate.has("isError") && duplicate.get("isError").getAsBoolean(),
                    "District export overwrote an existing file");
            require(Arrays.equals(original, read(file)), "District overwrite rejection changed the file");
            DesignTest.claimArea(context, mcp, new BlockPos(66, 140, 32), new BlockPos(67, 140, 32));
            var independent = mcp.call("build", """
                    {"parts":[{"from":[66,140,32],"block":"gold_block"}],"options":{"pace":2048}}
                    """);
            String id = independent.get("action").getAsString();
            DesignTest.approve(context, mcp);
            await(context, mcp, id, 1);
            server.runOnServer(game -> require(game.overworld().getBlockState(new BlockPos(66, 140, 32))
                    .is(Blocks.GOLD_BLOCK), "Unrelated area could not continue construction"));
            HistoryProbe.awaitVerified(context);
            var inverse = HistoryProbe.playerAction(context, """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            await(context, mcp, inverse.get("action").getAsString(), 1);
        } finally {
            clearDistrict(server);
            server.runOnServer(game -> game.overworld().setBlock(new BlockPos(66, 140, 32),
                    Blocks.AIR.defaultBlockState(), 2));
        }
    }

    private static void mixedContentsPreview(TestServerContext server, StdioClient mcp, Path file) {
        var other = AIR_MARKER.offset(16, 0, 16);
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : new BlockPos[]{AIR_MARKER, other}) {
                level.setBlock(pos, Blocks.FURNACE.defaultBlockState(), 2);
                ((AbstractFurnaceBlockEntity) level.getBlockEntity(pos)).setItem(0, new ItemStack(Items.RAW_IRON));
            }
        });
        try {
            var preview = mcp.call("structure", """
                    {"op":"export","name":"%s","from":[32,140,32],"to":[63,155,63],
                     "options":{"preview":true,"contents":true}}
                    """.formatted(DISTRICT));
            noData(preview);
            require(!preview.get("transportReady").getAsBoolean()
                    && preview.getAsJsonObject("unsupportedBlockEntityTypes").get("minecraft:furnace").getAsInt() == 2
                    && preview.get("blockedPartCount").getAsInt() == 2 && Files.notExists(file),
                    "Preview missed incompatible contents outside its first blocked page");
            var rejected = mcp.raw("structure", """
                    {"op":"export","name":"%s","from":[32,140,32],"to":[63,155,63],"options":{"contents":true}}
                    """.formatted(DISTRICT));
            var summary = StdioClient.read(rejected, 0);
            noData(summary);
            require(rejected.has("isError") && rejected.get("isError").getAsBoolean()
                    && summary.getAsJsonObject("unsupportedBlockEntityTypes").get("minecraft:furnace").getAsInt() == 2
                    && !summary.get("saved").getAsBoolean() && Files.notExists(file),
                    "Real export dropped incompatible contents or wrote a partial file");
        } finally {
            server.runOnServer(game -> {
                var level = game.overworld();
                for (var pos : new BlockPos[]{AIR_MARKER, other}) {
                    ((AbstractFurnaceBlockEntity) level.getBlockEntity(pos)).clearContent();
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                }
            });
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
            DesignTest.claimArea(context, mcp, DISTRICT_ORIGIN, DISTRICT_ORIGIN.offset(31, 15, 31));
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
            DesignTest.approve(context, mcp);
            await(context, mcp, id, expected);
            HistoryProbe.awaitVerified(context);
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
                    expected, Files.size(file), elapsed);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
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
        return context.computeOnClient(client -> Axiom.getInstance().getBlueprintDirectory()
                .resolve(name + ".bp"));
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
