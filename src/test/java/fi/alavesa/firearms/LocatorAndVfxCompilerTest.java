package fi.alavesa.firearms;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Locator parsing, role / casing naming and the casing model built out of a weapon .bbmodel (0.37). */
class LocatorAndVfxCompilerTest {

    @Test
    void rolesAndCasingNames() {
        var R = WeaponBallisticsOriginSolver.Role.BARREL; var E = WeaponBallisticsOriginSolver.Role.SHELL_EJECT;
        assertEquals(R, BBModelLocatorAndVFXCompiler.roleOf("barrel"));
        assertEquals(R, BBModelLocatorAndVFXCompiler.roleOf("Muzzle"));
        assertEquals(R, BBModelLocatorAndVFXCompiler.roleOf("muzzle_point"));
        assertEquals(E, BBModelLocatorAndVFXCompiler.roleOf("shell_eject"));
        assertEquals(E, BBModelLocatorAndVFXCompiler.roleOf("ejection_port"));
        assertEquals(E, BBModelLocatorAndVFXCompiler.roleOf("shell"));
        assertNull(BBModelLocatorAndVFXCompiler.roleOf("muzzle_default"), "a muzzle brake part is not the barrel point");
        assertNull(BBModelLocatorAndVFXCompiler.roleOf("muzzle_flash"), "the flash geometry is not a locator");
        assertNull(BBModelLocatorAndVFXCompiler.roleOf("receiver"));
        assertTrue(BBModelLocatorAndVFXCompiler.isCasingName("shell_casing"));
        assertTrue(BBModelLocatorAndVFXCompiler.isCasingName("bullet_casing_2"));
        assertTrue(BBModelLocatorAndVFXCompiler.isCasingName("casing"));
        assertTrue(BBModelLocatorAndVFXCompiler.isCasingName("brass"));
        assertTrue(BBModelLocatorAndVFXCompiler.isCasingName("shell"), "TaCZ's shell bone holds the brass when it has cubes");
        assertFalse(BBModelLocatorAndVFXCompiler.isCasingName("shell_deflector"));
        assertFalse(BBModelLocatorAndVFXCompiler.isCasingName("shell_eject"), "the port locator is not the brass");
        assertFalse(BBModelLocatorAndVFXCompiler.isCasingName("ejection_port"));
        assertFalse(BBModelLocatorAndVFXCompiler.isCasingName("bullet"), "a bullet alone (the round in the chamber) is not brass");
        assertFalse(BBModelLocatorAndVFXCompiler.isCasingName("magazine"));
    }

    @Test
    void locatorsAreReadWithTheirParentGroup() {
        JsonObject root = JsonParser.parseString("""
            {"elements":[
               {"type":"cube","uuid":"c1","name":"body","from":[7,7,0],"to":[9,9,16]},
               {"type":"locator","uuid":"l1","name":"barrel","position":[8,8,-2],"rotation":[0,0,0]},
               {"type":"locator","uuid":"l2","name":"shell_eject","position":[9.5,9,6],"rotation":[0,30,0]},
               {"type":"locator","uuid":"l3","name":"sight_cam","position":[8,10,4]}],
             "outliner":[{"uuid":"g_root","name":"gun","origin":[8,8,8],"children":["c1","l1",{"uuid":"g_bolt","name":"bolt","origin":[8,8,6],"children":["l2"]}]}, "l3"]}
            """).getAsJsonObject();
        List<BBModelLocatorAndVFXCompiler.Locator> ls = BBModelLocatorAndVFXCompiler.parseLocators(root);
        assertEquals(3, ls.size());
        assertEquals("barrel", ls.get(0).name); assertEquals("g_root", ls.get(0).parentUuid); assertEquals(WeaponBallisticsOriginSolver.Role.BARREL, ls.get(0).role);
        assertArrayEquals(new double[]{8, 8, -2}, ls.get(0).position, 1e-12);
        assertEquals("g_bolt", ls.get(1).parentUuid, "nested group"); assertEquals(WeaponBallisticsOriginSolver.Role.SHELL_EJECT, ls.get(1).role);
        assertArrayEquals(new double[]{0, 30, 0}, ls.get(1).rotation, 1e-12);
        assertNull(ls.get(2).parentUuid, "top-level locator"); assertNull(ls.get(2).role);
        Map<String, String> parents = BBModelLocatorAndVFXCompiler.parentMap(root.getAsJsonArray("outliner"));
        assertEquals("g_root", parents.get("g_bolt")); assertEquals("g_root", parents.get("c1"));
    }

