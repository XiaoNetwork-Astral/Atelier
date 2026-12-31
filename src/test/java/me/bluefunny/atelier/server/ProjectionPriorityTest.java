package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.server.ProjectionStream.Mode;
import me.bluefunny.atelier.server.ProjectionStream.Source;
import me.bluefunny.atelier.server.ProjectionStream.Tile;

final class ProjectionPriorityTest {
    private static final SelectionAccess ACCESS = new SelectionAccess(List.of(), List.of());
    private static final Vec3 EYE = new Vec3(8.5, 72.5, 8.5);
    private static final Vec3 EAST = new Vec3(1, 0, 0);
    private static final Vec3 UP = new Vec3(0, 1, 0);

    @BeforeAll
    static void initializeBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void ordersForwardSectionThenFocusThenDistanceWithoutPromotingDistantCoverage() {
        var positions = List.of(new BlockPos(8, 72, 40), new BlockPos(8, 72, -24), new BlockPos(-48, 72, 8),
                new BlockPos(80, 79, 15), new BlockPos(96, 72, 47), new BlockPos(160, 72, 8));
        var sources = new ArrayList<Source>();
        var enabled = new HashMap<UUID, Integer>();
        try {
            for (int i = 0; i < positions.size(); i++) {
                var source = source(i + 1, List.of(positions.get(i)), 1);
                sources.add(source);
                enabled.put(source.action().design(), 256);
            }

            // The ray only intersects the aimed section, not its sparse edit bounds or the section behind the eye.
            var tiles = ProjectionStream.select(sources, enabled, sources.get(4).action().design(), ACCESS, EYE,
                    EAST, 112);
            assertEquals(List.of(sources.get(3), sources.get(4), sources.get(0), sources.get(1), sources.get(2),
                    sources.get(5)), tiles.stream().map(Tile::source).toList());
            assertTrue(tiles.getLast().packet(true).get("distant").getAsBoolean());

            var switched = ProjectionStream.select(sources, enabled, sources.get(1).action().design(), ACCESS, EYE,
                    EAST, 112);
            assertEquals(sources.get(1), switched.get(1).source());
        } finally {
            sources.forEach(source -> source.action().releaseStorage());
        }
    }

    @Test
    void preservesImmediateDetailAtTheCellBudgetAndDoesNotPreferTheSky() {
        var near = new BlockPos(0, 64, 0);
        var aim = new BlockPos(128, 64, 0);
        var high = new BlockPos(0, 192, 0);
        var sections = new ArrayList<>(List.of(near, aim, high));
        for (int z = 16; z <= 112; z += 16) {
            sections.add(new BlockPos(0, 64, z));
        }
        var source = source(1, sections, 16);
        try {
            var design = source.action().design();
            var enabled = Map.of(design, 0);
            var east = ProjectionStream.select(List.of(source), enabled, design, ACCESS, EYE, EAST, 144);
            var sky = ProjectionStream.select(List.of(source), enabled, design, ACCESS, EYE, UP, 144);
            assertEquals(32768, detailedCells(east));
            assertEquals(32768, detailedCells(sky));
            assertEquals(Mode.DETAIL, tile(east, near).mode());
            assertEquals(Mode.DETAIL, tile(sky, near).mode());
            assertEquals(Mode.DETAIL, tile(east, aim).mode());
            assertEquals(Mode.OVERVIEW, tile(sky, aim).mode());
            assertEquals(Mode.OVERVIEW, tile(sky, high).mode());
            assertFalse(tile(sky, high).packet(true).has("distant"));
        } finally {
            source.action().releaseStorage();
        }
    }

    @Test
    void excludesTheWholeSourceWhenAReferenceBecomesPrivate() {
        var hidden = new BlockPos(96, 72, 8);
        var privateSource = source(1, List.of(new BlockPos(64, 72, 8), hidden), 1);
        var publicSource = source(2, List.of(new BlockPos(8, 72, 40)), 1);
        try {
            var restricted = new SelectionAccess(List.of(BlockBox.of(hidden)), List.of());
            var enabled = Map.of(privateSource.action().design(), 0, publicSource.action().design(), 0);
            var tiles = ProjectionStream.select(List.of(privateSource, publicSource), enabled,
                    privateSource.action().design(), restricted, EYE, EAST, 112);
            assertEquals(List.of(publicSource), tiles.stream().map(Tile::source).toList());
            assertEquals(Mode.DETAIL, tiles.getFirst().mode());
        } finally {
            privateSource.action().releaseStorage();
            publicSource.action().releaseStorage();
        }
    }

    private static int detailedCells(List<Tile> tiles) {
        return tiles.stream().filter(t -> t.mode() == Mode.DETAIL).mapToInt(t -> t.page().count()).sum();
    }

    private static Tile tile(List<Tile> tiles, BlockPos position) {
        long section = SectionPos.of(position).asLong();
        return tiles.stream().filter(t -> t.page().section() == section).findFirst().orElseThrow();
    }

    private static Source source(int number, List<BlockPos> positions, int size) {
        var before = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var after = BlockImage.of(Blocks.STONE.defaultBlockState());
        var edits = new ArrayList<Edit>();
        for (var pos : positions) {
            for (int x = 0; x < size; x++) {
                for (int y = 0; y < size; y++) {
                    for (int z = 0; z < size; z++) {
                        edits.add(new Edit(pos.offset(x, y, z), before, after));
                    }
                }
            }
        }
        var design = new UUID(0, number);
        var pages = EditPages.store(edits);
        var action = new BuildAction(design, new UUID(0, 1000), "MCP@" + design, "Draft", 1, pages, Map.of());
        action.stage(design);
        return new Source(action, action.pages(), number, true);
    }
}
