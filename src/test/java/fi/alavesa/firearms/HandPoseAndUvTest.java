package fi.alavesa.firearms;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 0.47: the baked hand matrices of ignored animations (HandPoseMath) and the per-hand skin UV controls (HandUv). */
class HandPoseAndUvTest {
    static double[][] T(double x, double y, double z) { double[][] m = HandPoseMath.identity(); m[0][3] = x; m[1][3] = y; m[2][3] = z; return m; }
    static double[][] Rz(double deg) { double c = Math.cos(Math.toRadians(deg)), s = Math.sin(Math.toRadians(deg)); double[][] m = HandPoseMath.identity(); m[0][0] = c; m[0][1] = -s; m[1][0] = s; m[1][1] = c; return m; }
    static double[] at(double[][] m, double x, double y, double z) { return new double[]{m[0][0] * x + m[0][1] * y + m[0][2] * z + m[0][3], m[1][0] * x + m[1][1] * y + m[1][2] * z + m[1][3], m[2][0] * x + m[2][1] * y + m[2][2] * z + m[2][3]}; }
    static void assertPoint(double[] want, double[] got) { for (int i = 0; i < 3; i++) assertEquals(want[i], got[i], 1e-9, "axis " + i + ": " + java.util.Arrays.toString(got)); }

    /** root -> receiver (turns and slides with the clip) ; root -> slide (slides along z); slide -> hand_l (own keyframe turns it 90 degrees). */
    static HandPoseMath.Skeleton<String> gun(double t) {
        Map<String, String> parent = Map.of("receiver", "", "slide", "", "hand_l", "slide", "mag", "receiver");
        return new HandPoseMath.Skeleton<>() {
            @Override public String parent(String b) { String p = parent.get(b); return p == null || p.isEmpty() ? null : p; }
            @Override public double[][] local(String b, boolean animated) {
                return switch (b) {
                    case "receiver" -> animated ? HandPoseMath.mul(T(5 * t, 0, 0), Rz(90 * t)) : HandPoseMath.identity();
                    case "slide" -> animated ? T(0, 0, 7 * t) : HandPoseMath.identity();
                    case "hand_l" -> animated ? HandPoseMath.mul(T(1, 2, 3), Rz(90)) : T(1, 2, 3);   // its own reload keyframe turns the hand away
                    default -> HandPoseMath.identity();
                };
            }
            @Override public boolean underHand(String b) { return b.equals("hand_l"); }
        };
    }

    double[][] hand(HandAnimationPolicy.Mode mode, double t) {
        var sk = gun(t);
        return HandPoseMath.ignoredWorld(sk, mode, "hand_l", "receiver", new HashMap<>(), new HashMap<>(), new HashMap<>());
    }

    @Test void staticAttachedRidesTheCarrierButPlaysNoOwnKeyframes() {
        double[][] m = hand(HandPoseMath_Mode.ATT, 1);
        // the slide moved 7 along z, the hand's own 90 degree keyframe is ignored: hand = slide * T(1,2,3)
        assertPoint(new double[]{1, 2, 3 + 7}, at(m, 0, 0, 0));
        assertPoint(new double[]{2, 2, 10}, at(m, 1, 0, 0));   // no rotation: +x stays +x
    }

    @Test void staticStaysAtTheHoldingPose() {
        for (double t : new double[]{0, 0.3, 1}) assertPoint(new double[]{1, 2, 3}, at(hand(HandPoseMath_Mode.STATIC, t), 0, 0, 0));
    }

    @Test void receiverLockedFollowsTheReceiverNotTheSlide() {
        double[][] m = hand(HandPoseMath_Mode.LOCK, 1);
        // receiver at t=1: translate 5 along x, turn 90 degrees about z. The hand's holding point (1,2,3) is carried rigidly with it.
        double[][] receiver = HandPoseMath.mul(T(5, 0, 0), Rz(90));
        assertPoint(at(receiver, 1, 2, 3), at(m, 0, 0, 0));
        // and the slide's own z travel does not move it
        assertEquals(3, at(m, 0, 0, 0)[2], 1e-9);
        // the hand keeps its holding-pose orientation relative to the receiver: its +x axis is the receiver's +x turned by 90 degrees = +y
        double[] o = at(m, 0, 0, 0), x = at(m, 1, 0, 0);
        assertPoint(new double[]{0, 1, 0}, new double[]{x[0] - o[0], x[1] - o[1], x[2] - o[2]});
    }

