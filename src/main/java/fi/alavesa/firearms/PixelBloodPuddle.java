package fi.alavesa.firearms;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.TextDisplay;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * One live blood puddle (0.44): a grid of 1/16-block pixels on one plane, drawn by a single TextDisplay.
 *
 * <p>Pixels are global integers (gpx, gpy) on their plane; the puddle stores only the tight bounding rectangle of its
 * pixels as a flat unsigned-byte density array (0 = empty, 1..255 = how thick the blood is). The canvas is at most
 * 160 x 160 pixels = 10 x 10 blocks.</p>
 */
final class PixelBloodPuddle {
    static final int MAX = 160;
    static final Key FONT = Key.key("firearms", "blood_pixel");
    /** 1/16 block per pixel = 10 font units * 0.025 blocks * 0.25. */
    static final float SCALE = 0.25f;
    static final double PIXEL = 1.0 / 16.0;
    /** Blocks the canvas floats above its surface: shared by every puddle on a plane, so they never z-fight. */
    static final double OFFSET = 0.003;

    /** The five crimson tiers, thin to thick. */
    static final int[] TIER_RGB = {0xB51A1A, 0x941111, 0x700A0A, 0x4F0606, 0x330303};
    static final TextColor[] TIER_COLORS = new TextColor[5];
    static { for (int i = 0; i < 5; i++) TIER_COLORS[i] = TextColor.color(TIER_RGB[i]); }

    static int tier(int v) { return v >= 218 ? 4 : v >= 167 ? 3 : v >= 103 ? 2 : v >= 52 ? 1 : 0; }

    /** A plane of pixels: same world, same facing, same signed distance (in milli-blocks) along the normal. */
    record PlaneKey(UUID worldId, BlockFace face, int planeCoordMilli) { }

    /** The orthonormal basis of a face, derived from its fixed quaternion: U = right, V = down, N = outward. */
    static final class Basis {
        final BlockFace face;
        final Quaternionf q;
        final int ux, uy, uz, vx, vy, vz, nx, ny, nz;

        private Basis(BlockFace face, Quaternionf q) {
            this.face = face;
            this.q = q;
            Vector3f u = new Vector3f(1, 0, 0).rotate(q), v = new Vector3f(0, -1, 0).rotate(q), n = new Vector3f(0, 0, 1).rotate(q);
            ux = Math.round(u.x); uy = Math.round(u.y); uz = Math.round(u.z);
            vx = Math.round(v.x); vy = Math.round(v.y); vz = Math.round(v.z);
            nx = Math.round(n.x); ny = Math.round(n.y); nz = Math.round(n.z);
        }

        private static final Basis[] ALL = new Basis[6];
        static {
            float h = (float) (Math.PI / 2);
            ALL[0] = new Basis(BlockFace.SOUTH, new Quaternionf());
            ALL[1] = new Basis(BlockFace.NORTH, new Quaternionf().rotateY((float) Math.PI));
            ALL[2] = new Basis(BlockFace.EAST, new Quaternionf().rotateY(h));
            ALL[3] = new Basis(BlockFace.WEST, new Quaternionf().rotateY(-h));
            ALL[4] = new Basis(BlockFace.UP, new Quaternionf().rotateX(-h));
            ALL[5] = new Basis(BlockFace.DOWN, new Quaternionf().rotateX(h));
        }

        static Basis of(BlockFace f) {
            for (Basis b : ALL) if (b.face == f) return b;
            return null;
        }
        static boolean supports(BlockFace f) { return of(f) != null; }

        double u(double x, double y, double z) { return x * ux + y * uy + z * uz; }
        double v(double x, double y, double z) { return x * vx + y * vy + z * vz; }
        double n(double x, double y, double z) { return x * nx + y * ny + z * nz; }
    }

    final PlaneKey key;
    final Basis basis;
    int minPx, maxPx, minPy, maxPy;
    int activePixelCount;
    long lastModifiedTick, expireAtTick;
    boolean dirty;
    /** The live entity (null until the first flush). */
    TextDisplay entity;
    double ax = Double.NaN, ay, az;
    /** Last display width/height sent (culling box), to skip identical metadata. */
    int sentSpan = -1;
    private byte[] density;

    PixelBloodPuddle(PlaneKey key) {
        this.key = key;
        this.basis = Basis.of(key.face());
        minPx = 0; maxPx = -1; minPy = 0; maxPy = -1;
    }

    double n() { return key.planeCoordMilli() / 1000.0; }
    boolean empty() { return activePixelCount == 0; }
    int width() { return maxPx - minPx + 1; }
    int height() { return maxPy - minPy + 1; }
    boolean contains(int gpx, int gpy) { return activePixelCount > 0 && gpx >= minPx && gpx <= maxPx && gpy >= minPy && gpy <= maxPy; }

