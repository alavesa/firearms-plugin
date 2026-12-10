package fi.alavesa.firearms;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;

/**
 * A shield's .bbmodel when the team has not made one yet (0.41): a Blockbench 4.x file with a board and a handle under one
 * bone, and the animations the shield system plays - {@code equip} (drawn alone: swung up from low left), {@code equip_gun}
 * (drawn next to a gun: a shorter lift), {@code walk} (a loop). Written once into models/shields/ so it is converted like
 * any other shield model, listed by /firearms models, and can be opened in Blockbench and replaced. Textures: none - the
 * converter falls back to the iron block texture, which is what a placeholder should look like.
 */
final class ShieldPlaceholderModel {
    private ShieldPlaceholderModel() { }

    /** Write the placeholder if `file` does not exist. */
    static void ensure(File file, ShieldType shield, List<String> warnings, List<String> report) {
        if (file.isFile()) return;
        try {
            file.getParentFile().mkdirs();
            Files.writeString(file.toPath(), new GsonBuilder().create().toJson(build(shield.id())), StandardCharsets.UTF_8);
            report.add(shield.id() + ": no shield model yet - a placeholder .bbmodel was written to " + file.getPath() + " (a board with a handle and the equip / equip_gun / walk animations); replace it with your own");
        } catch (Exception e) {
            warnings.add(shield.id() + ": could not write the placeholder shield model " + file.getPath() + ": " + e.getMessage());
        }
    }

    static JsonObject build(String name) {
        JsonObject root = new JsonObject();
        JsonObject meta = new JsonObject();
        meta.addProperty("format_version", "4.10");
        meta.addProperty("model_format", "free");
        meta.addProperty("box_uv", false);
        root.add("meta", meta);
        root.addProperty("name", name);
        JsonObject res = new JsonObject(); res.addProperty("width", 16); res.addProperty("height", 16);
        root.add("resolution", res);
        String board = UUID.randomUUID().toString(), handle = UUID.randomUUID().toString(), rim = UUID.randomUUID().toString(), bone = UUID.randomUUID().toString();
        JsonArray elements = new JsonArray();
        elements.add(cube(board, "board", new double[]{2, -4, 7.5}, new double[]{14, 18, 8.5}));
        elements.add(cube(rim, "rim", new double[]{1.5, -4.5, 7.2}, new double[]{14.5, -3.5, 8.8}));
        elements.add(cube(handle, "handle", new double[]{7, 5, 8.5}, new double[]{9, 9, 10.5}));
        root.add("elements", elements);
        JsonObject group = new JsonObject();
        group.addProperty("name", "shield"); group.addProperty("uuid", bone);
        group.add("origin", arr(8, 7, 8)); group.add("rotation", arr(0, 0, 0));
        group.addProperty("isOpen", true); group.addProperty("visibility", true); group.addProperty("export", true); group.addProperty("autouv", 0);
        JsonArray children = new JsonArray(); children.add(board); children.add(rim); children.add(handle);
        group.add("children", children);
        JsonArray outliner = new JsonArray(); outliner.add(group);
        root.add("outliner", outliner);
        root.add("textures", new JsonArray());
        // the display: a held shield sits a little forward and tilted in the first-person hand; third person on the left arm
        JsonObject display = new JsonObject();
        display.add("firstperson_righthand", tf(new double[]{0, -10, 0}, new double[]{1, 2, -2}, 1.0));
        display.add("firstperson_lefthand", tf(new double[]{0, 10, 0}, new double[]{-1, 2, -2}, 1.0));
        display.add("thirdperson_righthand", tf(new double[]{0, 0, 0}, new double[]{0, 2, 1}, 0.9));
        display.add("thirdperson_lefthand", tf(new double[]{0, 0, 0}, new double[]{0, 2, 1}, 0.9));
        display.add("gui", tf(new double[]{20, -35, 0}, new double[]{0, 0, 0}, 0.6));
        display.add("ground", tf(new double[]{0, 0, 0}, new double[]{0, 2, 0}, 0.5));
        root.add("display", display);
        JsonArray anims = new JsonArray();
        anims.add(anim("equip", "once", 0.6, bone, new double[][]{{0, -70, 35, -20}, {0.45, 6, -3, 2}, {0.6, 0, 0, 0}}, new double[][]{{0, -4, -8, 0}, {0.6, 0, 0, 0}}));
        anims.add(anim("equip_gun", "once", 0.4, bone, new double[][]{{0, -35, 10, -8}, {0.3, 3, -1, 1}, {0.4, 0, 0, 0}}, new double[][]{{0, -2, -5, 0}, {0.4, 0, 0, 0}}));
        anims.add(anim("walk", "loop", 0.8, bone, new double[][]{{0, 0, 0, -1.5}, {0.4, 0, 0, 1.5}, {0.8, 0, 0, -1.5}}, new double[][]{{0, 0, 0, 0}, {0.2, 0, 0.35, 0}, {0.4, 0, 0, 0}, {0.6, 0, 0.35, 0}, {0.8, 0, 0, 0}}));
        root.add("animations", anims);
        return root;
    }

