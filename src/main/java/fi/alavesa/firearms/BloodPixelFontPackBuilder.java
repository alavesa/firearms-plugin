package fi.alavesa.firearms;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The pack side of the live pixel blood (0.44): the font {@code firearms:blood_pixel}.
 *
 * <p>A puddle is one TextDisplay whose text is a pixel canvas, so the font has to put cells next to each other with no
 * seam. Two vanilla facts decide its shape: a text display advances every "\n" line by exactly 10 font units (the
 * line height 9 + 1), so every bar is 10 tall with ascent 9; and a bitmap glyph advances by its width + 1, which a
 * following {@code } (a space glyph of advance -1) cancels, so "bar + kerning" advances by exactly its width.
 * Bars are 10 * w wide for w = 1, 2, 4, 8, 16, 32, 64 (U+E100..U+E106): a run of n equal pixels is its binary
 * decomposition, a 45 pixel run costs four glyph pairs instead of 45 characters. Empty pixels are space glyphs of
 * advance 10 * w (U+E010..U+E016).</p>
 */
final class BloodPixelFontPackBuilder {
    static final String NS = "firearms";
    /** Pixel widths of the bar glyphs, index i = U+E100 + i / space U+E010 + i. */
    static final int[] WIDTHS = {1, 2, 4, 8, 16, 32, 64};
    static final char BAR_BASE = '';
    static final char SPACE_BASE = '';
    /** Advance -1: cancels the +1 a bitmap glyph adds after itself. */
    static final char KERN = '';
    /** Font units per pixel: the line step of a text display. */
    static final int UNITS = 10;

    private BloodPixelFontPackBuilder() { }

    static char bar(int i) { return (char) (BAR_BASE + i); }
    static char space(int i) { return (char) (SPACE_BASE + i); }

    /** Zip path -> bytes of everything the font needs. */
    static Map<String, byte[]> files() {
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (int i = 0; i < WIDTHS.length; i++) out.put("assets/" + NS + "/textures/font/blood_bar_" + WIDTHS[i] + ".png", barPng(WIDTHS[i]));
        out.put("assets/" + NS + "/font/blood_pixel.json", fontJson().getBytes(StandardCharsets.UTF_8));
        return out;
    }

    /** An opaque white (10 * w) x 10 bitmap: tinted by the text colour it becomes the shade of the run. */
    static byte[] barPng(int w) {
        BufferedImage img = new BufferedImage(UNITS * w, UNITS, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < UNITS; y++) for (int x = 0; x < UNITS * w; x++) img.setRGB(x, y, 0xFFFFFFFF);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(img, "png", bos);
            return bos.toByteArray();
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** blood_pixel.json (escapes written by hand so the private-use characters survive any encoder). */
    static String fontJson() {
        StringBuilder sb = new StringBuilder("{\n  \"providers\": [\n");
        sb.append("    { \"type\": \"space\", \"advances\": {\n");
        sb.append("      \"").append(esc(KERN)).append("\": -1");
        for (int i = 0; i < WIDTHS.length; i++) sb.append(",\n      \"").append(esc(space(i))).append("\": ").append(UNITS * WIDTHS[i]);
        sb.append("\n    } }");
        for (int i = 0; i < WIDTHS.length; i++) {
            sb.append(",\n    { \"type\": \"bitmap\", \"file\": \"").append(NS).append(":font/blood_bar_").append(WIDTHS[i])
              .append(".png\", \"height\": ").append(UNITS).append(", \"ascent\": 9, \"chars\": [\"").append(esc(bar(i))).append("\"] }");
        }
        return sb.append("\n  ]\n}\n").toString();
    }

    private static String esc(char c) { return String.format("\\u%04x", (int) c); }
}
