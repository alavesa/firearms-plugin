package fi.alavesa.firearms;

import org.bukkit.block.BlockFace;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Tangent frames, the connected-texture tiles and their seams (the world-touching parts need a server). */
class BloodPuddleTest {
    static final BlockFace[] FACES = {BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST};

    @Test
    void tangentFramesAreRightHandedOnEveryFace() {
        for (BlockFace f : FACES) {
            int[] u = ModularBloodPuddleManager.uAxis(f), v = ModularBloodPuddleManager.vAxis(f), n = ModularBloodPuddleManager.normal(f);
            int[] cross = { u[1]*v[2] - u[2]*v[1], u[2]*v[0] - u[0]*v[2], u[0]*v[1] - u[1]*v[0] };
            assertArrayEquals(n, cross, f + ": U x V must be the normal");
            assertEquals(0, u[0]*v[0] + u[1]*v[1] + u[2]*v[2], f + ": U and V perpendicular");
        }
        assertArrayEquals(new int[]{0, 1, 0}, ModularBloodPuddleManager.vAxis(BlockFace.NORTH), "texture-up on a wall is world up");
        assertArrayEquals(new int[]{0, 0, -1}, ModularBloodPuddleManager.vAxis(BlockFace.UP), "texture-up on a floor is north");
    }

