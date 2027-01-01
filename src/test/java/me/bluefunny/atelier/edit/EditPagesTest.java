package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Support;
import me.bluefunny.atelier.network.ProjectionWire;

final class EditPagesTest {
    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void draftRestoreAndPackedHistoryDistinguishLiveAndProjectedSupport() {
        var anchor = new BlockPos(48, 63, 0);
        var observed = ground();
        var live = edit(new BlockPos(0, 64, 0), new Support(anchor, observed));
        var projected = edit(new BlockPos(16, 64, 0),
                new Support(anchor, observed, Blocks.STONE.defaultBlockState()));
        var input = List.of(projected, live);

        try (var storage = new HistoryStorage(1)) {
            var small = action(input);
            small.storage(storage);
            var packed = small.draftSnapshot();
            List<Edit> snapshot;
            try (var pages = EditPages.store(input)) {
                var large = action(pages);
                large.storage(storage);
                snapshot = large.draftSnapshot();
            }

            assertEquals(input, packed);
            assertTrue(((EditPages) snapshot).hasProjectedSupports());
            try (var restored = EditPages.store(snapshot)) {
                assertEquals(live, restored.find(live.pos()));
                assertEquals(projected, restored.find(projected.pos()));
                assertTrue(restored.hasProjectedSupports());
                assertTrue(action(restored).references(List.of(BlockBox.of(anchor))));
            }
        }
    }

    @Test
    void mergingAndClippingSectionsRetainsOnlySupportForSurvivingEdits() {
        var anchor = new BlockPos(48, 63, 0);
        var obsoleteAnchor = anchor.east(16);
        var observed = ground();
        var live = edit(new BlockPos(1, 64, 0), new Support(anchor, observed));
        var obsolete = edit(live.pos().east(),
                new Support(obsoleteAnchor, observed, Blocks.STONE.defaultBlockState()));
        var added = edit(obsolete.pos().east(), new Support(anchor, observed, Blocks.STONE.defaultBlockState()));
        var backfilled = edit(live.pos().east(16), new Support(anchor, observed, Blocks.GLASS.defaultBlockState()));
        var plain = edit(live.pos().east(32), null);
        try (var original = EditPages.store(List.of(plain, obsolete, backfilled, live));
                var merge = original.new Revision()) {
            merge.apply(SectionPos.asLong(added.pos()), Map.of(added.pos(), added));
            assertEquals(added, merge.find(added.pos()));
            while (merge.copyNext()) {
                // Refill untouched sections one at a time.
            }

            var action = action(merge.finish());
            try {
                action.stage(UUID.randomUUID());
                assertTrue(action.referenceCells().contains(obsoleteAnchor));
                clip(action, obsolete.pos());

                var result = action.pages();
                assertNull(result.find(obsolete.pos()));
                for (var edit : List.of(live, added, backfilled, plain)) {
                    assertEquals(edit, result.find(edit.pos()));
                }
                assertTrue(result.hasProjectedSupports());
                assertTrue(action.referenceCells().contains(anchor));
                assertFalse(action.referenceCells().contains(obsoleteAnchor));
                assertFalse(action.references(List.of(BlockBox.of(obsoleteAnchor))));

                clip(action, added.pos(), backfilled.pos());
                assertFalse(action.pages().hasProjectedSupports());
                assertEquals(live, action.pages().find(live.pos()));
                assertTrue(action.referenceCells().contains(anchor));
            } finally {
                action.releaseStorage();
            }
        }
    }

