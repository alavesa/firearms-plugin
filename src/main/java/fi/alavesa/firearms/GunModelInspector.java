package fi.alavesa.firearms;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a weapon .bbmodel and says what is in it - bones, locators, animations, hands, textures - and what is wrong with it
 * (0.45): the source of {@code /fa gun create} and {@code /fa gun validate}. It decides nothing by itself: names are matched with the very functions
 * the pack generator uses ({@link BBModelAnimations}, {@link BBModelLocatorAndVFXCompiler}, {@link BBModelHandSkinCompiler}). Pure, no server.
 */
final class GunModelInspector {
    private GunModelInspector() { }

    /** An animation of the file: its own name, the clip it plays as (null = none), bones it moves, length in seconds. */
    record Anim(String name, String clip, int bones, double seconds, List<String> lost) { }

    static final class Info {
        String format = "?";
        int cubes, hiddenCubes, textures;
        final List<String> tree = new ArrayList<>();              // the bone hierarchy, indented
        int bones;
        final List<BBModelLocatorAndVFXCompiler.Locator> locators = new ArrayList<>();
        final List<Anim> anims = new ArrayList<>();
        final Map<String, Anim> clips = new LinkedHashMap<>();    // clip -> the animation that plays it
        final List<String> handBones = new ArrayList<>();
        final List<String> meshes = new ArrayList<>();
        final List<String> errors = new ArrayList<>();            // the pack cannot use the model like this
        final List<String> warnings = new ArrayList<>();
        boolean flash;
        boolean has(WeaponBallisticsOriginSolver.Role r) { return locators.stream().anyMatch(l -> l.role == r); }
        /** The attachment slots the model has a mount for, in menu order. */
        List<String> slots() {
            List<String> out = new ArrayList<>();
            for (var r : WeaponBallisticsOriginSolver.Role.values()) if (r.mount() && has(r)) out.add(r.slot().toUpperCase(java.util.Locale.ROOT));
            return out;
        }
    }

    static Info inspect(File bb, String model, Map<String, List<String>> own, Map<String, List<String>> words, List<String> handWords) throws IOException {
        JsonElement e;
        try { e = JsonParser.parseString(Files.readString(bb.toPath())); }
        catch (JsonParseException ex) { throw new IOException(bb.getName() + " is not valid JSON (" + ex.getMessage() + ") - open it in Blockbench and save it again"); }
        catch (java.nio.charset.CharacterCodingException ex) { throw new IOException(bb.getName() + " is not a text file - is it really a Blockbench project?"); }
        if (!e.isJsonObject()) throw new IOException(bb.getName() + " is not a Blockbench project");
        return inspect(e.getAsJsonObject(), bb, model, own, words, handWords);
    }

