package fi.alavesa.firearms;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** A cube is an element only when an element holds its rotation exactly; every other rotation keeps its full matrix. */
class CubeMathTest {
    @Test
    void onlyExactElementRotationsAreElements() {
        assertArrayEquals(new double[]{0, 0}, CubeMath.plainAxisAngle(CubeMath.rot3(new double[]{0, 0, 0})));
        assertArrayEquals(new double[]{1, -22.5}, CubeMath.plainAxisAngle(CubeMath.rot3(new double[]{0, -22.5, 0})));
        assertArrayEquals(new double[]{0, 45}, CubeMath.plainAxisAngle(CubeMath.rot3(new double[]{45, 0, 0})));
        for (double[] free : new double[][]{{90, 0, 0}, {0, 0, 30}, {22.5, 22.5, 0}, {7, 0, 0}, {0, 22.6, 0}, {90, 22.5, 0}})
            assertNull(CubeMath.plainAxisAngle(CubeMath.rot3(free)), "[" + free[0] + ", " + free[1] + ", " + free[2] + "] must keep its exact matrix");
    }

    @Test
    void eulerAnglesRoundTrip() {
        for (double[] r : new double[][]{{18, 0, -30}, {90, 22.5, 0}, {-77, 41, 163}, {5, -12, 3}}) {
            double[][] a = CubeMath.rot3(r), b = CubeMath.rot3(CubeMath.euler3(CubeMath.rot3(r)));
            for (int i = 0; i < 3; i++) assertArrayEquals(a[i], b[i], 1e-9);
        }
    }

    @Test
    void shiftForPivotPutsACubeWhereItsOwnRotationWould() {
        double[] rot = {18, 0, -30};
        double[] origin = {3, 9, -4}, pivot = {-2, 7, 1};
        double[] sh = CubeMath.shiftForPivot(rot, origin, pivot);
        double[][] R = CubeMath.rot3(rot);
        double[] corner = {4.5, 10, -2};
        // truth: rotate the corner about the cube's own origin
        double[] d = {corner[0] - origin[0], corner[1] - origin[1], corner[2] - origin[2]};
        double[] truth = new double[3];
        for (int i = 0; i < 3; i++) truth[i] = R[i][0]*d[0] + R[i][1]*d[1] + R[i][2]*d[2] + origin[i];
        // emitted: the shifted corner rotated about the part pivot
        double[] u = {corner[0] + sh[0] - pivot[0], corner[1] + sh[1] - pivot[1], corner[2] + sh[2] - pivot[2]};
        double[] got = new double[3];
        for (int i = 0; i < 3; i++) got[i] = R[i][0]*u[0] + R[i][1]*u[1] + R[i][2]*u[2] + pivot[i];
        assertArrayEquals(truth, got, 1e-9);
        assertArrayEquals(new double[]{0, 0, 0}, CubeMath.shiftForPivot(rot, origin, origin), 1e-12);
    }
}
