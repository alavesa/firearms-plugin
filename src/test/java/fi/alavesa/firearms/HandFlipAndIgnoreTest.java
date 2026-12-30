package fi.alavesa.firearms;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 0.46: the arm-texture flip and the hand-ignore animation policy. */
class HandFlipAndIgnoreTest {

    @Test
    void flipIsAnInvolutionOnEveryArmPixel() {
        for (boolean slim : new boolean[]{false, true})
            for (var side : BBModelHandSkinCompiler.Side.values()) for (boolean sleeve : new boolean[]{false, true}) for (var face : BBModelHandSkinCompiler.ArmFace.values()) {
                int[] r = BBModelHandSkinCompiler.uv(side, slim, sleeve, face);
                for (int u = r[0]; u < r[2]; u++) for (int v = r[1]; v < r[3]; v++) {
                    int[] f = ArmSkin.flipUv(u, v, slim);
                    int[] back = ArmSkin.flipUv(f[0], f[1], slim);
                    assertArrayEquals(new int[]{u, v}, back, "flip twice = identity at " + u + "," + v + " slim=" + slim);
                    // the flipped pixel is on the SAME face of the OTHER arm
                    var other = side == BBModelHandSkinCompiler.Side.RIGHT ? BBModelHandSkinCompiler.Side.LEFT : BBModelHandSkinCompiler.Side.RIGHT;
                    int[] t = BBModelHandSkinCompiler.uv(other, slim, sleeve, face);
                    assertTrue(f[0] >= t[0] && f[0] < t[2] && f[1] >= t[1] && f[1] < t[3], "lands on the other arm's " + face);
                }
            }
    }

    @Test
    void flipMirrorsLeftRightAndKeepsTheRow() {
        // right arm front (44..48, 20..32): its leftmost column goes to the left arm front's rightmost one, same row
        int[] r = BBModelHandSkinCompiler.uv(BBModelHandSkinCompiler.Side.RIGHT, false, false, BBModelHandSkinCompiler.ArmFace.FRONT);
        int[] l = BBModelHandSkinCompiler.uv(BBModelHandSkinCompiler.Side.LEFT, false, false, BBModelHandSkinCompiler.ArmFace.FRONT);
        assertArrayEquals(new int[]{l[2] - 1, l[1] + 3}, ArmSkin.flipUv(r[0], r[1] + 3, false));
        assertArrayEquals(new int[]{l[0], l[1]}, ArmSkin.flipUv(r[2] - 1, r[1], false));
        // slim arms are 3 px wide: the mirror is inside 3 columns
        int[] rs = BBModelHandSkinCompiler.uv(BBModelHandSkinCompiler.Side.RIGHT, true, false, BBModelHandSkinCompiler.ArmFace.FRONT);
        int[] ls = BBModelHandSkinCompiler.uv(BBModelHandSkinCompiler.Side.LEFT, true, false, BBModelHandSkinCompiler.ArmFace.FRONT);
        assertEquals(3, rs[2] - rs[0]);
        assertArrayEquals(new int[]{ls[2] - 1, ls[1]}, ArmSkin.flipUv(rs[0], rs[1], true));
    }

    @Test
    void pixelsOutsideTheArmsAreUntouched() {
        assertArrayEquals(new int[]{0, 0}, ArmSkin.flipUv(0, 0, false));   // head
        assertArrayEquals(new int[]{10, 40}, ArmSkin.flipUv(10, 40, false));
    }

    @Test
    void ignorePolicyMatchesClipNamesCaseInsensitivelyWithWildcards() {
        var p = new HandAnimationPolicy(List.of("Reload", "inspect*", "*_semi*"), HandAnimationPolicy.Mode.STATIC_ATTACHED);
        assertTrue(p.ignores("reload", "reload"));
        assertTrue(p.ignores("inspect", "inspect_2"));
        assertTrue(p.ignores("fire", "shoot_semi_auto"), "matches the bbmodel's own name too");
        assertFalse(p.ignores("fire", "shoot"));
        assertFalse(p.ignores("draw", "draw"));
        assertFalse(p.ignores("static", "static"), "the holding pose is never ignored");
        assertFalse(new HandAnimationPolicy(List.of("*"), HandAnimationPolicy.Mode.STATIC_ATTACHED).ignores("static", "idle"));
        assertTrue(new HandAnimationPolicy(List.of(), HandAnimationPolicy.Mode.STATIC_ATTACHED).isEmpty());
    }

    @Test
    void modesParseWithSynonymsAndFallBack() {
        assertEquals(HandAnimationPolicy.Mode.STATIC, HandAnimationPolicy.Mode.parse("Static", HandAnimationPolicy.Mode.STATIC_ATTACHED));
        assertEquals(HandAnimationPolicy.Mode.STATIC_ATTACHED, HandAnimationPolicy.Mode.parse("attached", HandAnimationPolicy.Mode.STATIC));
        assertEquals(HandAnimationPolicy.Mode.STATIC_ATTACHED, HandAnimationPolicy.Mode.parse("nonsense", HandAnimationPolicy.Mode.STATIC_ATTACHED));
        assertEquals(HandAnimationPolicy.Mode.STATIC, HandAnimationPolicy.Mode.parse(null, HandAnimationPolicy.Mode.STATIC));
    }
}