    static Info inspect(JsonObject root, File bb, String model, Map<String, List<String>> own, Map<String, List<String>> words, List<String> handWords) {
        Info in = new Info();
        JsonObject meta = obj(root, "meta");
        in.format = meta == null ? "?" : text(meta, "format_version", "?") + " " + text(meta, "model_format", "");

        // textures
        List<JsonElement> textures = array(root, "textures");
        in.textures = textures.size();
        Set<String> texIds = new HashSet<>();
        for (int i = 0; i < textures.size(); i++) {
            texIds.add(String.valueOf(i));
            if (!textures.get(i).isJsonObject()) continue;
            JsonObject t = textures.get(i).getAsJsonObject();
            texIds.add(text(t, "uuid", "")); texIds.add(text(t, "id", ""));
            String src = text(t, "source", ""), name = text(t, "name", "texture " + i);
            boolean ok = false;
            int at = src.indexOf("base64,");
            if (at >= 0) try { ok = Base64.getMimeDecoder().decode(src.substring(at + 7)).length > 8; } catch (IllegalArgumentException ignored) { /* reported below */ }
            if (!ok && bb != null) ok = new File(bb.getParentFile(), name.toLowerCase(java.util.Locale.ROOT).endsWith(".png") ? name : name + ".png").isFile();
            if (!ok) in.errors.add("texture '" + name + "' is not embedded and there is no " + name + " next to the model - in Blockbench: right-click the texture, reload it from its file and save the project");
        }
        if (textures.isEmpty()) in.warnings.add("the model has no texture - every face is drawn as an iron block; add one in Blockbench");

        // groups: Blockbench 5 keeps their data in groups[], the outliner only the tree
        Map<String, JsonObject> table = new HashMap<>();
        for (JsonElement g : array(root, "groups")) if (g.isJsonObject()) table.put(text(g.getAsJsonObject(), "uuid", ""), g.getAsJsonObject());
        Map<String, String> boneNames = new LinkedHashMap<>(), parents = new HashMap<>();
        Map<String, double[]> origins = new HashMap<>();
        Set<String> hidden = new HashSet<>();
        for (JsonElement o : array(root, "outliner")) walk(o, null, 0, table, boneNames, parents, origins, hidden, in);
        in.bones = boneNames.size();

        // elements
        Map<String, Integer> cubeCount = new HashMap<>();
        Set<String> badTex = new LinkedHashSet<>();
        Set<String> seen = new HashSet<>(), twice = new LinkedHashSet<>();
        for (JsonElement ee : array(root, "elements")) {
            if (!ee.isJsonObject()) continue;
            JsonObject el = ee.getAsJsonObject();
            String type = text(el, "type", "cube"), name = text(el, "name", type), uuid = text(el, "uuid", "");
            if (!uuid.isEmpty() && !seen.add(uuid)) twice.add(name);
            if (type.equals("mesh")) in.meshes.add(name);
            if (!type.equals("cube") && !type.equals("mesh")) continue;
            String p = parents.get(uuid);
            boolean off = BBModelAnimations.leftOut(el);
            boolean flash = PackGenerator.isFlashName(name);
            for (String w = p; w != null; w = parents.get(w)) { cubeCount.merge(w, 1, Integer::sum); off |= hidden.contains(w); flash |= PackGenerator.isFlashName(boneNames.getOrDefault(w, "")); }
            in.flash |= flash;
            if (off) { in.hiddenCubes++; continue; }
            in.cubes++;
            JsonObject faces = obj(el, "faces");
            if (faces != null && type.equals("cube")) for (var f : faces.entrySet()) {
                if (!f.getValue().isJsonObject()) continue;
                JsonElement tex = f.getValue().getAsJsonObject().get("texture");
                if (tex != null && tex.isJsonPrimitive() && !texIds.contains(numberId(tex.getAsString()))) badTex.add(name);
            }
        }
        if (in.cubes == 0) in.errors.add(in.hiddenCubes > 0 ? "every cube is hidden or not exported - show them in Blockbench's outliner (the eye icon)" : "the model has no cubes");
        else if (in.hiddenCubes > 0) in.warnings.add(in.hiddenCubes + " cube(s) are hidden or not exported in Blockbench and will be left out");
        for (String m : in.meshes) in.warnings.add("element '" + m + "' is a freeform MESH: it becomes its bounding box - rebuild it from cubes in Blockbench");
        if (!badTex.isEmpty()) in.warnings.add("cube(s) with a face whose texture is not in the file: " + badTex + " - assign the texture again in Blockbench");
        if (!twice.isEmpty()) in.warnings.add("elements sharing one uuid (only the last of each is drawn): " + twice + " - duplicate them again in Blockbench");

        // locators
        for (var l : BBModelLocatorAndVFXCompiler.parseLocators(root)) if (l.role != null) in.locators.add(l);
        Set<WeaponBallisticsOriginSolver.Role> have = EnumSet.noneOf(WeaponBallisticsOriginSolver.Role.class);
        for (var l : in.locators) have.add(l.role);
        in.locators.addAll(BBModelLocatorAndVFXCompiler.emptyBoneLocators(boneNames, origins, cubeCount, have));

        // hands
        for (var b : boneNames.entrySet()) if (BBModelHandSkinCompiler.isHandBoneName(b.getValue(), handWords)) in.handBones.add(b.getValue() + (cubeCount.getOrDefault(b.getKey(), 0) == 0 ? " (empty)" : ""));

        // animations: matched exactly as the pack generator does it
        Map<String, String> byName = new HashMap<>();
        for (var b : boneNames.entrySet()) byName.putIfAbsent(BBModelAnimations.boneName(b.getValue()), b.getKey());
        Map<String, Integer> best = new HashMap<>();
        for (JsonElement ae : array(root, "animations")) {
            if (!ae.isJsonObject()) continue;
            JsonObject a = ae.getAsJsonObject();
            String name = text(a, "name", "?");
            Set<String> moved = new HashSet<>();
            List<String> lost = new ArrayList<>();
            double last = 0;
            JsonObject animators = obj(a, "animators");
            if (animators != null) for (var en : animators.entrySet()) {
                if (!en.getValue().isJsonObject()) continue;
                JsonObject an = en.getValue().getAsJsonObject();
                List<JsonElement> keys = array(an, "keyframes");
                if (keys.isEmpty() || en.getKey().equals("effects") || text(an, "type", "bone").equals("effect")) continue;
                String bone = BBModelAnimations.resolveBone(en.getKey(), an, boneNames, byName);
                if (bone == null) { lost.add(text(an, "name", en.getKey())); continue; }
                moved.add(bone);
                for (JsonElement k : keys) if (k.isJsonObject()) last = Math.max(last, BBModelAnimations.value(k.getAsJsonObject().get("time"), 0, x -> { }));
            }
            BBModelAnimations.Match m = BBModelAnimations.match(name, model, own, words);
            Anim anim = new Anim(name, m.score() > 0 ? m.clip() : null, moved.size(), BBModelAnimations.length(BBModelAnimations.value(a.get("length"), 0, x -> { }), last), lost);
            in.anims.add(anim);
            if (anim.clip() != null && m.score() > best.getOrDefault(anim.clip(), 0)) { best.put(anim.clip(), m.score()); in.clips.put(anim.clip(), anim); }
            if (!lost.isEmpty()) in.warnings.add("animation '" + name + "' moves bones the model does not have: " + lost + " - the group was deleted or renamed after animating");
        }
        for (String want : new String[]{BBModelAnimations.STATIC, "reload", "inspect"}) {
            Anim a = in.clips.get(want);
            if (a == null) in.warnings.add(want.equals(BBModelAnimations.STATIC)
                ? "no 'static' animation: the gun and the hands stay in the raw modelled pose" + (in.clips.containsKey("idle") ? " ('" + in.clips.get("idle").name() + "' is used as the holding pose instead)" : " - add one named static with a single keyframe at 0 s holding the pose")
                : "no '" + want + "' animation - add one with that name, or list yours under anim-names: " + want + ": [...]");
            else if (a.bones() == 0) in.warnings.add("animation '" + a.name() + "' (" + want + ") moves 0 bones - keyframe at least one group in it");
        }
        if (!in.has(WeaponBallisticsOriginSolver.Role.BARREL)) in.warnings.add("no 'barrel' locator: shots leave from muzzle: in the yml - add a locator named barrel at the muzzle in Blockbench");
        if (!in.has(WeaponBallisticsOriginSolver.Role.SHELL_EJECT)) in.warnings.add("no 'shell_eject' locator: casings leave from eject: in the yml - add a locator named shell_eject at the ejection port");
        return in;
    }

