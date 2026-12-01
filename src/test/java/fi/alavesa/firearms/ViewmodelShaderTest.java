package fi.alavesa.firearms;

import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The viewmodel core shader: the view-bob recovery it does from the projection matrix, replayed here in Java on the
 * exact matrices the 26.3 client builds, and (when glslang is on the PATH or at GLSLANG) the real compile of both shader
 * sources under every define set the client uses.
 */
class ViewmodelShaderTest {

    /** The client's bobView (GameRenderer.bobView, 26.3) as a matrix: translate, roll about Z, pitch about X. */
    static Matrix4f bob(float walkDist, float bobAmount) {
        float g = -walkDist, gp = (float) (g * Math.PI);
        float tx = (float) (Math.sin(gp) * bobAmount * 0.5), ty = (float) -Math.abs(Math.cos(gp) * bobAmount);
        float rz = (float) Math.toRadians(Math.sin(gp) * bobAmount * 3.0), rx = (float) Math.toRadians(Math.abs(Math.cos(gp - 0.2) * bobAmount) * 5.0);
        return new Matrix4f().translate(tx, ty, 0).rotateZ(rz).rotateX(rx);
    }

    /** A Java port of firearms_unbobbed_projection() in CoreShaders.ITEM_VSH (P[c][r] = column c, row r = joml get(c, r)). */
    static Matrix4f unbobbed(Matrix4f P) {
        float sinPitch = -P.get(1, 3), cosPitch = -P.get(2, 3);
        if (Math.abs(P.get(0, 3)) > 1e-5 || cosPitch < 0.5) return new Matrix4f(P);
        float a = P.get(0, 0), b = -P.get(1, 0) / cosPitch;
        float sx = (float) Math.hypot(a, b);
        float c = P.get(0, 1), d = P.get(1, 1) / cosPitch;
        float sy = (float) Math.hypot(c, d);
        if (sx < 1e-6 || sy < 1e-6) return new Matrix4f(P);
        float cosRoll = a / sx, sinRoll = b / sx;
        float tx = P.get(3, 0) / sx, ty = P.get(3, 1) / sy;
        if (Math.abs(tx) < 1e-7 && Math.abs(ty) < 1e-7 && Math.abs(sinRoll) < 1e-7 && Math.abs(sinPitch) < 1e-7) return new Matrix4f(P);
        Matrix4f Rz = new Matrix4f(cosRoll, sinRoll, 0, 0, -sinRoll, cosRoll, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1);
        Matrix4f Rx = new Matrix4f(1, 0, 0, 0, 0, cosPitch, sinPitch, 0, 0, -sinPitch, cosPitch, 0, 0, 0, 0, 1);
        Matrix4f R = new Matrix4f(Rz).mul(Rx);
        Matrix4f Rt = new Matrix4f(R).transpose();
        Matrix4f Binv = new Matrix4f(Rt);
        org.joml.Vector3f t = Rt.transformDirection(new org.joml.Vector3f(tx, ty, 0)).negate();
        Binv.setColumn(3, new Vector4f(t, 1));
        return new Matrix4f(P).mul(Binv);
    }

    static Matrix4f perspective(boolean zeroToOne) { return new Matrix4f().setPerspective((float) Math.toRadians(70), 16f / 9f, 0.05f, 1024f, zeroToOne); }

    @Test
    void theBobIsRecoveredExactlyFromTheProjectionMatrix() {
        Random rnd = new Random(42);
        for (boolean zeroToOne : new boolean[]{false, true}) for (int i = 0; i < 200; i++) {
            Matrix4f P0 = perspective(zeroToOne);
            Matrix4f B = bob(rnd.nextFloat() * 50, rnd.nextFloat() * 0.1f);          // walkDist, bob (<= 0.1 on the client)
            Matrix4f P = new Matrix4f(P0).mul(B);                                        // what the client hands the shader
            Matrix4f back = unbobbed(P);
            assertTrue(back.equals(P0, 1e-4f), "zeroToOne=" + zeroToOne + " i=" + i + "\n" + back + "\nvs\n" + P0);
            // and a vertex projected with the recovered matrix lands where the un-bobbed camera would put it
            Vector4f v = new Vector4f(0.4f, -0.3f, -0.9f, 1);
            Vector4f want = P0.transform(new Vector4f(v)), got = back.transform(new Vector4f(v));
            assertEquals(want.x / want.w, got.x / got.w, 1e-4);
            assertEquals(want.y / want.w, got.y / got.w, 1e-4);
        }
    }

