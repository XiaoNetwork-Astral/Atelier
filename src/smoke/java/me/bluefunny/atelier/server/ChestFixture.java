package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunkSection;

import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

abstract class ChestFixture {
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    Worksite site;
    ScratchSpace scratch;
    private HistoryStorage storage;
    private Path changedConfig;
    private byte[] previousConfig;

    final void open(ServerPlayer player) {
        scratch = new ScratchSpace();
        storage = new HistoryStorage();
        var peers = new HashMap<UUID, Worksite>();
        site = new Worksite(player, peers, storage, scratch);
        peers.put(player.getUUID(), site);
        site.retainHistory(true);
    }

    final void configureNbt(ServerPlayer player) throws IOException {
        var file = scratch.configurationPath();
        if (changedConfig == null) {
            if (Files.isSymbolicLink(file) || Files.isSymbolicLink(file.getParent())) {
                throw new IOException("Invalid scratch settings path");
            }
            previousConfig = Files.notExists(file, LinkOption.NOFOLLOW_LINKS) ? null : Files.readAllBytes(file);
            if (previousConfig == null) {
                // The first settings read may create the TOML file.
                changedConfig = file;
            }
        }
        var settings = scratch.manage(player, new JsonObject());
        require(Values.flag(settings, "allowed", false), "Host cannot configure real NBT editing: " + settings);
        var limits = settings.getAsJsonObject("limits");
        if (!Values.flag(limits, "nbtEdit", false) || count(limits, "perPlayer") == 0) {
            changedConfig = file;
            var args = new JsonObject();
            args.addProperty("op", "save");
            args.add("revision", settings.get("revision"));
            args.addProperty("nbtEdit", true);
            args.addProperty("acceptNbtRisk", true);
            args.addProperty("perPlayer", Math.max(1, count(limits, "perPlayer")));
            require(Values.flag(scratch.manage(player, args), "allowed", false), "NBT settings were not accepted");
        }
        scratch.requireNbt(player);
    }

    final void closeWork() {
        try {
            if (site != null) {
                site.close();
            }
        } finally {
            site = null;
            if (storage != null) {
                storage.close();
                storage = null;
            }
            if (scratch != null) {
                scratch.leave(null);
                scratch = null;
            }
        }
    }

    final void restoreConfig() throws IOException {
        if (changedConfig != null) {
            if (previousConfig == null) {
                Files.deleteIfExists(changedConfig);
            } else {
                Files.write(changedConfig, previousConfig);
            }
            changedConfig = null;
        }
    }

    static String savedName(ServerLevel level, String name) {
        return Component.Serializer.toJson(Component.literal(name), level.registryAccess());
    }

    static JsonObject namePatch(ServerLevel level, String name) {
        var path = new JsonArray();
        path.add("CustomName");
        var entry = new JsonObject();
        entry.add("path", path);
        entry.addProperty("value", StringTag.valueOf(savedName(level, name)).toString());
        var entries = new JsonArray();
        entries.add(entry);
        var patch = new JsonObject();
        patch.add("set", entries);
        return patch;
    }

    static final class Pair {
        final BlockPos west;
        final BlockPos east;
        final UUID conversation = UUID.randomUUID();
        final UUID marker = UUID.randomUUID();
        final UUID original = UUID.randomUUID();
        final UUID review = UUID.randomUUID();
        ObservedBlock before;
        ObservedBlock companion;
        ObservedBlock built;
        LevelChunkSection oldSection;
        long companionRevision;
        boolean placed;

        Pair(BlockPos west) {
            this.west = west;
            east = west.east();
        }

