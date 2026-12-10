package fi.alavesa.firearms;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 0.40: the six slots, the per-weapon slot policy, the new locator names, the caliber and sound numbers of a loadout. */
class AttachmentSlotsTest {
    private static final WeaponBallisticsOriginSolver.Role BARREL = WeaponBallisticsOriginSolver.Role.MOUNT_BARREL, GRIP = WeaponBallisticsOriginSolver.Role.MOUNT_GRIP,
        SIGHT = WeaponBallisticsOriginSolver.Role.MOUNT_SIGHT, STOCK = WeaponBallisticsOriginSolver.Role.MOUNT_STOCK,
        SIDE = WeaponBallisticsOriginSolver.Role.MOUNT_SIDE, MAG = WeaponBallisticsOriginSolver.Role.MOUNT_MAGAZINE;

    private static YamlConfiguration yaml(String text) {
        YamlConfiguration y = new YamlConfiguration();
        try { y.loadFromString(text); } catch (Exception e) { throw new IllegalStateException(e); }
        return y;
    }

    @Test
    void newLocatorNamesAreMounts() {
        assertEquals(SIDE, BBModelLocatorAndVFXCompiler.roleOf("locator_side"));
        assertEquals(SIDE, BBModelLocatorAndVFXCompiler.roleOf("Rail_Side"));
        assertEquals(MAG, BBModelLocatorAndVFXCompiler.roleOf("locator_magazine"));
        assertEquals(MAG, BBModelLocatorAndVFXCompiler.roleOf("mag_mount"));
        assertEquals(WeaponBallisticsOriginSolver.Role.BARREL, BBModelLocatorAndVFXCompiler.roleOf("beam_origin"), "a flashlight's lens locator is its 'barrel'");
        assertEquals(WeaponBallisticsOriginSolver.Role.ATTACH, BBModelLocatorAndVFXCompiler.roleOf("locator_attach"));
        assertNull(BBModelLocatorAndVFXCompiler.roleOf("side"), "a plain bone named side is geometry");
        assertNull(BBModelLocatorAndVFXCompiler.roleOf("magazine"), "a plain bone named magazine is geometry");
    }

    @Test
    void slotNamesRoundTrip() {
        assertEquals("side", SIDE.slot());
        assertEquals("ammo_conversion", MAG.slot());
        assertEquals(SIDE, WeaponBallisticsOriginSolver.Role.mountOf("SIDE"));
        assertEquals(SIDE, WeaponBallisticsOriginSolver.Role.mountOf("laser"));
        assertEquals(MAG, WeaponBallisticsOriginSolver.Role.mountOf("AMMO_CONVERSION"));
        assertEquals(MAG, WeaponBallisticsOriginSolver.Role.mountOf("caliber"));
        // ordinals are stored in poses.bin: the new roles are appended
        assertTrue(SIDE.ordinal() > WeaponBallisticsOriginSolver.Role.ATTACH.ordinal());
        assertTrue(MAG.ordinal() > SIDE.ordinal());
        assertEquals(6, Registry.SLOT_ORDER.size());
    }

    @Test
    void withoutKeysFiveRailSlotsAreOnAndTheCaliberKitIsOff() {
        for (var r : List.of(BARREL, GRIP, SIGHT, STOCK, SIDE)) assertTrue(Registry.allowedBy(null, r), r.slot());
        assertFalse(Registry.allowedBy(null, MAG));
        assertFalse(Registry.allowedBy(yaml("name: x"), MAG));
    }

    @Test
    void aPistolWhitelistLocksGripAndStock() {
        ConfigurationSection pistol = yaml("allowed-slots: [BARREL, SIGHT, SIDE, AMMO_CONVERSION]");
        assertTrue(Registry.allowedBy(pistol, BARREL));
        assertTrue(Registry.allowedBy(pistol, SIGHT));
        assertTrue(Registry.allowedBy(pistol, SIDE));
        assertTrue(Registry.allowedBy(pistol, MAG));
        assertFalse(Registry.allowedBy(pistol, GRIP));
        assertFalse(Registry.allowedBy(pistol, STOCK));
    }

    @Test
    void theBlacklistWinsOverTheWhitelist() {
        ConfigurationSection c = yaml("allowed-slots: [BARREL, STOCK]\nblocked-slots: [stock]");
        assertTrue(Registry.allowedBy(c, BARREL));
        assertFalse(Registry.allowedBy(c, STOCK));
        assertFalse(Registry.allowedBy(c, SIGHT));
        assertFalse(Registry.allowedBy(yaml("blocked-slots: [grip]"), GRIP));
        assertTrue(Registry.allowedBy(yaml("blocked-slots: [grip]"), STOCK));
    }

    @Test
    void aCaliberKitReadsItsMagazinesAndCombinesItsNumbers() {
        YamlConfiguration y = yaml("k: { mag: 'mag_45acp, MAG_45EXT', damage: 0.4, velocity: -0.2, recoil: 0.35, fire-rate: -0.1, subsonic: true }\nsup: { volume: -0.5, flash: false, radius: 25 }");
        AttachmentType kit = new AttachmentType("k", "K", "m", MAG, Set.of("pistol"), null, null, y.getConfigurationSection("k"), false);
        AttachmentType sup = new AttachmentType("sup", "S", "m", BARREL, Set.of("*"), y.getConfigurationSection("sup"));
        assertTrue(kit.isCaliber());
        assertEquals(List.of("mag_45acp", "mag_45ext"), kit.caliberMags());
        AttachmentType.Loadout lo = AttachmentType.Loadout.of(List.of(kit));
        assertEquals(1.4, lo.damage(), 1e-9);
        assertEquals(0.8, lo.velocity(), 1e-9);
        assertEquals(1.35, lo.recoil(), 1e-9);
        assertEquals(0.9, lo.fireRate(), 1e-9);
        assertEquals(1.0, lo.volume(), 1e-9, "unsuppressed: the .45 is not quieter");
        AttachmentType.Loadout both = AttachmentType.Loadout.of(List.of(kit, sup));
        assertEquals(0.5 * 0.7, both.volume(), 1e-9, "subsonic through a suppressor is quieter again");
        assertEquals(25, both.radius(), 1e-9);
        assertFalse(both.flash());
        assertEquals(1, AttachmentType.Loadout.NONE.damage());
    }

    @Test
    void theQuietestRadiusWins() {
        YamlConfiguration y = yaml("a: { radius: 30 }\nb: { radius: 20 }\nc: { sound: 'firearms:atts.sup_fire' }");
        var a = new AttachmentType("a", "A", "m", BARREL, Set.of("*"), y.getConfigurationSection("a"));
        var b = new AttachmentType("b", "B", "m", SIDE, Set.of("*"), y.getConfigurationSection("b"));
        var c = new AttachmentType("c", "C", "m", GRIP, Set.of("*"), y.getConfigurationSection("c"));
        assertEquals(20, AttachmentType.Loadout.of(List.of(a, b)).radius(), 1e-9);
        assertEquals("firearms:atts.sup_fire", AttachmentType.Loadout.of(List.of(c)).sound());
    }

    @Test
    void aSideAttachmentWithALightSectionIsARailFlashlight() {
        YamlConfiguration y = yaml("l: { level: 15 }");
        var fl = new AttachmentType("fl", "F", "m", SIDE, Set.of("*"), null, y.getConfigurationSection("l"), null, false);
        var laser = new AttachmentType("lz", "L", "m", SIDE, Set.of("*"), null);
        assertTrue(fl.isLight());
        assertFalse(laser.isLight());
        assertFalse(fl.isCaliber());
    }
}
