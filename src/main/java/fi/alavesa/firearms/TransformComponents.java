package fi.alavesa.firearms;

import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * A rig part's 4x4 (row-major, rotation x scale in the 3x3) split into the components a display entity carries -
 * translation, left rotation, scale, right rotation (identity) - BY US, consistently from frame to frame (0.40).
 * <p>
 * Why: {@code Transformation(Matrix4f)} (what the server built from our matrix until 0.39) runs an SVD decomposition
 * that splits the rotation into a LEFT and a RIGHT part around the scale. For the same physical pose the split can come
 * out differently from one tick to the next (the axes of a non-uniform scale permute, a left/right pair swaps), and the
 * client interpolates the four components separately: between two such frames a part wheels round on its own on the
 * way - the "parts spinning during animations" of the team's report. Every part matrix of ours is a rotation times a
 * per-axis scale in the part's own frame (columns orthogonal), so the split is unambiguous: rotation = the normalised
 * columns, scale = their lengths (x negative for a mirrored part), right rotation = identity. A sheared matrix (a
 * non-uniform bone scale under a rotated child) cannot be written that way; {@link #sheared} says so and the caller
 * falls back to the matrix path for that part.
 */
final class TransformComponents {
    private TransformComponents() { }

    record Parts(Vector3f translation, Quaternionf rotation, Vector3f scale, boolean sheared, boolean degenerate) { }

    static Parts of(double[][] m) {
        Vector3f t = new Vector3f((float) m[0][3], (float) m[1][3], (float) m[2][3]);
        double[] len = new double[3];
        for (int c = 0; c < 3; c++) len[c] = Math.sqrt(m[0][c] * m[0][c] + m[1][c] * m[1][c] + m[2][c] * m[2][c]);
        boolean degenerate = len[0] < 1e-7 || len[1] < 1e-7 || len[2] < 1e-7;
        if (degenerate) return new Parts(t, new Quaternionf(), new Vector3f((float) len[0], (float) len[1], (float) len[2]), false, true);
        double[][] n = new double[3][3];
        for (int c = 0; c < 3; c++) for (int r = 0; r < 3; r++) n[r][c] = m[r][c] / len[c];
        // orthogonality of the normalised columns: a rotation has none of these dots
        double d01 = n[0][0]*n[0][1] + n[1][0]*n[1][1] + n[2][0]*n[2][1];
        double d02 = n[0][0]*n[0][2] + n[1][0]*n[1][2] + n[2][0]*n[2][2];
        double d12 = n[0][1]*n[0][2] + n[1][1]*n[1][2] + n[2][1]*n[2][2];
        boolean sheared = Math.abs(d01) > 2e-3 || Math.abs(d02) > 2e-3 || Math.abs(d12) > 2e-3;
        // a mirrored part (negative determinant): the mirror goes into the x scale, the rest is a proper rotation
        double det = n[0][0] * (n[1][1] * n[2][2] - n[1][2] * n[2][1]) - n[0][1] * (n[1][0] * n[2][2] - n[1][2] * n[2][0]) + n[0][2] * (n[1][0] * n[2][1] - n[1][1] * n[2][0]);
        if (det < 0) { for (int r = 0; r < 3; r++) n[r][0] = -n[r][0]; len[0] = -len[0]; }
        Matrix3f R = new Matrix3f(
            (float) n[0][0], (float) n[1][0], (float) n[2][0],   // column 0
            (float) n[0][1], (float) n[1][1], (float) n[2][1],
            (float) n[0][2], (float) n[1][2], (float) n[2][2]);
        Quaternionf q = new Quaternionf().setFromUnnormalized(R).normalize();
        return new Parts(t, q, new Vector3f((float) len[0], (float) len[1], (float) len[2]), sheared, false);
    }

    /** The matrix the components describe (for tests and the fallback): T(t) R S. */
    static double[][] compose(Parts p) {
        org.joml.Matrix4f m = new org.joml.Matrix4f().translate(p.translation()).rotate(p.rotation()).scale(p.scale());
        double[][] r = new double[4][4];
        for (int row = 0; row < 4; row++) for (int col = 0; col < 4; col++) r[row][col] = m.get(col, row);
        return r;
    }
}
