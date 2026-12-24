package fi.alavesa.firearms;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** The 0.45 way of adding a gun: read a model, write its yml, keep one broken file from hurting the others. */
class GunWorkflowTest {
    static final String RIFLE = """
        {"meta":{"format_version":"4.10","model_format":"free"},"textures":[{"name":"skin.png","uuid":"t","source":"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="}],
         "elements":[
          {"name":"body","type":"cube","uuid":"c1","from":[0,0,0],"to":[4,4,4],"faces":{"north":{"uv":[0,0,1,1],"texture":0}}},
          {"name":"palm","type":"cube","uuid":"c2","from":[0,0,0],"to":[2,2,2],"faces":{}},
          {"name":"spare","type":"cube","uuid":"c3","visibility":false,"from":[0,0,0],"to":[2,2,2],"faces":{}},
          {"name":"scope_glass","type":"mesh","uuid":"m1","vertices":{}},
          {"name":"barrel","type":"locator","uuid":"l1","position":[2,2,-9]},
          {"name":"locator_sight","type":"locator","uuid":"l2","position":[2,5,0]}],
         "outliner":[{"name":"gun","uuid":"g1","origin":[0,0,0],"children":["c1","c3","m1","l1","l2",{"name":"right_hand","uuid":"g2","origin":[0,0,0],"children":["c2"]}]}],
         "animations":[
          {"name":"Static","length":0,"animators":{"g1":{"name":"gun","keyframes":[{"channel":"position","time":0,"data_points":[{"x":0,"y":1,"z":0}]}]}}},
          {"name":"M4 Tactical Reload","length":2.5,"animators":{"g2":{"name":"right_hand","keyframes":[{"channel":"rotation","time":0,"data_points":[{"x":0,"y":0,"z":0}]}]}}},
          {"name":"dance","length":1,"animators":{}}]}
        """;

    private static GunModelInspector.Info rifle() {
        return GunModelInspector.inspect(JsonParser.parseString(RIFLE).getAsJsonObject(), null, "guns/m4", Map.of(), PackGenerator.DEFAULT_NAMES, List.of("hand"));
    }

    @Test
    void inspectorFindsWhatIsInTheModel() {
        var in = rifle();
        assertEquals(List.of(), in.errors);
        assertEquals(2, in.bones);
        assertEquals(1, in.hiddenCubes);
        assertEquals(List.of("scope_glass"), in.meshes);
        assertTrue(in.warnings.stream().anyMatch(w -> w.contains("'scope_glass'")), "a mesh is named: " + in.warnings);
        assertEquals("Static", in.clips.get("static").name());
        assertEquals("M4 Tactical Reload", in.clips.get("reload").name());
        assertNull(in.clips.get("inspect"));
        assertTrue(in.warnings.stream().anyMatch(w -> w.contains("'inspect'")));
        assertEquals(List.of("SIGHT"), in.slots());
        assertTrue(in.has(WeaponBallisticsOriginSolver.Role.BARREL));
        assertFalse(in.has(WeaponBallisticsOriginSolver.Role.SHELL_EJECT));
        assertEquals(List.of("right_hand"), in.handBones);
    }

    @Test
    void scaffoldIsValidYamlWithExactlyTheModelsSlots(@TempDir Path dir) throws IOException {
        File f = new File(GunFiles.dir(dir.toFile()), "m4.yml");
        GunFiles.write(GunFiles.scaffold("m4", "guns/m4", "m4.bbmodel", rifle(), new GunFiles.Defaults("mag_556", 30, "round_556"), s -> s.equals("firearms:m4.fire")), f);
        YamlConfiguration y = GunFiles.strict(f);
        assertEquals("guns/m4", y.getString("model"));
        assertEquals(List.of("SIGHT"), y.getStringList("allowed-slots"));
        assertEquals("mag_556", y.getString("mag"));
        assertEquals(2.5, y.getDouble("reload-seconds"), 1e-9);
        assertEquals("firearms:m4.fire", y.getString("sound"));
        assertEquals(List.of("M4 Tactical Reload"), y.getStringList("anim-names.reload"));
        assertTrue(y.isConfigurationSection("sway"));
        assertEquals(1, GunFiles.sections(f, y).size());
        assertTrue(GunFiles.sections(f, y).containsKey("m4"));
        // an edit goes to the gun's own file, and is read back
        GunFiles.Place at = GunFiles.place(dir.toFile(), "m4");
        assertNotNull(at);
        at.set("sway.ads.offset", List.of(0.1, 0.0, 0.0));
        at.save();
        assertEquals(List.of(0.1, 0.0, 0.0), GunFiles.strict(f).getDoubleList("sway.ads.offset"));
    }

