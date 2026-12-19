package fi.alavesa.firearms;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The 3x3 helpers the muzzle flash anchoring is built from. */
class FlashAnchorMathTest {
    @Test
    void inverseTimesMatrixIsIdentity() {
        double[][] m = DisplayRig.lin3(DisplayRig.mul(DisplayRig.rotXYZ(new double[]{20, -35, 70}), DisplayRig.scale(2, 2, 2)));
        double[][] inv = DisplayRig.inv3(m);
        assertNotNull(inv);
        double[][] id = DisplayRig.mul3(inv, m);
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) assertEquals(i == j ? 1 : 0, id[i][j], 1e-9);
        assertEquals(8.0, DisplayRig.det3(m), 1e-9, "uniform scale 2: det 8");
    }

    @Test
    void aScaledAwayPartHasNoFrame() {
        assertNull(DisplayRig.inv3(DisplayRig.lin3(DisplayRig.scale(0, 0, 0))), "a part scaled to nothing cannot carry a flash");
        assertNull(DisplayRig.inv3(new double[][]{{1, 0, 0}, {2, 0, 0}, {0, 0, 1}}));
    }

    @Test
    void theAnchorRelationSurvivesAnyMotionOfTheBarrelPart() {
        // the flash sits 3 units ahead of the barrel locator at the shot's start ...
        double[][] Lo0 = DisplayRig.lin3(DisplayRig.rotXYZ(new double[]{0, 0, 0}));
        double[] a0 = {1, 2, 3}, flash0 = {1, 2, 0};   // locator and flash pivot (gun px), forward = -z
        double[] d = DisplayRig.mulV3(DisplayRig.inv3(Lo0), new double[]{flash0[0] - a0[0], flash0[1] - a0[1], flash0[2] - a0[2]});
        // ... then the barrel part recoils and tilts: the flash must stay 3 units ahead along the part's own -z
        double[][] Lo = DisplayRig.lin3(DisplayRig.rotXYZ(new double[]{-12, 7, 0}));
        double[] a = {1.2, 2.5, 3.9};
        double[] off = DisplayRig.mulV3(Lo, d);
        double[] pw = {a[0] + off[0], a[1] + off[1], a[2] + off[2]};
        double dist = Math.sqrt(Math.pow(pw[0] - a[0], 2) + Math.pow(pw[1] - a[1], 2) + Math.pow(pw[2] - a[2], 2));
        assertEquals(3.0, dist, 1e-9, "rigid: the distance from the barrel never changes");
        double[] fwd = DisplayRig.mulV3(Lo, new double[]{0, 0, -1});
        assertEquals(fwd[0] * 3, pw[0] - a[0], 1e-9); assertEquals(fwd[1] * 3, pw[1] - a[1], 1e-9); assertEquals(fwd[2] * 3, pw[2] - a[2], 1e-9);
    }
}
