package fi.alavesa.firearms;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The flashlight's screen look (0.38): one 26.3 POST effect, {@code firearms:flashlight}, on while the light is on. It
 * darkens the edges of the view a little (the eye adapted to the beam sees less around it), warms the centre faintly and
 * (0.39.1) lays a soft cone of glare over the middle of the view - the beam's own glow where it points, brightest at the
 * crosshair and gone at the cone's edge; the beam itself and the lit world are real light (LIGHT blocks and the model's
 * beam cone), this is only the eye's part.
 * A post shader, never a core shader: a mistake in it cannot make the client drop the pack. Strength from config.
 */
final class FlashlightPostFx {
    private FlashlightPostFx() { }

    static final String ID = "firearms:flashlight";

    static final String SHADER = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        uniform sampler2D InSampler;

        layout(location = 0) in vec2 texCoord;

        layout(std140) uniform SamplerInfo {
            vec2 OutSize;
            vec2 InSize;
        };

        layout(std140) uniform TorchConfig {
            float Dark;
            float Warm;
            float Radius;
            float Soft;
            float Cone;
        };

        layout(location = 0) out vec4 fragColor;

        void main() {
            vec3 c = texture(InSampler, texCoord).rgb;
            vec2 d = (texCoord - 0.5) * vec2(OutSize.x / OutSize.y, 1.0);
            float r = length(d);
            float edge = smoothstep(Radius, Radius + Soft, r);
            c *= 1.0 - Dark * edge;
            float core = 1.0 - smoothstep(0.0, Radius, r);
            c += vec3(0.08, 0.06, 0.02) * Warm * core;
            // the cone: a soft, slightly squashed disc of glare about the crosshair, strongest in the middle, multiplying
            // what is there (a lit wall glares, a dark corner stays dark) with a little warm light added on top
            float cone = 1.0 - smoothstep(0.0, Radius * 0.85, length(d * vec2(1.0, 1.15)));
            cone *= cone;
            c += c * Cone * 0.45 * cone + vec3(0.07, 0.06, 0.035) * Cone * cone;
            fragColor = vec4(c, 1.0);
        }
        """;

    static Map<String, byte[]> files(double dark, double warm, double radius, double soft) { return files(dark, warm, radius, soft, 0.6); }
    static Map<String, byte[]> files(double dark, double warm, double radius, double soft, double cone) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        out.put("assets/firearms/shaders/post/flashlight.fsh", SHADER.getBytes(StandardCharsets.UTF_8));
        out.put("assets/firearms/post_effect/flashlight.json", effect(dark, warm, radius, soft, cone).getBytes(StandardCharsets.UTF_8));
        return out;
    }

    static String effect(double dark, double warm, double radius, double soft, double cone) {
        JsonObject root = new JsonObject();
        JsonObject targets = new JsonObject();
        targets.add("swap", new JsonObject());
        root.add("targets", targets);
        JsonArray passes = new JsonArray();
        JsonObject pass = new JsonObject();
        pass.addProperty("vertex_shader", "minecraft:core/screenquad");
        pass.addProperty("fragment_shader", "firearms:post/flashlight");
        pass.add("inputs", input("minecraft:main"));
        pass.addProperty("output", "swap");
        JsonObject uniforms = new JsonObject();
        JsonArray cfg = new JsonArray();
        cfg.add(uniform("Dark", dark)); cfg.add(uniform("Warm", warm)); cfg.add(uniform("Radius", radius)); cfg.add(uniform("Soft", soft)); cfg.add(uniform("Cone", cone));
        uniforms.add("TorchConfig", cfg);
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
        return new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root);
    }

    private static JsonArray input(String target) {
        JsonObject in = new JsonObject(); in.addProperty("sampler_name", "In"); in.addProperty("target", target);
        JsonArray a = new JsonArray(); a.add(in); return a;
    }
    private static JsonObject uniform(String name, double value) {
        JsonObject u = new JsonObject(); u.addProperty("name", name); u.addProperty("type", "float"); u.addProperty("value", Math.round(value * 10000) / 10000.0); return u;
    }
}