    private static JsonObject cube(String uuid, String name, double[] from, double[] to) {
        JsonObject e = new JsonObject();
        e.addProperty("name", name); e.addProperty("uuid", uuid); e.addProperty("type", "cube"); e.addProperty("rescale", false); e.addProperty("locked", false);
        e.add("from", arr(from[0], from[1], from[2])); e.add("to", arr(to[0], to[1], to[2]));
        e.addProperty("autouv", 0); e.addProperty("color", 1); e.add("origin", arr(8, 7, 8));
        JsonObject faces = new JsonObject();
        for (String f : new String[]{"north", "south", "east", "west", "up", "down"}) { JsonObject face = new JsonObject(); face.add("uv", arr(0, 0, 16, 16)); face.addProperty("texture", 0); faces.add(f, face); }
        e.add("faces", faces);
        return e;
    }
    private static JsonObject tf(double[] rot, double[] tr, double sc) {
        JsonObject o = new JsonObject(); o.add("rotation", arr(rot[0], rot[1], rot[2])); o.add("translation", arr(tr[0], tr[1], tr[2])); o.add("scale", arr(sc, sc, sc)); return o;
    }
    /** keys: {time, x, y, z} for rotation and position channels. */
    private static JsonObject anim(String name, String loop, double length, String bone, double[][] rot, double[][] pos) {
        JsonObject a = new JsonObject();
        a.addProperty("uuid", UUID.randomUUID().toString()); a.addProperty("name", name); a.addProperty("loop", loop); a.addProperty("override", false);
        a.addProperty("length", length); a.addProperty("snapping", 24); a.addProperty("selected", false); a.addProperty("anim_time_update", ""); a.addProperty("blend_weight", ""); a.addProperty("start_delay", ""); a.addProperty("loop_delay", "");
        JsonObject animators = new JsonObject();
        JsonObject bn = new JsonObject(); bn.addProperty("name", "shield"); bn.addProperty("type", "bone");
        JsonArray kfs = new JsonArray();
        for (double[] k : rot) kfs.add(kf("rotation", k));
        for (double[] k : pos) kfs.add(kf("position", k));
        bn.add("keyframes", kfs);
        animators.add(bone, bn);
        a.add("animators", animators);
        return a;
    }
    private static JsonObject kf(String channel, double[] k) {
        JsonObject o = new JsonObject();
        o.addProperty("channel", channel);
        JsonArray dp = new JsonArray(); JsonObject v = new JsonObject();
        v.addProperty("x", String.valueOf(k[1])); v.addProperty("y", String.valueOf(k[2])); v.addProperty("z", String.valueOf(k[3])); dp.add(v);
        o.add("data_points", dp);
        o.addProperty("uuid", UUID.randomUUID().toString()); o.addProperty("time", k[0]); o.addProperty("color", -1); o.addProperty("interpolation", "linear");
        return o;
    }
    private static JsonArray arr(double... v) { JsonArray a = new JsonArray(); for (double d : v) a.add(d); return a; }
}
