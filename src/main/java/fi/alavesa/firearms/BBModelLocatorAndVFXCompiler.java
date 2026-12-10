package fi.alavesa.firearms;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The weapon .bbmodel as the single source of its VFX reference points and VFX geometry (0.37):
 * <ul>
 * <li><b>Locators.</b> Blockbench stores locators as elements of {@code "type": "locator"} ({@code position} in model
 *     pixels, {@code rotation} in degrees, both in the parent group's frame) listed by uuid in the outliner under their
 *     group. {@link #parseLocators} reads them with their parent bone; {@link #roleOf} says which is the
 *     {@link WeaponBallisticsOriginSolver.Role#BARREL} ({@code barrel}, {@code muzzle}, {@code muzzle_point}...) and which
 *     the {@link WeaponBallisticsOriginSolver.Role#SHELL_EJECT} ({@code shell_eject}, {@code ejection_port}, {@code shell},
 *     {@code casing}...). A gun pack made for another system has no locators but often an EMPTY bone with such a name
 *     (TaCZ: {@code muzzle}, {@code shell}): {@link #emptyBoneLocators} turns those into locators at the bone's origin.
 *     The pack generator carries each locator into the owning rig part's frame and writes it to models/poses.bin; the rig
 *     ({@link DisplayRig#locator}) and {@link WeaponBallisticsOriginSolver} put it on the screen and into the world.</li>
 * <li><b>Shell casing geometry.</b> Cubes under a bone named {@code shell_casing}, {@code bullet_casing}, {@code casing},
 *     {@code shell}, {@code cartridge} or {@code brass} ({@link #isCasingName}: the whole name must be made of those words)
 *     are the brass this gun ejects: they are left out of the first-person rig and compiled, with the weapon's own
 *     embedded textures, into an item model of their own ({@code <model>__casing}, {@link #casingModel}) that
 *     {@link Casings} spawns as the physical shell. No separate casing .bbmodel or texture folder is needed then.</li>
 * <li><b>Muzzle flash geometry</b> has worked this way since 0.21: a cube or group named {@code flash} / {@code muzzle_flash}
 *     is hidden except on the fire frames. 0.37 adds the full-bright brightness override and a random roll per shot on
 *     the rig ({@link DisplayRig}); the generated flash cube + {@code muzzle_flash.png} remain only for a model without
 *     a flash of its own.</li>
 * </ul>
 */
final class BBModelLocatorAndVFXCompiler {
    private BBModelLocatorAndVFXCompiler() { }

    /** A locator of the .bbmodel: a named point (+ rotation) in its parent group's frame. */
    static final class Locator {
        String uuid, name;
        double[] position = {0, 0, 0}, rotation = {0, 0, 0};
        String parentUuid;              // the group it is listed under in the outliner (null = top level)
        WeaponBallisticsOriginSolver.Role role;
        boolean fromBone;               // an empty bone used as a locator
        @Override public String toString() { return name + (fromBone ? " (bone)" : "") + " " + java.util.Arrays.toString(position); }
    }

    private static final Set<String> BARREL_NAMES = Set.of("beam_origin", "barrel", "barrel_end", "barrel_point", "barrel_tip", "muzzle", "muzzle_point", "muzzle_pos", "muzzle_tip",
        "muzzle_flash_point", "flash_point", "fire_point", "shoot", "shoot_pos", "shoot_point", "bullet_spawn", "bullet_point", "projectile", "projectile_spawn");
    private static final Set<String> EJECT_NAMES = Set.of("shell_eject", "shell_ejection", "shell_eject_pos", "shell_eject_point", "ejection_port", "ejection", "eject", "eject_point", "eject_pos",
        "casing_eject", "casing_point", "casing_pos", "shell", "shell_pos", "shell_point", "shells", "bullet_casing_pos", "bullet_casing_point", "brass_eject");
    private static final Set<String> CASING_TOKENS = Set.of("shell", "casing", "bullet", "cartridge", "brass", "case", "left", "right", "l", "r");
    private static final Set<String> CASING_CORE = Set.of("shell", "casing", "cartridge", "brass");

    static String normalise(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "").replaceAll("_?\\d+$", "");
    }

    private static final Set<String> ATTACH_NAMES = Set.of("attach", "attach_point", "attach_pos", "snap", "snap_point", "locator_attach", "mount", "mount_point", "mount_pos", "anchor", "pivot_attach");
    private static final java.util.regex.Pattern MOUNT_A = java.util.regex.Pattern.compile("^(?:locator|mount|attach|rail|slot|socket)_(barrel|muzzle|grip|underbarrel|sight|optic|scope|stock|side|magazine|mag)(?:_(?:mount|point|pos|locator))?$");
    private static final java.util.regex.Pattern MOUNT_B = java.util.regex.Pattern.compile("^(barrel|muzzle|grip|underbarrel|sight|optic|scope|stock|side|magazine|mag)_(?:mount|locator|attach|rail|slot|socket)(?:_(?:point|pos))?$");

    /** Which reference point a locator / empty bone of this name is, or null. 0.38: the attachment mounts of a weapon
     *  ({@code locator_barrel}, {@code mount_sight}, {@code grip_mount} ...) come before the plain barrel / port names, and
     *  {@code attach} / {@code snap_point} / {@code mount} is the snap point of an attachment's own model. */
    static WeaponBallisticsOriginSolver.Role roleOf(String name) {
        String n = normalise(name);
        if (n.isEmpty()) return null;
        java.util.regex.Matcher ma = MOUNT_A.matcher(n), mb = MOUNT_B.matcher(n);
        if (ma.matches()) return WeaponBallisticsOriginSolver.Role.mountOf(ma.group(1));
        if (mb.matches()) return WeaponBallisticsOriginSolver.Role.mountOf(mb.group(1));
        if (ATTACH_NAMES.contains(n)) return WeaponBallisticsOriginSolver.Role.ATTACH;
        if (BARREL_NAMES.contains(n)) return WeaponBallisticsOriginSolver.Role.BARREL;
        if (EJECT_NAMES.contains(n)) return WeaponBallisticsOriginSolver.Role.SHELL_EJECT;
        return null;
    }

    /** Is this cube / bone name the brass itself (geometry to compile into the casing model)? The whole name must be
     *  casing words: "shell_casing", "bullet_casing_2", "shell", "brass" - not "shell_deflector" or "shell_eject". */
    static boolean isCasingName(String name) {
        String n = normalise(name);
        if (n.isEmpty() || EJECT_NAMES.contains(n) && !CASING_CORE.contains(n)) return false;
        if (roleOf(name) == WeaponBallisticsOriginSolver.Role.SHELL_EJECT && !CASING_CORE.contains(n)) return false;
        boolean core = false;
        for (String tok : n.split("_")) {
            if (tok.isEmpty()) continue;
            String t = tok.replaceAll("\\d+$", "");
            if (t.isEmpty()) continue;
            if (!CASING_TOKENS.contains(t)) return false;
            if (CASING_CORE.contains(t)) core = true;
        }
        return core;
    }

    /** child uuid -> parent group uuid, over the whole outliner tree. */
    static Map<String, String> parentMap(JsonArray outliner) {
        Map<String, String> out = new HashMap<>();
        if (outliner != null) for (JsonElement e : outliner) walk(e, null, out);
        return out;
    }
    private static void walk(JsonElement e, String parent, Map<String, String> out) {
        if (e.isJsonPrimitive()) { if (parent != null) out.put(e.getAsString(), parent); return; }
        if (!e.isJsonObject()) return;
        JsonObject o = e.getAsJsonObject();
        String uuid = o.has("uuid") ? o.get("uuid").getAsString() : null;
        if (uuid != null && parent != null) out.put(uuid, parent);
        if (o.has("children") && o.get("children").isJsonArray()) for (JsonElement c : o.getAsJsonArray("children")) walk(c, uuid, out);
    }

    /** Every locator element of the file, with its parent group and its role (null role = not a VFX point). */
    static List<Locator> parseLocators(JsonObject root) {
        List<Locator> out = new ArrayList<>();
        if (root == null || !root.has("elements") || !root.get("elements").isJsonArray()) return out;
        Map<String, String> parents = parentMap(root.has("outliner") && root.get("outliner").isJsonArray() ? root.getAsJsonArray("outliner") : null);
        for (JsonElement ee : root.getAsJsonArray("elements")) {
            if (!ee.isJsonObject()) continue;
            JsonObject e = ee.getAsJsonObject();
            if (!e.has("type") || !"locator".equals(e.get("type").getAsString())) continue;
            Locator l = new Locator();
            l.uuid = e.has("uuid") ? e.get("uuid").getAsString() : "loc" + out.size();
            l.name = e.has("name") ? e.get("name").getAsString() : l.uuid;
            l.position = vec(e.get("position"));
            l.rotation = vec(e.get("rotation"));
            l.parentUuid = parents.get(l.uuid);
            l.role = roleOf(l.name);
            out.add(l);
        }
        return out;
    }

    /** Empty bones (no cube anywhere below them) whose name is a VFX point, as locators at their origin, for the roles
     *  `have` does not cover yet. `cubeCount` = cubes in the bone's subtree; bones = uuid -> {name, origin}. */
    static List<Locator> emptyBoneLocators(Map<String, String> boneNames, Map<String, double[]> boneOrigins, Map<String, Integer> cubeCount, Set<WeaponBallisticsOriginSolver.Role> have) {
        List<Locator> out = new ArrayList<>();
        for (var e : boneNames.entrySet()) {
            WeaponBallisticsOriginSolver.Role role = roleOf(e.getValue());
            if (role == null || have.contains(role) || cubeCount.getOrDefault(e.getKey(), 0) > 0) continue;
            Locator l = new Locator();
            l.uuid = e.getKey(); l.name = e.getValue(); l.parentUuid = e.getKey(); l.role = role; l.fromBone = true;
            l.position = boneOrigins.getOrDefault(e.getKey(), new double[]{0, 0, 0}).clone();
            out.add(l);
            have.add(role);
        }
        return out;
    }

    /** The locator's forward in its own frame: Blockbench's -Z (the direction a gun model points), turned by the
     *  locator's rotation (ZYX Euler like a bone). The shell port's throw direction is right-up-back instead. */
    /** 0.38: the locator's rotation as a 3x3 (ZYX Euler like a bone), row-major 9 values - the frame an attachment snaps to. */
    static double[] localRotation(double[] rotationDeg) {
        double[][] R = rotZYX(rotationDeg);
        return new double[]{R[0][0], R[0][1], R[0][2], R[1][0], R[1][1], R[1][2], R[2][0], R[2][1], R[2][2]};
    }

    static double[] localForward(double[] rotationDeg, WeaponBallisticsOriginSolver.Role role, double[] ejectLocal) {
        double[][] R = rotZYX(rotationDeg);
        double[] v = role == WeaponBallisticsOriginSolver.Role.SHELL_EJECT ? ejectLocal : new double[]{0, 0, -1};
        return new double[]{ R[0][0]*v[0]+R[0][1]*v[1]+R[0][2]*v[2], R[1][0]*v[0]+R[1][1]*v[1]+R[1][2]*v[2], R[2][0]*v[0]+R[2][1]*v[1]+R[2][2]*v[2] };
    }

    // ------------------------------------------------------------------ the casing model

    /** One casing cube as placed in the gun at rest: an axis-aligned box in model pixels and its Blockbench faces. */
    record CasingBox(double[] from, double[] to, JsonObject faces, boolean boxUv) { }

    /**
     * The casing item model: the brass boxes recentred on (8, 8, 8) and scaled so the longest extent is
     * {@code targetLengthPx} (the shipped placeholder casing is 4 px long, so config casings.scale means the same for
     * both), with the weapon's textures and UVs. {@code uvOf} maps a Blockbench face to {uv0, uv1, uv2, uv3 in 16ths,
     * texture index} or null to drop the face.
     */
    static JsonObject casingModel(List<CasingBox> boxes, JsonObject textures, java.util.function.Function<JsonObject, double[]> uvOf, double targetLengthPx) {
        double[] lo = {1e9, 1e9, 1e9}, hi = {-1e9, -1e9, -1e9};
        for (CasingBox b : boxes) for (int i = 0; i < 3; i++) { lo[i] = Math.min(lo[i], Math.min(b.from()[i], b.to()[i])); hi[i] = Math.max(hi[i], Math.max(b.from()[i], b.to()[i])); }
        double longest = Math.max(1e-6, Math.max(hi[0] - lo[0], Math.max(hi[1] - lo[1], hi[2] - lo[2])));
        double k = targetLengthPx > 0 ? targetLengthPx / longest : 1.0;
        k = Math.min(k, 23.9 / Math.max(1e-6, longest / 2 * k > 0 ? longest / 2 : 1));   // never beyond the Java range
        double[] c = {(lo[0] + hi[0]) / 2, (lo[1] + hi[1]) / 2, (lo[2] + hi[2]) / 2};
        JsonArray elements = new JsonArray();
        String[] FACE = {"north", "south", "east", "west", "up", "down"};
        for (CasingBox b : boxes) {
            JsonObject e = new JsonObject();
            JsonArray from = new JsonArray(), to = new JsonArray();
            for (int i = 0; i < 3; i++) {
                double a = 8 + (Math.min(b.from()[i], b.to()[i]) - c[i]) * k, z = 8 + (Math.max(b.from()[i], b.to()[i]) - c[i]) * k;
                from.add(round(Math.max(-16, Math.min(32, a)))); to.add(round(Math.max(-16, Math.min(32, z))));
            }
            e.add("from", from); e.add("to", to);
            JsonObject faces = new JsonObject();
            for (String f : FACE) {
                if (b.faces() == null || !b.faces().has(f) || !b.faces().get(f).isJsonObject()) continue;
                double[] uv = uvOf.apply(b.faces().getAsJsonObject(f));
                if (uv == null) continue;
                JsonObject face = new JsonObject();
                JsonArray ua = new JsonArray(); for (int i = 0; i < 4; i++) ua.add(round(uv[i]));
                face.add("uv", ua);
                face.addProperty("texture", "#" + (int) uv[4]);
                if (b.faces().getAsJsonObject(f).has("rotation")) face.addProperty("rotation", (int) b.faces().getAsJsonObject(f).get("rotation").getAsDouble());
                faces.add(f, face);
            }
            if (faces.size() == 0) continue;
            e.add("faces", faces);
            elements.add(e);
        }
        JsonObject model = new JsonObject();
        model.add("textures", textures.deepCopy());
        model.add("elements", elements);
        JsonObject display = new JsonObject();
        JsonObject fixed = new JsonObject();
        JsonArray r = new JsonArray(); r.add(0); r.add(0); r.add(0);
        JsonArray t = new JsonArray(); t.add(0); t.add(0); t.add(0);
        JsonArray s = new JsonArray(); s.add(1); s.add(1); s.add(1);
        fixed.add("rotation", r); fixed.add("translation", t); fixed.add("scale", s);
        display.add("fixed", fixed);
        model.add("display", display);
        return model;
    }

    private static double round(double v) { return Math.round(v * 1000.0) / 1000.0; }

    // ------------------------------------------------------------------ small maths (the pack generator's conventions)

    static double[] vec(JsonElement e) {
        if (e == null || !e.isJsonArray()) return new double[]{0, 0, 0};
        JsonArray a = e.getAsJsonArray();
        double[] out = new double[3];
        for (int i = 0; i < 3 && i < a.size(); i++) try { out[i] = a.get(i).getAsDouble(); } catch (Exception ex) { out[i] = 0; }
        return out;
    }
    /** Blockbench's bone rotation order (Z, then Y, then X), as the pack generator applies it. */
    static double[][] rotZYX(double[] deg) {
        double x = Math.toRadians(deg[0]), y = Math.toRadians(deg[1]), z = Math.toRadians(deg[2]);
        double[][] rx = {{1,0,0,0},{0,Math.cos(x),-Math.sin(x),0},{0,Math.sin(x),Math.cos(x),0},{0,0,0,1}};
        double[][] ry = {{Math.cos(y),0,Math.sin(y),0},{0,1,0,0},{-Math.sin(y),0,Math.cos(y),0},{0,0,0,1}};
        double[][] rz = {{Math.cos(z),-Math.sin(z),0,0},{Math.sin(z),Math.cos(z),0,0},{0,0,1,0},{0,0,0,1}};
        return mul(mul(rz, ry), rx);
    }
    static double[][] mul(double[][] a, double[][] b) {
        double[][] r = new double[4][4];
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) { double s = 0; for (int k = 0; k < 4; k++) s += a[i][k] * b[k][j]; r[i][j] = s; }
        return r;
    }
    /** The 3x3 of an affine matrix applied to a direction. */
    static double[] linear(double[][] m, double[] v) {
        return new double[]{ m[0][0]*v[0]+m[0][1]*v[1]+m[0][2]*v[2], m[1][0]*v[0]+m[1][1]*v[1]+m[1][2]*v[2], m[2][0]*v[0]+m[2][1]*v[1]+m[2][2]*v[2] };
    }
    static double[] normalise(double[] v) {
        double l = Math.sqrt(v[0]*v[0] + v[1]*v[1] + v[2]*v[2]);
        return l < 1e-9 ? new double[]{0, 0, -1} : new double[]{v[0]/l, v[1]/l, v[2]/l};
    }
}
