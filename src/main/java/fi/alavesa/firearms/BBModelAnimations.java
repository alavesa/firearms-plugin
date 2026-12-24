package fi.alavesa.firearms;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Reading a .bbmodel's {@code animations[]} without guessing (0.45): which clip a name means, and what a keyframe holds.
 * Pure functions, no server needed.
 * <p>
 * Names: trimmed, lower-cased, {@code animation.<model>.} / {@code animation.} prefixes stripped, separators unified to
 * {@code _}. An exact name or alias always wins; the configured words match whole name parts next, and only then anywhere in
 * the name. (Before, words were searched for in the RAW name, so "animation.scope_rifle.fire" was an aim clip.)
 */
final class BBModelAnimations {
    private BBModelAnimations() { }

    /** The clip the holding pose is played as; {@code base} is its older name in config.yml anim.names. */
    static final String STATIC = "static";

    /** Exact names (normalised) with one meaning, whatever the config lists. */
    private static final Map<String, String> ALIASES = new LinkedHashMap<>();
    private static void alias(String clip, String... names) { for (String n : names) ALIASES.put(n, clip); }
    static {
        alias(STATIC, "static", "static_idle", "idle_static", "static_pose", "static_hold", "hold", "holding", "hold_pose", "base", "base_pose", "pose");
        alias("reload", "reload", "reloading", "reload_tactical", "tactical_reload", "reload_empty", "empty_reload", "reload_full", "reload_norm");
        alias("inspect", "inspect", "inspecting", "inspection", "inspect_empty", "inspect_full");
        alias("fire", "fire", "shoot", "shot", "firing", "shooting");
        alias("equip", "equip", "draw", "deploy");
        alias("equip_gun", "equip_gun", "equip_paired", "equip_with_gun", "draw_gun");
        alias("pump", "pump", "bolt", "rack");
        alias("aim", "aim", "ads", "aiming");
        alias("aim_in", "aim_in", "ads_in", "scope_in", "aimin");
        alias("aim_out", "aim_out", "ads_out", "scope_out", "aimout");
        alias("walk", "walk", "walking");
        alias("run", "run", "running", "sprint", "sprinting");
        alias("idle", "idle", "breathe", "breathing");
        alias("unpin", "unpin");
        alias("throw", "throw");
    }

    /** A name -> clip decision. score: 3000 the clip's own name, 2000 an exact alias or configured word, 1000+ a whole part
     *  of the name, below that a word found inside it; 0 = no clip (clip is then the normalised name itself). */
    record Match(String clip, int score) { }

