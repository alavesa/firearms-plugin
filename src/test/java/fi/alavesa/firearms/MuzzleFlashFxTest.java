package fi.alavesa.firearms;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MuzzleFlashFxTest {

    @Test
    void everyLevelIsAValidTwoPassPostEffectWithItsOwnIds() {
        var files = MuzzleFlashPostFx.files(0.8);
        assertEquals(MuzzleFlashPostFx.LEVELS + 1, files.size());
        assertTrue(files.containsKey("assets/firearms/shaders/post/muzzleflash.fsh"));
        for (int level = 1; level <= MuzzleFlashPostFx.LEVELS; level++) {
            String json = new String(files.get("assets/firearms/post_effect/muzzle_" + level + ".json"));
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            assertEquals(2, root.getAsJsonArray("passes").size());
            JsonObject first = root.getAsJsonArray("passes").get(0).getAsJsonObject();
            assertEquals("firearms:post/muzzleflash", first.get("fragment_shader").getAsString());
            assertEquals(3, first.getAsJsonObject("uniforms").getAsJsonArray("MuzzleConfig").size());
            assertEquals("minecraft:main", first.getAsJsonArray("inputs").get(0).getAsJsonObject().get("target").getAsString());
            assertEquals("minecraft:main", root.getAsJsonArray("passes").get(1).getAsJsonObject().get("output").getAsString());
            assertEquals("firearms:muzzle_" + level, MuzzleFlashPostFx.id(level));
        }
        // its ids never collide with the flashbang's, the sights' or the flashlight look
        for (String path : files.keySet()) assertFalse(FlashPostFx.files().containsKey(path), path);
    }

    @Test
    void theShaderIsAPostShaderWithItsUniformBlocks() {
        String s = MuzzleFlashPostFx.SHADER;
        assertTrue(s.startsWith("#version 330"));
        assertTrue(s.contains("uniform sampler2D InSampler;"));
        assertTrue(s.contains("layout(std140) uniform SamplerInfo"));
        assertTrue(s.contains("layout(std140) uniform MuzzleConfig"));
        assertTrue(s.contains("layout(location = 0) out vec4 fragColor;"));
        assertFalse(s.contains("gl_VertexIndex"));
    }

    @Test
    void strengthScalesTheGlowAndHigherLevelsAreBrighter() {
        for (int level = 1; level < MuzzleFlashPostFx.LEVELS; level++)
            assertTrue(MuzzleFlashPostFx.params(level + 1, 0.8)[0] > MuzzleFlashPostFx.params(level, 0.8)[0]);
        assertEquals(0, MuzzleFlashPostFx.params(4, 0)[0], 1e-12);
        assertTrue(MuzzleFlashPostFx.params(4, 1.2)[0] > MuzzleFlashPostFx.params(4, 0.4)[0]);
        assertTrue(MuzzleFlashPostFx.params(4, 99)[0] <= MuzzleFlashPostFx.params(4, 1.5)[0] + 1e-12);   // capped
    }

    @Test
    void aPulseFadesToNothingWithinItsTicksAndNeverSkipsStraightToZero() {
        // 3 ticks, peak 4: 4 (the shot), then 3, 2, then off
        assertEquals(4, MuzzleFlashFx.level(4, 3, 3));
        assertEquals(3, MuzzleFlashFx.level(4, 2, 3));
        assertEquals(2, MuzzleFlashFx.level(4, 1, 3));
        assertEquals(0, MuzzleFlashFx.level(4, 0, 3));
        // a one-tick pulse is one tick at the peak
        assertEquals(4, MuzzleFlashFx.level(4, 1, 1));
        // a low peak (aiming) never drops below level 1 while it still runs
        for (int ttl = 6; ttl >= 1; ttl--) assertTrue(MuzzleFlashFx.level(1, ttl, 6) >= 1);
        // never above the peak, never increasing as the pulse runs out
        int prev = 99;
        for (int ttl = 6; ttl >= 0; ttl--) { int l = MuzzleFlashFx.level(4, ttl, 6); assertTrue(l <= 4 && l <= prev); prev = l; }
    }

    @Test
    void theBeamColourParsesHexAndFallsBackToWarmWhite() {
        assertEquals(org.bukkit.Color.fromRGB(0x10, 0x20, 0x30), Flashlights.parseColor("#102030"));
        assertEquals(org.bukkit.Color.fromRGB(0x10, 0x20, 0x30), Flashlights.parseColor("102030"));
        assertEquals(org.bukkit.Color.fromRGB(0xFF, 0xF2, 0xD8), Flashlights.parseColor("not a colour"));
        assertEquals(org.bukkit.Color.fromRGB(0xFF, 0xF2, 0xD8), Flashlights.parseColor(null));
    }
}