    @Test
    void emptyBonesStandInForMissingLocators() {
        Map<String, String> names = Map.of("b1", "muzzle", "b2", "shell", "b3", "muzzle_flash", "b4", "barrel");
        Map<String, double[]> origins = Map.of("b1", new double[]{8, 9, -4}, "b2", new double[]{10, 9, 5}, "b3", new double[]{8, 9, -5}, "b4", new double[]{0, 0, 0});
        Map<String, Integer> cubes = Map.of("b3", 4, "b4", 2);   // the flash has cubes, and so does a "barrel" group (the barrel tube)
        var have = new java.util.HashSet<WeaponBallisticsOriginSolver.Role>();
        var ls = BBModelLocatorAndVFXCompiler.emptyBoneLocators(names, origins, cubes, have);
        assertEquals(2, ls.size(), "muzzle and shell: empty bones; the barrel tube and the flash geometry are not locators");
        assertTrue(ls.stream().allMatch(l -> l.fromBone));
        assertTrue(have.contains(WeaponBallisticsOriginSolver.Role.BARREL) && have.contains(WeaponBallisticsOriginSolver.Role.SHELL_EJECT));
        for (var l : ls) if (l.role == WeaponBallisticsOriginSolver.Role.BARREL) assertArrayEquals(new double[]{8, 9, -4}, l.position, 1e-12);
        // a role already covered by a real locator is not duplicated
        var have2 = new java.util.HashSet<>(List.of(WeaponBallisticsOriginSolver.Role.BARREL));
        assertEquals(1, BBModelLocatorAndVFXCompiler.emptyBoneLocators(names, origins, cubes, have2).size());
    }

    @Test
    void localForwardFollowsTheLocatorRotation() {
        double[] f = BBModelLocatorAndVFXCompiler.localForward(new double[]{0, 0, 0}, WeaponBallisticsOriginSolver.Role.BARREL, new double[]{1, 0.6, -0.2});
        assertArrayEquals(new double[]{0, 0, -1}, f, 1e-12, "a gun model points along -Z");
        double[] turned = BBModelLocatorAndVFXCompiler.localForward(new double[]{0, 90, 0}, WeaponBallisticsOriginSolver.Role.BARREL, new double[]{1, 0.6, -0.2});
        assertEquals(1, Math.abs(turned[0]), 1e-9, "90 degrees about Y turns -Z onto X"); assertEquals(0, turned[2], 1e-9);
        double[] e = BBModelLocatorAndVFXCompiler.localForward(new double[]{0, 0, 0}, WeaponBallisticsOriginSolver.Role.SHELL_EJECT, new double[]{1, 0.6, -0.2});
        assertArrayEquals(new double[]{1, 0.6, -0.2}, e, 1e-12, "the port throws right-up-back");
    }

    @Test
    void bareSlotNamesAreMountsOnlyOnRealLocators() {
        JsonObject root = JsonParser.parseString("""
            {"elements":[{"type":"locator","name":"grip","uuid":"a","position":[8,4,2]},{"type":"locator","name":"Sight","uuid":"b","position":[8,12,6]},{"type":"locator","name":"barrel","uuid":"c","position":[8,9,-6]}],
             "outliner":["a","b","c"]}
            """).getAsJsonObject();
        var l = BBModelLocatorAndVFXCompiler.parseLocators(root);
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_GRIP, l.get(0).role);
        assertEquals(WeaponBallisticsOriginSolver.Role.MOUNT_SIGHT, l.get(1).role);
        assertEquals(WeaponBallisticsOriginSolver.Role.BARREL, l.get(2).role, "a plain barrel is the muzzle, locator_barrel the mount");
        assertNull(BBModelLocatorAndVFXCompiler.roleOf("grip"), "a BONE named grip is a part of the gun");
    }
}
