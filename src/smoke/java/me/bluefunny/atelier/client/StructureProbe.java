package me.bluefunny.atelier.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Native file formats, on-wire pages, and approved writes in the container smoke world. */
public final class StructureProbe {
    private static final Component CARGO = Component.literal("Paged cargo").withStyle(ChatFormatting.GOLD);
    private static final String CONTENTS = "atelier.structure.contents";
    private static final BlockPos EDGE = new BlockPos(1536, 180, 1544);
    private static final ChunkPos EDGE_CHUNK = new ChunkPos(EDGE);
    private static volatile UUID withoutChunkRequests;
    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private final List<Path> files = new ArrayList<>();
    private final Map<String, Integer> actions = new LinkedHashMap<>();
    private final String prefix = "atelier-structure-" + UUID.randomUUID();
    private Minecraft client;
    private AtelierSession session;
    private Path game;
    private UUID owner;
    private String originalScope;
    private boolean originalAutomatic;
    private boolean connected;
    private BlockPos source;
    private BlockPos target;
    private final TicketType<Long> edgeTicket = TicketType.create("atelier_structure_probe", Long::compare, 6000);
    private volatile String denied;
    private boolean seeded;
    private boolean legacySaved;
    private CompoundTag cargo;
    private byte[] spongeBytes;
    private byte[] futureBytes;
    private JsonObject upload;
    private CompletableFuture<?> pending;
    private Runnable receive;
    private BooleanSupplier ready;
    private String stage = "initialization";
    private int elapsed;
    private boolean cleaning;
    private AssertionError fault;

    public static boolean chunkRequestsDenied(UUID player) {
        return player.equals(withoutChunkRequests);
    }

    public boolean tick(Minecraft gameClient) {
        try {
            if (client == null) {
                if (gameClient.player == null || gameClient.getSingleplayerServer() == null
                        || !AtelierClient.session().accessReady().isDone()) {
                    return false;
                }
                start(gameClient);
            }
            if (ready != null) {
                require(++elapsed < 600, "timed out");
                if (!ready.getAsBoolean()) {
                    return false;
                }
                ready = null;
            }
            if (pending != null) {
                require(++elapsed < 600, "timed out");
                if (!pending.isDone()) {
                    return false;
                }
                var done = receive;
                pending = null;
                receive = null;
                done.run();
                if (pending != null) {
                    return false;
                }
            }
            if (steps.isEmpty()) {
                if (fault != null) {
                    throw fault;
                }
                return true;
            }
            var step = steps.removeFirst();
            elapsed = 0;
            stage = step.name();
            step.run().run();
            return false;
        } catch (RuntimeException | AssertionError | LinkageError failure) {
            if (failure == fault) {
                throw fault;
            }
            var report = new AssertionError("Native structures: " + stage, failure);
            if (fault == null) {
                fault = report;
            } else {
                fault.addSuppressed(report);
            }
            pending = null;
            receive = null;
            ready = null;
            if (!cleaning) {
                steps.clear();
                cleanup();
            }
            return false;
        }
    }

