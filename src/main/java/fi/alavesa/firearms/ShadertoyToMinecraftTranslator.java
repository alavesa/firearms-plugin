package fi.alavesa.firearms;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shadertoy -> Minecraft 26.3 post effect (0.42). Drop a Shadertoy "Image" pass ({@code void mainImage(out vec4 fragColor, in
 * vec2 fragCoord)}) as a .glsl / .fsh file into {@code plugins/Firearms/shaders/} (sub-folders {@code ads/} and
 * {@code flashlight/} are the usual places) and {@code /firearms pack} turns it into
 * <ul>
 *   <li>a {@code #version 330} post fragment shader {@code assets/firearms/shaders/post/st_<id>.fsh} (the same prelude the
 *       client-verified CCTV and flashbang post shaders use: {@code InSampler}, {@code SamplerInfo}, {@code Globals}), and</li>
 *   <li>{@code levels} post effects {@code firearms:st_<id>_1..N} ({@code assets/firearms/post_effect/}) that differ only in the
 *       {@code Intensity} uniform (level / N). A post effect cannot read plugin state, so the plugin fades a shader in and out
 *       by swapping the player's effect from level to level - {@link PostEffectTriggerController}.</li>
 * </ul>
 * Mapping (done with macros, so the Shadertoy code itself is untouched): {@code iResolution} = vec3(OutSize, 1), {@code iTime} =
 * GameTime * 1200 (seconds, wraps every 20 minutes), {@code iTimeDelta} 1/60, {@code iFrame}, {@code iMouse} = screen centre, no
 * button, {@code iDate}, {@code iChannel0} = the rendered frame ({@code InSampler}), {@code iChannelResolution},
 * {@code fragCoord} = texCoord * OutSize ({@code gl_FragCoord} too). {@code texture(iChannel0, uv)} goes through a helper that
 * clamps the uv (Shadertoy's wrap modes do not exist here). The result is mixed over the untouched frame by {@code Intensity},
 * so every shader fades in and out on its own; read {@code Intensity} (alias {@code iStrength}) to use it yourself.
 * <p>
 * Not supported, each reported line by line: {@code iChannel1-3} (they read the frame like iChannel0 so the shader still compiles),
 * {@code Buffer A-D} passes (only the Image pass is translated), {@code #version} / {@code #extension} lines (dropped),
 * a user {@code main()}. Custom {@code uniform float|int|vec2|vec3|vec4 name;} declarations become members of the effect's uniform
 * block with default 0; a header comment {@code // @uniform name = 0.5} (or {@code = 0.1, 0.2, 0.3}) sets another default.
 */
final class ShadertoyToMinecraftTranslator {
    private ShadertoyToMinecraftTranslator() { }

    /** Number of Intensity steps (1..N); the effects are {@code firearms:st_<id>_1..N}. */
    static final int DEFAULT_LEVELS = 6;

    /** A custom uniform lifted out of the Shadertoy source. */
    record Custom(String type, String name, double[] value) { }

    /** One translated shader. {@code ok} false = no mainImage / nothing to write; the reasons are in {@code warnings}. */
    record Result(String source, String id, String fragment, List<Custom> customs, List<String> warnings, boolean ok) { }

    /** All shaders found in plugins/Firearms/shaders/, by sanitised id. */
    static final class Library {
        final Map<String, Result> byId = new LinkedHashMap<>();
        final Map<String, String> keys = new LinkedHashMap<>();   // lower-case "ads/thermal_scope.glsl" | "thermal_scope" | ... -> id
        int levels = DEFAULT_LEVELS;
        final List<String> report = new ArrayList<>();

        /** The id of a shader named in guns.yml / attachments.yml: "thermal_scope.glsl", "thermal_scope", "ads/thermal_scope.glsl".
         *  A bare name prefers {@code folder} (ads / flashlight) when the same file name exists in several folders. */
        String resolve(String name, String folder) {
            if (name == null || name.isBlank()) return null;
            String n = name.trim().toLowerCase(Locale.ROOT).replace('\\', '/');
            if (folder != null) { String id = keys.get(folder + "/" + n); if (id != null) return id; }
            String id = keys.get(n);
            if (id != null) return id;
            String noExt = stripExt(n);
            if (folder != null) { id = keys.get(folder + "/" + noExt); if (id != null) return id; }
            return keys.get(noExt);
        }
        boolean has(String id) { Result r = byId.get(id); return r != null && r.ok(); }
        /** The post effect id of a level (1..levels). */
        String effect(String id, int level) { return "firearms:st_" + id + "_" + Math.max(1, Math.min(levels, level)); }
    }

    // ------------------------------------------------------------------ the shader text

    private static final Pattern MAIN_IMAGE = Pattern.compile("void\\s+mainImage\\s*\\(");
    private static final Pattern CUSTOM_UNIFORM = Pattern.compile("^\\s*uniform\\s+(float|int|vec2|vec3|vec4)\\s+(\\w+)\\s*;.*$");
    private static final Pattern SAMPLER_UNIFORM = Pattern.compile("^\\s*uniform\\s+sampler\\w*\\s+(\\w+)\\s*;.*$");
    private static final Pattern DIRECTIVE = Pattern.compile("^\\s*//\\s*@uniform\\s+(\\w+)\\s*=\\s*([-+0-9.eE,\\s]+?)\\s*$");
    private static final Pattern CHANNEL_N = Pattern.compile("\\biChannel([1-3])\\b");
    private static final Pattern BUFFER = Pattern.compile("(?i)\\bbuffer\\s*[a-d]\\b");
    private static final Pattern TEX_CALL0 = Pattern.compile("\\btexture\\s*\\(\\s*iChannel0\\s*,");
    private static final Pattern TEX2D = Pattern.compile("\\btexture2D\\s*\\(");
    private static final Pattern GL_FRAGCOORD = Pattern.compile("\\bgl_FragCoord\\b");

    /** The fixed beginning of every translated shader. */
    static final String PRELUDE = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        uniform sampler2D InSampler;

        layout(location = 0) in vec2 texCoord;

        layout(std140) uniform SamplerInfo {
            vec2 OutSize;
            vec2 InSize;
        };

        // The same block and layout as minecraft:globals.glsl in the 26.3 client (client-verified in the CCTV post shaders).
        layout(std140) uniform Globals {
            ivec3 CameraBlockPos;
            float GlintAlpha;
            vec3 CameraOffset;
            float GameTime;
            vec2 ScreenSize;
            int MenuBlurRadius;
            int UseRgss;
        };

        layout(location = 0) out vec4 fx_out;

        // ---- Shadertoy built-ins -> Minecraft 26.3
        #define iResolution vec3(OutSize, 1.0)
        #define iTime (GameTime * 1200.0)
        #define iTimeDelta (1.0 / 60.0)
        #define iFrame int(GameTime * 1200.0 * 60.0)
        #define iFrameRate 60.0
        #define iMouse vec4(OutSize * 0.5, 0.0, 0.0)
        #define iDate vec4(2026.0, 1.0, 1.0, GameTime * 1200.0)
        #define iSampleRate 44100.0
        #define iChannelTime float[4](0.0, 0.0, 0.0, 0.0)
        #define iChannel0 InSampler
        #define iChannel1 InSampler
        #define iChannel2 InSampler
        #define iChannel3 InSampler
        #define iChannelResolution fx_chanRes
        #define iStrength Intensity
        vec3 fx_chanRes[4];
        vec4 fx_FragCoord;
        // texture(iChannel0, uv) goes through this: the frame has no wrap modes, so a uv outside 0..1 is clamped to the edge
        vec4 fx_sample(sampler2D s, vec2 uv) { return texture(s, clamp(uv, vec2(0.0), vec2(1.0))); }

        """;

    /** Translate one Shadertoy source. {@code name} is only used in messages ("thermal_scope.glsl"). */
    static Result translate(String name, String id, String source) {
        List<String> warn = new ArrayList<>();
        List<Custom> customs = new ArrayList<>();
        String[] lines = source.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        StringBuilder body = new StringBuilder();
        Map<String, double[]> directives = new LinkedHashMap<>();
        boolean sawMain = false, sawImage = false;
        boolean inBlock = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int no = i + 1;
            Matcher dm = DIRECTIVE.matcher(line);
            if (dm.matches()) { try { directives.put(dm.group(1), parseNumbers(dm.group(2))); } catch (NumberFormatException e) { warn.add(name + ":" + no + ": bad @uniform value '" + dm.group(2) + "' (ignored)"); } }
            // the code part of the line (comments stripped) is what the checks look at
            String code = stripComments(line, inBlock);
            inBlock = endsInBlockComment(line, inBlock);
            String t = code.trim();
            if (t.startsWith("#version")) { warn.add(name + ":" + no + ": '#version' line dropped (the translator writes #version 330)"); body.append('\n'); continue; }
            if (t.startsWith("#extension")) { warn.add(name + ":" + no + ": '#extension' line dropped"); body.append('\n'); continue; }
            if (MAIN_IMAGE.matcher(code).find()) sawImage = true;
            if (Pattern.compile("\\bvoid\\s+main\\s*\\(").matcher(code).find()) { sawMain = true; warn.add(name + ":" + no + ": a user main() cannot be used - it clashes with the generated one (the line is kept, the shader will not compile)"); }
            Matcher ch = CHANNEL_N.matcher(code);
            while (ch.find()) warn.add(name + ":" + no + ": iChannel" + ch.group(1) + " is not supported (only iChannel0 = the rendered frame exists); it reads the frame like iChannel0 instead");
            if (BUFFER.matcher(line).find()) warn.add(name + ":" + no + ": multipass 'Buffer' reference - only the Image pass is translated; buffers A-D are not supported");
            Matcher cu = CUSTOM_UNIFORM.matcher(code);
            if (cu.matches()) { customs.add(new Custom(cu.group(1), cu.group(2), null)); body.append('\n'); continue; }
            Matcher su = SAMPLER_UNIFORM.matcher(code);
            if (su.matches()) { body.append("#define ").append(su.group(1)).append(" InSampler\n"); warn.add(name + ":" + no + ": sampler '" + su.group(1) + "' reads the rendered frame (there is no other texture input)"); continue; }
            String out = line;
            out = TEX2D.matcher(out).replaceAll("texture(");
            out = TEX_CALL0.matcher(out).replaceAll("fx_sample(iChannel0,");
            out = GL_FRAGCOORD.matcher(out).replaceAll("fx_FragCoord");
            body.append(out).append('\n');
        }
        if (!sawImage) {
            warn.add(name + ": no 'void mainImage(out vec4 fragColor, in vec2 fragCoord)' found - nothing to translate (the file is skipped)");
            return new Result(name, id, "", customs, warn, false);
        }
        // custom uniforms: defaults from the // @uniform directives, else 0
        List<Custom> withValues = new ArrayList<>();
        for (Custom c : customs) {
            int n = components(c.type());
            double[] v = new double[n];
            double[] d = directives.get(c.name());
            if (d != null) { if (d.length != n) warn.add(name + ": @uniform " + c.name() + " has " + d.length + " value(s), a " + c.type() + " needs " + n + " (using 0)"); else v = d; }
            withValues.add(new Custom(c.type(), c.name(), v));
        }
        StringBuilder fx = new StringBuilder();
        fx.append(PRELUDE.replace("#extension GL_ARB_separate_shader_objects : require\n", "#extension GL_ARB_separate_shader_objects : require\n// translated from " + name.replaceAll("[\r\n]", " ") + " by ShadertoyToMinecraftTranslator - edit the Shadertoy file, not this one\n"));
        fx.append("layout(std140) uniform FxState {\n    float Intensity;\n");
        for (Custom c : withValues) fx.append("    ").append(c.type()).append(' ').append(c.name()).append(";\n");
        fx.append("};\n\n// ---- the Shadertoy shader\n");
        fx.append(body);
        fx.append("\n// ---- entry point\nvoid main() {\n");
        fx.append("    fx_FragCoord = vec4(texCoord * OutSize, 0.0, 1.0);\n");
        fx.append("    for (int i = 0; i < 4; i++) fx_chanRes[i] = vec3(InSize, 1.0);\n");
        fx.append("    vec4 fx_col = vec4(0.0, 0.0, 0.0, 1.0);\n");
        fx.append("    mainImage(fx_col, fx_FragCoord.xy);\n");
        fx.append("    vec3 fx_base = texture(InSampler, texCoord).rgb;\n");
        fx.append("    fx_out = vec4(mix(fx_base, clamp(fx_col.rgb, 0.0, 1.0), clamp(Intensity, 0.0, 1.0)), 1.0);\n}\n");
        return new Result(name, id, fx.toString(), withValues, warn, !sawMain);
    }

    private static int components(String type) { return switch (type) { case "vec2" -> 2; case "vec3" -> 3; case "vec4" -> 4; default -> 1; }; }
    private static double[] parseNumbers(String s) {
        String[] p = s.trim().split("\\s*,\\s*|\\s+");
        double[] v = new double[p.length];
        for (int i = 0; i < p.length; i++) v[i] = Double.parseDouble(p[i]);
        return v;
    }

    /** The line without // comments and without the parts inside block comments (a block comment may span lines). */
    static String stripComments(String line, boolean inBlock) {
        StringBuilder sb = new StringBuilder();
        boolean block = inBlock;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (block) { if (c == '*' && i + 1 < line.length() && line.charAt(i + 1) == '/') { block = false; i++; } continue; }
            if (c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '/') break;
            if (c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '*') { block = true; i++; continue; }
            sb.append(c);
        }
        return sb.toString();
    }
    static boolean endsInBlockComment(String line, boolean inBlock) {
        boolean block = inBlock;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (block) { if (c == '*' && i + 1 < line.length() && line.charAt(i + 1) == '/') { block = false; i++; } continue; }
            if (c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '/') break;
            if (c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '*') { block = true; i++; }
        }
        return block;
    }

    // ------------------------------------------------------------------ the pack files

    /** The pack files of one translated shader: the fragment shader and the {@code levels} post effects. */
    static Map<String, byte[]> files(Result r, int levels) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (!r.ok()) return out;
        out.put("assets/firearms/shaders/post/st_" + r.id() + ".fsh", r.fragment().getBytes(StandardCharsets.UTF_8));
        for (int k = 1; k <= levels; k++) out.put("assets/firearms/post_effect/st_" + r.id() + "_" + k + ".json", effect(r, k, levels).getBytes(StandardCharsets.UTF_8));
        return out;
    }

    /** One post effect: the shader pass over the main frame into a swap target, then a blit back (the same shape as the
     *  flashlight and flashbang effects, which are client-verified). */
    static String effect(Result r, int level, int levels) {
        JsonObject root = new JsonObject();
        JsonObject targets = new JsonObject();
        targets.add("swap", new JsonObject());
        root.add("targets", targets);
        JsonArray passes = new JsonArray();
        JsonObject pass = new JsonObject();
        pass.addProperty("vertex_shader", "minecraft:core/screenquad");
        pass.addProperty("fragment_shader", "firearms:post/st_" + r.id());
        pass.add("inputs", input("minecraft:main"));
        pass.addProperty("output", "swap");
        JsonObject uniforms = new JsonObject();
        JsonArray st = new JsonArray();
        st.add(uniform("Intensity", "float", new double[]{Math.round(level * 10000.0 / levels) / 10000.0}));
        for (Custom c : r.customs()) st.add(uniform(c.name(), c.type(), c.value()));
        uniforms.add("FxState", st);
        pass.add("uniforms", uniforms);
        passes.add(pass);
        JsonObject blit = new JsonObject();
        blit.addProperty("vertex_shader", "minecraft:core/screenquad");
        blit.addProperty("fragment_shader", "minecraft:post/blit");
        blit.add("inputs", input("swap"));
        JsonObject bu = new JsonObject();
        JsonArray bc = new JsonArray();
        JsonObject mod = new JsonObject();
        mod.addProperty("name", "ColorModulate"); mod.addProperty("type", "vec4");
        JsonArray ones = new JsonArray(); for (int i = 0; i < 4; i++) ones.add(1.0);
        mod.add("value", ones); bc.add(mod);
        bu.add("BlitConfig", bc);
        blit.add("uniforms", bu);
        blit.addProperty("output", "minecraft:main");
        passes.add(blit);
        root.add("passes", passes);
        return new GsonBuilder().setPrettyPrinting().create().toJson(root);
    }

    private static JsonArray input(String target) {
        JsonObject in = new JsonObject(); in.addProperty("sampler_name", "In"); in.addProperty("target", target);
        JsonArray a = new JsonArray(); a.add(in); return a;
    }
    private static JsonObject uniform(String name, String type, double[] value) {
        JsonObject u = new JsonObject(); u.addProperty("name", name); u.addProperty("type", type);
        if (value.length == 1) {
            if (type.equals("int")) u.addProperty("value", (int) Math.round(value[0])); else u.addProperty("value", value[0]);
        } else { JsonArray a = new JsonArray(); for (double d : value) a.add(d); u.add("value", a); }
        return u;
    }

    // ------------------------------------------------------------------ the shaders/ folder

    /** Every .glsl / .fsh / .frag under {@code dir} (sub-folders included), translated; each file's ok-ness and warnings land in
     *  the library's report. {@code validator} (may be null) compiles the result for real (glslang) and drops a shader that fails. */
    static Library scan(File dir, int levels, Validator validator) {
        Library lib = new Library();
        lib.levels = Math.max(1, Math.min(24, levels));
        if (dir == null || !dir.isDirectory()) return lib;
        List<Path> found = new ArrayList<>();
        try (var walk = Files.walk(dir.toPath())) {
            walk.filter(Files::isRegularFile).filter(p -> isShaderFile(p.getFileName().toString())).sorted().forEach(found::add);
        } catch (IOException e) { lib.report.add("shaders: could not read " + dir + ": " + e.getMessage()); return lib; }
        for (Path p : found) {
            String rel = dir.toPath().relativize(p).toString().replace(File.separatorChar, '/');
            String id = sanitize(rel);
            if (lib.byId.containsKey(id)) { lib.report.add("shaders: " + rel + " has the same id (" + id + ") as another file - skipped"); continue; }
            String text;
            try { text = Files.readString(p, StandardCharsets.UTF_8); } catch (IOException e) { lib.report.add("shaders: could not read " + rel + ": " + e.getMessage()); continue; }
            Result r = translate(rel, id, text);
            if (r.ok() && validator != null) {
                String problem = validator.validate(r.fragment());
                if (problem != null) { r = new Result(r.source(), r.id(), r.fragment(), r.customs(), withWarning(r.warnings(), rel + ": glslang rejected the translated shader - skipped:\n" + problem), false); }
            }
            lib.byId.put(id, r);
            lib.report.addAll(r.warnings());
            // every spelling a config may use: ads/thermal_scope.glsl, thermal_scope.glsl, ads/thermal_scope, thermal_scope
            String low = rel.toLowerCase(Locale.ROOT);
            for (String k : new String[]{low, stripExt(low), low.substring(low.lastIndexOf('/') + 1), stripExt(low.substring(low.lastIndexOf('/') + 1))}) lib.keys.putIfAbsent(k, id);
        }
        return lib;
    }
    private static List<String> withWarning(List<String> l, String w) { List<String> out = new ArrayList<>(l); out.add(w); return out; }

    static boolean isShaderFile(String n) {
        String l = n.toLowerCase(Locale.ROOT);
        return l.endsWith(".glsl") || l.endsWith(".fsh") || l.endsWith(".frag");
    }
    static String stripExt(String n) {
        int s = n.lastIndexOf('/');
        int d = n.lastIndexOf('.');
        return d > s ? n.substring(0, d) : n;
    }
    /** "ads/Thermal Scope.glsl" -> "ads_thermal_scope": a resource-location-safe id. */
    static String sanitize(String rel) {
        String s = stripExt(rel.replace('\\', '/')).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_").replaceAll("^_+|_+$", "");
        return s.isEmpty() ? "shader" : s;
    }

    /** Compiles a translated fragment shader; returns null when it is fine, else the compiler's message. */
    interface Validator { String validate(String fragment); }

    /** glslang the way the 26.3 client uses it (SPIR-V, vulkan1.0). Null when no glslang is installed: GLSLANG env, config
     *  shaders.glslang, or glslang / glslangValidator on the PATH. */
    static Validator glslang(String configured) {
        String bin = configured != null && !configured.isBlank() ? configured : System.getenv("GLSLANG");
        if (bin == null || bin.isBlank()) {
            for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator))
                for (String n : new String[]{"glslang", "glslangValidator"}) { File f = new File(dir, n); if (f.canExecute()) { bin = f.getPath(); break; } }
        }
        if (bin == null || bin.isBlank() || !new File(bin).canExecute()) return null;
        final String exe = bin;
        return fragment -> {
            try {
                Path tmp = Files.createTempFile("firearms-st", ".frag");
                Path spv = Files.createTempFile("firearms-st", ".spv");
                try {
                    Files.writeString(tmp, fragment, StandardCharsets.UTF_8);
                    Process pr = new ProcessBuilder(exe, "-V", "--target-env", "vulkan1.0", "--auto-map-bindings", "--auto-map-locations", "-l", "-S", "frag", tmp.toString(), "-o", spv.toString()).redirectErrorStream(true).start();
                    String out = new String(pr.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    if (!pr.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) { pr.destroyForcibly(); return "glslang timed out"; }
                    return pr.exitValue() == 0 ? null : out.trim();
                } finally { Files.deleteIfExists(tmp); Files.deleteIfExists(spv); }
            } catch (Exception e) { return null; }   // a broken validator must not drop a shader
        };
    }
}