    @Test void handsNeverVanishOrDegenerateWhileIgnoring() {
        for (var mode : HandAnimationPolicy.Mode.values()) for (int i = 0; i <= 20; i++) {
            double[][] m = hand(mode, i / 20.0);
            for (int c = 0; c < 3; c++) {
                double len = Math.sqrt(m[0][c] * m[0][c] + m[1][c] * m[1][c] + m[2][c] * m[2][c]);
                assertEquals(1.0, len, 1e-9, mode + " t=" + i / 20.0 + " column " + c + " must keep scale 1 (a scale of 0 hides the hand)");
            }
            for (double[] row : m) for (double v : row) assertTrue(Double.isFinite(v));
        }
    }

    @Test void blendEndpointsAndSlerpMidpoint() {
        double[][] a = HandPoseMath.identity(), b = HandPoseMath.mul(T(2, 0, 0), Rz(90));
        assertSame(a, HandPoseMath.blend(a, b, 0));
        assertSame(b, HandPoseMath.blend(a, b, 1));
        double[][] mid = HandPoseMath.blend(a, b, 0.5);
        assertPoint(new double[]{1, 0, 0}, new double[]{mid[0][3], mid[1][3], mid[2][3]});
        assertEquals(45, Math.toDegrees(Math.atan2(mid[1][0], mid[0][0])), 1e-6, "slerp: half of 90 degrees");
        for (int c = 0; c < 3; c++) assertEquals(1.0, Math.sqrt(mid[0][c] * mid[0][c] + mid[1][c] * mid[1][c] + mid[2][c] * mid[2][c]), 1e-9, "a rotation blend never shrinks the hand (a lerp of matrices would)");
    }

    @Test void blendTakesTheShortWayRound() {
        double[][] mid = HandPoseMath.blend(Rz(10), Rz(350), 0.5);   // 10 -> -10 degrees through 0, not through 180
        assertEquals(0, Math.toDegrees(Math.atan2(mid[1][0], mid[0][0])), 1e-6);
    }

    @Test void edgeWeightRampsAtBothEnds() {
        assertEquals(0, HandPoseMath.edgeWeight(0, 2, 0.2), 1e-12);
        assertEquals(0, HandPoseMath.edgeWeight(2, 2, 0.2), 1e-12);
        assertEquals(1, HandPoseMath.edgeWeight(1, 2, 0.2), 1e-12);
        assertTrue(HandPoseMath.edgeWeight(0.1, 2, 0.2) > 0 && HandPoseMath.edgeWeight(0.1, 2, 0.2) < 1);
        assertEquals(1, HandPoseMath.edgeWeight(0, 2, 0), 1e-12, "blend 0 = no easing");
    }

    @Test void scaledAwayMatrixBlendsWithoutNaN() {
        double[][] hidden = HandPoseMath.identity(); hidden[0][0] = hidden[1][1] = hidden[2][2] = 0;
        for (double[] row : HandPoseMath.blend(HandPoseMath.identity(), hidden, 0.5)) for (double v : row) assertTrue(Double.isFinite(v));
    }

    // ---- policy: per-hand lists, mode names

    @Test void perHandListsAndModeNames() {
        var p = new HandAnimationPolicy(List.of("reload"), List.of("inspect*"), List.of("draw"), HandAnimationPolicy.Mode.STATIC_ATTACHED);
        assertEquals(HandAnimationPolicy.LEFT | HandAnimationPolicy.RIGHT, p.sides("reload", ""));
        assertEquals(HandAnimationPolicy.LEFT, p.sides("inspect_2", ""));
        assertEquals(HandAnimationPolicy.RIGHT, p.sides("draw", ""));
        assertEquals(0, p.sides("static", "static"), "the holding pose is never ignored");
        assertEquals(0, p.sides("fire", ""));
        assertEquals(HandAnimationPolicy.Mode.RECEIVER_LOCKED, HandAnimationPolicy.Mode.parse("RECEIVER_LOCKED", null));
        assertEquals(HandAnimationPolicy.Mode.STATIC_ATTACHED, HandAnimationPolicy.Mode.parse("static-attached", null));
        assertEquals(HandAnimationPolicy.Mode.STATIC_ATTACHED, HandAnimationPolicy.Mode.parse("gun", null), "0.46 alias");
        assertEquals(HandAnimationPolicy.Mode.STATIC, HandAnimationPolicy.Mode.parse("static", null), "0.46 alias");
    }

