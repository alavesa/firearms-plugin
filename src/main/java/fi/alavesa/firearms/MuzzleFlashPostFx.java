package fi.alavesa.firearms;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The muzzle flash on the SHOOTER'S SCREEN (0.47.1): a short warm bloom over the whole frame, as {@link #LEVELS} post effects
 * {@code firearms:muzzle_1..N} (one fragment shader {@code firearms:post/muzzleflash} - a POST shader, never a core shader, so
 * a mistake in it cannot make the client drop the pack). Before 0.47.1 the muzzle flash was only the baked cube on the gun and
 * a client-side light block: there was no screen effect at all, so a pack with a post-effect look for shots had nothing to show.
 * <p>
 * A post effect's uniforms are fixed in its json, so the plugin fades a pulse by stepping the player's effect from level to
 * level ({@link MuzzleFlashFx}), exactly like the flashbang. The ids are their own range: adding or removing one never touches
 * the sights shader, the flashlight look or the flashbang, which live under other ids on the same per-player list.
 */
final class MuzzleFlashPostFx {
    static final int LEVELS = 4;

    private MuzzleFlashPostFx() { }

    static String id(int level) { return "firearms:muzzle_" + level; }

    /** {glow, lift, warm} of a level, scaled by the configured strength (0..1.5). */
    static double[] params(int level, double strength) {
        double s = Math.max(0, Math.min(1, level / (double) LEVELS));
        double k = Math.max(0, Math.min(1.5, strength));
        return new double[] {0.34 * s * k, 0.10 * s * k, 0.55 + 0.25 * s};
    }

    static final String SHADER = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        uniform sampler2D InSampler;

        layout(location = 0) in vec2 texCoord;

        layout(std140) uniform SamplerInfo {
            vec2 OutSize;
            vec2 InSize;
        };

        layout(std140) uniform MuzzleConfig {
            float Glow;
            float Lift;
            float Warm;
        };

        layout(location = 0) out vec4 fragColor;

        void main() {
            vec3 c = texture(InSampler, texCoord).rgb;
            // a bloom centred where a held gun's muzzle sits (right of the middle, a little below), round on any aspect ratio
            vec2 d = (texCoord - vec2(0.60, 0.58)) * vec2(OutSize.x / max(OutSize.y, 1.0), 1.0);
            float bloom = exp(-dot(d, d) * 5.0);
            vec3 tint = mix(vec3(1.0), vec3(1.0, 0.80, 0.46), Warm);
            c += tint * Glow * (0.30 + 0.70 * bloom);
            c = mix(c, c * 1.10 + 0.015, Lift * 4.0);
            fragColor = vec4(c, 1.0);
        }
        """;

    /** The pack files: path -> bytes. */
    static Map<String, byte[]> files(double strength) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        out.put("assets/firearms/shaders/post/muzzleflash.fsh", SHADER.getBytes(StandardCharsets.UTF_8));
        for (int level = 1; level <= LEVELS; level++) out.put("assets/firearms/post_effect/muzzle_" + level + ".json", effect(level, strength).getBytes(StandardCharsets.UTF_8));
        return out;
    }

    static String effect(int level, double strength) {
        double[] p = params(level, strength);
        JsonObject root = new JsonObject();
        JsonObject targets = new JsonObject();
        targets.add("swap", new JsonObject());
        root.add("targets", targets);
        JsonArray passes = new JsonArray();

        JsonObject tint = new JsonObject();
        tint.addProperty("vertex_shader", "minecraft:core/screenquad");
        tint.addProperty("fragment_shader", "firearms:post/muzzleflash");
        tint.add("inputs", input("minecraft:main"));
        tint.addProperty("output", "swap");
        JsonObject uniforms = new JsonObject();
        JsonArray cfg = new JsonArray();
        cfg.add(uniform("Glow", p[0]));
        cfg.add(uniform("Lift", p[1]));
        cfg.add(uniform("Warm", p[2]));
        uniforms.add("MuzzleConfig", cfg);
        tint.add("uniforms", uniforms);
        passes.add(tint);

        JsonObject blit = new JsonObject();
        blit.addProperty("vertex_shader", "minecraft:core/screenquad");
        blit.addProperty("fragment_shader", "minecraft:post/blit");
        blit.add("inputs", input("swap"));
        JsonObject blitUniforms = new JsonObject();
        JsonArray bc = new JsonArray();
        JsonObject mod = new JsonObject();
        mod.addProperty("name", "ColorModulate");
        mod.addProperty("type", "vec4");
        JsonArray ones = new JsonArray();
        for (int i = 0; i < 4; i++) ones.add(1.0);
        mod.add("value", ones);
        bc.add(mod);
        blitUniforms.add("BlitConfig", bc);
        blit.add("uniforms", blitUniforms);
        blit.addProperty("output", "minecraft:main");
        passes.add(blit);
        root.add("passes", passes);
        return new GsonBuilder().setPrettyPrinting().create().toJson(root);
    }

    private static JsonArray input(String target) {
        JsonObject in = new JsonObject();
        in.addProperty("sampler_name", "In");
        in.addProperty("target", target);
        JsonArray a = new JsonArray();
        a.add(in);
        return a;
    }

    private static JsonObject uniform(String name, double value) {
        JsonObject u = new JsonObject();
        u.addProperty("name", name);
        u.addProperty("type", "float");
        u.addProperty("value", Math.round(value * 10000) / 10000.0);
        return u;
    }
}
