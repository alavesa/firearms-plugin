package fi.alavesa.firearms;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipFile;

/**
 * Adding a gun without guesswork, and finding out what is wrong (0.45): {@code /fa gun create|scan|validate} and {@code /fa doctor}.
 * Models and the pack are read off the main thread; everything that asks the server runs on it.
 */
final class GunAdmin {
    enum Level { PASS, WARN, FAIL }
    record Line(Level level, String text) { }

    private final FirearmsPlugin plugin;
    private final java.util.function.Consumer<CommandSender> rebuildPack;   // /firearms pack for this sender (the changes that are baked into the pack)
    GunAdmin(FirearmsPlugin plugin, java.util.function.Consumer<CommandSender> rebuildPack) { this.plugin = plugin; this.rebuildPack = rebuildPack; }

    // ------------------------------------------------------------------ what the pack generator will match with

    private record Words(Map<String, List<String>> clips, List<String> hands) { }
    private Words words() {
        Map<String, List<String>> w = new LinkedHashMap<>(PackGenerator.DEFAULT_NAMES);
        ConfigurationSection cfg = plugin.getConfig().getConfigurationSection("anim.names");
        if (cfg != null) for (String clip : cfg.getKeys(false)) w.put(clip, lower(cfg.getStringList(clip)));
        return new Words(w, lower(plugin.getConfig().getStringList("hands.group-keywords")));
    }
    private static Map<String, List<String>> own(GunType g) {
        Map<String, List<String>> own = new LinkedHashMap<>();
        if (g.animNames() != null) for (String clip : g.animNames().getKeys(false)) own.put(clip, lower(g.animNames().getStringList(clip)));
        return own;
    }
    private static List<String> lower(List<String> in) { return in.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList(); }

    private File models() { return new File(plugin.getDataFolder(), "models"); }
    private File modelOf(GunType g) { return new File(models(), g.model() + ".bbmodel"); }