    // ---- per-hand skin UV

    @Test void uvFlipsAndRotationsStayInsideTheirFace() {
        int[] r = {44, 20, 48, 32};   // a 4x12 front face
        assertArrayEquals(new int[]{47, 20}, new HandUv(true, false, 0).apply(44, 20, r));
        assertArrayEquals(new int[]{44, 31}, new HandUv(false, true, 0).apply(44, 20, r));
        assertArrayEquals(new int[]{47, 31}, new HandUv(false, false, 180).apply(44, 20, r));
        assertArrayEquals(new int[]{44, 20}, new HandUv(false, false, 90).apply(44, 20, r), "a non-square face cannot turn by 90");
        int[] sq = {48, 16, 52, 20};  // the 4x4 hand face
        assertArrayEquals(new int[]{51, 16}, new HandUv(false, false, 90).apply(48, 16, sq));
        assertArrayEquals(new int[]{48, 19}, new HandUv(false, false, 270).apply(48, 16, sq));
        // a full turn round four quarter turns is the identity for every pixel
        for (int x = 48; x < 52; x++) for (int y = 16; y < 20; y++) {
            int[] p = {x, y};
            for (int i = 0; i < 4; i++) p = new HandUv(false, false, 90).apply(p[0], p[1], sq);
            assertArrayEquals(new int[]{x, y}, p);
        }
        assertEquals(0, new HandUv(false, false, 360).rotate());
        assertEquals(270, new HandUv(false, false, -90).rotate());
    }

    @Test void perHandUvOnlyTouchesItsOwnArmBaseAndSleeve() {
        HandUv flip = new HandUv(true, false, 0);
        // right arm front (base layer) and its sleeve layer: left hand's setting leaves them alone, right hand's flips them inside the face
        assertArrayEquals(new int[]{44, 24}, ArmSkin.orient(44, 24, false, flip, HandUv.NONE));
        assertArrayEquals(new int[]{47, 24}, ArmSkin.orient(44, 24, false, HandUv.NONE, flip));
        assertArrayEquals(new int[]{47, 40}, ArmSkin.orient(44, 40, false, HandUv.NONE, flip), "right sleeve layer (v 32..48) flips inside the sleeve, not the base");
        // left arm front at (36..40, 52..64) belongs to the left hand
        assertArrayEquals(new int[]{39, 56}, ArmSkin.orient(36, 56, false, flip, HandUv.NONE));
        assertArrayEquals(new int[]{36, 56}, ArmSkin.orient(36, 56, false, HandUv.NONE, flip));
        // outside every arm: untouched
        assertArrayEquals(new int[]{5, 5}, ArmSkin.orient(5, 5, false, flip, flip));
    }

    @Test void everyHandAliasOfTheSpecIsAHandBoneSoItIsLeftOutOfTheRestModel() {
        for (String n : List.of("left_hand", "right_hand", "l_hand", "r_hand", "left_arm", "right_arm", "hand_l", "arm_r", "LeftHand", "right_arm_sleeve"))
            assertTrue(BBModelHandSkinCompiler.isHandBoneName(n, List.of("hand", "arm")), n);
        for (String n : List.of("receiver", "slide", "magazine", "handguard", "armor_plate"))
            assertFalse(BBModelHandSkinCompiler.isHandBoneName(n, List.of("hand", "arm")), n);
    }

    static final class HandPoseMath_Mode {
        static final HandAnimationPolicy.Mode ATT = HandAnimationPolicy.Mode.STATIC_ATTACHED, LOCK = HandAnimationPolicy.Mode.RECEIVER_LOCKED, STATIC = HandAnimationPolicy.Mode.STATIC;
    }
}
