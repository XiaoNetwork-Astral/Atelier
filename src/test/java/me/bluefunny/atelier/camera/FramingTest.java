package me.bluefunny.atelier.camera;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

class FramingTest {
    private static final BlockBox SCENE = BlockBox.of(new BlockPos(-15, 58, -15), new BlockPos(15, 78, 15));
    private static final BlockBox DECK = BlockBox.of(new BlockPos(-2, 64, -9), new BlockPos(2, 64, 9));

    @Test
    void looksAlongTheUnobstructedSideOfTheBridge() {
        var planner = new Framing(SCENE, DECK, pos -> DECK.contains(pos) || pos.getX() == 4 ? 1 : 0);
        var visible = planner.choose(options("side"));
        assertTrue(visible.camera().eye().x < -2);
        assertEquals(1, visible.visible());
        assertFalse(visible.clipped());
        assertEquals(0, planner.choose(options("east")).visible());
    }

    @Test
    void doesNotReportMissingDataAsAnOpenView() {
        var planner = new Framing(SCENE, DECK, pos -> pos.getX() < -3 ? -1 : 0);
        var west = planner.choose(options("west"));
        assertEquals(1, west.unknown());
        assertEquals(0, west.visible());
        assertTrue(planner.choose(options("side")).camera().eye().x > 2);
    }

    @Test
    void adaptsToTheSubjectAndFitsEveryCorner() {
        var small = new Framing(SCENE, BlockBox.of(BlockPos.ZERO.above(64)), pos -> 1);
        var large = new Framing(SCENE, SCENE, pos -> 1);
        var shot = large.choose(options("auto"));
        assertFalse(shot.clipped());
        assertTrue(shot.camera().width() > small.choose(options("auto")).camera().width());
        assertTrue(shot.camera().width() * shot.camera().height() <= 2097152);
        assertTrue(shot.candidates() > 1 && shot.candidates() <= 8);
        assertTrue(shot.rays() <= 168);
        var plan = large.choose(options("plan"));
        assertTrue(plan.camera().orthoWidth() > 31);
        assertFalse(plan.clipped());
    }

    @Test
    void retainsAnExplicitFramingEvenIfItCropsTheTarget() {
        var planner = new Framing(SCENE, DECK, pos -> 0);
        var exact = planner.choose(new Framing.Options("auto", "auto", new Vec3(0, 66, 0),
                new Vec3(0, 64, 0), 30, 0, 800, 600));
        assertEquals(66, exact.camera().eye().y);
        assertEquals(800, exact.camera().width());
        assertEquals(600, exact.camera().height());
        assertEquals(0, exact.candidates());
        assertEquals(0, exact.rays());
        assertTrue(exact.clipped());
        assertThrows(IllegalArgumentException.class, () -> new Framing(DECK, SCENE, pos -> 0));
    }

    @Test
    void considersInternalOcclusionWhenChoosingBetweenFacingSurfaces() {
        var subject = BlockBox.of(new BlockPos(-8, 62, -10), new BlockPos(8, 69, 10));
        var faces = List.of(new SurfaceQuality.Face(new Vec3(1, 65, 0), new Vec3(1, 0, 0), 1),
                new SurfaceQuality.Face(new Vec3(-1, 65, 0), new Vec3(-1, 0, 0), 1));
        var planner = new Framing(SCENE, subject, pos -> subject.contains(pos) && pos.getX() == 4 ? 1 : 0, faces);
        assertTrue(planner.choose(options("side")).camera().eye().x < 0);
        assertTrue(planner.choose(options("east")).visible() < planner.choose(options("west")).visible());
    }

    @Test
    void reportsSightlinesBeyondTheTraversalBudgetAsUnknown() {
        var scene = BlockBox.of(new BlockPos(-1000, 64, -8), new BlockPos(1000, 68, 8));
        var target = BlockBox.of(new BlockPos(0, 66, 0));
        var shot = new Framing(scene, target, pos -> 0).choose(options("east"));
        assertEquals(1, shot.unknown());
        assertEquals(0, shot.visible());
    }

    private static Framing.Options options(String view) {
        return new Framing.Options(view, "auto", null, null, 46, 0, 0, 0);
    }
}
