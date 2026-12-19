package fi.alavesa.firearms;

import org.bukkit.block.BlockFace;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Tangent frames, surface footprints, the stage models and textures of the single-entity blood decals (the world-touching parts need a server). */
class BloodDecalTest {
    static final BlockFace[] FACES = {BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST};

    @Test
    void tangentFramesAreRightHandedOnEveryFace() {
        for (BlockFace f : FACES) {
            int[] u = SingleEntityBloodPuddleManager.uAxis(f), v = SingleEntityBloodPuddleManager.vAxis(f), n = SingleEntityBloodPuddleManager.normal(f);
            int[] cross = { u[1]*v[2] - u[2]*v[1], u[2]*v[0] - u[0]*v[2], u[0]*v[1] - u[1]*v[0] };
            assertArrayEquals(n, cross, f + ": U x V must be the normal");
            assertEquals(0, u[0]*v[0] + u[1]*v[1] + u[2]*v[2], f + ": U and V perpendicular");
        }
        assertArrayEquals(new int[]{0, 1, 0}, SingleEntityBloodPuddleManager.vAxis(BlockFace.NORTH), "texture-up on a wall is world up");
        assertArrayEquals(new int[]{0, 0, -1}, SingleEntityBloodPuddleManager.vAxis(BlockFace.UP), "texture-up on a floor is north");
    }

    @Test
    void frameQuaternionMapsModelAxesOntoTheTangentFrame() {
        for (BlockFace f : FACES) {
            Quaternionf q = SingleEntityBloodPuddleManager.frame(f);
            int[] u = SingleEntityBloodPuddleManager.uAxis(f), v = SingleEntityBloodPuddleManager.vAxis(f), n = SingleEntityBloodPuddleManager.normal(f);
            Vector3f x = q.transform(new Vector3f(1, 0, 0)), y = q.transform(new Vector3f(0, 1, 0)), z = q.transform(new Vector3f(0, 0, 1));
            assertEquals(u[0], x.x, 1e-5); assertEquals(u[1], x.y, 1e-5); assertEquals(u[2], x.z, 1e-5);
            assertEquals(v[0], y.x, 1e-5); assertEquals(v[1], y.y, 1e-5); assertEquals(v[2], y.z, 1e-5);
            assertEquals(n[0], z.x, 1e-5); assertEquals(n[1], z.y, 1e-5); assertEquals(n[2], z.z, 1e-5);
        }
    }