    @Test
    void frameQuaternionMapsModelAxesOntoTheTangentFrame() {
        for (BlockFace f : FACES) {
            Quaternionf q = ModularBloodPuddleManager.frame(f);
            int[] u = ModularBloodPuddleManager.uAxis(f), v = ModularBloodPuddleManager.vAxis(f), n = ModularBloodPuddleManager.normal(f);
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
        var top = ModularBloodPuddleManager.footprint(fence, BlockFace.UP, 1.5);
        assertNotNull(top);
        assertEquals(0.25, top.su(), 1e-9, "4 px wide"); assertEquals(0.25, top.sv(), 1e-9);
        assertEquals(0.5, top.uc(), 1e-9); assertEquals(0.5, top.vc(), 1e-9);
        assertFalse(top.full()); assertTrue(top.usable());
        // a bottom slab: the whole face
        var slab = ModularBloodPuddleManager.footprint(java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, 0.5, 1)), BlockFace.UP, 0.5);
        assertTrue(slab.full()); assertEquals(0.5, slab.coord(), 1e-12);
        // a stair (bottom, facing north): the lower step is full width, the back half; its top at 0.5 is only that half
        java.util.List<org.bukkit.util.BoundingBox> stair = java.util.List.of(
            new org.bukkit.util.BoundingBox(0, 0, 0, 1, 0.5, 1), new org.bukkit.util.BoundingBox(0, 0.5, 0.5, 1, 1, 1));
        var step = ModularBloodPuddleManager.footprint(stair, BlockFace.UP, 0.5);
        assertEquals(1.0, step.su(), 1e-9, "full width");
        assertEquals(1.0, step.sv(), 1e-9, "the 0.5-high box spans the whole block: the tread hidden under the riser is still that box's top");
        var riser = ModularBloodPuddleManager.footprint(stair, BlockFace.UP, 1.0);
        assertEquals(0.5, riser.sv(), 1e-9, "the upper step is half the depth");
        // a floor tile's V axis is north (-Z): the upper step (z 0.5..1, south) sits at v 0..0.5
        assertEquals(0.0, riser.v0(), 1e-9); assertEquals(0.5, riser.v1(), 1e-9);
        // a wall face: EAST, U = -Z. A box at z 0..0.25 (north end) is at u 0.75..1
        var wall = ModularBloodPuddleManager.footprint(java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, 1, 0.25)), BlockFace.EAST, 1.0);
        assertEquals(0.75, wall.u0(), 1e-9); assertEquals(1.0, wall.u1(), 1e-9);
        // nothing at that level: null
        assertNull(ModularBloodPuddleManager.footprint(fence, BlockFace.UP, 0.25));
        // the tangent-to-local mapping used for placement
        assertEquals(0.75, ModularBloodPuddleManager.fromLocal(new int[]{0, 0, -1}, 0.25), 1e-12, "negative axis: 1 - t");
        assertEquals(0.25, ModularBloodPuddleManager.fromLocal(new int[]{1, 0, 0}, 0.25), 1e-12);
    }

    @Test
    void modelNamesCoverThe32Tiles() {
        assertEquals("blood/pool_5", ModularBloodPuddleManager.modelName(true, 5));
        assertEquals("blood/splat_0", ModularBloodPuddleManager.modelName(false, 0));
        assertEquals("blood/splat_15", ModularBloodPuddleManager.modelName(false, 31), "mask is 4 bits");
    }

    static BufferedImage tile(int mask, boolean pool) throws Exception {
        return ImageIO.read(new ByteArrayInputStream(ModularBloodPuddleManager.tilePng(mask, pool, 7 + mask * 2L + (pool ? 1 : 0))));
    }

    @Test
    void connectedSidesReachTheEdgeAndOpenSidesDoNot() throws Exception {
        for (boolean pool : new boolean[]{false, true}) for (int mask = 0; mask < 16; mask++) {
            BufferedImage img = tile(mask, pool);
            assertEquals(16, img.getWidth()); assertEquals(16, img.getHeight());
            for (int bit = 1; bit <= 8; bit <<= 1) {
                boolean connected = (mask & bit) != 0;
                String what = (pool ? "pool" : "splat") + "_" + mask + " side " + bit;
                if (connected) assertTrue(ModularBloodPuddleManager.edgeOpaqueMiddle(img, bit), what + " must reach the edge");
                else assertTrue(ModularBloodPuddleManager.edgeClear(img, bit), what + " must stay off the edge");
            }
        }
    }

    @Test
    void seamsMatchBetweenNeighbouringTiles() throws Exception {
        // two pool tiles side by side, both open at the top: A connected right (mask 2), B connected left (mask 8).
        // The rim profile is periodic along the edge, so A's right column equals B's left column pixel for pixel.
        BufferedImage a = tile(2, true), b = tile(8, true);
        for (int y = 0; y < 16; y++) assertEquals((a.getRGB(15, y) >>> 24) >= 128, (b.getRGB(0, y) >>> 24) >= 128, "row " + y);
        // the centre of a fully connected tile is solid everywhere
        BufferedImage c = tile(15, true);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) assertTrue((c.getRGB(x, y) >>> 24) >= 128, "centre tile pixel " + x + "," + y);
        // an isolated tile has a transparent corner and an opaque middle
        BufferedImage lone = tile(0, true);
        assertEquals(0, lone.getRGB(0, 0) >>> 24);
        assertTrue((lone.getRGB(8, 8) >>> 24) >= 128);
    }

    @Test
    void everyStyleKeepsTheSeamRulesAndLooksDifferent() throws Exception {
        var styles = ModularBloodPuddleManager.BUILTIN;
        assertEquals(3, styles.size());
        assertTrue(styles.containsKey("fresh") && styles.containsKey("dried"));
        for (var style : styles.values()) for (boolean pool : new boolean[]{false, true}) for (int mask = 0; mask < 16; mask++) {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(ModularBloodPuddleManager.tilePng(mask, pool, 3 + mask, style)));
            for (int bit = 1; bit <= 8; bit <<= 1) {
                boolean connected = (mask & bit) != 0;
                String what = style.name() + " " + (pool ? "pool" : "splat") + "_" + mask + " side " + bit;
                if (connected) assertTrue(ModularBloodPuddleManager.edgeOpaqueMiddle(img, bit), what + " must reach the edge");
                else assertTrue(ModularBloodPuddleManager.edgeClear(img, bit), what + " must stay off the edge");
            }
        }
        // the styles are really different textures of the same shape
        BufferedImage d = ImageIO.read(new ByteArrayInputStream(ModularBloodPuddleManager.tilePng(15, true, 1, styles.get("default"))));
        BufferedImage f = ImageIO.read(new ByteArrayInputStream(ModularBloodPuddleManager.tilePng(15, true, 1, styles.get("fresh"))));
        BufferedImage r = ImageIO.read(new ByteArrayInputStream(ModularBloodPuddleManager.tilePng(15, true, 1, styles.get("dried"))));
        int rd = (d.getRGB(8, 8) >> 16) & 255, rf = (f.getRGB(8, 8) >> 16) & 255, rr = (r.getRGB(8, 8) >> 16) & 255;
        assertTrue(rf > rd && rd > rr, "fresh is the brightest red, dried the darkest: " + rf + " " + rd + " " + rr);
        int gr = (r.getRGB(8, 8) >> 8) & 255, gd = (d.getRGB(8, 8) >> 8) & 255;
        assertTrue(gr > gd, "dried blood is browner");
    }

    @Test
    void modelNamesAndTextureFilesFollowTheStyle() {
        assertEquals("blood/pool_5", ModularBloodPuddleManager.modelName("default", true, 5), "the default set keeps the 0.35 names");
        assertEquals("blood/fresh/splat_3", ModularBloodPuddleManager.modelName("fresh", false, 3));
        java.io.File models = new java.io.File("models-test");
        assertEquals(new java.io.File(models, "blood/dried/pool_2.png"), ModularBloodPuddleManager.textureFile(models, "dried", true, 2));
        assertEquals(new java.io.File(models, "blood/default/pool_2.png"), ModularBloodPuddleManager.textureFile(models, "default", true, 2), "the default set's new home when the old file is absent");
        var all = ModularBloodPuddleManager.styles(null);
        assertEquals(java.util.List.of("default", "fresh", "dried"), all.stream().map(ModularBloodPuddleManager.Style::name).toList());
        var cfg = new org.bukkit.configuration.file.YamlConfiguration();
        cfg.set("blood.styles", java.util.List.of("Fresh", "my-own", "fresh"));
        cfg.set("blood.style-weights.my_own", 2.5);
        var picked = ModularBloodPuddleManager.styles(cfg);
        assertEquals(java.util.List.of("fresh", "my_own", "fresh"), picked.stream().map(ModularBloodPuddleManager.Style::name).toList(), "names are normalised; unknown styles use the default palette");
        assertEquals(2.5, picked.get(1).weight(), 1e-9);
        assertEquals(ModularBloodPuddleManager.BUILTIN.get("default").poolR(), picked.get(1).poolR());
    }

    @Test
    void customOrGeneratedTexturesAreDeterministic() throws Exception {
        assertArrayEquals(ModularBloodPuddleManager.tilePng(6, true, 19), ModularBloodPuddleManager.tilePng(6, true, 19));
        assertFalse(java.util.Arrays.equals(ModularBloodPuddleManager.tilePng(6, true, 19), ModularBloodPuddleManager.tilePng(6, false, 19)), "the two stages differ");
    }
}
