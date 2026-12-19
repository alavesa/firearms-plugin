package fi.alavesa.firearms;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The Shadertoy -> 26.3 post effect translation (the real compile with glslang runs when GLSLANG is set). */
class ShadertoyTranslatorTest {
    static final String TOY = """
        // @uniform Heat = 0.75
        uniform float Heat;
        uniform vec2 Centre;
        /* iChannel3 in a comment is fine */
        void mainImage( out vec4 O, in vec2 U )
        {
            vec2 uv = U / iResolution.xy;
            vec4 a = texture(iChannel0, uv);
            vec4 b = texture2D(iChannel0, uv + 0.01 * sin(iTime));
            vec4 c = texture(iChannel1, uv);        // not supported
            O = mix(a, b, 0.5) * Heat + c * 0.0 + vec4(gl_FragCoord.x * 0.0, Centre, 0.0) + 0.0 * iMouse;
        }
        """;

    @Test
    void builtinsAreMappedAndTheEntryPointCallsMainImage() {
        var r = ShadertoyToMinecraftTranslator.translate("toy.glsl", "toy", TOY);
        assertTrue(r.ok());
        String f = r.fragment();
        assertTrue(f.startsWith("#version 330\n"), "#version is the very first line");
        assertTrue(f.contains("#define iResolution vec3(OutSize, 1.0)"));
        assertTrue(f.contains("#define iTime (GameTime * 1200.0)"));
        assertTrue(f.contains("#define iChannel0 InSampler"));
        assertTrue(f.contains("layout(std140) uniform Globals") && f.contains("float GameTime;"));
        assertTrue(f.contains("layout(std140) uniform SamplerInfo"));
        assertTrue(f.contains("layout(location = 0) out vec4 fx_out;"));
        assertTrue(f.contains("fx_sample(iChannel0, uv)"), "texture(iChannel0, ..) is guarded");
        assertTrue(f.contains("fx_sample(iChannel0, uv + 0.01"), "texture2D became texture and is guarded too");
        assertFalse(f.contains("texture2D"));
        assertFalse(f.contains("gl_FragCoord"), "gl_FragCoord is mapped");
        assertTrue(f.contains("fx_FragCoord.x"));
        assertTrue(f.contains("mainImage(fx_col, fx_FragCoord.xy);"));
        assertTrue(f.contains("mix(fx_base, clamp(fx_col.rgb, 0.0, 1.0), clamp(Intensity, 0.0, 1.0))"));
        assertFalse(f.contains("uniform float Heat;"), "the custom uniform moved into the FxState block");
        assertTrue(f.contains("layout(std140) uniform FxState {\n    float Intensity;\n    float Heat;\n    vec2 Centre;\n};"));
    }

