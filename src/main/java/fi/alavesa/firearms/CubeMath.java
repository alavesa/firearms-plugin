package fi.alavesa.firearms;

/**
 * How a Blockbench cube rotation is drawn (0.45). A cube that is not turned, or turned about one axis by 22.5 or 45 degrees, is written
 * as an ordinary model element. Every OTHER rotation - any angle, any mix of axes - goes, exact, into the matrix of a display part
 * ({@link #shiftForPivot}): nothing is ever rounded to a step or reduced to one axis. (Up to 0.44 a second path split a rotation into 90
 * degree turns and one 22.5 degree step; it is gone.)
 */
public final class CubeMath {
    private CubeMath() { }

    /** {axis, angle} when the 3x3 rotation R is exactly one axis at 0, +-22.5 or +-45 degrees (what a Java element
     *  can hold as it is), else null. */
    public static double[] plainAxisAngle(double[][] R) {
        for (int axis = 0; axis < 3; axis++) for (double ang : new double[]{0, 22.5, -22.5, 45, -45}) {
            double[] deg = {0, 0, 0}; deg[axis] = ang;
            double[][] C = rot3(deg);
            boolean same = true;
            for (int i = 0; i < 3 && same; i++) for (int j = 0; j < 3; j++) if (Math.abs(C[i][j] - R[i][j]) > 1e-6) { same = false; break; }
            if (same) return new double[]{axis, ang};
        }
        return null;
    }

    /** A cube rotated by R about its own origin o, drawn inside a part that rotates by the same R about pivot P:
     *  the cube's box has to be written shifted by (R^-1 - I)(o - P), so that R(u - P) + P == R(v - o) + o for
     *  every corner v (u = v + shift). Zero when the cube's origin IS the pivot. */
    public static double[] shiftForPivot(double[] rotationDeg, double[] origin, double[] pivot) {
        double[][] R = rot3(rotationDeg);
        double[] d = { origin[0] - pivot[0], origin[1] - pivot[1], origin[2] - pivot[2] };
        // R^-1 = R^T for a rotation
        double[] rd = { R[0][0]*d[0]+R[1][0]*d[1]+R[2][0]*d[2], R[0][1]*d[0]+R[1][1]*d[1]+R[2][1]*d[2], R[0][2]*d[0]+R[1][2]*d[1]+R[2][2]*d[2] };
        return new double[]{ rd[0] - d[0], rd[1] - d[1], rd[2] - d[2] };
    }

    // ---- matrices (3x3, row-major; rotations ZYX like Blockbench)
    public static double[][] rot3(double[] deg) {
        double x = Math.toRadians(deg[0]), y = Math.toRadians(deg[1]), z = Math.toRadians(deg[2]);
        double[][] rx = {{1,0,0},{0,Math.cos(x),-Math.sin(x)},{0,Math.sin(x),Math.cos(x)}};
        double[][] ry = {{Math.cos(y),0,Math.sin(y)},{0,1,0},{-Math.sin(y),0,Math.cos(y)}};
        double[][] rz = {{Math.cos(z),-Math.sin(z),0},{Math.sin(z),Math.cos(z),0},{0,0,1}};
        return mul3(mul3(rz, ry), rx);
    }
    public static double[][] mul3(double[][] a, double[][] b) {
        double[][] r = new double[3][3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { double x = 0; for (int k = 0; k < 3; k++) x += a[i][k] * b[k][j]; r[i][j] = x; }
        return r;
    }
    /** ZYX Euler angles (degrees) of a rotation matrix. */
    public static double[] euler3(double[][] m) {
        double y = Math.asin(Math.max(-1, Math.min(1, -m[2][0])));
        double x = Math.atan2(m[2][1], m[2][2]);
        double z = Math.atan2(m[1][0], m[0][0]);
        return new double[]{ Math.toDegrees(x), Math.toDegrees(y), Math.toDegrees(z) };
    }
}
