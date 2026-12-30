package fi.alavesa.firearms;

import org.bukkit.configuration.ConfigurationSection;

/**
 * 0.47: how one hand reads the skin. Every arm face of the 64x64 skin (base layer AND sleeve layer) is flipped and/or turned
 * inside its own rectangle before the colour is read, so a skin that reaches the hand mirrored, upside down or turned can be
 * put right per hand. Config {@code hands.left / hands.right: { flip-horizontal, flip-vertical, rotate-uv }}, per gun the same
 * keys under {@code anim: hands: left / right:}. Applied at runtime, in {@link ArmSkin#colorsFor}: no pack rebuild.
 * <p>
 * Rotation is by 0/90/180/270 degrees clockwise. A face that is not square (the 4x12 sides of an arm, a slim 3x4 hand) can
 * only be turned by 180; a 90/270 setting leaves such a face unturned (4x4 shoulder and hand faces turn fully).
 */
record HandUv(boolean flipH, boolean flipV, int rotate) {
    static final HandUv NONE = new HandUv(false, false, 0);

    HandUv {
        rotate = ((rotate % 360) + 360) % 360;
        rotate = (rotate / 90) * 90;
    }

    boolean isNone() { return !flipH && !flipV && rotate == 0; }

    /** Keys of {@code s} win over {@code fallback}; a missing section or key keeps the fallback's value. */
    static HandUv read(ConfigurationSection s, HandUv fallback) {
        if (s == null) return fallback;
        return new HandUv(s.contains("flip-horizontal") ? s.getBoolean("flip-horizontal") : fallback.flipH,
            s.contains("flip-vertical") ? s.getBoolean("flip-vertical") : fallback.flipV,
            s.contains("rotate-uv") ? s.getInt("rotate-uv") : fallback.rotate);
    }

    /** The pixel of the rectangle {@code r = [u1, v1, u2, v2)} that this hand shows at skin pixel (u, v) of that rectangle. */
    int[] apply(int u, int v, int[] r) {
        if (isNone()) return new int[]{u, v};
        int w = r[2] - r[0], h = r[3] - r[1], x = u - r[0], y = v - r[1];
        int turn = rotate;
        if (w != h && (turn == 90 || turn == 270)) turn = 0;
        int nx = x, ny = y;
        switch (turn) {
            case 90 -> { nx = w - 1 - y; ny = x; }
            case 180 -> { nx = w - 1 - x; ny = h - 1 - y; }
            case 270 -> { nx = y; ny = h - 1 - x; }
            default -> { }
        }
        if (flipH) nx = w - 1 - nx;
        if (flipV) ny = h - 1 - ny;
        return new int[]{r[0] + nx, r[1] + ny};
    }

    String key() { return isNone() ? "" : (flipH ? "h" : "") + (flipV ? "v" : "") + (rotate != 0 ? "r" + rotate : ""); }
}