    @Test
    void footprintFollowsTheSupportingBoxesOnly() {
        // a fence: a 4 px post 1.5 blocks high + two arms 0.75..0.9375 high. The top at 1.5 is only the post.
        java.util.List<org.bukkit.util.BoundingBox> fence = java.util.List.of(
            new org.bukkit.util.BoundingBox(0.375, 0, 0.375, 0.625, 1.5, 0.625),
            new org.bukkit.util.BoundingBox(0.4375, 0.75, 0, 0.5625, 0.9375, 0.375));
        var top = SingleEntityBloodPuddleManager.footprint(fence, BlockFace.UP, 1.5);
        assertNotNull(top);
        assertEquals(0.25, top.su(), 1e-9, "4 px wide"); assertEquals(0.25, top.sv(), 1e-9);
        assertEquals(0.5, top.uc(), 1e-9); assertEquals(0.5, top.vc(), 1e-9);
        assertFalse(top.full()); assertTrue(top.usable());
        // a bottom slab: the whole face
        var slab = SingleEntityBloodPuddleManager.footprint(java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, 0.5, 1)), BlockFace.UP, 0.5);
        assertTrue(slab.full()); assertEquals(0.5, slab.coord(), 1e-12);
        // a stair (bottom, facing north): the lower step is full width, the back half; its top at 0.5 is only that half
        java.util.List<org.bukkit.util.BoundingBox> stair = java.util.List.of(
            new org.bukkit.util.BoundingBox(0, 0, 0, 1, 0.5, 1), new org.bukkit.util.BoundingBox(0, 0.5, 0.5, 1, 1, 1));
        var step = SingleEntityBloodPuddleManager.footprint(stair, BlockFace.UP, 0.5);
        assertEquals(1.0, step.su(), 1e-9, "full width");
        assertEquals(1.0, step.sv(), 1e-9, "the 0.5-high box spans the whole block: the tread hidden under the riser is still that box's top");
        var riser = SingleEntityBloodPuddleManager.footprint(stair, BlockFace.UP, 1.0);
        assertEquals(0.5, riser.sv(), 1e-9, "the upper step is half the depth");
        // a floor tile's V axis is north (-Z): the upper step (z 0.5..1, south) sits at v 0..0.5
        assertEquals(0.0, riser.v0(), 1e-9); assertEquals(0.5, riser.v1(), 1e-9);
        // a wall face: EAST, U = -Z. A box at z 0..0.25 (north end) is at u 0.75..1
        var wall = SingleEntityBloodPuddleManager.footprint(java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, 1, 0.25)), BlockFace.EAST, 1.0);
        assertEquals(0.75, wall.u0(), 1e-9); assertEquals(1.0, wall.u1(), 1e-9);
        // nothing at that level: null
        assertNull(SingleEntityBloodPuddleManager.footprint(fence, BlockFace.UP, 0.25));
        // the tangent-to-local mapping used for placement
        assertEquals(0.75, SingleEntityBloodPuddleManager.fromLocal(new int[]{0, 0, -1}, 0.25), 1e-12, "negative axis: 1 - t");
        assertEquals(0.25, SingleEntityBloodPuddleManager.fromLocal(new int[]{1, 0, 0}, 0.25), 1e-12);
    }

    @Test
    void wallStagesNeverSquashTheirPictureBelowHalf() {
        for (double h = 0.05; h <= 1.5; h += 0.01) {
            int k = SingleEntityBloodPuddleManager.wallStage(h);
            double nat = SingleEntityBloodPuddleManager.WALL_H[k - 1] / 64.0;
            assertTrue(h <= nat + 1e-9 || k == SingleEntityBloodPuddleManager.WALL_STAGES, "the model is at least as tall as the streak");
            if (k > 1) assertTrue(h / nat > 0.5, "h=" + h + " stage " + k + " is squashed too far");
        }
    }

    @Test
    void puddleStagesFollowTheSizeInFifths() {
        assertEquals(0, SingleEntityBloodPuddleManager.stageOf(1.8, 1.8, 4.2));
        assertEquals(0, SingleEntityBloodPuddleManager.stageOf(2.2, 1.8, 4.2));
        assertEquals(1, SingleEntityBloodPuddleManager.stageOf(2.3, 1.8, 4.2));
        assertEquals(4, SingleEntityBloodPuddleManager.stageOf(4.2, 1.8, 4.2));
        assertEquals(4, SingleEntityBloodPuddleManager.stageOf(9, 1.8, 4.2), "past the maximum stays on the last stage");
        int prev = 0;
        for (double s = 1.8; s <= 4.2; s += 0.01) { int k = SingleEntityBloodPuddleManager.stageOf(s, 1.8, 4.2); assertTrue(k >= prev, "never back as it grows"); prev = k; }
        assertEquals("blood/puddle_f3_s2", SingleEntityBloodPuddleManager.puddleKey(3, 2));
    }

    @Test
    void growthEasingsAreMonotoneAndBounded() {
        double last = -1, lastD = -1;
        for (int i = 0; i <= 20; i++) {
            double t = i / 20.0;
            double e = SingleEntityBloodPuddleManager.ease(t), d = SingleEntityBloodPuddleManager.droop(t);
            assertTrue(e >= last && d >= lastD);
            last = e; lastD = d;
        }
        assertEquals(0, SingleEntityBloodPuddleManager.droop(0), 1e-12);
        assertEquals(1, SingleEntityBloodPuddleManager.droop(1), 1e-12);
        assertTrue(SingleEntityBloodPuddleManager.droop(0.5) < 0.5, "gravity: slow at first");
    }

    @Test
    void modelNamesAndStylesStillWorkForWalls() {
        assertEquals("blood/wall_5", SingleEntityBloodPuddleManager.modelName("default", true, 5));
        assertEquals("blood/fresh/wall_5", SingleEntityBloodPuddleManager.modelName("fresh", true, 5));
        var all = SingleEntityBloodPuddleManager.styles(null);
        assertEquals(java.util.List.of("default", "fresh", "dried"), all.stream().map(SingleEntityBloodPuddleManager.Style::name).toList());
    }

    @Test
    void wallTexturesHaveTheStageSizes() throws Exception {
        var def = SingleEntityBloodPuddleManager.BUILTIN.get("default");
        for (int k = 1; k <= SingleEntityBloodPuddleManager.WALL_STAGES; k++) {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(SingleEntityBloodPuddleManager.wallPng(k, 5, def)));
            assertEquals(16, img.getWidth()); assertEquals(SingleEntityBloodPuddleManager.WALL_H[k - 1], img.getHeight());
            assertTrue((img.getRGB(8, Math.min(5, img.getHeight() / 3)) >>> 24) >= 128, "stage " + k + ": the impact blob is opaque");
        }
    }
}
