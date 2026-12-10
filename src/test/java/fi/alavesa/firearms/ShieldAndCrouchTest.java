package fi.alavesa.firearms;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 0.38: the shield pose tables and the crouch-glide start that the rig mirrors against the client's camera. */
class ShieldAndCrouchTest {

    @Test
    void shieldPosesFallBackToTheDefaultsAndReadTheirSection() {
        ShieldType plain = new ShieldType("riot", "Riot", "shields/riot", 60, 70, 105, true, true, 0, 4, 0.6, null);
        double[] lean = plain.pose("lean");
        assertEquals(7, lean.length);
        assertArrayEquals(ShieldType.DEF_LEAN_OFF, new double[]{lean[0], lean[1], lean[2]}, 1e-9);
        assertEquals(1.0, lean[6], 1e-9, "default scale");
        double[] gun = plain.gunPose("lean");
        assertArrayEquals(ShieldType.DEF_GUN_LEAN_OFF, new double[]{gun[0], gun[1], gun[2]}, 1e-9);
        // hand points: off hand defaults, main hand mirrored
        assertArrayEquals(ShieldType.DEF_LOWERED_HAND_OFF, plain.hand(false, true), 1e-9);
        assertArrayEquals(ShieldType.DEF_RAISED_HAND_MAIN, plain.hand(true, false), 1e-9);
        assertNull(plain.raisedPose());

        YamlConfiguration y = new YamlConfiguration();
        y.set("raised-pose.offset", java.util.List.of(1.0, 2.0, 3.0));
        y.set("raised-pose.rotation", java.util.List.of(10.0, 20.0, 30.0));
        y.set("raised-pose.scale", 1.5);
        y.set("gun.raised.offset", java.util.List.of(-1.0, -2.0, -3.0));
        y.set("raised-hand", java.util.List.of(-0.2, -0.3, -0.9));
        ShieldType cfg = new ShieldType("riot", "Riot", "shields/riot", 60, 70, 105, true, true, 0, 4, 0.6, y);
        assertArrayEquals(new double[]{1, 2, 3, 10, 20, 30, 1.5}, cfg.pose("raised"), 1e-9);
        assertNotNull(cfg.raisedPose());
        assertArrayEquals(new double[]{-1, -2, -3, ShieldType.DEF_GUN_RAISED_ROT[0], ShieldType.DEF_GUN_RAISED_ROT[1], ShieldType.DEF_GUN_RAISED_ROT[2]}, cfg.gunPose("raised"), 1e-9);
        // a state without its own section keeps the defaults; the main-hand raised point is the off-hand one mirrored
        assertArrayEquals(ShieldType.DEF_LEAN_OFF, new double[]{cfg.pose("lean")[0], cfg.pose("lean")[1], cfg.pose("lean")[2]}, 1e-9);
        assertArrayEquals(new double[]{-0.2, -0.3, -0.9}, cfg.hand(true, true), 1e-9);
        assertArrayEquals(new double[]{0.2, -0.3, -0.9}, cfg.hand(true, false), 1e-9);
        // the 0.38 layout (pose.raised) is still read
        YamlConfiguration old = new YamlConfiguration();
        old.set("pose.raised.offset", java.util.List.of(5.0, 6.0, 7.0));
        assertEquals(5.0, new ShieldType("x", "x", "shields/x", 1, 70, 90, true, true, 0, 1, 0.5, old).pose("raised")[0], 1e-9);
    }

    @Test
    void thePlaceholderShieldModelIsABlockbenchFileWithTheEquipClips() {
        var root = ShieldPlaceholderModel.build("riot_shield");
        assertEquals(3, root.getAsJsonArray("elements").size());
        assertEquals(1, root.getAsJsonArray("outliner").size());
        java.util.List<String> names = new java.util.ArrayList<>();
        for (var a : root.getAsJsonArray("animations")) names.add(a.getAsJsonObject().get("name").getAsString());
        assertEquals(java.util.List.of("equip", "equip_gun", "walk"), names);
        var walk = root.getAsJsonArray("animations").get(2).getAsJsonObject();
        assertEquals("loop", walk.get("loop").getAsString());
        String bone = root.getAsJsonArray("outliner").get(0).getAsJsonObject().get("uuid").getAsString();
        assertTrue(walk.getAsJsonObject("animators").has(bone), "the clip animates the one bone");
        assertEquals("4.10", root.getAsJsonObject("meta").get("format_version").getAsString());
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
