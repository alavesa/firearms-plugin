package fi.alavesa.firearms;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The pack's core shaders and block overrides. Both shaders are the vanilla 26.3 files with a small addition and were
 * compiled with glslang the way the 26.3 client compiles them (SPIR-V, every vanilla define set) before they went in
 * here - a core shader that fails to compile makes a 26.3 client drop EVERY server pack, not only this one, so never
 * edit these strings without re-running that validation ({@code ViewmodelShaderTest} does it when glslang is on the PATH).
 * <ul>
 * <li>{@link #ITEM_VSH} - {@code core/item.vsh}, the shader every item model is drawn with (hand, item displays, ground,
 *     GUI). Vertices of the first-person display rig are recognised by their tint alpha ({@link #MARK_RIG}, written as
 *     the {@code dye} tint default of every rig part model) and get (1) the client's view bobbing removed - the 26.3
 *     client folds bobbing into the projection matrix, from which the shader rebuilds the plain perspective - and (2)
 *     their depth compressed into the front {@code FIREARMS_DEPTH_SLICE} of the depth buffer: x, y and w untouched, so
 *     the picture is identical, but no wall, door or block can ever be drawn over the gun. The gun's own parts keep
 *     their depth order. The skin hands cannot carry the alpha marker (their per-pixel tints are forced opaque by the
 *     client), so since 0.37 they carry {@link #markHandColor the hand marker} in the low bits of every skin colour,
 *     read within {@code FIREARMS_NEAR} blocks; an unmarked vertex is NEVER touched (0.36 treated every opaque vertex
 *     within two blocks as the rig, which un-bobbed and depth-compressed blood puddles and ground items next to the
 *     camera: they swayed with the walk and showed through walls). Vertices marked {@link #MARK_WORLD} (the gun in
 *     anyone else's hands) are never compressed.</li>
 * <li>{@link #LINES_VSH} - {@code core/rendertype_lines.vsh}, only for {@code hold.mode: shell}: the block outline of
 *     the trigger envelope around the player would otherwise be drawn across the whole screen, so line vertices nearer
 *     than {@code FIREARMS_HIDE_LINES} blocks are clipped away.</li>
 * <li>{@link #holdBlockFiles}: an invisible model for the zero-collision block the trigger controller shows client
 *     side, and silence for its hit sound (the client plays a block's hit sound every 4 ticks while "mining" it).</li>
 * </ul>
 */
final class CoreShaders {
    private CoreShaders() { }

    /** Tint alpha 254: a first-person rig vertex. Written as the {@code dye} tint default of rig part models. */
    static final int MARK_RIG = 0xFEFFFFFF;
    /** Tint alpha 253: a gun drawn in the world (another player's hands, the ground, an item frame): never compressed. */
    static final int MARK_WORLD = 0xFDFFFFFF;
    /**
     * The hand marker (0.37). The skin pixels of the rig's hands are tinted per pixel from {@code custom_model_data.colors},
     * whose alpha the client forces opaque, so they cannot carry the alpha marker. Instead the plugin writes every skin
     * colour with its three low bits per channel set to this pattern (R 101, G 010, B 101: at most 7/255 off the real skin
     * colour, invisible) and the shader reads the pattern back from the vertex colour. Together with the 2-block proximity
     * test that leaves a 1 in 512 chance for a tinted vanilla item held right next to the camera - and none at all for
     * plain white vertices (blocks, item frames, decals, untinted items), which is what the 0.36 proximity rule alone
     * caught: blood puddles and ground items within two blocks were depth-compressed and un-bobbed with the gun.
     */
    static final int HAND_BITS_R = 5, HAND_BITS_G = 2, HAND_BITS_B = 5;

    /** A skin colour with the hand marker written into its low bits (see {@link #HAND_BITS_R}). */
    static int markHandColor(int rgb) {
        int r = ((rgb >> 16) & 0xF8) | HAND_BITS_R, g = ((rgb >> 8) & 0xF8) | HAND_BITS_G, b = (rgb & 0xF8) | HAND_BITS_B;
        return (r << 16) | (g << 8) | b;
    }
    /** Does this colour carry the hand marker? (What the shader tests, bit for bit.) */
    static boolean isHandMarked(int rgb) {
        return ((rgb >> 16) & 7) == HAND_BITS_R && ((rgb >> 8) & 7) == HAND_BITS_G && (rgb & 7) == HAND_BITS_B;
    }

    static final String ITEM_VSH = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        // Firearms (viewmodel depth partition + view-bob removal for the first-person display rig). Vanilla 26.3 core/item.vsh
        // with one change: vertices of the rig (tint alpha 254/255, or the hand marker in the colour's low bits) get their
        // clip-space depth compressed into the front slice of the depth buffer and the client's view bobbing removed;
        // everything else - blocks, decals, items on the ground, other players' guns - is drawn exactly as vanilla draws it.

        #include <minecraft:light.glsl>
        #include <minecraft:fog.glsl>
        #include <minecraft:dynamictransforms.glsl>
        #include <minecraft:projection.glsl>
        #include <minecraft:sample_lightmap.glsl>

        layout(location = 0) in vec3 Position;
        layout(location = 1) in vec4 Color;
        layout(location = 2) in vec2 UV0;
        layout(location = 3) in ivec2 UV1;
        layout(location = 4) in ivec2 UV2;
        #ifdef GLINT_SPECIAL
        layout(location = 5) in vec2 UV3;
        #endif
        layout(location = 6) in vec3 Normal;

        #ifndef OIT_ALPHA_ONLY
        uniform sampler2D Sampler1;
        uniform sampler2D Sampler2;

        layout(location = 0) out float sphericalVertexDistance;
        layout(location = 1) out float cylindricalVertexDistance;
        #endif
        layout(location = 2) out vec4 vertexColor;
        #ifndef OIT_ALPHA_ONLY
        layout(location = 3) out vec4 lightMapColor;
        layout(location = 4) out vec4 overlayColor;
        #endif

        layout(location = 5) out vec2 texCoord0;
        #ifdef GLINT
        layout(location = 6) out vec2 texCoordGlint;
        #endif

        // --- Firearms -------------------------------------------------------------------------------------------------------
        // FIREARMS_DEPTH_SLICE: share of the depth range the rig is squeezed into (front 5 %). A vertex is the rig ONLY when it
        // carries a marker: tint alpha 254/255 (every rig part model's dye tint default), or - for the skin hands, whose
        // per-pixel tints the client forces opaque - the hand pattern in the three low bits of each colour channel
        // (R ..101, G ..010, B ..101), and then only within FIREARMS_NEAR blocks of the camera. Nothing else is ever touched:
        // no distance rule, so blood decals, ground items and blocks next to the camera stay exactly where vanilla draws them.
        // Vertices marked 253/255 (the gun in another player's hands) are never compressed either.
        const float FIREARMS_DEPTH_SLICE = 0.05;
        const float FIREARMS_NEAR = 2.0;
        const float FIREARMS_MARK_RIG = 254.0 / 255.0;
        const float FIREARMS_MARK_WORLD = 253.0 / 255.0;
        const int FIREARMS_HAND_R = 5;
        const int FIREARMS_HAND_G = 2;
        const int FIREARMS_HAND_B = 5;

        // The hand marker: the colour's low bits, read back exactly (the vertex colour is the tint int the plugin wrote, as
        // k / 255 - rounding recovers k).
        bool firearms_hand_marked(vec4 c) {
            if (c.a < 0.999) return false;
            ivec3 k = ivec3(c.rgb * 255.0 + 0.5);
            return (k.r & 7) == FIREARMS_HAND_R && (k.g & 7) == FIREARMS_HAND_G && (k.b & 7) == FIREARMS_HAND_B;
        }

        // The 26.3 client folds the view bobbing into the PROJECTION matrix (GameRenderer.renderLevel: bobHurt and bobView on a
        // pose stack, multiplied into the projection), so ProjMat = P0 * B with B = T(tx, ty, 0) * Rz(roll) * Rx(pitch) and P0
        // the plain perspective. The last row of ProjMat is -(third row of Rz*Rx) = -(0, sin pitch, cos pitch), the first two
        // rows carry sx*(cos roll, -sin roll cos pitch, ..., tx) and sy*(sin roll, cos roll cos pitch, ..., ty); that is enough
        // to rebuild B and return P0 = ProjMat * B^-1. A camera tilted by damage or nausea does not have this shape (the first
        // element of the last row is then non-zero) and is left alone - the gun then follows the camera like everything else.
        mat4 firearms_unbobbed_projection(mat4 P) {
            float sinPitch = -P[1][3];
            float cosPitch = -P[2][3];
            if (abs(P[0][3]) > 1e-5 || cosPitch < 0.5) return P;
            float a = P[0][0];
            float b = -P[1][0] / cosPitch;
            float sx = length(vec2(a, b));
            float c = P[0][1];
            float d = P[1][1] / cosPitch;
            float sy = length(vec2(c, d));
            if (sx < 1e-6 || sy < 1e-6) return P;
            float cosRoll = a / sx;
            float sinRoll = b / sx;
            float tx = P[3][0] / sx;
            float ty = P[3][1] / sy;
            if (abs(tx) < 1e-7 && abs(ty) < 1e-7 && abs(sinRoll) < 1e-7 && abs(sinPitch) < 1e-7) return P;   // no bobbing
            mat3 Rz = mat3(cosRoll, sinRoll, 0.0,  -sinRoll, cosRoll, 0.0,  0.0, 0.0, 1.0);
            mat3 Rx = mat3(1.0, 0.0, 0.0,  0.0, cosPitch, sinPitch,  0.0, -sinPitch, cosPitch);
            mat3 Rt = transpose(Rz * Rx);
            mat4 Binv = mat4(Rt);
            Binv[3] = vec4(-(Rt * vec3(tx, ty, 0.0)), 1.0);
            return P * Binv;
        }

        // Normalised-device depth of the near plane for this projection: the client uses GL_ZERO_TO_ONE clip control where the
        // driver has it (near = 0) and the classic -1..1 range elsewhere; a reversed projection would put the near plane at 1.
        // zNear is always 0.05 in Minecraft, so the third column's translation tells them apart (-0.05 vs -0.1).
        float firearms_near_ndc(mat4 P) {
            float t = P[3][2];
            if (t > 0.0) return 1.0;
            return t < -0.075 ? -1.0 : 0.0;
        }
        // ---------------------------------------------------------------------------------------------------------------------

        void main() {
            vec4 viewPos = ModelViewMat * vec4(Position, 1.0);
            bool rig = abs(Color.a - FIREARMS_MARK_RIG) < 0.002;
            bool world = abs(Color.a - FIREARMS_MARK_WORLD) < 0.002;
            bool hand = !rig && !world && length(Position) < FIREARMS_NEAR && firearms_hand_marked(Color);
            if (hand) rig = true;
            if (rig) {
                vec4 clip = firearms_unbobbed_projection(ProjMat) * viewPos;
                float nearNdc = firearms_near_ndc(ProjMat);
                clip.z = mix(nearNdc * clip.w, clip.z, FIREARMS_DEPTH_SLICE);
                gl_Position = clip;
            } else {
                gl_Position = ProjMat * viewPos;
            }

            #ifndef OIT_ALPHA_ONLY
            sphericalVertexDistance = fog_spherical_distance(Position);
            cylindricalVertexDistance = fog_cylindrical_distance(Position);
            #endif
            vec4 color = (rig || world) ? vec4(Color.rgb, 1.0) : Color;   // the marker alphas are not opacity
            vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, color);
            #ifndef OIT_ALPHA_ONLY
            lightMapColor = sample_lightmap(Sampler2, UV2);
            overlayColor = texelFetch(Sampler1, UV1, 0);
            #endif

            texCoord0 = UV0;
            #ifdef GLINT
            #ifdef GLINT_SPECIAL
            texCoordGlint = (TextureMat * vec4(UV3, 0.0, 1.0)).xy;
            #else
            texCoordGlint = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
            #endif
            #endif
        }
        """;

    static final String LINES_VSH = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        // Firearms: vanilla 26.3 core/rendertype_lines.vsh with one change - line vertices nearer than FIREARMS_HIDE_LINES blocks
        // to the camera are clipped away. Only written into the pack for hold.mode: shell, whose zero-collision envelope around
        // the player would otherwise draw its block outline across the whole screen.

        #include <minecraft:fog.glsl>
        #include <minecraft:globals.glsl>
        #include <minecraft:dynamictransforms.glsl>
        #include <minecraft:projection.glsl>

        layout(location = 0) in vec3 Position;
        layout(location = 1) in vec4 Color;
        layout(location = 2) in vec3 Normal;
        layout(location = 3) in float LineWidth;

        layout(location = 0) out float sphericalVertexDistance;
        layout(location = 1) out float cylindricalVertexDistance;
        layout(location = 2) out vec4 vertexColor;

        const float FIREARMS_HIDE_LINES = 2.6;

        const float VIEW_SHRINK = 1.0 - (1.0 / 256.0);
        const mat4 VIEW_SCALE = mat4(
            VIEW_SHRINK, 0.0, 0.0, 0.0,
            0.0, VIEW_SHRINK, 0.0, 0.0,
            0.0, 0.0, VIEW_SHRINK, 0.0,
            0.0, 0.0, 0.0, 1.0
        );

        void main() {
            vec4 linePosStart = ProjMat * VIEW_SCALE * ModelViewMat * vec4(Position, 1.0);
            vec4 linePosEnd = ProjMat * VIEW_SCALE * ModelViewMat * vec4(Position + Normal, 1.0);

            vec3 ndc1 = linePosStart.xyz / linePosStart.w;
            vec3 ndc2 = linePosEnd.xyz / linePosEnd.w;

            vec2 lineScreenDirection = normalize((ndc2.xy - ndc1.xy) * ScreenSize);
            vec2 lineOffset = vec2(-lineScreenDirection.y, lineScreenDirection.x) * LineWidth / ScreenSize;

            if (lineOffset.x < 0.0) {
                lineOffset *= -1.0;
            }

            if (gl_VertexIndex % 2 == 0) {
                gl_Position = vec4((ndc1 + vec3(lineOffset, 0.0)) * linePosStart.w, linePosStart.w);
            } else {
                gl_Position = vec4((ndc1 - vec3(lineOffset, 0.0)) * linePosStart.w, linePosStart.w);
            }

            if (length(Position) < FIREARMS_HIDE_LINES && length(Position + Normal) < FIREARMS_HIDE_LINES) {
                gl_Position = vec4(0.0, 0.0, 2.0, 1.0);
            }

            sphericalVertexDistance = fog_spherical_distance(Position);
            cylindricalVertexDistance = fog_cylindrical_distance(Position);
            vertexColor = Color;
        }
        """;

    /** Where the client reads the item vertex shader from (26.3: one shader for every item model; the per-render-type files of
     *  older versions, rendertype_item_entity_translucent_cull and friends, no longer exist). */
    static final String ITEM_PATH = "assets/minecraft/shaders/core/item.vsh";

    /** The shader files for the pack. */
    static Map<String, byte[]> files(boolean viewmodelShader, boolean hideNearLines) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (viewmodelShader) out.put(ITEM_PATH, ITEM_VSH.getBytes(StandardCharsets.UTF_8));
        if (hideNearLines) out.put("assets/minecraft/shaders/core/rendertype_lines.vsh", LINES_VSH.getBytes(StandardCharsets.UTF_8));
        return out;
    }

    /** Pack files that make the client-side trigger block invisible and silent: an empty block model for every state of
     *  the block and an empty sound list for its hit sound. */
    static Map<String, byte[]> holdBlockFiles(String blockId) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (blockId == null || blockId.isBlank()) return out;
        String id = blockId.startsWith("minecraft:") ? blockId.substring(10) : blockId;
        if (hitSound(id) == null && !id.equals("sculk_vein")) return out;   // only blocks the trigger controller may use
        out.put("assets/minecraft/blockstates/" + id + ".json",
            ("{\"variants\":{\"\":{\"model\":\"firearms:block/nothing\"}}}").getBytes(StandardCharsets.UTF_8));
        out.put("assets/firearms/models/block/nothing.json",
            ("{\"textures\":{\"particle\":\"minecraft:block/" + id + "\"}}").getBytes(StandardCharsets.UTF_8));
        String hit = hitSound(id);
        if (hit != null) out.put("assets/minecraft/sounds.json", ("{\"" + hit + "\":{\"replace\":true,\"sounds\":[]}}").getBytes(StandardCharsets.UTF_8));
        return out;
    }

    /** The hit sound event of the blocks the trigger controller may use (the client plays it every 4 ticks while mining). */
    static String hitSound(String blockId) {
        return switch (blockId) {
            case "sculk_vein" -> "block.sculk_vein.hit";
            case "glow_lichen" -> "block.glow_lichen.hit";
            case "resin_clump" -> "block.resin_clump.hit";
            case "barrier" -> "block.stone.hit";
            default -> null;
        };
    }
}