    /** models/guns/**.bbmodel: "m4a1.bbmodel" -> file. */
    private Map<String, File> gunModels() {
        Map<String, File> out = new TreeMap<>();
        Path root = new File(models(), "guns").toPath();
        if (Files.isDirectory(root)) try (var walk = Files.walk(root)) {
            walk.filter(p -> Files.isRegularFile(p) && p.toString().toLowerCase(Locale.ROOT).endsWith(".bbmodel")).forEach(p -> out.put(root.relativize(p).toString().replace(File.separatorChar, '/'), p.toFile()));
        } catch (IOException ex) { plugin.getLogger().warning("models/guns could not be listed: " + ex); }
        return out;
    }
    /** The models in models/guns no gun uses. */
    private Map<String, File> unused() {
        Set<String> used = new LinkedHashSet<>();
        for (GunType g : plugin.registry.guns()) { used.add(g.model()); String c = plugin.registry.casingModel(g); if (c != null) used.add(c); }
        for (MagType m : plugin.registry.mags()) used.add(m.model());
        for (AmmoType a : plugin.registry.ammos()) used.add(a.model());
        for (AttachmentType a : plugin.registry.attachments()) used.add(a.model());
        Map<String, File> out = new TreeMap<>();
        for (var e : gunModels().entrySet()) if (!used.contains("guns/" + strip(e.getKey()))) out.put(e.getKey(), e.getValue());
        return out;
    }
    private static String strip(String file) { return file.substring(0, file.length() - ".bbmodel".length()); }
    /** A gun id made of a file name. */
    static String idFor(String file) {
        String n = file.substring(file.lastIndexOf('/') + 1);
        if (n.toLowerCase(Locale.ROOT).endsWith(".bbmodel")) n = strip(n);
        n = n.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "_").replaceAll("^[_-]+|[_-]+$", "");
        return n.length() > 48 ? n.substring(0, 48) : n;
    }

    private void say(CommandSender to, String text, NamedTextColor c) { to.sendMessage(Component.text(text, c)); }
    private void show(CommandSender to, List<Line> lines) {
        for (Line l : lines) {
            say(to, "  " + switch (l.level()) { case PASS -> "[PASS] "; case WARN -> "[WARN] "; case FAIL -> "[FAIL] "; } + l.text(), switch (l.level()) { case PASS -> NamedTextColor.GREEN; case WARN -> NamedTextColor.YELLOW; case FAIL -> NamedTextColor.RED; });
        }
    }
    private void async(CommandSender to, String what, java.util.concurrent.Callable<Runnable> work) {
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Runnable then;
            try { then = work.call(); }
            catch (Throwable t) {
                String msg = t instanceof IOException ? t.getMessage() : t.toString();
                if (!(t instanceof IOException)) plugin.getLogger().log(java.util.logging.Level.WARNING, what + " failed", t);
                then = () -> say(to, what + " failed: " + msg, NamedTextColor.RED);
            }
            if (!plugin.isEnabled()) return;
            plugin.getServer().getScheduler().runTask(plugin, then);
        });
    }

    // ------------------------------------------------------------------ /fa gun

    boolean run(CommandSender s, String[] a) {
        String sub = a.length < 2 ? "" : a[1].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "create" -> {
                if (a.length < 4) { say(s, "/firearms gun create <id> <file.bbmodel>   - the file lies in plugins/Firearms/models/guns/", NamedTextColor.YELLOW); hint(s); return true; }
                create(s, a[2], String.join(" ", java.util.Arrays.copyOfRange(a, 3, a.length)));
            }
            case "scan" -> scan(s);
            case "validate", "check" -> validate(s, a.length < 3 ? "all" : a[2]);
            case "handflip" -> handFlip(s, a);
            case "handignore" -> handIgnore(s, a);
            default -> say(s, "/firearms gun create <id> <file.bbmodel> | scan | validate [id|all] | handflip <gun> <left|right|both> <horizontal|vertical> <true|false> | handignore <gun> <add|remove|list> [animation] [left|right|both]", NamedTextColor.YELLOW);
        }
        return true;
    }

    // ------------------------------------------------------------------ 0.47: hand skin flip + ignored hand animations

    private static final java.util.regex.Pattern ANIM_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9_*.\\- ]{1,64}");

    /** /fa gun handflip <gun> <left|right|both> <horizontal|vertical> <true|false>: writes anim.hands.<side>.flip-* into the gun's file; applied to every holder at once (no pack rebuild: the skin colours are read at runtime). */
    private void handFlip(CommandSender s, String[] a) {
        String usage = "/firearms gun handflip <gun> <left|right|both> <horizontal|vertical> <true|false>";
        if (a.length < 6) { say(s, usage, NamedTextColor.YELLOW); return; }
        GunType g = plugin.registry.gun(a[2]);
        if (g == null) { say(s, "Unknown gun: " + a[2], NamedTextColor.RED); return; }
        String side = a[3].toLowerCase(Locale.ROOT), axis = a[4].toLowerCase(Locale.ROOT), val = a[5].toLowerCase(Locale.ROOT);
        if (!List.of("left", "right", "both").contains(side) || !List.of("horizontal", "vertical").contains(axis) || !List.of("true", "false", "on", "off").contains(val)) { say(s, usage, NamedTextColor.YELLOW); return; }
        boolean on = val.equals("true") || val.equals("on");
        try {
            GunFiles.Place at = GunFiles.place(plugin.getDataFolder(), g.id());
            if (at == null) { say(s, "No file defines gun " + g.id() + ".", NamedTextColor.RED); return; }
            for (String sd : side.equals("both") ? new String[]{"left", "right"} : new String[]{side}) at.set("anim.hands." + sd + ".flip-" + axis, on);
            at.save();
            plugin.registry.load();
            for (org.bukkit.entity.Player p : plugin.getServer().getOnlinePlayers()) plugin.refreshHandSkins(p);
            say(s, g.id() + ": " + side + " hand flip-" + axis + " = " + on + "  -> saved to " + at.label() + " and applied to every holder now (skin colours are read at runtime, no pack rebuild needed)", NamedTextColor.GREEN);
        } catch (IOException ex) { say(s, "Could not write the gun file: " + ex.getMessage(), NamedTextColor.RED); }
    }

    /** /fa gun handignore <gun> <add|remove|list> [animation] [left|right|both]: edits the gun's hand-ignore lists, then rebuilds the pack (the hand poses are baked into it). */
    private void handIgnore(CommandSender s, String[] a) {
        String usage = "/firearms gun handignore <gun> <add|remove|list> [animation] [left|right|both]";
        if (a.length < 4) { say(s, usage, NamedTextColor.YELLOW); return; }
        GunType g = plugin.registry.gun(a[2]);
        if (g == null) { say(s, "Unknown gun: " + a[2], NamedTextColor.RED); return; }
        String op = a[3].toLowerCase(Locale.ROOT);
        try {
            GunFiles.Place at = GunFiles.place(plugin.getDataFolder(), g.id());
            if (at == null) { say(s, "No file defines gun " + g.id() + ".", NamedTextColor.RED); return; }
            if (op.equals("list")) {
                say(s, g.id() + " hand-ignore: both " + at.yaml().getStringList(at.base() + "anim.hands-ignore") + ", left " + at.yaml().getStringList(at.base() + "anim.hands-left-ignore") + ", right " + at.yaml().getStringList(at.base() + "anim.hands-right-ignore")
                    + "; mode " + at.yaml().getString(at.base() + "anim.hands-ignore-mode", "(config.yml hands.ignore-mode: " + plugin.getConfig().getString("hands.ignore-mode", "STATIC_ATTACHED") + ")"), NamedTextColor.GOLD);
                say(s, "Server-wide (config.yml hands.ignore-animations): " + plugin.getConfig().getStringList("hands.ignore-animations") + " left " + plugin.getConfig().getStringList("hands.left-ignore-animations") + " right " + plugin.getConfig().getStringList("hands.right-ignore-animations"), NamedTextColor.GRAY);
                return;
            }
            if ((!op.equals("add") && !op.equals("remove")) || a.length < 5) { say(s, usage, NamedTextColor.YELLOW); return; }
            String anim = a[4];
            String side = a.length > 5 ? a[5].toLowerCase(Locale.ROOT) : "both";
            if (!ANIM_NAME.matcher(anim).matches() || !List.of("left", "right", "both").contains(side)) { say(s, usage, NamedTextColor.YELLOW); return; }
            String key = at.base() + "anim." + (side.equals("both") ? "hands-ignore" : "hands-" + side + "-ignore");
            List<String> list = new ArrayList<>(at.yaml().getStringList(key));
            if (op.equals("add")) { if (list.stream().noneMatch(x -> x.equalsIgnoreCase(anim))) list.add(anim); }
            else if (!list.removeIf(x -> x.equalsIgnoreCase(anim))) { say(s, anim + " is not in " + g.id() + "'s " + side + " list.", NamedTextColor.YELLOW); return; }
            at.yaml().set(key, list.isEmpty() ? null : list);
            at.save();
            plugin.registry.load();
            say(s, g.id() + ": hands (" + side + ") " + (op.equals("add") ? "now ignore " : "no longer ignore ") + anim + "  -> saved to " + at.label() + ". The hand poses are baked into the pack: rebuilding it now...", NamedTextColor.GREEN);
            rebuildPack.accept(s);
        } catch (IOException ex) { say(s, "Could not write the gun file: " + ex.getMessage(), NamedTextColor.RED); }
    }

    private void hint(CommandSender s) {
        var free = unused();
        if (!free.isEmpty()) say(s, "Models without a gun: " + String.join(", ", free.keySet()), NamedTextColor.GRAY);
    }

    private void scan(CommandSender s) {
        var free = unused();
        say(s, "models/guns: " + gunModels().size() + " model(s), " + free.size() + " without a gun", NamedTextColor.GOLD);
        for (String f : free.keySet()) {
            String id = idFor(f);
            if (plugin.registry.gun(id) != null || taken(id)) id = id + "_2";
            Component line = Component.text("  " + f + "  ->  ", NamedTextColor.GRAY);
            String cmd = "/firearms gun create " + id + " " + f;
            s.sendMessage(line.append(Component.text(cmd, NamedTextColor.GREEN).clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand(cmd))));
        }
        for (GunType g : plugin.registry.guns()) if (!modelOf(g).isFile()) say(s, "  gun " + g.id() + " has no model: put " + g.model() + ".bbmodel into plugins/Firearms/models/ (a placeholder is used)", NamedTextColor.YELLOW);
        if (free.isEmpty() && gunModels().isEmpty()) say(s, "  Drop .bbmodel files into plugins/Firearms/models/guns/ and run this again.", NamedTextColor.GRAY);
    }

    private boolean taken(String id) { return plugin.registry.mag(id) != null || plugin.registry.ammo(id) != null || plugin.registry.vest(id) != null || plugin.registry.grenade(id) != null || plugin.registry.shield(id) != null || plugin.registry.helmet(id) != null || plugin.registry.attachment(id) != null; }

    private void create(CommandSender s, String idRaw, String fileName) {
        String id = idRaw.toLowerCase(Locale.ROOT);
        if (!GunFiles.ID.matcher(id).matches()) { say(s, "'" + idRaw + "' cannot be a gun id: use a-z, 0-9, _ and - (e.g. " + (idFor(idRaw).isEmpty() ? "my_rifle" : idFor(idRaw)) + ").", NamedTextColor.RED); return; }
        if (plugin.registry.gun(id) != null) { say(s, "Gun '" + id + "' already exists (" + plugin.registry.sourceOf(id) + "). Pick another id, or edit that file.", NamedTextColor.RED); return; }
        if (taken(id)) { say(s, "'" + id + "' is already the id of a magazine, round, grenade or other item: /firearms give would not know which one you mean. Pick another id.", NamedTextColor.RED); return; }
        File yml = new File(GunFiles.dir(plugin.getDataFolder()), id + ".yml");
        if (yml.exists()) { say(s, "guns/" + yml.getName() + " exists already but could not be loaded - see /firearms gun validate; fix or delete it first.", NamedTextColor.RED); return; }
        Map<String, File> all = gunModels();
        String want = fileName.toLowerCase(Locale.ROOT).endsWith(".bbmodel") ? fileName : fileName + ".bbmodel";
        // only names out of the folder's own listing: a path like ../../x never leaves models/guns
        String rel = all.containsKey(want) ? want : all.keySet().stream().filter(k -> k.equalsIgnoreCase(want) || k.substring(k.lastIndexOf('/') + 1).equalsIgnoreCase(want)).findFirst().orElse(null);
        if (rel == null) { say(s, "There is no " + want + " in plugins/Firearms/models/guns/.", NamedTextColor.RED); hint(s); return; }
        if (strip(rel).indexOf('.') >= 0) { say(s, "Rename " + rel + ": a model name must not have a dot in it (besides .bbmodel).", NamedTextColor.RED); return; }
        File bb = all.get(rel);
        String model = "guns/" + strip(rel);
        Words w = words();
        GunFiles.Defaults d = defaults();
        say(s, "Reading " + rel + " ...", NamedTextColor.GRAY);
        async(s, "/firearms gun create", () -> {
            GunModelInspector.Info in = GunModelInspector.inspect(bb, model, Map.of(), w.clips(), w.hands());
            return () -> {
                if (yml.exists() || plugin.registry.gun(id) != null) { say(s, "Gun '" + id + "' was created meanwhile.", NamedTextColor.RED); return; }
                try { GunFiles.write(GunFiles.scaffold(id, model, rel, in, d, plugin.registry::hasSound), yml); GunFiles.strict(yml); }
                catch (IOException ex) { say(s, "guns/" + yml.getName() + " could not be written: " + ex.getMessage(), NamedTextColor.RED); return; }
                plugin.registry.load();
                GunType g = plugin.registry.gun(id);
                if (g == null) { say(s, "guns/" + yml.getName() + " was written but not loaded: " + plugin.registry.problems(), NamedTextColor.RED); return; }
                say(s, "Wrote plugins/Firearms/guns/" + yml.getName() + ":  " + in.bones + " groups, animations " + in.clips.keySet() + ", slots " + in.slots() + ", hands " + (in.handBones.isEmpty() ? "none" : in.handBones), NamedTextColor.GREEN);
                if (g.usesMag()) say(s, "It takes the magazine '" + g.magId() + "' (change mag: in the file for another one).", NamedTextColor.GRAY);
                show(s, checkGun(g, in, null).stream().filter(l -> l.level() != Level.PASS).toList());
                plugin.command.buildPack(s, false, () -> say(s, "Ready:  /firearms give " + id + (g.usesMag() ? "   and   /firearms give " + g.magId().split(",")[0].trim() : "") + "   -   then tune it with /firearms anim offset " + id + " idle 0 0 0", NamedTextColor.GREEN));
            };
        });
    }

    /** What a new gun takes: the magazine closest to a rifle's 30 rounds whose round exists; with no magazine, the first round. */
    private GunFiles.Defaults defaults() {
        MagType best = null;
        for (MagType m : plugin.registry.mags()) if (plugin.registry.ammo(m.ammoId()) != null && (best == null || Math.abs(m.capacity() - 30) < Math.abs(best.capacity() - 30))) best = m;
        if (best != null) return new GunFiles.Defaults(best.id(), best.capacity(), best.ammoId());
        return new GunFiles.Defaults(null, 30, plugin.registry.ammos().stream().map(AmmoType::id).findFirst().orElse(null));
    }

    // ------------------------------------------------------------------ validate

    private void validate(CommandSender s, String which) {
        List<GunType> todo = new ArrayList<>();
        if (which.equalsIgnoreCase("all")) todo.addAll(plugin.registry.guns());
        else {
            GunType g = plugin.registry.gun(which.toLowerCase(Locale.ROOT));
            if (g == null) {
                List<String> why = plugin.registry.problems().stream().filter(p -> p.toLowerCase(Locale.ROOT).contains(which.toLowerCase(Locale.ROOT))).toList();
                say(s, "There is no loaded gun '" + which + "'." + (why.isEmpty() ? " Known: " + String.join(", ", plugin.registry.gunIds()) : ""), NamedTextColor.RED);
                show(s, why.stream().map(p -> new Line(Level.FAIL, p)).toList());
                return;
            }
            todo.add(g);
        }
        Words w = words();
        async(s, "/firearms gun validate", () -> {
            Map<GunType, Object> read = new LinkedHashMap<>();
            for (GunType g : todo) read.put(g, inspect(g, w));
            return () -> {
                int fail = 0, warn = 0;
                for (var e : read.entrySet()) {
                    List<Line> lines = checkGun(e.getKey(), e.getValue() instanceof GunModelInspector.Info in ? in : null, e.getValue() instanceof String m ? m : null);
                    long f = lines.stream().filter(l -> l.level() == Level.FAIL).count(), wa = lines.stream().filter(l -> l.level() == Level.WARN).count();
                    fail += f; warn += wa;
                    say(s, e.getKey().id() + " (" + plugin.registry.sourceOf(e.getKey().id()) + ", " + e.getKey().model() + ".bbmodel): " + (f > 0 ? f + " error(s)" + (wa > 0 ? ", " : "") : "") + (wa > 0 ? wa + " warning(s)" : f > 0 ? "" : "all good"), f > 0 ? NamedTextColor.RED : wa > 0 ? NamedTextColor.YELLOW : NamedTextColor.GREEN);
                    show(s, todo.size() == 1 ? lines : lines.stream().filter(l -> l.level() != Level.PASS).toList());
                }
                if (which.equalsIgnoreCase("all")) {
                    show(s, plugin.registry.problems().stream().map(p -> new Line(Level.FAIL, p)).toList());
                    fail += plugin.registry.problems().size();
                }
                say(s, todo.size() + " gun(s) checked: " + fail + " error(s), " + warn + " warning(s)", fail > 0 ? NamedTextColor.RED : warn > 0 ? NamedTextColor.YELLOW : NamedTextColor.GREEN);
            };
        });
    }

    /** The model's Info, or the reason it cannot be read (a String). Off the main thread. */
    private Object inspect(GunType g, Words w) {
        File bb = modelOf(g);
        if (!bb.isFile()) return "there is no models/" + g.model() + ".bbmodel, a placeholder is shown - put the file there, or correct model: in the yml";
        try { return GunModelInspector.inspect(bb, g.model(), own(g), w.clips(), w.hands()); }
        catch (Throwable t) { return t instanceof IOException ? t.getMessage() : bb.getName() + " cannot be read: " + t; }
    }

    /** Everything about one gun: model, points, animations, and that every id its yml names exists. */
    private List<Line> checkGun(GunType g, GunModelInspector.Info in, String unreadable) {
        List<Line> out = new ArrayList<>();
        Registry r = plugin.registry;
        if (in == null) out.add(new Line(Level.FAIL, unreadable));
        else {
            for (String e : in.errors) out.add(new Line(Level.FAIL, e));
            if (in.errors.isEmpty()) out.add(new Line(Level.PASS, "model reads cleanly: " + in.cubes + " cubes, " + in.bones + " groups, " + in.textures + " texture(s)"));
            for (var role : List.of(WeaponBallisticsOriginSolver.Role.BARREL, WeaponBallisticsOriginSolver.Role.SHELL_EJECT)) if (in.has(role)) out.add(new Line(Level.PASS, "locator " + role.name().toLowerCase(Locale.ROOT) + " found"));
            for (String c : List.of(BBModelAnimations.STATIC, "fire", "reload", "inspect")) { var a = in.clips.get(c); if (a != null && a.bones() > 0) out.add(new Line(Level.PASS, "animation " + c + " <- '" + a.name() + "' (" + a.bones() + " bones, " + String.format(Locale.ROOT, "%.2f", a.seconds()) + " s)")); }
            if (!in.handBones.isEmpty()) out.add(new Line(Level.PASS, "hand bones " + in.handBones + " show the player's skin"));
            boolean light = g.isFlashlight();
            for (String w : in.warnings) if (!light || !(w.contains("'shell_eject'") || w.contains("'reload'"))) out.add(new Line(Level.WARN, w));
        }
        ConfigurationSection c = r.gunSection(g);
        if (!g.isFlashlight()) {
            if (g.usesMag()) {
                for (String id : g.magId().split(",")) {
                    MagType m = r.mag(id.trim().toLowerCase(Locale.ROOT));
                    if (m == null) out.add(new Line(Level.FAIL, "mag: '" + id.trim() + "' is not in mags.yml - known: " + r.magIds()));
                    else if (r.ammo(m.ammoId()) == null) out.add(new Line(Level.FAIL, "magazine '" + m.id() + "' takes the round '" + m.ammoId() + "', which is not under ammo: in mags.yml - known: " + r.ammoIds()));
                    else out.add(new Line(Level.PASS, "magazine " + m.id() + " (" + m.capacity() + " x " + m.ammoId() + ")"));
                }
            } else if (r.ammo(g.ammoId()) == null) out.add(new Line(Level.FAIL, "ammo: '" + g.ammoId() + "' is not under ammo: in mags.yml, the gun can never be loaded - known: " + r.ammoIds()));
            else out.add(new Line(Level.PASS, "round " + g.ammoId()));
        }
        for (String key : new String[]{"sound", "reload-sound", "equip-sound", "empty-sound"}) {
            String id = c == null ? null : c.getString(key);
            if (id == null || id.isBlank()) continue;
            if (!soundExists(id)) out.add(new Line(Level.WARN, key + ": '" + id + "' does not exist, it stays silent - " + (id.startsWith("firearms:") ? "put its .ogg into plugins/Firearms/models/sounds/ and run /firearms pack" : "check the id (tab-complete /playsound)")));
        }
        if (c != null) {
            for (String key : new String[]{"allowed-slots", "blocked-slots"}) for (String slot : c.getStringList(key)) {
                var role = WeaponBallisticsOriginSolver.Role.mountOf(slot);
                if (role == null) out.add(new Line(Level.FAIL, key + ": '" + slot + "' is no slot - use BARREL, GRIP, SIGHT, STOCK, SIDE, AMMO_CONVERSION"));
                else if (key.equals("allowed-slots") && in != null && !in.has(role)) out.add(new Line(Level.WARN, "allowed-slots: " + slot + " has no locator in the model, the part sits at a default place - add a locator named locator_" + (role == WeaponBallisticsOriginSolver.Role.MOUNT_MAGAZINE ? "magazine" : role.slot()) + " in Blockbench, or remove the slot"));
            }
            Object defs = c.get("default-attachments");
            if (defs != null && !(defs instanceof ConfigurationSection)) out.add(new Line(Level.FAIL, "default-attachments: must be written as { sight: <id>, stock: <id> }"));
            else if (defs instanceof ConfigurationSection d) for (String slot : d.getKeys(false)) {
                AttachmentType a = r.attachment(d.getString(slot));
                if (WeaponBallisticsOriginSolver.Role.mountOf(slot) == null) out.add(new Line(Level.FAIL, "default-attachments: '" + slot + "' is no slot"));
                else if (a == null) out.add(new Line(Level.FAIL, "default-attachments: " + slot + ": '" + d.getString(slot) + "' is not in attachments.yml - known: " + r.attachmentIds()));
                else if (a.slot() != WeaponBallisticsOriginSolver.Role.mountOf(slot)) out.add(new Line(Level.FAIL, "default-attachments: '" + a.id() + "' belongs to the slot " + a.slot().slot() + ", not " + slot));
                else out.add(new Line(Level.PASS, "stock part " + a.id() + " on " + slot));
            }
        }
        return out;
    }

    private boolean soundExists(String id) {
        String full = id.indexOf(':') < 0 ? "minecraft:" + id : id;
        if (!full.startsWith("minecraft:")) return !full.startsWith("firearms:") || plugin.registry.hasSound(full);   // another pack's sound cannot be looked up here
        var key = org.bukkit.NamespacedKey.fromString(full.toLowerCase(Locale.ROOT));
        return key != null && org.bukkit.Registry.SOUNDS.get(key) != null;
    }

    List<String> tab(String[] a) {
        java.util.stream.Stream<String> o = java.util.stream.Stream.empty();
        if (a.length == 2) o = java.util.stream.Stream.of("create", "scan", "validate", "handflip", "handignore");
        else if ((a[1].equalsIgnoreCase("handflip") || a[1].equalsIgnoreCase("handignore")) && a.length == 3) o = plugin.registry.gunIds().stream();
        else if (a[1].equalsIgnoreCase("handflip") && a.length == 4) o = java.util.stream.Stream.of("left", "right", "both");
        else if (a[1].equalsIgnoreCase("handflip") && a.length == 5) o = java.util.stream.Stream.of("horizontal", "vertical");
        else if (a[1].equalsIgnoreCase("handflip") && a.length == 6) o = java.util.stream.Stream.of("true", "false");
        else if (a[1].equalsIgnoreCase("handignore") && a.length == 4) o = java.util.stream.Stream.of("add", "remove", "list");
        else if (a[1].equalsIgnoreCase("handignore") && a.length == 5 && !a[3].equalsIgnoreCase("list")) o = ignoreCandidates(a[2], a[3]);
        else if (a[1].equalsIgnoreCase("handignore") && a.length == 6) o = java.util.stream.Stream.of("left", "right", "both");
        else if (a[1].equalsIgnoreCase("validate") && a.length == 3) o = java.util.stream.Stream.concat(java.util.stream.Stream.of("all"), plugin.registry.gunIds().stream());
        else if (a[1].equalsIgnoreCase("create") && a.length == 3) o = unused().keySet().stream().map(GunAdmin::idFor);
        else if (a[1].equalsIgnoreCase("create") && a.length == 4) o = unused().keySet().stream();
        String p = a[a.length - 1].toLowerCase(Locale.ROOT);
        return o.filter(x -> x.toLowerCase(Locale.ROOT).startsWith(p)).toList();
    }

    /** add: the clip names of the gun's model; remove: what the lists hold now. */
    private java.util.stream.Stream<String> ignoreCandidates(String gun, String op) {
        try {
            GunFiles.Place at = GunFiles.place(plugin.getDataFolder(), gun);
            if (op.equalsIgnoreCase("remove") && at != null) {
                List<String> all = new ArrayList<>();
                for (String k : new String[]{"hands-ignore", "hands-left-ignore", "hands-right-ignore"}) all.addAll(at.yaml().getStringList(at.base() + "anim." + k));
                return all.stream();
            }
        } catch (IOException ignored) { }
        return java.util.stream.Stream.of("reload", "inspect", "draw", "fire", "equip");
    }

    // ------------------------------------------------------------------ /fa doctor

    private final class Report {
        final Map<String, List<Line>> parts = new LinkedHashMap<>();
        private List<Line> cur;
        void part(String title) { cur = parts.computeIfAbsent(title, x -> new ArrayList<>()); }
        void pass(String t) { cur.add(new Line(Level.PASS, t)); }
        void warn(String t) { cur.add(new Line(Level.WARN, t)); }
        void fail(String t) { cur.add(new Line(Level.FAIL, t)); }
        void is(boolean ok, String yes, String no) { if (ok) pass(yes); else fail(no); }
    }

    /** What the installed zip says, read off the main thread. */
    private record Pack(boolean there, List<String> problems, Set<String> names, String itemShader) { }
    private Pack readPack() {
        File zip = plugin.packHost.zip();
        if (!zip.isFile()) return new Pack(false, List.of(), Set.of(), null);
        Set<String> names = new LinkedHashSet<>();
        String shader = null;
        try (ZipFile z = new ZipFile(zip)) {
            for (var en = z.entries(); en.hasMoreElements(); ) names.add(en.nextElement().getName());
            var e = z.getEntry(CoreShaders.ITEM_PATH);
            if (e != null) try (var in = z.getInputStream(e)) { shader = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
        } catch (IOException ex) { return new Pack(true, List.of(zip.getName() + " cannot be read: " + ex.getMessage()), names, null); }
        List<String> problems;
        try { problems = PackValidator.check(zip, -1, List.of("pack.mcmeta")); problems.addAll(PackValidator.dangling(zip)); } catch (Throwable t) { problems = List.of(t.toString()); }
        return new Pack(true, problems, names, shader);
    }

    void doctor(CommandSender s) {
        say(s, "Examining the plugin ...", NamedTextColor.GRAY);
        Words w = words();
        List<GunType> guns = new ArrayList<>(plugin.registry.guns());
        async(s, "/firearms doctor", () -> {
            Pack pack = readPack();
            Map<GunType, Object> read = new LinkedHashMap<>();
            for (GunType g : guns) read.put(g, inspect(g, w));
            return () -> {
                Report r = new Report();
                List<java.util.function.Consumer<Report>> checks = List.of(this::lifecycle, x -> packPart(x, pack), x -> modelsPart(x, read), this::animations, x -> shaders(x, pack), this::triggerPart, this::attachments, this::combat);
                String[] titles = {"1 Lifecycle & tasks", "2 Resource pack", "3 Models & guns", "4 Animations & rig", "5 Shaders", "6 Trigger & pose", "7 Attachments & menu", "8 Ballistics, armour, blood"};
                for (int i = 0; i < titles.length; i++) {
                    r.part(titles[i]);
                    try { checks.get(i).accept(r); } catch (Throwable t) { r.fail("this check itself failed: " + t); plugin.getLogger().log(java.util.logging.Level.WARNING, "doctor: " + titles[i], t); }
                }
                print(s, r);
            };
        });
    }

    private void print(CommandSender s, Report r) {
        int[] n = new int[3];
        var log = plugin.getLogger();
        String head = "Firearms " + plugin.getPluginMeta().getVersion() + " doctor";
        say(s, head, NamedTextColor.GOLD);
        boolean toChat = s instanceof Player;
        if (toChat) log.info(head);
        for (var e : r.parts.entrySet()) {
            Level worst = Level.PASS;
            for (Line l : e.getValue()) { n[l.level().ordinal()]++; if (l.level().ordinal() > worst.ordinal()) worst = l.level(); }
            say(s, "[" + worst + "] " + e.getKey(), switch (worst) { case PASS -> NamedTextColor.GREEN; case WARN -> NamedTextColor.YELLOW; case FAIL -> NamedTextColor.RED; });
            // chat: what needs doing; the console gets every line
            show(s, toChat ? e.getValue().stream().filter(l -> l.level() != Level.PASS).toList() : e.getValue());
            if (toChat) { log.info("[" + worst + "] " + e.getKey()); for (Line l : e.getValue()) { String t = "  [" + l.level() + "] " + l.text(); if (l.level() == Level.PASS) log.info(t); else log.warning(t); } }
        }
        say(s, n[0] + " passed, " + n[1] + " warning(s), " + n[2] + " failure(s)" + (toChat ? " - the full list is in the console" : ""), n[2] > 0 ? NamedTextColor.RED : n[1] > 0 ? NamedTextColor.YELLOW : NamedTextColor.GREEN);
    }

    private void lifecycle(Report r) {
        if (plugin.duplicateJars != null) r.fail("several Firearms jars in plugins/: " + plugin.duplicateJars + " - keep one and restart"); else r.pass("one Firearms jar");
        if (plugin.configProblem() != null) r.fail(plugin.configProblem()); else r.pass("config.yml reads cleanly");
        for (String p : plugin.registry.problems()) r.fail(p);
        if (plugin.registry.problems().isEmpty()) r.pass("guns.yml, guns/*.yml, mags, attachments, shields and grenades read cleanly");
        int now = plugin.getServer().getCurrentTick();
        List<String> alive = new ArrayList<>();
        for (FirearmsPlugin.Task t : plugin.tasks()) {
            if (t.lastRun < 0 || now - t.lastRun > t.period + 40) r.fail("task '" + t.name + "' does not run (last run " + (t.lastRun < 0 ? "never" : (now - t.lastRun) + " ticks ago") + ") - restart the server");
            else if (t.failures > 0) r.warn("task '" + t.name + "' runs but failed " + t.failures + " time(s), last: " + t.lastError + " - see the console");
            else alive.add(t.name);
        }
        r.pass(alive.size() + " task(s) running: " + alive);
        long mine = plugin.getServer().getScheduler().getPendingTasks().stream().filter(t -> t.getOwner() == plugin).count();
        if (mine > 200 + 40L * plugin.getServer().getOnlinePlayers().size()) r.warn(mine + " scheduled tasks of this plugin are pending - more than expected, please report"); else r.pass(mine + " scheduled task(s) pending in all");
        if (plugin.controller() != null && plugin.controller().failures() > 0) r.warn("the fire controller failed " + plugin.controller().failures() + " time(s) for single players - see the console");
        int stale = 0;
        for (Player p : plugin.getServer().getOnlinePlayers()) for (ItemStack it : p.getInventory().getContents()) if (plugin.registry.lostGun(it) != null) stale++;
        if (stale > 0) r.warn(stale + " item(s) carried by players are guns that no longer exist; they do nothing and can be thrown away");
    }

    private void packPart(Report r, Pack p) {
        if (!p.there()) { r.fail("Firearms-pack.zip does not exist - run /firearms pack"); return; }
        if (!p.problems().isEmpty()) r.fail("the installed pack is damaged: " + String.join("; ", p.problems().subList(0, Math.min(5, p.problems().size()))) + " - run /firearms pack"); else r.pass("Firearms-pack.zip checked: " + p.names().size() + " files, every JSON readable, no missing model or texture");
        if (plugin.packRunning) r.warn("a pack build is running right now");
        String st = plugin.packHost.status();
        if (!plugin.packHost.enabled()) r.warn(st); else if (st.contains("PROBLEM") || st.contains("not running")) r.fail(st); else r.pass(st);
        List<String> old = plugin.registry.guns().stream().filter(g -> !plugin.rig().has(g.model()) && plugin.registry.displayMode(g.model()) || p.names().stream().noneMatch(n -> n.startsWith("assets/firearms/models/item/" + PackGenerator.path(g.model())))).map(GunType::id).toList();
        if (!old.isEmpty()) r.fail("not in the current pack: " + old + " - run /firearms pack (its messages say why a model was left out)"); else r.pass("every gun is in the current pack");
        for (String n : new String[]{"PackHub", "RPEngine"}) if (plugin.getServer().getPluginManager().getPlugin(n) != null)
            r.pass(n + " found" + (n.equals("RPEngine") ? (plugin.packHost.mode().equals("rpengine") ? ": it delivers our pack" : ": our pack is sent next to its own") : ": our pack is sent as an additional pack next to the one it sends"));
    }

    private void modelsPart(Report r, Map<GunType, Object> read) {
        if (read.isEmpty()) { r.fail("no gun is loaded"); return; }
        List<String> good = new ArrayList<>();
        for (var e : read.entrySet()) {
            var lines = checkGun(e.getKey(), e.getValue() instanceof GunModelInspector.Info in ? in : null, e.getValue() instanceof String m ? m : null);
            long f = lines.stream().filter(l -> l.level() == Level.FAIL).count(), w = lines.stream().filter(l -> l.level() == Level.WARN).count();
            if (f > 0) r.fail(e.getKey().id() + ": " + lines.stream().filter(l -> l.level() == Level.FAIL).map(Line::text).findFirst().orElse("") + (f > 1 ? " (+" + (f - 1) + " more)" : "") + " - /firearms gun validate " + e.getKey().id());
            else if (w > 0) r.warn(e.getKey().id() + ": " + w + " warning(s) - /firearms gun validate " + e.getKey().id());
            else good.add(e.getKey().id());
        }
        r.pass(read.size() + " gun(s) loaded" + (good.isEmpty() ? "" : ", without remarks: " + good));
        var free = unused();
        if (!free.isEmpty()) r.warn("models/guns has " + free.size() + " model(s) without a gun: " + free.keySet() + " - /firearms gun scan");
    }

    private void animations(Report r) {
        r.is(NmsDisplay.available(), "the server can build display rigs", "display rigs cannot be built on this server version: " + NmsDisplay.problem());
        List<String> none = new ArrayList<>();
        for (GunType g : plugin.registry.guns()) if (plugin.registry.displayMode(g.model()) && !plugin.rig().clipsOf(g.model()).contains(BBModelAnimations.STATIC)) none.add(g.id());
        if (none.isEmpty()) r.pass("every gun has a holding pose (static) that walking, running, crouching and aiming are laid on"); else r.warn("no static holding pose, the modelled pose is used: " + none);
        int holding = 0;
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GunType g = plugin.registry.rigGunOf(p.getInventory().getItemInMainHand());
            if (g == null || p.isDead() || p.getGameMode() == org.bukkit.GameMode.SPECTATOR) continue;
            holding++;
            if (plugin.registry.displayMode(g.model()) && !plugin.rig().showing(p)) r.warn(p.getName() + " holds " + g.id() + " but no rig is shown to them");
            else if (plugin.rig().showing(p) && plugin.rig().activeModelAnimation(p) == null) r.fail(p.getName() + "'s gun has no active animation");
        }
        r.pass(plugin.rig().rigCount() + " rig(s), " + plugin.rig().entityCount() + " client-side entities, " + holding + " player(s) holding a gun");
        if (plugin.rig().orphanRigs() > 0) r.fail(plugin.rig().orphanRigs() + " rig(s) of players who left"); else r.pass("no rig is left over from players who left");
    }

    private void shaders(Report r, Pack p) {
        if (!plugin.getConfig().getBoolean("pack.viewmodel-shader", true)) r.warn("pack.viewmodel-shader is off: walking bobs the guns and they reach into walls - set it to true and run /firearms pack");
        else if (p.itemShader() == null) r.fail("the pack has no " + CoreShaders.ITEM_PATH + " - run /firearms pack");
        else if (!p.itemShader().equals(CoreShaders.ITEM_VSH)) r.warn("the viewmodel shader in the pack is from another plugin version - run /firearms pack");
        else r.pass("viewmodel shader is in the pack: " + CoreShaders.ITEM_PATH + " (" + p.itemShader().strip().lines().findFirst().orElse("?") + ")");
        var lib = plugin.shaderTriggers() == null ? null : plugin.shaderTriggers().library();
        if (!plugin.getConfig().getBoolean("shaders.enabled", true)) r.pass("Shadertoy screen shaders are switched off (shaders.enabled)");
        else if (lib != null) {
            List<String> bad = lib.byId.entrySet().stream().filter(e -> !e.getValue().ok()).map(Map.Entry::getKey).toList();
            if (!bad.isEmpty()) r.warn("screen shaders that could not be translated: " + bad + " - /firearms pack says why"); else r.pass(lib.byId.size() + " screen shader(s) translated");
            List<String> missing = lib.byId.entrySet().stream().filter(e -> e.getValue().ok() && p.names().stream().noneMatch(n -> n.startsWith("assets/") && n.contains("post_effect") && n.contains(e.getKey()))).map(Map.Entry::getKey).toList();
            if (!missing.isEmpty()) r.warn("screen shaders not in the pack yet: " + missing + " - run /firearms pack");
        }
        r.is(PostEffects.available(), "the server can switch screen effects per player", "screen effects cannot be sent on this server version");
    }

    private void triggerPart(Report r) {
        r.pass(plugin.trigger().describe());
        List<String> bad = new ArrayList<>();
        for (GunType g : plugin.registry.guns()) try {
            ItemStack it = plugin.registry.buildGun(g);
            if (it.getType() == org.bukkit.Material.CROSSBOW && !(it.getItemMeta() instanceof org.bukkit.inventory.meta.CrossbowMeta m && m.hasChargedProjectiles())) bad.add(g.id());
        } catch (Throwable t) { r.fail(g.id() + " cannot be built as an item: " + t); }
        String base = plugin.getConfig().getString("gun-item", "CROSSBOW");
        if (!base.equalsIgnoreCase("CROSSBOW")) r.warn("gun-item is " + base + ": only CROSSBOW gives the aiming pose other players see");
        else if (!bad.isEmpty()) r.fail("not a charged crossbow (no aiming pose in third person): " + bad); else r.pass("every gun is a charged crossbow (the third-person pose)");
    }

    private void attachments(Report r) {
        r.is(plugin.attachmentMenu() != null, "attachment menu ready (/firearms attachments)", "the attachment menu is not running");
        if (plugin.getServer().getPluginManager().getPlugin("NxGUI") != null) r.pass("NxGUI found; the attachment menu is this server's own dialog and does not go through it");
        List<String> no = new ArrayList<>(), none = new ArrayList<>();
        for (AttachmentType a : plugin.registry.attachments()) {
            if (!new File(models(), a.model() + ".bbmodel").isFile()) no.add(a.id());
            for (String f : a.fits()) if (!f.equals("*") && plugin.registry.gun(f) == null) none.add(a.id() + " -> " + f);
        }
        r.pass(plugin.registry.attachments().size() + " attachment(s)");
        if (!no.isEmpty()) r.warn("attachments without a model (a placeholder is drawn): " + no);
        if (!none.isEmpty()) r.warn("attachments.yml fits: names guns that do not exist: " + none);
    }

    private void combat(Report r) {
        r.is(plugin.ballistics != null && plugin.armor() != null && plugin.shields() != null && plugin.blood() != null, "ballistics, armour, shields and blood are running", "a combat manager did not start - see the console from the server start");
        if (plugin.ballistics != null) r.pass(plugin.ballistics.live() + " bullet(s) in flight");
        int cap = plugin.getConfig().getInt("max-active-blood-entities", 200);
        if (plugin.blood() != null) { int n = plugin.blood().count(); if (n > cap) r.warn(n + " blood puddles, over the limit of " + cap); else r.pass(n + " of " + cap + " blood puddle(s)"); }
        List<String> v = new ArrayList<>();
        for (var pl : plugin.getServer().getPluginManager().getPlugins()) { String n = pl.getName().toLowerCase(Locale.ROOT); if (n.equals("sbv") || n.contains("superbvehicles") || n.contains("superb-vehicles")) v.add(pl.getName()); }
        int hooks = fi.alavesa.firearms.api.FirearmsVehicleHitEvent.getHandlerList().getRegisteredListeners().length;
        if (v.isEmpty()) r.pass("no vehicle plugin installed; boats and minecarts stop bullets");
        else if (hooks == 0) r.warn(v + " found, but nothing listens to FirearmsVehicleHitEvent: its vehicles take plain damage on their living parts only");
        else r.pass(v + " found, " + hooks + " listener(s) on FirearmsVehicleHitEvent");
    }
}