        void place(ServerLevel level) {
            require(level.isEmptyBlock(west) && level.isEmptyBlock(east), "Occupied chest fixture at " + west);
            placed = true;
            var base = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
            require(level.setBlock(west, base.setValue(ChestBlock.TYPE, ChestType.LEFT), FLAGS)
                    && level.setBlock(east, base.setValue(ChestBlock.TYPE, ChestType.RIGHT), FLAGS),
                    "Could not place double chest at " + west);
            put(chest(level, west), Items.DIAMOND, 4);
            put(chest(level, east), Items.GOLD_INGOT, 7);
            before = observe(level, west);
            companion = observe(level, east);
            companionRevision = companion.revision();
            oldSection = section(level);
        }

        void claim(ServerPlayer player, Worksite site, BlockBox area) {
            var claim = args();
            claim.addProperty("task", UUID.randomUUID().toString());
            var region = Values.box(area);
            region.addProperty("id", 1);
            var regions = new JsonArray();
            regions.add(region);
            claim.add("regions", regions);
            site.claimSelection(player, claim);
        }

        JsonObject patch(BlockPos pos, UUID request, String item) {
            var patch = args();
            patch.addProperty("request", request.toString());
            patch.addProperty("review", review.toString());
            patch.addProperty("op", "patch");
            patch.add("at", Values.point(pos));
            patch.add("nbt", JsonParser.parseString("""
                    {"set":[{"path":["Items"],"value":"[{Slot:0b,id:'minecraft:%s',count:3}]"}]}
                    """.formatted(item)));
            return patch;
        }

        JsonObject args() {
            var args = new JsonObject();
            args.addProperty("conversation", conversation.toString());
            args.addProperty("agent", "Inventory@" + conversation);
            return args;
        }

        JsonObject point() {
            var args = args();
            args.addProperty("marker", marker.toString());
            args.addProperty("restoreDraft", false);
            return args;
        }

        JsonObject design() {
            var args = args();
            args.addProperty("version", review.toString());
            args.add("actions", AtelierPackets.designActions(Set.of(original.toString())));
            return args;
        }

        LevelChunkSection section(ServerLevel level) {
            var chunk = level.getChunkAt(east);
            return chunk.getSection(chunk.getSectionIndex(east.getY()));
        }

        void reopened(ServerLevel level, boolean changed) {
            require(section(level) != oldSection, "Companion reused its live revision container");
            oldSection = null;
            var restored = observe(level, east);
            require((restored.revision() != companion.revision()) == changed,
                    "Wrong persisted companion revision at " + east + ": " + restored.revision()
                            + ", original " + companion.revision());
            companionRevision = restored.revision();
            require(observe(level, west).equals(built), "Written half was not recovered at " + west);
            check(level, true);
        }

        void check(ServerLevel level, boolean edited) {
            var other = observe(level, east);
            require(other.image().equals(companion.image()) && other.revision() == companionRevision,
                    "Read-only companion was changed at " + east);
            var target = edited ? built : before;
            require(observe(level, west).image().equals(target.image()),
                    "Unexpected chest state or contents at " + west);
        }

        void remove(ServerLevel level) {
            if (placed) {
                remove(level, west);
                remove(level, east);
                placed = false;
            }
        }

        private static void remove(ServerLevel level, BlockPos pos) {
            if (level.getBlockEntity(pos) instanceof ChestBlockEntity chest) {
                chest.clearContent();
            }
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), FLAGS);
        }
    }

    static ObservedBlock observe(ServerLevel level, BlockPos pos) {
        return ObservedBlock.read(level.getChunkAt(pos), pos);
    }

    static ChestBlockEntity chest(ServerLevel level, BlockPos pos) {
        if (level.getBlockEntity(pos) instanceof ChestBlockEntity chest) {
            return chest;
        }
        throw new AssertionError("Missing vanilla chest entity at " + pos);
    }

    static void put(ChestBlockEntity chest, Item item, int count) {
        chest.setItem(0, new ItemStack(item, count));
        chest.setChanged();
    }

    static int count(JsonObject result, String name) {
        require(result.has(name), "Missing " + name + ": " + result);
        return result.get(name).getAsInt();
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
