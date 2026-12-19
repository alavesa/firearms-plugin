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
            int[] u = LightweightBloodDecalManager.uAxis(f), v = LightweightBloodDecalManager.vAxis(f), n = LightweightBloodDecalManager.normal(f);
            int[] cross = { u[1]*v[2] - u[2]*v[1], u[2]*v[0] - u[0]*v[2], u[0]*v[1] - u[1]*v[0] };
            assertArrayEquals(n, cross, f + ": U x V must be the normal");
            assertEquals(0, u[0]*v[0] + u[1]*v[1] + u[2]*v[2], f + ": U and V perpendicular");
        }
        assertArrayEquals(new int[]{0, 1, 0}, LightweightBloodDecalManager.vAxis(BlockFace.NORTH), "texture-up on a wall is world up");
        assertArrayEquals(new int[]{0, 0, -1}, LightweightBloodDecalManager.vAxis(BlockFace.UP), "texture-up on a floor is north");
    }

    @Test
    void frameQuaternionMapsModelAxesOntoTheTangentFrame() {
        for (BlockFace f : FACES) {
            Quaternionf q = LightweightBloodDecalManager.frame(f);
            int[] u = LightweightBloodDecalManager.uAxis(f), v = LightweightBloodDecalManager.vAxis(f), n = LightweightBloodDecalManager.normal(f);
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
        var top = LightweightBloodDecalManager.footprint(fence, BlockFace.UP, 1.5);
        assertNotNull(top);
        assertEquals(0.25, top.su(), 1e-9, "4 px wide"); assertEquals(0.25, top.sv(), 1e-9);
        assertEquals(0.5, top.uc(), 1e-9); assertEquals(0.5, top.vc(), 1e-9);
        assertFalse(top.full()); assertTrue(top.usable());
        // a bottom slab: the whole face
        var slab = LightweightBloodDecalManager.footprint(java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, 0.5, 1)), BlockFace.UP, 0.5);
        assertTrue(slab.full()); assertEquals(0.5, slab.coord(), 1e-12);
        // a stair (bottom, facing north): the lower step is full width, the back half; its top at 0.5 is only that half
        java.util.List<org.bukkit.util.BoundingBox> stair = java.util.List.of(
            new org.bukkit.util.BoundingBox(0, 0, 0, 1, 0.5, 1), new org.bukkit.util.BoundingBox(0, 0.5, 0.5, 1, 1, 1));
        var step = LightweightBloodDecalManager.footprint(stair, BlockFace.UP, 0.5);
        assertEquals(1.0, step.su(), 1e-9, "full width");
        assertEquals(1.0, step.sv(), 1e-9, "the 0.5-high box spans the whole block: the tread hidden under the riser is still that box's top");
        var riser = LightweightBloodDecalManager.footprint(stair, BlockFace.UP, 1.0);
        assertEquals(0.5, riser.sv(), 1e-9, "the upper step is half the depth");
        // a floor tile's V axis is north (-Z): the upper step (z 0.5..1, south) sits at v 0..0.5
        assertEquals(0.0, riser.v0(), 1e-9); assertEquals(0.5, riser.v1(), 1e-9);
        // a wall face: EAST, U = -Z. A box at z 0..0.25 (north end) is at u 0.75..1
        var wall = LightweightBloodDecalManager.footprint(java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, 1, 0.25)), BlockFace.EAST, 1.0);
        assertEquals(0.75, wall.u0(), 1e-9); assertEquals(1.0, wall.u1(), 1e-9);
        // nothing at that level: null
        assertNull(LightweightBloodDecalManager.footprint(fence, BlockFace.UP, 0.25));
        // the tangent-to-local mapping used for placement
        assertEquals(0.75, LightweightBloodDecalManager.fromLocal(new int[]{0, 0, -1}, 0.25), 1e-12, "negative axis: 1 - t");
        assertEquals(0.25, LightweightBloodDecalManager.fromLocal(new int[]{1, 0, 0}, 0.25), 1e-12);
    }

    @Test
    void stagesSwapInsteadOfStretching() {
        // 64 px per block: stage k is 16k px shown 0.25k blocks wide
        assertEquals(1, LightweightBloodDecalManager.floorStage(0.1));
        assertEquals(1, LightweightBloodDecalManager.floorStage(0.25));
        assertEquals(2, LightweightBloodDecalManager.floorStage(0.26));
        assertEquals(3, LightweightBloodDecalManager.floorStage(0.75));
        assertEquals(4, LightweightBloodDecalManager.floorStage(0.76));
        assertEquals(4, LightweightBloodDecalManager.floorStage(3.0), "bigger than the last stage stays on the last stage");
        int prev = 0;
        for (double s = 0.05; s < 1.2; s += 0.01) { int k = LightweightBloodDecalManager.floorStage(s); assertTrue(k >= prev, "stages never go back as the puddle grows"); prev = k; }
        // a streak: the stage never squashes the picture below half its native height
        for (double h = 0.05; h <= 1.5; h += 0.01) {
            int k = LightweightBloodDecalManager.wallStage(h);
            double nat = LightweightBloodDecalManager.WALL_H[k - 1] / 64.0;
            assertTrue(h <= nat + 1e-9 || k == LightweightBloodDecalManager.WALL_STAGES, "the model is at least as tall as the streak");
            if (k > 1) assertTrue(h / nat > 0.5, "h=" + h + " stage " + k + " is squashed too far");
        }
    }

    @Test
    void floorPuddleTurnsAlongTheExitVector() {
        for (BlockFace face : new BlockFace[]{BlockFace.UP, BlockFace.DOWN}) for (double deg = 0; deg < 360; deg += 30) {
            double dx = Math.cos(Math.toRadians(deg)), dz = Math.sin(Math.toRadians(deg));
            Quaternionf q = LightweightBloodDecalManager.floorRotation(face, dx, dz);
            Vector3f right = q.transform(new Vector3f(1, 0, 0));   // the texture's right edge = the way the bullet went
            assertEquals(dx, right.x, 1e-5, face + " " + deg); assertEquals(0, right.y, 1e-5); assertEquals(dz, right.z, 1e-5);
            Vector3f n = q.transform(new Vector3f(0, 0, 1));
            assertEquals(face == BlockFace.UP ? 1 : -1, n.y, 1e-5, "lies flat, facing out of the surface");
        }
    }

    @Test
    void growthEasingsAreMonotoneAndBounded() {
        double last = -1, lastD = -1;
        for (int i = 0; i <= 20; i++) {
            double t = i / 20.0;
            double e = LightweightBloodDecalManager.ease(t), d = LightweightBloodDecalManager.droop(t);
            assertTrue(e >= last && d >= lastD);
            last = e; lastD = d;
        }
        assertEquals(0, LightweightBloodDecalManager.droop(0), 1e-12);
        assertEquals(1, LightweightBloodDecalManager.droop(1), 1e-12);
        assertTrue(LightweightBloodDecalManager.droop(0.5) < 0.5, "gravity: slow at first");
        assertEquals(1, LightweightBloodDecalManager.ease(7), 1e-12);
    }

    @Test
    void modelNamesAndTextureFilesFollowTheStyle() {
        assertEquals("blood/floor_2", LightweightBloodDecalManager.modelName("default", false, 2));
        assertEquals("blood/fresh/wall_5", LightweightBloodDecalManager.modelName("fresh", true, 5));
        java.io.File models = new java.io.File("models-test");
        assertEquals(new java.io.File(models, "blood/dried/wall_3.png"), LightweightBloodDecalManager.textureFile(models, "dried", true, 3));
        var all = LightweightBloodDecalManager.styles(null);
        assertEquals(java.util.List.of("default", "fresh", "dried"), all.stream().map(LightweightBloodDecalManager.Style::name).toList());
        var cfg = new org.bukkit.configuration.file.YamlConfiguration();
        cfg.set("blood.styles", java.util.List.of("Fresh", "my-own"));
        cfg.set("blood.style-weights.my_own", 2.5);
        var picked = LightweightBloodDecalManager.styles(cfg);
        assertEquals(java.util.List.of("fresh", "my_own"), picked.stream().map(LightweightBloodDecalManager.Style::name).toList());
        assertEquals(2.5, picked.get(1).weight(), 1e-9);
    }

    @Test
    void generatedTexturesHaveTheStageSizesAndAreOpaqueInTheMiddle() throws Exception {
        var def = LightweightBloodDecalManager.BUILTIN.get("default");
        for (int k = 1; k <= LightweightBloodDecalManager.FLOOR_STAGES; k++) {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(LightweightBloodDecalManager.floorPng(k, 5, def)));
            assertEquals(16 * k, img.getWidth()); assertEquals(16 * k, img.getHeight());
            assertTrue((img.getRGB(img.getWidth() * 44 / 100, img.getHeight() / 2) >>> 24) >= 128, "stage " + k + ": the blob's heart is opaque");
            assertEquals(0, img.getRGB(0, 0) >>> 24, "stage " + k + ": the corner is clear");
            assertEquals(0, img.getRGB(img.getWidth() - 1, img.getHeight() - 1) >>> 24);
        }
        for (int k = 1; k <= LightweightBloodDecalManager.WALL_STAGES; k++) {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(LightweightBloodDecalManager.wallPng(k, 5, def)));
            assertEquals(16, img.getWidth()); assertEquals(LightweightBloodDecalManager.WALL_H[k - 1], img.getHeight());
            assertTrue((img.getRGB(8, Math.min(5, img.getHeight() / 3)) >>> 24) >= 128, "stage " + k + ": the impact blob is opaque");
            if (k > 1) assertTrue((img.getRGB(8, img.getHeight() - 3) >>> 24) >= 128, "stage " + k + ": the streak reaches the drop at the bottom");
        }
        // the largest wall stage must not look like an animation strip to the pack generator
        assertTrue(LightweightBloodDecalManager.WALL_H[LightweightBloodDecalManager.WALL_STAGES - 1] % 16 == 0, "(it is skipped by animatedTexture, not by size)");
    }

    @Test
    void stylesDifferInColourAndTexturesAreDeterministic() throws Exception {
        var styles = LightweightBloodDecalManager.BUILTIN;
        BufferedImage d = ImageIO.read(new ByteArrayInputStream(LightweightBloodDecalManager.floorPng(2, 1, styles.get("default"))));
        BufferedImage f = ImageIO.read(new ByteArrayInputStream(LightweightBloodDecalManager.floorPng(2, 1, styles.get("fresh"))));
        BufferedImage r = ImageIO.read(new ByteArrayInputStream(LightweightBloodDecalManager.floorPng(2, 1, styles.get("dried"))));
        int x = 14, y = 16;
        int rd = (d.getRGB(x, y) >> 16) & 255, rf = (f.getRGB(x, y) >> 16) & 255, rr = (r.getRGB(x, y) >> 16) & 255;
        assertTrue(rf > rd && rd > rr, "fresh is the brightest red, dried the darkest: " + rf + " " + rd + " " + rr);
        assertArrayEquals(LightweightBloodDecalManager.floorPng(3, 19, styles.get("default")), LightweightBloodDecalManager.floorPng(3, 19, styles.get("default")));
        assertFalse(java.util.Arrays.equals(LightweightBloodDecalManager.floorPng(3, 19, styles.get("default")), LightweightBloodDecalManager.floorPng(3, 20, styles.get("default"))), "another seed, another puddle");
    }
}
