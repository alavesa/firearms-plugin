package fi.alavesa.firearms;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Loads guns.yml / mags.yml, builds the items, and reads/writes the per-item state (rounds etc.). */
public final class Registry {

    private final FirearmsPlugin plugin;
    private final Map<String, GunType> guns = new LinkedHashMap<>();
    private final Map<String, MagType> mags = new LinkedHashMap<>();
    private final Map<String, AmmoType> ammo = new LinkedHashMap<>();
    private final Map<String, ArmorType> vests = new LinkedHashMap<>();
    private final Map<String, GrenadeType> grenades = new LinkedHashMap<>();
    private final Map<String, ShieldType> shields = new LinkedHashMap<>();   // 0.38 (shields.yml)
    /** 0.41: every shield as the GunType the rig, the animator and the pack generator drive it with (kind "shield"). */
    private final Map<String, GunType> shieldGuns = new LinkedHashMap<>();
    private final Map<String, HelmetType> helmets = new LinkedHashMap<>();   // 0.38 (config.yml helmets:)
    /** 0.40: the raw guns.yml section of every gun (allowed-slots, default-attachments, sound-radius ...). */
    private final Map<String, ConfigurationSection> gunCfg = new HashMap<>();
    private final Map<String, AttachmentType> attachments = new LinkedHashMap<>();   // 0.38 (attachments.yml)
    private final Map<String, ConfigurationSection> attachmentCfg = new HashMap<>();   // 0.42: the raw attachments.yml entries (ads-shader, flashlight-shader)
    /** attachment model -> its snap frame {x, y, z (px), rx, ry, rz (deg)} and barrel tip {x, y, z} from anim-index.yml (0.38). */
    private final Map<String, double[]> attachSnap = new HashMap<>(), attachBarrel = new HashMap<>();
    /** model -> skin pixel order (u,v pairs) for the classic / slim hand variants (from anim-index.yml). */
    private final Map<String, List<int[]>> skinClassic = new LinkedHashMap<>(), skinSlim = new LinkedHashMap<>();
    /** model -> clip -> [frames, frameTicks], written by the pack generator (models/anim-index.yml). */
    private final Map<String, Map<String, int[]>> anims = new LinkedHashMap<>();
    /** model -> clip -> tick each written frame starts at (frames that did not change were not written and the previous one holds). */
    private final Map<String, Map<String, int[]>> frameStarts = new LinkedHashMap<>();
    /** model -> clip -> length in ticks. */
    private final Map<String, Map<String, Integer>> clipLengths = new LinkedHashMap<>();
    /** models whose first person is the display rig (anim-index.yml <model>.display: true). */
    private final java.util.Set<String> displayModels = new java.util.HashSet<>();
    /** model -> clip -> ["tick:sound", ...] from the .bbmodel sound keyframes. */
    private final Map<String, Map<String, List<String>>> animSounds = new LinkedHashMap<>();
    /** model -> clip key -> the animation's own name in the .bbmodel (for the empty / full / tactical keywords). */
    private final Map<String, Map<String, String>> clipNames = new LinkedHashMap<>();

    final NamespacedKey gunKey, magKey, ammoKey, roundsKey, uidKey, craterKey, vestKey, grenadeKey, modeKey, shieldKey, helmetKey, attachmentKey;

    /** True once a gun was successfully given the adventure-mode can_break component. */
    static boolean canBreakOk = false;
    static boolean swingOk = false;
    private static final Set<String> componentWarned = ConcurrentHashMap.newKeySet();

    public Registry(FirearmsPlugin plugin) {
        this.plugin = plugin;
        gunKey = new NamespacedKey(plugin, "gun");
        magKey = new NamespacedKey(plugin, "mag");
        ammoKey = new NamespacedKey(plugin, "ammo");
        roundsKey = new NamespacedKey(plugin, "rounds");
        uidKey = new NamespacedKey(plugin, "uid");
        craterKey = new NamespacedKey(plugin, "crater");
        vestKey = new NamespacedKey(plugin, "vest");
        grenadeKey = new NamespacedKey(plugin, "grenade");
        modeKey = new NamespacedKey(plugin, "fire_mode");
        shieldKey = new NamespacedKey(plugin, "shield");
        helmetKey = new NamespacedKey(plugin, "helmet");
        attachmentKey = new NamespacedKey(plugin, "attachment");
    }

    // ------------------------------------------------------------------ loading

