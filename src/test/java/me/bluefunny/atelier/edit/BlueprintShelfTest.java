package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.Bootstrap;

final class BlueprintShelfTest {
    private static final UUID OWNER = new UUID(0, 1);
    private static final UUID OTHER = new UUID(0, 2);
    private static final BlockPos ONE = new BlockPos(1, 1, 1);

    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void directoryDeltasContainLatestRevisionsWithoutOtherPrefixes() throws IOException {
        var shelf = new BlueprintShelf();
        var page = single("minecraft:stone");
        long first = publish(shelf, OWNER, "房屋/first", 0, page);
        long baseline = publish(shelf, OTHER, "房屋群/other", 0, page);
        var directory = new JsonObject();
        directory.addProperty("directory", "房屋");
        var full = shelf.list(OWNER, directory);
        assertTrue(full.get("replace").getAsBoolean());
        assertEquals(baseline, full.get("catalog").getAsLong());
        assertEquals(List.of("房屋/first"), paths(full));

        long replacement = publish(shelf, OWNER, "房屋/first", first, page);
        publish(shelf, OTHER, "房屋群/added", 0, page);
        long latest = publish(shelf, OTHER, "房屋/sub/second", 0, page);
        directory.addProperty("since", baseline);
        var delta = shelf.list(OWNER, directory);
        assertFalse(delta.get("replace").getAsBoolean());
        assertEquals(List.of("房屋/first", "房屋/sub/second"), paths(delta));
        var entries = delta.getAsJsonArray("entries");
        assertEquals(replacement, entries.get(0).getAsJsonObject().get("revision").getAsLong());
        assertFalse(entries.get(1).getAsJsonObject().get("mine").getAsBoolean());
        assertFalse(entries.get(1).getAsJsonObject().has("rows"));
        directory.addProperty("since", latest);
        assertEquals(List.of(), paths(shelf.list(OWNER, directory)));
    }

    @Test
    void continuationRequiresTheSameViewerQueryAndUnchangedCatalog() throws IOException {
        var shelf = new BlueprintShelf();
        var page = single("minecraft:stone");
        var expected = new ArrayList<String>();
        for (int i = 100; i < 140; i++) {
            String shared = "builds/" + i;
            expected.add(shared);
            publish(shelf, OWNER, shared, 0, page);
        }
        var args = new JsonObject();
        args.addProperty("directory", "builds");
        var first = shelf.list(OWNER, args);
        args.add("offset", first.get("nextOffset"));
        assertThrows(IllegalArgumentException.class, () -> shelf.list(OWNER, args));
        args.add("catalog", first.get("catalog"));
        var mixed = args.deepCopy();
        mixed.addProperty("directory", "elsewhere");
        assertThrows(IllegalArgumentException.class, () -> shelf.list(OWNER, mixed));
        var incremental = args.deepCopy();
        incremental.addProperty("since", 0);
        assertThrows(IllegalArgumentException.class, () -> shelf.list(OWNER, incremental));
        assertThrows(IllegalArgumentException.class, () -> shelf.list(OTHER, args));
        var second = shelf.list(OWNER, args);
        var all = new ArrayList<>(paths(first));
        all.addAll(paths(second));
        assertEquals(expected, all);
        assertFalse(second.has("nextOffset"));

        publish(shelf, OWNER, "unrelated", 0, page);
        assertThrows(IllegalArgumentException.class, () -> shelf.list(OWNER, args));
        args.remove("offset");
        args.remove("catalog");
        assertEquals(paths(first), paths(shelf.list(OWNER, args)));
    }

