package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;

import me.bluefunny.atelier.axiom.AnnotationSpec;
import me.bluefunny.atelier.protocol.Values;

final class AnnotationLedgerTest {
    private static final UUID OWNER = new UUID(0, 1);
    private static final UUID OTHER = new UUID(0, 2);
    private static final UUID ID = new UUID(0, 3);

    @Test
    void independentDimensionSavesKeepIdentityAndContinueAfterDeletion(@TempDir Path directory) throws IOException {
        var overworld = new AnnotationLedger();
        var nether = new AnnotationLedger();
        var entrance = overworld.create(OWNER, ID, text("入口\n第二行"));
        var neighbor = overworld.create(OTHER, id(0), text("Keep"));
        var updated = overworld.replace(OWNER, ID, entrance.revision(), text("新入口\n第二行"));
        var netherItem = nether.create(OTHER, ID, text("Nether"));

        Path overworldData = directory.resolve("data");
        Path netherData = directory.resolve("DIM-1/data");
        var loadedOverworld = roundTrip(overworldData, overworld);
        var loadedNether = roundTrip(netherData, nether);
        var loadedItem = loadedOverworld.find(ID);
        assertEquals(ID, loadedItem.id());
        assertEquals(OWNER, loadedItem.owner());
        assertEquals(updated.revision(), loadedItem.revision());
        assertEquals(updated.spec().config(), loadedItem.spec().config());
        var loadedNetherItem = loadedNether.find(ID);
        assertEquals(OTHER, loadedNetherItem.owner());
        assertEquals(netherItem.spec().config(), loadedNetherItem.spec().config());
        assertEquals(netherItem.revision(), loadedNether.revision());
        assertNull(loadedNether.find(neighbor.id()));

        assertEquals(loadedItem, loadedOverworld.erase(OWNER, ID, updated.revision()));
        var afterErase = roundTrip(overworldData, loadedOverworld);
        assertNull(afterErase.find(ID));
        assertEquals(neighbor.spec().config(), afterErase.find(neighbor.id()).spec().config());
        assertEquals(updated.revision() + 1, afterErase.revision());
        var recreated = afterErase.create(OWNER, ID, entrance.spec());
        assertEquals(updated.revision() + 2, recreated.revision());
        assertThrows(IllegalArgumentException.class, () -> afterErase.erase(OWNER, ID, updated.revision()));
        assertEquals(recreated, afterErase.find(ID));
        assertEquals(netherItem.spec().config(), loadedNether.find(ID).spec().config());
    }

