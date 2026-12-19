package fi.alavesa.firearms;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * The procedural blood of 0.43 (TACZ-style floor puddles): {@code F} families (default 16) x {@code S = 5} growth stages
 * ({@code stage_0..stage_4}) of pixel-art puddles, synthesised at pack time from two or three small square colour textures in
 * {@code plugins/Firearms/textures/blood_base/} (blood_core.png, blood_mid.png, optional blood_edge.png; defaults are written
 * when the folder is empty - replace them with your own colours and rebuild the pack).
 * <p>
 * One family is one deterministic shape field, evaluated once on the canvas:
 * <ul>
 *   <li>3-6 offset radial metaballs {@code sum r^2 / (d^2 + eps)} around the middle,</li>
 *   <li>distorted by three octaves of seeded value noise, so the rim is organic,</li>
 *   <li>plus 2-5 tendrils (a tapered streak ending in a droplet) and a handful of satellite droplets outside the pool.</li>
 * </ul>
 * Every stage of the family reads the SAME field. Only two things move with the stage: the iso-threshold falls (the metaballs swell
 * and their noise lobes push out, absorbing droplets) and the radial envelope widens (stage 0 reaches about half the canvas radius,
 * stage 4 about 95 % of it, taking in the tendrils). So changing a puddle's model from stage_k to stage_k+1 is the same puddle
 * spreading, never an unrelated shape. Each pixel inside the shape takes its colour from the base squares (tx = x mod width, ty = y
 * mod height, so a grain in your square carries into the puddle): the core square in the thick middle, the mid square around it, and
 * the edge square (or the mid square at lower alpha) on the one-to-two pixel rim. Alpha is thresholded, never blurred.
 * <p>
 * The models are one flat up-facing quad ({@code from [0, 0.05, 0] to [16, 0.05, 16]}) per texture, and an item definition per model
 * ({@code assets/firearms/items/blood/puddle_f<f>_s<s>.json}) so the plugin can switch a display's {@code ITEM_MODEL} component. They carry
 * no tint and no marker of the first-person viewmodel shader: puddles go through the unmodified world depth path. (26.3 models have
 * no {@code shade} key; the quad is lit by its block like any item display.)
 */
final class ProceduralBloodPackBuilder {
    private ProceduralBloodPackBuilder() { }

    static final int STAGES = 5;
    static final String[] BASE_FILES = {"blood_core.png", "blood_mid.png", "blood_edge.png"};

    /** The three colour squares; {@code edge} may be null (the mid square at lower alpha is used instead). */
    record Base(BufferedImage core, BufferedImage mid, BufferedImage edge) { }

    // ------------------------------------------------------------------ the base squares

    /** plugins/Firearms/textures/blood_base/: the files that exist are read; with {@code writeDefaults} and no PNG at all in the
     *  folder, the three default squares are written there first so the feature works out of the box. */
    static Base loadBase(File dir, boolean writeDefaults) {
        boolean any = false;
        if (dir != null && dir.isDirectory()) for (String n : BASE_FILES) if (new File(dir, n).isFile()) any = true;
        if (!any && writeDefaults && dir != null) {
            try {
                dir.mkdirs();
                for (int i = 0; i < 3; i++) ImageIO.write(defaultSquare(i), "png", new File(dir, BASE_FILES[i]));
            } catch (IOException ignored) { }
        }
        BufferedImage core = read(dir, BASE_FILES[0]), mid = read(dir, BASE_FILES[1]), edge = read(dir, BASE_FILES[2]);
        if (core == null && mid == null) { core = defaultSquare(0); mid = defaultSquare(1); if (edge == null) edge = defaultSquare(2); }
        if (core == null) core = mid;
        if (mid == null) mid = core;
        return new Base(core, mid, edge);
    }
    private static BufferedImage read(File dir, String name) {
        if (dir == null) return null;
        File f = new File(dir, name);
        if (!f.isFile()) return null;
        try { BufferedImage im = ImageIO.read(f); return im == null || im.getWidth() < 1 || im.getHeight() < 1 ? null : im; } catch (IOException e) { return null; }
    }