    @Test
    void overviewMasksSeparateRealBiomePaintFromBlockEditsAndGuards() {
        var start = new BlockPos(-16, 64, 16);
        var air = BlockImage.of(Blocks.AIR.defaultBlockState()).withBiome(Biomes.PLAINS);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState()).withBiome(Biomes.PLAINS);
        var door = BlockImage.of(Blocks.OAK_DOOR.defaultBlockState()).withBiome(Biomes.PLAINS);
        var chest = BlockImage.of(Blocks.CHEST.defaultBlockState()).withBiome(Biomes.PLAINS);
        var data = new CompoundTag();
        data.putString("CustomName", "Private contents");
        var chestWithData = new BlockImage(chest.state(), data, Biomes.DESERT);
        var paintAir = start;
        var paintDoor = start.east();
        var removal = start.east(2);
        var removalAndPaint = start.east(3);
        var placement = start.east(4);
        var nbtAndPaint = start.east(5);
        var guard = start.east(6);
        try (var edits = EditPages.store(List.of(projected(paintAir, air, air.withBiome(Biomes.DESERT)),
                projected(paintDoor, door, door.withBiome(Biomes.DESERT)), projected(removal, stone, air),
                projected(removalAndPaint, stone, air.withBiome(Biomes.DESERT)), projected(placement, air, stone),
                projected(nbtAndPaint, chest, chestWithData), projected(guard, door, door)))) {
            var page = edits.pages().getFirst();
            var event = new JsonObject();
            ProjectionWire.overview(event, edits, page);
            var visible = localMask(paintAir, paintDoor, removal, removalAndPaint, placement, nbtAndPaint);
            assertEquals(visible, wireMask(event, "coverage"));
            assertEquals(visible, ProjectionWire.coverage(edits, page));
            assertEquals(localMask(removal, removalAndPaint), wireMask(event, "removed"));
            assertEquals(localMask(paintAir, paintDoor), wireMask(event, "biomeOnly"));
            assertEquals(Set.of("coverage", "removed", "biomeOnly"), event.keySet());
            visible.set(SectionPos.sectionRelativePos(guard));
            assertEquals(visible, page.cells());
        }
    }

    @Test
    void uniformOverviewRetainsPlainMasksAndSeparatesAirRepaints() {
        var air = BlockImage.of(Blocks.AIR.defaultBlockState());
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var paintAir = BlockPos.ZERO;
        var removal = paintAir.east();
        var plainRemoval = paintAir.east(16);
        var plainPlacement = paintAir.east(32);
        try (var edits = EditPages.store(List.of(projected(paintAir, air, air.withBiome(Biomes.DESERT)),
                projected(removal, stone, air), projected(plainRemoval, stone, air),
                projected(plainPlacement, air, stone)))) {
            var linked = overviewAt(edits, paintAir);
            assertEquals(localMask(paintAir, removal), wireMask(linked, "coverage"));
            assertEquals(localMask(removal), wireMask(linked, "removed"));
            assertEquals(localMask(paintAir), wireMask(linked, "biomeOnly"));

            var removed = overviewAt(edits, plainRemoval);
            var removalMask = localMask(plainRemoval);
            assertEquals(removalMask, wireMask(removed, "removed"));
            assertEquals(removalMask, wireMask(removed, "coverage"));
            var placed = overviewAt(edits, plainPlacement);
            assertEquals(localMask(plainPlacement), wireMask(placed, "coverage"));
            assertTrue(wireMask(placed, "removed").isEmpty());
            assertFalse(removed.has("biomeOnly"));
            assertFalse(placed.has("biomeOnly"));
        }
    }

    private static Edit projected(BlockPos pos, BlockImage before, BlockImage target) {
        return new Edit(pos, new ObservedBlock(before, 1L), target);
    }

    private static JsonObject overviewAt(EditPages edits, BlockPos pos) {
        var event = new JsonObject();
        ProjectionWire.overview(event, edits, edits.page(SectionPos.asLong(pos)));
        return event;
    }

    private static BitSet wireMask(JsonObject event, String field) {
        return BitSet.valueOf(Base64.getDecoder().decode(event.get(field).getAsString()));
    }

    private static BitSet localMask(BlockPos... positions) {
        var cells = new BitSet();
        for (var pos : positions) {
            cells.set(SectionPos.sectionRelativePos(pos));
        }
        return cells;
    }

    private static void clip(BuildAction action, BlockPos... positions) {
        var removed = new SectionCells();
        for (var pos : positions) {
            removed.add(pos);
        }
        try (var clip = action.new Revision(removed, null)) {
            while (clip.advance()) {
                // Apply the normal per-section preview revision.
            }
            clip.install();
        }
    }

    private static ObservedBlock ground() {
        return new ObservedBlock(BlockImage.of(Blocks.DIRT.defaultBlockState()), 77L);
    }

    private static Edit edit(BlockPos pos, Support support) {
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 3L);
        return new Edit(pos, before, BlockImage.of(Blocks.COBBLESTONE.defaultBlockState()), support);
    }

    private static BuildAction action(List<Edit> edits) {
        return new BuildAction(UUID.randomUUID(), UUID.randomUUID(), "Agent", "Preview", 1, edits, Map.of());
    }
}
