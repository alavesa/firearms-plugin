package fi.alavesa.firearms;

import java.util.Map;

/**
 * 0.47: the matrices of a hand part while an animation the hands ignore plays - pure maths over a skeleton, so it can be
 * tested without a plugin or a model file. {@code PackGenerator.CompositeModel} runs it for every baked frame (the result
 * goes into poses.bin), the pack therefore holds the finished hand poses and nothing is computed at runtime.
 * <p>
 * Matrices are 4x4 {@code double[row][col]}, translation in column 3, composed parent * child.
 * <ul>
 * <li>{@code STATIC_ATTACHED}: the hand's own bones keep their holding pose, every other bone follows the clip, so the hand
 *     rides whatever carries it (recoil, a turning inspect) but never plays its own keyframes.</li>
 * <li>{@code RECEIVER_LOCKED}: the hand is welded to the receiver in its holding-pose grip:
 *     {@code W_receiver(clip,t) * inverse(W_receiver(holding)) * W_hand(holding)}.</li>
 * <li>{@code STATIC}: the hand stays exactly at its holding-pose world matrix.</li>
 * </ul>
 * {@link #blend} eases between the plain holding pose and the ignored pose at the ends of a clip (slerp for the rotation,
 * lerp for position and scale), so entering or leaving an ignored animation never snaps.
 */
final class HandPoseMath {
    private HandPoseMath() { }

    /** A skeleton: bones of any type; {@code null} is the root. */
    interface Skeleton<B> {
        B parent(B bone);
        /** the bone's own matrix; {@code animated == false} = the holding pose (what "static" gives) */
        double[][] local(B bone, boolean animated);
        boolean underHand(B bone);
    }

    static <B> double[][] world(Skeleton<B> s, B bone, boolean animated, Map<B, double[][]> cache) {
        if (bone == null) return identity();
        double[][] w = cache.get(bone);
        if (w != null) return w;
        w = mul(world(s, s.parent(bone), animated, cache), s.local(bone, animated));
        cache.put(bone, w);
        return w;
    }

    /** STATIC_ATTACHED: hand bones (and what hangs under them) hold the holding pose, everything else plays the clip. */
    static <B> double[][] attachedWorld(Skeleton<B> s, B bone, Map<B, double[][]> cache) {
        if (bone == null) return identity();
        double[][] w = cache.get(bone);
        if (w != null) return w;
        w = mul(attachedWorld(s, s.parent(bone), cache), s.local(bone, !s.underHand(bone)));
        cache.put(bone, w);
        return w;
    }

    /** The world matrix of a hand part's bone while an ignored clip plays at one instant. */
    static <B> double[][] ignoredWorld(Skeleton<B> s, HandAnimationPolicy.Mode mode, B bone, B receiver,
                                       Map<B, double[][]> animCache, Map<B, double[][]> staticCache, Map<B, double[][]> attachedCache) {
        switch (mode) {
            case STATIC: return world(s, bone, false, staticCache);
            case RECEIVER_LOCKED: {
                if (receiver == null) return attachedWorld(s, bone, attachedCache);
                double[][] rc = world(s, receiver, true, animCache), rs = world(s, receiver, false, staticCache);
                return mul(mul(rc, invertAffine(rs)), world(s, bone, false, staticCache));
            }
            default: return attachedWorld(s, bone, attachedCache);
        }
    }

    /** Smooth 0..1 ramp used at both ends of a clip: 0 at the very start/end, 1 once {@code blendSeconds} have passed. */
    static double edgeWeight(double t, double length, double blendSeconds) {
        if (blendSeconds <= 1e-9 || length <= 1e-9) return 1;
        double a = Math.min(1, Math.max(0, t / blendSeconds)), b = Math.min(1, Math.max(0, (length - t) / blendSeconds));
        double x = Math.min(a, b);
        return x * x * (3 - 2 * x);
    }

    // ------------------------------------------------------------------ blending