    /** The default squares: 0 core (deep clotted crimson, opaque), 1 mid (arterial red), 2 edge (lighter, semi-translucent). */
    static BufferedImage defaultSquare(int kind) {
        int[][] rgb = {{92, 5, 9}, {152, 12, 17}, {196, 34, 34}};
        int alpha = kind == 2 ? 150 : kind == 1 ? 242 : 255;
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
            double g = 0.9 + 0.2 * hash(x, y, 31L + kind);
            int r = clamp((int) (rgb[kind][0] * g)), gr = clamp((int) (rgb[kind][1] * g)), b = clamp((int) (rgb[kind][2] * g));
            img.setRGB(x, y, (alpha << 24) | (r << 16) | (gr << 8) | b);
        }
        return img;
    }

    // ------------------------------------------------------------------ the shape field of one family

    /** The density of one family on an n x n canvas (computed once, read by every stage). */
    static final class Field {
        final int n; final double[] density; final double[] rho;   // rho = distance from the canvas centre, 0..1 at the edge of the inscribed circle
        Field(int family, int n) {
            this.n = n; density = new double[n * n]; rho = new double[n * n];
            Random rnd = new Random(0x9E3779B97F4A7C15L * (family + 1) + 0x632BE59BD9B4E019L);
            int balls = 3 + rnd.nextInt(4);
            double[][] mb = new double[balls][3];   // x, y, r in canvas-radius units
            for (int i = 0; i < balls; i++) {
                double a = rnd.nextDouble() * Math.PI * 2, d = i == 0 ? 0.04 : 0.14 + rnd.nextDouble() * 0.22;
                mb[i][0] = Math.cos(a) * d; mb[i][1] = Math.sin(a) * d; mb[i][2] = (i == 0 ? 0.27 : 0.15) + rnd.nextDouble() * 0.10;
            }
            int tendrils = 2 + rnd.nextInt(4);
            double[][] td = new double[tendrils][4];   // angle, length, half-width, droplet radius
            for (int i = 0; i < tendrils; i++) { td[i][0] = rnd.nextDouble() * Math.PI * 2; td[i][1] = 0.6 + rnd.nextDouble() * 0.34; td[i][2] = 0.045 + rnd.nextDouble() * 0.035; td[i][3] = 0.04 + rnd.nextDouble() * 0.03; }
            int sats = 4 + rnd.nextInt(6);
            double[][] sd = new double[sats][3];
            for (int i = 0; i < sats; i++) { double a = rnd.nextDouble() * Math.PI * 2, d = 0.5 + rnd.nextDouble() * 0.45; sd[i][0] = Math.cos(a) * d; sd[i][1] = Math.sin(a) * d; sd[i][2] = 0.03 + rnd.nextDouble() * 0.04; }
            long ns = rnd.nextLong();
            for (int py = 0; py < n; py++) for (int px = 0; px < n; px++) {
                double u = (px + 0.5) / n * 2 - 1, v = (py + 0.5) / n * 2 - 1;
                double m = 0;
                for (double[] b : mb) { double dx = u - b[0], dy = v - b[1]; m += b[2] * b[2] / (dx * dx + dy * dy + 0.006); }
                double noise = fbm(u * 3.0 + 5, v * 3.0 + 5, ns);
                double dens = m * (1 + 0.95 * noise);
                for (double[] t : td) {
                    double ca = Math.cos(t[0]), sa = Math.sin(t[0]);
                    double along = u * ca + v * sa, perp = -u * sa + v * ca;
                    if (along > 0.15 && along < t[1]) {
                        double taper = 1 - 0.65 * (along - 0.15) / (t[1] - 0.15);
                        double w = t[2] * taper * (1 + 0.35 * noise);
                        dens += 1.3 * Math.exp(-(perp * perp) / (w * w));
                    }
                    double dx = u - ca * t[1], dy = v - sa * t[1];
                    dens += t[3] * t[3] / (dx * dx + dy * dy + 0.0006);
                }
                for (double[] s : sd) { double dx = u - s[0], dy = v - s[1]; dens += s[2] * s[2] / (dx * dx + dy * dy + 0.0006); }
                density[py * n + px] = dens;
                rho[py * n + px] = Math.sqrt(u * u + v * v);
            }
        }
    }
    /** Three octaves of seeded value noise in [-1, 1]. */
    private static double fbm(double x, double y, long seed) {
        double sum = 0, amp = 1, norm = 0, f = 1;
        for (int o = 0; o < 3; o++) { sum += amp * valueNoise(x * f, y * f, seed + o * 101L); norm += amp; amp *= 0.5; f *= 2.1; }
        return sum / norm;
    }
    private static double valueNoise(double x, double y, long seed) {
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        double fx = x - x0, fy = y - y0, sx = fx * fx * (3 - 2 * fx), sy = fy * fy * (3 - 2 * fy);
        double a = hash(x0, y0, seed) * 2 - 1, b = hash(x0 + 1, y0, seed) * 2 - 1, c = hash(x0, y0 + 1, seed) * 2 - 1, d = hash(x0 + 1, y0 + 1, seed) * 2 - 1;
        return (a * (1 - sx) + b * sx) * (1 - sy) + (c * (1 - sx) + d * sx) * sy;
    }

    // ------------------------------------------------------------------ the stages

    /** The radial envelope of stage s (share of the canvas radius): 0.55 at stage 0 up to 0.97 at stage 4; monotone in s. */
    static double envelope(int stage) { return 0.55 + (0.97 - 0.55) * Math.max(0, Math.min(STAGES - 1, stage)) / (STAGES - 1.0); }
    /** The iso-threshold of stage s: 1.0 at stage 0 falling to 0.38 at stage 4; monotone in s. */
    static double threshold(int stage) { return 1.0 - 0.62 * Math.max(0, Math.min(STAGES - 1, stage)) / (STAGES - 1.0); }

    /** Is the pixel part of the puddle at this stage? Both ingredients only ever grow with the stage, so stage k is inside stage k+1. */
    static boolean inside(Field f, int idx, int stage) {
        double env = envelope(stage), rho = f.rho[idx];
        double g = rho <= env * 0.82 ? 1.0 : rho >= env ? 0.0 : 1.0 - (rho - env * 0.82) / (env * 0.18);
        return f.density[idx] * g >= threshold(stage);
    }

    /** One family's stage as a PNG on an n x n canvas, coloured from the base squares. */
    static byte[] puddlePng(Field f, int stage, Base base) throws IOException {
        int n = f.n;
        BufferedImage img = new BufferedImage(n, n, BufferedImage.TYPE_INT_ARGB);
        boolean[] in = new boolean[n * n];
        for (int i = 0; i < in.length; i++) in[i] = inside(f, i, stage);
        double tau = threshold(stage);
        for (int py = 0; py < n; py++) for (int px = 0; px < n; px++) {
            int i = py * n + px;
            if (!in[i]) continue;
            // the 1-2 pixel rim: an inside pixel with an outside 4-neighbour (1) or an outside neighbour two pixels away (2)
            int rim = 0;
            if (!at(in, n, px - 1, py) || !at(in, n, px + 1, py) || !at(in, n, px, py - 1) || !at(in, n, px, py + 1)) rim = 1;
            else if (!at(in, n, px - 2, py) || !at(in, n, px + 2, py) || !at(in, n, px, py - 2) || !at(in, n, px, py + 2)) rim = 2;
            double d = f.density[i] * Math.min(1.0, edgeFactor(f, i, stage));
            BufferedImage src;
            if (rim == 1 || (rim == 2 && hash(px, py, 7) < 0.5)) src = base.edge() != null ? base.edge() : base.mid();
            else if (d >= tau * 3.2) src = base.core();
            else src = base.mid();
            int argb = src.getRGB(px % src.getWidth(), py % src.getHeight());
            int a = argb >>> 24;
            if (a < 128) continue;   // crisp pixel art: a source pixel is kept as drawn or dropped, never blurred
            img.setRGB(px, py, (a << 24) | (argb & 0xFFFFFF));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
    private static double edgeFactor(Field f, int idx, int stage) {
        double env = envelope(stage), rho = f.rho[idx];
        return rho <= env * 0.82 ? 1.0 : Math.max(0, 1.0 - (rho - env * 0.82) / (env * 0.18));
    }
    private static boolean at(boolean[] in, int n, int x, int y) { return x >= 0 && y >= 0 && x < n && y < n && in[y * n + x]; }

    /** Opaque pixels / all pixels at a stage, and the furthest opaque pixel from the centre as a share of the canvas radius (tests, tuning). */
    static double[] measure(Field f, int stage) {
        int count = 0; double far = 0;
        for (int i = 0; i < f.density.length; i++) if (inside(f, i, stage)) { count++; far = Math.max(far, f.rho[i]); }
        return new double[]{count / (double) f.density.length, far};
    }

    // ------------------------------------------------------------------ pack files

    static String textureName(int family, int stage) { return "puddle_f" + family + "_s" + stage; }

    /** Every pack file of the puddles: textures, models and item definitions (path -> bytes). */
    static Map<String, byte[]> files(int families, int canvas, Base base) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        int n = Math.max(16, Math.min(256, canvas));
        for (int fam = 0; fam < Math.max(1, Math.min(64, families)); fam++) {
            Field field = new Field(fam, n);
            for (int s = 0; s < STAGES; s++) {
                String name = textureName(fam, s);
                out.put("assets/firearms/textures/item/blood/" + name + ".png", puddlePng(field, s, base));
                out.put("assets/firearms/models/item/blood/" + name + ".json", modelJson(name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.put("assets/firearms/items/blood/" + name + ".json", itemJson(name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    /** A flat horizontal quad, up face only, no tint. */
    static String modelJson(String name) {
        JsonObject model = new JsonObject();
        model.addProperty("ambientocclusion", false);
        JsonObject tex = new JsonObject();
        tex.addProperty("0", "firearms:item/blood/" + name);
        tex.addProperty("particle", "firearms:item/blood/" + name);
        model.add("textures", tex);
        JsonArray elements = new JsonArray();
        JsonObject e = new JsonObject();
        e.add("from", arr(0, 0.05, 0));
        e.add("to", arr(16, 0.05, 16));
        JsonObject faces = new JsonObject();
        JsonObject up = new JsonObject(); up.add("uv", arr(0, 0, 16, 16)); up.addProperty("texture", "#0"); faces.add("up", up);
        e.add("faces", faces);
        elements.add(e);
        model.add("elements", elements);
        JsonObject disp = new JsonObject();
        JsonObject fixed = new JsonObject();
        fixed.add("scale", arr(1, 1, 1));
        disp.add("fixed", fixed);
        model.add("display", disp);
        return new GsonBuilder().create().toJson(model);
    }
    /** assets/firearms/items/blood/<name>.json: the client item definition behind the ITEM_MODEL key firearms:blood/<name>. */
    static String itemJson(String name) {
        JsonObject root = new JsonObject();
        JsonObject m = new JsonObject();
        m.addProperty("type", "minecraft:model");
        m.addProperty("model", "firearms:item/blood/" + name);
        root.add("model", m);
        return new GsonBuilder().create().toJson(root);
    }
    private static JsonArray arr(double... v) { JsonArray a = new JsonArray(); for (double d : v) a.add(d); return a; }

    private static double hash(int x, int y, long seed) {
        long h = x * 374761393L + y * 668265263L + seed * 2246822519L;
        h = (h ^ (h >>> 13)) * 1274126177L;
        return ((h ^ (h >>> 16)) & 0xFFFFFF) / (double) 0x1000000;
    }
    private static int clamp(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
}