    private void start(Minecraft gameClient) {
        client = gameClient;
        game = client.gameDirectory.toPath();
        session = AtelierClient.session();
        session.accessReady().join();
        require(!session.connected() && !session.design().hasDraft() && !session.anchors().hasSelection(),
                "expected the isolated container smoke session");
        originalScope = session.scope;
        originalAutomatic = session.design().automatic();
        owner = client.player.getUUID();
        var near = client.player.blockPosition();
        // ContainerProbe's paged undo leaves unread changes at Y=152..183 for this new conversation.
        source = new BlockPos((near.getX() >> 4) << 4, 208, (near.getZ() >> 4) << 4);
        target = source.south(4);
        Path sponge = newFile("schem", "modern");
        Path oldSponge = newFile("schem", "old_sponge");
        Path legacy = newFile("schematic", "legacy");
        Path legacyOut = newFile("schematic", "legacy_out");
        Path lit = newFile("litematic", "region");
        Path vanilla = newFile("nbt", "vanilla");
        Path plain = newFile("nbt", "plain");
        Path future = newFile("nbt", "future");
        Path wrongTarget = newFile("schem", "bad_target");
        Path broken = newFile("schem", "partial");
        Path preflight = newFile("bp", "preflight");
        Path litOut = newFile("litematic", "lit_out");
        Path vanillaOut = newFile("nbt", "vanilla_out");

        server("seed the actual world archive source and an unloaded page boundary", level -> {
            for (var cell : fixtureCells()) {
                require(level.isEmptyBlock(cell), "fixture occupied at " + cell);
            }
            // Pin one remote column so streaming around the player cannot warm the missing page.
            require(level.isEmptyBlock(EDGE), "Boundary fixture occupied");
            level.getChunkSource().addRegionTicket(edgeTicket, EDGE_CHUNK, 0, EDGE_CHUNK.toLong());
            seeded = true;
            level.setBlock(source, stairs(), Block.UPDATE_CLIENTS);
            level.setBlock(source.east(16), barrel(), Block.UPDATE_CLIENTS);
            level.setBlock(source.offset(16, 0, 1), Blocks.FURNACE.defaultBlockState(), Block.UPDATE_CLIENTS);
            level.setBlock(EDGE, Blocks.FURNACE.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            require(!level.hasChunkAt(EDGE.west()), "Cold page loaded before preview");
            var entity = (BarrelBlockEntity) level.getBlockEntity(source.east(16));
            var item = new ItemStack(Items.DIAMOND, 5);
            item.set(DataComponents.CUSTOM_NAME, CARGO);
            entity.setItem(7, item);
            cargo = entity.saveWithoutMetadata(level.registryAccess());
            require(!cargo.getList("Items", Tag.TAG_COMPOUND).isEmpty(),
                    "could not serialize the native source fixture");
            cargo.putString("id", "minecraft:barrel");
        });
        add("start a deterministic local conversation and write independent file fixtures", () -> {
            PermissionCheckEvent.EVENT.register((source,
                    permission) -> source instanceof CommandSourceStack stack && stack.getEntity() != null
                            && owner.equals(stack.getEntity().getUUID())
                            && permission.equals(denied)
                                    ? TriState.FALSE
                                    : TriState.DEFAULT);
            session.connectApi(new FeedbackProbe());
            connected = true;
            session.design().automatic(false);
            require(session.anchors().add(target) && session.anchors().extend(target.offset(16, 0, 8)),
                    "could not select the disjoint imports");
            session.conversations().syncInitial();
            write(oldSponge, oldSponge());
            write(legacy, legacy());
            write(lit, litematic());
            write(vanilla, template(Structures.currentVersion(), true));
            write(plain, template(Structures.currentVersion(), false));
            write(future, template(Structures.currentVersion() + 1, false));
            futureBytes = bytes(future);
        });
        tool("claim destinations", "action", parse("{\"op\":\"claim\",\"regions\":[]}"), args -> {
            var regions = args.getAsJsonArray("regions");
            regions.add(session.anchors().lastId());
        }, r -> require(!r.has("error") && r.getAsJsonArray("regions").size() == 1, r));
        var modern = export("schem", "modern", source, source.east(16), false, true);
        tool("export the real paged Sponge file", "structure", modern, r -> {
            require(!r.has("error") && flag(r, "saved") && flag(r, "targetVerified") && flag(r, "coverageComplete")
                    && number(r, "parts") > 1 && number(r, "blockEntities") == 1, r);
            spongeBytes = bytes(sponge);
            require(spongeBytes.length > 0, "the Sponge file is empty");
        });
        tool("inspect saved Sponge metadata without rewriting", "structure", fileArgs("inspect", "schem", "modern"),
                r -> require(flag(r, "formatReadable") && flag(r, "formatWritable") && !flag(r, "payloadChecked")
                        && number(r, "dataVersion") == Structures.currentVersion()
                        && Arrays.equals(spongeBytes, bytes(sponge)), r));
        tool("reject an overwrite and retain the original Sponge bytes", "structure", modern,
                r -> require(r.has("error") && Arrays.equals(spongeBytes, bytes(sponge)), r));
        var wrong = export("schem", "bad_target", source, source, true, false);
        wrong.getAsJsonObject("options").addProperty("version", "1.12");
        tool("reject a pre-Sponge target version for .schem", "structure", wrong, r -> require(
                !flag(r, "ready") && flag(r, "coverageComplete") && flag(r, "transportReady")
                        && Values.text(r, "targetReason", "").contains("Use schematic through 1.12")
                        && Files.notExists(wrongTarget),
                r));
        tool("reject the same incompatible target without creating an archive", "structure", wrong,
                args -> args.getAsJsonObject("options").addProperty("preview", false),
                r -> require(Values.text(r, "error", "").contains("Use schematic through 1.12")
                        && Files.notExists(wrongTarget), r));
        tool("reject late incompatible contents without publishing a file", "structure",
                export("schem", "partial", source, source.offset(16, 0, 1), false, true),
                r -> require(r.has("error") && !flag(r, "saved") && flag(r, "coverageComplete")
                        && r.getAsJsonObject("unsupportedBlockEntityTypes").get("minecraft:furnace").getAsInt() == 1
                        && Files.notExists(broken), r));
        tool("respect the legacy export license and file direction", "structure",
                export("schematic", "legacy_out", source, source, false, false), r -> {
                    legacySaved = flag(r, "saved");
                    System.getLogger(StructureProbe.class.getName()).log(System.Logger.Level.INFO,
                            "Atelier legacy schematic export: {0}", legacySaved ? "saved" : "denied");
                    if (legacySaved) {
                        require(flag(r, "targetVerified") && bytes(legacyOut).length > 0, r);
                    } else {
                        require(Values.text(r, "error", "").contains("commercial license")
                                && Files.notExists(legacyOut), r);
                    }
                });
        tool("Litematic is read-only", "structure", export("litematic", "lit_out", source, source, false, false),
                r -> require(Values.text(r, "error", "").contains("import-only") && Files.notExists(litOut), r));
        tool("Vanilla NBT is read-only", "structure", export("nbt", "vanilla_out", source, source, false, false),
                r -> require(Values.text(r, "error", "").contains("import-only") && Files.notExists(vanillaOut), r));
        tool("inspect the future native version", "structure", fileArgs("inspect", "nbt", "future"),
                r -> require(!flag(r, "formatReadable") && number(r, "dataVersion") == Structures.currentVersion() + 1,
                        r));
        tool("reject the future native version before staging", "structure", imported("nbt", "future", 5, false),
                r -> require(r.has("error") && !r.has("action") && Arrays.equals(futureBytes, bytes(future)), r));
        sharedBlueprint();
        failedUpload();
        add("deny contents but not structure import", () -> denied = CONTENTS);
        tool("reject actual carried data without content permission", "structure", imported("schem", "modern", 0, true),
                r -> require("access_revoked".equals(Values.text(r, "code", "")) && !r.has("action"), r));
        imported("nbt", "plain", 4, true, 2, 2);
        add("restore the independent contents grant", () -> denied = null);
        imported("schem", "modern", 0, true, 2, 2);
        adjacentPair("schematic", "legacy", 1, false);
        adjacentPair("litematic", "region", 2, true);
        imported("nbt", "vanilla", 3, true, 2, 2);
        imported("schem", "old_sponge", 5, false, 1, 1);
        add("reimport licensed legacy output if the native saver was authorized", () -> {
            if (legacySaved) {
                call("structure", imported("schematic", "legacy_out", 6, false), r -> receipt(r, 1, 1));
            }
        });
        server("confirm all real imports are still uncommitted", level -> {
            for (int row = 0; row <= 8; row++) {
                require(level.isEmptyBlock(target.south(row)) && level.isEmptyBlock(target.offset(16, 0, row)),
                        "An import escaped review at row " + row);
            }
        });
        tool("present the combined import draft", "action", parse("{\"op\":\"present\"}"),
                r -> require(flag(r, "presented") && flag(r, "awaitingPlayer"), r));
        add("approve as the player", () -> {
            require(session.design().canApprove(), "missing player approval");
            session.design().approve();
            ready = () -> !session.design().hasDraft();
        });
        add("verify the imported action receipts after approval", () -> {
            var receipts = actions.entrySet().stream()
                    .map(entry -> session.link().waitForAction(entry.getKey())
                            .thenAccept(r -> require("complete".equals(Values.text(r, "phase", ""))
                                    && number(r, "changed") == entry.getValue() && number(r, "skipped") == 0
                                    && number(r, "unconfirmed") == 0, r)))
                    .toArray(CompletableFuture<?>[]::new);
            track(CompletableFuture.allOf(receipts), ignored -> {
            });
        });
        server("read back exact states, coordinates and native inventory data", this::checkWorld);
        revocation();
        mixedPreflight(preflight);
        add("cleanup", this::cleanup);
    }

    private void sharedBlueprint() {
        Path local = newFile("bp", "shared");
        Path copy = newFile("bp", "copy");
        String path = "public/" + prefix;
        tool("export the shared source with its actual container", "structure",
                export("bp", "shared", source, source.east(16), false, true),
                r -> require(flag(r, "saved") && Files.isRegularFile(local), r));
        var publish = new JsonObject();
        publish.addProperty("op", "upload");
        publish.addProperty("shared", path);
        publish.addProperty("name", prefix + "-shared.bp");
        publish.add("options", parse("{\"contents\":true}"));
        var catalog = new JsonObject();
        catalog.addProperty("op", "list");
        catalog.addProperty("directory", "public");
        var download = new JsonObject();
        download.addProperty("op", "download");
        download.addProperty("shared", path);
        download.addProperty("name", prefix + "-copy");
        var build = new JsonObject();
        build.addProperty("op", "import");
        build.addProperty("shared", path);
        build.add("at", Values.point(target.south(7)));
        build.add("options", parse("{\"contents\":true}"));
        add("publish all pages as one shared revision", () -> approveFile(publish, r -> {
            long first = Values.whole(r, "revision", 0);
            require(flag(r, "published") && flag(r, "contents") && number(r, "parts") > 1 && first > 0
                    && !r.has("data") && !r.has("action"), r);
            publish.addProperty("revision", first);
            download.addProperty("revision", first);
            build.addProperty("revision", first);
        }));
        tool("remember the catalog snapshot", "structure", catalog, r -> {
            require(flag(r, "replace") && Values.whole(r, "catalog", 0) >= Values.whole(build, "revision", 0), r);
            catalog.add("since", r.get("catalog"));
        });
        add("replace only the reviewed own revision", () -> approveFile(publish, r -> {
            require(flag(r, "published") && Values.whole(r, "revision", 0) > Values.whole(build, "revision", 0), r);
            download.add("revision", r.get("revision"));
        }));
        tool("read only changed entries", "structure", catalog, r -> {
            var entries = r.getAsJsonArray("entries");
            require(!flag(r, "replace") && entries.size() == 1 && path.equals(Values.required(
                    entries.get(0).getAsJsonObject(), "shared")) && Values.whole(entries.get(0).getAsJsonObject(),
                            "revision", 0) == Values.whole(download, "revision", 0),
                    r);
        });
        tool("a replaced shared blueprint cannot be used by an old plan", "structure", build,
                r -> require(r.has("error") && !r.has("action"), r));
        add("save a reviewed shared revision as a new local file", () -> approveFile(download,
                r -> require(flag(r, "saved") && Files.isRegularFile(copy) && !r.has("data"), r)));
        tool("stage directly from the new shared revision", "structure", build,
                args -> args.add("revision", download.get("revision")), r -> receipt(r, 2, 2));
        imported("bp", "copy", 8, true, 2, 2);
    }

    private void approveFile(JsonObject args, Consumer<JsonObject> check) {
        call("structure", args.deepCopy(), check);
        ready = () -> {
            var q = session.team().question();
            require(!pending.isDone(), "The file operation ended without player approval: " + pending);
            if (q == null) {
                return false;
            }
            require(q.actionApproval() && q.approval() && !q.free() && !q.skippable() && q.originalBounds() == null
                    && q.itemLabel().getString().contains(Values.required(args, "shared")), q.itemLabel());
            q.answer(0);
            return true;
        };
    }

    private void failedUpload() {
        add("acknowledge a decoded page without creating an action", () -> {
            upload = fileArgs("import", "nbt", "plain");
            upload.add("at", Values.point(target.south(6)));
            upload.add("partAt", Values.point(target.south(6)));
            upload.addProperty("request", UUID.randomUUID().toString());
            upload.addProperty("conversation", session.scope);
            upload.addProperty("agent", "Player@" + session.scope);
            upload.addProperty("partIndex", 0);
            upload.addProperty("data", encode(template(Structures.currentVersion(), false)));
            track(session.link().call("structure_import", upload),
                    r -> require(flag(r, "received") && !r.has("action"), r));
        });
        add("reject a final page with another DataVersion", () -> {
            upload.addProperty("partIndex", 1);
            upload.addProperty("lastPart", true);
            upload.add("partAt", Values.point(target.south(6).east(1)));
            upload.addProperty("data", encode(template(Structures.currentVersion() + 1, false)));
            track(session.link().call("structure_import", upload), StructureProbe::badPage);
        });
        add("the rejected upload cannot be finalized even with a valid final page", () -> {
            upload.addProperty("data", encode(template(Structures.currentVersion(), false)));
            track(session.link().call("structure_import", upload), StructureProbe::badPage);
        });
        server("the malformed final page left both destinations unchanged", level -> {
            for (int x : new int[]{0, 1, 16, 17}) {
                require(level.isEmptyBlock(target.offset(x, 0, 6)), "partial upload changed the world");
            }
        });
    }

    private static void badPage(JsonObject r) {
        require("structure_bad_part".equals(Values.text(r, "code", "")) && !r.has("action"), r);
    }

    private void revocation() {
        add("stop in-page coverage when a previously granted contents node is revoked", () -> {
            var args = export("bp", "preflight", source, source.east(16), true, true);
            args.remove("options");
            args.addProperty("preview", true);
            args.addProperty("contents", true);
            args.addProperty("load", false);
            args.addProperty("conversation", session.scope);
            var checks = new AtomicInteger();
            track(StructureFiles.exchange(game, session.link(), args, () -> {
                if (checks.incrementAndGet() == 3) {
                    denied = CONTENTS;
                }
                return true;
            }), r -> {
                denied = null;
                require(flag(r, "aborted") && !flag(r, "coverageComplete") && !flag(r, "saved")
                        && number(r, "parts") == 1 && "access_changed".equals(Values.text(r, "code", ""))
                        && r.has("stoppedAt") && !r.has("blocks"), r);
            });
        });
    }

    private void mixedPreflight(Path file) {
        server("keep world reads but deny chunk requests", level -> {
            var player = level.getServer().getPlayerList().getPlayer(owner);
            withoutChunkRequests = owner;
            require(WorldSurvey.canRead(player) && !WorldSurvey.canRequestChunks(player),
                    "Expected a world reader without chunk request permission");
        });
        add("make the first page locally unavailable without denying the tool",
                () -> call("structure", export("bp", "preflight", EDGE.west(), EDGE, true, true), r -> mixed(r, file)));
        server("restricted preflight left the missing column unloaded",
                level -> require(!level.hasChunkAt(EDGE.west()), "restricted preflight loaded the missing page"));
        add("pause the conversation with the chunk request permission restored", () -> {
            withoutChunkRequests = null;
            session.interrupt();
            require(session.constructionPaused(), "player stop was not recorded");
        });
        server("confirm stopped preflight cannot rely on a denied chunk permission",
                level -> require(WorldSurvey.canRequestChunks(level.getServer().getPlayerList().getPlayer(owner)),
                        "expected permission to request chunks outside this stopped path"));
        add("a stopped session inspects available pages without loading or saving",
                () -> call("structure", export("bp", "preflight", EDGE.west(), EDGE, true, true), r -> mixed(r, file)));
        add("a stopped session cannot use a real export",
                () -> call("structure", export("bp", "preflight", EDGE, EDGE, false, false),
                        r -> require(r.has("error") && session.constructionPaused() && Files.notExists(file), r)));
        server("the missing chunk was not loaded", level -> require(level.getChunkSource()
                .getChunkNow(EDGE.west().getX() >> 4, EDGE.getZ() >> 4) == null,
                "preflight requested a missing chunk"));
    }

    private void mixed(JsonObject r, Path file) {
        require(!r.has("error") && !flag(r, "aborted") && !flag(r, "coverageComplete") && !flag(r, "saved")
                && number(r, "missingPartCount") == 1 && number(r, "blockedPartCount") == 2
                && r.getAsJsonObject("unsupportedBlockEntityTypes").get("minecraft:furnace").getAsInt() == 1
                && Values.box(r.getAsJsonObject("nextPart")).min().equals(EDGE.west()) && Files.notExists(file), r);
    }

    private void checkWorld(ServerLevel level) {
        for (int row : new int[]{0, 1, 2, 3, 7, 8}) {
            require(level.getBlockState(target.south(row)) == stairs(), "stairs orientation differs at row " + row);
        }
        require(level.getBlockState(target.offset(1, 0, 1)).is(Blocks.STONE), "numeric legacy ID did not convert");
        require(level.getBlockState(target.south(5)).is(Blocks.DIRT_PATH), "old Sponge grass_path did not upgrade");
        require(level.getBlockState(target.south(4)).is(Blocks.STONE)
                && level.getBlockState(target.offset(16, 0, 4)).is(Blocks.STONE)
                && level.isEmptyBlock(target.offset(1, 0, 4)), "sparse plain pages shifted or filled a hole");
        require(legacySaved ? level.getBlockState(target.south(6)) == stairs() : level.isEmptyBlock(target.south(6)),
                "licensed legacy round-trip failed or rejected upload changed the world");
        for (var pos : List.of(source.east(16), target.east(16), target.offset(1, 0, 2), target.offset(16, 0, 3),
                target.offset(16, 0, 7), target.offset(16, 0, 8))) {
            require(level.getBlockState(pos) == barrel() && level.getBlockEntity(pos) instanceof BarrelBlockEntity,
                    "container identity or facing differs at " + pos);
            var entity = (BarrelBlockEntity) level.getBlockEntity(pos);
            for (int slot = 0; slot < entity.getContainerSize(); slot++) {
                var item = entity.getItem(slot);
                require(slot == 7
                        ? item.is(Items.DIAMOND) && item.getCount() == 5
                                && CARGO.equals(item.get(DataComponents.CUSTOM_NAME))
                        : item.isEmpty(),
                        "container item, slot, count, or display component differs at " + pos);
            }
        }
        require(level.getBlockState(source) == stairs()
                && level.getBlockState(source.offset(16, 0, 1)).is(Blocks.FURNACE),
                "copying or rejecting the archive modified the source");
    }

    private List<BlockPos> fixtureCells() {
        return List.of(source, source.east(16), source.offset(16, 0, 1), target, target.east(16), target.south(1),
                target.offset(1, 0, 1), target.south(2), target.offset(1, 0, 2), target.south(3),
                target.offset(16, 0, 3),
                target.south(4), target.offset(16, 0, 4), target.south(5), target.south(6),
                target.south(7), target.offset(16, 0, 7), target.south(8), target.offset(16, 0, 8));
    }

    private void cleanup() {
        cleaning = true;
        denied = null;
        withoutChunkRequests = null;
        if (connected) {
            add("restore the smoke client session", () -> {
                session.disconnect();
                session.clearConversation();
                session.scope = originalScope;
                session.design().automatic(originalAutomatic);
                session.anchors().clear();
            });
        }
        if (seeded) {
            server("clear only the probe's cells", level -> {
                for (var cell : fixtureCells()) {
                    if (level.getBlockEntity(cell) instanceof BarrelBlockEntity barrel) {
                        barrel.clearContent();
                    }
                    level.setBlock(cell, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
                level.setBlock(EDGE, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                level.getChunkSource().removeRegionTicket(edgeTicket, EDGE_CHUNK, 0, EDGE_CHUNK.toLong());
            });
        }
        add("delete unique probe files", () -> files.forEach(file -> {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }));
    }

    private Path newFile(String format, String name) {
        var file = AxiomArchive.resolve(game, fileArgs("inspect", format, name), false).file();
        require(Files.notExists(file), "fixture file already exists: " + file);
        files.add(file);
        return file;
    }

    private JsonObject fileArgs(String op, String format, String name) {
        var args = new JsonObject();
        args.addProperty("op", op);
        args.addProperty("format", format);
        args.addProperty("name", prefix + "-" + name);
        return args;
    }

    private JsonObject export(String format, String name, BlockPos from, BlockPos to, boolean preview,
            boolean contents) {
        var args = fileArgs("export", format, name);
        args.add("from", Values.point(from));
        args.add("to", Values.point(to));
        var options = new JsonObject();
        options.addProperty("preview", preview);
        options.addProperty("contents", contents);
        args.add("options", options);
        return args;
    }

    private JsonObject imported(String format, String name, int row, boolean contents) {
        var args = fileArgs("import", format, name);
        args.add("at", Values.point(target.south(row)));
        var options = new JsonObject();
        options.addProperty("contents", contents);
        args.add("options", options);
        return args;
    }

    private void imported(String format, String name, int row, boolean contents, int parts, int blocks) {
        tool("stage " + format + " file " + name, "structure", imported(format, name, row, contents),
                r -> receipt(r, parts, blocks));
    }

    private void adjacentPair(String format, String name, int row, boolean contents) {
        var args = imported(format, name, row, contents);
        add("stage " + format + " file " + name, () -> {
            // Native formats may place adjacent cells on opposite sides of a source section boundary.
            var region = AxiomArchive.resolve(game, args, false).read().region();
            require(region.min().east().equals(region.max()), "Expected a two-cell row in " + name);
            int parts = (region.min().getX() >> 4) == (region.max().getX() >> 4) ? 1 : 2;
            call("structure", args, r -> receipt(r, parts, 2));
        });
    }

    private void receipt(JsonObject reply, int parts, int blocks) {
        require(!reply.has("error") && "preview".equals(Values.text(reply, "phase", ""))
                && number(reply, "uploadedParts") == parts && number(reply, "planned") == blocks, reply);
        require(actions.put(Values.required(reply, "action"), blocks) == null, "an import reused a receipt");
    }

    private static CompoundTag legacy() {
        var root = new CompoundTag();
        root.putString("Materials", "Alpha");
        root.putShort("Width", (short) 2);
        root.putShort("Height", (short) 1);
        root.putShort("Length", (short) 1);
        root.putByteArray("Blocks", new byte[]{53, 1});
        root.putByteArray("Data", new byte[]{0, 0});
        root.put("Entities", new ListTag());
        root.put("TileEntities", new ListTag());
        return root;
    }

    private static CompoundTag oldSponge() {
        var root = new CompoundTag();
        root.putInt("Version", 2);
        root.putInt("DataVersion", 2586); // 1.16.5, before grass_path was renamed.
        root.putShort("Width", (short) 1);
        root.putShort("Height", (short) 1);
        root.putShort("Length", (short) 1);
        root.putIntArray("Offset", new int[]{0, 0, 0});
        root.putInt("PaletteMax", 1);
        var palette = new CompoundTag();
        palette.putInt("minecraft:grass_path", 0);
        root.put("Palette", palette);
        root.putByteArray("BlockData", new byte[]{0});
        root.put("BlockEntities", new ListTag());
        return root;
    }

    private CompoundTag litematic() {
        var root = new CompoundTag();
        root.putInt("Version", 6);
        root.putInt("SubVersion", 1);
        root.putInt("MinecraftDataVersion", Structures.currentVersion());
        var size = xyz(2, 1, 1);
        var meta = new CompoundTag();
        meta.putString("Name", "Native structure smoke");
        meta.putString("Author", "Atelier smoke");
        meta.putString("Description", "Two states and a real inventory");
        meta.putInt("RegionCount", 1);
        meta.putInt("TotalBlocks", 2);
        meta.putInt("TotalVolume", 2);
        meta.put("EnclosingSize", size);
        root.put("Metadata", meta);
        var region = new CompoundTag();
        region.put("Position", xyz(0, 0, 0));
        region.put("Size", size);
        var palette = new ListTag();
        palette.add(NbtUtils.writeBlockState(stairs()));
        palette.add(NbtUtils.writeBlockState(barrel()));
        region.put("BlockStatePalette", palette);
        region.putLongArray("BlockStates", new long[]{4});
        var entities = new ListTag();
        var inventory = cargo.copy();
        inventory.putInt("x", 1);
        inventory.putInt("y", 0);
        inventory.putInt("z", 0);
        entities.add(inventory);
        region.put("TileEntities", entities);
        region.put("Entities", new ListTag());
        region.put("PendingBlockTicks", new ListTag());
        region.put("PendingFluidTicks", new ListTag());
        var regions = new CompoundTag();
        regions.put("Room", region);
        root.put("Regions", regions);
        return root;
    }

    private CompoundTag template(int version, boolean contents) {
        var root = new CompoundTag();
        root.putInt("DataVersion", version);
        root.put("size", Structures.vector(new BlockPos(17, 1, 1)));
        var palette = new ListTag();
        var stone = Blocks.STONE.defaultBlockState();
        palette.add(NbtUtils.writeBlockState(contents ? stairs() : stone));
        if (contents) {
            palette.add(NbtUtils.writeBlockState(barrel()));
        }
        root.put("palette", palette);
        var blocks = new ListTag();
        var first = new CompoundTag();
        first.put("pos", Structures.vector(BlockPos.ZERO));
        first.putInt("state", 0);
        blocks.add(first);
        var last = new CompoundTag();
        last.put("pos", Structures.vector(new BlockPos(16, 0, 0)));
        last.putInt("state", contents ? 1 : 0);
        if (contents) {
            last.put("nbt", cargo.copy());
        }
        blocks.add(last);
        root.put("blocks", blocks);
        root.put("entities", new ListTag());
        return root;
    }

    private static CompoundTag xyz(int x, int y, int z) {
        var pos = new CompoundTag();
        pos.putInt("x", x);
        pos.putInt("y", y);
        pos.putInt("z", z);
        return pos;
    }

    private static BlockState stairs() {
        return Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
    }

    private static BlockState barrel() {
        return Blocks.BARREL.defaultBlockState().setValue(BarrelBlock.FACING, Direction.NORTH);
    }

    private static String encode(CompoundTag tag) {
        try (var out = new ByteArrayOutputStream()) {
            NbtIo.writeCompressed(tag, out);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] bytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path file, CompoundTag tag) {
        try {
            Files.createDirectories(file.getParent());
            try (var out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                NbtIo.writeCompressed(tag, out);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static JsonObject parse(String args) {
        return JsonParser.parseString(args).getAsJsonObject();
    }

    private void tool(String stage, String name, JsonObject args, Consumer<JsonObject> check) {
        tool(stage, name, args, ignored -> {
        }, check);
    }

    private void tool(String stage, String name, JsonObject args, Consumer<JsonObject> update,
            Consumer<JsonObject> check) {
        add(stage, () -> {
            var copy = args.deepCopy();
            update.accept(copy);
            call(name, copy, check);
        });
    }

    private void call(String name, JsonObject args, Consumer<JsonObject> check) {
        CompletableFuture<JsonObject> response;
        try {
            response = session.invoke("atelier_" + name, args).thenApply(reply -> {
                var text = reply.getAsJsonArray("content").get(0).getAsJsonObject();
                return parse(Values.required(text, "text"));
            });
        } catch (IllegalArgumentException | IllegalStateException deniedRequest) {
            response = CompletableFuture.completedFuture(Values.error(deniedRequest.getMessage()));
        }
        track(response, check);
    }

    private void server(String label, Consumer<ServerLevel> check) {
        add(label, () -> {
            var server = client.getSingleplayerServer();
            track(server.submit(() -> check.accept(server.overworld())), ignored -> {
            });
        });
    }

    private void add(String name, Runnable run) {
        steps.addLast(new Step(name, run));
    }

    private <T> void track(CompletableFuture<T> future, Consumer<T> check) {
        pending = future;
        receive = () -> check.accept(future.join());
    }

    private static boolean flag(JsonObject r, String key) {
        return Values.flag(r, key, false);
    }

    private static int number(JsonObject r, String key) {
        return r.has(key) ? r.get(key).getAsInt() : -1;
    }

    private static void require(boolean condition, Object detail) {
        if (!condition) {
            throw new AssertionError(detail);
        }
    }

    private record Step(String name, Runnable run) {
    }
}