    @Test
    void concurrentCreateHasOneWinnerAndOnlyItsCurrentRevisionCanBeReplaced() throws Exception {
        var shelf = new BlueprintShelf();
        var stone = single("minecraft:stone");
        var air = single("minecraft:air");
        var start = new CountDownLatch(1);
        boolean ownerWon;
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> createAfter(start, shelf, OWNER, stone));
            var b = workers.submit(() -> createAfter(start, shelf, OTHER, air));
            start.countDown();
            ownerWon = a.get();
            assertNotEquals(ownerWon, b.get());
        }
        var owner = ownerWon ? OWNER : OTHER;
        var loser = ownerWon ? OTHER : OWNER;
        var originalPage = ownerWon ? stone : air;
        var replacementPage = ownerWon ? air : stone;
        var original = shelf.entry("race", 0);
        assertEquals(originalPage.data(), original.page(0).data());
        assertTrue(original.describe(owner, false).get("mine").getAsBoolean());
        long first = original.revision();
        assertThrows(IllegalArgumentException.class,
                () -> publish(shelf, loser, "race", first, replacementPage));
        long second = publish(shelf, owner, "race", first, replacementPage);
        assertEquals(first + 1, second);
        assertThrows(IllegalArgumentException.class, () -> publish(shelf, owner, "race", first, originalPage));
        assertThrows(IllegalArgumentException.class, () -> shelf.entry("race", first));
        assertEquals(originalPage.data(), original.page(0).data());
        assertEquals(replacementPage.data(), shelf.entry("race", second).page(0).data());
    }

    @Test
    void compressedSavePreservesImmutablePagesThumbnailAndRevision(@TempDir Path directory) throws IOException {
        var shelf = new BlueprintShelf();
        var input = compress(template("minecraft:air", new BlockPos(2, 1, 1), new BlockPos(1, 0, 0), null));
        String expectedData = Base64.getEncoder().encodeToString(input);
        var anchor = new BlockPos.MutableBlockPos(-1, 0, 0);
        var air = new BlueprintShelf.Page(anchor, input);
        var inventory = new CompoundTag();
        inventory.putString("id", "minecraft:barrel");
        var barrel = new BlueprintShelf.Page(new BlockPos(1, 0, 0),
                compress(template("minecraft:barrel", ONE, BlockPos.ZERO, inventory)));
        var pages = new ArrayList<>(List.of(air, barrel));
        var rows = new ArrayList<>(List.of("0Z"));
        var size = new BlockPos.MutableBlockPos(2, 1, 1);
        long revision = shelf.publish(OWNER, "存档/结构", 0, size, 2, true, pages, rows).get("revision").getAsLong();
        input[0] = 0;
        anchor.set(8, 8, 8);
        size.set(9, 9, 9);
        pages.clear();
        rows.set(0, "..");

        Path file = directory.resolve("shelf.dat");
        try (var output = Files.newOutputStream(file)) {
            NbtIo.writeCompressed(saved(shelf), output);
        }
        BlueprintShelf loaded;
        try (var encoded = Files.newInputStream(file)) {
            loaded = load(NbtIo.readCompressed(encoded, NbtAccounter.create(1024 * 1024)));
        }
        var entry = loaded.entry("存档/结构", revision);
        assertEquals(2, entry.parts());
        assertTrue(entry.contents());
        assertEquals(expectedData, entry.page(0).data());
        assertEquals(new BlockPos(-1, 0, 0), entry.page(0).at());
        assertEquals(barrel.data(), entry.page(1).data());
        var thumbnail = entry.describe(OTHER, true);
        assertEquals("0Z", thumbnail.getAsJsonArray("rows").get(0).getAsString());
        assertEquals("east,south", thumbnail.get("right,down").getAsString());
        assertEquals(2, thumbnail.getAsJsonArray("size").get(0).getAsInt());
        assertFalse(thumbnail.get("mine").getAsBoolean());
        assertEquals(revision + 1, publish(loaded, OTHER, "after-reload", 0, single("minecraft:stone")));
    }

    @Test
    void damagedSavedPageNeverBecomesAWritableEmptyCatalog() throws IOException {
        var shelf = new BlueprintShelf();
        var valid = single("minecraft:stone");
        publish(shelf, OWNER, "damaged", 0, valid);
        var data = saved(shelf);
        var first = (CompoundTag) data.getList("entries", Tag.TAG_COMPOUND).get(0);
        var part = (CompoundTag) first.getList("pages", Tag.TAG_COMPOUND).get(0);
        part.putByteArray("data", new byte[]{1, 2, 3});

        var damaged = load(data);
        assertThrows(IllegalStateException.class, () -> damaged.list(OWNER, new JsonObject()));
        assertThrows(IllegalStateException.class, () -> damaged.entry("damaged", 0));
        assertThrows(IllegalStateException.class, () -> publish(damaged, OWNER, "new", 0, valid));
        assertTrue(BlueprintShelf.CODEC.encodeStart(NbtOps.INSTANCE, damaged).error().isPresent());
    }

    @Test
    void incompatibleBlueprintSurvivesReloadButCannotSupplyPages() throws IOException {
        var shelf = new BlueprintShelf();
        var valid = single("minecraft:stone");
        long revision = publish(shelf, OWNER, "legacy", 0, valid);
        var data = saved(shelf);
        int older = Structures.currentVersion() - 1;
        var oldPage = new CompoundTag();
        oldPage.putInt("DataVersion", older);
        oldPage.putString("oldLayout", "not a current template");
        var first = (CompoundTag) data.getList("entries", Tag.TAG_COMPOUND).get(0);
        first.putInt("dataVersion", older);
        ((CompoundTag) first.getList("pages", Tag.TAG_COMPOUND).get(0)).putByteArray("data", compress(oldPage));

        var loaded = load(data);
        assertEquals(data, saved(loaded));
        var listing = loaded.list(OWNER, new JsonObject()).getAsJsonArray("entries");
        assertEquals(older, listing.get(0).getAsJsonObject().get("dataVersion").getAsInt());
        assertFalse(listing.get(0).getAsJsonObject().get("compatible").getAsBoolean());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> loaded.entry("legacy", revision))
                .getMessage().contains("incompatible"));
        assertEquals(revision + 1, publish(loaded, OWNER, "legacy", revision, valid));
    }

    private static List<String> paths(JsonObject result) {
        var paths = new ArrayList<String>();
        result.getAsJsonArray("entries")
                .forEach(entry -> paths.add(entry.getAsJsonObject().get("shared").getAsString()));
        return paths;
    }

    private static boolean createAfter(CountDownLatch start, BlueprintShelf shelf, UUID owner, BlueprintShelf.Page page)
            throws InterruptedException {
        start.await();
        try {
            publish(shelf, owner, "race", 0, page);
            return true;
        } catch (IllegalArgumentException alreadyExists) {
            return false;
        }
    }

    private static long publish(BlueprintShelf shelf, UUID owner, String shared, long expected,
            BlueprintShelf.Page page) {
        return shelf.publish(owner, shared, expected, ONE, 1, false, List.of(page), List.of("0"))
                .get("revision").getAsLong();
    }

    private static BlueprintShelf.Page single(String block) throws IOException {
        return new BlueprintShelf.Page(BlockPos.ZERO, compress(template(block, ONE, BlockPos.ZERO, null)));
    }

    private static CompoundTag template(String block, BlockPos size, BlockPos position, CompoundTag contents) {
        var root = new CompoundTag();
        root.putInt("DataVersion", Structures.currentVersion());
        root.put("size", Structures.vector(size));
        var state = new CompoundTag();
        state.putString("Name", block);
        var palette = new ListTag();
        palette.add(state);
        root.put("palette", palette);
        var cell = new CompoundTag();
        cell.put("pos", Structures.vector(position));
        cell.putInt("state", 0);
        if (contents != null) {
            cell.put("nbt", contents);
        }
        var blocks = new ListTag();
        blocks.add(cell);
        root.put("blocks", blocks);
        return root;
    }

    private static byte[] compress(CompoundTag data) throws IOException {
        var bytes = new ByteArrayOutputStream();
        NbtIo.writeCompressed(data, bytes);
        return bytes.toByteArray();
    }

    private static CompoundTag saved(BlueprintShelf shelf) {
        return (CompoundTag) BlueprintShelf.CODEC.encodeStart(NbtOps.INSTANCE, shelf).getOrThrow();
    }

    private static BlueprintShelf load(CompoundTag tag) {
        return BlueprintShelf.CODEC.parse(NbtOps.INSTANCE, tag).getOrThrow();
    }
}
