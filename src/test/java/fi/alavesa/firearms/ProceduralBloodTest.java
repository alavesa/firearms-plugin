package fi.alavesa.firearms;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The procedural puddle families: determinism, coherent growth, coverage, base-square colours and the pack files. */
class ProceduralBloodTest {
    static final ProceduralBloodPackBuilder.Base BASE = ProceduralBloodPackBuilder.loadBase(null, false);

    @Test
    void everyStageContainsTheStageBeforeIt() {
        for (int fam = 0; fam < 16; fam++) {
            var f = new ProceduralBloodPackBuilder.Field(fam, 64);
            for (int i = 0; i < f.density.length; i++)
                for (int s = 0; s + 1 < ProceduralBloodPackBuilder.STAGES; s++)
                    if (ProceduralBloodPackBuilder.inside(f, i, s)) assertTrue(ProceduralBloodPackBuilder.inside(f, i, s + 1), "family " + fam + ": stage " + s + " pixel " + i + " is lost at stage " + (s + 1));
        }
    }

    @Test
    void coverageGrowsFromHalfTheRadiusToAlmostTheWholeCanvas() {
        for (int fam = 0; fam < 16; fam++) {
            var f = new ProceduralBloodPackBuilder.Field(fam, 64);
            double lastCover = 0, lastFar = 0;
            for (int s = 0; s < ProceduralBloodPackBuilder.STAGES; s++) {
                double[] m = ProceduralBloodPackBuilder.measure(f, s);
                assertTrue(m[0] > lastCover && m[1] >= lastFar, "family " + fam + " stage " + s + " grows");
                lastCover = m[0]; lastFar = m[1];
            }
            assertTrue(ProceduralBloodPackBuilder.measure(f, 0)[1] <= 0.6, "stage 0 stays around half the canvas radius");
            assertTrue(ProceduralBloodPackBuilder.measure(f, 4)[1] >= 0.85, "stage 4 reaches 85+ % of the canvas radius");
            assertTrue(ProceduralBloodPackBuilder.measure(f, 0)[0] > 0.1, "stage 0 is a substantial pool, not a dot");
        }
    }

    @Test
    void familiesAreDeterministicAndDifferent() throws Exception {
        var a1 = new ProceduralBloodPackBuilder.Field(3, 64);
        var a2 = new ProceduralBloodPackBuilder.Field(3, 64);
        var b = new ProceduralBloodPackBuilder.Field(4, 64);
        assertArrayEquals(ProceduralBloodPackBuilder.puddlePng(a1, 2, BASE), ProceduralBloodPackBuilder.puddlePng(a2, 2, BASE));
        assertFalse(java.util.Arrays.equals(ProceduralBloodPackBuilder.puddlePng(a1, 2, BASE), ProceduralBloodPackBuilder.puddlePng(b, 2, BASE)), "another family, another puddle");
    }

    @Test
    void pixelsComeFromTheBaseSquaresAndAlphaIsCrisp() throws Exception {
        // a base with three flat, distinguishable colours
        BufferedImage core = flat(0xFF0A0A0A), mid = flat(0xFF646464), edge = flat(0x96C8C8C8);
        var base = new ProceduralBloodPackBuilder.Base(core, mid, edge);
        var f = new ProceduralBloodPackBuilder.Field(5, 64);
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(ProceduralBloodPackBuilder.puddlePng(f, 4, base)));
        boolean sawCore = false, sawMid = false, sawEdge = false;
        for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) {
            int p = img.getRGB(x, y);
            int a = p >>> 24;
            assertTrue(a == 0 || a >= 128, "no half-transparent blur pixels: " + a);
            if (a == 0) continue;
            int rgb = p & 0xFFFFFF;
            if (rgb == 0x0A0A0A) sawCore = true; else if (rgb == 0x646464) sawMid = true; else if (rgb == 0xC8C8C8) sawEdge = true;
            else fail("a pixel that is in none of the base squares: " + Integer.toHexString(p));
        }
        assertTrue(sawCore && sawMid && sawEdge, "all three squares are used: " + sawCore + sawMid + sawEdge);
    }
    private static BufferedImage flat(int argb) { BufferedImage i = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB); for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) i.setRGB(x, y, argb); return i; }

    @Test
    void baseSquaresAreWrittenOnceAndReadBack(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path d = dir.resolve("blood_base");
        var base = ProceduralBloodPackBuilder.loadBase(d.toFile(), true);
        for (String n : ProceduralBloodPackBuilder.BASE_FILES) assertTrue(Files.isRegularFile(d.resolve(n)), n);
        assertNotNull(base.edge());
        // an admin replaces the core square: the next build reads it
        ImageIO.write(flat(0xFF123456), "png", d.resolve("blood_core.png").toFile());
        assertEquals(0xFF123456, ProceduralBloodPackBuilder.loadBase(d.toFile(), true).core().getRGB(0, 0));
        Files.delete(d.resolve("blood_edge.png"));
        assertNull(ProceduralBloodPackBuilder.loadBase(d.toFile(), true).edge(), "the edge square is optional");
    }

    @Test
    void packFilesAreTextureModelAndItemDefinitionPerStage() throws Exception {
        Map<String, byte[]> files = ProceduralBloodPackBuilder.files(3, 32, BASE);
        assertEquals(3 * 5 * 3, files.size());
        String model = new String(files.get("assets/firearms/models/item/blood/puddle_f2_s4.json"));
        JsonObject m = JsonParser.parseString(model).getAsJsonObject();
        var el = m.getAsJsonArray("elements").get(0).getAsJsonObject();
        assertEquals(0.05, el.getAsJsonArray("from").get(1).getAsDouble(), 1e-9);
        assertEquals(0.05, el.getAsJsonArray("to").get(1).getAsDouble(), 1e-9);
        assertEquals(16, el.getAsJsonArray("to").get(0).getAsInt());
        assertTrue(el.getAsJsonObject("faces").has("up"));
        assertFalse(model.contains("tintindex"), "no tint");
        assertFalse(model.contains("\"shade\""), "26.3 has no shade key");
        assertEquals("firearms:item/blood/puddle_f2_s4", m.getAsJsonObject("textures").get("0").getAsString());
        JsonObject item = JsonParser.parseString(new String(files.get("assets/firearms/items/blood/puddle_f2_s4.json"))).getAsJsonObject();
        assertEquals("minecraft:model", item.getAsJsonObject("model").get("type").getAsString());
        assertEquals("firearms:item/blood/puddle_f2_s4", item.getAsJsonObject("model").get("model").getAsString());
        BufferedImage png = ImageIO.read(new ByteArrayInputStream(files.get("assets/firearms/textures/item/blood/puddle_f0_s0.png")));
        assertEquals(32, png.getWidth());
    }
}