    @Test
    void concurrentEditsCannotOverwriteAndOtherOwnersCannotEditOrDelete() throws Exception {
        var ledger = new AnnotationLedger();
        var original = ledger.create(OWNER, ID, text("Original"));
        long expected = original.revision();
        var first = text("First");
        var second = text("Second");
        assertThrows(IllegalArgumentException.class, () -> ledger.create(OTHER, ID, first));
        assertThrows(IllegalArgumentException.class, () -> ledger.replace(OTHER, ID, expected, first));
        assertThrows(IllegalArgumentException.class, () -> ledger.erase(OTHER, ID, expected));
        assertThrows(IllegalArgumentException.class, () -> ledger.replace(OWNER, ID, 0, first));
        assertThrows(IllegalArgumentException.class, () -> ledger.erase(OWNER, ID, 0));
        assertEquals(original, ledger.find(ID));
        assertEquals(expected, ledger.revision());

        var start = new CountDownLatch(1);
        AnnotationLedger.Item winner;
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> replaceAfter(start, ledger, expected, first));
            var b = workers.submit(() -> replaceAfter(start, ledger, expected, second));
            start.countDown();
            var resultA = a.get();
            var resultB = b.get();
            assertNotEquals(resultA == null, resultB == null);
            winner = resultA != null ? resultA : resultB;
            assertEquals((resultA != null ? first : second).config(), winner.spec().config());
        }
        assertEquals(OWNER, winner.owner());
        assertEquals(ID, winner.id());
        assertEquals(expected + 1, ledger.revision());
        assertThrows(IllegalArgumentException.class, () -> ledger.erase(OWNER, ID, expected));
        assertEquals(List.of(winner), List.copyOf(ledger.entries()));
    }

    @Test
    void damagedSavedEntriesCannotBeReadWrittenOrErased() {
        var ledger = new AnnotationLedger();
        var first = ledger.create(OWNER, ID, text("First"));
        ledger.create(OTHER, id(0), text("Second"));

        var syntax = saved(ledger);
        savedItem(syntax, 0).putString("config", "{");
        var duplicateKey = saved(ledger);
        String valid = first.spec().config().toString();
        savedItem(duplicateKey, 0).putString("config", "{\"mode\":\"image\"," + valid.substring(1));
        var control = saved(ledger);
        var config = first.spec().config();
        config.addProperty("scope", "shared");
        savedItem(control, 0).putString("config", config.toString());
        var oversized = saved(ledger);
        savedItem(oversized, 0).putString("config", "x".repeat(8193));
        var repeatedIds = saved(ledger);
        savedItem(repeatedIds, 1).put("id", savedItem(repeatedIds, 0).get("id"));
        var repeatedRevisions = saved(ledger);
        savedItem(repeatedRevisions, 1).putLong("revision", first.revision());
        var futureRevision = saved(ledger);
        savedItem(futureRevision, 1).putLong("revision", ledger.revision() + 1);
        var badOwner = saved(ledger);
        savedItem(badOwner, 0).putIntArray("owner", new int[]{0, 1, 2});

        for (var data : List.of(syntax, duplicateKey, control, oversized, repeatedIds, repeatedRevisions,
                futureRevision, badOwner)) {
            var damaged = load(data);
            assertThrows(IllegalStateException.class, () -> damaged.find(ID));
            assertThrows(IllegalStateException.class, damaged::entries);
            assertThrows(IllegalStateException.class, () -> damaged.create(OWNER, id(1), first.spec()));
            assertThrows(IllegalStateException.class, () -> damaged.replace(OWNER, ID, first.revision(), first.spec()));
            assertThrows(IllegalStateException.class, () -> damaged.erase(OWNER, ID, first.revision()));
            assertTrue(AnnotationLedger.CODEC.encodeStart(NbtOps.INSTANCE, damaged).error().isPresent());
        }
    }

    @Test
    void ownerAndDimensionLimitsDoNotEvictEntriesAndEraseFreesCapacity() {
        var ledger = new AnnotationLedger();
        var spec = text("Shared");
        for (int i = 0; i < 32; i++) {
            ledger.create(owner(0), id(i), spec);
        }
        assertThrows(IllegalArgumentException.class, () -> ledger.create(owner(0), ID, spec));
        assertEquals(32, ledger.revision());
        for (int i = 32; i < 128; i++) {
            ledger.create(owner(i / 32), id(i), spec);
        }
        assertThrows(IllegalArgumentException.class, () -> ledger.create(owner(4), ID, spec));
        assertNull(ledger.find(ID));
        assertEquals(128, ledger.entries().size());
        assertEquals(128, ledger.revision());
        var first = ledger.find(id(0));
        var replacement = ledger.replace(owner(0), id(0), first.revision(), text("Edited at capacity"));
        assertEquals(replacement, ledger.erase(owner(0), id(0), replacement.revision()));
        assertEquals(replacement.revision() + 2, ledger.create(owner(0), ID, spec).revision());
        assertEquals(128, ledger.entries().size());
        assertNull(ledger.find(id(0)));
    }

    @Test
    void aggregateLimitChecksGrowthAfterReloadAndEraseFreesItsStorage() {
        var ledger = new AnnotationLedger();
        var small = ledger.create(OWNER, ID, text("Small"));
        var large = image(1600);
        var larger = image(1950);
        int count = (120_000 - small.spec().config().toString().length()) / large.config().toString().length();
        for (int i = 0; i < count; i++) {
            ledger.create(owner(i / 32), id(i), large);
        }
        var loaded = load(saved(ledger));
        assertThrows(IllegalArgumentException.class, () -> loaded.create(OTHER, id(count), large));
        assertThrows(IllegalArgumentException.class, () -> loaded.replace(OWNER, ID, small.revision(), larger));
        assertEquals(small.spec().config(), loaded.find(ID).spec().config());
        assertNull(loaded.find(id(count)));
        assertEquals(ledger.revision(), loaded.revision());

        var first = loaded.find(id(0));
        loaded.erase(first.owner(), first.id(), first.revision());
        var replacement = loaded.replace(OWNER, ID, small.revision(), large);
        assertEquals(large.config(), replacement.spec().config());
        assertEquals(ledger.revision() + 2, replacement.revision());
        assertEquals(count, loaded.entries().size());
    }

    @Test
    void exhaustedRevisionCannotWrapOrPartiallyMutate() {
        var ledger = new AnnotationLedger();
        var spec = text("Unchanged");
        var entry = ledger.create(OWNER, ID, spec);
        var data = saved(ledger);
        data.putLong("revision", Long.MAX_VALUE);
        var exhausted = load(data);
        assertThrows(IllegalArgumentException.class, () -> exhausted.create(OWNER, id(0), spec));
        assertThrows(IllegalArgumentException.class, () -> exhausted.replace(OWNER, ID, entry.revision(), text("New")));
        assertThrows(IllegalArgumentException.class, () -> exhausted.erase(OWNER, ID, entry.revision()));
        assertEquals(Long.MAX_VALUE, exhausted.revision());
        assertNull(exhausted.find(id(0)));
        var unchanged = exhausted.find(ID);
        assertEquals(spec.config(), unchanged.spec().config());
        assertEquals(entry.revision(), unchanged.revision());
    }

    private static AnnotationLedger.Item replaceAfter(CountDownLatch start, AnnotationLedger ledger, long revision,
            AnnotationSpec spec) throws InterruptedException {
        start.await();
        try {
            return ledger.replace(OWNER, ID, revision, spec);
        } catch (IllegalArgumentException rejected) {
            return null;
        }
    }

    private static UUID id(int index) {
        return new UUID(1, index);
    }

    private static UUID owner(int index) {
        return new UUID(2, index);
    }

    private static AnnotationSpec text(String text) {
        var config = centered("text");
        config.addProperty("text", text);
        return AnnotationSpec.parse(config);
    }

    private static AnnotationSpec image(int padding) {
        var config = centered("image");
        config.addProperty("url", "https://example.org/" + "a".repeat(padding));
        return AnnotationSpec.parse(config);
    }

    private static JsonObject centered(String mode) {
        var config = new JsonObject();
        config.addProperty("mode", mode);
        var points = new JsonArray();
        points.add(Values.point(new BlockPos(4, 65, -12)));
        config.add("points", points);
        return config;
    }

    private static CompoundTag saved(AnnotationLedger ledger) {
        return (CompoundTag) AnnotationLedger.CODEC.encodeStart(NbtOps.INSTANCE, ledger).getOrThrow();
    }

    private static CompoundTag savedItem(CompoundTag root, int index) {
        return (CompoundTag) root.getList("entries", Tag.TAG_COMPOUND).get(index);
    }

    private static AnnotationLedger load(CompoundTag tag) {
        return AnnotationLedger.CODEC.parse(NbtOps.INSTANCE, tag).getOrThrow();
    }

    private static AnnotationLedger roundTrip(Path directory, AnnotationLedger ledger) throws IOException {
        Path file = Files.createDirectories(directory).resolve("atelier_annotation_ledger.dat");
        try (var output = Files.newOutputStream(file)) {
            NbtIo.writeCompressed(saved(ledger), output);
        }
        try (var input = Files.newInputStream(file)) {
            return load(NbtIo.readCompressed(input, NbtAccounter.create(1024 * 1024)));
        }
    }
}