    /** Trimmed, lower case, prefixes off, every run of other characters one underscore. {@code model} may be a path. */
    static String normalize(String name, String model) {
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        String m = model == null ? "" : squash(model.substring(Math.max(model.lastIndexOf('/'), model.lastIndexOf('\\')) + 1).toLowerCase(Locale.ROOT));
        boolean prefixed = n.startsWith("animation.");
        if (prefixed) n = n.substring("animation.".length());
        int dot = n.indexOf('.');
        // "animation.<anything>.reload" always has the model there; without the prefix only this model's own name is one
        if (dot > 0 && dot < n.length() - 1 && (prefixed || squash(n.substring(0, dot)).equals(m))) n = n.substring(dot + 1);
        String s = squash(n);
        return s.isEmpty() ? "anim" : s;
    }
    private static String squash(String s) { return s.replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", ""); }

    /**
     * @param own   the gun's own anim-names: an exact match there beats everything
     * @param words config anim.names over the built-in words; "base" there means static
     */
    static Match match(String name, String model, Map<String, List<String>> own, Map<String, List<String>> words) {
        String n = normalize(name, model);
        for (var e : own.entrySet()) for (String w : e.getValue()) if (!w.isBlank() && normalize(w, model).equals(n)) return new Match(canon(e.getKey()), 4000);
        String plain = n.replaceAll("_?\\d+$", "");              // reload_2, reload2: the variant number is no part of the name
        if (plain.isEmpty()) plain = n;
        for (var e : words.entrySet()) for (String w : e.getValue()) if (!w.isBlank() && squash(w.toLowerCase(Locale.ROOT)).equals(n) && !ALIASES.containsKey(n)) return new Match(canon(e.getKey()), 2000);
        for (String c : new String[]{n, plain}) {
            String a = ALIASES.get(c);
            if (a != null) return new Match(a, c.equals(n) && a.equals(n) ? 3000 : 2000 - (c.equals(n) ? 0 : 1));
        }
        String best = null; int bestScore = 0;
        for (var e : words.entrySet()) for (String raw : e.getValue()) {
            String w = squash(raw.toLowerCase(Locale.ROOT));
            if (w.isEmpty()) continue;
            int s = plain.equals(w) ? 1999 : ("_" + n + "_").contains("_" + w + "_") ? 1000 + w.length() : n.contains(w) && w.length() >= 3 ? w.length() : 0;
            if (s > bestScore) { bestScore = s; best = canon(e.getKey()); }
        }
        return best == null ? new Match(n, 0) : new Match(best, bestScore);
    }
    private static String canon(String clip) { return clip.equalsIgnoreCase("base") ? STATIC : clip.toLowerCase(Locale.ROOT); }

    /**
     * One keyframe coordinate. Blockbench writes numbers, quoted numbers and blank strings; a blank is the channel's neutral
     * value - 0 for rotation and position, 1 for SCALE (read as 0 it made the part vanish). Anything that is not a number
     * (a Molang expression) is reported and taken as neutral.
     */
    static double value(JsonElement e, double neutral, Consumer<String> problem) {
        if (e == null || e.isJsonNull()) return neutral;
        if (!e.isJsonPrimitive()) { problem.accept(e.toString()); return neutral; }
        String s = e.getAsString().trim();
        if (s.isEmpty()) return neutral;
        try {
            double v = Double.parseDouble(s);
            if (Double.isFinite(v)) return v;
        } catch (NumberFormatException ignored) {
            try { double v = Double.parseDouble(s.replace(',', '.')); if (Double.isFinite(v)) return v; } catch (NumberFormatException stillNot) { /* reported below */ }
        }
        problem.accept(s);
        return neutral;
    }

    /** A Blockbench keyframe as Track keys: one, or two at the same time when it has a pre and a post value. */
    static List<Track.Key> keys(JsonObject k, String channel, Consumer<String> problem) {
        double neutral = channel.equals("scale") ? 1 : 0;
        double time = Math.max(0, value(k.get("time"), 0, problem));
        Track.Mode mode = Track.mode(k.has("interpolation") && k.get("interpolation").isJsonPrimitive() ? k.get("interpolation").getAsString() : "linear");
        List<Track.Key> out = new ArrayList<>();
        JsonArray points = k.has("data_points") && k.get("data_points").isJsonArray() ? k.getAsJsonArray("data_points") : new JsonArray();
        for (JsonElement pe : points) {
            if (!pe.isJsonObject() || out.size() == 2) continue;
            JsonObject p = pe.getAsJsonObject();
            double x = value(p.get("x"), neutral, problem);
            // a uniform scale is stored as x alone by some exporters
            double same = channel.equals("scale") && !p.has("y") && !p.has("z") ? x : neutral;
            out.add(new Track.Key(time, new double[]{x, value(p.get("y"), same, problem), value(p.get("z"), same, problem)}, mode));
        }
        if (out.isEmpty()) out.add(new Track.Key(time, new double[]{neutral, neutral, neutral}, mode));
        if (mode == Track.Mode.BEZIER) for (Track.Key key : out) {
            key.leftTime = handle(k, "bezier_left_time", problem); key.leftValue = handle(k, "bezier_left_value", problem);
            key.rightTime = handle(k, "bezier_right_time", problem); key.rightValue = handle(k, "bezier_right_value", problem);
        }
        return out;
    }
    private static double[] handle(JsonObject k, String name, Consumer<String> problem) {
        if (!k.has(name) || !k.get(name).isJsonArray() || k.getAsJsonArray(name).size() < 3) return null;
        JsonArray a = k.getAsJsonArray(name);
        return new double[]{value(a.get(0), 0, problem), value(a.get(1), 0, problem), value(a.get(2), 0, problem)};
    }

    /** Hidden or excluded from export in Blockbench: {@code "visibility": false} or {@code "export": false}. */
    static boolean leftOut(JsonObject o) { return isFalse(o, "visibility") || isFalse(o, "export"); }
    private static boolean isFalse(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsString().trim().equalsIgnoreCase("false");
    }

    /** The bone an animator moves: its key is the group's uuid; a file whose uuids were regenerated still has the bone's name. */
    static String resolveBone(String animatorKey, JsonObject animator, Map<String, ?> byUuid, Map<String, String> uuidByName) {
        if (byUuid.containsKey(animatorKey)) return animatorKey;
        String byKey = uuidByName.get(boneName(animatorKey));
        if (byKey != null) return byKey;
        return animator != null && animator.has("name") && animator.get("name").isJsonPrimitive() ? uuidByName.get(boneName(animator.get("name").getAsString())) : null;
    }
    static String boneName(String s) { return s == null ? "" : squash(s.trim().toLowerCase(Locale.ROOT)); }

    /** The clip's length: the file's, or its last keyframe when the file says 0 (a pose is often saved like that). */
    static double length(double stated, double lastKey) { return Double.isFinite(stated) && stated > 0 ? stated : Math.max(0, lastKey); }
}
