package fi.alavesa.firearms;

import fi.alavesa.firearms.PixelBloodPuddle.Basis;
import fi.alavesa.firearms.PixelBloodPuddle.PlaneKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.block.BlockFace;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PixelBloodTest {
    static final UUID W = UUID.randomUUID();
    static PlaneKey key(BlockFace f) { return new PlaneKey(W, f, 64000); }

    @Test void basisIsOrthonormalAndRightHanded() {
        for (BlockFace f : new BlockFace[]{BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN}) {
            Basis b = Basis.of(f);
            assertNotNull(b);
            assertEquals(f.getModX(), b.nx, f.name()); assertEquals(f.getModY(), b.ny, f.name()); assertEquals(f.getModZ(), b.nz, f.name());
            assertEquals(0, b.ux * b.vx + b.uy * b.vy + b.uz * b.vz); assertEquals(0, b.ux * b.nx + b.uy * b.ny + b.uz * b.nz);
            assertEquals(1, Math.abs(b.ux) + Math.abs(b.uy) + Math.abs(b.uz)); assertEquals(1, Math.abs(b.vx) + Math.abs(b.vy) + Math.abs(b.vz));
            // seen from outside, U is to the right and V is down: U x V = -N for a camera looking against N
            int cx = b.uy * b.vz - b.uz * b.vy, cy = b.uz * b.vx - b.ux * b.vz, cz = b.ux * b.vy - b.uy * b.vx;
            assertEquals(-b.nx, cx, f.name()); assertEquals(-b.ny, cy, f.name()); assertEquals(-b.nz, cz, f.name());
        }
        Basis south = Basis.of(BlockFace.SOUTH), up = Basis.of(BlockFace.UP);
        assertEquals(1, south.ux); assertEquals(-1, south.vy);
        assertEquals(1, up.ux); assertEquals(1, up.vz);   // seen from above: right = east, down = south
    }

    /** Re-reads a serialized component with the font's real advances: every pixel must land on its exact 10-unit cell. */
    static int[][] decode(Component c, int w, int h) {
        int[][] grid = new int[h][w];
        StringBuilder rows = new StringBuilder();
        int row = 0, x = 0;
        List<Component> kids = new java.util.ArrayList<>();
        kids.add(c);
        List<Component> flat = new java.util.ArrayList<>(((TextComponent) c).children());
        for (Component k : flat) {
            TextComponent t = (TextComponent) k;
            TextColor col = t.color();
            for (char ch : t.content().toCharArray()) {
                if (ch == '\n') { row++; x = 0; continue; }
                if (ch == BloodPixelFontPackBuilder.KERN) { x -= 1; continue; }
                if (ch >= BloodPixelFontPackBuilder.SPACE_BASE && ch < BloodPixelFontPackBuilder.SPACE_BASE + 7) { x += 10 * BloodPixelFontPackBuilder.WIDTHS[ch - BloodPixelFontPackBuilder.SPACE_BASE]; continue; }
                int i = ch - BloodPixelFontPackBuilder.BAR_BASE;
                assertTrue(i >= 0 && i < 7, "unknown glyph");
                int px = BloodPixelFontPackBuilder.WIDTHS[i];
                assertNotNull(col, "a bar must carry a colour");
                assertEquals(0, x % 10, "bar not on a pixel boundary");
                for (int k2 = 0; k2 < px; k2++) grid[row][x / 10 + k2] = col.value();
                x += 10 * px + 1;   // vanilla: width + 1
            }
        }
        return grid;
    }

    @Test void serializerRoundTripsAndIsGapFree() {
        PixelBloodPuddle p = new PixelBloodPuddle(key(BlockFace.UP));
        Random r = new Random(7);
        int[][] expect = new int[12][45];
        for (int y = 0; y < 12; y++) for (int x = 0; x < 45; x++) {
            if (r.nextInt(100) < 55 || (y == 0 && x == 0) || (y == 11 && x == 44)) { int d = 1 + r.nextInt(255); p.addPixelDensity(100 + x, -20 + y, d); expect[y][x] = d; }
        }
        assertEquals(45, p.width()); assertEquals(12, p.height());
        int[][] got = decode((Component) p.serialize(), 45, 12);
        for (int y = 0; y < 12; y++) for (int x = 0; x < 45; x++)
            assertEquals(expect[y][x] == 0 ? 0 : PixelBloodPuddle.TIER_RGB[PixelBloodPuddle.tier(expect[y][x])], got[y][x], "pixel " + x + "," + y);
    }

    @Test void runsUseBinaryBars() {
        StringBuilder sb = new StringBuilder();
        PixelBloodPuddle.appendBars(sb, 45);
        assertEquals(8, sb.length());   // 32 + 8 + 4 + 1 = four bar + kerning pairs
        StringBuilder g = new StringBuilder();
        PixelBloodPuddle.appendGap(g, 135);   // 64 + 64 + 4 + 2 + 1
        assertEquals(5, g.length());
    }

    @Test void tiersAndBounds() {
        assertEquals(0, PixelBloodPuddle.tier(51)); assertEquals(1, PixelBloodPuddle.tier(52)); assertEquals(2, PixelBloodPuddle.tier(103));
        assertEquals(3, PixelBloodPuddle.tier(167)); assertEquals(4, PixelBloodPuddle.tier(218)); assertEquals(4, PixelBloodPuddle.tier(255));
        PixelBloodPuddle p = new PixelBloodPuddle(key(BlockFace.UP));
        p.addPixelDensity(5, 5, 10); p.addPixelDensity(9, 8, 10); p.addPixelDensity(7, 6, 200);
        assertEquals(5, p.minPx); assertEquals(9, p.maxPx); assertEquals(5, p.minPy); assertEquals(8, p.maxPy);
        p.addPixelDensity(7, 6, 200);
        assertEquals(255, p.density(7, 6), "saturating");
        assertEquals(3, p.activePixelCount);
        p.removePixel(9, 8);   // boundary pixel: the rectangle tightens
        assertEquals(7, p.maxPx); assertEquals(6, p.maxPy);
        assertEquals(255, p.density(7, 6));
        p.removePixel(5, 5); p.removePixel(7, 6);
        assertTrue(p.empty());
    }

    @Test void anchorIsBottomCentreOfTheTightBox() {
        PixelBloodPuddle p = new PixelBloodPuddle(new PlaneKey(W, BlockFace.UP, 65000));
        p.addPixelDensity(16, 32, 10); p.addPixelDensity(19, 35, 10);   // 4 x 4 pixels = 0.25 blocks
        double[] a = p.anchor();
        assertEquals((16 + 2) / 16.0, a[0], 1e-9);        // centre of u in 16..20
        assertEquals(65.003, a[1], 1e-9);                  // plane + 0.003 outward
        assertEquals((32 + 4) / 16.0, a[2], 1e-9);         // V = +z on the floor: the bottom edge of the box
        PixelBloodPuddle wall = new PixelBloodPuddle(new PlaneKey(W, BlockFace.SOUTH, 5000));
        wall.addPixelDensity(0, -32, 10); wall.addPixelDensity(1, -31, 10);   // v = -y: pixel rows -32,-31 are y = 2 .. 1.9375
        double[] b = wall.anchor();
        assertEquals(1.0 / 16, b[0], 1e-9); assertEquals(1.875, b[1], 1e-9);   // the bottom edge of the two rows (y = 2 down to 1.875)
        assertEquals(5.003, b[2], 1e-9);
    }

    @Test void merge_touchingPuddlesBecomeOne() {
        PuddlePlane pl = new PuddlePlane();
        PlaneKey k = key(BlockFace.UP);
        pl.deposit(k, 0, 0, 100, 1);
        pl.deposit(k, 10, 0, 100, 1);
        assertEquals(2, pl.list.size());
        for (int x = 1; x < 10; x++) pl.deposit(k, x, 0, 100, 1);   // bridge them pixel by pixel
        assertEquals(1, pl.list.size());
        assertEquals(11, pl.list.get(0).activePixelCount);
        assertTrue(pl.consistent());
    }

    @Test void overflowBeyond160StartsADisjointNeighbour() {
        PuddlePlane pl = new PuddlePlane();
        PlaneKey k = key(BlockFace.UP);
        for (int x = 0; x < 160; x++) pl.deposit(k, x, 0, 50, 1);
        assertEquals(1, pl.list.size());
        assertEquals(160, pl.list.get(0).width());
        PuddlePlane.Result r = pl.deposit(k, 160, 0, 50, 1);   // the 161st pixel
        assertEquals(2, pl.list.size());
        assertTrue(r.created());
        for (int x = 161; x < 320; x++) pl.deposit(k, x, 0, 50, 1);
        assertEquals(2, pl.list.size(), "the second 160 must fill the neighbour, not touch the first");
        assertTrue(pl.consistent());
        assertEquals(160, pl.list.get(0).width()); assertEquals(160, pl.list.get(1).width());
        assertEquals(0, pl.list.get(0).minPx); assertEquals(160, pl.list.get(1).minPx);
        // a pixel inside either goes to its owner, never a duplicate
        pl.deposit(k, 5, 0, 10, 1); pl.deposit(k, 200, 0, 10, 1);
        assertEquals(2, pl.list.size()); assertTrue(pl.consistent());
    }

    @Test void randomSplashesNeverOverlap() {
        PuddlePlane pl = new PuddlePlane();
        PlaneKey k = key(BlockFace.NORTH);
        Random r = new Random(3);
        for (int i = 0; i < 6000; i++) {
            int cx = r.nextInt(4) * 90, cy = r.nextInt(3) * 90;
            pl.deposit(k, cx + (int) (r.nextGaussian() * 40), cy + (int) (r.nextGaussian() * 40), 1 + r.nextInt(120), 12);
            if (i % 500 == 0) assertTrue(pl.consistent(), "after " + i);
        }
        assertTrue(pl.consistent());
        for (PixelBloodPuddle p : pl.list) assertTrue(p.width() <= 160 && p.height() <= 160);
        // every pixel is owned exactly once
        for (PixelBloodPuddle p : pl.list) for (int x = p.minPx; x <= p.maxPx; x++) for (int y = p.minPy; y <= p.maxPy; y++)
            if (p.density(x, y) > 0) assertSame(p, pl.ownerOf(x, y));
    }

    @Test void fontFilesMatchTheSpec() {
        var files = BloodPixelFontPackBuilder.files();
        assertEquals(8, files.size());
        String json = new String(files.get("assets/firearms/font/blood_pixel.json"), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(json.contains("\\ue000\": -1")); assertTrue(json.contains("\\ue016\": 640")); assertTrue(json.contains("\\ue106"));
        assertEquals(7, json.split("\"ascent\": 9", -1).length - 1);
        assertEquals(7, json.split("\"height\": 10", -1).length - 1);
    }
}
