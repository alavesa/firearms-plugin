package fi.alavesa.firearms;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * .bbmodel -> resource pack. Drop Blockbench files into plugins/Firearms/models/ named after the gun / mag /
 * ammo model (guns.yml `model:`), run /firearms pack, and a complete pack zip is written:
 *   - geometry + embedded textures become a Java item model per file;
 *   - EVERY Blockbench animation is baked into single frames automatically (no hand-made frames): bone
 *     rotation/position keyframes are sampled every `anim.frame-ticks` ticks, the root bone's motion goes
 *     into the first-person display transform (exact), child bones are baked into the cubes (Java cubes can
 *     only rotate on one axis in 22.5 steps, so those are snapped);
 *   - animation names decide the clip: fire/shoot, reload, equip/draw, pump/rack;
 *   - the custom_model_data select for the base item, pack.mcmeta, placeholders for anything without a file,
 *     and models/anim-index.yml so the plugin knows each clip's frame count.
 */
public final class PackGenerator {

    public record Result(int models, int frames, int placeholders, List<String> warnings, File zip, long bytes, List<String> biggest, long millis, List<String> notes) { }
    private final List<String> notes = new ArrayList<>();
    private final boolean dryRun;
    private final Map<String, Long> bytesPerModel = new LinkedHashMap<>();
    private String currentName;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final String NS = "firearms";

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final List<String> warnings = new ArrayList<>();
    private final Map<String, byte[]> files = new LinkedHashMap<>();       // zip path -> bytes
    private final Map<String, String> cmdToModel = new LinkedHashMap<>();  // custom_model_data -> model path
    private final Map<String, Map<String, int[]>> animIndex = new LinkedHashMap<>();
    private final Map<String, Map<String, List<Integer>>> frameStartIndex = new LinkedHashMap<>();   // model -> clip -> tick each written frame starts at
    private int heldFrames;                                                                             // sampled frames identical to the previous one (not written)
    private final Map<String, Long> quadsPerModel = new LinkedHashMap<>();                               // model -> quads the CLIENT bakes (every distinct part pose bakes its geometry again)
    private int zeroUvFacesDropped, hiddenFacesDropped;
    /** Display mode: model -> its poses (every tick of every clip) for the client-side item_display rig; written to models/poses.bin. */
    private final Map<String, DisplayPoses> displayPoses = new LinkedHashMap<>();
    private final java.util.Set<String> displayGuns = new java.util.HashSet<>();                          // cmd strings whose first-person model is EMPTY (the rig draws the gun)
    private final java.util.Set<String> displayPartCmds = new java.util.HashSet<>();                      // cmd strings of display-rig part geometry ("<model>__g<suffix>"): tint 0 = the rig marker
    private final Map<String, String> casingFromModel = new LinkedHashMap<>();                           // gun model -> "<model>__casing": the brass compiled out of the weapon .bbmodel (0.37)
    private final Map<String, List<Integer>> cmdTints = new LinkedHashMap<>();                           // part geometry cmd -> tint indices (skin hands)

    static final class DisplayPoses {
        final List<String> partCmd = new ArrayList<>(); final List<Integer> partVariant = new ArrayList<>();
        final List<Double> partK = new ArrayList<>(); final List<double[]> partPivot = new ArrayList<>();
        double[] fpRotation = {0, 0, 0}, fpTranslation = {0, 0, 0}, fpScale = {1, 1, 1};   // the gun's first-person display (no crossbow compensation)
        float[][] rest;                                   // part -> 12 floats (3x4 of M in gun px), or null = hidden
        final Map<String, List<float[][]>> clips = new LinkedHashMap<>();   // clip key -> frames (one per tick) -> part -> 12 floats / null
        // 0.37: the .bbmodel's barrel / shell_eject locators in the frame of the rig part that carries them:
        // {part index (-1 = static), qx, qy, qz (part space, px), fx, fy, fz (the locator's forward, part space)}
        final List<String> locatorNames = new ArrayList<>(); final List<Integer> locatorRoles = new ArrayList<>(); final List<double[]> locatorData = new ArrayList<>();
    }
    /** Clip keys the plugin can play; animations mapping to anything else are not baked (anim.bake-unknown: true bakes them anyway). */
    private static final java.util.Set<String> KNOWN_CLIPS = java.util.Set.of("fire", "reload", "equip", "equip_gun", "pump", "inspect", "aim", "unpin", "throw", "walk", "run", "idle");
    /** 0.38: cmd strings whose items-file case carries the rig marker tint (the shield's rig copy). */
    private final java.util.Set<String> rigMarked = new LinkedHashSet<>();
    private final Map<String, Map<String, String>> clipNameIndex = new LinkedHashMap<>();   // model -> clip key -> animation name
    private final Map<String, Map<String, List<String>>> clipSoundIndex = new LinkedHashMap<>();
    private int frames = 0, placeholders = 0, models = 0;
    private final Map<String, String> vestCmdToModel = new LinkedHashMap<>();   // vests live on the armour item
    private final Map<String, String> fpVariant = new LinkedHashMap<>();        // cmd string -> first-person model path (gun + arms)
    private final Map<String, Integer> fpTints = new LinkedHashMap<>();         // cmd string -> number of arm tint indices
    private final Map<String, String> iconOf = new LinkedHashMap<>();           // cmd string -> flat GUI icon model path
    private final Map<String, String> cmdKind = new LinkedHashMap<>();
    private int hiddenSkipped;                                                   // cubes hidden in Blockbench (eye icon) left out
    private int reusedWrappersTotal;                                            // frame parts that reused the rest-pose file
    private final java.util.Set<String> clampNoted = new java.util.HashSet<>();          // cmd string -> gun / mag / ammo / ... (which items file)
    private final Map<String, String[]> handVariant = new LinkedHashMap<>();    // cmd string -> [classic path, slim path] (hands modelled in the .bbmodel)
    private final Map<String, int[]> handTints = new LinkedHashMap<>();         // cmd string -> [classic tint count, slim tint count]
    private final Map<String, String[]> skinOrder = new LinkedHashMap<>();      // model -> ["u,v;u,v;...", slim list]
    /** composite mode: cmd string -> parts per variant (0 plain, 1 classic hands, 2 slim hands); a part = [path, tint list]. */
    private final Map<String, List<List<Object[]>>> compositeParts = new LinkedHashMap<>();
    private final Map<String, List<String>> soundEvents = new LinkedHashMap<>();// sound event -> files
    private GunType currentGun;
    private String currentKind = "gun";                                          // 0.38: what modelInner is converting (gun, shield, attachment ...)
    /** 0.38: attachment model -> its snap frame {x, y, z (px), r00..r22} and barrel tip {x, y, z} (px), for anim-index.yml. */
    private final Map<String, double[]> attachSnapIndex = new LinkedHashMap<>(), attachBarrelIndex = new LinkedHashMap<>();
    /** Animation channel signs relative to the rest pose for the CURRENT file: Blockbench 4.x files keep keyframes in the
     *  Bedrock convention (rotation X,Y and position X inverted vs. the group's rest values); Blockbench 5 files do not. */
    private double[] animRotSign = {1, 1, 1}, animPosSign = {1, 1, 1};
    private final List<String> report = new ArrayList<>();