    @Test
    void noBobLeavesTheProjectionAloneAndAHurtTiltIsNotTouched() {
        Matrix4f P0 = perspective(true);
        assertTrue(unbobbed(P0).equals(P0, 1e-7f), "a plain perspective (View Bobbing off / standing still) is unchanged");
        // bobHurt: a Y rotation sandwich - the first element of the last row becomes non-zero, the shader leaves it alone
        Matrix4f hurt = new Matrix4f(P0).rotateY((float) Math.toRadians(-37)).rotateZ((float) Math.toRadians(-8)).rotateY((float) Math.toRadians(37));
        assertTrue(Math.abs(hurt.get(0, 3)) > 1e-5);
        assertTrue(unbobbed(hurt).equals(hurt, 1e-7f));
    }

    @Test
    void theDepthSliceKeepsOrderAndStaysInFrontForBothDepthConventions() {
        for (boolean zeroToOne : new boolean[]{false, true}) {
            Matrix4f P = perspective(zeroToOne);
            float nearNdc = P.get(3, 2) > 0 ? 1 : P.get(3, 2) < -0.075f ? -1 : 0;   // firearms_near_ndc()
            assertEquals(zeroToOne ? 0 : -1, nearNdc, "zNear 0.05: the third column's translation tells the conventions apart");
            float prev = Float.NEGATIVE_INFINITY;
            for (float dist : new float[]{0.3f, 0.6f, 1.0f, 1.9f, 3.0f}) {
                Vector4f clip = P.transform(new Vector4f(0, 0, -dist, 1));
                float z = nearNdc * clip.w + (clip.z - nearNdc * clip.w) * 0.05f;   // mix(nearNdc * w, z, 0.05)
                float ndc = z / clip.w;
                assertTrue(ndc > prev, "depth order within the rig is kept");
                prev = ndc;
                // the slice: within the front 5 % of the range [near, far] = [nearNdc, 1]
                float far = 1, span = far - nearNdc;
                assertTrue(ndc >= nearNdc - 1e-6 && ndc <= nearNdc + 0.05f * span + 1e-6, "zeroToOne=" + zeroToOne + " dist " + dist + " ndc " + ndc);
            }
            // a wall at 0.4 blocks, un-compressed, is BEHIND a rig vertex at 1.9 blocks compressed
            Vector4f wall = P.transform(new Vector4f(0, 0, -0.4f, 1)), rig = P.transform(new Vector4f(0, 0, -1.9f, 1));
            float wallNdc = wall.z / wall.w, rigNdc = (nearNdc * rig.w + (rig.z - nearNdc * rig.w) * 0.05f) / rig.w;
            assertTrue(rigNdc < wallNdc, "the gun wins the depth test against a wall at the face");
        }
    }

    @Test
    void theMarkersAreWhatThePackWrites() {
        assertEquals(254, (CoreShaders.MARK_RIG >>> 24));
        assertEquals(253, (CoreShaders.MARK_WORLD >>> 24));
        assertEquals(0xFFFFFF, CoreShaders.MARK_RIG & 0xFFFFFF, "white: the marker never tints the texture");
        assertTrue(CoreShaders.ITEM_VSH.contains("254.0 / 255.0") && CoreShaders.ITEM_VSH.contains("253.0 / 255.0"));
        // 0.37: strict gating - no vertex is the rig without a marker; the hands carry theirs in the colour's low bits
        assertFalse(CoreShaders.ITEM_VSH.contains("Color.a > 0.999 && length(Position) < FIREARMS_NEAR) rig = true"), "the 0.36 proximity rule is gone");
        assertTrue(CoreShaders.ITEM_VSH.contains("firearms_hand_marked(Color)"));
        assertTrue(CoreShaders.ITEM_VSH.contains("const int FIREARMS_HAND_R = " + CoreShaders.HAND_BITS_R + ";") && CoreShaders.ITEM_VSH.contains("const int FIREARMS_HAND_G = " + CoreShaders.HAND_BITS_G + ";") && CoreShaders.ITEM_VSH.contains("const int FIREARMS_HAND_B = " + CoreShaders.HAND_BITS_B + ";"), "the shader tests the same bits the plugin writes");
        // the unmarked path is the vanilla projection, verbatim
        assertTrue(CoreShaders.ITEM_VSH.contains("} else {\n        gl_Position = ProjMat * viewPos;"), "the unmarked path is the vanilla projection");
        assertFalse(CoreShaders.ITEM_VSH.contains("gl_VertexID"), "SPIR-V: gl_VertexIndex only");
        assertTrue(CoreShaders.LINES_VSH.contains("gl_VertexIndex"));
        assertEquals(2, CoreShaders.files(true, true).size());
        assertEquals(1, CoreShaders.files(true, false).size());
        assertEquals(3, CoreShaders.holdBlockFiles("sculk_vein").size());
        assertTrue(new String(CoreShaders.holdBlockFiles("minecraft:sculk_vein").get("assets/minecraft/blockstates/sculk_vein.json")).contains("firearms:block/nothing"));
        assertTrue(new String(CoreShaders.holdBlockFiles("sculk_vein").get("assets/minecraft/sounds.json")).contains("block.sculk_vein.hit"));
        assertEquals(0, CoreShaders.holdBlockFiles("stick").size());
    }

