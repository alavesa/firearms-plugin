package fi.alavesa.firearms;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;

/**
 * The stand-in for a gun whose .bbmodel is missing or broken (0.45), as a Blockbench project in memory: a body, a grip and a
 * barrel with the barrel / shell_eject locators and a static pose. It is converted like any other model, so such a gun is on
 * the first-person rig too - the old hand-written placeholder was an ordinary item model, drawn by the client's own hand
 * renderer with all of its walking bob.
 */
final class PlaceholderModels {
    private PlaceholderModels() { }

    static JsonObject gun() {
        JsonObject root = new JsonObject();
        JsonObject meta = new JsonObject(); meta.addProperty("format_version", "4.10"); meta.addProperty("model_format", "free"); meta.addProperty("box_uv", false);
        root.add("meta", meta);
        root.addProperty("name", "placeholder");
        JsonObject res = new JsonObject(); res.addProperty("width", 16); res.addProperty("height", 16); root.add("resolution", res);
        JsonArray textures = new JsonArray(); textures.add(texture("body", 0xFF2B2A2E)); textures.add(texture("metal", 0xFFB9BCC0)); root.add("textures", textures);
        JsonArray elements = new JsonArray();
        elements.add(cube("body", 0, 7, 7, -2, 9, 10, 16));
        elements.add(cube("grip", 1, 7.3, 3, 10, 8.7, 7, 12.5));
        elements.add(cube("tube", 1, 7.5, 8.5, -6, 8.5, 9.5, -2));
        elements.add(locator("barrel", 8, 9, -6));
        elements.add(locator("shell_eject", 9, 9.5, 6));
        root.add("elements", elements);
        JsonObject group = new JsonObject();
        group.addProperty("name", "gun"); group.addProperty("uuid", "gun-bone"); group.add("origin", arr(8, 7, 8)); group.add("rotation", arr(0, 0, 0));
        JsonArray children = new JsonArray(); for (String c : new String[]{"body", "grip", "tube", "barrel", "shell_eject"}) children.add(c);
        group.add("children", children);
        JsonArray outliner = new JsonArray(); outliner.add(group); root.add("outliner", outliner);
        root.add("animations", com.google.gson.JsonParser.parseString("[{\"name\":\"static\",\"length\":0,\"animators\":{\"gun-bone\":{\"name\":\"gun\",\"type\":\"bone\",\"keyframes\":[{\"channel\":\"rotation\",\"time\":0,\"data_points\":[{\"x\":0,\"y\":0,\"z\":0}]}]}}}]"));
        return root;
    }

    private static JsonObject cube(String name, int texture, double... b) {
        JsonObject e = new JsonObject();
        e.addProperty("name", name); e.addProperty("uuid", name); e.addProperty("type", "cube");
        e.add("from", arr(b[0], b[1], b[2])); e.add("to", arr(b[3], b[4], b[5])); e.add("origin", arr(8, 7, 8));
        JsonObject faces = new JsonObject();
        for (String f : new String[]{"north", "south", "east", "west", "up", "down"}) { JsonObject face = new JsonObject(); face.add("uv", arr(0, 0, 16, 16)); face.addProperty("texture", texture); faces.add(f, face); }
        e.add("faces", faces);
        return e;
    }
    private static JsonObject locator(String name, double x, double y, double z) {
        JsonObject e = new JsonObject();
        e.addProperty("name", name); e.addProperty("uuid", name); e.addProperty("type", "locator"); e.add("position", arr(x, y, z)); e.add("rotation", arr(0, 0, 0));
        return e;
    }
    private static JsonObject texture(String name, int argb) {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) img.setRGB(x, y, argb + ((x + y) % 2 == 0 ? 0x040404 : 0));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try { ImageIO.write(img, "png", out); } catch (IOException ex) { throw new UncheckedIOException(ex); }
        JsonObject t = new JsonObject();
        t.addProperty("name", name); t.addProperty("uuid", "tex-" + name); t.addProperty("uv_width", 16); t.addProperty("uv_height", 16);
        t.addProperty("source", "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray()));
        return t;
    }
    private static JsonArray arr(double... v) { JsonArray a = new JsonArray(); for (double d : v) a.add(d); return a; }
}
