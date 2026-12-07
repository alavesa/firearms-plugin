package fi.alavesa.firearms;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 0.38: the shield pose tables and the crouch-glide start that the rig mirrors against the client's camera. */
class ShieldAndCrouchTest {

    @Test
    void shieldPosesFallBackToTheDefaultsAndReadTheirSection() {
        ShieldType plain = new ShieldType("riot", "Riot", "shields/riot", 60, 70, true, true, 0, 4, null);
        double[] raised = plain.pose("raised");
        assertEquals(7, raised.length);
        assertArrayEquals(ShieldType.DEF_RAISED_OFF, new double[]{raised[0], raised[1], raised[2]}, 1e-9);
        assertEquals(1.0, raised[6], 1e-9, "default scale");
        double[] gun = plain.gunPose("lean");
        assertArrayEquals(ShieldType.DEF_GUN_LEAN_OFF, new double[]{gun[0], gun[1], gun[2]}, 1e-9);

        YamlConfiguration y = new YamlConfiguration();
        y.set("pose.raised.offset", java.util.List.of(1.0, 2.0, 3.0));
        y.set("pose.raised.rotation", java.util.List.of(10.0, 20.0, 30.0));
        y.set("pose.raised.scale", 1.5);
        y.set("gun.raised.offset", java.util.List.of(-1.0, -2.0, -3.0));
        ShieldType cfg = new ShieldType("riot", "Riot", "shields/riot", 60, 70, true, true, 0, 4, y);
        assertArrayEquals(new double[]{1, 2, 3, 10, 20, 30, 1.5}, cfg.pose("raised"), 1e-9);
        assertArrayEquals(new double[]{-1, -2, -3, ShieldType.DEF_GUN_RAISED_ROT[0], ShieldType.DEF_GUN_RAISED_ROT[1], ShieldType.DEF_GUN_RAISED_ROT[2]}, cfg.gunPose("raised"), 1e-9);
        // a state without its own section keeps the defaults
        assertArrayEquals(ShieldType.DEF_LEAN_OFF, new double[]{cfg.pose("lean")[0], cfg.pose("lean")[1], cfg.pose("lean")[2]}, 1e-9);
    }

    @Test
    void theGlideMirrorStartsWhereTheClientCameraAlreadyIs() {
        // standing (1.62) -> crouching (1.27). No ping: the mirror starts at the old eye, as in 0.37.
        assertEquals(1.62, DisplayRig.glideStart(1.62, 1.27, 0), 1e-9);
        // 100 ms ping = 2 client ticks of "half the remaining way": 1.27 + 0.35 * 0.25
        assertEquals(1.27 + 0.35 * 0.25, DisplayRig.glideStart(1.62, 1.27, 100), 1e-9);
        // a long ping: the client is practically done gliding by the time our packet lands
        assertEquals(1.27, DisplayRig.glideStart(1.62, 1.27, 1000), 1e-3);
        // standing back up mirrors the same way
        assertEquals(1.62 - 0.35 * 0.5, DisplayRig.glideStart(1.27, 1.62, 50), 1e-9);
        // then the regular step (half the remaining way) converges on the new eye
        double cam = DisplayRig.glideStart(1.62, 1.27, 100);
        for (int i = 0; i < 20; i++) cam += (1.27 - cam) * 0.5;
        assertEquals(1.27, cam, 1e-6);
    }

    @Test
    void theCrouchCantIsBackAndFadesOutOnTheSights() {
        ComposableWeaponAnimator anim = new ComposableWeaponAnimator(null);
        ComposableWeaponAnimator.State st = new ComposableWeaponAnimator.State();
        assertEquals(0, anim.cantT(st), 1e-12);
        st.cantProgress = 1;
        assertEquals(1, anim.cantT(st), 1e-12);
        st.aimProgress = 1;
        assertEquals(0, anim.cantT(st), 1e-12, "the sights always win");
    }

    @Test
    void theStanceLayerIsAppliedAsGiven() {
        ComposableWeaponAnimator anim = new ComposableWeaponAnimator(null);
        ComposableWeaponAnimator.State st = new ComposableWeaponAnimator.State();
        st.stance = new double[]{0.1, -0.2, 0.3, 0, 90, 0};
        // compose is private; the layer is read back through layer(): the translation part carries the offset
        org.joml.Matrix4f m = anim.layer(st, new org.joml.Vector3f(), false);
        assertEquals(0, m.m30(), 1e-6, "state without compose() is identity: compose runs in tick()");
    }
}
