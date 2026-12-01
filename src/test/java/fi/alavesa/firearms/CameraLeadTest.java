package fi.alavesa.firearms;

import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The camera-lead layer's maths (0.37): soft clamp, sights rule, settle, flick accumulator, recoil debt, signs, order. */
class CameraLeadTest {

    @Test
    void hipLeadIsASoftClampSignedLikeTheTurn() {
        assertEquals(0, ComposableWeaponAnimator.leadHip(0, 0.09, 6), 1e-12);
        double slow = ComposableWeaponAnimator.leadHip(2, 0.09, 6), fast = ComposableWeaponAnimator.leadHip(10, 0.09, 6), flick = ComposableWeaponAnimator.leadHip(60, 0.09, 6);
        assertTrue(slow > 0 && slow < fast && fast < flick && flick < 6, slow + " " + fast + " " + flick);
        assertEquals(Math.tanh(0.9) * 6, fast, 1e-9, "tanh(omega * sensitivity) * max");
        assertEquals(-fast, ComposableWeaponAnimator.leadHip(-10, 0.09, 6), 1e-12, "a turn to the left leads left");
        assertEquals(0, ComposableWeaponAnimator.leadHip(10, 0.09, 0), 1e-12, "max 0 = off");
    }

    @Test
    void sightsLeadIsSubtleUnderTrackingAndBoundedOnAFlick() {
        // ordinary tracking (2.5 deg/tick) gives the base 1.5 degrees exactly; a flick saturates below the cap
        assertEquals(1.5, ComposableWeaponAnimator.leadAim(2.5, 1.5, 2.5, 5.0), 1e-9);
        double tracking = ComposableWeaponAnimator.leadAim(1.8, 1.5, 2.5, 5.0);
        assertTrue(tracking >= 1.0 && tracking <= 2.0, "1-2 degrees under normal tracking: " + tracking);
        double flick = ComposableWeaponAnimator.leadAim(40, 1.5, 2.5, 5.0);
        assertTrue(flick > 4.5 && flick < 5.0, "a flick is capped: " + flick);
        assertEquals(-flick, ComposableWeaponAnimator.leadAim(-40, 1.5, 2.5, 5.0), 1e-12);
    }

    @Test
    void onTheSightsTheVerticalLeadIsExactlyZero() {
        ComposableWeaponAnimator anim = new ComposableWeaponAnimator(null);
        ComposableWeaponAnimator.State st = new ComposableWeaponAnimator.State();
        st.aimProgress = 1;   // fully on the sights
        var in = new ComposableWeaponAnimator.Inputs(true, false, false, false, false, 50);
        double yaw = 0, pitch = 0;
        anim.tickCamera(null, st, in, yaw, pitch, false);
        for (int i = 0; i < 10; i++) { yaw += 6; pitch += 6; anim.tickCamera(null, st, in, yaw, pitch, true); }   // a diagonal swing
        assertEquals(0, st.leadPitch, 1e-12, "no vertical sway while aiming");
        assertTrue(st.leadYaw > 0.5, "the horizontal lead is there: " + st.leadYaw);
        assertTrue(st.leadYaw <= 5.0 + 1e-9);
        // the mouse stops: it settles back to centre, monotonically, without overshoot
        double prev = st.leadYaw;
        for (int i = 0; i < 70; i++) { anim.tickCamera(null, st, in, yaw, pitch, true); assertTrue(st.leadYaw <= prev + 1e-12 && st.leadYaw >= 0, "tick " + i + ": " + st.leadYaw); prev = st.leadYaw; }
        assertEquals(0, st.leadYaw, 1e-3);
    }

    @Test
    void atTheHipBothAxesLeadIntoTheTurnAndSettleBack() {
        ComposableWeaponAnimator anim = new ComposableWeaponAnimator(null);
        ComposableWeaponAnimator.State st = new ComposableWeaponAnimator.State();
        var in = new ComposableWeaponAnimator.Inputs(false, false, false, false, false, 50);
        anim.tickCamera(null, st, in, 10, -5, false);
        double yaw = 10, pitch = -5;
        for (int i = 0; i < 8; i++) { yaw -= 8; pitch += 4; anim.tickCamera(null, st, in, yaw, pitch, true); }   // left and down
        assertTrue(st.leadYaw < -1, "leads left: " + st.leadYaw);
        assertTrue(st.leadPitch > 0.5, "leads down: " + st.leadPitch);
        assertTrue(Math.abs(st.leadYaw) < 6 && Math.abs(st.leadPitch) < 6 * 0.7 + 1e-9);
        for (int i = 0; i < 60; i++) anim.tickCamera(null, st, in, yaw, pitch, true);
        assertEquals(0, st.leadYaw, 1e-3); assertEquals(0, st.leadPitch, 1e-3); assertEquals(0, st.leadRoll, 1e-3);
    }