    private static void walk(JsonElement e, String parent, int depth, Map<String, JsonObject> table, Map<String, String> names, Map<String, String> parents, Map<String, double[]> origins, Set<String> hidden, Info in) {
        if (e.isJsonPrimitive()) { if (parent != null) parents.put(e.getAsString(), parent); return; }
        if (!e.isJsonObject()) return;
        JsonObject o = e.getAsJsonObject();
        String uuid = text(o, "uuid", "g" + names.size());
        JsonObject data = table.getOrDefault(uuid, o);
        String name = text(data, "name", text(o, "name", "group"));
        names.put(uuid, name);
        if (parent != null) parents.put(uuid, parent);
        origins.put(uuid, vec(data.has("origin") ? data.get("origin") : o.get("origin")));
        if (BBModelAnimations.leftOut(o) || BBModelAnimations.leftOut(data)) hidden.add(uuid);
        in.tree.add("  ".repeat(depth) + name + (hidden.contains(uuid) ? " (hidden)" : ""));
        for (JsonElement c : array(o, "children")) walk(c, uuid, depth + 1, table, names, parents, origins, hidden, in);
    }

    private static String numberId(String s) { return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s; }
    private static JsonObject obj(JsonObject o, String k) { return o.has(k) && o.get(k).isJsonObject() ? o.getAsJsonObject(k) : null; }
    private static List<JsonElement> array(JsonObject o, String k) {
        if (!o.has(k) || !o.get(k).isJsonArray()) return List.of();
        JsonArray a = o.getAsJsonArray(k);
        List<JsonElement> out = new ArrayList<>(a.size());
        for (JsonElement e : a) out.add(e);
        return out;
    }
    private static String text(JsonObject o, String k, String def) { return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : def; }
    private static double[] vec(JsonElement e) {
        double[] v = new double[3];
        if (e != null && e.isJsonArray()) for (int i = 0; i < 3 && i < e.getAsJsonArray().size(); i++) v[i] = BBModelAnimations.value(e.getAsJsonArray().get(i), 0, x -> { });
        return v;
    }
}
