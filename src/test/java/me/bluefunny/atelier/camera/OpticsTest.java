package me.bluefunny.atelier.camera;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.camera.RasterCamera.View;
import me.bluefunny.atelier.camera.SurfaceQuality.Face;

class OpticsTest {
    private static final double EPSILON = 1e-8;
    private static final Vec3 FRONT = new Vec3(0, 0, 1);
    private static final Orientation IDENTITY = Orientation.look(new Vec3(0, 0, -1));

    @Test
    void cameraCanTurnAndRollEvenWhenLookingStraightDown() {
        var mc = Orientation.minecraft(0, 0, 0);
        assertEquals(1, mc.forward().z, EPSILON);
        assertEquals(-1, mc.right().x, EPSILON);
        assertEquals(-1, Orientation.minecraft(90, 0, 0).forward().x, EPSILON);
        var pole = Orientation.minecraft(0, 90, 90);
        assertEquals(-1, pole.forward().y, EPSILON);
        assertEquals(1, pole.right().z, EPSILON);
        assertEquals(1, pole.up().x, EPSILON);
        assertEquals(-1, IDENTITY.forward().z, EPSILON);
    }

    @Test
    void aSixtyDegreeSurfaceLosesHalfItsShortAxisDetail() {
        for (double ortho : new double[]{0, 20}) {
            var camera = new View(Vec3.ZERO, IDENTITY, 90, ortho, 1000, 1000);
            var center = new Vec3(0, 0, -10);
            var front = sample(camera, center, FRONT);
            var inclined = sample(camera, center, new Vec3(Math.sqrt(0.75), 0, 0.5));
            assertEquals(50, front.shortAxis(), EPSILON);
            assertEquals(25, inclined.shortAxis(), EPSILON);
            assertEquals(front.area() / 2, inclined.area(), EPSILON);
            assertEquals(0, sample(camera, center, new Vec3(1, 0, 0)).area());
            assertEquals(0, sample(camera, center, FRONT.scale(-1)).area());
        }
    }

    @Test
    void offAxisPerspectiveIsDifferentFromOrthographicForeshortening() {
        var pose = new Vec3(5, 0, -10);
        var wall = new Vec3(-1, 0, 0);
        var view = new View(Vec3.ZERO, IDENTITY, 90, 0, 1000, 1000);
        assertEquals(25, sample(view, pose, wall).shortAxis(), EPSILON);
        var ortho = new View(Vec3.ZERO, IDENTITY, 90, 20, 1000, 1000);
        assertEquals(0, sample(ortho, pose, wall).shortAxis());
    }

    @Test
    void oneThinEdgeDoesNotDominateButLargeSlantedFacesIncreaseResolution() {
        var area = BlockBox.of(new BlockPos(-8, -4, -10), new BlockPos(8, 4, -10));
        var center = new Vec3(0, 0, -9);
        var head = new Face(center, FRONT, 1);
        var slant = new Face(center, new Vec3(Math.sqrt(0.96), 0, 0.2), 1);
        var options = new Framing.Options("auto", "auto", Vec3.ZERO, null, IDENTITY, 65, 0, 0, 0);
        var straight = new Framing(area, area, pos -> 0, List.of(head)).choose(options);
        var mixed = new Framing(area, area, pos -> 0, List.of(head, slant)).choose(options);
        var tilted = new Framing(area, area, pos -> 0, List.of(slant)).choose(options);
        assertEquals(straight.camera().width(), mixed.camera().width());
        assertTrue(tilted.camera().width() > straight.camera().width());
        assertFalse(tilted.clipped());
    }

    private static SurfaceQuality.Footprint sample(View view, Vec3 center, Vec3 normal) {
        return SurfaceQuality.footprint(view,
                new Face(center, normal, 1));
    }
}