    @Test
    void aBrokenFileIsReportedAndNeverEmptied(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("guns.yml"), "guns:\n  pistol:\n    model: pistol\n");
        Files.createDirectories(dir.resolve("guns"));
        Files.writeString(dir.resolve("guns/bad.yml"), "model: \"guns/bad\n  damage: [1\n");
        IOException ex = assertThrows(IOException.class, () -> GunFiles.place(dir.toFile(), "bad"));
        assertTrue(ex.getMessage().contains("bad.yml"), ex.getMessage());
        GunFiles.Place p = GunFiles.place(dir.toFile(), "pistol");   // the other gun is still found
        assertNotNull(p);
        assertEquals("guns.pistol.", p.base());
        assertNull(GunFiles.place(dir.toFile(), "nothing"));
    }

    @Test
    void brokenModelsAreExplained(@TempDir Path dir) throws IOException {
        Path bb = dir.resolve("x.bbmodel");
        Files.writeString(bb, "{ not json");
        assertTrue(assertThrows(IOException.class, () -> GunModelInspector.inspect(bb.toFile(), "guns/x", Map.of(), Map.of(), List.of())).getMessage().contains("x.bbmodel"));
        JsonObject empty = new JsonObject();
        assertFalse(GunModelInspector.inspect(empty, null, "x", Map.of(), PackGenerator.DEFAULT_NAMES, List.of()).errors.isEmpty());
    }

    @Test
    void animationNamesAreRecognised() {
        String[][] want = {{"static", "static"}, {"STATIC", "static"}, {"static_idle", "static"}, {"animation.m4.reload", "reload"}, {"reload_empty", "reload"}, {"Reload 2", "reload"}, {"inspect", "inspect"}, {"fire", "fire"}, {"shoot", "fire"}};
        for (String[] w : want) assertEquals(w[1], BBModelAnimations.match(w[0], "guns/m4", Map.of(), PackGenerator.DEFAULT_NAMES).clip(), w[0]);
        assertEquals("reload", BBModelAnimations.match("dance", "m4", Map.of("reload", List.of("dance")), PackGenerator.DEFAULT_NAMES).clip(), "the gun's own anim-names win");
    }

    @Test
    void placeholderIsACompleteGun() {
        var in = GunModelInspector.inspect(PlaceholderModels.gun(), null, "x", Map.of(), PackGenerator.DEFAULT_NAMES, List.of());
        assertEquals(List.of(), in.errors);
        assertTrue(in.has(WeaponBallisticsOriginSolver.Role.BARREL) && in.has(WeaponBallisticsOriginSolver.Role.SHELL_EJECT));
        assertTrue(in.clips.containsKey("static"));
    }

    @Test
    void packCheckFindsDamage(@TempDir Path dir) throws IOException {
        File zip = dir.resolve("p.zip").toFile();
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip.toPath()))) {
            for (String[] e : new String[][]{{"pack.mcmeta", "{}"}, {"assets/firearms/models/item/a.json", "{\"parent\":\"firearms:item/gone\"}"}, {"assets/firearms/models/item/b.json", "{\"x\":"}, {"assets/minecraft/shaders/core/item.vsh", "#version 150\n"}}) {
                z.putNextEntry(new ZipEntry(e[0])); z.write(e[1].getBytes()); z.closeEntry();
            }
        }
        List<String> bad = PackValidator.check(zip, 5, List.of("pack.mcmeta", "assets/minecraft/items/crossbow.json"));
        assertTrue(bad.stream().anyMatch(s -> s.contains("b.json")), bad.toString());
        assertTrue(bad.stream().anyMatch(s -> s.contains("#version 330")));
        assertTrue(bad.stream().anyMatch(s -> s.contains("crossbow.json is missing")));
        assertTrue(bad.stream().anyMatch(s -> s.contains("instead of 5")));
        assertEquals(1, PackValidator.dangling(zip).size());
        assertFalse(PackValidator.check(dir.resolve("none.zip").toFile(), -1, List.of()).isEmpty());
    }

    @Test
    void vehicleTagsAreWholeWords() {
        for (String t : new String[]{"sbv_hull", "car", "car_seat_2", "my-vehicle", "wheel_part", "aimlock"}) assertTrue(Ballistics.vehicleTag(t), t);
        for (String t : new String[]{"scarecrow", "carried", "oscar", "party"}) assertFalse(Ballistics.vehicleTag(t), t);
    }

    @Test
    void idsComeOutOfFileNames() {
        assertEquals("m4a1_sopmod", GunAdmin.idFor("rifles/M4A1 Sopmod.bbmodel"));
        assertTrue(GunFiles.ID.matcher(GunAdmin.idFor("Käsi-ase.bbmodel")).matches());
    }
}