    int density(int gpx, int gpy) {
        if (!contains(gpx, gpy)) return 0;
        return density[(gpy - minPy) * width() + (gpx - minPx)] & 0xFF;
    }

    /** Saturating add of blood density; false (nothing changed) if the pixel lies outside a canvas that cannot grow to it. */
    boolean addPixelDensity(int gpx, int gpy, int delta) {
        if (delta <= 0) return true;
        if (activePixelCount == 0 && density == null) {
            minPx = maxPx = gpx; minPy = maxPy = gpy;
            density = new byte[1];
        } else if (!contains(gpx, gpy)) {
            int nMinX = Math.min(minPx, gpx), nMaxX = Math.max(maxPx, gpx), nMinY = Math.min(minPy, gpy), nMaxY = Math.max(maxPy, gpy);
            if (nMaxX - nMinX + 1 > MAX || nMaxY - nMinY + 1 > MAX) return false;
            resize(nMinX, nMaxX, nMinY, nMaxY);
        }
        int idx = (gpy - minPy) * width() + (gpx - minPx);
        int old = density[idx] & 0xFF;
        int next = Math.min(255, old + delta);
        density[idx] = (byte) next;
        if (old == 0) { activePixelCount++; dirty = true; }
        else if (tier(old) != tier(next)) dirty = true;
        return true;
    }

    /** Lowers one pixel's density; at 0 the pixel is removed. */
    void reducePixel(int gpx, int gpy, int amount) {
        int old = density(gpx, gpy);
        if (old == 0) return;
        int next = old - amount;
        if (next <= 0) { removePixel(gpx, gpy); return; }
        density[(gpy - minPy) * width() + (gpx - minPx)] = (byte) next;
        if (tier(old) != tier(next)) dirty = true;
    }

    void removePixel(int gpx, int gpy) {
        if (density(gpx, gpy) == 0) return;
        density[(gpy - minPy) * width() + (gpx - minPx)] = 0;
        activePixelCount--;
        dirty = true;
        if (activePixelCount == 0) { density = null; minPx = 0; maxPx = -1; minPy = 0; maxPy = -1; return; }
        if (gpx == minPx || gpx == maxPx || gpy == minPy || gpy == maxPy) shrinkTightBounds();
    }

    /** Strips empty border rows / columns so the rectangle is tight again. */
    void shrinkTightBounds() {
        if (activePixelCount == 0) { density = null; minPx = 0; maxPx = -1; minPy = 0; maxPy = -1; return; }
        int w = width(), h = height();
        int x0 = 0, x1 = w - 1, y0 = 0, y1 = h - 1;
        while (y0 < y1 && rowEmpty(y0, w)) y0++;
        while (y1 > y0 && rowEmpty(y1, w)) y1--;
        while (x0 < x1 && colEmpty(x0, w, y0, y1)) x0++;
        while (x1 > x0 && colEmpty(x1, w, y0, y1)) x1--;
        if (x0 == 0 && y0 == 0 && x1 == w - 1 && y1 == h - 1) return;
        resize(minPx + x0, minPx + x1, minPy + y0, minPy + y1);
    }

    private boolean rowEmpty(int y, int w) { for (int x = 0; x < w; x++) if (density[y * w + x] != 0) return false; return true; }
    private boolean colEmpty(int x, int w, int y0, int y1) { for (int y = y0; y <= y1; y++) if (density[y * w + x] != 0) return false; return true; }

    /** Re-allocates the grid to the given rectangle (which must contain the old one unless it is a shrink), O(W*H). */
    private void resize(int nMinX, int nMaxX, int nMinY, int nMaxY) {
        int nw = nMaxX - nMinX + 1, nh = nMaxY - nMinY + 1;
        byte[] n = new byte[nw * nh];
        if (density != null && activePixelCount > 0) {
            int ow = width();
            int cx0 = Math.max(minPx, nMinX), cx1 = Math.min(maxPx, nMaxX), cy0 = Math.max(minPy, nMinY), cy1 = Math.min(maxPy, nMaxY);
            for (int y = cy0; y <= cy1; y++) {
                int so = (y - minPy) * ow + (cx0 - minPx), dst = (y - nMinY) * nw + (cx0 - nMinX);
                if (cx1 >= cx0) System.arraycopy(density, so, n, dst, cx1 - cx0 + 1);
            }
        }
        density = n; minPx = nMinX; maxPx = nMaxX; minPy = nMinY; maxPy = nMaxY;
    }

