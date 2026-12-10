package fi.alavesa.firearms;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 0.38: the flashlight's post effect is one valid effect with its four uniforms and a post (not core) shader. */
class FlashlightPostFxTest {
    @Test
    void theEffectIsValidAndCarriesTheConfiguredValues() {
        var files = FlashlightPostFx.files(0.35, 1.0, 0.45, 0.55, 0.6);
        assertEquals(2, files.size());
        JsonObject root = JsonParser.parseString(new String(files.get("assets/firearms/post_effect/flashlight.json"))).getAsJsonObject();
        assertEquals(2, root.getAsJsonArray("passes").size());
        JsonObject first = root.getAsJsonArray("passes").get(0).getAsJsonObject();
        assertEquals("firearms:post/flashlight", first.get("fragment_shader").getAsString());
        var cfg = first.getAsJsonObject("uniforms").getAsJsonArray("TorchConfig");
        assertEquals(5, cfg.size());
        assertEquals("Cone", cfg.get(4).getAsJsonObject().get("name").getAsString());
        assertEquals("Dark", cfg.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals(0.35, cfg.get(0).getAsJsonObject().get("value").getAsDouble(), 1e-9);
        assertEquals("minecraft:main", root.getAsJsonArray("passes").get(1).getAsJsonObject().get("output").getAsString());
        String sh = new String(files.get("assets/firearms/shaders/post/flashlight.fsh"));
        assertTrue(sh.contains("uniform TorchConfig") && sh.contains("InSampler") && !sh.contains("gl_VertexID"));
        assertEquals("firearms:flashlight", FlashlightPostFx.ID);
    }
}