    @Test
    void theHandMarkerIsInvisibleAndUnambiguous() {
        java.util.Random rnd = new java.util.Random(7);
        for (int i = 0; i < 2000; i++) {
            int rgb = rnd.nextInt(1 << 24);
            int m = CoreShaders.markHandColor(rgb);
            assertTrue(CoreShaders.isHandMarked(m), Integer.toHexString(rgb));
            for (int shift : new int[]{16, 8, 0}) assertTrue(Math.abs(((m >> shift) & 255) - ((rgb >> shift) & 255)) <= 7, "at most 7/255 off the skin colour");
            // what the shader does: the colour as k/255 floats, back to ints by rounding
            int r = (int) (((m >> 16) & 255) / 255.0f * 255.0f + 0.5f), g = (int) (((m >> 8) & 255) / 255.0f * 255.0f + 0.5f), b = (int) ((m & 255) / 255.0f * 255.0f + 0.5f);
            assertTrue((r & 7) == CoreShaders.HAND_BITS_R && (g & 7) == CoreShaders.HAND_BITS_G && (b & 7) == CoreShaders.HAND_BITS_B);
        }
        assertFalse(CoreShaders.isHandMarked(0xFFFFFF), "white (untinted items, blocks, decals) is never a hand");
        assertFalse(CoreShaders.isHandMarked(0x000000));
        assertFalse(CoreShaders.isHandMarked(0xC58C5E), "the plain skin-tone fallback is only a hand once marked");
        assertTrue(CoreShaders.isHandMarked(CoreShaders.markHandColor(0xC58C5E)));
        int hits = 0;
        for (int rgb = 0; rgb < (1 << 24); rgb += 977) if (CoreShaders.isHandMarked(rgb)) hits++;
        assertTrue(hits < (1 << 24) / 977 / 400, "about 1 in 512 arbitrary colours carries the pattern by chance: " + hits);
    }

    /** Compiles both shaders with glslang the way the 26.3 client does (SPIR-V, every define set), when glslang is available. */
    @Test
    void theShadersCompileWithGlslangWhenAvailable() throws Exception {
        String bin = System.getenv("GLSLANG");
        if (bin == null || bin.isBlank()) for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) { File f = new File(dir, "glslang"); if (f.canExecute()) { bin = f.getPath(); break; } }
        File includes = System.getenv("MC_SHADER_INCLUDES") == null ? null : new File(System.getenv("MC_SHADER_INCLUDES"));
        if (bin == null || includes == null || !includes.isDirectory()) { System.out.println("glslang / MC_SHADER_INCLUDES not set: compile check skipped"); return; }
        Path tmp = Files.createTempDirectory("firearms-shaders");
        String[][] defines = {{}, {"-DGLINT"}, {"-DGLINT", "-DGLINT_SPECIAL"}, {"-DOIT", "-DOIT_ALPHA_ONLY"}, {"-DOIT", "-DOIT_ACCUMULATE"}, {"-DALPHA_CUTOUT=0.1"}};
        for (String[] src : new String[][]{{"item.vert", CoreShaders.ITEM_VSH}, {"lines.vert", CoreShaders.LINES_VSH}}) {
            Path f = tmp.resolve(src[0]);
            Files.writeString(f, inline(src[1], includes));
            for (String[] d : defines) {
                List<String> cmd = new ArrayList<>(List.of(bin, "-V", "--target-env", "vulkan1.0", "--auto-map-bindings", "--auto-map-locations", "-l", "-S", "vert"));
                cmd.addAll(List.of(d));
                cmd.addAll(List.of(f.toString(), "-o", tmp.resolve("out.spv").toString()));
                Process pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                String out = new String(pr.getInputStream().readAllBytes());
                assertEquals(0, pr.waitFor(), src[0] + " " + String.join(" ", d) + ":\n" + out);
            }
        }
    }

    /** The client's #include <minecraft:x.glsl> inlined from a directory of the vanilla include files. */
    static String inline(String src, File includes) throws Exception {
        StringBuilder out = new StringBuilder();
        for (String line : src.split("\n")) {
            var m = java.util.regex.Pattern.compile("\\s*#include\\s*<minecraft:([^>]+)>").matcher(line);
            if (m.matches()) out.append(inline(Files.readString(new File(includes, m.group(1)).toPath()), includes)).append('\n');
            else out.append(line).append('\n');
        }
        return out.toString();
    }
}
