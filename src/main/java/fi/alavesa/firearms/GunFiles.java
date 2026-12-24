package fi.alavesa.firearms;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The gun definitions on disk (0.45): guns.yml as before, plus one file per gun in {@code plugins/Firearms/guns/<id>.yml}. A file there
 * holds the keys of ONE gun at its top level (exactly what stands under {@code guns: <id>:} in guns.yml), or a whole {@code guns:}
 * section copied over from guns.yml. A gun defined in both places is read from its own file.
 * <p>
 * Reading is strict: a file with a YAML mistake is reported with its line and left alone. ({@code YamlConfiguration.loadConfiguration}
 * answers such a file with an EMPTY configuration, and every command that then saved it wiped all guns in it.)
 */
final class GunFiles {
    private GunFiles() { }

    static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}");

    static File dir(File data) { return new File(data, "guns"); }

    /** Load a yml or say what is wrong with it. */
    static YamlConfiguration strict(File f) throws IOException {
        YamlConfiguration y = new YamlConfiguration();
        try { y.load(f); }
        catch (InvalidConfigurationException ex) {
            String m = String.valueOf(ex.getMessage()).replaceAll("\\s*\\R\\s*", " | ").trim();
            throw new IOException(f.getName() + " has a YAML mistake: " + (m.length() > 300 ? m.substring(0, 300) + "..." : m), ex);
        }
        return y;
    }

    /** Write a yml through a temporary file, so a crash or a full disk never leaves half a file. */
    static void save(YamlConfiguration y, File f) throws IOException { write(y.saveToString(), f); }
    static void write(String text, File f) throws IOException {
        File parent = f.getAbsoluteFile().getParentFile();
        Files.createDirectories(parent.toPath());
        File tmp = new File(parent, f.getName() + ".tmp");
        try {
            Files.writeString(tmp.toPath(), text);
            try { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException ex) { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp.toPath()); }
    }

    /** guns/*.yml in name order. */
    static List<File> files(File data) {
        File[] l = dir(data).listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".yml") && !n.startsWith("."));
        if (l == null) return List.of();
        Arrays.sort(l);
        return Arrays.asList(l);
    }
    static String idOf(File f) { return f.getName().substring(0, f.getName().length() - 4).toLowerCase(Locale.ROOT); }

    /** The guns in one guns/*.yml: gun id -> its section. */
    static Map<String, ConfigurationSection> sections(File f, YamlConfiguration y) {
        Map<String, ConfigurationSection> out = new LinkedHashMap<>();
        ConfigurationSection many = y.getConfigurationSection("guns");
        if (many == null) { if (!y.getKeys(false).isEmpty()) out.put(idOf(f), y); return out; }
        for (String id : many.getKeys(false)) if (many.isConfigurationSection(id)) out.put(id.toLowerCase(Locale.ROOT), many.getConfigurationSection(id));
        return out;
    }

    /** Where a gun is written: the file, its parsed content and the path of the gun in it ("" or "guns.<id>."). */
    record Place(File file, YamlConfiguration yaml, String base) {
        void set(String key, Object value) { yaml.set(base + key, value); }
        void save() throws IOException { GunFiles.save(yaml, file); }
        String label() { return file.getParentFile() != null && file.getParentFile().getName().equals("guns") ? "guns/" + file.getName() : file.getName(); }
    }

    /** The file a gun is defined in (its own first), or null when no file has it. */
    static Place place(File data, String id) throws IOException {
        List<File> order = new ArrayList<>();
        for (File f : files(data)) if (idOf(f).equals(id)) order.add(f);
        for (File f : files(data)) if (!idOf(f).equals(id)) order.add(f);
        for (File f : order) {
            YamlConfiguration y;
            try { y = strict(f); } catch (IOException ex) { if (idOf(f).equals(id)) throw ex; continue; }   // another gun's broken file is not this one's problem
            if (!y.isConfigurationSection("guns")) { if (idOf(f).equals(id) && !y.getKeys(false).isEmpty()) return new Place(f, y, ""); continue; }
            String key = keyOf(y.getConfigurationSection("guns"), id);
            if (key != null) return new Place(f, y, "guns." + key + ".");
        }
        File main = new File(data, "guns.yml");
        if (!main.isFile()) return null;
        YamlConfiguration y = strict(main);
        String key = keyOf(y.getConfigurationSection("guns"), id);
        return key == null ? null : new Place(main, y, "guns." + key + ".");
    }
    private static String keyOf(ConfigurationSection s, String id) {
        if (s != null) for (String k : s.getKeys(false)) if (k.equalsIgnoreCase(id)) return k;
        return null;
    }

    /** What a scaffolded gun shoots: taken from mags.yml, so the new gun can be loaded at once. */
    record Defaults(String mag, int capacity, String ammo) { }

    /**
     * The commented starter file for a new gun, filled in from what {@link GunModelInspector} found in its model.
     * @param model the model: value ("guns/m4a1")
     */
    static String scaffold(String id, String model, String fileName, GunModelInspector.Info in, Defaults d, java.util.function.Predicate<String> soundExists) {
        StringBuilder s = new StringBuilder();
        s.append("# ").append(id).append(" - written by /fa gun create from models/").append(model).append(".bbmodel\n")
         .append("# Every key of guns.yml works here (its header explains each one); this file wins over a gun of the same id there.\n")
         .append("# After an edit: /fa reload for numbers and sounds, /fa pack for model, display, anim-names and hide-groups.\n")
         .append("#\n# In the model: ").append(in.cubes).append(" cubes, ").append(in.bones).append(" groups, ").append(in.textures).append(" texture(s), Blockbench format ").append(in.format.trim()).append('\n');
        for (String line : in.tree.subList(0, Math.min(60, in.tree.size()))) s.append("#   ").append(oneLine(line)).append('\n');
        if (in.tree.size() > 60) s.append("#   ... and ").append(in.tree.size() - 60).append(" more groups\n");
        s.append("# Hand bones: ").append(in.handBones.isEmpty() ? "none (name a group left_hand / right_hand to show the player's own skin)" : oneLine(String.join(", ", in.handBones))).append('\n');
        for (String e : in.errors) s.append("# ERROR: ").append(oneLine(e)).append('\n');
        s.append('\n').append("name: ").append(quote("&f" + title(id))).append('\n').append("model: ").append(quote(model)).append("        # plugins/Firearms/models/").append(oneLine(fileName.isEmpty() ? model + ".bbmodel" : fileName)).append('\n');
        s.append("weight: 3.5                # kg: slows the holder down\n\n# --- shooting\nfire-mode: \"semi,auto\"     # semi | auto | \"semi,auto\" (switched with /fa mode)\nfire-rate: 9               # rounds per second\ndamage: 6.0                # half-hearts per hit\n");
        if (d.mag() != null) s.append("magazine: ").append(d.capacity()).append("\nmag: ").append(quote(d.mag())).append("        # a magazine of mags.yml\n");
        else s.append("magazine: 30\nmag: none                  # no magazine in mags.yml: loaded round by round\npump-action: true\nammo: ").append(quote(d.ammo() == null ? "" : d.ammo())).append("        # a round of mags.yml ammo:\n");
        GunModelInspector.Anim reload = in.clips.get("reload"), equip = in.clips.get("equip");
        s.append("reload-seconds: ").append(d.mag() == null ? "0.6" : reload != null && reload.seconds() > 0.2 ? num(reload.seconds()) + "        # the length of its animation '" + oneLine(reload.name()) + "'" : "2.2").append('\n');
        if (equip != null && equip.seconds() > 0.1) s.append("equip-seconds: ").append(num(equip.seconds())).append("         # the length of its animation '").append(oneLine(equip.name())).append("'\n");
        s.append("hitscan-range: 20          # blocks of instant, full-damage hit; past it a falling projectile\nrange: 120\nspeed: 5.0\naccuracy: 1.6              # hip spread, degrees\naim-accuracy: 0.3\nfalloff-min: 0.4\n\n# --- recoil (degrees per shot)\nrecoil: 1.8\nh-recoil: 0.7\nshake: 0.0\nknockback: 0.08\n\n");
        s.append("# --- sounds: a Minecraft id, or firearms:<path> for an .ogg under plugins/Firearms/models/sounds/\n");
        sound(s, "sound", id, "fire", "minecraft:block.anvil.land", soundExists);
        s.append("pitch: 1.6\n");
        sound(s, "reload-sound", id, "reload", "", soundExists);
        sound(s, "equip-sound", id, "equip", "", soundExists);
        sound(s, "empty-sound", id, "empty", "", soundExists);
        s.append("\n# --- points of the model\n");
        boolean barrel = in.has(WeaponBallisticsOriginSolver.Role.BARREL), eject = in.has(WeaponBallisticsOriginSolver.Role.SHELL_EJECT);
        for (var l : in.locators) s.append("# locator ").append(oneLine(l.name)).append(l.fromBone ? " (empty group)" : "").append(" -> ").append(what(l.role)).append('\n');
        s.append(barrel ? "# shots leave from the model's barrel locator; muzzle: is only used while no gun is drawn on the holder's screen\n" : "# no barrel locator in the model: shots leave from here\n").append("muzzle: \"0.35,-0.22,0.7\"   # right, up, forward (blocks) from the eye\n");
        s.append(eject ? "# casings leave from the model's shell_eject locator; eject: is only used while no gun is drawn on the holder's screen\n" : "# no shell_eject locator in the model: casings leave from here\n").append("eject: \"0.25,-0.15,0.4\"\n");
        s.append("# attachment slots: only the mounts this model has a locator for (locator_barrel, locator_grip, locator_sight, locator_stock,\n# locator_side, locator_magazine). Add the locator in Blockbench, then the slot here.\n");
        List<String> slots = in.slots();
        if (slots.isEmpty()) s.append("blocked-slots: [BARREL, GRIP, SIGHT, STOCK, SIDE, AMMO_CONVERSION]\n"); else s.append("allowed-slots: [").append(String.join(", ", slots)).append("]\n");
        s.append("\n# --- animations: clip <- the animation of the .bbmodel that plays it. Change a name here to use another one.\nanim-names:\n");
        boolean any = false;
        for (var c : in.clips.entrySet()) {
            any = true;
            s.append("  ").append(c.getKey()).append(": [").append(quote(c.getValue().name())).append("]        # ").append(c.getValue().bones()).append(" bones, ").append(num(c.getValue().seconds())).append(" s\n");
        }
        for (String want : List.of(BBModelAnimations.STATIC, "fire", "reload", "inspect", "equip")) if (!in.clips.containsKey(want)) s.append("  # ").append(want).append(": [\"").append(want).append("\"]        # NOT in the model\n");
        if (!any) { int at = s.lastIndexOf("anim-names:\n"); s.replace(at, at + 12, "anim-names: {}\n"); }
        for (GunModelInspector.Anim a : in.anims) if (a.clip() == null || in.clips.get(a.clip()) != a) s.append("  # unused: ").append(oneLine(a.name())).append(a.clip() == null ? " (its name means no clip)" : " (another animation matches " + a.clip() + " better)").append('\n');
        s.append("\n# --- posture offsets on top of the model's own pose, edited live with /fa anim offset|rotate ").append(id).append(" <state> x y z\n")
         .append("# offset = right, up, back in blocks; rotation = pitch, yaw, roll in degrees. A state left out uses config.yml sway:\nsway:\n");
        for (String k : new String[]{"idle", "cant", "sprint", "ads", "inspect"}) s.append("  # ").append(k).append(": { offset: [0.0, 0.0, 0.0], rotation: [0.0, 0.0, 0.0] }").append(k.equals("cant") ? "    # crouching" : k.equals("sprint") ? "    # running" : "").append('\n');
        int sw = s.lastIndexOf("sway:\n"); s.replace(sw, sw + 6, "sway: {}\n");
        return s.toString();
    }
    private static void sound(StringBuilder s, String key, String id, String kind, String def, java.util.function.Predicate<String> exists) {
        String found = null;
        for (String c : new String[]{id + "." + kind, id + "_" + kind, "guns." + id + "." + kind, "guns." + id + "_" + kind}) if (exists.test("firearms:" + c)) { found = "firearms:" + c; break; }
        s.append(key).append(": ").append(quote(found == null ? def : found)).append('\n');
    }
    private static String what(WeaponBallisticsOriginSolver.Role r) {
        return switch (r) { case BARREL -> "where shots leave"; case SHELL_EJECT -> "where casings leave"; case ATTACH -> "snap point (only used on attachment models)"; default -> "mount for " + r.slot().toUpperCase(Locale.ROOT); };
    }
    private static String title(String id) { return id.replace('_', ' ').replace('-', ' ').toUpperCase(Locale.ROOT); }
    private static String num(double d) { return String.format(Locale.ROOT, "%.2f", d); }
    private static String oneLine(String s) { return s.replaceAll("[\\r\\n]+", " "); }
    /** A YAML double-quoted scalar. */
    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) switch (c) { case '"' -> b.append("\\\""); case '\\' -> b.append("\\\\"); case '\n' -> b.append("\\n"); case '\r' -> b.append("\\r"); case '\t' -> b.append("\\t"); default -> b.append(c); }
        return b.append('"').toString();
    }
}