    /** {@code a} at alpha 0, {@code b} at alpha 1; rotation by slerp, translation and scale by lerp. Falls back to a plain lerp for a degenerate (scaled-away) matrix. */
    static double[][] blend(double[][] a, double[][] b, double alpha) {
        if (alpha <= 0) return a;
        if (alpha >= 1) return b;
        Decomposed da = decompose(a), db = decompose(b);
        if (da == null || db == null) {
            double[][] out = new double[4][4];
            for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) out[i][j] = a[i][j] + (b[i][j] - a[i][j]) * alpha;
            return out;
        }
        double[] q = slerp(da.q, db.q, alpha), t = new double[3], sc = new double[3];
        for (int i = 0; i < 3; i++) { t[i] = da.t[i] + (db.t[i] - da.t[i]) * alpha; sc[i] = da.s[i] + (db.s[i] - da.s[i]) * alpha; }
        return compose(q, sc, t);
    }

    private record Decomposed(double[] q, double[] s, double[] t) { }

    private static Decomposed decompose(double[][] m) {
        double[] s = new double[3];
        for (int j = 0; j < 3; j++) s[j] = Math.sqrt(m[0][j] * m[0][j] + m[1][j] * m[1][j] + m[2][j] * m[2][j]);
        if (s[0] < 1e-6 || s[1] < 1e-6 || s[2] < 1e-6) return null;
        double det = m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
        if (det < 0) s[0] = -s[0];   // a mirrored matrix: the reflection is carried by the x scale
        double[][] r = new double[3][3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) r[i][j] = m[i][j] / s[j];
        double tr = r[0][0] + r[1][1] + r[2][2], x, y, z, w;
        if (tr > 0) { double k = Math.sqrt(tr + 1) * 2; w = k / 4; x = (r[2][1] - r[1][2]) / k; y = (r[0][2] - r[2][0]) / k; z = (r[1][0] - r[0][1]) / k; }
        else if (r[0][0] > r[1][1] && r[0][0] > r[2][2]) { double k = Math.sqrt(1 + r[0][0] - r[1][1] - r[2][2]) * 2; w = (r[2][1] - r[1][2]) / k; x = k / 4; y = (r[0][1] + r[1][0]) / k; z = (r[0][2] + r[2][0]) / k; }
        else if (r[1][1] > r[2][2]) { double k = Math.sqrt(1 + r[1][1] - r[0][0] - r[2][2]) * 2; w = (r[0][2] - r[2][0]) / k; x = (r[0][1] + r[1][0]) / k; y = k / 4; z = (r[1][2] + r[2][1]) / k; }
        else { double k = Math.sqrt(1 + r[2][2] - r[0][0] - r[1][1]) * 2; w = (r[1][0] - r[0][1]) / k; x = (r[0][2] + r[2][0]) / k; y = (r[1][2] + r[2][1]) / k; z = k / 4; }
        double n = Math.sqrt(x * x + y * y + z * z + w * w);
        return new Decomposed(new double[]{x / n, y / n, z / n, w / n}, s, new double[]{m[0][3], m[1][3], m[2][3]});
    }

    private static double[][] compose(double[] q, double[] s, double[] t) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        double[][] r = {
            {1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)},
            {2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)},
            {2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)}};
        double[][] m = identity();
        for (int i = 0; i < 3; i++) { for (int j = 0; j < 3; j++) m[i][j] = r[i][j] * s[j]; m[i][3] = t[i]; }
        return m;
    }

    private static double[] slerp(double[] a, double[] b, double t) {
        double dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3];
        double[] bb = b.clone();
        if (dot < 0) { dot = -dot; for (int i = 0; i < 4; i++) bb[i] = -bb[i]; }   // the short way round
        double ka, kb;
        if (dot > 0.9995) { ka = 1 - t; kb = t; }
        else { double th = Math.acos(dot), sin = Math.sin(th); ka = Math.sin((1 - t) * th) / sin; kb = Math.sin(t * th) / sin; }
        double[] o = new double[4];
        for (int i = 0; i < 4; i++) o[i] = a[i] * ka + bb[i] * kb;
        double n = Math.sqrt(o[0] * o[0] + o[1] * o[1] + o[2] * o[2] + o[3] * o[3]);
        for (int i = 0; i < 4; i++) o[i] /= n;
        return o;
    }

    // ------------------------------------------------------------------ small matrix kit

    static double[][] identity() { return new double[][]{{1, 0, 0, 0}, {0, 1, 0, 0}, {0, 0, 1, 0}, {0, 0, 0, 1}}; }

    static double[][] mul(double[][] a, double[][] b) {
        double[][] o = new double[4][4];
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) { double v = 0; for (int k = 0; k < 4; k++) v += a[i][k] * b[k][j]; o[i][j] = v; }
        return o;
    }

    /** Inverse of an affine matrix (3x3 block + translation). A singular block (a part scaled to 0) returns the identity. */
    static double[][] invertAffine(double[][] m) {
        double a = m[0][0], b = m[0][1], c = m[0][2], d = m[1][0], e = m[1][1], f = m[1][2], g = m[2][0], h = m[2][1], i = m[2][2];
        double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        if (Math.abs(det) < 1e-12) return identity();
        double[][] r = new double[3][3];
        r[0][0] = (e * i - f * h) / det; r[0][1] = (c * h - b * i) / det; r[0][2] = (b * f - c * e) / det;
        r[1][0] = (f * g - d * i) / det; r[1][1] = (a * i - c * g) / det; r[1][2] = (c * d - a * f) / det;
        r[2][0] = (d * h - e * g) / det; r[2][1] = (b * g - a * h) / det; r[2][2] = (a * e - b * d) / det;
        double[][] o = identity();
        for (int y = 0; y < 3; y++) { for (int x = 0; x < 3; x++) o[y][x] = r[y][x]; o[y][3] = -(r[y][0] * m[0][3] + r[y][1] * m[1][3] + r[y][2] * m[2][3]); }
        return o;
    }
}