    @Test
    void customUniformsGetDefaultsFromTheDirective() {
        var r = ShadertoyToMinecraftTranslator.translate("toy.glsl", "toy", TOY);
        assertEquals(2, r.customs().size());
        assertEquals("Heat", r.customs().get(0).name());
        assertEquals(0.75, r.customs().get(0).value()[0], 1e-9);
        assertArrayEquals(new double[]{0, 0}, r.customs().get(1).value(), "no directive: 0");
        JsonObject eff = JsonParser.parseString(ShadertoyToMinecraftTranslator.effect(r, 3, 6)).getAsJsonObject();
        var st = eff.getAsJsonArray("passes").get(0).getAsJsonObject().getAsJsonObject("uniforms").getAsJsonArray("FxState");
        assertEquals(3, st.size());
        assertEquals("Intensity", st.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals(0.5, st.get(0).getAsJsonObject().get("value").getAsDouble(), 1e-9, "level 3 of 6");
        assertEquals(2, st.get(2).getAsJsonObject().getAsJsonArray("value").size());
        assertEquals("firearms:post/st_toy", eff.getAsJsonArray("passes").get(0).getAsJsonObject().get("fragment_shader").getAsString());
        assertEquals("minecraft:core/screenquad", eff.getAsJsonArray("passes").get(0).getAsJsonObject().get("vertex_shader").getAsString());
        assertEquals("minecraft:main", eff.getAsJsonArray("passes").get(1).getAsJsonObject().get("output").getAsString());
    }

    @Test
    void unsupportedInputsAreReportedLineByLine() {
        var r = ShadertoyToMinecraftTranslator.translate("toy.glsl", "toy", TOY + "\n// Buffer A computes the history\nvoid helper() { vec4 x = texture(iChannel2, vec2(0.0)); }\n");
        String all = String.join("\n", r.warnings());
        assertTrue(all.contains("toy.glsl:10: iChannel1 is not supported"), all);
        assertFalse(all.contains(":6: iChannel3"), "a mention inside a comment is not a use: " + all);
        assertTrue(all.contains("iChannel2 is not supported"), all);
        assertTrue(all.contains("Buffer"), all);
        assertTrue(r.ok(), "unsupported channels only warn: they read the frame");
    }

    @Test
    void aFileWithoutMainImageOrWithItsOwnMainIsRefused() {
        var none = ShadertoyToMinecraftTranslator.translate("x.glsl", "x", "void foo() {}");
        assertFalse(none.ok());
        assertTrue(none.warnings().get(0).contains("no 'void mainImage"));
        assertTrue(ShadertoyToMinecraftTranslator.files(none, 6).isEmpty());
        var own = ShadertoyToMinecraftTranslator.translate("y.glsl", "y", "void mainImage(out vec4 c, in vec2 p) { c = vec4(1.0); }\nvoid main() { }");
        assertFalse(own.ok());
        var ver = ShadertoyToMinecraftTranslator.translate("z.glsl", "z", "#version 300 es\n#extension GL_OES_foo : enable\nvoid mainImage(out vec4 c, in vec2 p) { c = vec4(1.0); }");
        assertTrue(ver.ok());
        assertTrue(ver.warnings().stream().anyMatch(w -> w.contains("z.glsl:1: '#version' line dropped")));
        assertEquals(1, ver.fragment().split("#version", -1).length - 1, "only the translator's own #version");
    }

    @Test
    void filesAreOneShaderAndOneEffectPerLevel() {
        var r = ShadertoyToMinecraftTranslator.translate("toy.glsl", "ads_toy", TOY);
        var files = ShadertoyToMinecraftTranslator.files(r, 6);
        assertEquals(7, files.size());
        assertTrue(files.containsKey("assets/firearms/shaders/post/st_ads_toy.fsh"));
        for (int k = 1; k <= 6; k++) assertTrue(files.containsKey("assets/firearms/post_effect/st_ads_toy_" + k + ".json"));
    }

    @Test
    void idsAndLookupSpellingsFollowTheFolders(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("ads"));
        Files.createDirectories(dir.resolve("flashlight"));
        String ok = "void mainImage(out vec4 c, in vec2 p) { c = texture(iChannel0, p / iResolution.xy); }";
        Files.writeString(dir.resolve("ads/Thermal Scope.glsl"), ok);
        Files.writeString(dir.resolve("flashlight/cone.fsh"), ok);
        Files.writeString(dir.resolve("ads/cone.glsl"), ok);
        Files.writeString(dir.resolve("notes.txt"), "not a shader");
        var lib = ShadertoyToMinecraftTranslator.scan(dir.toFile(), 4, null);
        assertEquals(3, lib.byId.size());
        assertEquals(4, lib.levels);
        assertEquals("ads_thermal_scope", lib.resolve("Thermal Scope.glsl", "ads"));
        assertEquals("ads_thermal_scope", lib.resolve("thermal scope", null));
        assertEquals("ads_cone", lib.resolve("cone.glsl", "ads"));
        assertEquals("flashlight_cone", lib.resolve("cone", "flashlight"), "a bare name prefers the caller's folder");
        assertEquals("flashlight_cone", lib.resolve("flashlight/cone.fsh", "ads"));
        assertNull(lib.resolve("missing.glsl", "ads"));
        assertEquals("firearms:st_ads_cone_4", lib.effect("ads_cone", 9), "levels clamp");
        assertEquals("ads_thermal_scope", ShadertoyToMinecraftTranslator.sanitize("ads/Thermal Scope.glsl"));
    }

    @Test
    void theShippedSamplesTranslateCleanlyAndCompileWithGlslangWhenAvailable() throws Exception {
        File dir = new File("src/main/resources/shaders");
        var lib = ShadertoyToMinecraftTranslator.scan(dir, 6, ShadertoyToMinecraftTranslator.glslang(null));
        assertEquals(4, lib.byId.size(), lib.report.toString());
        for (var r : lib.byId.values()) assertTrue(r.ok(), r.id() + ": " + r.warnings());
        assertTrue(lib.report.isEmpty(), "the samples produce no warnings: " + lib.report);
        for (String id : List.of("ads_thermal_scope", "ads_acog_lens_vignette", "ads_sniper_blur", "flashlight_flashlight_cone_post")) assertTrue(lib.has(id), id);
        assertEquals("ads_thermal_scope", lib.resolve("thermal_scope.glsl", "ads"));
        assertEquals("flashlight_flashlight_cone_post", lib.resolve("flashlight_cone_post.glsl", "flashlight"));
        // the awkward one compiled for real too
        var v = ShadertoyToMinecraftTranslator.glslang(null);
        if (v != null) {
            String problem = v.validate(ShadertoyToMinecraftTranslator.translate("toy.glsl", "toy", TOY).fragment());
            assertNull(problem, problem);
        } else System.out.println("glslang not set: the Shadertoy compile check was skipped");
    }
}
