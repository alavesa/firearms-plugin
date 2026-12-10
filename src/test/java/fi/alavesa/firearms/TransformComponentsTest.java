package fi.alavesa.firearms;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 0.41: the rig's own split of a part matrix into translation / rotation / scale - what the client interpolates. */
class TransformComponentsTest {
    private static double[][] trs(double[] t, double[] rotDeg, double[] s) {
        return DisplayRig.mul(DisplayRig.mul(DisplayRig.translate(t[0], t[1], t[2]), DisplayRig.rotXYZ(rotDeg)), DisplayRig.scale(s[0], s[1], s[2]));
    }

    @Test
    void rotationTimesScaleRoundTripsExactly() {
        double[][] m = trs(new double[]{0.3, -0.5, -0.7}, new double[]{20, -135, 77}, new double[]{0.5, 2.0, 1.25});
        TransformComponents.Parts p = TransformComponents.of(m);
        assertFalse(p.sheared()); assertFalse(p.degenerate());
        assertEquals(0.5, p.scale().x, 1e-5); assertEquals(2.0, p.scale().y, 1e-5); assertEquals(1.25, p.scale().z, 1e-5);
        double[][] back = TransformComponents.compose(p);
        for (int r = 0; r < 4; r++) for (int c = 0; c < 4; c++) assertEquals(m[r][c], back[r][c], 1e-4, "m[" + r + "][" + c + "]");
    }

    @Test
    void aMirroredPartKeepsAProperRotationAndANegativeXScale() {
        double[][] m = trs(new double[]{0, 0, 0}, new double[]{0, 30, 0}, new double[]{-1, 1, 1});
        TransformComponents.Parts p = TransformComponents.of(m);
        assertTrue(p.scale().x < 0, "the mirror lives in the scale");
        assertTrue(p.rotation().lengthSquared() > 0.999);
        double[][] back = TransformComponents.compose(p);
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) assertEquals(m[r][c], back[r][c], 1e-4);
    }

    @Test
    void neighbouringFramesAcross180DegreesStayClose() {
        // the rifle's right hand: -179 degrees one tick, -189 (= 171) the next. The quaternions must differ by the small step,
        // not by a full turn (the dot of the two is near 1 or near -1 - either way the client's slerp takes the short way)
        TransformComponents.Parts a = TransformComponents.of(trs(new double[]{0, 0, 0}, new double[]{0, 0, -179}, new double[]{1, 1, 1}));
        TransformComponents.Parts b = TransformComponents.of(trs(new double[]{0, 0, 0}, new double[]{0, 0, -189}, new double[]{1, 1, 1}));
        double dot = Math.abs(a.rotation().dot(b.rotation()));
        assertTrue(dot > Math.cos(Math.toRadians(10) / 2) - 1e-6, "10 degrees apart: |dot| = " + dot);
    }

    @Test
    void shearIsDetectedAndZeroScaleIsDegenerate() {
        double[][] m = trs(new double[]{0, 0, 0}, new double[]{0, 0, 0}, new double[]{1, 1, 1});
        m[0][1] = 0.4;   // a shear term
        assertTrue(TransformComponents.of(m).sheared());
        double[][] z = DisplayRig.zeroScale(trs(new double[]{1, 2, 3}, new double[]{10, 20, 30}, new double[]{1, 1, 1}));
        TransformComponents.Parts p = TransformComponents.of(z);
        assertTrue(p.degenerate());
        assertEquals(1, p.translation().x, 1e-9); assertEquals(3, p.translation().z, 1e-9);
        assertEquals(0, p.scale().x, 1e-9);
    }
}