    /** Takes every pixel of b (saturating) and grows to the union of the two rectangles. */
    void absorb(PixelBloodPuddle b) {
        if (b.activePixelCount == 0) return;
        if (activePixelCount == 0) { density = null; }
        int nMinX = activePixelCount == 0 ? b.minPx : Math.min(minPx, b.minPx), nMaxX = activePixelCount == 0 ? b.maxPx : Math.max(maxPx, b.maxPx);
        int nMinY = activePixelCount == 0 ? b.minPy : Math.min(minPy, b.minPy), nMaxY = activePixelCount == 0 ? b.maxPy : Math.max(maxPy, b.maxPy);
        resize(nMinX, nMaxX, nMinY, nMaxY);
        int bw = b.width(), w = width(), count = 0;
        for (int y = 0; y < b.height(); y++) for (int x = 0; x < bw; x++) {
            int v = b.density[y * bw + x] & 0xFF;
            if (v == 0) continue;
            int idx = (b.minPy + y - minPy) * w + (b.minPx + x - minPx);
            density[idx] = (byte) Math.min(255, (density[idx] & 0xFF) + v);
        }
        for (byte d : density) if (d != 0) count++;
        activePixelCount = count;
        dirty = true;
    }

    /** Pixels that touch an empty 4-neighbour (or the rectangle's edge): the rim an eroding puddle loses first. */
    List<int[]> perimeter() {
        List<int[]> out = new ArrayList<>();
        if (activePixelCount == 0) return out;
        int w = width(), h = height();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            if (density[y * w + x] == 0) continue;
            boolean edge = x == 0 || y == 0 || x == w - 1 || y == h - 1
                || density[y * w + x - 1] == 0 || density[y * w + x + 1] == 0 || density[(y - 1) * w + x] == 0 || density[(y + 1) * w + x] == 0;
            if (edge) out.add(new int[]{minPx + x, minPy + y});
        }
        return out;
    }

    /** World position of the TextDisplay: the bottom-centre of the tight grid, OFFSET outward (see the class notes of the manager). */
    double[] anchor() {
        double w = width(), h = height();
        double u = (minPx + 0.5 * w) * PIXEL, v = (minPy + h) * PIXEL, nn = n() + OFFSET;
        return new double[]{u * basis.ux + v * basis.vx + nn * basis.nx, u * basis.uy + v * basis.vy + nn * basis.ny, u * basis.uz + v * basis.vz + nn * basis.nz};
    }

    /** The canvas as a font-styled component: rows of space glyphs and bar runs, one coloured child per run of one tier. */
    Component serialize() {
        TextComponent.Builder root = Component.text().font(FONT);
        if (activePixelCount == 0) { dirty = false; return root.build(); }
        int w = width(), h = height();
        StringBuilder plain = new StringBuilder(), run = new StringBuilder();
        for (int y = 0; y < h; y++) {
            int last = -1;
            for (int x = w - 1; x >= 0; x--) if (density[y * w + x] != 0) { last = x; break; }
            int x = 0;
            while (x <= last) {
                int d = density[y * w + x] & 0xFF;
                if (d == 0) {
                    int s = x;
                    while (x <= last && density[y * w + x] == 0) x++;
                    appendGap(plain, x - s);
                } else {
                    int t = tier(d), s = x;
                    while (x <= last && density[y * w + x] != 0 && tier(density[y * w + x] & 0xFF) == t) x++;
                    if (plain.length() > 0) { root.append(Component.text(plain.toString())); plain.setLength(0); }
                    run.setLength(0);
                    appendBars(run, x - s);
                    root.append(Component.text(run.toString(), TIER_COLORS[t]));
                }
            }
            if (y < h - 1) plain.append('\n');
        }
        if (plain.length() > 0) root.append(Component.text(plain.toString()));
        dirty = false;
        return root.build();
    }

    /** n empty pixels as space glyphs, greedy over 64, 32 ... 1. */
    static void appendGap(StringBuilder sb, int n) {
        for (int i = BloodPixelFontPackBuilder.WIDTHS.length - 1; i >= 0; i--) {
            int w = BloodPixelFontPackBuilder.WIDTHS[i];
            while (n >= w) { sb.append(BloodPixelFontPackBuilder.space(i)); n -= w; }
        }
    }

    /** n solid pixels as bar glyphs, each followed by the -1 kerning cancel so a bar advances by exactly its width. */
    static void appendBars(StringBuilder sb, int n) {
        for (int i = BloodPixelFontPackBuilder.WIDTHS.length - 1; i >= 0; i--) {
            int w = BloodPixelFontPackBuilder.WIDTHS[i];
            while (n >= w) { sb.append(BloodPixelFontPackBuilder.bar(i)).append(BloodPixelFontPackBuilder.KERN); n -= w; }
        }
    }
}