    @Test
    void yawWrapsAtTheSeamAndATeleportIsNotAFlick() {
        assertEquals(2, ComposableWeaponAnimator.wrapDegrees(181 - 179), 1e-12);
        assertEquals(2, ComposableWeaponAnimator.wrapDegrees(-179 - 179), 1e-12, "179 -> -179 is two degrees to the right across the seam");
        assertEquals(10, ComposableWeaponAnimator.wrapDegrees(370), 1e-12);
        ComposableWeaponAnimator anim = new ComposableWeaponAnimator(null);
        ComposableWeaponAnimator.State st = new ComposableWeaponAnimator.State();
        var in = new ComposableWeaponAnimator.Inputs(false, false, false, false, false, 50);
        anim.tickCamera(null, st, in, 179, 0, false);
        anim.tickCamera(null, st, in, -179, 0, true);       // 2 degrees to the right across the seam
        assertTrue(st.omegaYaw > 0 && st.omegaYaw < 2.1, "" + st.omegaYaw);
        anim.tickCamera(null, st, in, 0, 0, true);          // 179 degrees in one tick: a teleport, ignored
        assertTrue(Math.abs(st.omegaYaw) < 2.1);
    }

    @Test
    void instabilityChargesWithTheSwingDecaysOverSomeTicksAndRecoilIsNotCounted() {
        double v = 0;
        for (int i = 0; i < 5; i++) v = ComposableWeaponAnimator.instabilityStep(v, 12, 0.05, 8);   // a hard swing
        assertTrue(v > 0.05 && v <= 1, "charged: " + v);
        double peak = v;
        int ticks = 0;
        while (v > 0.05 && ticks < 100) { v = ComposableWeaponAnimator.instabilityStep(v, 0, 0.05, 8); ticks++; }
        assertTrue(ticks >= 6 && ticks <= 24, "drains in a handful of ticks, not instantly and not forever: " + ticks + " from " + peak);
        assertEquals(1, ComposableWeaponAnimator.instabilityStep(0.9, 1000, 0.05, 8), 1e-12, "clamped to 1");
        // recoil debt: a kick of 3 degrees up (pitch -3) sent by the plugin is consumed out of the observed delta
        double[] r = ComposableWeaponAnimator.consumeDebt(-3.0, -3.0);
        assertEquals(0, r[0], 1e-12); assertEquals(0, r[1], 1e-12);
        r = ComposableWeaponAnimator.consumeDebt(-4.0, -3.0);                 // the player also pulled down a degree
        assertEquals(-1.0, r[0], 1e-12); assertEquals(0, r[1], 1e-12);
        r = ComposableWeaponAnimator.consumeDebt(2.0, -3.0);                  // opposite sign: nothing consumed
        assertEquals(2.0, r[0], 1e-12); assertEquals(-3.0, r[1], 1e-12);
        ComposableWeaponAnimator anim = new ComposableWeaponAnimator(null);
        ComposableWeaponAnimator.State st = new ComposableWeaponAnimator.State();
        var in = new ComposableWeaponAnimator.Inputs(false, false, false, false, false, 50);
        anim.tickCamera(null, st, in, 0, 0, false);
        st.debtPitch = -3; st.debtYaw = 0.5;
        anim.tickCamera(null, st, in, 0.5, -3, true);     // exactly the kick comes back from the client
        assertEquals(0, st.omegaPitch, 1e-9, "the kick is not the player's turn");
        assertEquals(0, st.omegaYaw, 1e-9);
        assertEquals(0, st.instability, 1e-9);
    }

    @Test
    void leadQuaternionTurnsTheMuzzleIntoTheTurn() {
        Vector3f muzzle = new Vector3f(0, 0, -1);   // the gun points along -Z in view space
        Vector3f right = ComposableWeaponAnimator.leadQuaternion(10, 0, 0, 1, 1).transform(new Vector3f(muzzle));
        assertTrue(right.x > 0.1 && Math.abs(right.y) < 1e-6, "a yaw lead to the right (camera turning right) points the muzzle right: " + right);
        Vector3f down = ComposableWeaponAnimator.leadQuaternion(0, 10, 0, 1, 1).transform(new Vector3f(muzzle));
        assertTrue(down.y < -0.1 && Math.abs(down.x) < 1e-6, "a pitch lead downward (camera turning down) points the muzzle down: " + down);
        Vector3f flipped = ComposableWeaponAnimator.leadQuaternion(10, 0, 0, -1, 1).transform(new Vector3f(muzzle));
        assertTrue(flipped.x < -0.1, "yaw-sign -1 flips it");
        Quaternionf none = ComposableWeaponAnimator.leadQuaternion(0, 0, 0, 1, 1);
        assertEquals(1, Math.abs(none.w), 1e-9);
    }

    @Test
    void settleApproachesWithoutOvershootAndRisesFaster() {
        double x = 0;
        for (int i = 0; i < 3; i++) x = ComposableWeaponAnimator.approach(x, 4, 2, 5);
        double risen = x;
        assertTrue(risen > 2.5 && risen < 4, "rises fast: " + risen);
        double y = risen;
        for (int i = 0; i < 3; i++) y = ComposableWeaponAnimator.approach(y, 0, 2, 5);
        assertTrue(y > 0 && y < risen && y > risen - 3, "settles slower than it rose: " + y);
        for (int i = 0; i < 100; i++) { y = ComposableWeaponAnimator.approach(y, 0, 2, 5); assertTrue(y >= 0); }
        assertEquals(0, y, 1e-6);
    }
}