    public void load() {
        guns.clear(); gunCfg.clear(); mags.clear(); ammo.clear(); anims.clear(); frameStarts.clear(); clipLengths.clear(); displayModels.clear(); vests.clear(); animSounds.clear(); grenades.clear(); clipNames.clear(); skinClassic.clear(); skinSlim.clear(); shields.clear(); shieldGuns.clear();
        // 0.38: attachments.yml
        attachments.clear(); attachmentCfg.clear(); attachSnap.clear(); attachBarrel.clear();
        File atf = new File(plugin.getDataFolder(), "attachments.yml");
        if (!atf.exists()) plugin.saveResource("attachments.yml", false);
        if (!plugin.getConfig().getBoolean("merged-040", false)) mergeDefaults(atf, "attachments.yml", "attachments", List.of("rail_flashlight", "conv_45acp", "conv_57x28"));   // 0.40 (flag set below)
        ConfigurationSection ats = YamlConfiguration.loadConfiguration(atf).getConfigurationSection("attachments");
        if (ats != null) for (String id : ats.getKeys(false)) {
            ConfigurationSection s = ats.getConfigurationSection(id);
            if (s == null) continue;
            String key = id.toLowerCase();
            WeaponBallisticsOriginSolver.Role slot = WeaponBallisticsOriginSolver.Role.mountOf(s.getString("slot", "sight"));
            if (slot == null) { plugin.getLogger().warning("attachments.yml: " + id + " has an unknown slot '" + s.getString("slot") + "' (barrel / grip / sight / stock / side / ammo_conversion) - skipped"); continue; }
            java.util.Set<String> fits = new java.util.HashSet<>();
            for (String f : s.getStringList("fits")) fits.add(f.trim().toLowerCase());
            if (fits.isEmpty()) fits.add("*");
            attachmentCfg.put(key, s);
            attachments.put(key, new AttachmentType(key, s.getString("name", id), s.getString("model", "attachments/" + key).toLowerCase(), slot, fits,
                s.getConfigurationSection("stats"), s.getConfigurationSection("light"), s.getConfigurationSection("caliber"), s.getBoolean("default", false)));
        }
        // 0.38: shields.yml
        File shf = new File(plugin.getDataFolder(), "shields.yml");
        if (!shf.exists()) plugin.saveResource("shields.yml", false);
        ConfigurationSection shs = YamlConfiguration.loadConfiguration(shf).getConfigurationSection("shields");
        if (shs != null) for (String id : shs.getKeys(false)) {
            ConfigurationSection s = shs.getConfigurationSection(id);
            if (s == null) continue;
            String key = id.toLowerCase();
            double cov = Math.max(5, Math.min(180, s.getDouble("coverage-degrees", 70)));
            ShieldType sh = new ShieldType(key, s.getString("name", id), s.getString("model", "shields/" + key).toLowerCase(), Math.max(1, s.getInt("durability", 60)),
                cov, Math.max(cov, Math.min(180, s.getDouble("coverage-alone-degrees", Math.min(180, cov * 1.5)))), s.getBoolean("block-melee", true), s.getBoolean("block-projectiles", true),
                Math.max(0, Math.min(1, s.getDouble("damage-through", 0))), Math.max(0, s.getDouble("weight", 4)), Math.max(0, s.getDouble("equip-seconds", 0.6)), s);
            shields.put(key, sh);
            shieldGuns.put(key, shieldGunType(sh, s));
        }
        File grf = new File(plugin.getDataFolder(), "grenades.yml");
        if (!grf.exists()) plugin.saveResource("grenades.yml", false);
        ConfigurationSection grs = YamlConfiguration.loadConfiguration(grf).getConfigurationSection("grenades");
        if (grs != null) for (String id : grs.getKeys(false)) {
            ConfigurationSection s = grs.getConfigurationSection(id);
            if (s == null) continue;
            grenades.put(id.toLowerCase(), new GrenadeType(id.toLowerCase(), s.getString("name", id), s.getString("model", "grenade_" + id.toLowerCase()),
                s.getString("kind", "frag").toLowerCase(), s.getDouble("fuse", 3), s.getBoolean("cook", false), s.getDouble("radius", 4),
                s.getDouble("damage", 12), s.getDouble("duration", 10), s.getDouble("speed", 1.2)));
        }
        ConfigurationSection vs = plugin.getConfig().getConfigurationSection("armor");
        if (vs != null) for (String id : vs.getKeys(false)) {
            ConfigurationSection s = vs.getConfigurationSection(id);
            if (s == null) continue;
            int color = 0x8A8A8A;
            try { color = Integer.parseInt(s.getString("color", "8A8A8A").replace("#", ""), 16); } catch (NumberFormatException ignored) { }
            // 0.38: shots / class / mitigation; the old hearts / absorb / absorb-hearts keys are ignored (an old vest with
            // absorb-hearts and no shots gets shots = 5)
            vests.put(id.toLowerCase(), new ArmorType(id.toLowerCase(), s.getString("name", id), s.getString("model", id.toLowerCase()),
                Math.max(1, s.getInt("shots", 5)), Math.max(0, s.getDouble("class", 1)), Math.max(0, Math.min(1, s.getDouble("mitigation", 1.0))),
                Math.max(0, Math.min(1, s.getDouble("penetrated-mitigation", plugin.getConfig().getDouble("armor-rules.penetrated-mitigation", 0.4)))), color));
        }
        helmets.clear();
        ConfigurationSection hs = plugin.getConfig().getConfigurationSection("helmets");
        if (hs != null) for (String id : hs.getKeys(false)) {
            ConfigurationSection s = hs.getConfigurationSection(id);
            if (s == null) continue;
            helmets.put(id.toLowerCase(), new HelmetType(id.toLowerCase(), s.getString("name", id), s.getString("model", "helmets/" + id.toLowerCase()).toLowerCase(),
                s.getBoolean("bulletproof", true), Math.max(0, s.getDouble("class", 1)), Math.max(1, s.getInt("shots", 4)),
                Math.max(0, Math.min(1, s.getDouble("mitigation", 0.85))), Math.max(0, Math.min(1, s.getDouble("penetrated-mitigation", plugin.getConfig().getDouble("armor-rules.penetrated-mitigation", 0.4)))),
                Math.max(0, Math.min(1, s.getDouble("protection", 0.2)))));
        }
        File gf = new File(plugin.getDataFolder(), "guns.yml");
        File mf = new File(plugin.getDataFolder(), "mags.yml");
        if (!gf.exists()) plugin.saveResource("guns.yml", false);
        if (!mf.exists()) plugin.saveResource("mags.yml", false);
        // 0.27 added the experimental gun and the flashbang: append them ONCE to existing files (never anything the
        // server removed on purpose), so the update can be tried without editing yml by hand.
        if (!plugin.getConfig().getBoolean("merged-027", false)) {
            mergeDefaults(gf, "guns.yml", "guns", List.of("experimental"));
            mergeDefaults(grf, "grenades.yml", "grenades", List.of("flashbang"));
            plugin.getConfig().set("merged-027", true);
            plugin.saveConfig();
            ConfigurationSection again = YamlConfiguration.loadConfiguration(grf).getConfigurationSection("grenades");
            if (again != null) for (String id : again.getKeys(false)) {
                ConfigurationSection s = again.getConfigurationSection(id);
                if (s == null || grenades.containsKey(id.toLowerCase())) continue;
                grenades.put(id.toLowerCase(), new GrenadeType(id.toLowerCase(), s.getString("name", id), s.getString("model", "grenade_" + id.toLowerCase()),
                    s.getString("kind", "frag").toLowerCase(), s.getDouble("fuse", 3), s.getBoolean("cook", false), s.getDouble("radius", 4),
                    s.getDouble("damage", 12), s.getDouble("duration", 10), s.getDouble("speed", 1.2)));
            }
        }
        if (!plugin.getConfig().getBoolean("merged-038", false)) {   // 0.38: the flashlight example
            mergeDefaults(gf, "guns.yml", "guns", List.of("flashlight"));
            plugin.getConfig().set("merged-038", true);
            plugin.saveConfig();
        }
        if (!plugin.getConfig().getBoolean("merged-040", false)) {   // 0.40: the new calibers (attachments were merged above)
            mergeDefaults(mf, "mags.yml", "ammo", List.of("round_45acp", "round_57x28"));
            mergeDefaults(mf, "mags.yml", "mags", List.of("mag_45acp", "mag_57x28"));
            plugin.getConfig().set("merged-040", true);
            plugin.saveConfig();
        }
        YamlConfiguration g = YamlConfiguration.loadConfiguration(gf);
        YamlConfiguration m = YamlConfiguration.loadConfiguration(mf);

        ConfigurationSection as = m.getConfigurationSection("ammo");
        if (as != null) for (String id : as.getKeys(false)) {
            ConfigurationSection s = as.getConfigurationSection(id);
            if (s == null) continue;
            ammo.put(id.toLowerCase(), new AmmoType(id.toLowerCase(), s.getString("name", id),
                s.getString("model", id.toLowerCase()), Math.max(1, Math.min(99, s.getInt("stack", 64))), Math.max(0.1, s.getDouble("ap", 1.0))));
        }
        ConfigurationSection ms = m.getConfigurationSection("mags");
        if (ms != null) for (String id : ms.getKeys(false)) {
            ConfigurationSection s = ms.getConfigurationSection(id);
            if (s == null) continue;
            mags.put(id.toLowerCase(), new MagType(id.toLowerCase(), s.getString("name", id),
                s.getString("ammo", "").toLowerCase(), Math.max(1, s.getInt("capacity", 30)),
                s.getString("model", id.toLowerCase())));
        }
        ConfigurationSection gs = g.getConfigurationSection("guns");
        if (gs != null) for (String id : gs.getKeys(false)) {
            ConfigurationSection s = gs.getConfigurationSection(id);
            if (s == null) continue;
            String key = id.toLowerCase();
            String mag = s.getString("mag", "none");
            gunCfg.put(key, s);
            guns.put(key, new GunType(key,
                s.getString("name", id),
                s.getString("model", key),
                s.getDouble("weight", 1.0),
                s.getString("fire-mode", "semi").trim().toLowerCase().startsWith("auto"),
                s.getString("fire-mode", "semi").toLowerCase().contains("semi") && s.getString("fire-mode", "semi").toLowerCase().contains("auto"),
                s.getDouble("fire-rate", 5.0),
                s.getDouble("damage", 4.0),
                Math.max(1, s.getInt("magazine", 10)),
                mag == null ? "" : mag.toLowerCase(),
                s.getString("ammo", "").toLowerCase(),
                s.getBoolean("pump-action", false),
                s.getDouble("reload-seconds", 1.5),
                s.getDouble("hitscan-range", 10.0),
                s.getDouble("range", 60.0),
                s.getDouble("speed", 4.0),
                s.getDouble("accuracy", 1.5),
                s.getDouble("aim-accuracy", 0.5),
                s.getDouble("recoil", 2.0),
                s.getDouble("h-recoil", 0.8),
                s.getDouble("falloff-min", 0.4),
                Math.max(1, s.getInt("pellets", 1)),
                s.getString("sound", "minecraft:block.anvil.land"),
                (float) s.getDouble("pitch", 1.6),
                triple(s.getString("muzzle", "0.35,-0.22,0.7"), new double[]{0.35, -0.22, 0.7}),
                s.contains("flash") ? triple(s.getString("flash", ""), null) : null,
                s.getConfigurationSection("display"),
                s.getString("casing", "casing").toLowerCase(),
                triple(s.getString("eject", "0.25,-0.15,0.4"), new double[]{0.25, -0.15, 0.4}),
                s.getConfigurationSection("arms"),
                s.getDouble("drop-start", s.getDouble("hitscan-range", 10.0) * 3),
                s.getDouble("drop", plugin.getConfig().getDouble("ballistics.projectile-gravity", 0.03)),
                s.getConfigurationSection("anim-names"),
                s.getConfigurationSection("anim"),
                s.getString("reload-sound", ""), s.getString("equip-sound", ""), s.getString("empty-sound", ""),
                s.getDouble("equip-seconds", 0),
                s.getStringList("hide-groups"),
                s.getStringList("skip-animations"),
                s.getDouble("knockback", plugin.getConfig().getDouble("knockback.default", 0.08)),
                s.getString("fire-detect", "hold").trim().toLowerCase(),
                Math.max(0, s.getDouble("shake", 0)),
                s.getConfigurationSection("aim-pose"),
                swaySection(s),
                s.getString("kind", "gun").trim().toLowerCase(),
                s.getConfigurationSection("light")));
        }
        // 0.38: which sounds the pack has (for the reverb variants): every .ogg under models/ by its event name, plus the
        // variants /firearms pack rendered itself (models/sounds-index.yml)
        soundEvents.clear();
        File md = new File(plugin.getDataFolder(), "models");
        if (md.isDirectory()) try (var walk = java.nio.file.Files.walk(md.toPath())) {
            walk.filter(pth -> pth.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".ogg") && java.nio.file.Files.isRegularFile(pth)).forEach(pth -> {
                String rel = md.toPath().relativize(pth).toString().replace(File.separatorChar, '/');
                rel = rel.substring(0, rel.length() - 4).toLowerCase(java.util.Locale.ROOT);
                if (rel.startsWith("sounds/")) rel = rel.substring(7);
                soundEvents.add("firearms:" + String.join(".", java.util.Arrays.stream(rel.split("/")).map(x -> x.replaceAll("[^a-z0-9_]", "_")).toList()));
            });
        } catch (Exception ignored) { }
        File si = new File(md, "sounds-index.yml");
        if (si.exists()) for (String ev : YamlConfiguration.loadConfiguration(si).getStringList("events")) soundEvents.add(ev.startsWith("firearms:") ? ev : "firearms:" + ev);
        // Animation frame index written by the pack generator.
        File ai = new File(new File(plugin.getDataFolder(), "models"), "anim-index.yml");
        if (ai.exists()) {
            YamlConfiguration a = YamlConfiguration.loadConfiguration(ai);
            for (String model : a.getKeys(false)) {
                ConfigurationSection s = a.getConfigurationSection(model);
                if (s == null) continue;
                Map<String, int[]> clips = new LinkedHashMap<>();
                Map<String, int[]> starts = new LinkedHashMap<>();
                Map<String, Integer> lengths = new LinkedHashMap<>();
                Map<String, List<String>> snd = new LinkedHashMap<>();
                Map<String, String> names = new LinkedHashMap<>();
                if (s.contains("skin-classic")) { skinClassic.put(model, pixels(s.getString("skin-classic", ""))); skinSlim.put(model, pixels(s.getString("skin-slim", ""))); }
                if (s.getBoolean("display", false)) displayModels.add(model);
                if (s.contains("casing-model")) casingFromModel.put(model, s.getString("casing-model"));
                if (s.contains("attach")) { List<Double> l = s.getDoubleList("attach"); if (l.size() == 12) { double[] d = new double[12]; for (int i = 0; i < 12; i++) d[i] = l.get(i); attachSnap.put(model, d); } }
                if (s.contains("attach-barrel")) { List<Double> l = s.getDoubleList("attach-barrel"); if (l.size() == 3) attachBarrel.put(model, new double[]{l.get(0), l.get(1), l.get(2)}); }
                for (String clip : s.getKeys(false)) {
                    if (clip.startsWith("skin-") || clip.equals("display") || clip.equals("casing-model") || clip.equals("attach") || clip.equals("attach-barrel")) continue;
                    clips.put(clip, new int[]{ s.getInt(clip + ".frames", 0), Math.max(1, s.getInt(clip + ".frame-ticks", 1)) });
                    if (s.contains(clip + ".frame-at")) { List<Integer> at = s.getIntegerList(clip + ".frame-at"); int[] fa = new int[at.size()]; for (int i = 0; i < fa.length; i++) fa[i] = at.get(i); starts.put(clip, fa); }
                    if (s.contains(clip + ".ticks")) lengths.put(clip, s.getInt(clip + ".ticks"));
                    if (s.contains(clip + ".sounds")) snd.put(clip, s.getStringList(clip + ".sounds"));
                    if (s.contains(clip + ".name")) names.put(clip, s.getString(clip + ".name"));
                }
                anims.put(model, clips);
                frameStarts.put(model, starts);
                clipLengths.put(model, lengths);
                animSounds.put(model, snd);
                clipNames.put(model, names);
            }
        }
    }

    /** guns.yml sway: (this gun's sway / cant / sprint / stabilizer overrides, see config.yml sway:); a top-level
     *  aim-transition-ticks / aim-transition-time-ms is folded into it. Null when the gun has neither. */
    private static ConfigurationSection swaySection(ConfigurationSection s) {
        ConfigurationSection sw = s.getConfigurationSection("sway");
        boolean top = s.contains("aim-transition-ticks") || s.contains("aim-transition-time-ms");
        if (sw == null && !top) return null;
        if (sw == null) sw = s.createSection("sway");
        if (s.contains("aim-transition-ticks") && !sw.contains("aim-transition-ticks")) sw.set("aim-transition-ticks", s.getInt("aim-transition-ticks"));
        if (s.contains("aim-transition-time-ms") && !sw.contains("aim-transition-time-ms")) sw.set("aim-transition-time-ms", s.getDouble("aim-transition-time-ms"));
        return sw;
    }

    /** Copy the named entries of a jar default file into the server's file when they are missing there. */
    private void mergeDefaults(File file, String resource, String section, List<String> ids) {
        try (java.io.InputStream in = plugin.getResource(resource)) {
            if (in == null || !file.exists()) return;
            YamlConfiguration def = YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            YamlConfiguration cur = YamlConfiguration.loadConfiguration(file);
            ConfigurationSection ds = def.getConfigurationSection(section);
            if (ds == null) return;
            ConfigurationSection cs = cur.getConfigurationSection(section);
            if (cs == null) cs = cur.createSection(section);
            List<String> added = new ArrayList<>();
            for (String id : ids) {
                ConfigurationSection d = ds.getConfigurationSection(id);
                if (d == null || cs.contains(id)) continue;
                cs.set(id, d.getValues(true));
                added.add(id);
            }
            if (added.isEmpty()) return;
            cur.save(file);
            plugin.getLogger().info(resource + ": added the new default entries " + added);
        } catch (Exception e) { plugin.getLogger().warning(resource + ": could not add the new defaults: " + e); }
    }

    /** "a,b,c" -> double[3], or def when it does not parse. */
    static double[] triple(String v, double[] def) {
        if (v == null) return def;
        String[] parts = v.replace("[", "").replace("]", "").split(",");
        if (parts.length != 3) return def;
        try { return new double[]{ Double.parseDouble(parts[0].trim()), Double.parseDouble(parts[1].trim()), Double.parseDouble(parts[2].trim()) }; }
        catch (NumberFormatException e) { return def; }
    }

    public GunType gun(String id) { return id == null ? null : guns.get(id.toLowerCase()); }
    public MagType mag(String id) { return id == null ? null : mags.get(id.toLowerCase()); }
    public AmmoType ammo(String id) { return id == null ? null : ammo.get(id.toLowerCase()); }
    public List<String> gunIds() { return new ArrayList<>(guns.keySet()); }
    public List<String> magIds() { return new ArrayList<>(mags.keySet()); }
    public List<String> ammoIds() { return new ArrayList<>(ammo.keySet()); }
    public java.util.Collection<GunType> guns() { return Collections.unmodifiableCollection(guns.values()); }
    public java.util.Collection<MagType> mags() { return Collections.unmodifiableCollection(mags.values()); }
    public java.util.Collection<AmmoType> ammos() { return Collections.unmodifiableCollection(ammo.values()); }
    public ShieldType shield(String id) { return id == null ? null : shields.get(id.toLowerCase()); }
    /** 0.41: the shield as a GunType (kind "shield") for the rig / animator / pack generator; null for an unknown id. */
    public GunType shieldGun(String id) { return id == null ? null : shieldGuns.get(id.toLowerCase()); }
    public GunType shieldGunOfModel(String model) { for (GunType g : shieldGuns.values()) if (g.model().equals(model)) return g; return null; }
    public java.util.Collection<GunType> shieldGuns() { return Collections.unmodifiableCollection(shieldGuns.values()); }
    /** The GunType the rig draws for this item: a gun, or a shield (kind "shield"); null for anything else. */
    public GunType rigGunOf(ItemStack it) {
        GunType g = gunOf(it);
        if (g != null) return g;
        ShieldType sh = shieldOf(it);
        return sh == null ? null : shieldGun(sh.id());
    }
    /** A gun or a shield GunType by id (for a rig refresh after a reload). */
    public GunType gunOrShield(String id) { GunType g = gun(id); return g != null ? g : shieldGun(id); }
    /** The gun's weight with its attachments (kg): the shield pairing limit and the walk-speed penalty read this (0.41). */
    public double effectiveWeight(ItemStack item, GunType gun) {
        if (gun == null) return 0;
        return gun.weight() + (item == null ? 0 : loadout(item).weight());
    }

    /** The shield's GunType: the rig and the pack generator see a display-mode "gun" that never fires. The raised-pose is its
     *  aim-pose; sway / display / anim-names / anim / hide-groups / skip-animations / equip-sound work as in guns.yml. */
    private GunType shieldGunType(ShieldType sh, ConfigurationSection s) {
        return new GunType(sh.id(), sh.name(), sh.model(), sh.weight(), false, false, 1, 0, 1, "", "", false, 0, 1, 1, 1, 0, 0, 0, 0, 1, 1, "", 1f,
            new double[]{0, 0, 0.5}, null, s.getConfigurationSection("display"), "none", new double[]{0, 0, 0.3}, s.getConfigurationSection("arms"), 0, 0,
            s.getConfigurationSection("anim-names"), s.getConfigurationSection("anim"), "", s.getString("equip-sound", ""), "", sh.equipSeconds(),
            s.getStringList("hide-groups"), s.getStringList("skip-animations"), 0, "hold", 0, sh.raisedPose(), swaySection(s), "shield", null);
    }
    public List<String> shieldIds() { return new ArrayList<>(shields.keySet()); }
    public java.util.Collection<ShieldType> shields() { return Collections.unmodifiableCollection(shields.values()); }
    public ShieldType shieldOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return shield(it.getItemMeta().getPersistentDataContainer().get(shieldKey, PersistentDataType.STRING));
    }

    /** A shield item (0.38): the plain base item showing the shield model, its durability bar = hits left. */
    public ItemStack buildShield(ShieldType s) {
        ItemStack item = new ItemStack(base());
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name(s.name()));
        meta.lore(List.of(
            Component.text("Off hand next to a gun: right-click raises it", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
            Component.text("Hold Q to lean out and fire, F reloads behind it", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
            Component.text("Stops " + s.durability() + " hits from the front (" + Math.round(s.coverageDegrees() * 2) + " degrees)", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        setModel(meta, s.model());
        meta.setMaxStackSize(1);
        var pdc = meta.getPersistentDataContainer();
        pdc.set(shieldKey, PersistentDataType.STRING, s.id());
        pdc.set(uidKey, PersistentDataType.STRING, UUID.randomUUID().toString());
        if (meta instanceof Damageable d) { d.setMaxDamage(s.durability()); d.setDamage(0); }
        item.setItemMeta(meta);
        return item;
    }

    public ArmorType vest(String id) { return id == null ? null : vests.get(id.toLowerCase()); }
    public List<String> vestIds() { return new ArrayList<>(vests.keySet()); }
    public java.util.Collection<ArmorType> vests() { return Collections.unmodifiableCollection(vests.values()); }

    public Material vestBase() {
        try { return Material.valueOf(plugin.getConfig().getString("armor-base", "LEATHER_CHESTPLATE").toUpperCase()); }
        catch (IllegalArgumentException e) { return Material.LEATHER_CHESTPLATE; }
    }

    /** A vest (0.38): dyed chestplate, custom icon model, NO health bonus; durability = the shots it stops (torso only),
     *  no vanilla armour points (bullets are handled by Ballistics, not the armour formula). */
    public ItemStack buildVest(ArmorType v) {
        ItemStack item = new ItemStack(vestBase());
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name(v.name()));
        meta.lore(List.of(
            Component.text("Stops torso shots of class " + trim(v.ballisticClass()) + " and below", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
            Component.text(v.shots() + " points before it is destroyed; arms, legs and head are bare", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        setModel(meta, v.model());
        if (meta instanceof org.bukkit.inventory.meta.LeatherArmorMeta lam) lam.setColor(org.bukkit.Color.fromRGB(v.color() & 0xFFFFFF));
        meta.getPersistentDataContainer().set(vestKey, PersistentDataType.STRING, v.id());
        meta.getPersistentDataContainer().set(uidKey, PersistentDataType.STRING, UUID.randomUUID().toString());
        if (meta instanceof Damageable d) { d.setMaxDamage(v.shots()); d.setDamage(0); }
        item.setItemMeta(meta);
        return item;
    }

    // ------------------------------------------------------------------ attachments (0.38)

    /** 0.42: a top-level string key of an attachment's attachments.yml entry (ads-shader, flashlight-shader), or null. */
    public String attachmentString(AttachmentType a, String key) {
        ConfigurationSection c = a == null ? null : attachmentCfg.get(a.id());
        String v = c == null ? null : c.getString(key);
        return v == null || v.isBlank() ? null : v.trim();
    }
    public AttachmentType attachment(String id) { return id == null ? null : attachments.get(id.toLowerCase()); }
    public List<String> attachmentIds() { return new ArrayList<>(attachments.keySet()); }
    public java.util.Collection<AttachmentType> attachments() { return Collections.unmodifiableCollection(attachments.values()); }
    public AttachmentType attachmentOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return attachment(it.getItemMeta().getPersistentDataContainer().get(attachmentKey, PersistentDataType.STRING));
    }
    /** The attachment model's snap frame {x, y, z (px), r00..r22} from the pack build, or null (then (8,8,8), no rotation). */
    public double[] attachSnap(String model) { return attachSnap.get(model); }
    /** The attachment model's own barrel tip {x, y, z} (px), or null. */
    public double[] attachBarrel(String model) { return attachBarrel.get(model); }

    public ItemStack buildAttachment(AttachmentType a) {
        ItemStack item = new ItemStack(base());
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name(a.name()));
        List<Component> lore = new ArrayList<>();
        lore.add(Component.text(a.slot().slot().toUpperCase() + " attachment - /firearms attachments with the gun in hand", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        for (String line : statLines(a)) lore.add(Component.text(line, NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false));
        meta.lore(lore);
        setModel(meta, a.model());
        meta.getPersistentDataContainer().set(attachmentKey, PersistentDataType.STRING, a.id());
        item.setItemMeta(meta);
        return item;
    }

    /** "-25 % recoil", "+1 tick to the sights" ... of one attachment. */
    static List<String> statLines(AttachmentType a) {
        List<String> out = new ArrayList<>();
        String[][] keys = {{"recoil", "recoil"}, {"h-recoil", "side recoil"}, {"spread", "spread"}, {"sway", "sway"}, {"volume", "loudness"}};
        for (String[] k : keys) { double v = a.stat(k[0], 0); if (Math.abs(v) > 1e-9) out.add((v > 0 ? "+" : "-") + Math.round(Math.abs(v) * 100) + " % " + k[1]); }
        double at = a.stat("aim-ticks", 0); if (Math.abs(at) > 1e-9) out.add((at < 0 ? "faster" : "slower") + " onto the sights (" + (at > 0 ? "+" : "") + Math.round(at) + " ticks)");
        if (!a.statBool("flash", true)) out.add("no muzzle flash");
        String sf = a.statString("sound-suffix", ""); if (sf != null && !sf.isEmpty()) out.add("changes the shot sound");
        return out;
    }

    // ---- 0.40: per-weapon slot policy, default (stock) attachments, calibers

    /** The slots shown in the menu, in order. */
    public static final List<WeaponBallisticsOriginSolver.Role> SLOT_ORDER = List.of(
        WeaponBallisticsOriginSolver.Role.MOUNT_BARREL, WeaponBallisticsOriginSolver.Role.MOUNT_GRIP, WeaponBallisticsOriginSolver.Role.MOUNT_SIGHT,
        WeaponBallisticsOriginSolver.Role.MOUNT_STOCK, WeaponBallisticsOriginSolver.Role.MOUNT_SIDE, WeaponBallisticsOriginSolver.Role.MOUNT_MAGAZINE);

    public ConfigurationSection gunSection(GunType gun) { return gun == null ? null : gunCfg.get(gun.id()); }

    /** Is this slot enabled on this gun? guns.yml {@code allowed-slots:} (a whitelist; names as in attachments.yml) and
     *  {@code blocked-slots:} (a blacklist). Without a whitelist the five rail slots barrel, grip, sight, stock and side are on and
     *  AMMO_CONVERSION is off - a gun takes a caliber kit only when it lists it. */
    public boolean slotAllowed(GunType gun, WeaponBallisticsOriginSolver.Role slot) {
        if (gun == null || slot == null || !slot.mount() || gun.isFlashlight()) return false;
        return allowedBy(gunCfg.get(gun.id()), slot);
    }
    /** The slot policy of one guns.yml section (null = no keys): blocked-slots first, then the allowed-slots whitelist, else the five rail slots. */
    static boolean allowedBy(ConfigurationSection c, WeaponBallisticsOriginSolver.Role slot) {
        if (slot == null || !slot.mount()) return false;
        if (c != null) {
            for (String b : c.getStringList("blocked-slots")) if (WeaponBallisticsOriginSolver.Role.mountOf(b) == slot) return false;
            List<String> allow = c.getStringList("allowed-slots");
            if (!allow.isEmpty()) { for (String a : allow) if (WeaponBallisticsOriginSolver.Role.mountOf(a) == slot) return true; return false; }
        }
        return slot != WeaponBallisticsOriginSolver.Role.MOUNT_MAGAZINE;
    }

    /** May this attachment sit on this gun: its slot is enabled, the gun is in its fits list. */
    public boolean canMount(GunType gun, AttachmentType a) { return a != null && gun != null && a.fits(gun) && slotAllowed(gun, a.slot()); }

    /** The gun's stock part for a slot (guns.yml {@code default-attachments: {sight: default_ar_iron_sights}}), or null. */
    public AttachmentType defaultAttachment(GunType gun, WeaponBallisticsOriginSolver.Role slot) {
        ConfigurationSection c = gun == null ? null : gunCfg.get(gun.id());
        ConfigurationSection d = c == null ? null : c.getConfigurationSection("default-attachments");
        if (d == null || slot == null) return null;
        for (String k : d.getKeys(false)) {
            if (WeaponBallisticsOriginSolver.Role.mountOf(k) != slot) continue;
            AttachmentType a = attachment(d.getString(k));
            return a != null && a.slot() == slot && slotAllowed(gun, slot) ? a : null;
        }
        return null;
    }
    /** Does removing an attachment fall back to the gun's default part (guns.yml {@code revert-to-default-on-remove}, default true)? */
    public boolean revertsToDefault(GunType gun) { ConfigurationSection c = gun == null ? null : gunCfg.get(gun.id()); return c == null || c.getBoolean("revert-to-default-on-remove", true); }

    /** Fill every empty enabled slot that has a default part, once per item (PDC att_init). True when the item changed. */
    public boolean ensureDefaults(ItemStack gun, GunType type) {
        if (gun == null || type == null || type.isFlashlight() || !gun.hasItemMeta()) return false;
        NamespacedKey init = new NamespacedKey(plugin, "att_init");
        ItemMeta meta = gun.getItemMeta();
        var pdc = meta.getPersistentDataContainer();
        if (pdc.has(init, PersistentDataType.BYTE)) return false;
        for (WeaponBallisticsOriginSolver.Role r : SLOT_ORDER) {
            NamespacedKey k = new NamespacedKey(plugin, "att_" + r.slot());
            if (pdc.has(k, PersistentDataType.STRING)) continue;
            AttachmentType d = defaultAttachment(type, r);
            if (d != null) pdc.set(k, PersistentDataType.STRING, d.id());
        }
        pdc.set(init, PersistentDataType.BYTE, (byte) 1);
        gun.setItemMeta(meta);
        return true;
    }

    /** The rail flashlight mounted in this gun's SIDE slot, or null. */
    public AttachmentType sideLight(ItemStack gun) {
        AttachmentType a = gun == null ? null : mounted(gun).get(WeaponBallisticsOriginSolver.Role.MOUNT_SIDE);
        return a != null && a.isLight() ? a : null;
    }
    /** The caliber kit on this gun, or null (then the gun's own mag: / ammo: apply). */
    public AttachmentType caliberKit(ItemStack gun) {
        AttachmentType a = mounted(gun).get(WeaponBallisticsOriginSolver.Role.MOUNT_MAGAZINE);
        return a != null && a.isCaliber() ? a : null;
    }
    /** Magazine ids this gun accepts right now: the caliber kit's, else guns.yml mag:. */
    public List<String> acceptedMags(GunType gun, ItemStack item) {
        AttachmentType k = caliberKit(item);
        List<String> out = new ArrayList<>();
        if (k != null && !k.caliberMags().isEmpty()) return k.caliberMags();
        for (String s : gun.magId().split(",")) if (!s.isBlank()) out.add(s.trim().toLowerCase());
        return out;
    }
    /** The loose round type a pump / tube gun loads right now. */
    public String acceptedAmmo(GunType gun, ItemStack item) {
        AttachmentType k = caliberKit(item);
        return k != null && !k.caliberAmmo().isEmpty() ? k.caliberAmmo() : gun.ammoId();
    }
    /** The round the next shot is: the loaded magazine type's ammo (a caliber kit's mag or the gun's), or the pump ammo. */
    public String shotAmmo(GunType gun, ItemStack item) {
        if (!gun.usesMag() && caliberKit(item) == null) return gun.ammoId();
        if (!gun.usesMag() || gun.pumpAction()) return acceptedAmmo(gun, item);
        String mt = item != null && item.hasItemMeta() ? item.getItemMeta().getPersistentDataContainer().get(new NamespacedKey(plugin, "magtype"), PersistentDataType.STRING) : null;
        MagType m = mt == null ? null : mag(mt);
        if (m == null) { List<String> acc = acceptedMags(gun, item); m = acc.isEmpty() ? null : mag(acc.get(0)); }
        return m == null ? "" : m.ammoId();
    }

    /** The attachments mounted on this gun item, by slot (PDC att_<slot> = attachment id). */
    public Map<WeaponBallisticsOriginSolver.Role, AttachmentType> mounted(ItemStack gun) {
        Map<WeaponBallisticsOriginSolver.Role, AttachmentType> out = new LinkedHashMap<>();
        if (gun == null || !gun.hasItemMeta()) return out;
        var pdc = gun.getItemMeta().getPersistentDataContainer();
        GunType type = gunOf(gun);
        for (WeaponBallisticsOriginSolver.Role r : WeaponBallisticsOriginSolver.Role.values()) {
            if (!r.mount()) continue;
            if (type != null && !slotAllowed(type, r)) continue;   // 0.40: a part left in a slot the weapon no longer supports does nothing
            AttachmentType a = attachment(pdc.get(new NamespacedKey(plugin, "att_" + r.slot()), PersistentDataType.STRING));
            if (a != null) out.put(r, a);
        }
        return out;
    }
    /** Mount (or with null: clear) a slot on this gun item. Backend rule (0.40): an attachment goes on only when its slot is
     *  enabled for the gun ({@code allowed-slots}) and the gun is in its {@code fits} list; false = refused, nothing changed. */
    public boolean setMounted(ItemStack gun, WeaponBallisticsOriginSolver.Role slot, AttachmentType a) {
        ItemMeta meta = gun.getItemMeta();
        if (meta == null || slot == null || !slot.mount()) return false;
        GunType type = gunOf(gun);
        if (a != null && (a.slot() != slot || !canMount(type, a))) return false;
        if (a == null && !slotAllowed(type, slot)) return false;
        NamespacedKey k = new NamespacedKey(plugin, "att_" + slot.slot());
        if (a == null) meta.getPersistentDataContainer().remove(k); else meta.getPersistentDataContainer().set(k, PersistentDataType.STRING, a.id());
        gun.setItemMeta(meta);
        return true;
    }
    /** A short stamp of what is mounted (the rig re-attaches when it changes). */
    public String mountStamp(ItemStack gun) {
        StringBuilder sb = new StringBuilder();
        for (var e : mounted(gun).entrySet()) sb.append(e.getKey().slot()).append('=').append(e.getValue().id()).append(';');
        return sb.toString();
    }
    public AttachmentType.Loadout loadout(ItemStack gun) {
        Map<WeaponBallisticsOriginSolver.Role, AttachmentType> m = mounted(gun);
        return m.isEmpty() ? AttachmentType.Loadout.NONE : AttachmentType.Loadout.of(m.values());
    }

    public HelmetType helmet(String id) { return id == null ? null : helmets.get(id.toLowerCase()); }
    public List<String> helmetIds() { return new ArrayList<>(helmets.keySet()); }
    public java.util.Collection<HelmetType> helmets() { return Collections.unmodifiableCollection(helmets.values()); }
    public HelmetType helmetOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return helmet(it.getItemMeta().getPersistentDataContainer().get(helmetKey, PersistentDataType.STRING));
    }

    /** A helmet (0.38): the plain base item with the helmet model, made wearable in the head slot by the equippable
     *  component (no armour texture, so the client draws the item model on the head); durability = hits. */
    public ItemStack buildHelmet(HelmetType h) {
        ItemStack item = new ItemStack(base());
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name(h.name()));
        meta.lore(List.of(
            Component.text(h.bulletproof() ? "Stops head shots of class " + trim(h.ballisticClass()) + " and below" : "Not bulletproof - " + Math.round(h.protection() * 100) + "% less melee / fall damage", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
            Component.text(h.shots() + " points before it breaks", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        setModel(meta, h.model());
        meta.setMaxStackSize(1);
        meta.getPersistentDataContainer().set(helmetKey, PersistentDataType.STRING, h.id());
        meta.getPersistentDataContainer().set(uidKey, PersistentDataType.STRING, UUID.randomUUID().toString());
        if (meta instanceof Damageable d) { d.setMaxDamage(h.shots()); d.setDamage(0); }
        item.setItemMeta(meta);
        ItemStack eq = component(item, "minecraft:equippable={slot:\"head\",swappable:true,dispensable:true,equip_sound:\"minecraft:item.armor.equip_iron\"}", false);
        return eq != null ? eq : item;
    }

    /** "Damage  ███████░░░ 7.0" - value is a 0..1 fraction of the configured maximum. */
    private static Component stat(String label, double frac, NamedTextColor color) {
        double v = Math.max(0, Math.min(10, Math.round(frac * 100) / 10.0));
        int filled = (int) Math.round(v);
        String bar = "█".repeat(filled) + "░".repeat(10 - filled);
        String padded = (label + "          ").substring(0, 10);
        return Component.text(padded, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)
            .append(Component.text(bar + " ", color))
            .append(Component.text(String.format(java.util.Locale.ROOT, "%.1f", v), NamedTextColor.WHITE));
    }

    private static String trim(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d); }

    public ArmorType vestOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return vest(it.getItemMeta().getPersistentDataContainer().get(vestKey, PersistentDataType.STRING));
    }

    /** [frames, frameTicks] of a model's clip ("fire", "reload", "equip", "pump"), or null if none generated. */
    public int[] anim(String model, String clip) {
        Map<String, int[]> c = anims.get(model);
        if (c == null) return null;
        int[] a = c.get(clip);
        return a == null || a[0] <= 0 ? null : a;
    }

    private static List<int[]> pixels(String joined) {
        List<int[]> out = new ArrayList<>();
        if (joined == null || joined.isEmpty()) return out;
        for (String p : joined.split(";")) {
            String[] uv = p.split(",");
            if (uv.length == 2) try { out.add(new int[]{ Integer.parseInt(uv[0].trim()), Integer.parseInt(uv[1].trim()) }); } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    public GrenadeType grenade(String id) { return id == null ? null : grenades.get(id.toLowerCase()); }
    public List<String> grenadeIds() { return new ArrayList<>(grenades.keySet()); }
    public java.util.Collection<GrenadeType> grenades() { return Collections.unmodifiableCollection(grenades.values()); }

    public ItemStack buildGrenade(GrenadeType g, int amount) {
        ItemStack item = new ItemStack(base(), Math.max(1, Math.min(16, amount)));
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name(g.name()));
        meta.lore(List.of(
            Component.text("Left-click: pull the pin and throw" + (g.cook() ? " (" + trim(g.fuse()) + " s fuse)" : ""), NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
        setModel(meta, g.model());
        meta.setMaxStackSize(16);
        meta.getPersistentDataContainer().set(grenadeKey, PersistentDataType.STRING, g.id());
        item.setItemMeta(meta);
        return item;
    }

    public GrenadeType grenadeOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return grenade(it.getItemMeta().getPersistentDataContainer().get(grenadeKey, PersistentDataType.STRING));
    }

    /** "tick:firearms:sound" entries of a clip, or an empty list. */
    public List<String> animSounds(String model, String clip) {
        Map<String, List<String>> m = animSounds.get(model);
        if (m == null) return List.of();
        return m.getOrDefault(clip, List.of());
    }

    /** Is this gun AUTO? fire-mode "auto" = always; "semi,auto" / "auto,semi" = switchable, AUTO unless the item was
     *  switched to semi with /firearms mode (right-click aims since 0.19, so it no longer toggles the mode - which
     *  silently turned every "semi,auto" rifle into a semi gun in 0.19-0.25). */
    public boolean isAuto(ItemStack it, GunType gun) {
        if (!gun.switchable()) return gun.auto();
        if (it != null && it.hasItemMeta()) {
            String m = it.getItemMeta().getPersistentDataContainer().get(modeKey, PersistentDataType.STRING);
            if (m != null) return m.equals("auto");
        }
        return true;
    }

    /** Toggle a switchable gun item between auto and semi. Returns the new mode, or null when the gun has one mode only. */
    public String toggleMode(ItemStack it, GunType gun) {
        if (!gun.switchable() || it == null || !it.hasItemMeta()) return null;
        boolean nowAuto = isAuto(it, gun);
        ItemMeta meta = it.getItemMeta();
        meta.getPersistentDataContainer().set(modeKey, PersistentDataType.STRING, nowAuto ? "semi" : "auto");
        it.setItemMeta(meta);
        return nowAuto ? "semi" : "auto";
    }

    /** The variants of a clip baked for this model (reload, reload_2 ...), with their names and lengths. */
    public List<VariantPicker.Variant> variants(String model, String clip) {
        Map<String, int[]> c = anims.get(model);
        List<VariantPicker.Variant> out = new ArrayList<>();
        if (c == null) return out;
        Map<String, String> names = clipNames.getOrDefault(model, Map.of());
        for (var e : c.entrySet()) {
            String k = e.getKey();
            if (!(k.equals(clip) || k.matches(java.util.regex.Pattern.quote(clip) + "_\\d+")) || e.getValue()[0] <= 0) continue;
            out.add(new VariantPicker.Variant(k, names.getOrDefault(k, k), e.getValue()[0] * e.getValue()[1]));
        }
        return out;
    }

    /** The clip variant to play now: by the magazine (empty / full-tactical keywords) and the player's health
     *  (full health = the shortest, low health = the longest); the clip itself when it has no variants. */
    public String pickVariant(String model, String clip, boolean magazineEmpty, double health) {
        VariantPicker.Variant v = VariantPicker.pick(variants(model, clip), magazineEmpty, health);
        return v == null ? clip : v.key();
    }

    /** Is this model's first person drawn by the display rig (anim.mode: display) rather than item frames? */
    public boolean displayMode(String model) { return displayModels.contains(model); }

    /** Total length of a baked clip in ticks, or -1. */
    public int clipTicks(String model, String clip) {
        int[] a = anim(model, clip);
        if (a == null) return -1;
        Integer len = clipLengths.getOrDefault(model, Map.of()).get(clip);
        return len != null && len > 0 ? len : a[0] * a[1];
    }

    /** The tick each frame of a clip starts at (frame 1 at index 0), or null for evenly spaced frames (older index). */
    public int[] frameStarts(String model, String clip) {
        int[] a = frameStarts.getOrDefault(model, Map.of()).get(clip);
        int[] n = anim(model, clip);
        return a != null && n != null && a.length == n[0] ? a : null;
    }

    private final java.util.Set<String> soundEvents = new java.util.HashSet<>();
    /** Does the pack have this sound event ("firearms:x" or "x")? Files under models/ and the variants the pack rendered. */
    public boolean hasSound(String id) {
        if (id == null || id.isEmpty()) return false;
        return soundEvents.contains(id.startsWith("firearms:") ? id : "firearms:" + id);
    }

    /** A sound dropped next to the model: models/sounds/<model>_<suffix>.ogg -> "firearms:<model>_<suffix>", or null. */
    public String modelSound(String model, String suffix) {
        File f = new File(new File(new File(plugin.getDataFolder(), "models"), "sounds"), model + "_" + suffix + ".ogg");
        return f.exists() ? "firearms:" + model + "_" + suffix : null;
    }

    /** Every clip key the pack baked for a model (fire, reload, reload_2, aim ...). */
    public List<String> clipKeys(String model) { Map<String, int[]> c = anims.get(model); return c == null ? List.of() : new ArrayList<>(c.keySet()); }

    /** model -> the casing compiled out of the weapon .bbmodel itself ("<model>__casing", anim-index.yml casing-model), 0.37. */
    private final Map<String, String> casingFromModel = new HashMap<>();

    /** The casing model a gun ejects: the brass modelled inside the weapon .bbmodel (0.37, casings.from-model), else
     *  models/<gunmodel>_casing.bbmodel if that file exists, else guns.yml casing: (default "casing"), or null for "none". */
    public String casingModel(GunType g) {
        if (g.casing() != null && g.casing().equalsIgnoreCase("none")) return null;
        String fromModel = casingFromModel.get(g.model());
        if (fromModel != null && plugin.getConfig().getBoolean("casings.from-model", true)) return fromModel;
        File own = new File(new File(plugin.getDataFolder(), "models"), g.model() + "_casing.bbmodel");
        if (own.exists()) return g.model() + "_casing";
        String c = g.casing();
        if (c == null || c.isEmpty() || c.equalsIgnoreCase("none")) return null;
        return c;
    }

    /** An item showing any model in the pack by its custom_model_data string, e.g. a standalone "vfx/blood_splatter"
     *  (models/vfx/blood_splatter.bbmodel) - for item displays. */
    public ItemStack modelItem(String model) {
        ItemStack item = new ItemStack(base());
        ItemMeta meta = item.getItemMeta();
        setModel(meta, model);
        item.setItemMeta(meta);
        return item;
    }

    public ItemStack buildCasing(String model) {
        ItemStack item = new ItemStack(base());
        ItemMeta meta = item.getItemMeta();
        setModel(meta, model == null || model.isEmpty() ? "casing" : model);
        item.setItemMeta(meta);
        return item;
    }

    /** Does this gun get first-person arms (guns.yml arms.enabled, else config arms.enabled)? */
    public boolean armsEnabled(GunType g) {
        if (g.arms() != null && g.arms().contains("enabled")) return g.arms().getBoolean("enabled");
        return plugin.getConfig().getBoolean("arms.enabled", false);
    }
    public boolean leftArm(GunType g) {
        if (g.arms() != null && g.arms().contains("left.enabled")) return g.arms().getBoolean("left.enabled");
        return plugin.getConfig().getBoolean("arms.left.enabled", false);   // arms are OFF by default since 0.7: model hands in the .bbmodel
    }

    /** Write the holder's skin pixel colours into the gun's custom_model_data.colors (the arms' tints). */
    public boolean applySkin(ItemStack gun, GunType type, org.bukkit.entity.Player holder) {
        boolean slim = ArmSkin.slim(holder);
        List<int[]> order = skinClassic.get(type.model());
        List<org.bukkit.Color> colors;
        if (order != null) {                                     // hands modelled in the .bbmodel
            List<int[]> use = slim && skinSlim.get(type.model()) != null && !skinSlim.get(type.model()).isEmpty() ? skinSlim.get(type.model()) : order;
            colors = ArmSkin.colorsFor(holder.getUniqueId(), use);
        } else if (armsEnabled(type)) {                          // the old generated arms
            colors = ArmSkin.colors(holder.getUniqueId(), leftArm(type));
        } else return false;
        if (colors == null) return false;
        // 0.37: every skin colour carries the shader's hand marker in its low bits (CoreShaders.markHandColor) - the only
        // way the pack's item shader can tell the rig's hands from a tinted item next to the camera (their alpha is forced
        // opaque by the client, so the rig's alpha marker cannot be used); at most 7/255 off the real colour
        if (plugin.getConfig().getBoolean("pack.viewmodel-shader", true)) {
            List<org.bukkit.Color> marked = new ArrayList<>(colors.size());
            for (org.bukkit.Color c : colors) marked.add(org.bukkit.Color.fromRGB(CoreShaders.markHandColor(c.asRGB())));
            colors = marked;
        }
        ItemMeta meta = gun.getItemMeta();
        if (meta == null) return false;
        NamespacedKey skinOf = new NamespacedKey(plugin, "skin_of");
        String stamp = holder.getUniqueId() + ":" + (slim ? 1 : 0) + ":" + colors.size() + (plugin.getConfig().getBoolean("pack.viewmodel-shader", true) ? ":m" : "");
        if (stamp.equals(meta.getPersistentDataContainer().get(skinOf, PersistentDataType.STRING))) return false;
        var cmd = meta.getCustomModelDataComponent();
        cmd.setColors(colors);
        cmd.setFlags(List.of(slim));                             // flag 0 = slim -> the pack shows the slim hands
        meta.setCustomModelDataComponent(cmd);
        meta.getPersistentDataContainer().set(skinOf, PersistentDataType.STRING, stamp);
        gun.setItemMeta(meta);
        return true;
    }

    // ------------------------------------------------------------------ items

    public Material base() {
        try { return Material.valueOf(plugin.getConfig().getString("item-base", "BRICK").toUpperCase()); }
        catch (IllegalArgumentException e) { return Material.BRICK; }
    }

    private static Component name(String legacy) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(legacy).decoration(TextDecoration.ITALIC, false);
    }

    /** The vanilla item guns are built on: a CROSSBOW (kept charged, so the third-person pose is the aiming arms). */
    public Material gunBase() {
        try { return Material.valueOf(plugin.getConfig().getString("gun-item", "CROSSBOW").toUpperCase()); }
        catch (IllegalArgumentException e) { return Material.CROSSBOW; }
    }

    public ItemStack buildGun(GunType gun) {
        ItemStack item = new ItemStack(gunBase());
        ItemMeta meta = item.getItemMeta();
        if (meta instanceof org.bukkit.inventory.meta.CrossbowMeta cb) cb.addChargedProjectile(new ItemStack(Material.ARROW));   // "charged" = aiming pose
        meta.displayName(name(gun.name()));
        List<Component> lore = new ArrayList<>();
        if (gun.isFlashlight()) {
            lore.add(Component.text("Left-click: light on / off", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
            lore.add(Component.text("F = inspect", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false));
            meta.lore(lore);
            setModel(meta, gun.model());
            var pd = meta.getPersistentDataContainer();
            pd.set(gunKey, PersistentDataType.STRING, gun.id());
            pd.set(uidKey, PersistentDataType.STRING, UUID.randomUUID().toString());
            item.setItemMeta(meta);
            return components(item);
        }
        lore.add(Component.text(gun.auto() ? "AUTO - hold left-click" : "SEMI - one shot per click", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        lore.add(Component.text(gun.usesMag() ? "Magazine: " + gun.magId() : "Loads " + gun.ammoId() + " one by one", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false));
        // Stat sheet on a 0-10 scale (10 = the configured maximum, config stats.max.*), so guns are comparable at a glance.
        ConfigurationSection mx = plugin.getConfig().getConfigurationSection("stats.max");
        double mDmg = mx == null ? 20 : mx.getDouble("damage", 20), mRate = mx == null ? 15 : mx.getDouble("fire-rate", 15), mRec = mx == null ? 8 : mx.getDouble("recoil", 8),
               mSpread = mx == null ? 6 : mx.getDouble("spread", 6), mRange = mx == null ? 160 : mx.getDouble("range", 160), mKb = mx == null ? 0.4 : mx.getDouble("knockback", 0.4);
        lore.add(stat("Damage", gun.damage() * gun.pellets() / mDmg, NamedTextColor.RED));
        lore.add(stat("Fire rate", gun.fireRate() / mRate, NamedTextColor.GOLD));
        lore.add(stat("Accuracy", 1 - Math.min(1, gun.accuracy() / mSpread), NamedTextColor.GREEN));
        lore.add(stat("Recoil", gun.recoil() / mRec, NamedTextColor.LIGHT_PURPLE));
        lore.add(stat("Knockback", gun.knockback() / mKb, NamedTextColor.YELLOW));
        lore.add(stat("Range", gun.range() / mRange, NamedTextColor.AQUA));
        lore.add(Component.text("F = reload", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false));
        meta.lore(lore);
        setModel(meta, gun.model());
        var pdc = meta.getPersistentDataContainer();
        pdc.set(gunKey, PersistentDataType.STRING, gun.id());
        // A fresh gun comes loaded with its FIRST accepted magazine type; capacity = that magazine's.
        int cap = gun.magazine();
        if (gun.usesMag()) for (String s : gun.magId().split(",")) {
            MagType mt = mag(s.trim());
            if (mt != null) { cap = mt.capacity(); pdc.set(new NamespacedKey(plugin, "magtype"), PersistentDataType.STRING, mt.id()); break; }
        }
        pdc.set(new NamespacedKey(plugin, "cap"), PersistentDataType.INTEGER, cap);
        pdc.set(uidKey, PersistentDataType.STRING, UUID.randomUUID().toString());   // guns never stack
        item.setItemMeta(meta);
        ensureDefaults(item, gun);   // 0.40: the stock parts (guns.yml default-attachments) sit on a fresh gun
        setRounds(item, cap, cap);
        return components(item);
    }

    /** 0.40: a gun is a CHARGED crossbow for its third-person pose (both arms raised). Anything that discharges it - a cancelled
     *  vanilla shot, an item rebuild, a plugin that copied the stack without its charge - leaves arms hanging and the item
     *  dangling, so every path that can lose the charge re-asserts it here. True when the stack was repaired. */
    public boolean ensureCharged(ItemStack item) {
        if (item == null || item.getType() != Material.CROSSBOW || !item.hasItemMeta()) return false;
        if (!(item.getItemMeta() instanceof org.bukkit.inventory.meta.CrossbowMeta cb) || cb.hasChargedProjectiles()) return false;
        if (gunOf(item) == null) return false;
        cb.addChargedProjectile(new ItemStack(Material.ARROW));
        item.setItemMeta(cb);
        return true;
    }

    public ItemStack buildMag(MagType mag, int rounds) {
        ItemStack item = new ItemStack(base());
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name(mag.name()));
        setModel(meta, mag.model());
        var pdc = meta.getPersistentDataContainer();
        pdc.set(magKey, PersistentDataType.STRING, mag.id());
        item.setItemMeta(meta);
        setRounds(item, Math.max(0, Math.min(mag.capacity(), rounds)), mag.capacity());
        return item;
    }

    public ItemStack buildAmmo(AmmoType a, int amount) {
        ItemStack item = new ItemStack(base(), Math.max(1, Math.min(99, amount)));
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name(a.name()));
        setModel(meta, a.model());
        meta.setMaxStackSize(a.stack());
        meta.getPersistentDataContainer().set(ammoKey, PersistentDataType.STRING, a.id());
        item.setItemMeta(meta);
        return item;
    }

    public ItemStack buildCrater() { return buildDecal(plugin.getConfig().getString("craters.model", "crater")); }

    public ItemStack buildDecal(String model) {
        ItemStack item = new ItemStack(base());
        ItemMeta meta = item.getItemMeta();
        setModel(meta, model);
        meta.getPersistentDataContainer().set(craterKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    /** A gun built on the old base item (brick): rebuild it on the current gun item, keeping its state. */
    public ItemStack migrateGun(ItemStack old, GunType gun) {
        if (old == null || old.getType() == gunBase()) return null;
        ItemStack fresh = buildGun(gun);
        var from = old.getItemMeta().getPersistentDataContainer();
        ItemMeta meta = fresh.getItemMeta();
        var to = meta.getPersistentDataContainer();
        for (String k : new String[]{"cap", "magtype", "mode", "uid"}) {
            NamespacedKey key = new NamespacedKey(plugin, k);
            if (from.has(key, PersistentDataType.STRING)) to.set(key, PersistentDataType.STRING, from.get(key, PersistentDataType.STRING));
            else if (from.has(key, PersistentDataType.INTEGER)) to.set(key, PersistentDataType.INTEGER, from.get(key, PersistentDataType.INTEGER));
        }
        fresh.setItemMeta(meta);
        int cap = to.getOrDefault(new NamespacedKey(plugin, "cap"), PersistentDataType.INTEGER, gun.magazine());
        setRounds(fresh, rounds(old), cap);
        return fresh;
    }

    public GunType gunOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return gun(it.getItemMeta().getPersistentDataContainer().get(gunKey, PersistentDataType.STRING));
    }
    public MagType magOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return mag(it.getItemMeta().getPersistentDataContainer().get(magKey, PersistentDataType.STRING));
    }
    public AmmoType ammoOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return ammo(it.getItemMeta().getPersistentDataContainer().get(ammoKey, PersistentDataType.STRING));
    }

    public int rounds(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return 0;
        return it.getItemMeta().getPersistentDataContainer().getOrDefault(roundsKey, PersistentDataType.INTEGER, 0);
    }

    /** Store the round count and mirror it on the item's durability bar (full = no bar). */
    public void setRounds(ItemStack it, int rounds, int capacity) {
        ItemMeta meta = it.getItemMeta();
        if (meta == null) return;
        rounds = Math.max(0, Math.min(capacity, rounds));
        meta.getPersistentDataContainer().set(roundsKey, PersistentDataType.INTEGER, rounds);
        if (meta instanceof Damageable d) {
            d.setMaxDamage(capacity + 1);          // +1 so an empty gun never reaches "broken"
            d.setDamage(capacity - rounds);
        }
        it.setItemMeta(meta);
    }

    /** Set the item's base custom_model_data string (index 0). */
    public void setModel(ItemMeta meta, String model) {
        var cmd = meta.getCustomModelDataComponent();
        List<String> strings = new ArrayList<>(cmd.getStrings());
        if (strings.isEmpty()) strings.add(model); else strings.set(0, model);
        cmd.setStrings(strings);
        meta.setCustomModelDataComponent(cmd);
    }

    public void setModel(ItemStack it, String model) {
        ItemMeta meta = it.getItemMeta();
        if (meta == null) return;
        setModel(meta, model);
        it.setItemMeta(meta);
    }

    public String model(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return "";
        List<String> s = it.getItemMeta().getCustomModelDataComponent().getStrings();
        return s.isEmpty() ? "" : s.get(0);
    }

    // ------------------------------------------------------------------ item components

    /** Bake the vanilla components a gun needs: the attack swing stretched to invisibility (so the arm never
     *  visibly punches - 26.2 swing_animation, 26.3+ attack_animation) and can_break on every block, so an
     *  ADVENTURE player's client is allowed to "mine" the hold-detect barrier (nothing can actually break). */
    ItemStack components(ItemStack item) {
        String swing = "={type:\"whack\",duration:2147483647}";
        ItemStack sw = component(item, "minecraft:swing_animation" + swing, true);     // 26.2 name (quiet if missing)
        if (sw == null) sw = component(item, "minecraft:attack_animation" + swing, false); // 26.3+ name
        if (sw != null) { item = sw; swingOk = true; }
        ItemStack cb = component(item, "minecraft:can_break=[{}]", true);
        if (cb == null) cb = component(item, "minecraft:can_break={predicates:[{}]}", false);
        if (cb != null) {
            item = cb;
            canBreakOk = true;
            ItemStack td = component(item, "minecraft:tooltip_display={hidden_components:[\"minecraft:can_break\"]}", false);
            if (td != null) item = td;
        }
        return item;
    }

    /** Apply one item component through the vanilla item-string parser; null if this server rejects it.
     *  NOTE: Paper prepends the item id itself - pass ONLY the "[component]" part. */
    /** Apply one component ("minecraft:dyed_color=123") to a copy of the item; null when the server rejects it. */
    static ItemStack withComponent(ItemStack item, String component) { ItemStack r = component(item, component, true); return r == null ? item : r; }

    private static ItemStack component(ItemStack item, String component, boolean quiet) {
        try {
            return Bukkit.getUnsafe().modifyItemStack(item, "[" + component + "]");
        } catch (Throwable t) {
            if (!quiet && componentWarned.add(component))
                Bukkit.getLogger().warning("[Firearms] component rejected by this server: " + component);
            return null;
        }
    }

    static void resetComponentProbe() { componentWarned.clear(); canBreakOk = false; swingOk = false; }
}