    /** A resource-location-safe path for a model name. Minecraft rejects the WHOLE items file if any case
     *  points at a path with an upper-case letter, a space or other illegal character - every model then
     *  turns purple/black. The custom_model_data STRING may stay as written; only the path is sanitised. */
    static String path(String name) {
        String p = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_./-]", "_");
        return p.isEmpty() ? "model" : p;
    }

    public PackGenerator(FirearmsPlugin plugin, Registry registry) { this(plugin, registry, false); }

    /** dryRun = analyse only (/firearms check): nothing is written to disk. */
    public PackGenerator(FirearmsPlugin plugin, Registry registry, boolean dryRun) {
        this.plugin = plugin;
        this.registry = registry;
        this.dryRun = dryRun;
    }

    public Result generate() throws IOException {
        long t0 = System.currentTimeMillis();
        File dir = new File(plugin.getDataFolder(), "models");
        dir.mkdirs();
        Set<String> done = new LinkedHashSet<>();
        for (GunType g : registry.guns()) model(dir, g.model(), "gun", done);
        for (MagType m : registry.mags()) model(dir, m.model(), "mag", done);
        for (AmmoType a : registry.ammos()) model(dir, a.model(), "ammo", done);
        model(dir, plugin.getConfig().getString("craters.model", "crater"), "crater", done);
        bloodModels(dir, done);
        for (GrenadeType gt : registry.grenades()) model(dir, gt.model(), "grenade", done);
        Set<String> casingModels = new LinkedHashSet<>();
        for (GunType g : registry.guns()) { String c = registry.casingModel(g); if (c != null) casingModels.add(c); }
        for (String c : casingModels) model(dir, c, "casing", done);
        for (ShieldType sh : registry.shields()) { ShieldPlaceholderModel.ensure(new File(dir, sh.model() + ".bbmodel"), sh, warnings, report); model(dir, sh.model(), "shield", done); }   // 0.38 / 0.41: a rig model
        for (HelmetType hm : registry.helmets()) model(dir, hm.model(), "helmet", done);   // 0.38
        for (AttachmentType at : registry.attachments()) model(dir, at.model(), "attachment", done);   // 0.38
        if (plugin.getConfig().getBoolean("pack.standalone-models", true)) standaloneModels(dir, done);
        rigVariants();
        long tModels = System.currentTimeMillis() - t0;
        currentName = null;   // everything below is shared (items file, textures, sounds) - not one model's size
        files.put("assets/" + NS + "/textures/item/arm_pixel.png", whitePng());
        // Flat GUI icons (Roblox-style label cards) for every gun: models/<model>_icon.png if you drew one, else generated.
        if (plugin.getConfig().getBoolean("icons.enabled", true)) {
            for (GunType g : registry.guns()) icon(dir, g.model(), g.name(), g.id());
            for (GrenadeType gt : registry.grenades()) icon(dir, gt.model(), gt.name(), gt.id());
        }
        // Every .ogg anywhere under models/ (0.33): models/sounds/shot.ogg = firearms:shot as before; in a subfolder the
        // folders become dots - models/sounds/reload/mag_in.ogg = firearms:reload.mag_in, models/vfx/blood_splatter.ogg =
        // firearms:vfx.blood_splatter - so a sound is played by its path, nothing to register.
        List<File> oggs = new ArrayList<>();
        try (var walk = Files.walk(dir.toPath())) { walk.filter(pth -> pth.toString().toLowerCase(Locale.ROOT).endsWith(".ogg") && Files.isRegularFile(pth)).sorted().forEach(pth -> oggs.add(pth.toFile())); }
        for (File ogg : oggs) {
            String rel = dir.toPath().relativize(ogg.toPath()).toString().replace(File.separatorChar, '/');
            rel = rel.substring(0, rel.length() - 4).toLowerCase(Locale.ROOT);
            if (rel.startsWith("sounds/")) rel = rel.substring(7);
            String spath = String.join("/", java.util.Arrays.stream(rel.split("/")).map(x -> x.replaceAll("[^a-z0-9_]", "_")).toList());
            String event = spath.replace('/', '.');
            if (!files.containsKey("assets/" + NS + "/sounds/" + spath + ".ogg")) files.put("assets/" + NS + "/sounds/" + spath + ".ogg", Files.readAllBytes(ogg.toPath()));
            soundEvents.computeIfAbsent(event, x -> new ArrayList<>());
            if (!soundEvents.get(event).contains(spath)) soundEvents.get(event).add(spath);
        }
        reverbVariants(dir, oggs);   // 0.38: <name>_reverb for every gun sound without one (ffmpeg), for Acoustics
        if (!oggs.isEmpty()) report.add("sounds in the pack (use as firearms:<name> in guns.yml, keyframes or code): " + soundEvents.keySet());
        if (!dryRun) {
            YamlConfiguration si = new YamlConfiguration();
            si.set("events", new ArrayList<>(soundEvents.keySet()));
            try { si.save(new File(dir, "sounds-index.yml")); } catch (IOException ex) { warnings.add("could not write models/sounds-index.yml: " + ex.getMessage()); }
        }
        if (!soundEvents.isEmpty()) {
            JsonObject sj = new JsonObject();
            for (var e : soundEvents.entrySet()) {
                JsonObject ev = new JsonObject();
                JsonArray arr = new JsonArray();
                for (String f : e.getValue()) arr.add(NS + ":" + f);
                ev.add("sounds", arr);
                sj.add(e.getKey(), ev);
            }
            put("assets/" + NS + "/sounds.json", GSON.toJson(sj));
        }

        for (ArmorType v : registry.vests()) vest(dir, v, done);
        File customFlash = new File(dir, "muzzle_flash.png");
        files.put("assets/" + NS + "/textures/item/muzzle_flash.png", customFlash.exists() ? Files.readAllBytes(customFlash.toPath()) : flashPng());

        // items/<base>.json (guns, mags, ammo, crater) and items/<armour>.json (vests): model by custom_model_data string.
        // Guns live on the crossbow (charged = aiming pose), everything else on the plain base item.
        Map<String, String> gunMap = new LinkedHashMap<>(), restMap = new LinkedHashMap<>();
        for (var e : cmdToModel.entrySet()) ("gun".equals(cmdKind.get(e.getKey())) ? gunMap : restMap).put(e.getKey(), e.getValue());
        String gunBase = registry.gunBase().getKey().getKey(), plainBase = registry.base().getKey().getKey();
        if (gunBase.equals(plainBase)) itemsFile(plainBase, cmdToModel, true);
        else { itemsFile(gunBase, gunMap, true); itemsFile(plainBase, restMap, false); }
        itemsFile(registry.vestBase().getKey().getKey(), vestCmdToModel, false);
        long tItems = System.currentTimeMillis() - t0 - tModels;
        notes.add("build time: models " + tModels + " ms, items files " + tItems + " ms");
        report.add(0, "Firearms pack report - " + new java.util.Date());
        report.add(1, "custom_model_data string  ->  model path");
        report.add("");
        report.add("files in " + dir.getPath() + ":");
        File[] listing = dir.listFiles();
        if (listing != null) for (File f : listing) report.add("  " + f.getName() + (f.getName().endsWith(".bbmodel") && !f.getName().equals(f.getName().toLowerCase(Locale.ROOT)) ? "   <- NOTE: upper-case letters; the gun's model: must match this name exactly" : ""));
        report.add("");
        report.add("warnings:");
        if (warnings.isEmpty()) report.add("  none"); else for (String w : warnings) report.add("  ! " + w);
        long quads = 0; for (long q : quadsPerModel.values()) quads += q;
        if (quads > 0) {
            StringBuilder sb = new StringBuilder("client memory: the client bakes every distinct part pose separately - " + quads + " quads in all (~" + (quads * 200 / 1048576) + " MB on every client):");
            quadsPerModel.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).forEach(e -> sb.append(' ').append(e.getKey()).append(' ').append(e.getValue() / 1000).append("k"));
            if (zeroUvFacesDropped > 0 || hiddenFacesDropped > 0) sb.append("  (").append(zeroUvFacesDropped).append(" zero-UV and ").append(hiddenFacesDropped).append(" buried faces per geometry left out)");
            report.add(sb.toString());
            long warnAt = plugin.getConfig().getLong("pack.client-quads-warn", 1_500_000L);
            if (quads > warnAt) warnings.add("CLIENT MEMORY: " + quads + " baked quads (~" + (quads * 200 / 1048576) + " MB) - a client with the default 2 GB runs out of memory loading this pack (every gun purple/black or a crash). Cut it with guns.yml skip-animations / hide-groups, anim.fps (inspect 10, reload 15), anim.max-frames: biggest first:" + quadsPerModel.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(3).map(e -> " " + e.getKey() + " " + e.getValue() / 1000 + "k").reduce("", String::concat));
        }
        if (reusedWrappersTotal > 0 || heldFrames > 0) report.add("frames: " + reusedWrappersTotal + " part pose(s) shared between frames (one file per distinct pose), " + heldFrames + " sampled frame(s) identical to the previous one held instead of written");
        for (var fx : FlashPostFx.files().entrySet()) putBytes(fx.getKey(), fx.getValue());   // the flashbang's post effects
        for (var fx : FlashlightPostFx.files(plugin.getConfig().getDouble("flashlight.post.dark", 0.35), plugin.getConfig().getDouble("flashlight.post.warm", 1.0),
            plugin.getConfig().getDouble("flashlight.post.radius", 0.45), plugin.getConfig().getDouble("flashlight.post.soft", 0.55), plugin.getConfig().getDouble("flashlight.post.cone", 0.6)).entrySet()) putBytes(fx.getKey(), fx.getValue());   // 0.38: the flashlight's
        report.add("flashbang: post effects " + NS + ":flash_1.." + FlashPostFx.LEVELS + " (post shader, no core shader)");
        // 0.42: the Shadertoy import: plugins/Firearms/shaders/**.glsl -> post shaders + one post effect per intensity level
        if (plugin.getConfig().getBoolean("shaders.enabled", true)) {
            var lib = plugin.rescanShaders(true);
            int n = 0;
            for (var r : lib.byId.values()) for (var fx : ShadertoyToMinecraftTranslator.files(r, lib.levels).entrySet()) { putBytes(fx.getKey(), fx.getValue()); n++; }
            long okCount = lib.byId.values().stream().filter(ShadertoyToMinecraftTranslator.Result::ok).count();
            if (!lib.byId.isEmpty() || !lib.report.isEmpty()) report.add("shadertoy: " + okCount + " of " + lib.byId.size() + " shader(s) translated into " + n + " pack file(s) (" + lib.levels + " intensity levels each): " + lib.byId.keySet());
            for (String w : lib.report) warnings.add("shader: " + w);
        }
        // 0.36: the viewmodel core shader (depth partition + view-bob removal for the rig) and, for hold.mode: shell, the
        // lines shader that hides the envelope's outline. Both glslang-validated for every define set the client uses.
        boolean vmShader = plugin.getConfig().getBoolean("pack.viewmodel-shader", true);
        boolean shell = "shell".equalsIgnoreCase(plugin.getConfig().getString("hold.mode", "ahead"));
        boolean hideLines = shell && plugin.getConfig().getBoolean("hold.shell-hide-outline", true);
        for (var sh : CoreShaders.files(vmShader, hideLines).entrySet()) putBytes(sh.getKey(), sh.getValue());
        if (vmShader) report.add("viewmodel shader: core/item.vsh - the first-person rig (tint alpha 254; the skin hands by the 0.37 colour marker in their low bits) is drawn in the front 5 % of the depth buffer at its real size, never behind a wall, with the client's view bobbing removed from it; every unmarked vertex (blood, items, blocks) is vanilla (pack.viewmodel-shader)");
        if (hideLines) report.add("hold shell: core/rendertype_lines.vsh - block outlines nearer than 2.6 blocks are not drawn (the envelope's outline)");
        if (plugin.getConfig().getBoolean("hold.hide-block", true) && plugin.trigger() != null && plugin.trigger().multiface()) {
            Material hb = plugin.trigger().holdBlock();
            for (var hf : CoreShaders.holdBlockFiles(hb.getKey().getKey()).entrySet()) putBytes(hf.getKey(), hf.getValue());
            report.add("hold block: " + hb.getKey().getKey() + " has no model and no hit sound in this pack (the trigger envelope) - EVERY " + hb.getKey().getKey() + " on this server is invisible to players with the pack");
        }
        put("pack-report.txt", String.join("\n", report));
        if (!dryRun) try { Files.writeString(new File(plugin.getDataFolder(), "pack-report.txt").toPath(), String.join("\n", report)); } catch (IOException ignored) { }

        JsonObject pack = new JsonObject();
        JsonObject p = new JsonObject();
        p.addProperty("description", "Firearms (generated)");
        // 26.3 = resource format 97. A pack declaring a format below 65 without a supported_formats field is REJECTED by the
        // 26.3 client ("Error reading pack metadata") - the whole pack then fails to apply. So never go below 65 here.
        int min = plugin.getConfig().getInt("pack.min-format", 97), max = plugin.getConfig().getInt("pack.max-format", 999);
        if (min < 65) { report.add("pack.min-format " + min + " raised to 97: formats below 65 are rejected by 26.x clients"); min = 97; }
        if (max < min) max = 999;
        p.addProperty("pack_format", min);
        p.addProperty("min_format", min);
        p.addProperty("max_format", max);
        pack.add("pack", p);
        put("pack.mcmeta", GSON.toJson(pack));
        flashFont();

        // anim-index.yml for the plugin
        YamlConfiguration idx = new YamlConfiguration();
        for (var m : animIndex.entrySet()) for (var c : m.getValue().entrySet()) {
            idx.set(m.getKey() + "." + c.getKey() + ".frames", c.getValue()[0]);
            idx.set(m.getKey() + "." + c.getKey() + ".ticks", c.getValue()[1]);                                   // clip length in ticks
            idx.set(m.getKey() + "." + c.getKey() + ".frame-ticks", Math.max(1, (int) Math.round((double) c.getValue()[1] / Math.max(1, c.getValue()[0]))));
            List<Integer> at = frameStartIndex.getOrDefault(m.getKey(), Map.of()).get(c.getKey());
            if (at != null && !at.isEmpty()) idx.set(m.getKey() + "." + c.getKey() + ".frame-at", at);   // tick each frame starts at (held frames were not written)
            String cn = clipNameIndex.getOrDefault(m.getKey(), Map.of()).get(c.getKey());
            if (cn != null) idx.set(m.getKey() + "." + c.getKey() + ".name", cn);
            Map<String, List<String>> sm = clipSoundIndex.get(m.getKey());
            if (sm != null && sm.containsKey(c.getKey())) idx.set(m.getKey() + "." + c.getKey() + ".sounds", sm.get(c.getKey()));
        }
        for (var e : skinOrder.entrySet()) { idx.set(e.getKey() + ".skin-classic", e.getValue()[0]); idx.set(e.getKey() + ".skin-slim", e.getValue()[1]); }
        for (String g : displayGuns) idx.set(g + ".display", true);
        for (var e : casingFromModel.entrySet()) idx.set(e.getKey() + ".casing-model", e.getValue());
        for (var e : attachSnapIndex.entrySet()) { List<Double> l = new ArrayList<>(); for (double v : e.getValue()) l.add(Math.round(v * 10000) / 10000.0); idx.set(e.getKey() + ".attach", l); }
        for (var e : attachBarrelIndex.entrySet()) { List<Double> l = new ArrayList<>(); for (double v : e.getValue()) l.add(Math.round(v * 10000) / 10000.0); idx.set(e.getKey() + ".attach-barrel", l); }
        List<String> dedup = new ArrayList<>(new LinkedHashSet<>(warnings));   // the same cube is baked per variant
        warnings.clear(); warnings.addAll(dedup);
        File zip = new File(plugin.getDataFolder(), "Firearms-pack.zip");
        long bytes = 0;
        for (byte[] b : files.values()) bytes += b.length;
        List<String> biggest = new ArrayList<>();
        bytesPerModel.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(6)
            .forEach(e -> biggest.add(e.getKey() + " " + (e.getValue() / 1024) + " KB"));
        if (!dryRun) {
            // Write to a temp file and move it into place, so a pack being served/copied is never half-written,
            // and write the animation index ONLY after the zip is complete: an index that is newer than the pack
            // the players have would make clips reference frames that are not in their pack (purple gun while firing).
            File tmp = new File(plugin.getDataFolder(), "Firearms-pack.zip.tmp");
            try (ZipOutputStream out = new ZipOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(tmp), 1 << 20))) {
                for (var e : files.entrySet()) {
                    out.putNextEntry(new ZipEntry(e.getKey()));
                    out.write(e.getValue());
                    out.closeEntry();
                }
            }
            Files.move(tmp.toPath(), zip.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            for (String g : displayGuns) idx.set(g + ".display", true);
            idx.save(new File(dir, "anim-index.yml"));
            writePosesFile(dir);
            notes.add("zip: " + files.size() + " files written in " + (System.currentTimeMillis() - t0 - tModels - tItems) + " ms");
        }
        return new Result(models, frames, placeholders, warnings, zip, bytes, biggest, System.currentTimeMillis() - t0, notes);
    }

    /** The flashbang's white screen: a font whose one glyph (U+E000) is a 1024x512 white bitmap drawn 4x by a title, so it
     *  covers any screen; the title's own fade-out does the fading. No shaders involved. */
    private void flashFont() throws IOException {
        put("assets/" + NS + "/textures/font/flash.png", whitePng(1024, 512));
        JsonObject font = new JsonObject();
        JsonArray providers = new JsonArray();
        JsonObject bmp = new JsonObject();
        bmp.addProperty("type", "bitmap");
        bmp.addProperty("file", NS + ":font/flash.png");
        bmp.addProperty("ascent", 248);
        bmp.addProperty("height", 512);
        JsonArray chars = new JsonArray(); chars.add("\uE000"); bmp.add("chars", chars);
        providers.add(bmp);
        font.add("providers", providers);
        put("assets/" + NS + "/font/flash.json", GSON.toJson(font));
        report.add("flashbang: font " + NS + ":flash (one white glyph shown as a fading title)");
    }

    /** Animated textures (0.29): a texture that is a vertical strip of square frames gets a .png.mcmeta so the client
     *  plays it - frame time and interpolation from Blockbench's texture settings (frame_time, frame_interpolate) when
     *  the texture came from a .bbmodel, or from a `<name>.png.mcmeta` you put next to a loose png (copied as is).
     *  Works for blood splatters, bullet holes and any model texture. */
    private void animatedTexture(File source, byte[] png, String packPath, JsonObject bbTexture) throws IOException {
        File sidecar = source == null ? null : new File(source.getPath() + ".mcmeta");
        if (sidecar != null && sidecar.isFile()) { putBytes(packPath + ".mcmeta", Files.readAllBytes(sidecar.toPath())); report.add("animated texture: " + sidecar.getName() + " copied"); return; }
        BufferedImage img;
        try { img = ImageIO.read(new java.io.ByteArrayInputStream(png)); } catch (Exception e) { return; }
        if (img == null || img.getHeight() <= img.getWidth() || img.getHeight() % img.getWidth() != 0) return;   // not a strip of square frames
        JsonObject anim = new JsonObject();
        int frameTime = bbTexture != null && bbTexture.has("frame_time") ? Math.max(1, (int) num(bbTexture.get("frame_time"), 1)) : 1;
        anim.addProperty("frametime", frameTime);
        if (bbTexture != null && bbTexture.has("frame_interpolate") && bbTexture.get("frame_interpolate").isJsonPrimitive() && bbTexture.get("frame_interpolate").getAsBoolean()) anim.addProperty("interpolate", true);
        JsonObject root = new JsonObject(); root.add("animation", anim);
        put(packPath + ".mcmeta", GSON.toJson(root));
        report.add("animated texture: " + packPath.substring(packPath.lastIndexOf('/') + 1) + " - " + (img.getHeight() / img.getWidth()) + " frames, " + frameTime + " tick(s) each" + (anim.has("interpolate") ? ", interpolated" : ""));
    }

    private static byte[] whitePng(int w, int h) throws IOException {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        int[] px = new int[w * h]; java.util.Arrays.fill(px, 0xFFFFFFFF);
        img.setRGB(0, 0, w, h, px, 0, w);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private void put(String path, byte[] data) { putBytes(path, data); }

    private void put(String path, String text) {
        // A single NaN / Infinity (a zero-scale bone, a degenerate rotation) is invalid JSON: the client drops that
        // part's model - "broken parts" / "missing frames". Never let one through.
        if (text.contains("NaN") || text.contains("Infinity")) {
            text = text.replace("-Infinity", "0").replace("Infinity", "0").replace("NaN", "0");
            warnings.add(path.replace("assets/" + NS + "/models/item/", "") + ": non-finite transform values replaced by 0 (check that bone for a zero scale or a broken keyframe)");
        }
        putBytes(path, text.getBytes(StandardCharsets.UTF_8));
    }
    private void putBytes(String path, byte[] data) {
        files.put(path, data);
        if (currentName != null) bytesPerModel.merge(currentName, (long) data.length, Long::sum);
    }

    private void itemsFile(String base, Map<String, String> map, boolean noSwapAnimation) {
        JsonArray cases = new JsonArray();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> written = new LinkedHashSet<>();
        for (var e : map.entrySet()) {
            if (!seen.add(e.getKey())) continue;                  // duplicate "when" would be rejected by the client
            // Final safety net: a single bad case makes the client drop the WHOLE items file (every model purple).
            if (!e.getValue().matches("[a-z0-9_./-]+") || !files.containsKey("assets/" + NS + "/models/item/" + e.getValue() + ".json")) {
                warnings.add("case '" + e.getKey() + "' skipped - model path '" + e.getValue() + "' is invalid or its file was not generated");
                continue;
            }
            written.add(e.getKey());
            JsonObject c = new JsonObject();
            c.addProperty("when", e.getKey());
            JsonObject m = new JsonObject();
            m.addProperty("type", "minecraft:model");
            m.addProperty("model", NS + ":item/" + e.getValue());
            String fp = fpVariant.get(e.getKey());
            String icon = iconOf.get(e.getKey());
            List<List<Object[]>> cp = compositeParts.get(e.getKey());
            if (cp != null && !displayGuns.contains(e.getKey())) {
                JsonObject plainM = compositeJson(cp.get(0));
                JsonObject sel = new JsonObject();
                sel.addProperty("type", "minecraft:select");
                sel.addProperty("property", "minecraft:display_context");
                JsonArray sc = new JsonArray();
                // The first-person entry is written whenever its part list is not the third-person one (every frame:
                // the frames exist only in first person), hands or not. 0.24 tied this to the hands flag and so every
                // frame showed the rest pose - "all animations removed".
                boolean handsHere = cp.size() > 3 && !cp.get(3).isEmpty();
                if (handsHere || cp.get(1) != cp.get(0)) {
                    JsonObject fpm;
                    if (handsHere && cp.get(2) != cp.get(1)) {
                        fpm = new JsonObject();
                        fpm.addProperty("type", "minecraft:condition");
                        fpm.addProperty("property", "minecraft:custom_model_data");
                        fpm.addProperty("index", 0);
                        fpm.add("on_true", compositeJson(cp.get(2)));
                        fpm.add("on_false", compositeJson(cp.get(1)));
                    } else fpm = compositeJson(cp.get(1));
                    JsonObject fpCase = new JsonObject();
                    JsonArray when = new JsonArray(); when.add("firstperson_righthand"); when.add("firstperson_lefthand");
                    fpCase.add("when", when); fpCase.add("model", fpm); sc.add(fpCase);
                }
                if (icon != null && files.containsKey("assets/" + NS + "/models/item/" + icon + ".json")) {
                    JsonObject gc = new JsonObject(); gc.addProperty("when", "gui");
                    JsonObject im = new JsonObject(); im.addProperty("type", "minecraft:model"); im.addProperty("model", NS + ":item/" + icon);
                    gc.add("model", im); sc.add(gc);
                }
                JsonObject modelEntry;
                if (sc.isEmpty()) modelEntry = plainM;
                else { sel.add("cases", sc); sel.add("fallback", plainM); modelEntry = sel; }
                c.add("model", modelEntry);
                String problem = caseProblem(c);
                if (problem != null) { written.remove(e.getKey()); warnings.add("case '" + e.getKey() + "' left out of the items file: " + problem + " (one such case would make the client drop every gun)"); continue; }
                report.add(base + ": \"" + e.getKey() + "\" -> composite of " + cp.get(0).size() + " part(s)" + (handsHere ? " + hands" : "") + (icon != null ? ", gui icon" : ""));
                cases.add(c);
                continue;
            }
            if (displayGuns.contains(e.getKey())) {
                // display mode: nothing is drawn in first person by the item itself (the rig draws the gun); third person,
                // GUI icon and the rest are the rest pose as usual
                JsonObject sel = new JsonObject();
                sel.addProperty("type", "minecraft:select");
                sel.addProperty("property", "minecraft:display_context");
                JsonArray sc = new JsonArray();
                JsonObject fpCase = new JsonObject();
                JsonArray when = new JsonArray(); when.add("firstperson_righthand"); when.add("firstperson_lefthand");
                JsonObject empty = new JsonObject(); empty.addProperty("type", "minecraft:empty");
                fpCase.add("when", when); fpCase.add("model", empty); sc.add(fpCase);
                if (icon != null && files.containsKey("assets/" + NS + "/models/item/" + icon + ".json")) {
                    JsonObject gc = new JsonObject(); gc.addProperty("when", "gui");
                    JsonObject im = new JsonObject(); im.addProperty("type", "minecraft:model"); im.addProperty("model", NS + ":item/" + icon);
                    gc.add("model", im); sc.add(gc);
                }
                sel.add("cases", sc);
                sel.add("fallback", cp != null ? compositeJson(cp.get(0)) : m);
                c.add("model", sel);
                String problem = caseProblem(c);
                if (problem != null) { written.remove(e.getKey()); warnings.add("case '" + e.getKey() + "' left out of the items file: " + problem); continue; }
                report.add(base + ": \"" + e.getKey() + "\" -> display rig (empty in first person), rest pose elsewhere");
                cases.add(c);
                continue;
            }
            if (rigMarked.contains(e.getKey())) {
                // 0.38: the shield's rig copy - every face tint 0 = the rig marker, so the shader keeps it in the rig's depth slice
                c.add("model", tinted(e.getValue(), 0));
                JsonArray ta = new JsonArray();
                ta.add(dyeTint(CoreShaders.MARK_RIG));
                c.getAsJsonObject("model").add("tints", ta);
                String problem = caseProblem(c);
                if (problem != null) { written.remove(e.getKey()); warnings.add("case '" + e.getKey() + "' left out of the items file: " + problem); continue; }
                cases.add(c);
                continue;
            }
            if (displayPartCmds.contains(e.getKey())) {
                // a display-rig part: tint 0 = the rig marker the pack's item shader reads (depth partition + no view bobbing),
                // then the custom_model_data tints of its skin pixels
                c.add("model", tinted(e.getValue(), 0));
                JsonArray ta = new JsonArray();
                ta.add(dyeTint(CoreShaders.MARK_RIG));
                List<Integer> pt = cmdTints.get(e.getKey());
                if (pt != null) for (int g : pt) ta.add(cmdTint(g));
                c.getAsJsonObject("model").add("tints", ta);
                String problem = caseProblem(c);
                if (problem != null) { written.remove(e.getKey()); warnings.add("case '" + e.getKey() + "' left out of the items file: " + problem); continue; }
                cases.add(c);
                continue;
            }
            List<Integer> partTints = cmdTints.get(e.getKey());
            if (partTints != null) {
                c.add("model", tinted(e.getValue(), 0));
                JsonArray ta = new JsonArray();
                for (int g : partTints) { JsonObject t = new JsonObject(); t.addProperty("type", "minecraft:custom_model_data"); t.addProperty("index", g); t.addProperty("default", 0xC58C5E); ta.add(t); }
                c.getAsJsonObject("model").add("tints", ta);
                String problem = caseProblem(c);
                if (problem != null) { written.remove(e.getKey()); warnings.add("case '" + e.getKey() + "' left out of the items file: " + problem); continue; }
                cases.add(c);
                continue;
            }
            String[] hv = handVariant.get(e.getKey());
            if (hv != null && files.containsKey("assets/" + NS + "/models/item/" + hv[0] + ".json")) {
                int[] ht = handTints.getOrDefault(e.getKey(), new int[]{0, 0});
                JsonObject classic = tinted(hv[0], ht[0]);
                JsonObject fpm;
                if (!hv[1].equals(hv[0]) && files.containsKey("assets/" + NS + "/models/item/" + hv[1] + ".json")) {
                    fpm = new JsonObject();
                    fpm.addProperty("type", "minecraft:condition");
                    fpm.addProperty("property", "minecraft:custom_model_data");
                    fpm.addProperty("index", 0);                 // flag 0 = slim skin (set by the plugin per holder)
                    fpm.add("on_true", tinted(hv[1], ht[1]));
                    fpm.add("on_false", classic);
                } else fpm = classic;
                JsonObject sel = new JsonObject();
                sel.addProperty("type", "minecraft:select");
                sel.addProperty("property", "minecraft:display_context");
                JsonArray sc = new JsonArray();
                JsonObject fpCase = new JsonObject();
                JsonArray when = new JsonArray(); when.add("firstperson_righthand"); when.add("firstperson_lefthand");
                fpCase.add("when", when); fpCase.add("model", fpm); sc.add(fpCase);
                if (icon != null && files.containsKey("assets/" + NS + "/models/item/" + icon + ".json")) {
                    JsonObject gc = new JsonObject(); gc.addProperty("when", "gui");
                    JsonObject im = new JsonObject(); im.addProperty("type", "minecraft:model"); im.addProperty("model", NS + ":item/" + icon);
                    gc.add("model", im); sc.add(gc);
                }
                sel.add("cases", sc);
                sel.add("fallback", m);
                c.add("model", sel);
                report.add(base + ": \"" + e.getKey() + "\" -> " + NS + ":item/" + e.getValue() + "  (first person hands: classic " + hv[0] + " " + ht[0] + " px" + (hv[1].equals(hv[0]) ? "" : ", slim " + hv[1] + " " + ht[1] + " px") + ")");
                cases.add(c);
                continue;
            }
            if (icon != null && !files.containsKey("assets/" + NS + "/models/item/" + icon + ".json")) icon = null;
            if (fp != null && !files.containsKey("assets/" + NS + "/models/item/" + fp + ".json")) fp = null;
            if (fp == null && icon != null) {
                JsonObject sel = new JsonObject();
                sel.addProperty("type", "minecraft:select");
                sel.addProperty("property", "minecraft:display_context");
                JsonArray sc = new JsonArray();
                JsonObject gc = new JsonObject();
                gc.addProperty("when", "gui");
                JsonObject im = new JsonObject();
                im.addProperty("type", "minecraft:model");
                im.addProperty("model", NS + ":item/" + icon);
                gc.add("model", im);
                sc.add(gc);
                sel.add("cases", sc);
                sel.add("fallback", m);
                c.add("model", sel);
                report.add(base + ": \"" + e.getKey() + "\" -> " + NS + ":item/" + e.getValue() + "  (gui icon: " + icon + ")");
                cases.add(c);
                continue;
            }
            if (fp != null) {
                // first person -> gun + skin-tinted arms (tint k = custom_model_data.colors[k]); elsewhere the plain gun
                JsonObject armsM = new JsonObject();
                armsM.addProperty("type", "minecraft:model");
                armsM.addProperty("model", NS + ":item/" + fp);
                JsonArray tints = new JsonArray();
                int n = fpTints.getOrDefault(e.getKey(), 0);
                for (int k = 0; k < n; k++) {
                    JsonObject t = new JsonObject();
                    t.addProperty("type", "minecraft:custom_model_data");
                    t.addProperty("index", k);
                    t.addProperty("default", 0xC58C5E);
                    tints.add(t);
                }
                armsM.add("tints", tints);
                JsonObject fpm = new JsonObject();
                fpm.addProperty("type", "minecraft:composite");
                JsonArray parts = new JsonArray();
                parts.add(m.deepCopy());
                parts.add(armsM);
                fpm.add("models", parts);
                JsonObject sel = new JsonObject();
                sel.addProperty("type", "minecraft:select");
                sel.addProperty("property", "minecraft:display_context");
                JsonArray sc = new JsonArray();
                JsonObject fpCase = new JsonObject();
                JsonArray when = new JsonArray();
                when.add("firstperson_righthand");
                when.add("firstperson_lefthand");
                fpCase.add("when", when);
                fpCase.add("model", fpm);
                sc.add(fpCase);
                if (icon != null) {
                    JsonObject gc = new JsonObject();
                    gc.addProperty("when", "gui");
                    JsonObject im = new JsonObject();
                    im.addProperty("type", "minecraft:model");
                    im.addProperty("model", NS + ":item/" + icon);
                    gc.add("model", im);
                    sc.add(gc);
                }
                sel.add("cases", sc);
                sel.add("fallback", m);
                c.add("model", sel);
                report.add(base + ": \"" + e.getKey() + "\" -> " + NS + ":item/" + e.getValue() + "  (first person: " + fp + ", " + n + " skin tints" + (icon != null ? ", gui icon: " + icon : "") + ")");
            } else {
                c.add("model", m);
                report.add(base + ": \"" + e.getKey() + "\" -> " + NS + ":item/" + e.getValue());
            }
            String problem = caseProblem(c);
            if (problem != null) { written.remove(e.getKey()); warnings.add("case '" + e.getKey() + "' left out of the items file: " + problem + " (one such case would make the client drop every gun)"); continue; }
            cases.add(c);
        }
        JsonObject select = new JsonObject();
        select.addProperty("type", "minecraft:select");
        select.addProperty("property", "minecraft:custom_model_data");
        select.add("cases", cases);
        JsonObject fallback = new JsonObject();
        fallback.addProperty("type", "minecraft:model");
        fallback.addProperty("model", "minecraft:item/" + base);
        select.add("fallback", fallback);
        JsonObject root = new JsonObject();
        root.add("model", select);
        // The client plays the hand-swap dip whenever the held stack changes (every shot changes the ammo
        // count on the durability bar, every clip frame changes the model). This root property turns it off,
        // so the gun stays on screen and the baked fire/reload frames are actually visible.
        if (noSwapAnimation) root.addProperty("hand_animation_on_swap", false);
        // every frame the animation index promises must be a case here, or that frame shows purple while firing
        for (var en : animIndex.entrySet()) {
            String model = en.getKey();
            for (var clip : en.getValue().entrySet()) {
                int n = clip.getValue()[0];
                List<Integer> missing = new ArrayList<>();
                for (int f = 1; f <= n; f++) { String cmd = model + "_" + clip.getKey() + "_" + f; if (map.containsKey(cmd) && !written.contains(cmd)) missing.add(f); }
                if (!missing.isEmpty()) warnings.add(model + " clip '" + clip.getKey() + "': frame(s) " + missing + " missing from the pack (their model files were rejected - see the warnings above)");
            }
        }
        put("assets/minecraft/items/" + base + ".json", GSON.toJson(root));
    }

    @SuppressWarnings("unchecked")
    private static JsonObject compositeJson(List<Object[]> parts) {
        JsonObject comp = new JsonObject();
        comp.addProperty("type", "minecraft:composite");
        JsonArray models = new JsonArray();
        for (Object[] part : parts) {
            JsonObject m = new JsonObject();
            m.addProperty("type", "minecraft:model");
            m.addProperty("model", NS + ":item/" + part[0]);
            List<Integer> tints = (List<Integer>) part[1];
            // tint 0 = the world marker (alpha 253): a gun in anyone's hands / on the ground is never depth-compressed
            JsonArray ta = new JsonArray();
            ta.add(dyeTint(CoreShaders.MARK_WORLD));
            for (int g : tints) ta.add(cmdTint(g));
            m.add("tints", ta);
            models.add(m);
        }
        comp.add("models", models);
        return comp;
    }

    /** A dye tint with a fixed default colour (the stack never carries dyed_color, so the default IS the colour). */
    static JsonObject dyeTint(int argb) { JsonObject t = new JsonObject(); t.addProperty("type", "minecraft:dye"); t.addProperty("default", argb); return t; }
    /** A custom_model_data colour tint (skin pixel g). */
    static JsonObject cmdTint(int g) { JsonObject t = new JsonObject(); t.addProperty("type", "minecraft:custom_model_data"); t.addProperty("index", g); t.addProperty("default", 0xC58C5E); return t; }

    private static JsonObject tinted(String path, int n) {
        JsonObject m = new JsonObject();
        m.addProperty("type", "minecraft:model");
        m.addProperty("model", NS + ":item/" + path);
        JsonArray tints = new JsonArray();
        for (int k = 0; k < n; k++) {
            JsonObject t = new JsonObject();
            t.addProperty("type", "minecraft:custom_model_data");
            t.addProperty("index", k);
            t.addProperty("default", 0xC58C5E);
            tints.add(t);
        }
        m.add("tints", tints);
        return m;
    }

    /** Vest item icon: its .bbmodel if present, else a generated flat icon (worn look = the dyed chestplate). */
    private void vest(File dir, ArmorType v, Set<String> done) throws IOException {
        String name = v.model();
        if (!done.add(name)) return;
        File bb = new File(dir, name + ".bbmodel");
        if (bb.exists()) {
            try {
                Map<String, String> saved = new LinkedHashMap<>(cmdToModel);
                convert(bb, name);
                for (var e : cmdToModel.entrySet()) if (!saved.containsKey(e.getKey())) vestCmdToModel.put(e.getKey(), e.getValue());
                cmdToModel.clear(); cmdToModel.putAll(saved);
                models++;
                return;
            } catch (Exception ex) {
                warnings.add(name + ".bbmodel could not be converted (" + ex.getMessage() + ") - placeholder used");
            }
        }
        String p = path(name);
        File custom = new File(dir, name + ".png");
        files.put("assets/" + NS + "/textures/item/" + p + ".png", custom.exists() ? Files.readAllBytes(custom.toPath()) : vestPng(v.color()));
        JsonObject model = new JsonObject();
        model.addProperty("parent", "minecraft:item/generated");
        JsonObject tex = new JsonObject();
        tex.addProperty("layer0", NS + ":item/" + p);
        model.add("textures", tex);
        put("assets/" + NS + "/models/item/" + p + ".json", GSON.toJson(model));
        vestCmdToModel.put(name, p);
        placeholders++;
    }

    private static byte[] vestPng(int rgb) throws IOException {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        for (int y = 2; y < 15; y++) for (int x = 2; x < 14; x++) {
            boolean neck = y < 5 && x > 5 && x < 10, arm = y < 6 && (x < 4 || x > 11);
            if (neck || arm) continue;
            int shade = (x == 2 || x == 13 || y == 14 || (y == 6 && (x < 4 || x > 11))) ? 60 : 100;
            img.setRGB(x, y, (255 << 24) | (r * shade / 100 << 16) | (g * shade / 100 << 8) | (b * shade / 100));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** The stage models of {@link SingleEntityBloodPuddleManager} (0.42): per texture set (blood.styles, plus "dried" which a
     *  decal turns into as it ages) 4 floor puddle stages blood/[style/]floor_1..4 (16k x 16k px squares, 64 px per block) and
     *  7 wall streak stages blood/[style/]wall_1..7 (16 px wide, 16..96 px tall) - each a flat two-sided quad with a generated
     *  texture, or the artist's own models/blood/&lt;style&gt;/&lt;floor|wall&gt;_&lt;stage&gt;.png. With blood.export-templates
     *  every generated texture that has no file yet is written there once, to be edited in place. */
    private void bloodModels(File dir, Set<String> done) throws IOException {
        int own = 0, exported = 0;
        List<SingleEntityBloodPuddleManager.Style> styles = new ArrayList<>(SingleEntityBloodPuddleManager.styles(plugin.getConfig()));
        if (styles.stream().noneMatch(st -> st.name().equals("dried"))) styles.add(SingleEntityBloodPuddleManager.BUILTIN.get("dried"));
        boolean export = plugin.getConfig().getBoolean("blood.export-templates", true) && !dryRun;
        List<String> names = new ArrayList<>();
        int models = 0;
        for (SingleEntityBloodPuddleManager.Style style : styles) {
            names.add(style.name());
            for (boolean wall : new boolean[]{true}) {   // 0.43: floor puddles are procedural (ProceduralBloodPackBuilder)
                int count = SingleEntityBloodPuddleManager.WALL_STAGES;
                for (int stage = 1; stage <= count; stage++) {
                    String name = SingleEntityBloodPuddleManager.modelName(style.name(), wall, stage);
                    if (!done.add(name)) continue;
                    File png = SingleEntityBloodPuddleManager.textureFile(dir, style.name(), wall, stage);
                    byte[] data;
                    if (png.isFile()) { data = Files.readAllBytes(png.toPath()); own++; }
                    else {
                        long seed = 11 + stage * 7L + (wall ? 1000 : 0) + 97L * names.size();
                        data = SingleEntityBloodPuddleManager.wallPng(stage, seed, style);
                        if (export) {
                            try { png.getParentFile().mkdirs(); Files.write(png.toPath(), data); exported++; }
                            catch (IOException e) { warnings.add("blood: could not write the template " + png.getPath() + ": " + e.getMessage()); }
                        }
                    }
                    String texPath = "assets/" + NS + "/textures/item/" + path(name) + ".png";
                    files.put(texPath, data);
                    if (png.isFile() && !wall) animatedTexture(png, data, texPath, null);   // an artist's floor strip of square frames / .mcmeta sidecar; a wall streak is tall on purpose
                    JsonObject model = new JsonObject();
                    JsonObject tex = new JsonObject();
                    tex.addProperty("0", NS + ":item/" + path(name));
                    tex.addProperty("particle", NS + ":item/" + path(name));
                    model.add("textures", tex);
                    JsonArray elements = new JsonArray();
                    JsonObject e = new JsonObject();
                    e.add("from", arr(0, 0, 7.99));
                    e.add("to", arr(16, 16, 8.01));
                    JsonObject faces = new JsonObject();
                    // the item display renderer turns the item 180 degrees about Y: the NORTH face is the one seen from outside the block
                    JsonObject north = new JsonObject(); north.add("uv", arr(0, 0, 16, 16)); north.addProperty("texture", "#0"); faces.add("north", north);
                    JsonObject south = new JsonObject(); south.add("uv", arr(16, 0, 0, 16)); south.addProperty("texture", "#0"); faces.add("south", south);
                    e.add("faces", faces);
                    elements.add(e);
                    model.add("elements", elements);
                    JsonObject disp = new JsonObject();
                    disp.add("fixed", transform(new double[]{0, 0, 0}, new double[]{0, 0, 0}, new double[]{1, 1, 1}));
                    model.add("display", disp);
                    put("assets/" + NS + "/models/item/" + path(name) + ".json", GSON.toJson(model));
                    cmdToModel.put(name, path(name));
                    cmdKind.put(name, "blood");
                    models++;
                }
            }
        }
        if (export) {
            File readme = new File(new File(dir, "blood"), "README.txt");
            if (!readme.isFile() || readText(readme).contains("ModularBloodPuddleManager")) {
                try {
                    readme.getParentFile().mkdirs();
                    Files.writeString(readme.toPath(), String.join("\n",
                        "Blood decals (SingleEntityBloodPuddleManager, 0.42): ONE display entity per puddle / wall streak.",
                        "",
                        "One folder per texture set (\"style\", config.yml blood.styles): default/, fresh/, dried/ (dried is also what every",
                        "decal turns into as it ages). Each set has floor_1..4.png and wall_1..7.png.",
                        "  floor_<k>.png  the puddle at growth stage k: a square, 16*k px (16, 32, 48, 64) shown 0.25*k blocks wide (64 px per block).",
                        "                 Texture-right is the direction the shot travelled: the puddle is turned so that it points along the bullet's exit.",
                        "                 The puddle swaps to the next stage as it grows, so a bigger puddle has MORE pixels, never bigger ones.",
                        "  wall_<k>.png   a streak on a wall: 16 px wide, 16 / 22 / 30 / 40 / 54 / 72 / 96 px tall, shown 0.25 blocks wide. The impact blob",
                        "                 is at the top, the streak runs down; the picture is stretched taller as the streak droops, then swaps to the next.",
                        "Any texture of these sizes works; keep the proportions (a different size is stretched onto the same footprint).",
                        "",
                        "The files here were written by /firearms pack from the generated textures. Edit them and run /firearms pack again;",
                        "delete a file to get the generated one back. A new set: add its name to blood.styles and drop its files into",
                        "models/blood/<name>/ (missing files fall back to the generated default look).",
                        "The 0.35-0.41 tile files (splat_<mask>.png / pool_<mask>.png) are no longer used and can be deleted."), StandardCharsets.UTF_8);
                } catch (IOException ignored) { }
            }
        }
        try {
            var cfg = plugin.getConfig();
            File baseDir = new File(plugin.getDataFolder(), "textures/blood_base");
            var base = ProceduralBloodPackBuilder.loadBase(baseDir, !dryRun);
            int fam = cfg.getInt("blood.procedural.families", 16), canvas = cfg.getInt("blood.procedural.canvas-size", 64);
            var pf = ProceduralBloodPackBuilder.files(fam, canvas, base);
            for (var e : pf.entrySet()) files.put(e.getKey(), e.getValue());
            report.add("blood: " + pf.size() / 3 + " procedural puddle textures (" + Math.max(1, Math.min(64, fam)) + " families x " + ProceduralBloodPackBuilder.STAGES + " stages, " + canvas + " px) from " + baseDir.getPath() + " - blood_core / blood_mid / blood_edge .png are the colours; no viewmodel-shader marker");
        } catch (IOException e) { warnings.add("blood: procedural puddles could not be built: " + e.getMessage()); }
        report.add("blood: " + models + " wall streak stage models (7 stages) in " + names.size() + " texture set(s) " + names + (own > 0 ? ", " + own + " of them your own models/blood/**.png" : "")
            + (exported > 0 ? ", " + exported + " generated texture(s) written to models/blood/<style>/ to edit" : ""));
    }
    private static String readText(File f) { try { return Files.readString(f.toPath(), StandardCharsets.UTF_8); } catch (IOException e) { return ""; } }

    private void model(File dir, String name, String kind, Set<String> done) throws IOException {
        if (name == null || name.isEmpty() || !done.add(name)) return;
        Set<String> before = new java.util.HashSet<>(cmdToModel.keySet());
        try { modelInner(dir, name, kind, done); }
        finally { for (String cmd : cmdToModel.keySet()) if (!before.contains(cmd)) cmdKind.put(cmd, kind); }
    }

    private void modelInner(File dir, String name, String kind, Set<String> done) throws IOException {
        currentGun = null;
        currentName = name;
        currentKind = kind;
        if (kind.equals("gun")) for (GunType g : registry.guns()) if (g.model().equals(name)) { currentGun = g; break; }
        if (kind.equals("shield")) currentGun = registry.shieldGunOfModel(name);   // 0.41: a shield is converted like a gun (display mode, clips, poses.bin)
        File bb = new File(dir, name + ".bbmodel");
        if (bb.exists()) {
            // Everything a conversion adds is rolled back if it fails half-way: a model that threw after writing some
            // of its frames used to leave those cases in the items file next to a placeholder, and one odd case there
            // takes EVERY gun down with it (the client drops the whole items file).
            Snapshot snap = new Snapshot();
            try {
                convert(bb, name);
                models++;
                return;
            } catch (Throwable ex) {
                snap.rollback();
                StackTraceElement at = ex.getStackTrace().length > 0 ? ex.getStackTrace()[0] : null;
                warnings.add(name + ".bbmodel could not be converted - placeholder used. Cause: " + ex.getClass().getSimpleName() + (ex.getMessage() != null ? ": " + ex.getMessage() : "") + (at != null ? " (at " + at.getMethodName() + ":" + at.getLineNumber() + ")" : "") + " - please send this .bbmodel to the developer");
                plugin.getLogger().log(java.util.logging.Level.WARNING, "[Firearms] " + name + ".bbmodel failed to convert", ex);
                if (ex instanceof Error && !(ex instanceof StackOverflowError)) throw ex;
            }
        }
        placeholder(dir, name, kind);
        placeholders++;
    }

    /**
     * 0.38: the rig copies. A shield is drawn twice: as the off-hand item (vanilla, third person; its vanilla LEFT-hand
     * first-person transform is zeroed so the client's own hand draws nothing) and by the rig in first person, from a copy
     * of the model ({@code <cmd>__rig}) whose faces all carry tint 0 - the items-file case gives that tint the rig marker
     * alpha (254), so the pack's item shader puts the shield into the same front depth slice as the gun's parts and the
     * shield, being nearer, hides the gun behind it; a display-context transform is dropped from the copy (an item display
     * in FIXED context would apply it).
     */
    private void rigVariants() {
        boolean hideLeft = plugin.getConfig().getBoolean("shield.hide-vanilla-first-person", true);
        for (var e : new ArrayList<>(cmdToModel.entrySet())) {
            String kind = cmdKind.get(e.getKey());
            if (!"attachment".equals(kind)) continue;   // 0.41: shields are rig models of their own now (parts carry the marker like a gun's)
            String path = e.getValue(), src = "assets/" + NS + "/models/item/" + path + ".json";
            byte[] bytes = files.get(src);
            if (bytes == null) continue;
            JsonObject m;
            try { m = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject(); } catch (Exception ex) { continue; }
            if (hideLeft && "shield".equals(kind)) {
                JsonObject disp = m.has("display") && m.get("display").isJsonObject() ? m.getAsJsonObject("display") : new JsonObject();
                JsonObject t = disp.has("firstperson_lefthand") && disp.get("firstperson_lefthand").isJsonObject() ? disp.getAsJsonObject("firstperson_lefthand") : new JsonObject();
                if (!t.has("rotation")) t.add("rotation", arr(0, 0, 0));
                if (!t.has("translation")) t.add("translation", arr(0, 0, 0));
                t.add("scale", arr(0, 0, 0));
                disp.add("firstperson_lefthand", t);
                m.add("display", disp);
                files.put(src, GSON.toJson(m).getBytes(StandardCharsets.UTF_8));
            }
            JsonObject rig = m.deepCopy();
            rig.remove("display");
            if (!rig.has("elements") || !rig.get("elements").isJsonArray()) { warnings.add(e.getKey() + ": the shield model has no elements of its own - no rig copy, the first-person shield will not show"); continue; }
            for (JsonElement el : rig.getAsJsonArray("elements")) {
                if (!el.isJsonObject() || !el.getAsJsonObject().has("faces")) continue;
                for (var fe : el.getAsJsonObject().getAsJsonObject("faces").entrySet()) if (fe.getValue().isJsonObject()) fe.getValue().getAsJsonObject().addProperty("tintindex", 0);
            }
            put("assets/" + NS + "/models/item/" + path + "__rig.json", GSON.toJson(rig));
            cmdToModel.put(e.getKey() + "__rig", path + "__rig");
            cmdKind.put(e.getKey() + "__rig", kind);
            rigMarked.add(e.getKey() + "__rig");
        }
    }

    /** Models nobody's config names (0.33): every .bbmodel or Blockbench "Java item" .json in a SUBFOLDER of models/
     *  (vfx/, attachments/, props/... - not players/, which are RP Engine rigs, nor sounds/) goes into the pack under its
     *  path, e.g. models/vfx/blood_splatter.bbmodel = custom_model_data string "vfx/blood_splatter", spawnable with
     *  Registry#modelItem("vfx/blood_splatter"). Top-level files stay opt-in (a stray gun there would cost client memory). */
    private void standaloneModels(File dir, Set<String> done) throws IOException {
        List<java.nio.file.Path> found = new ArrayList<>();
        try (var walk = Files.walk(dir.toPath())) {
            walk.filter(Files::isRegularFile).forEach(pth -> {
                java.nio.file.Path rel = dir.toPath().relativize(pth);
                String n = pth.getFileName().toString().toLowerCase(Locale.ROOT);
                if (rel.getNameCount() < 2 || !(n.endsWith(".bbmodel") || n.endsWith(".json"))) return;
                String top = rel.getName(0).toString().toLowerCase(Locale.ROOT);
                if (top.equals("players") || top.equals("sounds")) return;
                found.add(rel);
            });
        }
        found.sort(null);
        List<String> added = new ArrayList<>();
        for (java.nio.file.Path rel : found) {
            String r = rel.toString().replace(File.separatorChar, '/');
            String name = r.substring(0, r.lastIndexOf('.'));
            if (done.contains(name)) continue;
            if (r.endsWith(".bbmodel")) model(dir, name, "static", done);
            else { if (!done.add(name)) continue; jsonModel(new File(dir, r), name); }
            if (cmdToModel.containsKey(name)) added.add(name);
        }
        if (!added.isEmpty()) report.add("standalone models (custom_model_data string = path, Registry#modelItem): " + added);
    }

    /**
     * 0.38: the reverb variants. For every sound under models/ that is not itself a {@code _reverb} and has no
     * {@code <name>_reverb.ogg} of its own, a room version is rendered with ffmpeg (when the server has it on the PATH and
     * acoustics.generate-reverb is on): a few early reflections and a short tail (aecho) with the top rolled off, the way a
     * shot sounds between walls. Rendered files are cached in plugins/Firearms/cache/reverb/ and re-rendered when the source
     * changes. Acoustics plays the variant indoors.
     */
    private void reverbVariants(File dir, List<File> oggs) {
        if (!plugin.getConfig().getBoolean("acoustics.generate-reverb", true) || oggs.isEmpty()) return;
        String ffmpeg = plugin.getConfig().getString("acoustics.ffmpeg", "ffmpeg");
        File cache = new File(new File(plugin.getDataFolder(), "cache"), "reverb");
        cache.mkdirs();
        String filter = plugin.getConfig().getString("acoustics.reverb-filter", "aecho=0.7:0.6:35|70|120|200:0.5|0.35|0.25|0.15,lowpass=f=5500,volume=1.05");
        int made = 0, cached = 0; boolean missing = false;
        for (File ogg : oggs) {
            String rel = dir.toPath().relativize(ogg.toPath()).toString().replace(File.separatorChar, '/');
            rel = rel.substring(0, rel.length() - 4).toLowerCase(Locale.ROOT);
            if (rel.startsWith("sounds/")) rel = rel.substring(7);
            String spath = String.join("/", java.util.Arrays.stream(rel.split("/")).map(x -> x.replaceAll("[^a-z0-9_]", "_")).toList());
            if (spath.endsWith("_reverb")) continue;
            String event = spath.replace('/', '.') + "_reverb";
            if (soundEvents.containsKey(event)) continue;                // the artist made one
            File out = new File(cache, spath.replace('/', '_') + "_reverb.ogg");
            if (!out.isFile() || out.lastModified() < ogg.lastModified()) {
                if (dryRun) continue;
                try {
                    Process pr = new ProcessBuilder(ffmpeg, "-y", "-loglevel", "error", "-i", ogg.getAbsolutePath(), "-af", filter, "-c:a", "libvorbis", "-q:a", "5", out.getAbsolutePath()).redirectErrorStream(true).start();
                    String log = new String(pr.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    if (!pr.waitFor(40, java.util.concurrent.TimeUnit.SECONDS)) { pr.destroyForcibly(); warnings.add("reverb: ffmpeg timed out on " + ogg.getName()); continue; }
                    if (pr.exitValue() != 0 || !out.isFile()) { warnings.add("reverb: ffmpeg failed on " + ogg.getName() + (log.isBlank() ? "" : ": " + log.trim())); out.delete(); continue; }
                    made++;
                } catch (java.io.IOException ex) {
                    if (!missing) { missing = true; notes.add("reverb variants not rendered: " + ffmpeg + " is not available on this server (" + ex.getMessage() + "). Install ffmpeg, or drop <sound>_reverb.ogg files next to the originals."); }
                    continue;
                } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
            } else cached++;
            try {
                files.put("assets/" + NS + "/sounds/" + spath + "_reverb.ogg", Files.readAllBytes(out.toPath()));
                soundEvents.computeIfAbsent(event, x -> new ArrayList<>()).add(spath + "_reverb");
            } catch (IOException ex) { warnings.add("reverb: could not read " + out.getName()); }
        }
        if (made + cached > 0) report.add("reverb variants (played indoors, Acoustics): " + made + " rendered now, " + cached + " from the cache");
    }

    /** A Blockbench "Java Block/Item" export: copied with its textures, which are looked up as <name>.png NEXT to the
     *  .json and moved to textures/item/<model path>/; vanilla references (minecraft:block/stone, block/stone) stay. */
    private void jsonModel(File f, String name) throws IOException {
        currentName = name;
        JsonObject m;
        try { m = JsonParser.parseString(Files.readString(f.toPath())).getAsJsonObject(); }
        catch (Exception e) { warnings.add(name + ".json is not a valid model (" + e.getMessage() + ") - left out"); return; }
        String mpath = path(name);
        JsonObject out = new JsonObject();
        if (m.has("textures") && m.get("textures").isJsonObject()) for (var e : m.getAsJsonObject("textures").entrySet()) {
            String v = e.getValue().isJsonPrimitive() ? e.getValue().getAsString() : "";
            String base = v.replaceAll("^.*[:/]", "").replaceAll("\\.png$", "");
            File png = new File(f.getParentFile(), base + ".png");
            if (v.startsWith("#") || base.isEmpty()) { out.add(e.getKey(), e.getValue()); continue; }
            if (png.isFile()) {
                byte[] bytes = Files.readAllBytes(png.toPath());
                String tp = "assets/" + NS + "/textures/item/" + mpath + "/" + path(base) + ".png";
                files.put(tp, bytes);
                animatedTexture(png, bytes, tp, null);
                out.addProperty(e.getKey(), NS + ":item/" + mpath + "/" + path(base));
            } else if (v.startsWith("minecraft:") || v.startsWith("block/") || v.startsWith("item/")) {
                out.add(e.getKey(), e.getValue());
            } else {
                warnings.add(name + ".json: texture '" + v + "' not found - put " + base + ".png next to the .json");
                out.addProperty(e.getKey(), "minecraft:block/magenta_concrete");
            }
        }
        m.add("textures", out);
        if (!m.has("elements") && !m.has("parent")) { warnings.add(name + ".json has no elements and no parent - left out"); return; }
        put("assets/" + NS + "/models/item/" + mpath + ".json", GSON.toJson(m));
        cmdToModel.put(name, mpath);
        cmdKind.put(name, "static");
        models++;
    }

    /** The keys every per-model map holds right now; rollback() removes whatever was added since. */
    private final class Snapshot {
        private final List<Map<?, ?>> maps = List.of(files, cmdToModel, animIndex, frameStartIndex, clipNameIndex, clipSoundIndex, fpVariant, fpTints, iconOf, handVariant, handTints, skinOrder, compositeParts, bytesPerModel, casingFromModel);
        private final List<java.util.Set<Object>> keys = new ArrayList<>();
        Snapshot() { for (Map<?, ?> m : maps) keys.add(new java.util.HashSet<>(m.keySet())); }
        void rollback() { for (int i = 0; i < maps.size(); i++) { java.util.Set<Object> had = keys.get(i); maps.get(i).keySet().removeIf(k -> !had.contains(k)); } }
    }

    private static final java.util.regex.Pattern RESOURCE_ID = java.util.regex.Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    /** Why the client would reject this items-file case, or null: every model id must be a valid resource location
     *  whose file exists in the pack (for our namespace), a composite must list models, a select case needs a when. */
    private String caseProblem(JsonElement e) {
        if (e == null) return null;
        if (e.isJsonArray()) { for (JsonElement x : e.getAsJsonArray()) { String p = caseProblem(x); if (p != null) return p; } return null; }
        if (!e.isJsonObject()) return null;
        JsonObject o = e.getAsJsonObject();
        if (o.has("model") && o.get("model").isJsonPrimitive()) {
            String id = o.get("model").getAsString();
            if (!RESOURCE_ID.matcher(id).matches()) return "model id '" + id + "' has characters the client rejects";
            if (id.startsWith(NS + ":item/") && !files.containsKey("assets/" + NS + "/models/item/" + id.substring(NS.length() + 6) + ".json")) return "model '" + id + "' is not in the pack";
        }
        if (o.has("type") && "minecraft:composite".equals(str(o.get("type"), "")) && (!o.has("models") || !o.get("models").isJsonArray() || o.getAsJsonArray("models").isEmpty())) return "a composite without models";
        for (var en : o.entrySet()) { String p = caseProblem(en.getValue()); if (p != null) return p; }
        return null;
    }

    // ------------------------------------------------------------------ placeholders

    private void placeholder(File dir, String name, String kind) throws IOException {
        JsonObject model = new JsonObject();
        JsonObject tex = new JsonObject();
        JsonArray elements = new JsonArray();
        switch (kind) {
            case "crater" -> {
                File custom = new File(dir, name + ".png");
                byte[] png = custom.exists() ? Files.readAllBytes(custom.toPath()) : craterPng();
                files.put("assets/" + NS + "/textures/item/" + path(name) + ".png", png);
                animatedTexture(custom, png, "assets/" + NS + "/textures/item/" + path(name) + ".png", null);
                tex.addProperty("0", NS + ":item/" + path(name));
                tex.addProperty("particle", NS + ":item/" + path(name));
                elements.add(cube(new double[]{0, 0, 7.9}, new double[]{16, 16, 8.1}, "#0", new double[]{0, 0, 16, 16}, null));
            }
            case "mag" -> {
                tex.addProperty("0", "minecraft:block/iron_block");
                tex.addProperty("particle", "minecraft:block/iron_block");
                elements.add(cube(new double[]{6.5, 3, 7}, new double[]{9.5, 13, 9}, "#0", new double[]{0, 0, 4, 10}, null));
            }
            case "casing" -> {
                tex.addProperty("0", "minecraft:block/raw_gold_block");
                tex.addProperty("particle", "minecraft:block/raw_gold_block");
                elements.add(cube(new double[]{7.4, 7, 6}, new double[]{8.6, 8.2, 10}, "#0", new double[]{0, 0, 2, 5}, null));
            }
            case "grenade" -> {
                tex.addProperty("0", "minecraft:block/deepslate");
                tex.addProperty("1", "minecraft:block/iron_block");
                tex.addProperty("particle", "minecraft:block/deepslate");
                elements.add(cube(new double[]{6, 4, 6}, new double[]{10, 10, 10}, "#0", new double[]{0, 0, 4, 6}, null));
                elements.add(cube(new double[]{7, 10, 7}, new double[]{9, 12, 9}, "#1", new double[]{0, 0, 2, 2}, null));
                elements.add(cube(new double[]{9, 10.5, 7.5}, new double[]{11.5, 11.5, 8.5}, "#1", new double[]{0, 0, 3, 1}, null));
            }
            case "ammo" -> {
                tex.addProperty("0", "minecraft:block/gold_block");
                tex.addProperty("particle", "minecraft:block/gold_block");
                elements.add(cube(new double[]{7, 5, 7.5}, new double[]{9, 11, 8.5}, "#0", new double[]{0, 0, 2, 6}, null));
            }
            case "attachment" -> {   // 0.38: a short tube around the centre until the real .bbmodel arrives
                tex.addProperty("0", "minecraft:block/polished_blackstone");
                tex.addProperty("particle", "minecraft:block/polished_blackstone");
                elements.add(cube(new double[]{6.5, 6.5, 4}, new double[]{9.5, 9.5, 12}, "#0", new double[]{0, 0, 3, 8}, null));
            }
            case "helmet" -> {   // 0.38: a dome on the head until the real .bbmodel arrives (Display > Head places a real one)
                tex.addProperty("0", "minecraft:block/polished_blackstone");
                tex.addProperty("particle", "minecraft:block/polished_blackstone");
                elements.add(cube(new double[]{3.5, 7.5, 3.5}, new double[]{12.5, 13, 12.5}, "#0", new double[]{0, 0, 9, 6}, null));
                elements.add(cube(new double[]{3, 7, 2}, new double[]{13, 8.5, 13}, "#0", new double[]{0, 6, 10, 8}, null));
            }
            case "shield" -> {   // 0.38: a plain board with a handle, 12 x 20 px, until the real .bbmodel arrives
                tex.addProperty("0", "minecraft:block/iron_block");
                tex.addProperty("1", "minecraft:block/polished_blackstone");
                tex.addProperty("particle", "minecraft:block/iron_block");
                elements.add(cube(new double[]{2, -2, 7.5}, new double[]{14, 18, 8.5}, "#0", new double[]{0, 0, 12, 16}, null));
                elements.add(cube(new double[]{7, 6, 8.5}, new double[]{9, 10, 10.5}, "#1", new double[]{0, 0, 2, 4}, null));
            }
            default -> {
                tex.addProperty("0", "minecraft:block/polished_blackstone");
                tex.addProperty("1", "minecraft:block/iron_block");
                tex.addProperty("particle", "minecraft:block/polished_blackstone");
                elements.add(cube(new double[]{7, 7, -2}, new double[]{9, 10, 16}, "#0", new double[]{0, 0, 2, 16}, null));    // body
                elements.add(cube(new double[]{7.3, 3, 10}, new double[]{8.7, 7, 12.5}, "#1", new double[]{0, 0, 2, 4}, null)); // grip
                elements.add(cube(new double[]{7.5, 8.5, -6}, new double[]{8.5, 9.5, -2}, "#1", new double[]{0, 0, 1, 4}, null)); // barrel
            }
        }
        model.add("textures", tex);
        model.add("elements", elements);
        model.add("display", defaultDisplay(1.0));
        put("assets/" + NS + "/models/item/" + path(name) + ".json", GSON.toJson(model));
        cmdToModel.put(name, path(name));
        if (kind.equals("gun") && currentGun != null && registry.armsEnabled(currentGun)) armsVariant(name, path(name), model);
    }

    /** The skin-tinted arm quads as ONE shared model per gun (<path>_arms.json); every frame of the gun is shown
     *  in first person as a composite of [frame, arms], so the arms are not duplicated into hundreds of frames. */
    private void armsVariant(String cmd, String mpath, JsonObject model) {
        String armsPath = mpath + "_arms";
        if (currentGun != null) {
            String gunPath = path(currentGun.model());
            armsPath = gunPath + "_arms";
            if (!files.containsKey("assets/" + NS + "/models/item/" + armsPath + ".json")) {
                JsonObject arms = new JsonObject();
                JsonObject tex = new JsonObject();
                tex.addProperty("skin", NS + ":item/arm_pixel");
                tex.addProperty("particle", NS + ":item/arm_pixel");
                arms.add("textures", tex);
                JsonArray elements = new JsonArray();
                int tint = armElements(elements, 0, true, armCfg("right"));
                if (registry.leftArm(currentGun)) tint = armElements(elements, tint, false, armCfg("left"));
                arms.add("elements", elements);
                arms.add("display", model.has("display") ? model.getAsJsonObject("display").deepCopy() : defaultDisplay(1.0));
                put("assets/" + NS + "/models/item/" + armsPath + ".json", GSON.toJson(arms));
                armTintCount.put(armsPath, tint);
            }
        }
        // The whole-gun (root bone) motion lives in each frame's display transform; the arms must follow it, so each
        // frame gets a tiny wrapper model: parent = the shared arms geometry, display = that frame's display.
        if (model.has("display")) {
            JsonObject wrap = new JsonObject();
            wrap.addProperty("parent", NS + ":item/" + armsPath);
            wrap.add("display", model.getAsJsonObject("display").deepCopy());
            String wrapPath = mpath + "_arms";
            if (!wrapPath.equals(armsPath)) put("assets/" + NS + "/models/item/" + wrapPath + ".json", GSON.toJson(wrap));
            fpVariant.put(cmd, wrapPath);
        } else {
            fpVariant.put(cmd, armsPath);
        }
        fpTints.put(cmd, armTintCount.getOrDefault(armsPath, 0));
    }
    private final Map<String, Integer> armTintCount = new LinkedHashMap<>();

    private org.bukkit.configuration.ConfigurationSection armCfg(String side) {
        if (currentGun != null && currentGun.arms() != null && currentGun.arms().getConfigurationSection(side) != null) return currentGun.arms().getConfigurationSection(side);
        return plugin.getConfig().getConfigurationSection("arms." + side);
    }

    /** One thin quad per skin pixel on the visible faces of a 4x12x4 arm box: hand end at `pos`, extending 12 px
     *  up its own axis, rotated about `pos` (snapped to one Java axis / 22.5 steps). Returns the next tint index. */
    private int armElements(JsonArray elements, int tint, boolean right, org.bukkit.configuration.ConfigurationSection cfg) {
        double[] pos = cfg == null ? new double[]{right ? 10.5 : 5.5, 1, 11.5} : list3(cfg, "pos", new double[]{right ? 10.5 : 5.5, 1, 11.5});
        double[] rot = cfg == null ? new double[]{-45, 0, 0} : list3(cfg, "rotation", new double[]{-45, 0, 0});
        int axis = 0;
        for (int i = 1; i < 3; i++) if (Math.abs(rot[i]) > Math.abs(rot[axis])) axis = i;
        double angle = Math.max(-45, Math.min(45, Math.round(rot[axis] / 22.5) * 22.5));
        JsonObject rotation = null;
        if (angle != 0) {
            rotation = new JsonObject();
            rotation.add("origin", arr(pos));
            rotation.addProperty("axis", axis == 0 ? "x" : axis == 1 ? "y" : "z");
            rotation.addProperty("angle", angle);
        }
        double x0 = pos[0] - 2, y0 = pos[1], z0 = pos[2] - 2;   // box x0..x0+4, y0..y0+12 (hand at y0), z0..z0+4
        for (ArmSkin.Pixel px : ArmSkin.pixels(right)) {
            int c = px.col(), r = px.row();
            double[] from, to; String dir;
            switch (px.face()) {
                case "front" -> { from = new double[]{x0 + c, y0 + 11 - r, z0 - 0.01}; to = new double[]{x0 + c + 1, y0 + 12 - r, z0 + 0.0}; dir = "north"; }
                case "back"  -> { from = new double[]{x0 + 3 - c, y0 + 11 - r, z0 + 4}; to = new double[]{x0 + 4 - c, y0 + 12 - r, z0 + 4.01}; dir = "south"; }
                case "outer" -> { if (right) { from = new double[]{x0 + 4, y0 + 11 - r, z0 + c}; to = new double[]{x0 + 4.01, y0 + 12 - r, z0 + c + 1}; dir = "east"; }
                                  else       { from = new double[]{x0 - 0.01, y0 + 11 - r, z0 + 3 - c}; to = new double[]{x0, y0 + 12 - r, z0 + 4 - c}; dir = "west"; } }
                case "inner" -> { if (right) { from = new double[]{x0 - 0.01, y0 + 11 - r, z0 + 3 - c}; to = new double[]{x0, y0 + 12 - r, z0 + 4 - c}; dir = "west"; }
                                  else       { from = new double[]{x0 + 4, y0 + 11 - r, z0 + c}; to = new double[]{x0 + 4.01, y0 + 12 - r, z0 + c + 1}; dir = "east"; } }
                default      -> { from = new double[]{x0 + c, y0 + 12, z0 + r}; to = new double[]{x0 + c + 1, y0 + 12.01, z0 + r + 1}; dir = "up"; }   // top (shoulder)
            }
            JsonObject e = new JsonObject();
            e.add("from", arr(from));
            e.add("to", arr(to));
            if (rotation != null) e.add("rotation", rotation);
            e.addProperty("shade", false);
            JsonObject faces = new JsonObject();
            JsonObject f = new JsonObject();
            f.add("uv", arr(0, 0, 16, 16));
            f.addProperty("texture", "#skin");
            f.addProperty("tintindex", tint);
            faces.add(dir, f);
            e.add("faces", faces);
            elements.add(e);
            tint++;
        }
        return tint;
    }

    private void icon(File dir, String model, String displayName, String id) throws IOException {
        String mp = path(model);
        File custom = new File(dir, model + "_icon.png");
        byte[] png = custom.exists() ? Files.readAllBytes(custom.toPath()) : labelPng(displayName, id);
        files.put("assets/" + NS + "/textures/item/icons/" + mp + ".png", png);
        JsonObject iconModel = new JsonObject();
        iconModel.addProperty("parent", "minecraft:item/generated");
        JsonObject tex = new JsonObject();
        tex.addProperty("layer0", NS + ":item/icons/" + mp);
        iconModel.add("textures", tex);
        put("assets/" + NS + "/models/item/" + mp + "_icon.json", GSON.toJson(iconModel));
        for (String cmd : new ArrayList<>(cmdToModel.keySet()))
            if (cmd.equals(model) || cmd.startsWith(model + "_")) iconOf.put(cmd, mp + "_icon");
    }

    /** A 64x64 label card: dark rounded background, the gun's name in big letters (fitted), a thin accent bar. */
    private byte[] labelPng(String displayName, String id) throws IOException {
        String text = displayName.replaceAll("&[0-9a-fk-or]", "").trim().toUpperCase(Locale.ROOT);
        if (text.isEmpty()) text = id.toUpperCase(Locale.ROOT);
        int size = 64;
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D gfx = img.createGraphics();
        gfx.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        gfx.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        gfx.setColor(new java.awt.Color(28, 30, 36, 235));
        gfx.fillRoundRect(2, 2, size - 4, size - 4, 12, 12);
        gfx.setColor(new java.awt.Color(90, 96, 110, 255));
        gfx.setStroke(new java.awt.BasicStroke(2f));
        gfx.drawRoundRect(2, 2, size - 4, size - 4, 12, 12);
        int accent = 0xE8A33D;
        try { accent = Integer.parseInt(plugin.getConfig().getString("icons.accent", "E8A33D").replace("#", ""), 16); } catch (NumberFormatException ignored) { }
        gfx.setColor(new java.awt.Color(accent));
        gfx.fillRoundRect(10, size - 14, size - 20, 4, 3, 3);
        // split long names onto two lines, fit the font
        String[] lines = text.length() > 9 && text.contains(" ") ? text.split(" ", 2) : new String[]{text};
        gfx.setColor(java.awt.Color.WHITE);
        float fs = lines.length == 1 ? 22f : 16f;
        java.awt.Font font = new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, (int) fs);
        for (int i = 0; i < 12; i++) {
            font = font.deriveFont(fs);
            java.awt.FontMetrics fm = gfx.getFontMetrics(font);
            int w = 0; for (String l : lines) w = Math.max(w, fm.stringWidth(l));
            if (w <= size - 12) break;
            fs -= 1.5f;
        }
        gfx.setFont(font);
        java.awt.FontMetrics fm = gfx.getFontMetrics();
        int lineH = fm.getAscent() + 1;
        int totalH = lineH * lines.length;
        int y = (size - 10) / 2 - totalH / 2 + fm.getAscent() - 1;
        for (String l : lines) { gfx.drawString(l, (size - fm.stringWidth(l)) / 2, y); y += lineH; }
        gfx.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] whitePng() throws IOException {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) img.setRGB(x, y, 0xFFFFFFFF);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static JsonObject cube(double[] from, double[] to, String texture, double[] uv, JsonObject rotation) {
        JsonObject e = new JsonObject();
        e.add("from", arr(from));
        e.add("to", arr(to));
        if (rotation != null) e.add("rotation", rotation);
        JsonObject faces = new JsonObject();
        for (String f : new String[]{"north", "south", "east", "west", "up", "down"}) {
            JsonObject face = new JsonObject();
            face.add("uv", arr(uv));
            face.addProperty("texture", texture);
            faces.add(f, face);
        }
        e.add("faces", faces);
        return e;
    }

    private byte[] flashPng() throws IOException {
        double brightness = Math.max(0.1, Math.min(1.0, plugin.getConfig().getDouble("flash.brightness", 0.65)));
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
            double d = Math.hypot(x - 7.5, y - 7.5) / 7.5;
            int a = d > 1 ? 0 : (int) (255 * brightness * Math.pow(1 - d, 1.8));
            int g = 170 + (int) (60 * (1 - d)), b = (int) (70 * (1 - d));
            img.setRGB(x, y, (a << 24) | (255 << 16) | (g << 8) | b);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** A splatter: a few dark-red blobs with drips, transparent elsewhere. */
    private static byte[] craterPng() throws IOException {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
            double d = Math.hypot(x - 7.5, y - 7.5) / 7.5;
            int a = d > 1 ? 0 : (int) (200 * (1 - d * d));
            int v = 20 + (int) (30 * d);
            img.setRGB(x, y, (a << 24) | (v << 16) | (v << 8) | v);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static JsonArray arr(double... v) {
        JsonArray a = new JsonArray();
        for (double d : v) a.add(Math.round(d * 1000.0) / 1000.0);
        return a;
    }

    private static JsonObject transform(double[] rot, double[] tr, double[] sc) {
        JsonObject o = new JsonObject();
        o.add("rotation", arr(rot));
        o.add("translation", arr(tr));
        o.add("scale", arr(sc));
        return o;
    }

    private static JsonObject defaultDisplay(double s) {
        JsonObject d = new JsonObject();
        d.add("firstperson_righthand", transform(new double[]{0, 0, 0}, new double[]{1, 1, 1}, new double[]{0.55 * s, 0.55 * s, 0.55 * s}));
        d.add("firstperson_lefthand", transform(new double[]{0, 0, 0}, new double[]{1, 1, 1}, new double[]{0.55 * s, 0.55 * s, 0.55 * s}));
        d.add("thirdperson_righthand", transform(new double[]{0, 0, 0}, new double[]{0, 2, 1}, new double[]{0.5 * s, 0.5 * s, 0.5 * s}));
        d.add("thirdperson_lefthand", transform(new double[]{0, 0, 0}, new double[]{0, 2, 1}, new double[]{0.5 * s, 0.5 * s, 0.5 * s}));
        d.add("gui", transform(new double[]{30, 135, 0}, new double[]{0, 0, 0}, new double[]{0.6 * s, 0.6 * s, 0.6 * s}));
        d.add("ground", transform(new double[]{0, 0, 0}, new double[]{0, 2, 0}, new double[]{0.4 * s, 0.4 * s, 0.4 * s}));
        d.add("fixed", transform(new double[]{0, 0, 0}, new double[]{0, 0, 0}, new double[]{0.7 * s, 0.7 * s, 0.7 * s}));
        return d;
    }

    // ------------------------------------------------------------------ bbmodel conversion

    private static final class Bone {
        String uuid, name; double[] origin = {0, 0, 0}; double[] rotation = {0, 0, 0};
        Bone parent; List<Bone> children = new ArrayList<>(); List<String> elements = new ArrayList<>();
        boolean hidden;   // group hidden in Blockbench (eye icon)
    }

    private static final class Cube {
        String uuid, name = ""; double[] from, to, origin = {0, 0, 0}, rotation = {0, 0, 0}; double inflate = 0; JsonObject faces; Bone bone;
        boolean flash;   // a muzzle-flash cube modelled in the .bbmodel: hidden except on the flash frames
        boolean beam, lens;   // 0.38 flashlight: the beam cone (shown, full bright, only while the light is on) / the lens (full bright while on)
        boolean casing;  // the brass modelled in the .bbmodel (0.37): compiled into the gun's own casing model, left out of the rig
        int tint = -1;   // >= 0: a skin pixel quad (hands) - face texture #skin, this tint index
        boolean mirror, boxUv; double[] uvOffset = {0, 0};
    }

    private static final class Clip {
        String name; double length;
        final Map<String, List<Track.Key>> rotKeys = new HashMap<>(), posKeys = new HashMap<>(), scaleKeys = new HashMap<>();   // bone uuid -> keyframes (while parsing)
        final Map<String, Track> rot = new HashMap<>(), pos = new HashMap<>(), scale = new HashMap<>();                          // bone uuid -> sampled track
        void seal() {
            for (var e : rotKeys.entrySet()) rot.put(e.getKey(), new Track(e.getValue(), 0));
            for (var e : posKeys.entrySet()) pos.put(e.getKey(), new Track(e.getValue(), 0));
            for (var e : scaleKeys.entrySet()) scale.put(e.getKey(), new Track(e.getValue(), 1));
        }
        boolean animates(String uuid) { return rot.containsKey(uuid) || pos.containsKey(uuid) || scale.containsKey(uuid); }
        /** Every keyframe time of the clip (sorted, deduplicated): the moments the motion changes course. */
        java.util.TreeSet<Double> keyTimes() {
            java.util.TreeSet<Double> t = new java.util.TreeSet<>();
            for (Track tr : rot.values()) for (double x : tr.times()) t.add(x);
            for (Track tr : pos.values()) for (double x : tr.times()) t.add(x);
            for (Track tr : scale.values()) for (double x : tr.times()) t.add(x);
            return t;
        }
    }

    /** One Blockbench animation -> Clip: bone keyframes as tracks (rotation, position, scale) and its sound
     *  keyframes (Blockbench "Effects" animator) copied into the pack from models/sounds/<name>.ogg. */
    private Clip parseClip(File bb, String name, JsonObject a, List<String> clipSounds) throws IOException {
        Clip clip = new Clip();
        clip.name = str(a.get("name"), "anim");
        clip.length = num(a.get("length"), 0);
        if (a.has("animators")) for (var en : a.getAsJsonObject("animators").entrySet()) {
            JsonObject an = en.getValue().getAsJsonObject();
            if (!an.has("keyframes")) continue;
            for (JsonElement ke : an.getAsJsonArray("keyframes")) {
                JsonObject k = ke.getAsJsonObject();
                String ch = str(k.get("channel"), "");
                if (ch.equals("rotation")) clip.rotKeys.computeIfAbsent(en.getKey(), x -> new ArrayList<>()).add(trackKey(k));
                else if (ch.equals("position")) clip.posKeys.computeIfAbsent(en.getKey(), x -> new ArrayList<>()).add(trackKey(k));
                else if (ch.equals("scale")) clip.scaleKeys.computeIfAbsent(en.getKey(), x -> new ArrayList<>()).add(trackKey(k));
                else if (ch.equals("sound") && clipSounds != null) {
                    // {effect: "name", file: "C:\\Users\\...\\name.ogg"}: the audio is NOT inside the .bbmodel, so it is looked up
                    // by name among every .ogg under models/ (any folder). The stored path is the animator's own computer
                    // (usually Windows: backslashes, which are not separators here - that made every keyframe sound miss up
                    // to 0.33.1), so only its last part counts.
                    JsonArray dp = k.has("data_points") ? k.getAsJsonArray("data_points") : new JsonArray();
                    for (JsonElement de : dp) {
                        JsonObject d = de.getAsJsonObject();
                        String file = baseName(str(d.get("file"), ""));
                        String ev = baseName(str(d.get("effect"), ""));
                        String fileStem = file.replaceAll("(?i)\\.(ogg|wav|mp3|flac|m4a)$", ""), evStem = ev.replaceAll("(?i)\\.(ogg|wav|mp3|flac|m4a)$", "");
                        if (fileStem.isEmpty() && evStem.isEmpty()) continue;
                        // the file name wins (it is what the animator heard in Blockbench); the effect name is the fallback
                        File ogg = null;
                        String sname = null;
                        for (String cand : new String[]{fileStem, evStem}) {
                            if (cand.isEmpty()) continue;
                            String key = soundKey(cand);
                            File found = oggIndex(bb).get(key);
                            if (found != null) { ogg = found; sname = key; break; }
                            if (sname == null) sname = key;
                        }
                        if (ogg == null) {
                            String hint = file.toLowerCase(Locale.ROOT).matches(".*\\.(wav|mp3|flac|m4a)$") ? " (Minecraft plays only .ogg: convert " + file + " to " + sname + ".ogg)" : "";
                            if (clampNoted.add(name + "|snd|" + sname)) warnings.add(name + ": sound '" + (file.isEmpty() ? ev : file) + "' (animation '" + clip.name + "') not found - put " + sname + ".ogg anywhere under models/" + hint);
                            continue;
                        }
                        String spath = soundPathOf(bb, ogg);
                        files.put("assets/" + NS + "/sounds/" + spath + ".ogg", Files.readAllBytes(ogg.toPath()));
                        String event = spath.replace('/', '.');
                        soundEvents.computeIfAbsent(event, x -> new ArrayList<>());
                        if (!soundEvents.get(event).contains(spath)) soundEvents.get(event).add(spath);
                        sname = event;
                        long tick = Math.round(num(k.get("time"), 0) * 20);
                        clipSounds.add(tick + ":" + NS + ":" + sname);
                    }
                }
            }
        }
        clip.seal();
        return clip;
    }

    /** The last part of a path written on any system (Windows backslashes included). */
    static String baseName(String path) {
        String s = path.trim();
        int cut = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return cut >= 0 ? s.substring(cut + 1) : s;
    }

    /** How a sound name is matched: lower case, everything but a-z 0-9 _ turned into _. */
    static String soundKey(String stem) {
        return stem.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
    }

    private Map<String, File> oggIndex;

    /** Every .ogg under models/, by {@link #soundKey} of its file name (the first one found wins). */
    private Map<String, File> oggIndex(File bb) throws IOException {
        if (oggIndex != null) return oggIndex;
        oggIndex = new LinkedHashMap<>();
        File models = new File(plugin.getDataFolder(), "models");
        if (!models.isDirectory()) models = bb.getParentFile();
        try (var walk = Files.walk(models.toPath())) {
            for (var pth : walk.filter(x -> x.toString().toLowerCase(Locale.ROOT).endsWith(".ogg") && Files.isRegularFile(x)).sorted().toList()) {
                String n = pth.getFileName().toString();
                oggIndex.putIfAbsent(soundKey(n.substring(0, n.length() - 4)), pth.toFile());
            }
        }
        return oggIndex;
    }

    /** The pack path of an .ogg under models/, the same rule as the folder scan: models/sounds/x.ogg -> x, models/vfx/y.ogg -> vfx/y. */
    private String soundPathOf(File bb, File ogg) {
        File models = new File(plugin.getDataFolder(), "models");
        if (!models.isDirectory()) models = bb.getParentFile();
        String rel = models.toPath().relativize(ogg.toPath()).toString().replace(File.separatorChar, '/');
        rel = rel.substring(0, rel.length() - 4).toLowerCase(Locale.ROOT);
        if (rel.startsWith("sounds/")) rel = rel.substring(7);
        return String.join("/", java.util.Arrays.stream(rel.split("/")).map(x -> x.replaceAll("[^a-z0-9_]", "_")).toList());
    }

    /** A Blockbench keyframe -> Track key: first data point (x,y,z as numbers or numeric strings), its interpolation and bezier handles. */
    private static Track.Key trackKey(JsonObject k) {
        double[] v = new double[3];
        if (k.has("data_points") && k.get("data_points").isJsonArray() && !k.getAsJsonArray("data_points").isEmpty()) {
            JsonObject p = k.getAsJsonArray("data_points").get(0).getAsJsonObject();
            v[0] = num(p.get("x"), 0); v[1] = num(p.get("y"), 0); v[2] = num(p.get("z"), 0);
        }
        Track.Key key = new Track.Key(num(k.get("time"), 0), v, Track.mode(str(k.get("interpolation"), "linear")));
        if (key.mode == Track.Mode.BEZIER) {
            if (k.has("bezier_left_time")) key.leftTime = vec(k.get("bezier_left_time"));
            if (k.has("bezier_left_value")) key.leftValue = vec(k.get("bezier_left_value"));
            if (k.has("bezier_right_time")) key.rightTime = vec(k.get("bezier_right_time"));
            if (k.has("bezier_right_value")) key.rightValue = vec(k.get("bezier_right_value"));
        }
        return key;
    }

    private void convert(File bb, String name) throws IOException {
        JsonObject root = JsonParser.parseString(Files.readString(bb.toPath())).getAsJsonObject();
        final String mpath = path(name);
        int meshes = 0;
        int formatMajor = 4;
        if (root.has("meta") && root.getAsJsonObject("meta").has("format_version")) {
            try { formatMajor = Integer.parseInt(str(root.getAsJsonObject("meta").get("format_version"), "4").split("\\.")[0].trim()); } catch (NumberFormatException ignored) { }
        }
        animRotSign = signConfig("anim.rotation-sign", formatMajor >= 5 ? new double[]{1, 1, 1} : new double[]{-1, -1, 1});
        animPosSign = signConfig("anim.position-sign", formatMajor >= 5 ? new double[]{1, 1, 1} : new double[]{-1, 1, 1});
        if (root.has("animations") && root.get("animations").isJsonArray() && root.getAsJsonArray("animations").size() > 0)
            report.add(name + ": Blockbench format " + formatMajor + ".x - animation rotation sign " + java.util.Arrays.toString(animRotSign) + ", position sign " + java.util.Arrays.toString(animPosSign));
        if (!mpath.equals(name)) warnings.add("'" + name + "' is not a valid model path - files written as '" + mpath + "' (the custom_model_data string stays '" + name + "')");
        double resW = 16, resH = 16;
        if (root.has("resolution")) {
            JsonObject r = root.getAsJsonObject("resolution");
            resW = num(r.get("width"), 16); resH = num(r.get("height"), 16);
        }
        // --- textures
        Map<String, Integer> texIndex = new HashMap<>();      // uuid / id -> index
        List<double[]> texRes = new ArrayList<>();
        List<BufferedImage> texImg = new ArrayList<>();
        List<Boolean> texSkin = new ArrayList<>();
        List<String> skinWords = lower(plugin.getConfig().getStringList("hands.texture-keywords"));
        if (skinWords.isEmpty()) skinWords = List.of("skin", "steve", "alex", "player", "template");
        JsonObject textures = new JsonObject();
        int ti = 0;
        if (root.has("textures")) for (JsonElement te : root.getAsJsonArray("textures")) {
            JsonObject t = te.getAsJsonObject();
            String tname = str(t.get("name"), "tex" + ti).replaceAll("\\.png$", "").replaceAll("[^a-z0-9_]", "_").toLowerCase(Locale.ROOT);
            String src = str(t.get("source"), "");
            BufferedImage img = null;
            if (src.contains("base64,")) {
                byte[] png = Base64.getDecoder().decode(src.substring(src.indexOf("base64,") + 7));
                putBytes("assets/" + NS + "/textures/item/" + mpath + "/" + tname + ".png", png);
                try { img = ImageIO.read(new java.io.ByteArrayInputStream(png)); } catch (Exception ignored) { }
                animatedTexture(new File(new File(plugin.getDataFolder(), "models"), name + "." + tname + ".png"), png, "assets/" + NS + "/textures/item/" + mpath + "/" + tname + ".png", t);
            } else {
                warnings.add(name + ": texture " + tname + " has no embedded image");
            }
            texImg.add(img);
            boolean skin = false;
            for (String w : skinWords) if (tname.contains(w)) skin = true;
            texSkin.add(skin && img != null);
            textures.addProperty(String.valueOf(ti), NS + ":item/" + mpath + "/" + tname);
            if (ti == 0) textures.addProperty("particle", NS + ":item/" + mpath + "/" + tname);
            texIndex.put(str(t.get("uuid"), "u" + ti), ti);
            texIndex.put(str(t.get("id"), String.valueOf(ti)), ti);
            texRes.add(new double[]{ num(t.get("uv_width"), resW), num(t.get("uv_height"), resH) });
            ti++;
        }
        if (ti == 0) { textures.addProperty("0", "minecraft:block/iron_block"); textures.addProperty("particle", "minecraft:block/iron_block"); texRes.add(new double[]{resW, resH}); texImg.add(null); texSkin.add(false); }

        // --- cubes
        Map<String, Cube> cubes = new LinkedHashMap<>();
        if (root.has("elements")) for (JsonElement ee : root.getAsJsonArray("elements")) {
            JsonObject e = ee.getAsJsonObject();
            if (e.has("visibility") && !e.get("visibility").getAsBoolean() && !plugin.getConfig().getBoolean("pack.include-hidden-cubes", false)) { hiddenSkipped++; continue; }
            if (e.has("type") && "mesh".equals(str(e.get("type"), "cube"))) {
                // A Blockbench MESH (cylinder wheels, bevelled parts...): Java item models cannot hold it. Approximate
                // it by its bounding box so the part at least exists, and say so.
                Cube m = meshBox(e, cubes.size());
                if (m != null) { cubes.put(m.uuid, m); meshes++; }
                continue;
            }
            if (e.has("type") && !"cube".equals(str(e.get("type"), "cube"))) continue;
            Cube c = new Cube();
            c.uuid = str(e.get("uuid"), "e" + cubes.size());
            c.name = str(e.get("name"), "");
            c.mirror = e.has("mirror_uv") && e.get("mirror_uv").isJsonPrimitive() && e.get("mirror_uv").getAsBoolean();
            c.boxUv = e.has("box_uv") ? e.get("box_uv").getAsBoolean() : (root.has("meta") && root.getAsJsonObject("meta").has("box_uv") && root.getAsJsonObject("meta").get("box_uv").getAsBoolean());
            if (e.has("uv_offset") && e.get("uv_offset").isJsonArray()) { JsonArray u = e.getAsJsonArray("uv_offset"); c.uvOffset = new double[]{ num(u.get(0), 0), num(u.get(1), 0) }; }
            c.from = vec(e.get("from")); c.to = vec(e.get("to"));
            if (e.has("origin")) c.origin = vec(e.get("origin"));
            if (e.has("inflate")) c.inflate = num(e.get("inflate"), 0);
            if (e.has("rotation")) c.rotation = vec(e.get("rotation"));
            c.faces = e.has("faces") ? e.getAsJsonObject("faces") : new JsonObject();
            cubes.put(c.uuid, c);
        }
        if (meshes > 0) warnings.add(name + ": " + meshes + " MESH element(s) replaced by their bounding boxes - Java item models only hold cubes; rebuild wheels/round parts from cubes for the real shape");
        if (cubes.isEmpty()) throw new IOException("no cube elements");
        // --- bones
        List<Bone> top = new ArrayList<>();
        Map<String, Bone> bones = new HashMap<>();
        Map<String, JsonObject> groupTable = groupTable(root);
        if (root.has("outliner")) for (JsonElement oe : root.getAsJsonArray("outliner")) parseOutliner(oe, null, top, bones, cubes, groupTable);
        int flashCubes = 0;
        for (Cube c : cubes.values()) {
            boolean fl = isFlashName(c.name);
            for (Bone w = c.bone; w != null && !fl; w = w.parent) fl = isFlashName(w.name);
            c.flash = fl;
            if (fl) flashCubes++;
        }
        if (flashCubes > 0) report.add(name + ": muzzle flash taken from the model (" + flashCubes + " cube(s) named flash)");
        int beamCubes = 0, lensCubes = 0;
        for (Cube c : cubes.values()) {
            boolean bm = isBeamName(c.name), ln = isLensName(c.name);
            for (Bone w = c.bone; w != null && !bm && !ln; w = w.parent) { bm = isBeamName(w.name); ln = !bm && isLensName(w.name); }
            c.beam = bm && !c.flash; c.lens = ln && !bm && !c.flash;
            if (c.beam) beamCubes++; if (c.lens) lensCubes++;
        }
        if (beamCubes + lensCubes > 0) report.add(name + ": flashlight parts - " + beamCubes + " beam cube(s) (shown while on, full bright), " + lensCubes + " lens cube(s) (full bright while on)");
        // --- 0.37: the brass modelled inside the gun (a bone / cubes named shell_casing, bullet_casing, casing, shell...)
        // becomes the gun's own casing item and is left out of the rig; the barrel / shell_eject reference points come from
        // the file's locators (or an empty bone of that name, as gun packs made for other systems have)
        int casingCubes = 0;
        if (plugin.getConfig().getBoolean("casings.from-model", true)) for (Cube c : cubes.values()) {
            boolean cs = BBModelLocatorAndVFXCompiler.isCasingName(c.name);
            for (Bone w = c.bone; w != null && !cs; w = w.parent) cs = BBModelLocatorAndVFXCompiler.isCasingName(w.name);
            c.casing = cs && !c.flash;
            if (c.casing) casingCubes++;
        }
        List<BBModelLocatorAndVFXCompiler.Locator> locators = new ArrayList<>();
        if (plugin.getConfig().getBoolean("locators.enabled", true)) {
            for (var l : BBModelLocatorAndVFXCompiler.parseLocators(root)) if (l.role != null) locators.add(l);
            java.util.Set<WeaponBallisticsOriginSolver.Role> have = new java.util.HashSet<>();
            for (var l : locators) have.add(l.role);
            Map<String, String> boneNames = new LinkedHashMap<>(); Map<String, double[]> boneOrigins = new HashMap<>(); Map<String, Integer> cubeCount = new HashMap<>();
            for (Bone b : bones.values()) { boneNames.put(b.uuid, b.name); boneOrigins.put(b.uuid, b.origin); }
            for (Cube c : cubes.values()) for (Bone w = c.bone; w != null; w = w.parent) cubeCount.merge(w.uuid, 1, Integer::sum);
            locators.addAll(BBModelLocatorAndVFXCompiler.emptyBoneLocators(boneNames, boneOrigins, cubeCount, have));
            if (!have.contains(WeaponBallisticsOriginSolver.Role.SHELL_EJECT) && casingCubes > 0) {
                // no port locator but brass in the model: the casings leave from where the modeller put the brass
                for (Cube c : cubes.values()) if (c.casing) {
                    var l = new BBModelLocatorAndVFXCompiler.Locator();
                    Bone cb = c.bone; while (cb != null && !BBModelLocatorAndVFXCompiler.isCasingName(cb.name)) cb = cb.parent;
                    l.uuid = cb != null ? cb.uuid : c.uuid; l.name = cb != null ? cb.name : c.name; l.parentUuid = cb != null ? cb.uuid : (c.bone != null ? c.bone.uuid : null);
                    l.position = cb != null ? cb.origin.clone() : new double[]{(c.from[0] + c.to[0]) / 2, (c.from[1] + c.to[1]) / 2, (c.from[2] + c.to[2]) / 2};
                    l.role = WeaponBallisticsOriginSolver.Role.SHELL_EJECT; l.fromBone = true;
                    locators.add(l); have.add(l.role);
                    break;
                }
            }
            if (!locators.isEmpty()) report.add(name + ": locators " + locators + " (barrel = where shots and the flash leave, shell_eject = where the brass pops out; carried through the rig's live pose)");
            else report.add(name + ": no barrel / shell_eject locator in the model - guns.yml muzzle: / eject: offsets are used (add a Blockbench locator named barrel and one named shell_eject to the model to place them exactly)");
        }

        // --- hands with the player's skin: cubes in groups named hand/arm whose faces use a "skin" texture are
        // exploded into one quad per skin pixel (tinted from custom_model_data.colors); "_slim" groups form the
        // slim variant, chosen per player with custom_model_data flag 0.
        List<String> handWords = lower(plugin.getConfig().getStringList("hands.group-keywords"));
        if (handWords.isEmpty()) handWords = List.of("hand", "arm");
        Map<String, Cube> plainCubes = new LinkedHashMap<>(), classicCubes = new LinkedHashMap<>(), slimCubes = new LinkedHashMap<>();
        List<int[]> orderC = new ArrayList<>(), orderS = new ArrayList<>();
        boolean hasHands = false, hasSlim = false;
        int remapped = 0, sleeves = 0, remapCapped = 0;
        if (plugin.getConfig().getBoolean("hands.enabled", true)) {
            boolean autoRemap = plugin.getConfig().getBoolean("hands.auto-remap", true), sleeveLayer = plugin.getConfig().getBoolean("hands.sleeve-layer", true);
            // the gun's centre (hand cubes left out): the end of an arm nearer to it is the hand end (BBModelHandSkinCompiler.orient)
            double[] gunCentre = null; int gunCubes = 0;
            for (Cube c : cubes.values()) {
                boolean hand = BBModelHandSkinCompiler.isHandBoneName(c.name, handWords);
                for (Bone w = c.bone; w != null && !hand; w = w.parent) hand = BBModelHandSkinCompiler.isHandBoneName(w.name, handWords);
                if (hand) continue;
                if (gunCentre == null) gunCentre = new double[3];
                for (int i = 0; i < 3; i++) gunCentre[i] += (c.from[i] + c.to[i]) / 2;
                gunCubes++;
            }
            if (gunCentre != null) for (int i = 0; i < 3; i++) gunCentre[i] /= gunCubes;
            int templateIdx = -1;   // a virtual 64x64 skin template for hands textured from the gun's own atlas
            // TaCZ-style EMPTY hand bones (lefthand / righthand hold no cubes: the mod drew the player's arm there): opt-in,
            // a 4x12x4 arm box is modelled at the bone - its origin is the shoulder pivot and the arm hangs along the bone's
            // local -Y (hands.empty-bone-arm: shoulder), or the origin is the hand and the arm runs up local +Y (hand)
            String emptyMode = plugin.getConfig().getString("hands.empty-bone-arm", "off").toLowerCase(Locale.ROOT);
            if (autoRemap && !emptyMode.equals("off") && !emptyMode.equals("false")) {
                int made = 0;
                for (Bone b : new ArrayList<>(bones.values())) {
                    if (!BBModelHandSkinCompiler.isHandBoneName(b.name, handWords) || countCubes(b) > 0) continue;
                    boolean under = false; for (Bone w = b.parent; w != null; w = w.parent) if (BBModelHandSkinCompiler.isHandBoneName(w.name, handWords)) under = true;
                    if (under) continue;
                    Cube arm = new Cube();
                    arm.uuid = "__arm_" + b.uuid; arm.name = b.name + "_arm"; arm.bone = b; arm.origin = b.origin.clone();
                    double[] o = b.origin; boolean hand = emptyMode.startsWith("hand");
                    arm.from = new double[]{o[0] - 2, hand ? o[1] : o[1] - 12, o[2] - 2};
                    arm.to = new double[]{o[0] + 2, hand ? o[1] + 12 : o[1], o[2] + 2};
                    arm.faces = new JsonObject();
                    for (String f : FACE) { JsonObject face = new JsonObject(); face.add("uv", arr(0, 0, 4, 4)); face.addProperty("texture", "#0"); arm.faces.add(f, face); }
                    cubes.put(arm.uuid, arm); b.elements.add(arm.uuid);
                    made++;
                }
                if (made > 0) report.add(name + ": " + made + " arm box(es) modelled at empty hand bone(s) (hands.empty-bone-arm: " + emptyMode + ")");
            }
            for (Cube c : new ArrayList<>(cubes.values())) {
                List<String> chain = new ArrayList<>(); chain.add(c.name);
                for (Bone w = c.bone; w != null; w = w.parent) chain.add(w.name);
                boolean handLoose = false, handBone = false, slim = false;
                for (String nm : chain) {
                    if (BBModelHandSkinCompiler.isHandName(nm, handWords)) handLoose = true;      // "hand"/"arm" anywhere in a name (the old rule, with a skin texture)
                    if (BBModelHandSkinCompiler.isHandBoneName(nm, handWords)) handBone = true;   // a bone that IS a hand ("left_hand", not "gun_and_righthand")
                    if (nm != null && nm.toLowerCase(Locale.ROOT).contains("slim")) slim = true;
                }
                boolean usesSkin = false;
                for (String f : FACE) if (c.faces.has(f)) { Integer idx = texIdx(c.faces.getAsJsonObject(f), texIndex); if (idx != null && idx < texSkin.size() && texSkin.get(idx)) usesSkin = true; }
                boolean hand = usesSkin ? (handLoose || handBone) : (handBone && autoRemap);
                int maxPixels = plugin.getConfig().getInt("hands.max-skin-pixels", 3000);
                if (hand && !usesSkin && orderC.size() + orderS.size() >= maxPixels) {
                    if (remapCapped++ == 0) warnings.add(name + ": hands.max-skin-pixels (" + maxPixels + ") reached - further hand cubes keep their own texture (model the hands as single arm boxes, or raise the limit)");
                    hand = false;
                }
                if (!hand) { plainCubes.put(c.uuid, c); classicCubes.put(c.uuid, c); slimCubes.put(c.uuid, c); continue; }
                Cube sleeve = null;
                if (!usesSkin) {
                    // hands painted from the gun's atlas (TaCZ exports...): re-point every face at the arm region of a 64x64 skin
                    if (templateIdx < 0) { templateIdx = texImg.size(); texImg.add(BBModelHandSkinCompiler.template()); texSkin.add(true); texRes.add(new double[]{64, 64}); texIndex.put("skin_template_" + templateIdx, templateIdx); }
                    String tref = "skin_template_" + templateIdx;
                    BBModelHandSkinCompiler.Side side = BBModelHandSkinCompiler.sideOf(chain);
                    BBModelHandSkinCompiler.Orientation o = BBModelHandSkinCompiler.orient(c.from, c.to, gunCentre, side);
                    boolean sleeveCube = false; for (String nm : chain) if (BBModelHandSkinCompiler.isSleeveName(nm)) sleeveCube = true;
                    JsonObject original = c.faces;
                    c.faces = BBModelHandSkinCompiler.remapFaces(original, o, side, slim, sleeveCube, tref, c.from, c.to);
                    remapped++;
                    if (sleeveLayer && !sleeveCube) {
                        // the skin's second layer, a quarter pixel out - a player without a sleeve shows skin there (ArmSkin.colorsFor)
                        sleeve = new Cube();
                        sleeve.uuid = c.uuid + "_sleeve"; sleeve.name = c.name + "_sleeve"; sleeve.bone = c.bone; sleeve.origin = c.origin; sleeve.rotation = c.rotation;
                        sleeve.from = c.from; sleeve.to = c.to; sleeve.inflate = c.inflate + 0.25; sleeve.mirror = c.mirror; sleeve.boxUv = c.boxUv; sleeve.uvOffset = c.uvOffset;
                        sleeve.faces = BBModelHandSkinCompiler.remapFaces(original, o, side, slim, true, tref, c.from, c.to);
                        sleeves++;
                    }
                }
                hasHands = true;
                if (slim) hasSlim = true;
                List<Cube> quads = explode(c, texIndex, texImg, texRes, slim ? orderS : orderC);
                for (Cube q : quads) (slim ? slimCubes : classicCubes).put(q.uuid, q);
                if (sleeve != null) for (Cube q : explode(sleeve, texIndex, texImg, texRes, slim ? orderS : orderC)) (slim ? slimCubes : classicCubes).put(q.uuid, q);
            }
            if (hasHands && !hasSlim) { slimCubes = classicCubes; orderS = orderC; }
            if (hasHands && hasSlim) {
                // classic variant must not contain slim quads and vice versa: the non-slim hand quads were added to
                // classicCubes only, slim ones to slimCubes only, shared plain cubes to both - already correct.
                // But slim hands usually sit INSIDE the classic hand box: make sure classic quads are not in slim.
            }
        }
        if (hasHands) {
            textures.addProperty("skin", NS + ":item/arm_pixel");
            skinOrder.put(name, new String[]{ joinPixels(orderC), joinPixels(orderS) });
            report.add(name + ": hands with player skin - " + orderC.size() + " classic / " + orderS.size() + " slim skin pixels" + (hasSlim ? "" : " (no _slim group: slim players get the classic hands)")
                + (remapped > 0 ? "; " + remapped + " hand cube(s) auto-remapped onto the skin's arm region" + (sleeves > 0 ? " + " + sleeves + " sleeve layer(s)" : "") : ""));
        }
        final boolean handsOn = hasHands, slimOn = hasSlim;
        final Map<String, Cube> cubesPlain = hasHands ? plainCubes : cubes, cubesC = classicCubes, cubesS = slimCubes;
        // The "display bone": per animation, the top-level group that is ANIMATED and holds the most cubes. Its motion
        // becomes the first-person display transform (exact). Guns whose animated root was not the biggest group
        // used to get their whole-gun motion baked into cubes (torn apart) - this picks the right bone per clip.
        final List<Bone> topBones = top;

        // --- scale to the Java range [-16, 32]
        double[] mn = {1e9, 1e9, 1e9}, mx = {-1e9, -1e9, -1e9};
        for (Cube c : cubes.values()) for (int i = 0; i < 3; i++) { mn[i] = Math.min(mn[i], Math.min(c.from[i], c.to[i])); mx[i] = Math.max(mx[i], Math.max(c.from[i], c.to[i])); }
        double extent = Math.max(mx[0] - mn[0], Math.max(mx[1] - mn[1], mx[2] - mn[2]));
        double scale = 1.0;
        double[] shift = {0, 0, 0};
        boolean outside = false;
        for (int i = 0; i < 3; i++) if (mn[i] < -16 || mx[i] > 32) outside = true;
        if (outside && extent > 0) {
            scale = Math.min(1.0, 46.0 / extent);
            for (int i = 0; i < 3; i++) shift[i] = 8 - ((mn[i] + mx[i]) / 2) * scale;
            warnings.add(name + ": geometry exceeds the Java model range, scaled by " + Math.round(scale * 100) / 100.0 + " (display scale compensated)");
        }
        final double S = scale; final double[] SH = shift;
        for (Cube c : cubes.values()) { c.from = fit(c.from, S, SH); c.to = fit(c.to, S, SH); c.origin = fit(c.origin, S, SH); }
        for (Bone b : bones.values()) b.origin = fit(b.origin, S, SH);
        for (var l : locators) if (!l.fromBone) l.position = fit(l.position, S, SH);   // 0.38: locators scale and shift with the model too (bone ones already did)
        // 0.38: an attachment model: its snap frame (the `attach` locator, or an empty bone of that name) and its own
        // barrel tip, both at rest in model pixels, go to anim-index.yml for the rig to snap it onto the weapon's mount
        if ("attachment".equals(currentKind)) {
            BBModelLocatorAndVFXCompiler.Locator snapL = null, tipL = null;
            for (var l : locators) { if (snapL == null && l.role == WeaponBallisticsOriginSolver.Role.ATTACH) snapL = l; if (tipL == null && l.role == WeaponBallisticsOriginSolver.Role.BARREL) tipL = l; }
            double[] snap = snapL == null ? new double[]{8, 8, 8, 1, 0, 0, 0, 1, 0, 0, 0, 1} : restFrame(snapL, bones);
            attachSnapIndex.put(name, snap);
            if (tipL != null) { double[] t = restFrame(tipL, bones); attachBarrelIndex.put(name, new double[]{t[0], t[1], t[2]}); }
            if (snapL == null) warnings.add(name + ": no `attach` locator in the attachment model - it is snapped onto the weapon by its centre (8,8,8); add a locator named attach at the connection point");
            report.add(name + ": attachment - snap " + (snapL == null ? "(centre)" : snapL.name + " [" + r1(snap[0]) + ", " + r1(snap[1]) + ", " + r1(snap[2]) + "]") + (tipL != null ? ", own barrel tip " + tipL.name : ""));
        }

        // --- display
        // 0.40: the fit moved the model's centre to (8,8,8) (shift SH) besides scaling it - a display translation written for the
        // original coordinates has to move by the same amount, turned and scaled like the model, or the whole gun lands off
        // its hand (the "entire model translated wrongly" of big TaCZ exports; 0.37-0.39 compensated the scale only)
        double[] fitShift = {SH[0] + 8 * (S - 1), SH[1] + 8 * (S - 1), SH[2] + 8 * (S - 1)};
        JsonObject display = displayFrom(root.has("display") ? root.getAsJsonObject("display") : new JsonObject(), 1.0 / scale, fitShift);   // the defaults get the shift too
        if (Math.abs(fitShift[0]) + Math.abs(fitShift[1]) + Math.abs(fitShift[2]) > 1e-6) report.add(name + ": fit shift " + r1(fitShift[0]) + ", " + r1(fitShift[1]) + ", " + r1(fitShift[2]) + " px folded into every display translation");
        org.bukkit.configuration.ConfigurationSection ov = displayOverride(name);
        if (ov != null) {
            for (String key : ov.getKeys(false)) {
                org.bukkit.configuration.ConfigurationSection t = ov.getConfigurationSection(key);
                if (t == null) continue;
                JsonObject cur = display.has(key) ? display.getAsJsonObject(key) : transform(new double[]{0, 0, 0}, new double[]{0, 0, 0}, new double[]{1, 1, 1});
                double[] r = list3(t, "rotation", vec(cur.get("rotation"))), tr = list3(t, "translation", vec(cur.get("translation"))), sc = list3(t, "scale", vec(cur.get("scale")));
                display.add(key, transform(r, tr, sc));
            }
        }
        JsonObject fpRaw = display.has("firstperson_righthand") ? display.getAsJsonObject("firstperson_righthand").deepCopy() : null;
        if (currentGun != null && registry.gunBase() == org.bukkit.Material.CROSSBOW && plugin.getConfig().getBoolean("display.crossbow-compensate", true))
            { compensateCrossbowPose(display); }
        double[] flashAt = flashSpot(name, cubes);

        // --- rest model
        boolean composite = !plugin.getConfig().getString("anim.mode", "display").equalsIgnoreCase("baked");
        List<String> hideGroups = currentGun != null && currentGun.hideGroups() != null ? currentGun.hideGroups() : List.of();
        boolean arms = currentGun != null && registry.armsEnabled(currentGun) && !handsOn && !composite;

        // --- animations: parse every picked clip first. The BASE pose (an animation named static_idle / idle) is
        // layered under the rest model and under every frame - gun packs made for other systems hide spare
        // magazines, show the hands etc. with it, and without it every variant would be drawn at once.
        List<Map.Entry<String, Clip>> picked = new ArrayList<>();
        Map<String, List<String>> soundsOf = new HashMap<>();
        Clip base = null;
        boolean bakeUnknown = plugin.getConfig().getBoolean("anim.bake-unknown", false);
        List<String> unknown = new ArrayList<>();
        if (root.has("animations")) for (var pe : pickAnimations(name, root.getAsJsonArray("animations"))) {
            String key = pe.getKey();
            List<String> clipSounds = new ArrayList<>();
            Clip clip = parseClip(bb, name, pe.getValue().getAsJsonObject(), clipSounds);
            if (key.equals("base")) { base = clip; report.add(name + ": base pose '" + clip.name + "' layered under the rest model and every frame"); continue; }
            if (key.equals("aim_in") || key.equals("aim_out")) { report.add(name + ": animation '" + clip.name + "' not baked - aiming is one pose model shown client-side, not frames (only the 'aim' clip's end pose is used)"); continue; }
            if (!KNOWN_CLIPS.contains(key.replaceAll("_\\d+$", "")) && !bakeUnknown) { unknown.add(clip.name); continue; }
            picked.add(Map.entry(key, clip));
            soundsOf.put(key, clipSounds);
        }
        if (!unknown.isEmpty()) report.add(name + ": not baked (no clip plays them): " + unknown + " - name them after a clip (anim.names) or set anim.bake-unknown: true");
        List<Clip> clipList = new ArrayList<>();
        for (var pe : picked) clipList.add(pe.getValue());
        CompositeModel comp = composite ? new CompositeModel(name, mpath, cubes, cubesC, cubesS, bones, textures, display, texIndex, texRes, S, flashAt, handsOn, slimOn, hideGroups, base, clipList) : null;
        if (casingCubes > 0 && comp != null) casingModel(name, mpath, cubes, textures, texIndex, texRes, comp);
        // display mode: the first-person gun is a rig of client-side item_display entities (one per part, interpolated by
        // the client); the pack then holds only the part geometry, no frames at all. Config anim.mode: display, or per gun.
        String modeCfg = plugin.getConfig().getString("anim.mode", "display");
        if (currentGun != null && currentGun.animCfg() != null && currentGun.animCfg().contains("mode")) modeCfg = currentGun.animCfg().getString("mode", modeCfg);
        final boolean displayMode = composite && "display".equalsIgnoreCase(modeCfg) && currentGun != null;
        if (comp != null) {
            // the stack in the hand must never be drawn by the client's bobbing hand renderer: its own transforms get scale 0
            comp.hideFirst = displayMode && plugin.getConfig().getBoolean("sway.hide-vanilla.first-person", true);
            comp.hideThird = displayMode && plugin.getConfig().getBoolean("sway.hide-vanilla.third-person", false);
        }

        // --- rest model
        if (composite) {
            String primary = comp.emitPose(name, mpath, null, 0, false);
            cmdToModel.put(name, primary);   // a real model path is still needed for the report / validation
            report.add(name + ": composite mode - " + comp.partCount() + " part(s) for " + comp.animated.size() + " animated bone(s): " + comp.boneParts + " bone part(s), " + comp.displayParts + " display-rotated part(s) (cubes whose rotation is not one Java axis at a 22.5 step carry it in their display transform); " + comp.folded + " cube(s) of static groups folded into the animated bone above them" + (hiddenSkipped > 0 ? "; " + hiddenSkipped + " cube(s) hidden in Blockbench left out (pack.include-hidden-cubes: true keeps them)" : "") + (comp.hiddenByGroup > 0 ? "; " + comp.hiddenByGroup + " cube(s) left out by hide-groups" : "") + (comp.alwaysHidden > 0 ? "; " + comp.alwaysHidden + " cube(s) scaled to nothing by the base pose left out" : "") + (comp.casingLeftOut > 0 ? "; " + comp.casingLeftOut + " casing cube(s) compiled into the casing item instead" : ""));
            if (hiddenSkipped > 0) warnings.add(name + ": " + hiddenSkipped + " cube(s) are hidden in Blockbench (eye icon) and were left out - unhide them, or set pack.include-hidden-cubes: true");
            hiddenSkipped = 0;
            if (!comp.groupNames.isEmpty()) report.add(name + ": groups with cubes: " + comp.groupNames + "  (guns.yml  hide-groups: [name, ...]  leaves any of them out)");
        } else {
            JsonObject rest = bake(name, cubesPlain, bones, null, textures, texIndex, texRes, display, null, 0, S, null);
            put("assets/" + NS + "/models/item/" + mpath + ".json", GSON.toJson(rest));
            cmdToModel.put(name, mpath);
            if (arms) armsVariant(name, mpath, rest);
            if (handsOn) handVariants(name, mpath, cubesC, cubesS, slimOn, bones, null, textures, texIndex, texRes, display, null, 0, S, null);
        }

        if (displayMode) {
            exportDisplayPoses(name, comp, picked, soundsOf, fpRaw, locators, bones);
            report.add(name + ": DISPLAY mode - first person is a rig of " + comp.partCount() + " item_display part(s) interpolated by the client; no frames in the pack");
            return;
        }
        // --- frames. The server can change the held model once per tick, so a clip is sampled at 20 frames per
        // second at most (one per tick, plus the end pose); frames whose pose did not change from the previous one
        // are NOT written - the previous frame simply holds (frame-at in anim-index.yml says when each one starts).
        int frameTicks = Math.max(1, plugin.getConfig().getInt("anim.frame-ticks", 1));
        Map<String, int[]> clips = new LinkedHashMap<>();
        Map<String, List<Integer>> starts = new LinkedHashMap<>();
        for (var pe : picked) {
            String key = pe.getKey();
            Clip clip = pe.getValue();
            if (clips.containsKey(key)) { warnings.add(name + ": animation '" + clip.name + "' ignored - '" + key + "' already has one"); continue; }
            clipNameIndex.computeIfAbsent(name, x -> new LinkedHashMap<>()).put(key, clip.name);
            int maxFrames = Math.max(2, plugin.getConfig().getInt("anim.max-frames", 200));
            if (maxFrames == 120 && !plugin.getConfig().contains("anim.fps.default")) maxFrames = 200;   // the pre-0.21 default in an older config file
            if (currentGun != null && currentGun.animCfg() != null && currentGun.animCfg().contains("max-frames")) maxFrames = Math.max(2, currentGun.animCfg().getInt("max-frames"));
            int ticksTotal = Math.max(1, (int) Math.round(clip.length * 20.0));
            // frames per second: guns.yml anim.<clip>.fps, else config anim.fps.<clip> / anim.fps.default (20 = one per tick)
            String baseKey = key.replaceAll("_\\d+$", "");
            double fps = plugin.getConfig().getDouble("anim.fps.default", 20);
            if (plugin.getConfig().contains("anim.fps." + baseKey)) fps = plugin.getConfig().getDouble("anim.fps." + baseKey);
            else if (!plugin.getConfig().contains("anim.fps.default")) fps = baseKey.equals("inspect") ? 10 : 20;   // the shipped config.yml defaults, for older config files
            if (currentGun != null && currentGun.animCfg() != null && currentGun.animCfg().contains(baseKey + ".fps")) fps = currentGun.animCfg().getDouble(baseKey + ".fps");
            fps = Math.max(1, Math.min(20.0 / frameTicks, fps));
            int n = 0;
            if (currentGun != null && currentGun.animCfg() != null && currentGun.animCfg().contains(key + ".frames")) n = currentGun.animCfg().getInt(key + ".frames");
            if (n <= 0) n = (int) Math.ceil(clip.length * fps) + 1;
            if (n > maxFrames) warnings.add(name + " clip '" + key + "': " + n + " frames capped at " + maxFrames + " (the clip is sampled coarser; raise anim.max-frames or the gun's anim.max-frames)");
            if (key.equals("aim")) n = 1;   // the aiming pose: ONE model (the clip's end), shown by a client-side slot packet while aiming
            n = Math.max(1, Math.min(maxFrames, n));
            List<Integer> at = new ArrayList<>();
            String lastSig = null;
            int emitted = 0;
            for (int i = 0; i < n; i++) {
                double t = n == 1 ? clip.length : clip.length * i / (n - 1);
                int tick = n == 1 ? 0 : (int) Math.round(t * 20.0);
                boolean flashFrame = key.equals("fire") && i < Math.max(0, plugin.getConfig().getInt("flash.frames", 1));
                if (composite) {
                    String sig = comp.pose(clip, t, flashFrame);
                    if (sig.equals(lastSig)) { heldFrames++; continue; }          // nothing moved since the previous frame: it holds
                    lastSig = sig;
                    emitted++;
                    String fname = name + "_" + key + "_" + emitted;
                    cmdToModel.put(fname, comp.register(fname));
                } else {
                    emitted++;
                    String fname = name + "_" + key + "_" + emitted;
                    Bone rb = pickRoot(topBones, clip);
                    JsonObject frame = bake(name, cubesPlain, bones, rb, textures, texIndex, texRes, display, clip, t, S, flashFrame ? flashAt : null);
                    put("assets/" + NS + "/models/item/" + mpath + "_" + key + "_" + emitted + ".json", GSON.toJson(frame));
                    cmdToModel.put(fname, mpath + "_" + key + "_" + emitted);
                    if (arms) armsVariant(fname, mpath + "_" + key + "_" + emitted, frame);
                    if (handsOn) handVariants(fname, mpath + "_" + key + "_" + emitted, cubesC, cubesS, slimOn, bones, rb, textures, texIndex, texRes, display, clip, t, S, flashFrame ? flashAt : null);
                }
                at.add(tick);
                frames++;
            }
            clips.put(key, new int[]{emitted, ticksTotal});
            starts.put(key, at);
            List<String> clipSounds = soundsOf.getOrDefault(key, List.of());
            if (!clipSounds.isEmpty()) clipSoundIndex.computeIfAbsent(name, x -> new LinkedHashMap<>()).put(key, clipSounds);
        }
        if (!clips.isEmpty()) {
            animIndex.put(name, clips);
            frameStartIndex.put(name, starts);
            StringBuilder sb = new StringBuilder(name + " clips:");
            for (var ce : clips.entrySet()) sb.append(' ').append(ce.getKey()).append('(').append(ce.getValue()[0]).append(" frames/").append(ce.getValue()[1]).append(" ticks)");
            notes.add(sb.toString());
        } else notes.add(name + " clips: none (no animations in the .bbmodel)");
    }

    /** When several animations map to the same clip, the best-matching NAME wins (exact "inspect" beats "inspection_idle"),
     *  not the one that happens to come first in the file. The losers are reported. */
    /** Which animation plays which clip: the best-scoring name per clip, except clips listed in anim.random-variants
     *  (reload by default), where EVERY matching animation is kept as a variant - reload, reload_2, reload_3 ... -
     *  and the plugin picks one at random each time. */
    /** Display mode: every clip sampled once per tick (the client interpolates between ticks), the rest pose, the aim
     *  pose; the part geometry is registered as items of its own ("<model>__g<suffix>") and the gun's own first-person
     *  model becomes empty. Clips are still listed in anim-index.yml for their lengths and sounds. */
    private void exportDisplayPoses(String name, CompositeModel comp, List<Map.Entry<String, Clip>> picked, Map<String, List<String>> soundsOf, JsonObject fpRaw,
                                    List<BBModelLocatorAndVFXCompiler.Locator> locators, Map<String, Bone> bones) {
        DisplayPoses dp = new DisplayPoses();
        // the locators, each in the frame of the rig part that carries it (DisplayRig.locator puts them on the screen)
        List<Double> el = plugin.getConfig().getDoubleList("casings.eject-local");
        double[] ejectLocal = el != null && el.size() == 3 ? new double[]{el.get(0), el.get(1), el.get(2)} : new double[]{1, 0.6, -0.2};
        for (var l : locators) {
            if (l.role == null || l.role == WeaponBallisticsOriginSolver.Role.ATTACH) continue;
            Bone b = l.parentUuid == null ? null : bones.get(l.parentUuid);
            double[] f = BBModelLocatorAndVFXCompiler.localForward(l.rotation, l.role, ejectLocal);
            dp.locatorNames.add(l.name); dp.locatorRoles.add(l.role.ordinal()); dp.locatorData.add(comp.locatorInPart(b, l.position, f, l.rotation));
        }
        for (CompositeModel.Part part : comp.parts) {
            comp.writeGeometry(part);
            String cmd = name + "__g" + part.suffix;
            dp.partCmd.add(cmd); dp.partVariant.add(part.variant); dp.partK.add(part.k); dp.partPivot.add(part.pivot.clone());
            cmdToModel.put(cmd, part.geomPath());
            displayPartCmds.add(cmd);
            if (!part.tints.isEmpty()) cmdTints.put(cmd, new ArrayList<>(part.tints));
        }
        if (fpRaw != null) { dp.fpRotation = vec(fpRaw.get("rotation")); dp.fpTranslation = vec(fpRaw.get("translation")); dp.fpScale = fpRaw.has("scale") ? vec(fpRaw.get("scale")) : new double[]{1, 1, 1}; }
        dp.rest = comp.matrices(null, 0, false);
        displayGuns.add(name);
        Map<String, int[]> clips = new LinkedHashMap<>();
        int flashFrames = Math.max(0, plugin.getConfig().getInt("flash.frames", 1));
        for (var pe : picked) {
            String key = pe.getKey(); Clip clip = pe.getValue();
            if (clips.containsKey(key)) continue;
            clipNameIndex.computeIfAbsent(name, x -> new LinkedHashMap<>()).put(key, clip.name);
            int ticksTotal = Math.max(1, (int) Math.round(clip.length * 20.0));
            List<float[][]> frames = new ArrayList<>();
            if (key.equals("aim")) frames.add(comp.matrices(clip, clip.length, false));
            else for (int tick = 0; tick <= ticksTotal; tick++) frames.add(comp.matrices(clip, Math.min(clip.length, tick / 20.0), key.equals("fire") && tick < flashFrames));
            dp.clips.put(key, frames);
            clips.put(key, new int[]{frames.size(), ticksTotal});
            List<String> clipSounds = soundsOf.getOrDefault(key, List.of());
            if (!clipSounds.isEmpty()) clipSoundIndex.computeIfAbsent(name, x -> new LinkedHashMap<>()).put(key, clipSounds);
        }
        animIndex.put(name, clips);
        displayPoses.put(name, dp);
        StringBuilder sb = new StringBuilder(name + " clips (display rig):");
        for (var ce : clips.entrySet()) sb.append(' ').append(ce.getKey()).append('(').append(ce.getValue()[1]).append(" ticks)");
        notes.add(sb.toString());
    }

    /** models/poses.bin: the display rig's data. */
    private void writePosesFile(File dir) throws IOException {
        File f = new File(dir, "poses.bin");
        if (displayPoses.isEmpty()) { f.delete(); return; }
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(f), 1 << 16))) {
            out.writeUTF("FPOSES3");
            out.writeInt(displayPoses.size());
            for (var e : displayPoses.entrySet()) {
                DisplayPoses dp = e.getValue();
                out.writeUTF(e.getKey());
                out.writeInt(dp.partCmd.size());
                for (int i = 0; i < dp.partCmd.size(); i++) { out.writeUTF(dp.partCmd.get(i)); out.writeByte(dp.partVariant.get(i)); out.writeDouble(dp.partK.get(i)); for (double v : dp.partPivot.get(i)) out.writeDouble(v); }
                for (double v : dp.fpRotation) out.writeDouble(v); for (double v : dp.fpTranslation) out.writeDouble(v); for (double v : dp.fpScale) out.writeDouble(v);
                writeFrame(out, dp.rest);
                out.writeInt(dp.clips.size());
                for (var c : dp.clips.entrySet()) { out.writeUTF(c.getKey()); out.writeInt(c.getValue().size()); for (float[][] fr : c.getValue()) writeFrame(out, fr); }
                // FPOSES2: the locators; FPOSES3 (0.38) adds the locator's rotation in part space (9 values)
                out.writeInt(dp.locatorNames.size());
                for (int i = 0; i < dp.locatorNames.size(); i++) {
                    out.writeUTF(dp.locatorNames.get(i)); out.writeByte(dp.locatorRoles.get(i));
                    double[] d = dp.locatorData.get(i);
                    out.writeInt((int) d[0]);
                    for (int k = 1; k < 16; k++) out.writeDouble(k < d.length ? d[k] : (k == 7 || k == 11 || k == 15 ? 1 : 0));
                }
            }
        }
    }
    private static void writeFrame(java.io.DataOutputStream out, float[][] frame) throws IOException {
        for (float[] m : frame) { if (m == null) out.writeByte(0); else { out.writeByte(1); for (float v : m) out.writeFloat(v); } }
    }

    private List<Map.Entry<String, JsonElement>> pickAnimations(String model, JsonArray anims) {
        java.util.Set<String> variantClips = new java.util.HashSet<>(lower(plugin.getConfig().getStringList("anim.random-variants")));
        variantClips.add("reload"); variantClips.add("inspect");   // always: the magazine / health rules depend on them
        Map<String, List<JsonElement>> byKey = new LinkedHashMap<>();
        Map<JsonElement, Integer> scores = new HashMap<>();
        List<java.util.regex.Pattern> skip = new ArrayList<>();
        if (currentGun != null && currentGun.skipAnimations() != null) for (String h : currentGun.skipAnimations()) if (h != null && !h.isBlank()) skip.add(glob(h));
        List<String> skipped = new ArrayList<>();
        for (JsonElement ae : anims) {
            String n = str(ae.getAsJsonObject().get("name"), "anim");
            boolean sk = false;
            for (var pat : skip) if (pat.matcher(n.toLowerCase(Locale.ROOT)).matches()) sk = true;
            if (sk) { skipped.add(n); continue; }
            byKey.computeIfAbsent(clipKey(n), x -> new ArrayList<>()).add(ae);
            scores.put(ae, clipScore(n));
        }
        if (!skipped.isEmpty()) report.add(model + ": skipped by skip-animations: " + skipped);
        List<Map.Entry<String, JsonElement>> out = new ArrayList<>();
        for (var e : byKey.entrySet()) {
            List<JsonElement> list = new ArrayList<>(e.getValue());
            list.sort((a, b) -> { int d = scores.get(b) - scores.get(a); return d != 0 ? d : str(a.getAsJsonObject().get("name"), "").compareToIgnoreCase(str(b.getAsJsonObject().get("name"), "")); });
            if (variantClips.contains(e.getKey())) {
                for (int i = 0; i < list.size(); i++) out.add(Map.entry(i == 0 ? e.getKey() : e.getKey() + "_" + (i + 1), list.get(i)));
                if (list.size() > 1) report.add(model + ": " + list.size() + " '" + e.getKey() + "' variants play at random");
            } else {
                out.add(Map.entry(e.getKey(), list.get(0)));
                for (int i = 1; i < list.size(); i++) {
                    String loser = str(list.get(i).getAsJsonObject().get("name"), "?"), winner = str(list.get(0).getAsJsonObject().get("name"), "?");
                    if (e.getKey().equals("base")) report.add(model + ": base pose is '" + winner + "'; '" + loser + "' not used (static fire-mode / attachment poses of other systems)");
                    else warnings.add(model + ": animation ignored: " + loser + " (" + e.getKey() + " is '" + winner + "'; list the clip under anim.random-variants to play all of them)");
                }
            }
        }
        return out;
    }

    /** Bounding-box cube for a Blockbench mesh element (vertices are relative to its origin). */
    private static Cube meshBox(JsonObject e, int index) {
        if (!e.has("vertices") || !e.get("vertices").isJsonObject()) return null;
        double[] mn = {1e9, 1e9, 1e9}, mx = {-1e9, -1e9, -1e9};
        for (var v : e.getAsJsonObject("vertices").entrySet()) {
            if (!v.getValue().isJsonArray()) continue;
            double[] p = vec(v.getValue());
            for (int i = 0; i < 3; i++) { mn[i] = Math.min(mn[i], p[i]); mx[i] = Math.max(mx[i], p[i]); }
        }
        if (mn[0] > mx[0]) return null;
        Cube c = new Cube();
        c.uuid = str(e.get("uuid"), "m" + index);
        c.name = str(e.get("name"), "mesh");
        c.origin = e.has("origin") ? vec(e.get("origin")) : new double[]{0, 0, 0};
        if (e.has("rotation")) c.rotation = vec(e.get("rotation"));
        c.from = new double[]{ c.origin[0] + mn[0], c.origin[1] + mn[1], c.origin[2] + mn[2] };
        c.to = new double[]{ c.origin[0] + mx[0], c.origin[1] + mx[1], c.origin[2] + mx[2] };
        for (int i = 0; i < 3; i++) if (c.to[i] - c.from[i] < 0.05) c.to[i] = c.from[i] + 0.05;
        JsonElement tex = null;
        if (e.has("faces") && e.get("faces").isJsonObject())
            for (var f : e.getAsJsonObject("faces").entrySet()) if (f.getValue().isJsonObject() && f.getValue().getAsJsonObject().has("texture")) { tex = f.getValue().getAsJsonObject().get("texture"); break; }
        c.faces = new JsonObject();
        for (String f : FACE) {
            JsonObject face = new JsonObject();
            face.add("texture", tex == null ? new com.google.gson.JsonPrimitive(0) : tex);
            c.faces.add(f, face);   // no uv -> box-uv/full texture fallback
        }
        return c;
    }

    private static JsonObject boxUvFaces(Cube c, JsonObject faces) {
        double dx = Math.abs(c.to[0] - c.from[0]), dy = Math.abs(c.to[1] - c.from[1]), dz = Math.abs(c.to[2] - c.from[2]);
        double u = c.uvOffset[0], v = c.uvOffset[1];
        Map<String, double[]> uv = new LinkedHashMap<>();
        uv.put("up",    new double[]{u + dz, v, u + dz + dx, v + dz});
        uv.put("down",  new double[]{u + dz + dx, v + dz, u + dz + 2 * dx, v});
        uv.put("west",  new double[]{u, v + dz, u + dz, v + dz + dy});
        uv.put("north", new double[]{u + dz, v + dz, u + dz + dx, v + dz + dy});
        uv.put("east",  new double[]{u + dz + dx, v + dz, u + 2 * dz + dx, v + dz + dy});
        uv.put("south", new double[]{u + 2 * dz + dx, v + dz, u + 2 * dz + 2 * dx, v + dz + dy});
        if (c.mirror) { double[] ea = uv.get("east"), we = uv.get("west"); uv.put("east", we); uv.put("west", ea); }
        JsonObject out = new JsonObject();
        for (String f : FACE) {
            JsonObject face = faces.has(f) && faces.get(f).isJsonObject() ? faces.getAsJsonObject(f).deepCopy() : new JsonObject();
            if (!face.has("uv") || !face.get("uv").isJsonArray()) {
                double[] r = uv.get(f);
                JsonArray a = new JsonArray(); for (double d : r) a.add(d);
                face.add("uv", a);
            }
            if (!face.has("texture")) face.addProperty("texture", 0);
            out.add(f, face);
        }
        return out;
    }

    private static boolean containsAny(String name, List<String> words) {
        if (name == null) return false;
        String l = name.toLowerCase(Locale.ROOT);
        for (String w : words) if (!w.isEmpty() && l.contains(w)) return true;
        return false;
    }

    private static Integer texIdx(JsonObject face, Map<String, Integer> texIndex) {
        JsonElement tex = face.get("texture");
        if (tex == null || tex.isJsonNull()) return null;
        return tex.isJsonPrimitive() && tex.getAsJsonPrimitive().isNumber() ? Integer.valueOf(tex.getAsInt()) : texIndex.get(tex.getAsString());
    }

    private static String joinPixels(List<int[]> px) {
        StringBuilder sb = new StringBuilder();
        for (int[] p : px) { if (sb.length() > 0) sb.append(';'); sb.append(p[0]).append(',').append(p[1]); }
        return sb.toString();
    }

    /** One hand cube -> one thin quad per skin pixel of every face that uses the skin texture (faces with other
     *  textures stay as one cube). The quads keep the cube's bone/origin/rotation so they animate with it. */
    private List<Cube> explode(Cube c, Map<String, Integer> texIndex, List<BufferedImage> texImg, List<double[]> texRes, List<int[]> order) {
        List<Cube> out = new ArrayList<>();
        JsonObject rest = new JsonObject();
        for (int fi = 0; fi < 6; fi++) {
            String f = FACE[fi];
            if (!c.faces.has(f)) continue;
            JsonObject face = c.faces.getAsJsonObject(f);
            Integer idx = texIdx(face, texIndex);
            BufferedImage img = idx != null && idx < texImg.size() ? texImg.get(idx) : null;
            if (idx == null || img == null || !face.has("uv")) { rest.add(f, face); continue; }
            double[] res = idx < texRes.size() ? texRes.get(idx) : new double[]{img.getWidth(), img.getHeight()};
            double[] uv = vec4(face.get("uv"));
            double sx = img.getWidth() / res[0], sy = img.getHeight() / res[1];
            int u1 = (int) Math.round(uv[0] * sx), v1 = (int) Math.round(uv[1] * sy), u2 = (int) Math.round(uv[2] * sx), v2 = (int) Math.round(uv[3] * sy);
            int w = Math.abs(u2 - u1), h = Math.abs(v2 - v1);
            if (w == 0 || h == 0) continue;
            int frot = face.has("rotation") ? (int) num(face.get("rotation"), 0) : 0;
            // in-plane axes of this face: u along FRIGHT, v downward = -FUP (rotated by the face's uv rotation)
            int[] aU = FRIGHT[fi].clone(), aV = neg(FUP[fi]);
            for (int r = 0; r < ((frot % 360) + 360) % 360 / 90; r++) { int[] t = aU; aU = aV; aV = neg(t); }
            int nAxis = fi < 2 ? 2 : fi < 4 ? 0 : 1;   // normal axis: north/south z, east/west x, up/down y
            boolean positive = DIR[fi][nAxis] > 0;
            double plane = positive ? c.to[nAxis] + c.inflate : c.from[nAxis] - c.inflate;
            for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
                int pu = u1 < u2 ? u1 + i : u1 - 1 - i, pv = v1 < v2 ? v1 + j : v1 - 1 - j;
                if (pu < 0 || pv < 0 || pu >= img.getWidth() || pv >= img.getHeight()) continue;
                if (((img.getRGB(pu, pv) >>> 24) & 255) < 16) continue;   // transparent in the template: no quad
                Cube q = new Cube();
                q.uuid = c.uuid + "_" + f + "_" + i + "_" + j;
                q.name = c.name; q.bone = c.bone; q.origin = c.origin; q.rotation = c.rotation;
                q.from = new double[3]; q.to = new double[3];
                for (int ax = 0; ax < 3; ax++) {
                    double lo = c.from[ax] - c.inflate, hi = c.to[ax] + c.inflate, len = hi - lo;
                    if (ax == nAxis) { q.from[ax] = positive ? plane - 0.01 : plane; q.to[ax] = positive ? plane : plane + 0.01; continue; }
                    double f0, f1;
                    if (aU[ax] != 0) { double a = (double) i / w, b = (double) (i + 1) / w; if (aU[ax] > 0) { f0 = a; f1 = b; } else { f0 = 1 - b; f1 = 1 - a; } }
                    else { double a = (double) j / h, b = (double) (j + 1) / h; if (aV[ax] > 0) { f0 = a; f1 = b; } else { f0 = 1 - b; f1 = 1 - a; } }
                    q.from[ax] = lo + len * f0; q.to[ax] = lo + len * f1;
                }
                q.faces = new JsonObject();
                JsonObject qf = new JsonObject();
                qf.add("uv", arr(0, 0, 16, 16));
                qf.addProperty("texture", "#skin");
                q.faces.add(f, qf);
                q.tint = order.size();
                order.add(new int[]{pu, pv});
                out.add(q);
            }
        }
        if (rest.size() > 0) {
            Cube keep = new Cube();
            keep.uuid = c.uuid + "_rest"; keep.name = c.name; keep.bone = c.bone; keep.origin = c.origin; keep.rotation = c.rotation;
            keep.from = c.from; keep.to = c.to; keep.inflate = c.inflate; keep.faces = rest;
            out.add(keep);
        }
        return out;
    }

    /** Write the classic (+ slim) first-person variants of a model/frame and remember them for the items file. */
    private void handVariants(String cmd, String mpath, Map<String, Cube> cubesC, Map<String, Cube> cubesS, boolean slim, Map<String, Bone> bones, Bone root,
                              JsonObject textures, Map<String, Integer> texIndex, List<double[]> texRes, JsonObject display, Clip clip, double t, double scale, double[] flashAt) {
        JsonObject cm = bake(currentName, cubesC, bones, root, textures, texIndex, texRes, display, clip, t, scale, flashAt);
        put("assets/" + NS + "/models/item/" + mpath + "_c.json", GSON.toJson(cm));
        String sp = mpath + "_c";
        if (slim) {
            JsonObject sm = bake(currentName, cubesS, bones, root, textures, texIndex, texRes, display, clip, t, scale, flashAt);
            put("assets/" + NS + "/models/item/" + mpath + "_s.json", GSON.toJson(sm));
            sp = mpath + "_s";
        }
        handVariant.put(cmd, new String[]{ mpath + "_c", sp });
        String[] ord = skinOrder.get(currentName);
        int nc = ord == null || ord[0].isEmpty() ? 0 : ord[0].split(";").length, ns = ord == null || ord[1].isEmpty() ? 0 : ord[1].split(";").length;
        handTints.put(cmd, new int[]{ nc, ns });
    }

    /** 0.38 flashlight: a bone / cube named beam, light_cone, cone, light_beam, ray ... is the beam, drawn only while the light is on. */
    static boolean isBeamName(String n) {
        if (n == null) return false;
        String l = n.toLowerCase(Locale.ROOT).replace("_", "").replace(" ", "");
        return l.contains("beam") || l.contains("lightcone") || l.equals("cone") || l.startsWith("cone") || l.contains("lightray");
    }
    /** 0.38 flashlight: a bone / cube named lens, bulb, reflector, lamp_glass, emitter ... is lit (full bright) while the light is on. */
    static boolean isLensName(String n) {
        if (n == null) return false;
        String l = n.toLowerCase(Locale.ROOT).replace("_", "").replace(" ", "");
        return l.contains("lens") || l.contains("bulb") || l.contains("reflector") || l.contains("lampglass") || l.contains("emitter") || l.equals("light") || l.equals("lamp");
    }
    private static boolean isFlashName(String n) {
        if (n == null) return false;
        String l = n.toLowerCase(Locale.ROOT).replace("_", "").replace(" ", "");
        return l.contains("flash");   // "muzzle" alone is the muzzle brake / muzzle position bone of many gun packs, not the flash
    }

    private static final Map<String, List<String>> DEFAULT_NAMES = new LinkedHashMap<>();
    static {
        DEFAULT_NAMES.put("walk", List.of("walk", "walking", "move"));
        DEFAULT_NAMES.put("run", List.of("run", "running", "sprint"));
        DEFAULT_NAMES.put("idle", List.of("idle", "breathe", "breathing"));
        DEFAULT_NAMES.put("unpin", List.of("unpin", "pin", "arm"));
        DEFAULT_NAMES.put("throw", List.of("throw", "toss", "lob"));
        DEFAULT_NAMES.put("fire", List.of("fire", "shoot", "shot", "recoil"));
        DEFAULT_NAMES.put("reload", List.of("reload", "rel", "mag"));
        DEFAULT_NAMES.put("equip_gun", List.of("equip_gun", "equip_paired", "equip_with_gun", "draw_gun"));   // 0.41: a shield drawn next to a gun
        DEFAULT_NAMES.put("equip", List.of("equip", "draw", "deploy", "pull", "ready"));
        DEFAULT_NAMES.put("pump", List.of("pump", "rack", "cock", "bolt", "cycle"));
        DEFAULT_NAMES.put("inspect", List.of("inspect", "look", "check"));
        DEFAULT_NAMES.put("aim_in", List.of("aim_in", "ads_in", "scope_in", "aim in", "aimin"));
        DEFAULT_NAMES.put("aim_out", List.of("aim_out", "ads_out", "scope_out", "aim out", "aimout"));
        DEFAULT_NAMES.put("aim", List.of("aim", "ads", "scope", "aiming", "sight"));
        DEFAULT_NAMES.put("base", List.of("static_idle", "idle", "static"));   // layered under everything, never baked as a clip
    }

    /** Which clip an animation name belongs to. Keywords come from guns.yml `anim-names:` (per gun), then config
     *  `anim.names`, then the built-in defaults; an exact name match wins over a substring match. */
    /** How well an animation name matches its clip: 1000 = exact keyword, else the matched keyword's length, 0 = none. */
    private int clipScore(String animName) {
        String n = animName.toLowerCase(Locale.ROOT).trim();
        Map<String, List<String>> table = new LinkedHashMap<>(DEFAULT_NAMES);
        org.bukkit.configuration.ConfigurationSection cfg = plugin.getConfig().getConfigurationSection("anim.names");
        if (cfg != null) for (String clip : cfg.getKeys(false)) table.put(clip, lower(cfg.getStringList(clip)));
        if (currentGun != null && currentGun.animNames() != null)
            for (String clip : currentGun.animNames().getKeys(false)) table.put(clip, lower(currentGun.animNames().getStringList(clip)));
        int best = 0;
        for (var e : table.entrySet()) {
            if (n.equals(e.getKey())) return 2000;            // named exactly like the clip ("inspect"): always wins
            for (String k : e.getValue()) {
                if (n.equals(k)) best = Math.max(best, 1000);
                else if (!k.isEmpty() && n.contains(k)) best = Math.max(best, k.length());
            }
        }
        return best;
    }

    private String clipKey(String animName) {
        String n = animName.toLowerCase(Locale.ROOT).trim();
        Map<String, List<String>> table = new LinkedHashMap<>(DEFAULT_NAMES);
        org.bukkit.configuration.ConfigurationSection cfg = plugin.getConfig().getConfigurationSection("anim.names");
        if (cfg != null) for (String clip : cfg.getKeys(false)) table.put(clip, lower(cfg.getStringList(clip)));
        if (currentGun != null && currentGun.animNames() != null)
            for (String clip : currentGun.animNames().getKeys(false)) table.put(clip, lower(currentGun.animNames().getStringList(clip)));
        if (table.containsKey(n)) return n;                                                   // "inspect" is inspect, full stop
        for (var e : table.entrySet()) for (String k : e.getValue()) if (n.equals(k)) return e.getKey();
        String bestClip = null; int bestLen = 0;
        for (var e : table.entrySet()) for (String k : e.getValue()) if (!k.isEmpty() && n.contains(k) && k.length() > bestLen) { bestLen = k.length(); bestClip = e.getKey(); }
        if (bestClip != null) return bestClip;
        return n.replaceAll("[^a-z0-9_]", "_");
    }

    private static List<String> lower(List<String> in) {
        List<String> out = new ArrayList<>();
        for (String x : in) out.add(x.toLowerCase(Locale.ROOT).trim());
        return out;
    }

    /** Blockbench 4.x keeps a group's name, pivot and rotation inside the outliner entry; Blockbench 5 (format 5.x)
     *  moved them into a separate top-level "groups" list and the outliner entry only holds {uuid, children}.
     *  Reading only the outliner gave every Blockbench 5 group pivot 0,0,0 and no rotation - rotated groups ended up
     *  in the wrong place and animations swung about the wrong pivots ("broken model / broken animations"). */
    private static void parseOutliner(JsonElement oe, Bone parent, List<Bone> top, Map<String, Bone> bones, Map<String, Cube> cubes, Map<String, JsonObject> groups) {
        if (oe.isJsonPrimitive()) {
            Cube c = cubes.get(oe.getAsString());
            if (c != null && parent != null) { c.bone = parent; parent.elements.add(c.uuid); }
            return;
        }
        JsonObject o = oe.getAsJsonObject();
        Bone b = new Bone();
        b.uuid = str(o.get("uuid"), "b" + bones.size());
        JsonObject g = groups.get(b.uuid);
        JsonObject src = o.has("name") || g == null ? o : g;
        b.name = str(src.get("name"), b.uuid);
        if (src.has("origin")) b.origin = vec(src.get("origin"));
        if (src.has("rotation")) b.rotation = vec(src.get("rotation"));
        b.hidden = src.has("visibility") && src.get("visibility").isJsonPrimitive() && !src.get("visibility").getAsBoolean();
        b.parent = parent;
        bones.put(b.uuid, b);
        if (parent == null) top.add(b); else parent.children.add(b);
        if (o.has("children")) for (JsonElement ce : o.getAsJsonArray("children")) parseOutliner(ce, b, top, bones, cubes, groups);
    }

    /** uuid -> group object of a Blockbench 5 file ("groups" list), empty for Blockbench 4.x files. */
    private static Map<String, JsonObject> groupTable(JsonObject root) {
        Map<String, JsonObject> out = new HashMap<>();
        if (root.has("groups") && root.get("groups").isJsonArray()) for (JsonElement ge : root.getAsJsonArray("groups")) {
            if (!ge.isJsonObject()) continue;
            JsonObject g = ge.getAsJsonObject();
            if (g.has("uuid")) out.put(str(g.get("uuid"), ""), g);
        }
        return out;
    }

    /** A locator's rest frame in model pixels: {x, y, z, r00..r22} through its parent bones' rest rotations (0.38). */
    private static double[] restFrame(BBModelLocatorAndVFXCompiler.Locator l, Map<String, Bone> bones) {
        Bone b = l.parentUuid == null ? null : bones.get(l.parentUuid);
        double[][] W = boneRest(b);
        double[] P = apply(W, l.position);
        double[][] R = mul(W, rotZYX(l.rotation));
        double[] out = new double[12];
        out[0] = P[0]; out[1] = P[1]; out[2] = P[2];
        for (int row = 0; row < 3; row++) for (int col = 0; col < 3; col++) out[3 + row * 3 + col] = R[row][col];
        return out;
    }
    /** The rest-pose world matrix of a bone chain (no animation): T(origin) R(rot) T(-origin) up the parents. */
    private static double[][] boneRest(Bone b) {
        if (b == null) return identity();
        double[][] local = mul(mul(translate(b.origin[0], b.origin[1], b.origin[2]), rotZYX(b.rotation)), translate(-b.origin[0], -b.origin[1], -b.origin[2]));
        return b.parent == null ? local : mul(boneRest(b.parent), local);
    }
    private static String r1(double v) { return String.valueOf(Math.round(v * 100) / 100.0); }

    private static double[] fit(double[] v, double s, double[] sh) {
        return new double[]{ v[0] * s + sh[0], v[1] * s + sh[1], v[2] * s + sh[2] };
    }

    /** One baked bone: single-axis snapped rotation about its pivot + exact translation. */
    private static final class Baked {
        int axis = -1; double angle = 0;   // residual rotation (one Java axis, 22.5 steps, |a| <= 45) about pivot
        double[] pivot;
        double[][] coarse;                 // world transform with translations + the EXACT 90-degree parts only
        int[][] perm;                      // accumulated signed permutation (orientation) for face remapping
    }

    private static int countCubes(Bone b) {
        int n = b.elements.size();
        for (Bone c : b.children) n += countCubes(c);
        return n;
    }

    /** The bone whose animated motion goes into the display transform for this clip. */
    private static Bone pickRoot(List<Bone> top, Clip clip) {
        Bone best = null; int bestN = 0;
        for (Bone b : top) {
            boolean animated = clip.rot.containsKey(b.uuid) || clip.pos.containsKey(b.uuid);
            if (!animated) continue;
            int n = countCubes(b);
            if (n > bestN) { bestN = n; best = b; }
        }
        if (best == null) for (Bone b : top) { int n = countCubes(b); if (n > bestN) { bestN = n; best = b; } }
        return best;
    }

    /** Any rotation = an exact multiple-of-90 part (a box stays a box: handled by permuting axes) + a small residual
     *  that a Java cube can carry (one axis, 22.5 steps). Blockbench groups/cubes rotated 90, -30, 180... were the
     *  "pieces floating above the gun": they got clamped to 45 before. */
    private Baked bakeBone(Bone b, Map<Bone, Baked> cache, Map<Bone, double[]> rot, Map<Bone, double[]> pos, String name, Set<String> warned) {
        Baked done = cache.get(b);
        if (done != null) return done;
        Baked parent = b.parent == null ? null : bakeBone(b.parent, cache, rot, pos, name, warned);
        double[] r = rot.getOrDefault(b, new double[]{0, 0, 0}), p = pos.getOrDefault(b, new double[]{0, 0, 0});
        double[][] R = rot3(r);
        int[][] P = nearestPerm(R);
        double[] eul = euler3(mul3(transpose3(P), R));
        int axis = 0;
        for (int i = 1; i < 3; i++) if (Math.abs(eul[i]) > Math.abs(eul[axis])) axis = i;
        double raw = eul[axis];
        double snapped = Math.max(-45, Math.min(45, Math.round(raw / 22.5) * 22.5));
        boolean multi = false;
        for (int i = 0; i < 3; i++) if (i != axis && Math.abs(eul[i]) > 3) multi = true;
        if (multi && warned.add(b.name + ":multi")) warnings.add(name + ": group '" + b.name + "' has a rotation on several axes at once - Java cubes keep one, the rest is approximated");
        if (Math.abs(raw - snapped) > 6 && warned.add(b.name + ":snap")) warnings.add(name + ": group '" + b.name + "' rotation " + Math.round(r[axis]) + " deg rounded to the nearest 22.5 step (Java limit)");
        Baked out = new Baked();
        double[][] parentCoarse = parent == null ? identity() : parent.coarse;
        int[][] parentPerm = parent == null ? identityPerm() : parent.perm;
        double[] pivotLocal = {b.origin[0] + p[0], b.origin[1] + p[1], b.origin[2] + p[2]};
        out.pivot = apply(parentCoarse, pivotLocal);
        out.coarse = mul(parentCoarse, mul(mul(translate(pivotLocal[0], pivotLocal[1], pivotLocal[2]), perm4(P)), translate(-b.origin[0], -b.origin[1], -b.origin[2])));
        out.perm = mul3i(parentPerm, P);
        if (snapped != 0) { out.axis = axis; out.angle = snapped; }
        cache.put(b, out);
        return out;
    }

    // --- face conventions (direction, texture up, texture right) for remapping rotated cubes
    private static final String[] FACE = {"north", "south", "east", "west", "up", "down"};
    private static final int[][] DIR   = {{0,0,-1},{0,0,1},{1,0,0},{-1,0,0},{0,1,0},{0,-1,0}};
    private static final int[][] FUP   = {{0,1,0},{0,1,0},{0,1,0},{0,1,0},{0,0,-1},{0,0,1}};
    private static final int[][] FRIGHT= {{-1,0,0},{1,0,0},{0,0,-1},{0,0,1},{1,0,0},{1,0,0}};

    private static int faceIndex(int[] dir) {
        for (int i = 0; i < 6; i++) if (DIR[i][0] == dir[0] && DIR[i][1] == dir[1] && DIR[i][2] == dir[2]) return i;
        return 0;
    }
    private static int[] applyPerm(int[][] P, int[] v) {
        return new int[]{ P[0][0]*v[0]+P[0][1]*v[1]+P[0][2]*v[2], P[1][0]*v[0]+P[1][1]*v[1]+P[1][2]*v[2], P[2][0]*v[0]+P[2][1]*v[1]+P[2][2]*v[2] };
    }
    private static int dot(int[] a, int[] b) { return a[0]*b[0]+a[1]*b[1]+a[2]*b[2]; }

    /** Remap a cube's faces after its orientation changed by the signed permutation P: new face name, and the
     *  texture rotation / mirror needed so the texture still reads the same way. */
    private static JsonObject remapFaces(JsonObject faces, int[][] P) {
        boolean identity = true;
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) if (P[i][j] != (i == j ? 1 : 0)) identity = false;
        if (identity) return faces;
        JsonObject out = new JsonObject();
        for (int i = 0; i < 6; i++) {
            if (!faces.has(FACE[i])) continue;
            JsonObject f = faces.getAsJsonObject(FACE[i]).deepCopy();
            int ni = faceIndex(applyPerm(P, DIR[i]));
            int[] up = applyPerm(P, FUP[i]), right = applyPerm(P, FRIGHT[i]);
            int k;   // texture rotation so the old "up" lands where it should
            if (dot(up, FUP[ni]) > 0) k = 0; else if (dot(up, FRIGHT[ni]) > 0) k = 90; else if (dot(up, FUP[ni]) < 0) k = 180; else k = 270;
            int[] expectRight = switch (k) { case 0 -> FRIGHT[ni]; case 90 -> neg(FUP[ni]); case 180 -> neg(FRIGHT[ni]); default -> FUP[ni]; };
            boolean mirror = dot(right, expectRight) < 0;
            int rotation = (int) ((f.has("rotation") ? num(f.get("rotation"), 0) : 0) + k) % 360;
            if (rotation != 0) f.addProperty("rotation", rotation); else f.remove("rotation");
            if (mirror && f.has("uv")) {
                JsonArray uv = f.getAsJsonArray("uv");
                double u1 = num(uv.get(0), 0), u2 = num(uv.get(2), 0);
                JsonArray n = new JsonArray(); n.add(u2); n.add(num(uv.get(1), 0)); n.add(u1); n.add(num(uv.get(3), 0));
                f.add("uv", n);
            }
            out.add(FACE[ni], f);
        }
        return out;
    }
    private static int[] neg(int[] v) { return new int[]{-v[0], -v[1], -v[2]}; }

    /** Build one model: rest pose (clip == null) or the clip sampled at time t. Bone rotations are snapped to
     *  what a Java cube can do (one axis, 22.5 deg steps) and the SAME snapped rotation is applied to every cube
     *  of the bone about the bone's pivot, so parts never drift apart; translations are exact. The root bone's
     *  animated motion goes into the first-person display transform instead (exact, any angle). */
    private JsonObject bake(String name, Map<String, Cube> cubes, Map<String, Bone> bones, Bone rootBone, JsonObject textures,
                            Map<String, Integer> texIndex, List<double[]> texRes, JsonObject display, Clip clip, double t, double scale, double[] flashAt) {
        Map<Bone, double[]> rot = new HashMap<>(), pos = new HashMap<>();
        double[] rootRot = {0, 0, 0}, rootPos = {0, 0, 0};
        for (Bone b : bones.values()) {
            double[] r = b.rotation.clone(), p = {0, 0, 0};
            if (clip != null) {
                double[] ar = sampleTrack(clip.rot.get(b.uuid), t, 0), ap = sampleTrack(clip.pos.get(b.uuid), t, 0);
                for (int i = 0; i < 3; i++) { ar[i] *= animRotSign[i]; ap[i] *= animPosSign[i]; }
                if (b == rootBone) { rootRot = ar; rootPos = new double[]{ap[0] * scale, ap[1] * scale, ap[2] * scale}; }
                else for (int i = 0; i < 3; i++) { r[i] += ar[i]; p[i] += ap[i] * scale; }
            }
            rot.put(b, r); pos.put(b, p);
        }
        Map<Bone, Baked> baked = new HashMap<>();
        Set<String> warned = new LinkedHashSet<>();
        JsonArray elements = new JsonArray();
        boolean modelHasFlash = false;
        for (Cube c : cubes.values()) if (c.flash) modelHasFlash = true;
        for (Cube c : cubes.values()) {
            if (c.flash && flashAt == null) continue;   // the model's own muzzle flash: only on the flash frames
            if (c.casing) continue;                     // the brass is its own item (the casing model), never part of the gun
            Baked bb = c.bone == null ? null : bakeBone(c.bone, baked, rot, pos, name, warned);
            // The ONE residual rotation a Java cube gets: the nearest rotated bone up the chain (same-axis angles
            // further up are folded in), else the cube's own residual. Exact 90-degree parts are already in `place`.
            int axis = -1; double angle = 0; double[] pivot = null;
            double[][] place = bb == null ? identity() : bb.coarse;
            int[][] perm = bb == null ? identityPerm() : bb.perm;
            for (Bone w = c.bone; w != null; w = w.parent) {
                Baked wb = baked.get(w);
                if (wb == null || wb.axis < 0) continue;
                if (axis < 0) { axis = wb.axis; angle = wb.angle; pivot = wb.pivot; }
                else if (wb.axis == axis) angle = Math.max(-45, Math.min(45, angle + wb.angle));
                else if (warned.add(c.uuid + ":nest")) warnings.add(name + ": nested groups rotate on different axes around '" + w.name + "' - approximated");
            }
            // the cube's own rotation: exact 90-degree part about its origin + residual
            double[][] Re = rot3(c.rotation);
            int[][] Pe = nearestPerm(Re);
            double[] eulE = euler3(mul3(transpose3(Pe), Re));
            int ca = 0;
            for (int i = 1; i < 3; i++) if (Math.abs(eulE[i]) > Math.abs(eulE[ca])) ca = i;
            double cs = Math.max(-45, Math.min(45, Math.round(eulE[ca] / 22.5) * 22.5));
            if (cs != 0) {
                if (axis < 0) { axis = ca; angle = cs; pivot = apply(place, c.origin); }
                else if (ca == axis) angle = Math.max(-45, Math.min(45, angle + cs));
            }
            if (Math.abs(eulE[ca] - cs) > 6 && clip == null && warned.add(c.uuid + ":snap")) warnings.add(name + ": a cube rotated " + Math.round(c.rotation[ca]) + " deg was rounded to the nearest 22.5 step");
            // box: inflate, rotate the corners by the cube's exact 90-degree part about its origin, then place
            double[] lo = {1e9, 1e9, 1e9}, hi = {-1e9, -1e9, -1e9};
            for (int corner = 0; corner < 8; corner++) {
                double[] v = { ((corner & 1) == 0 ? c.from[0] - c.inflate : c.to[0] + c.inflate) - c.origin[0],
                               ((corner & 2) == 0 ? c.from[1] - c.inflate : c.to[1] + c.inflate) - c.origin[1],
                               ((corner & 4) == 0 ? c.from[2] - c.inflate : c.to[2] + c.inflate) - c.origin[2] };
                double[] w = { Pe[0][0]*v[0]+Pe[0][1]*v[1]+Pe[0][2]*v[2] + c.origin[0], Pe[1][0]*v[0]+Pe[1][1]*v[1]+Pe[1][2]*v[2] + c.origin[1], Pe[2][0]*v[0]+Pe[2][1]*v[1]+Pe[2][2]*v[2] + c.origin[2] };
                double[] q = apply(place, w);
                for (int i = 0; i < 3; i++) { lo[i] = Math.min(lo[i], q[i]); hi[i] = Math.max(hi[i], q[i]); }
            }
            double[] from = lo, to = hi;
            JsonObject cfaces = remapFaces(c.faces, mul3i(perm, Pe));
            JsonObject rotation = null;
            if (axis >= 0 && angle != 0) {
                rotation = new JsonObject();
                rotation.add("origin", arr(pivot));
                rotation.addProperty("axis", axis == 0 ? "x" : axis == 1 ? "y" : "z");
                rotation.addProperty("angle", angle);
            }
            boolean inRange = true;
            for (int i = 0; i < 3; i++) if (from[i] < -16 || from[i] > 32 || to[i] < -16 || to[i] > 32) inRange = false;
            if (!inRange) {   // one bad cube would make the client reject the whole model: clamp it instead
                for (int i = 0; i < 3; i++) { from[i] = Math.max(-16, Math.min(32, from[i])); to[i] = Math.max(-16, Math.min(32, to[i])); }
                if (clip == null) warnings.add(name + ": a cube lies outside the Java model range and was clamped");
            }
            JsonObject e = new JsonObject();
            e.add("from", arr(from));
            e.add("to", arr(to));
            if (rotation != null) e.add("rotation", rotation);
            if (c.flash) e.addProperty("shade", false);   // glows evenly, like the generated flash
            if (c.tint >= 0) {
                JsonObject qf = new JsonObject();
                String only = cfaces.keySet().iterator().next();
                JsonObject src = cfaces.getAsJsonObject(only).deepCopy();
                src.addProperty("tintindex", c.tint);
                qf.add(only, src);
                e.add("faces", qf);
                elements.add(e);
                continue;
            }
            JsonObject faces = new JsonObject();
            for (String f : new String[]{"north", "south", "east", "west", "up", "down"}) {
                if (!cfaces.has(f)) continue;
                JsonObject bf = cfaces.getAsJsonObject(f);
                JsonElement tex = bf.get("texture");
                if (tex == null || tex.isJsonNull()) continue;
                Integer idx = tex.isJsonPrimitive() && tex.getAsJsonPrimitive().isNumber() ? Integer.valueOf(tex.getAsInt()) : texIndex.get(tex.getAsString());
                if (idx == null) idx = 0;
                double[] res = idx < texRes.size() ? texRes.get(idx) : new double[]{16, 16};
                double[] uv = bf.has("uv") ? vec4(bf.get("uv")) : new double[]{0, 0, res[0], res[1]};
                JsonObject face = new JsonObject();
                face.add("uv", arr(uv[0] * 16 / res[0], uv[1] * 16 / res[1], uv[2] * 16 / res[0], uv[3] * 16 / res[1]));
                face.addProperty("texture", "#" + idx);
                if (bf.has("rotation")) face.addProperty("rotation", (int) num(bf.get("rotation"), 0));
                faces.add(f, face);
            }
            e.add("faces", faces);
            elements.add(e);
        }
        JsonObject tex = textures;
        if (flashAt != null && !modelHasFlash) {   // no flash modelled in the .bbmodel: add the generated one
            tex = textures.deepCopy();
            tex.addProperty("flash", NS + ":item/muzzle_flash");
            double sz = plugin.getConfig().getDouble("flash.size", 3.0) / 2;
            JsonObject f = cube(new double[]{flashAt[0] - sz, flashAt[1] - sz, flashAt[2] - sz * 1.6}, new double[]{flashAt[0] + sz, flashAt[1] + sz, flashAt[2] + sz * 1.6}, "#flash", new double[]{0, 0, 16, 16}, null);
            f.addProperty("shade", false);
            elements.add(f);
        }
        JsonObject model = new JsonObject();
        model.add("textures", tex);
        model.add("elements", elements);
        JsonObject disp = display.deepCopy();
        if (clip != null && rootBone != null) {
            double[] rs = sign("anim.root-rotation-sign"), ps = sign("anim.root-position-sign");
            for (String hand : new String[]{"firstperson_righthand", "firstperson_lefthand"}) {
                JsonObject h = disp.has(hand) ? disp.getAsJsonObject(hand) : transform(new double[]{0, 0, 0}, new double[]{0, 0, 0}, new double[]{1, 1, 1});
                double[] r = vec(h.get("rotation")), tr = vec(h.get("translation"));
                double mirror = hand.endsWith("lefthand") ? -1 : 1;
                h.add("rotation", arr(r[0] + rootRot[0] * rs[0], r[1] + rootRot[1] * rs[1] * mirror, r[2] + rootRot[2] * rs[2] * mirror));
                h.add("translation", arr(clamp80(tr[0] + rootPos[0] * ps[0] * mirror), clamp80(tr[1] + rootPos[1] * ps[1]), clamp80(tr[2] + rootPos[2] * ps[2])));
                disp.add(hand, h);
            }
        }
        model.add("display", disp);
        return model;
    }

    /** "auto" (default) = by the file's Blockbench version; or an explicit [x, y, z] list of 1 / -1 in config.yml. */
    private double[] signConfig(String key, double[] auto) {
        List<Double> l = plugin.getConfig().getDoubleList(key);
        return l.size() == 3 ? new double[]{ l.get(0), l.get(1), l.get(2) } : auto;
    }

    private double[] sign(String key) {
        List<Double> l = plugin.getConfig().getDoubleList(key);
        return l.size() == 3 ? new double[]{l.get(0), l.get(1), l.get(2)} : new double[]{1, 1, 1};
    }

    private org.bukkit.configuration.ConfigurationSection displayOverride(String model) {
        for (GunType g : registry.guns()) if (g.model().equals(model) && g.display() != null) return g.display();
        return null;
    }

    private static double[] list3(org.bukkit.configuration.ConfigurationSection s, String key, double[] def) {
        List<Double> l = s.getDoubleList(key);
        return l.size() == 3 ? new double[]{l.get(0), l.get(1), l.get(2)} : def;
    }

    /** Flash position in model px: guns.yml `flash: x,y,z`, else the centre of the model's front (north, -Z) face. */
    /** The brass modelled in the gun as the gun's own casing item ("<model>__casing"): every casing cube as it sits in the
     *  rest pose (bone chain + its own rotation, as an axis-aligned box), recentred and scaled to the placeholder casing's
     *  length, textured from the weapon's own embedded textures. */
    private void casingModel(String name, String mpath, Map<String, Cube> cubes, JsonObject textures, Map<String, Integer> texIndex, List<double[]> texRes, CompositeModel comp) {
        List<BBModelLocatorAndVFXCompiler.CasingBox> boxes = new ArrayList<>();
        for (Cube c : cubes.values()) {
            if (!c.casing) continue;
            double[][] W = mul(comp.restWorld(c.bone), mul(mul(translate(c.origin[0], c.origin[1], c.origin[2]), rotZYX(c.rotation)), translate(-c.origin[0], -c.origin[1], -c.origin[2])));
            double[] lo = {1e9, 1e9, 1e9}, hi = {-1e9, -1e9, -1e9};
            for (int corner = 0; corner < 8; corner++) {
                double[] v = { (corner & 1) == 0 ? c.from[0] - c.inflate : c.to[0] + c.inflate, (corner & 2) == 0 ? c.from[1] - c.inflate : c.to[1] + c.inflate, (corner & 4) == 0 ? c.from[2] - c.inflate : c.to[2] + c.inflate };
                double[] w = apply(W, v);
                for (int i = 0; i < 3; i++) { lo[i] = Math.min(lo[i], w[i]); hi[i] = Math.max(hi[i], w[i]); }
            }
            JsonObject faces = c.faces;
            boolean needBox = c.boxUv;
            if (!needBox) for (String f : FACE) if (faces.has(f) && faces.get(f).isJsonObject() && !faces.getAsJsonObject(f).has("uv")) needBox = true;
            if (needBox) { boolean anyUv = false; for (String f : FACE) if (faces.has(f) && faces.get(f).isJsonObject() && faces.getAsJsonObject(f).has("uv")) anyUv = true; if (!anyUv) faces = boxUvFaces(c, faces); }
            boxes.add(new BBModelLocatorAndVFXCompiler.CasingBox(lo, hi, faces, c.boxUv));
        }
        if (boxes.isEmpty()) return;
        JsonObject model = BBModelLocatorAndVFXCompiler.casingModel(boxes, textures, bf -> {
            if (!bf.has("uv")) return null;
            Integer idx = texIdx(bf, texIndex);
            if (idx == null) idx = 0;
            double[] res = idx < texRes.size() ? texRes.get(idx) : new double[]{16, 16};
            double[] uv = vec4(bf.get("uv"));
            if (Math.abs(uv[0] - uv[2]) < 1e-9 || Math.abs(uv[1] - uv[3]) < 1e-9) return null;
            return new double[]{ uv[0] * 16 / res[0], uv[1] * 16 / res[1], uv[2] * 16 / res[0], uv[3] * 16 / res[1], idx };
        }, plugin.getConfig().getDouble("casings.model-length-px", 4.0));
        String cpath = mpath + "__casing", cmd = name + "__casing";
        put("assets/" + NS + "/models/item/" + cpath + ".json", GSON.toJson(model));
        cmdToModel.put(cmd, cpath);
        cmdKind.put(cmd, "casing");
        casingFromModel.put(name, cmd);
        report.add(name + ": shell casing compiled from the model (" + boxes.size() + " cube(s) named casing / shell, left out of the rig) -> item " + cmd + ", ejected by Casings");
    }

    private double[] flashSpot(String model, Map<String, Cube> cubes) {
        for (GunType g : registry.guns()) if (g.model().equals(model) && g.flashAt() != null) return g.flashAt();
        if (cubes.isEmpty()) return new double[]{8, 8, -2};
        double minZ = 1e9, sx = 0, sy = 0; int n = 0;
        for (Cube c : cubes.values()) minZ = Math.min(minZ, Math.min(c.from[2], c.to[2]));
        for (Cube c : cubes.values()) if (Math.min(c.from[2], c.to[2]) <= minZ + 0.5) { sx += (c.from[0] + c.to[0]) / 2; sy += (c.from[1] + c.to[1]) / 2; n++; }
        return new double[]{ n == 0 ? 8 : sx / n, n == 0 ? 8 : sy / n, minZ - 1.5 };
    }

    private static double clamp80(double v) { return Math.max(-80, Math.min(80, v)); }

    // =====================================================================================================
    // COMPOSITE MODE: every bone that owns cubes becomes its own sub-model whose geometry is written ONCE in
    // bone-local coordinates (pivot moved to the model centre). Each frame then only writes a tiny wrapper per
    // part ({"parent": geometry, "display": {...}}) whose display transform carries the bone's EXACT world
    // rotation/translation for that frame (display rotations are free floats - no 22.5 degree steps), composed
    // with the gun's own display settings. The items file shows the frame as a minecraft:composite of the parts.
    // =====================================================================================================
    // The client's ItemTransforms deserializer (26.3, verified in the client jar) uses the right-hand transform for a
    // missing left-hand context (and mirrors it for left-handed players itself), so the left-hand keys are never
    // written: half the bytes of every frame wrapper.
    private static final String[] CTX = {"firstperson_righthand", "thirdperson_righthand", "gui", "ground", "fixed", "head"};
    private static final String[] CTX_FP = {"firstperson_righthand"};
    private static final String[] CTX_FP_TP = {"firstperson_righthand", "thirdperson_righthand"};

    private final class CompositeModel {
        final String name, mpath;
        final Map<String, Bone> bones;
        final JsonObject textures, display;
        final Map<String, Integer> texIndex; final List<double[]> texRes;
        final double scale; final double[] flashAt; final boolean hands, slim;
        boolean hideFirst, hideThird;   // VanillaSwaySuppressor: zero-scale the vanilla hand contexts of every wrapper (display-rig guns)
        final Bone root = new Bone();                        // virtual bone for cubes outside any group
        final List<Part> parts = new ArrayList<>();
        final Clip base;                                     // the base pose (static_idle), layered under everything
        int boneParts, displayParts, hiddenByGroup, alwaysHidden, folded, casingLeftOut;
        final List<String> groupNames = new ArrayList<>();
        final java.util.Set<String> animated = new java.util.HashSet<>();   // bones some clip moves: the only ones that need a part of their own

        /** A part = one sub-model following one ANIMATED bone (its owner). Every cube under static groups below that
         *  bone is folded into it. A bone part holds the cubes whose total rotation a Java element can carry as it is
         *  (none, or one axis at a 22.5 step); a display part holds the cubes that share one other rotation, carried by
         *  the part's display transform - no axis permutation, no face remapping, no rounding. */
        final class Part {
            Bone bone; String suffix; int variant;           // 0 plain, 1 classic hand, 2 slim hand, 3 flash (model), 4 generated flash, 5 beam (0.38), 6 lens
            List<Cube> cubes = new ArrayList<>(); double k = 1; List<Integer> tints = new ArrayList<>(); boolean written;
            double[] pivot;                                  // the part's rotation pivot (owner bone origin, or the first cube's origin in owner space)
            int faces;                                       // faces actually written: what the client bakes for every pose of this part
            double[][] extra = identity();                   // the part's own transform below the owner (a display part's shared rotation about pivot)
            boolean displayPart;
            final Map<Cube, double[]> shift = new HashMap<>();          // per cube: where its box is written in part space (box + shift)
            final Map<Cube, double[]> elemOrigin = new HashMap<>();     // per cube (bone parts): the element rotation origin in part space
            final Map<Cube, double[]> elemRot = new HashMap<>();        // per cube (bone parts): {axis, angle} of the element rotation, or null
            String geomPath() { return mpath + "__g" + suffix; }
        }

        CompositeModel(String name, String mpath, Map<String, Cube> all, Map<String, Cube> classic, Map<String, Cube> slimCubes, Map<String, Bone> bones,
                       JsonObject textures, JsonObject display, Map<String, Integer> texIndex, List<double[]> texRes, double scale, double[] flashAt, boolean hands, boolean slim,
                       List<String> hideGroups, Clip base, List<Clip> clips) {
            this.name = name; this.mpath = mpath; this.bones = bones; this.textures = textures; this.display = display;
            this.texIndex = texIndex; this.texRes = texRes; this.scale = scale; this.flashAt = flashAt; this.hands = hands; this.slim = slim; this.base = base;
            root.name = "root"; root.uuid = "__root"; root.origin = new double[]{8, 8, 8};
            for (Clip c : clips) for (Bone b : bones.values()) if (c.animates(b.uuid)) animated.add(b.uuid);
            boolean keepHidden = plugin.getConfig().getBoolean("pack.include-hidden-cubes", false);
            List<java.util.regex.Pattern> hide = new ArrayList<>();
            for (String h : hideGroups) if (h != null && !h.isBlank()) hide.add(glob(h));
            Map<Bone, double[][]> rest = new HashMap<>();
            Map<Bone, Part[]> byBone = new LinkedHashMap<>();
            Map<String, Part> byRotation = new LinkedHashMap<>();
            java.util.Set<String> namesSeen = new LinkedHashSet<>();
            java.util.function.BiConsumer<Cube, Integer> add = (c, variant) -> {
                if (c.casing) { casingLeftOut++; return; }   // the brass is the casing item, not a rig part
                Bone b = c.bone == null ? root : c.bone;
                for (Bone w = b; w != root && w != null; w = w.parent) {
                    if (w.hidden && !keepHidden) { hiddenSkipped++; return; }
                    String ln = w.name.toLowerCase(Locale.ROOT);
                    for (var pat : hide) if (pat.matcher(ln).matches()) { hiddenByGroup++; return; }
                }
                if (b != root) namesSeen.add(b.name);
                // the owner: the nearest animated bone up the chain (the root when none moves this cube at all)
                Bone owner = b;
                while (owner != root && owner != null && !animated.contains(owner.uuid)) owner = owner.parent;
                if (owner == null) owner = root;
                if (owner != b) folded++;
                // the cube's whole static transform below the owner, at rest with the base pose: v -> B v + t
                double[][] A = mul(invertAffine(world(owner, null, 0, rest)), world(b, null, 0, rest));
                double[][] Rc = rotZYX(c.rotation);
                double[][] Bm = mul(A, Rc);                                       // 4x4; its 3x3 = rotation x scale, its translation = A(o - Rc o) folded below
                double[] o = c.origin;
                double[] Ao = apply(A, o);
                double[] Bo = { Bm[0][0]*o[0]+Bm[0][1]*o[1]+Bm[0][2]*o[2], Bm[1][0]*o[0]+Bm[1][1]*o[1]+Bm[1][2]*o[2], Bm[2][0]*o[0]+Bm[2][1]*o[1]+Bm[2][2]*o[2] };
                double[] t = { Ao[0] - Bo[0], Ao[1] - Bo[1], Ao[2] - Bo[2] };    // v -> B3 v + t
                double[][] B3 = {{Bm[0][0], Bm[0][1], Bm[0][2]}, {Bm[1][0], Bm[1][1], Bm[1][2]}, {Bm[2][0], Bm[2][1], Bm[2][2]}};
                double[] sc = new double[3];
                for (int j = 0; j < 3; j++) sc[j] = Math.sqrt(B3[0][j]*B3[0][j] + B3[1][j]*B3[1][j] + B3[2][j]*B3[2][j]);
                if (sc[0] < 0.01 || sc[1] < 0.01 || sc[2] < 0.01) { alwaysHidden++; return; }   // scaled to nothing by the base pose: never visible
                boolean unitScale = Math.abs(sc[0] - 1) < 1e-6 && Math.abs(sc[1] - 1) < 1e-6 && Math.abs(sc[2] - 1) < 1e-6;
                double[] ea = unitScale ? CubeMath.plainAxisAngle(B3) : null;
                if (c.tint >= 0 || ea != null) {
                    // bone part: an element with its own rotation origin oe = o and box shifted by R^-1 (t - o) + o
                    Part[] arr = byBone.computeIfAbsent(owner, x -> new Part[7]);
                    if (arr[variant] == null) { arr[variant] = new Part(); arr[variant].bone = owner; arr[variant].variant = variant; arr[variant].pivot = owner.origin.clone(); }
                    Part bp = arr[variant];
                    bp.cubes.add(c);
                    if (c.tint >= 0) bp.tints.add(c.tint);
                    double[] d = { t[0] - o[0], t[1] - o[1], t[2] - o[2] };
                    double[] rd = { B3[0][0]*d[0]+B3[1][0]*d[1]+B3[2][0]*d[2], B3[0][1]*d[0]+B3[1][1]*d[1]+B3[2][1]*d[2], B3[0][2]*d[0]+B3[1][2]*d[1]+B3[2][2]*d[2] };   // R^T d
                    bp.shift.put(c, new double[]{ rd[0] + o[0], rd[1] + o[1], rd[2] + o[2] });
                    bp.elemOrigin.put(c, o.clone());
                    bp.elemRot.put(c, ea != null && ea[1] != 0 ? ea : null);
                    return;
                }
                // display part: cubes of this owner sharing this rotation(+scale); pivot P = the first cube's origin in owner space
                StringBuilder rk = new StringBuilder(owner.uuid).append('|').append(variant);
                for (double[] row : B3) for (double v : row) rk.append(',').append(Math.round(v * 10000));
                Part dp = byRotation.get(rk.toString());
                if (dp == null) {
                    dp = new Part(); dp.bone = owner; dp.variant = variant; dp.displayPart = true; dp.pivot = Ao.clone();
                    double[][] B4 = {{B3[0][0], B3[0][1], B3[0][2], 0}, {B3[1][0], B3[1][1], B3[1][2], 0}, {B3[2][0], B3[2][1], B3[2][2], 0}, {0, 0, 0, 1}};
                    dp.extra = mul(mul(translate(Ao[0], Ao[1], Ao[2]), B4), translate(-Ao[0], -Ao[1], -Ao[2]));
                    byRotation.put(rk.toString(), dp);
                }
                dp.cubes.add(c);
                // u = v + B^-1 (t - P) + P
                double[] P = dp.pivot;
                double[] d = { t[0] - P[0], t[1] - P[1], t[2] - P[2] };
                double[] bd = solve3(B3, d);
                dp.shift.put(c, new double[]{ bd[0] + P[0], bd[1] + P[1], bd[2] + P[2] });
            };
            for (Cube c : all.values()) if (c.tint < 0) add.accept(c, c.flash ? 3 : c.beam ? 5 : c.lens ? 6 : 0);      // plain cubes (+ model flash, beam, lens)
            if (hands) {
                for (Cube c : classic.values()) if (c.tint >= 0) add.accept(c, 1);
                if (slim) for (Cube c : slimCubes.values()) if (c.tint >= 0) add.accept(c, 2);
            }
            int bi = 0;
            for (var e : byBone.entrySet()) {
                for (Part part : e.getValue()) if (part != null) { part.suffix = bi + (part.variant == 1 ? "h" : part.variant == 2 ? "s" : part.variant == 3 ? "f" : part.variant == 5 ? "b" : part.variant == 6 ? "l" : ""); parts.add(part); boneParts++; }
                bi++;
            }
            int si = 0;
            for (Part dp : byRotation.values()) { dp.suffix = "c" + (si++) + (dp.variant == 3 ? "f" : dp.variant == 5 ? "b" : dp.variant == 6 ? "l" : ""); parts.add(dp); displayParts++; }
            groupNames.addAll(namesSeen);
            if (flashAt != null && parts.stream().noneMatch(pt -> pt.variant == 3)) {   // generated flash cube as its own part
                Part fp = new Part(); fp.bone = root; fp.variant = 4; fp.suffix = "flash"; fp.pivot = root.origin.clone();
                Cube fc = new Cube(); fc.uuid = "__flash"; fc.name = "flash"; fc.flash = true;
                double sz = plugin.getConfig().getDouble("flash.size", 2.5) / 2;
                fc.from = new double[]{flashAt[0] - sz, flashAt[1] - sz, flashAt[2] - sz * 1.6}; fc.to = new double[]{flashAt[0] + sz, flashAt[1] + sz, flashAt[2] + sz * 1.6};
                fc.origin = new double[]{flashAt[0], flashAt[1], flashAt[2]};
                fc.faces = new JsonObject();
                for (String f : FACE) { JsonObject face = new JsonObject(); face.add("uv", arr(0, 0, 16, 16)); face.addProperty("texture", "#flash"); fc.faces.add(f, face); }
                fp.cubes.add(fc); fp.shift.put(fc, new double[]{0, 0, 0}); fp.elemOrigin.put(fc, fc.origin.clone()); parts.add(fp);
            }
        }

        int partCount() { return parts.size(); }

        /** A bone's world matrix at rest (rest pose + the base pose), gun px. */
        double[][] restWorld(Bone b) { return world(b == null ? root : b, null, 0, new HashMap<>()); }

        /**
         * A locator in the frame of the rig part that carries it: {part index (-1 = no part: static in gun space), qx, qy,
         * qz, fx, fy, fz}. The part is one of the owner bone's (the nearest animated ancestor, as for cubes), preferably a
         * bone part (its space IS the owner's local space); a display part's own rotation is undone. `p` is the locator's
         * position in its bone's frame (Blockbench model px), `f` its forward there.
         */
        double[] locatorInPart(Bone b, double[] p, double[] f) { return locatorInPart(b, p, f, new double[]{0, 0, 0}); }
        /** {part index (-1 = static), q (3, part px), forward (3), rotation (9, row-major, 0.38)} of a locator in the frame of
         *  the rig part that carries it. */
        double[] locatorInPart(Bone b, double[] p, double[] f, double[] rotDeg) {
            Map<Bone, double[][]> cache = new HashMap<>();
            Bone owner = b == null ? root : b;
            while (owner != root && owner != null && !animated.contains(owner.uuid)) owner = owner.parent;
            if (owner == null) owner = root;
            double[][] A = mul(invertAffine(world(owner, null, 0, cache)), world(b == null ? root : b, null, 0, cache));
            int idx = -1;
            for (int i = 0; i < parts.size() && idx < 0; i++) { Part pt = parts.get(i); if (pt.bone == owner && !pt.displayPart && pt.variant == 0) idx = i; }
            for (int i = 0; i < parts.size() && idx < 0; i++) if (parts.get(i).bone == owner) idx = i;
            double[][] T = idx < 0 ? A : mul(invertAffine(parts.get(idx).extra), A);
            double[] q = apply(T, p);
            double[] fd = BBModelLocatorAndVFXCompiler.normalise(BBModelLocatorAndVFXCompiler.linear(T, f));
            double[][] R = mul(T, rotZYX(rotDeg));
            double[] out = new double[16];
            out[0] = idx; out[1] = q[0]; out[2] = q[1]; out[3] = q[2]; out[4] = fd[0]; out[5] = fd[1]; out[6] = fd[2];
            for (int col = 0; col < 3; col++) {   // columns normalised: the frame's rotation without the part's scale
                double len = Math.sqrt(R[0][col]*R[0][col] + R[1][col]*R[1][col] + R[2][col]*R[2][col]);
                for (int row = 0; row < 3; row++) out[7 + row * 3 + col] = len < 1e-9 ? (row == col ? 1 : 0) : R[row][col] / len;
            }
            return out;
        }

        /** Every part's world matrix (gun px, 3x4 as 12 floats) at this pose, null = hidden (scaled away, or a flash
         *  part off a flash frame). The rig applies the gun's first-person display and the hand placement itself. */
        float[][] matrices(Clip clip, double t, boolean flashFrame) {
            Map<Bone, double[][]> cache = new HashMap<>();
            float[][] out = new float[parts.size()][];
            for (int i = 0; i < parts.size(); i++) {
                Part part = parts.get(i);
                if ((part.variant == 3 || part.variant == 4) && !flashFrame) continue;
                double[][] M = mul(world(part.bone, clip, t, cache), part.extra);
                double[] sc = new double[3];
                for (int j = 0; j < 3; j++) sc[j] = Math.sqrt(M[0][j]*M[0][j] + M[1][j]*M[1][j] + M[2][j]*M[2][j]);
                if (sc[0] < 0.01 || sc[1] < 0.01 || sc[2] < 0.01) continue;
                float[] m = new float[12];
                for (int r = 0; r < 3; r++) for (int c = 0; c < 4; c++) m[r * 4 + c] = (float) M[r][c];
                out[i] = m;
            }
            return out;
        }

        /** Self-check: every cube corner, placed by the EMITTED representation (part-local geometry + the part's
         *  display transform), must land where Blockbench puts it (the cube's own bone chain + its own rotation).
         *  A part that is off is reported by name - no guessing about which part "did not translate". */
        private void verifyPart(Part part, double[][] M, double[] Pw, double[][] Rw, double[] sc) {
            double worst = 0; String worstCube = null;
            Map<Bone, double[][]> cache = new HashMap<>();
            for (Cube c : part.cubes) {
                double[][] Re = CubeMath.rot3(c.rotation);
                double[][] W = world(c.bone == null ? root : c.bone, null, 0, cache);
                double[] sh = part.shift.getOrDefault(c, new double[]{0, 0, 0});
                double[] ea = part.elemRot.get(c);
                double[] oe = part.elemOrigin.getOrDefault(c, c.origin);
                double[][] Rel = null;
                if (ea != null) { double[] deg = {0, 0, 0}; deg[(int) ea[0]] = ea[1]; Rel = CubeMath.rot3(deg); }
                for (int corner = 0; corner < 8; corner++) {
                    double[] v = { (corner & 1) == 0 ? c.from[0] : c.to[0], (corner & 2) == 0 ? c.from[1] : c.to[1], (corner & 4) == 0 ? c.from[2] : c.to[2] };
                    double[] rel = { v[0] - c.origin[0], v[1] - c.origin[1], v[2] - c.origin[2] };
                    double[] r = { Re[0][0]*rel[0]+Re[0][1]*rel[1]+Re[0][2]*rel[2], Re[1][0]*rel[0]+Re[1][1]*rel[1]+Re[1][2]*rel[2], Re[2][0]*rel[0]+Re[2][1]*rel[1]+Re[2][2]*rel[2] };
                    double[] truth = apply(W, new double[]{ r[0] + c.origin[0], r[1] + c.origin[1], r[2] + c.origin[2] });
                    // emitted: box corner + shift, element rotation about oe, then the part's display transform (rotation Rw, scale sc about pivot)
                    double[] u = { v[0] + sh[0], v[1] + sh[1], v[2] + sh[2] };
                    if (Rel != null) { double[] q = { u[0] - oe[0], u[1] - oe[1], u[2] - oe[2] }; u = new double[]{ Rel[0][0]*q[0]+Rel[0][1]*q[1]+Rel[0][2]*q[2] + oe[0], Rel[1][0]*q[0]+Rel[1][1]*q[1]+Rel[1][2]*q[2] + oe[1], Rel[2][0]*q[0]+Rel[2][1]*q[1]+Rel[2][2]*q[2] + oe[2] }; }
                    double[] local = { (u[0] - part.pivot[0]) * sc[0], (u[1] - part.pivot[1]) * sc[1], (u[2] - part.pivot[2]) * sc[2] };
                    double[] got = { Pw[0] + Rw[0][0]*local[0]+Rw[0][1]*local[1]+Rw[0][2]*local[2], Pw[1] + Rw[1][0]*local[0]+Rw[1][1]*local[1]+Rw[1][2]*local[2], Pw[2] + Rw[2][0]*local[0]+Rw[2][1]*local[1]+Rw[2][2]*local[2] };
                    double err = Math.max(Math.abs(got[0] - truth[0]), Math.max(Math.abs(got[1] - truth[1]), Math.abs(got[2] - truth[2])));
                    if (err > worst) { worst = err; worstCube = c.name; }
                }
            }
            if (worst > 0.75 && clampNoted.add(name + "|verify|" + part.suffix)) warnings.add(name + ": SELF-CHECK part " + part.suffix + " (cube '" + worstCube + "') is drawn " + Math.round(worst * 10) / 10.0 + " px away from where Blockbench has it - please send this model file to the developer");
        }

        /** Write the per-part geometry once (part-local, pivot at the centre, fitted into the Java range). */
        private void writeGeometry(Part part) {
            if (part.written) return;
            part.written = true;
            double[] shift = {8 - part.pivot[0], 8 - part.pivot[1], 8 - part.pivot[2]};
            // extents of the corners AS THEY WILL BE WRITTEN -> fit factor k around the centre: a model with one
            // coordinate outside the Java range is rejected by the client as a whole (purple cube).
            double far = 0;
            for (Cube c : part.cubes) {
                double[] sh = part.shift.getOrDefault(c, new double[]{0, 0, 0});
                for (int i = 0; i < 3; i++) {
                    far = Math.max(far, Math.abs(Math.min(c.from[i], c.to[i]) - c.inflate + sh[i] + shift[i] - 8));
                    far = Math.max(far, Math.abs(Math.max(c.from[i], c.to[i]) + c.inflate + sh[i] + shift[i] - 8));
                }
            }
            part.k = far > 23.9 ? 23.9 / far : 1.0;
            JsonArray elements = new JsonArray();
            int localTint = 0;
            // The client bakes this geometry again for EVERY pose of the part (one wrapper = one bake), so every face
            // written here costs memory on every client times the number of frames. Two kinds are free to drop:
            // faces the modeller hid with a zero-area UV, and faces of plain boxes buried inside another plain box.
            boolean dropZeroUv = plugin.getConfig().getBoolean("pack.drop-zero-uv-faces", true);
            boolean cullHidden = plugin.getConfig().getBoolean("pack.cull-hidden-faces", true);
            Map<Cube, double[][]> boxes = new HashMap<>();   // cube -> {lo, hi} as written; plain (unrotated-in-part) boxes only
            for (Cube c : part.cubes) {
                double[] sh = part.shift.getOrDefault(c, new double[]{0, 0, 0});
                double[] lo = new double[3], hi = new double[3];
                for (int i = 0; i < 3; i++) {
                    lo[i] = 8 + (Math.min(c.from[i], c.to[i]) - c.inflate + sh[i] + shift[i] - 8) * part.k;
                    hi[i] = 8 + (Math.max(c.from[i], c.to[i]) + c.inflate + sh[i] + shift[i] - 8) * part.k;
                }
                if (part.elemRot.get(c) == null && c.tint < 0 && !c.flash) boxes.put(c, new double[][]{lo, hi});
            }
            part.faces = 0;
            for (Cube c : part.cubes) {
                double[] sh = part.shift.getOrDefault(c, new double[]{0, 0, 0});
                double[] ea = part.elemRot.get(c);
                double[] oe = part.elemOrigin.getOrDefault(c, c.origin);
                double[] lo = new double[3], hi = new double[3];
                for (int i = 0; i < 3; i++) {
                    double a = 8 + (Math.min(c.from[i], c.to[i]) - c.inflate + sh[i] + shift[i] - 8) * part.k;
                    double b = 8 + (Math.max(c.from[i], c.to[i]) + c.inflate + sh[i] + shift[i] - 8) * part.k;
                    if (a < -16.01 || b > 32.01) { if (clampNoted.add(name + "|cube|" + c.name)) warnings.add(name + ": cube '" + c.name + "' (part " + part.suffix + ") still exceeds the Java model range after fitting (" + Math.round(a) + ".." + Math.round(b) + " px on axis " + "xyz".charAt(i) + ") and is cut - it will look wrong; move its pivot nearer the cube or split the group"); }
                    lo[i] = Math.max(-16, Math.min(32, a)); hi[i] = Math.max(-16, Math.min(32, b));
                }
                double[][] myBox = boxes.get(c);
                JsonObject e = new JsonObject();
                e.add("from", arr(lo));
                e.add("to", arr(hi));
                if (ea != null) {
                    JsonObject rotation = new JsonObject();
                    rotation.add("origin", arr(8 + (oe[0] + shift[0] - 8) * part.k, 8 + (oe[1] + shift[1] - 8) * part.k, 8 + (oe[2] + shift[2] - 8) * part.k));
                    rotation.addProperty("axis", ea[0] == 0 ? "x" : ea[0] == 1 ? "y" : "z");
                    rotation.addProperty("angle", ea[1]);
                    e.add("rotation", rotation);
                }
                if (c.flash) e.addProperty("shade", false);
                JsonObject srcFaces = c.faces;
                if (c.tint < 0 && part.variant != 4) {
                    boolean needBox = c.boxUv;
                    if (!needBox) for (String f : FACE) if (srcFaces.has(f) && srcFaces.get(f).isJsonObject() && !srcFaces.getAsJsonObject(f).has("uv")) needBox = true;
                    if (needBox) {
                        boolean anyUv = false;
                        for (String f : FACE) if (srcFaces.has(f) && srcFaces.get(f).isJsonObject() && srcFaces.getAsJsonObject(f).has("uv")) anyUv = true;
                        if (!anyUv) srcFaces = boxUvFaces(c, srcFaces);
                    }
                }
                JsonObject faces = new JsonObject();
                for (int fi = 0; fi < FACE.length; fi++) {
                    String f = FACE[fi];
                    if (!srcFaces.has(f) || !srcFaces.get(f).isJsonObject()) continue;
                    JsonObject bf = srcFaces.getAsJsonObject(f);
                    if (dropZeroUv && c.tint < 0 && part.variant != 4 && bf.has("uv")) {
                        double[] uv = vec4(bf.get("uv"));
                        if (Math.abs(uv[0] - uv[2]) < 1e-9 || Math.abs(uv[1] - uv[3]) < 1e-9) { zeroUvFacesDropped++; continue; }   // a face the modeller hid
                    }
                    if (cullHidden && myBox != null && faceBuried(myBox, fi, c, boxes)) { hiddenFacesDropped++; continue; }
                    JsonObject face = new JsonObject();
                    // Tint slot 0 of every geometry is the MARKER (CoreShaders): the item model that shows the geometry gives it
                    // a dye tint whose alpha says "first-person rig" (254) or "a gun in the world" (253); the pack's item
                    // shader reads that alpha. The skin pixels of the hands keep their own custom_model_data tints after it.
                    if (c.tint >= 0) {
                        face.add("uv", arr(0, 0, 16, 16));
                        face.addProperty("texture", "#skin");
                        face.addProperty("tintindex", 1 + localTint++);
                    } else if (part.variant == 4) {
                        face.add("uv", arr(0, 0, 16, 16));
                        face.addProperty("texture", "#flash");
                        face.addProperty("tintindex", 0);
                    } else {
                        Integer idx = texIdx(bf, texIndex);
                        if (idx == null) idx = 0;
                        double[] res = idx < texRes.size() ? texRes.get(idx) : new double[]{16, 16};
                        double[] uv = bf.has("uv") ? vec4(bf.get("uv")) : new double[]{0, 0, res[0], res[1]};
                        face.add("uv", arr(uv[0] * 16 / res[0], uv[1] * 16 / res[1], uv[2] * 16 / res[0], uv[3] * 16 / res[1]));
                        face.addProperty("texture", "#" + idx);
                        face.addProperty("tintindex", 0);
                        if (bf.has("rotation")) face.addProperty("rotation", (int) num(bf.get("rotation"), 0));
                    }
                    faces.add(f, face);
                    part.faces++;
                }
                if (faces.size() == 0) continue;                 // nothing visible: the box costs nothing then
                e.add("faces", faces);
                elements.add(e);
            }
            JsonObject model = new JsonObject();
            JsonObject tex = textures.deepCopy();
            if (part.variant == 4) tex.addProperty("flash", NS + ":item/muzzle_flash");
            model.add("textures", tex);
            model.add("elements", elements);
            put("assets/" + NS + "/models/item/" + part.geomPath() + ".json", GSON.toJson(model));
        }

        /** Is face fi (FACE order: north south east west up down) of this plain box completely inside, or flush on the
         *  surface of, another plain box of the same part so that it can never be seen? Touching boxes that merely share
         *  a side keep both faces (either could be the outer one); only a face with box material BEYOND it goes. */
        private boolean faceBuried(double[][] box, int fi, Cube self, Map<Cube, double[][]> boxes) {
            int axis = fi <= 1 ? 2 : fi <= 3 ? 0 : 1;                  // north/south z, east/west x, up/down y
            boolean positive = fi == 1 || fi == 2 || fi == 4;           // south +z, east +x, up +y
            double plane = positive ? box[1][axis] : box[0][axis];
            double eps = 1e-4;
            for (var en : boxes.entrySet()) {
                if (en.getKey() == self) continue;
                double[][] o = en.getValue();
                boolean covers = true;
                for (int a = 0; a < 3 && covers; a++) {
                    if (a == axis) continue;
                    if (o[0][a] - eps > box[0][a] || o[1][a] + eps < box[1][a]) covers = false;
                }
                if (!covers) continue;
                if (plane < o[0][axis] - eps || plane > o[1][axis] + eps) continue;      // the plane is not within the other box's span
                boolean beyond = positive ? o[1][axis] > plane + eps : o[0][axis] < plane - eps;   // material on the outside of this face
                if (beyond) return true;
            }
            return false;
        }

        /** Exact world matrix of a bone at this frame: rest pose + base pose + the clip at time t, full chain,
         *  rotation, position AND scale (scale 0 is how gun packs hide a spare magazine or a bullet). */
        private double[][] world(Bone b, Clip clip, double t, Map<Bone, double[][]> cache) {
            if (b == root || b == null) return identity();
            double[][] w = cache.get(b);
            if (w != null) return w;
            double[] r = b.rotation.clone(), p = {0, 0, 0}, s = {1, 1, 1};
            if (base != null) {
                double[] ar = sampleTrack(base.rot.get(b.uuid), 0, 0), ap = sampleTrack(base.pos.get(b.uuid), 0, 0), as = sampleTrack(base.scale.get(b.uuid), 0, 1);
                for (int i = 0; i < 3; i++) { r[i] += ar[i] * animRotSign[i]; p[i] += ap[i] * animPosSign[i] * scale; s[i] *= as[i]; }
            }
            if (clip != null) {
                double[] ar = sampleTrack(clip.rot.get(b.uuid), t, 0), ap = sampleTrack(clip.pos.get(b.uuid), t, 0), as = sampleTrack(clip.scale.get(b.uuid), t, 1);
                for (int i = 0; i < 3; i++) { r[i] += ar[i] * animRotSign[i]; p[i] += ap[i] * animPosSign[i] * scale; s[i] *= as[i]; }
            }
            double[][] local = mul(mul(mul(translate(b.origin[0] + p[0], b.origin[1] + p[1], b.origin[2] + p[2]), rotZYX(r)), scale4(s)), translate(-b.origin[0], -b.origin[1], -b.origin[2]));
            w = b.parent == null ? local : mul(world(b.parent, clip, t, cache), local);
            cache.put(b, w);
            return w;
        }

        // ---- poses. Every distinct part pose becomes exactly one wrapper file ({"parent": geometry, "display": ...}),
        // shared by every frame of every clip that shows the part like that; a frame is just its list of wrappers.
        /** wrapper json -> its path: one file per distinct pose of a part. */
        final Map<String, String> wrapperByJson = new HashMap<>();
        int wrapperCount;
        /** The rest pose's parts (no hands, no flash): what every context except first person shows for every frame. */
        List<Object[]> restPlain;
        // the last computed pose
        private List<Object[]> lastPlain, lastClassic, lastSlim; private String lastPrimary;

        /** The rest pose (clip == null) with every display context, written as the model's own files. Returns the first wrapper path. */
        String emitPose(String cmd, String framePath, Clip clip, double t, boolean flashFrame) {
            pose(clip, t, flashFrame);
            restPlain = lastPlain;
            return register(cmd);
        }

        /** Compute the pose at (clip, t): writes any wrapper not written yet and keeps the part lists. Returns a
         *  signature that is equal for two poses that would draw identically (so a frame that did not change is held). */
        String pose(Clip clip, double t, boolean flashFrame) {
            boolean rest = clip == null;
            boolean animateThird = plugin.getConfig().getBoolean("third-person.animate", false);
            String[] ctxs = rest ? CTX : animateThird ? CTX_FP_TP : CTX_FP;
            Map<Bone, double[][]> cache = new HashMap<>();
            lastPrimary = null;
            List<Object[]> plain = new ArrayList<>(), classic = new ArrayList<>(), slimL = new ArrayList<>();
            StringBuilder sig = new StringBuilder();
            for (Part part : parts) {
                if ((part.variant == 3 || part.variant == 4) && !flashFrame) continue;
                writeGeometry(part);
                double[][] M = mul(world(part.bone, clip, t, cache), part.extra);
                double[] Pw = apply(M, part.pivot);
                // M's 3x3 is R * S (scale in the part's own frame): the column lengths are the scale, the rest the rotation
                double[] sc = new double[3];
                for (int j = 0; j < 3; j++) sc[j] = Math.sqrt(M[0][j]*M[0][j] + M[1][j]*M[1][j] + M[2][j]*M[2][j]);
                if (sc[0] < 0.01 || sc[1] < 0.01 || sc[2] < 0.01) { sig.append('-'); continue; }   // scaled to nothing: hidden in this pose
                double[][] Rw = {{M[0][0]/sc[0], M[0][1]/sc[1], M[0][2]/sc[2]}, {M[1][0]/sc[0], M[1][1]/sc[1], M[1][2]/sc[2]}, {M[2][0]/sc[0], M[2][1]/sc[1], M[2][2]/sc[2]}};
                JsonObject disp = new JsonObject();
                for (String ctx : ctxs) {
                    JsonObject bse = display.has(ctx) ? display.getAsJsonObject(ctx) : null;
                    double[] br = bse != null ? vec(bse.get("rotation")) : new double[]{0, 0, 0};
                    double[] bt = bse != null ? vec(bse.get("translation")) : new double[]{0, 0, 0};
                    double[] bs = bse != null ? vec(bse.get("scale")) : new double[]{1, 1, 1};
                    double[][] Rd = rotXYZ(br);
                    double[] eul = eulerXYZ(mul3(Rd, Rw));
                    double m = (bs[0] + bs[1] + bs[2]) / 3;
                    double[] off = { Pw[0] - 8, Pw[1] - 8, Pw[2] - 8 };
                    double[] ro = { Rd[0][0]*off[0]+Rd[0][1]*off[1]+Rd[0][2]*off[2], Rd[1][0]*off[0]+Rd[1][1]*off[1]+Rd[1][2]*off[2], Rd[2][0]*off[0]+Rd[2][1]*off[1]+Rd[2][2]*off[2] };
                    double[] tr3 = { bt[0] + m * ro[0], bt[1] + m * ro[1], bt[2] + m * ro[2] };
                    if ((Math.abs(tr3[0]) > 80 || Math.abs(tr3[1]) > 80 || Math.abs(tr3[2]) > 80) && clampNoted.add(name + "|" + ctx))
                        warnings.add(name + ": a part sits " + Math.round(Math.max(Math.abs(tr3[0]), Math.max(Math.abs(tr3[1]), Math.abs(tr3[2])))) + " px from the model centre in '" + ctx + "' - beyond the client's 80 px limit, so it is drawn out of place (floating). Shrink the display scale for that state (/firearms pose " + name + " " + ctx.replace("person_righthand", "").replace("person_lefthand", "") + " scale ...) or move the geometry nearer the centre");
                    disp.add(ctx, transform(
                        new double[]{ q(eul[0], 0.01), q(eul[1], 0.01), q(eul[2], 0.01) },
                        new double[]{ q(clamp80(tr3[0]), 0.01), q(clamp80(tr3[1]), 0.01), q(clamp80(tr3[2]), 0.01) },
                        new double[]{ q(Math.min(4, bs[0] * sc[0] / part.k), 0.0005), q(Math.min(4, bs[1] * sc[1] / part.k), 0.0005), q(Math.min(4, bs[2] * sc[2] / part.k), 0.0005) }));
                }
                VanillaSwaySuppressor.hideVanillaItem(disp, hideFirst, hideThird);
                if (rest) verifyPart(part, M, Pw, Rw, sc);
                JsonObject wrap = new JsonObject();
                wrap.addProperty("parent", NS + ":item/" + part.geomPath());
                wrap.add("display", disp);
                String wrapJson = GSON.toJson(wrap);
                String wrapPath = wrapperByJson.get(wrapJson);
                if (wrapPath == null) {
                    wrapPath = rest ? mpath + "__b" + part.suffix : mpath + "__w" + (wrapperCount++);
                    wrapperByJson.put(wrapJson, wrapPath);
                    put("assets/" + NS + "/models/item/" + wrapPath + ".json", wrapJson);
                    quadsPerModel.merge(name, (long) part.faces, Long::sum);
                } else reusedWrappersTotal++;
                if (lastPrimary == null) lastPrimary = wrapPath;
                sig.append(wrapPath).append(';');
                Object[] entry = { wrapPath, part.tints };
                if (part.variant == 1) classic.add(entry);
                else if (part.variant == 2) slimL.add(entry);
                else plain.add(entry);
            }
            lastPlain = plain;
            lastClassic = new ArrayList<>(plain); lastClassic.addAll(classic);
            lastSlim = new ArrayList<>(plain); lastSlim.addAll(slim ? slimL : classic);
            return sig.toString();
        }

        /** Register the last computed pose under a custom_model_data string. Returns its primary model path. */
        String register(String cmd) {
            // Third person, ground, item frames, GUI fallback: the REST pose of the gun, never a frame - the animation
            // (per-part display rotations) exists only in the first-person entries. Hands and the flash are first-person
            // parts anyway (variants 1-4 never reach `plain` of the rest pose).
            boolean animateThird = plugin.getConfig().getBoolean("third-person.animate", false);
            List<Object[]> third = !animateThird && restPlain != null ? restPlain : lastPlain;
            List<Object[]> handsMark = new ArrayList<>(); if (hands) handsMark.add(new Object[0]);
            compositeParts.put(cmd, List.of(third, hands ? lastClassic : lastPlain, hands ? lastSlim : lastPlain, handsMark));
            return lastPrimary != null ? lastPrimary : mpath + "__b0";
        }
    }

    /** A "name" or "name*" pattern (case-insensitive) as used by hide-groups / skip-animations. */
    private static java.util.regex.Pattern glob(String h) {
        return java.util.regex.Pattern.compile(("\\Q" + h.trim().toLowerCase(Locale.ROOT) + "\\E").replace("*", "\\E.*\\Q"));
    }

    /** Inverse of an affine 4x4 (rotation x scale + translation). */
    private static double[][] invertAffine(double[][] m) {
        double[][] a = {{m[0][0], m[0][1], m[0][2]}, {m[1][0], m[1][1], m[1][2]}, {m[2][0], m[2][1], m[2][2]}};
        double det = a[0][0]*(a[1][1]*a[2][2]-a[1][2]*a[2][1]) - a[0][1]*(a[1][0]*a[2][2]-a[1][2]*a[2][0]) + a[0][2]*(a[1][0]*a[2][1]-a[1][1]*a[2][0]);
        if (Math.abs(det) < 1e-12) return identity();
        double[][] inv = new double[3][3];
        inv[0][0] = (a[1][1]*a[2][2]-a[1][2]*a[2][1])/det; inv[0][1] = (a[0][2]*a[2][1]-a[0][1]*a[2][2])/det; inv[0][2] = (a[0][1]*a[1][2]-a[0][2]*a[1][1])/det;
        inv[1][0] = (a[1][2]*a[2][0]-a[1][0]*a[2][2])/det; inv[1][1] = (a[0][0]*a[2][2]-a[0][2]*a[2][0])/det; inv[1][2] = (a[0][2]*a[1][0]-a[0][0]*a[1][2])/det;
        inv[2][0] = (a[1][0]*a[2][1]-a[1][1]*a[2][0])/det; inv[2][1] = (a[0][1]*a[2][0]-a[0][0]*a[2][1])/det; inv[2][2] = (a[0][0]*a[1][1]-a[0][1]*a[1][0])/det;
        double[] t = {m[0][3], m[1][3], m[2][3]};
        double[][] r = identity();
        for (int i = 0; i < 3; i++) { for (int j = 0; j < 3; j++) r[i][j] = inv[i][j]; r[i][3] = -(inv[i][0]*t[0] + inv[i][1]*t[1] + inv[i][2]*t[2]); }
        return r;
    }

    /** x with B x = d (3x3, via the inverse). */
    private static double[] solve3(double[][] B, double[] d) {
        double[][] m4 = {{B[0][0], B[0][1], B[0][2], 0}, {B[1][0], B[1][1], B[1][2], 0}, {B[2][0], B[2][1], B[2][2], 0}, {0, 0, 0, 1}};
        double[][] inv = invertAffine(m4);
        return new double[]{ inv[0][0]*d[0]+inv[0][1]*d[1]+inv[0][2]*d[2], inv[1][0]*d[0]+inv[1][1]*d[1]+inv[1][2]*d[2], inv[2][0]*d[0]+inv[2][1]*d[1]+inv[2][2]*d[2] };
    }

    /** Quantise a display value: identical poses must give identical json (so they share one file), and a change
     *  below what a screen can show must not create a new frame. */
    private static double q(double v, double step) { double r = Math.round(v / step) * step; return r == 0 ? 0 : Math.round(r * 1e6) / 1e6; }
    private static double[][] scale4(double[] s) { return new double[][]{{s[0],0,0,0},{0,s[1],0,0},{0,0,s[2],0},{0,0,0,1}}; }


    private static double[][] rotXYZ(double[] deg) {
        double x = Math.toRadians(deg[0]), y = Math.toRadians(deg[1]), z = Math.toRadians(deg[2]);
        double[][] rx = {{1,0,0},{0,Math.cos(x),-Math.sin(x)},{0,Math.sin(x),Math.cos(x)}};
        double[][] ry = {{Math.cos(y),0,Math.sin(y)},{0,1,0},{-Math.sin(y),0,Math.cos(y)}};
        double[][] rz = {{Math.cos(z),-Math.sin(z),0},{Math.sin(z),Math.cos(z),0},{0,0,1}};
        return mul3(mul3(rx, ry), rz);
    }
    /** Euler angles (deg) such that rotXYZ(e) == M, i.e. what Minecraft's display "rotation" expects. */
    private static double[] eulerXYZ(double[][] m) {
        double y = Math.asin(Math.max(-1, Math.min(1, m[0][2])));
        double x = Math.atan2(-m[1][2], m[2][2]);
        double z = Math.atan2(-m[0][1], m[0][0]);
        return new double[]{ Math.toDegrees(x), Math.toDegrees(y), Math.toDegrees(z) };
    }

    /** The client renders a CHARGED crossbow in first person shifted 0.641864 blocks to the hand's outside and turned
     *  10 degrees about Y (FirstPersonHandsAndItemsRenderer, verified from the 26.3 client), which put every gun on the
     *  player's left when guns became crossbows. This folds the inverse of that pose into the first-person display
     *  transform so the gun sits exactly where its display values say (as it did on the brick base):
     *  T(c) Ry(th) T(t') R(r') = T(t) R(r)  =>  t' = Ry(-th)(t - c), r' = euler(Ry(-th) R(r)).
     *  The left hand is the mirror image on both sides, so the same values serve firstperson_lefthand. */
    private static void compensateCrossbowPose(JsonObject display) {
        final double cx = -0.641864 * 16, th = 10.0;
        double[][] inv = rotXYZ(new double[]{0, -th, 0});
        for (String hand : new String[]{"firstperson_righthand", "firstperson_lefthand"}) {
            JsonObject h = display.has(hand) ? display.getAsJsonObject(hand) : transform(new double[]{0, 0, 0}, new double[]{0, 0, 0}, new double[]{1, 1, 1});
            double[] r = vec(h.get("rotation")), t = vec(h.get("translation")), sc = vec(h.get("scale"));
            double[] d = { t[0] - cx, t[1], t[2] };
            double[] t2 = new double[3];
            for (int i = 0; i < 3; i++) t2[i] = inv[i][0] * d[0] + inv[i][1] * d[1] + inv[i][2] * d[2];
            double[] r2 = eulerXYZ(mul3(inv, rotXYZ(r)));
            display.add(hand, transform(r2, new double[]{clamp80(t2[0]), clamp80(t2[1]), clamp80(t2[2])}, sc));
        }
    }

    private static JsonObject displayFrom(JsonObject bbDisplay, double comp) { return displayFrom(bbDisplay, comp, new double[]{0, 0, 0}); }
    /**
     * The model's display transforms with the fit undone: scale x comp (= 1/S), and the translation moved by -R S(sc') D for
     * the fit shift D (px): the client draws T(tr) R S(sc) (v/16 - 1/2); with the fitted v' = S v + SH that is
     * T(tr - R S(sc/S) D) R S(sc/S) (v'/16 - 1/2), D = SH + 8 (S - 1). Display rotations are XYZ Euler (DisplayRig.rotXYZ).
     */
    private static JsonObject displayFrom(JsonObject bbDisplay, double comp, double[] fitShift) {
        JsonObject d = defaultDisplay(comp);
        boolean shifted = fitShift != null && (fitShift[0] != 0 || fitShift[1] != 0 || fitShift[2] != 0);
        java.util.Set<String> keys = new LinkedHashSet<>(bbDisplay.keySet());
        if (shifted) keys.addAll(d.keySet());   // a default transform (no display block in the file) needs the shift as well
        for (String key : keys) {
            boolean own = bbDisplay.has(key) && bbDisplay.get(key).isJsonObject();
            if (!own && !(d.has(key) && d.get(key).isJsonObject())) continue;
            JsonObject o = own ? bbDisplay.getAsJsonObject(key) : d.getAsJsonObject(key);
            double[] r = o.has("rotation") ? vec(o.get("rotation")) : new double[]{0, 0, 0};
            double[] tr = o.has("translation") ? vec(o.get("translation")) : new double[]{0, 0, 0};
            double[] sc = o.has("scale") ? vec(o.get("scale")) : new double[]{1, 1, 1};
            if (own) for (int i = 0; i < 3; i++) sc[i] = Math.min(4, sc[i] * comp);   // the defaults already carry comp
            if (fitShift != null && (fitShift[0] != 0 || fitShift[1] != 0 || fitShift[2] != 0)) {
                double[][] R = DisplayRig.rotXYZ(r);
                double[] sd = {sc[0] * fitShift[0], sc[1] * fitShift[1], sc[2] * fitShift[2]};
                for (int i = 0; i < 3; i++) tr[i] -= R[i][0] * sd[0] + R[i][1] * sd[1] + R[i][2] * sd[2];
            }
            for (int i = 0; i < 3; i++) tr[i] = clamp80(tr[i]);
            d.add(key, transform(r, tr, sc));
        }
        return d;
    }

    /** Linear sample of a channel's keyframes at time t (seconds); zeros if none. */
    private static double[] sampleTrack(Track tr, double t, double neutral) { return tr == null ? new double[]{neutral, neutral, neutral} : tr.at(t); }

    // ------------------------------------------------------------------ 3x3 rotation helpers
    private static double[][] rot3(double[] deg) {
        double[][] m = rotZYX(deg);
        return new double[][]{{m[0][0], m[0][1], m[0][2]}, {m[1][0], m[1][1], m[1][2]}, {m[2][0], m[2][1], m[2][2]}};
    }
    private static double[][] mul3(double[][] a, double[][] b) {
        double[][] r = new double[3][3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { double x = 0; for (int k = 0; k < 3; k++) x += a[i][k] * b[k][j]; r[i][j] = x; }
        return r;
    }
    private static double[][] transpose3(int[][] p) {
        double[][] r = new double[3][3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) r[i][j] = p[j][i];
        return r;
    }
    private static int[][] identityPerm() { return new int[][]{{1,0,0},{0,1,0},{0,0,1}}; }
    private static int[][] mul3i(int[][] a, int[][] b) {
        int[][] r = new int[3][3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { int x = 0; for (int k = 0; k < 3; k++) x += a[i][k] * b[k][j]; r[i][j] = x; }
        return r;
    }
    private static double[][] perm4(int[][] p) {
        double[][] m = identity();
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) m[i][j] = p[i][j];
        return m;
    }
    /** The signed axis permutation (a rotation by multiples of 90 degrees) nearest to R; identity if R is not close
     *  to one on some axis (then everything goes to the residual). */
    private static int[][] nearestPerm(double[][] R) {
        int[][] P = new int[3][3];
        boolean[] usedCol = new boolean[3];
        for (int i = 0; i < 3; i++) {
            int bj = 0;
            for (int j = 1; j < 3; j++) if (Math.abs(R[i][j]) > Math.abs(R[i][bj])) bj = j;
            if (usedCol[bj] || Math.abs(R[i][bj]) < 0.5) return identityPerm();
            usedCol[bj] = true;
            P[i][bj] = R[i][bj] >= 0 ? 1 : -1;
        }
        // must be a proper rotation (det +1); a reflection means the pick was wrong -> fall back
        int det = P[0][0]*(P[1][1]*P[2][2]-P[1][2]*P[2][1]) - P[0][1]*(P[1][0]*P[2][2]-P[1][2]*P[2][0]) + P[0][2]*(P[1][0]*P[2][1]-P[1][1]*P[2][0]);
        return det == 1 ? P : identityPerm();
    }
    private static double[] euler3(double[][] m) {
        double y = Math.asin(Math.max(-1, Math.min(1, -m[2][0])));
        double x = Math.atan2(m[2][1], m[2][2]);
        double z = Math.atan2(m[1][0], m[0][0]);
        return new double[]{ Math.toDegrees(x), Math.toDegrees(y), Math.toDegrees(z) };
    }

    // ------------------------------------------------------------------ tiny matrix helpers (4x4, row-major)

    private static double[][] identity() { return new double[][]{{1,0,0,0},{0,1,0,0},{0,0,1,0},{0,0,0,1}}; }
    private static double[][] translate(double x, double y, double z) { double[][] m = identity(); m[0][3] = x; m[1][3] = y; m[2][3] = z; return m; }
    private static double[][] rotZYX(double[] deg) {
        double x = Math.toRadians(deg[0]), y = Math.toRadians(deg[1]), z = Math.toRadians(deg[2]);
        double[][] rx = {{1,0,0,0},{0,Math.cos(x),-Math.sin(x),0},{0,Math.sin(x),Math.cos(x),0},{0,0,0,1}};
        double[][] ry = {{Math.cos(y),0,Math.sin(y),0},{0,1,0,0},{-Math.sin(y),0,Math.cos(y),0},{0,0,0,1}};
        double[][] rz = {{Math.cos(z),-Math.sin(z),0,0},{Math.sin(z),Math.cos(z),0,0},{0,0,1,0},{0,0,0,1}};
        return mul(mul(rz, ry), rx);
    }
    private static double[][] mul(double[][] a, double[][] b) {
        double[][] r = new double[4][4];
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) { double s = 0; for (int k = 0; k < 4; k++) s += a[i][k] * b[k][j]; r[i][j] = s; }
        return r;
    }
    private static double[] apply(double[][] m, double[] v) {
        return new double[]{ m[0][0]*v[0]+m[0][1]*v[1]+m[0][2]*v[2]+m[0][3], m[1][0]*v[0]+m[1][1]*v[1]+m[1][2]*v[2]+m[1][3], m[2][0]*v[0]+m[2][1]*v[1]+m[2][2]*v[2]+m[2][3] };
    }
    private static double[] euler(double[][] m) {
        double sy = -m[2][0];
        double y = Math.asin(Math.max(-1, Math.min(1, sy)));
        double x = Math.atan2(m[2][1], m[2][2]);
        double z = Math.atan2(m[1][0], m[0][0]);
        return new double[]{ Math.toDegrees(x), Math.toDegrees(y), Math.toDegrees(z) };
    }
    private static double[][] worldOf(Bone b, Map<Bone, double[][]> local, Map<Bone, double[][]> world) {
        double[][] w = world.get(b);
        if (w != null) return w;
        double[][] l = local.getOrDefault(b, identity());
        w = b.parent == null ? l : mul(worldOf(b.parent, local, world), l);
        world.put(b, w);
        return w;
    }

    // ------------------------------------------------------------------ json helpers

    private static double num(JsonElement e, double def) {
        if (e == null || e.isJsonNull()) return def;
        try {
            if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) return Double.parseDouble(e.getAsString().trim());
            return e.getAsDouble();
        } catch (Exception ex) { return def; }
    }
    private static String str(JsonElement e, String def) { return e == null || e.isJsonNull() ? def : e.getAsString(); }
    private static double[] vec(JsonElement e) {
        if (e == null || !e.isJsonArray()) return new double[]{0, 0, 0};
        JsonArray a = e.getAsJsonArray();
        return new double[]{ num(a.get(0), 0), num(a.get(1), 0), num(a.get(2), 0) };
    }
    private static double[] vec4(JsonElement e) {
        JsonArray a = e.getAsJsonArray();
        return new double[]{ num(a.get(0), 0), num(a.get(1), 0), num(a.get(2), 0), num(a.get(3), 0) };
    }
}
