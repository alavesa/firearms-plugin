package fi.alavesa.firearms;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 0.38: the dual-locator snap - T_att = T(mount) · T(snap)^-1 lays the attachment's snap frame onto the weapon's mount
 *  frame - and the locator names that make a mount. */
class AttachmentSnapTest {
    private static final WeaponBallisticsOriginSolver.Role BARREL = WeaponBallisticsOriginSolver.Role.BARREL;

    @Test
    void mountAndSnapNamesAreToldApartFromTheBarrelAndThePort() {
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_BARREL, BBModelLocatorAndVFXCompiler.roleOf("locator_barrel"));
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_BARREL, BBModelLocatorAndVFXCompiler.roleOf("mount_muzzle"));
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_GRIP, BBModelLocatorAndVFXCompiler.roleOf("locator_grip"));
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_SIGHT, BBModelLocatorAndVFXCompiler.roleOf("sight_mount"));
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_SIGHT, BBModelLocatorAndVFXCompiler.roleOf("rail_optic"));
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_STOCK, BBModelLocatorAndVFXCompiler.roleOf("Locator_Stock"));
        assertEquals(WeaponBallisticsOriginSolver.Role.ATTACH, BBModelLocatorAndVFXCompiler.roleOf("attach"));
        assertEquals(WeaponBallisticsOriginSolver.Role.ATTACH, BBModelLocatorAndVFXCompiler.roleOf("snap_point"));
        // the 0.37 names still mean what they did
        assertEquals(BARREL, BBModelLocatorAndVFXCompiler.roleOf("barrel"));
        assertEquals(BARREL, BBModelLocatorAndVFXCompiler.roleOf("muzzle_pos"));
        assertEquals(WeaponBallisticsOriginSolver.Role.SHELL_EJECT, BBModelLocatorAndVFXCompiler.roleOf("shell_eject"));
        assertNull(BBModelLocatorAndVFXCompiler.roleOf("stock"));   // a plain bone named stock is geometry, not a mount
        assertEquals("sight", WeaponBallisticsOriginSolver.Role.MOUNT_SIGHT.slot());
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_GRIP, WeaponBallisticsOriginSolver.Role.mountOf("grip"));
    }

    @Test
    void theSnapFrameLandsOnTheMountFrame() {
        // the weapon's mount: at (10, 12, -20) in part space, turned 30 degrees about Y
        double[][] Ry = DisplayRig.rotZYXdeg(0, 30, 0);
        double[][] mount = DisplayRig.mul(DisplayRig.translate(10, 12, -20), Ry);
        // the attachment's snap point: at (8, 6, 14) in its own model, no rotation; its barrel tip 10 px ahead (-Z) of that
        double[][] snap = DisplayRig.translate(8, 6, 14);
        double[][] T = DisplayRig.mul(mount, DisplayRig.invertAffine(snap));
        double[] onGun = apply(T, new double[]{8, 6, 14});
        assertArrayEquals(new double[]{10, 12, -20}, onGun, 1e-9, "the snap point sits exactly on the mount point");
        double[] tip = apply(T, new double[]{8, 6, 4});
        // 10 px along the mount's -Z, which the 30 degree yaw turns toward -X
        assertEquals(10 - 10 * Math.sin(Math.toRadians(30)), tip[0], 1e-9);
        assertEquals(12, tip[1], 1e-9);
        assertEquals(-20 - 10 * Math.cos(Math.toRadians(30)), tip[2], 1e-9);
        // a rotated snap frame is undone: snap turned 90 about Y means the attachment's own -Z must end up along the mount's -Z
        double[][] snapR = DisplayRig.mul(DisplayRig.translate(8, 6, 14), DisplayRig.rotZYXdeg(0, 90, 0));
        double[][] T2 = DisplayRig.mul(mount, DisplayRig.invertAffine(snapR));
        double[] a = apply(T2, new double[]{8, 6, 14}), b = apply(T2, new double[]{8 - 10, 6, 14});   // -X in the snap frame = the snap's own -Z after the 90 turn
        double[] d = {b[0] - a[0], b[1] - a[1], b[2] - a[2]};
        double[] mountFwd = {-Math.sin(Math.toRadians(30)) * 10, 0, -Math.cos(Math.toRadians(30)) * 10};
        assertArrayEquals(mountFwd, d, 1e-9);
    }

    @Test
    void affineInverseUndoesRotationScaleAndTranslation() {
        double[][] M = DisplayRig.mul(DisplayRig.mul(DisplayRig.translate(3, -2, 5), DisplayRig.rotZYXdeg(20, -40, 65)), DisplayRig.scale(0.5, 2, 1.5));
        double[][] I = DisplayRig.mul(M, DisplayRig.invertAffine(M));
        for (int r = 0; r < 4; r++) for (int c = 0; c < 4; c++) assertEquals(r == c ? 1 : 0, I[r][c], 1e-9);
    }

    @Test
    void loadoutsMultiplyAndFlagsWin() {
        org.bukkit.configuration.file.YamlConfiguration y = new org.bukkit.configuration.file.YamlConfiguration();
        y.set("a.recoil", -0.2); y.set("a.volume", -0.6); y.set("a.flash", false); y.set("a.sound-suffix", "_suppressed");
        y.set("b.recoil", -0.25); y.set("b.aim-ticks", 1); y.set("b.sway", -0.3);
        AttachmentType a = new AttachmentType("sup", "Sup", "attachments/sup", WeaponBallisticsOriginSolver.Role.MOUNT_BARREL, java.util.Set.of("*"), y.getConfigurationSection("a"));
        AttachmentType b = new AttachmentType("grip", "Grip", "attachments/grip", WeaponBallisticsOriginSolver.Role.MOUNT_GRIP, java.util.Set.of("rifle"), y.getConfigurationSection("b"));
        AttachmentType.Loadout lo = AttachmentType.Loadout.of(java.util.List.of(a, b));
        assertEquals(0.8 * 0.75, lo.recoil(), 1e-9);
        assertEquals(0.4, lo.volume(), 1e-9);
        assertEquals(0.7, lo.sway(), 1e-9);
        assertEquals(1, lo.aimTicks());
        assertFalse(lo.flash());
        assertEquals("_suppressed", lo.soundSuffix());
        assertTrue(AttachmentType.Loadout.NONE.flash());
        assertEquals(1.0, AttachmentType.Loadout.NONE.spread(), 1e-9);
    }

    private static double[] apply(double[][] m, double[] v) {
        return new double[]{ m[0][0]*v[0]+m[0][1]*v[1]+m[0][2]*v[2]+m[0][3], m[1][0]*v[0]+m[1][1]*v[1]+m[1][2]*v[2]+m[1][3], m[2][0]*v[0]+m[2][1]*v[1]+m[2][2]*v[2]+m[2][3] };
    }
}
