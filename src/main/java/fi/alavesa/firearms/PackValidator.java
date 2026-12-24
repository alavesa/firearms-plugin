package fi.alavesa.firearms;

import com.google.gson.JsonParser;

import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads a finished pack zip back and says what is wrong with it (0.45). Pure: no server needed. */
final class PackValidator {
    private PackValidator() { }

    private static final Pattern PATH = Pattern.compile("(assets/[a-z0-9_.-]+/[a-z0-9_./-]+|pack\\.mcmeta|pack\\.png|pack-report\\.txt)");

    /** @param expected how many files were written (-1 = do not check); @param required paths that must be there */
    static List<String> check(File zip, int expected, Collection<String> required) {
        List<String> bad = new ArrayList<>();
        try (ZipFile z = new ZipFile(zip)) {
            int n = 0;
            for (var en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                n++;
                String name = e.getName();
                if (!PATH.matcher(name).matches()) { bad.add("'" + name + "' is not a path the client accepts"); continue; }
                try (var in = z.getInputStream(e)) {   // reading to the end checks the entry's checksum too
                    if (name.endsWith(".json") || name.endsWith(".mcmeta")) {
                        var parsed = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                        if (!parsed.isJsonObject()) bad.add(name + " is not a JSON object");
                    } else {
                        byte[] all = in.readAllBytes();
                        if (all.length == 0) bad.add(name + " is empty");
                        else if (name.endsWith(".png") && !(all.length > 8 && (all[0] & 255) == 0x89 && all[1] == 'P' && all[2] == 'N' && all[3] == 'G')) bad.add(name + " is not a PNG image");
                        else if ((name.endsWith(".vsh") || name.endsWith(".fsh")) && !new String(all, StandardCharsets.UTF_8).stripLeading().startsWith("#version 330")) bad.add(name + " does not start with #version 330");
                    }
                } catch (Exception ex) { bad.add(name + ": " + ex.getMessage()); }
            }
            if (expected >= 0 && n != expected) bad.add(n + " files in the zip instead of " + expected);
            for (String r : required) if (z.getEntry(r) == null) bad.add(r + " is missing");
        } catch (Exception ex) { bad.add("the zip cannot be read: " + ex); }
        return bad;
    }

    /** References from our own JSON files to models and textures of ours that are not in the zip (the client shows those purple). */
    static List<String> dangling(File zip) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        try (ZipFile z = new ZipFile(zip)) {
            for (var en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                boolean model = name.startsWith("assets/firearms/models/");
                if (!name.endsWith(".json") || !(model || name.startsWith("assets/minecraft/items/") || name.startsWith("assets/firearms/items/"))) continue;
                try (var in = z.getInputStream(e)) {
                    var root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                    if (!root.isJsonObject()) continue;
                    if (!model) { models(root, ref -> need(z, name, ref, "models/", ".json", out)); continue; }
                    var o = root.getAsJsonObject();
                    if (o.has("parent")) need(z, name, o.get("parent").getAsString(), "models/", ".json", out);
                    if (o.has("textures")) for (var t : o.getAsJsonObject("textures").entrySet()) if (t.getValue().isJsonPrimitive()) need(z, name, t.getValue().getAsString(), "textures/", ".png", out);
                } catch (Exception ex) { continue; }   // unreadable JSON is check()'s finding
            }
        } catch (Exception ex) { out.add("the zip cannot be read: " + ex); }
        return new ArrayList<>(out);
    }
    private static void need(ZipFile z, String from, String ref, String folder, String ext, java.util.Set<String> out) {
        if (!ref.startsWith("firearms:")) return;
        String path = "assets/firearms/" + folder + ref.substring("firearms:".length()) + ext;
        if (z.getEntry(path) == null) out.add(path + " is missing (used by " + from + ")");
    }
    /** Every "model": "..." string of an items file, however deep. */
    private static void models(com.google.gson.JsonElement e, java.util.function.Consumer<String> to) {
        if (e.isJsonArray()) for (var x : e.getAsJsonArray()) models(x, to);
        else if (e.isJsonObject()) for (var m : e.getAsJsonObject().entrySet()) {
            if (m.getKey().equals("model") && m.getValue().isJsonPrimitive()) to.accept(m.getValue().getAsString()); else models(m.getValue(), to);
        }
    }
}
