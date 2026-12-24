package fi.alavesa.firearms;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The puddles of one plane (0.44) and the one invariant that keeps them from ever z-fighting: their bounding
 * rectangles are pairwise disjoint, so no pixel is owned twice. Pure logic (no server), so it is unit-tested.
 *
 * <p>A pixel inside a rectangle goes to its owner. A pixel outside every rectangle but near one grows that puddle - if
 * the grown rectangle (plus every puddle it would swallow, at most {@link #MAX_MERGE_PASSES} rounds) stays within
 * 160 x 160 pixels. Otherwise the old puddle stays locked and the pixel starts a new, disjoint neighbour.</p>
 */
final class PuddlePlane {
    static final int MAX_MERGE_PASSES = 8;

    final List<PixelBloodPuddle> list = new ArrayList<>();

    /** What a deposit did: the puddle that now owns the pixel, whether it is new, and the puddles absorbed (to despawn). */
    record Result(PixelBloodPuddle owner, boolean created, List<PixelBloodPuddle> removed) { }

    PixelBloodPuddle ownerOf(int gpx, int gpy) {
        for (PixelBloodPuddle p : list) if (p.contains(gpx, gpy)) return p;
        return null;
    }

    /** Chebyshev gap between the pixel and a puddle's rectangle (0 = inside). */
    private static int gap(PixelBloodPuddle p, int gpx, int gpy) {
        int dx = Math.max(Math.max(p.minPx - gpx, gpx - p.maxPx), 0), dy = Math.max(Math.max(p.minPy - gpy, gpy - p.maxPy), 0);
        return Math.max(dx, dy);
    }

    private static boolean intersects(PixelBloodPuddle p, int x0, int x1, int y0, int y1) {
        return p.maxPx >= x0 && p.minPx <= x1 && p.maxPy >= y0 && p.minPy <= y1;
    }

    /** Writes density into (gpx, gpy), routing it by the ownership / merge / overflow rules. mergeGap = how close counts as "touching". */
    Result deposit(PixelBloodPuddle.PlaneKey key, int gpx, int gpy, int delta, int mergeGap) {
        PixelBloodPuddle own = ownerOf(gpx, gpy);
        if (own != null) { own.addPixelDensity(gpx, gpy, delta); return new Result(own, false, List.of()); }

        // puddles close enough to take the pixel, nearest first
        List<PixelBloodPuddle> near = new ArrayList<>();
        for (PixelBloodPuddle p : list) if (!p.empty() && gap(p, gpx, gpy) <= Math.max(1, mergeGap)) near.add(p);
        near.sort((a, b) -> Integer.compare(gap(a, gpx, gpy), gap(b, gpx, gpy)));
        for (PixelBloodPuddle cand : near) {
            List<PixelBloodPuddle> group = group(cand, Math.min(cand.minPx, gpx), Math.max(cand.maxPx, gpx), Math.min(cand.minPy, gpy), Math.max(cand.maxPy, gpy));
            if (group == null) continue;
            PixelBloodPuddle target = absorbInto(group);
            if (!target.addPixelDensity(gpx, gpy, delta)) continue;   // cannot happen after group(); kept as a guard
            List<PixelBloodPuddle> removed = new ArrayList<>(group);
            removed.remove(target);
            removed.addAll(mergeTouching(target));
            if (!removed.contains(target)) return new Result(target, false, removed);
            // the merge took the target itself into a neighbour: the pixel's owner is that one, and the target's canvas has to go
            return new Result(ownerOf(gpx, gpy), false, removed);
        }
        // overflow / isolated: a new puddle that starts at this pixel (it lies outside every rectangle, so it is disjoint)
        PixelBloodPuddle fresh = new PixelBloodPuddle(key);
        fresh.addPixelDensity(gpx, gpy, delta);
        list.add(fresh);
        List<PixelBloodPuddle> removed = mergeTouching(fresh);
        PixelBloodPuddle owner = fresh;
        if (removed.contains(fresh)) { owner = ownerOf(gpx, gpy); removed.remove(fresh); }
        return new Result(owner, owner == fresh, removed);
    }

    /**
     * The puddles that have to merge for `seed` to cover the rectangle (the seed plus everything the growing rectangle
     * touches), or null when that is bigger than 160 x 160 or does not settle within MAX_MERGE_PASSES.
     */
    private List<PixelBloodPuddle> group(PixelBloodPuddle seed, int x0, int x1, int y0, int y1) {
        Set<PixelBloodPuddle> g = new LinkedHashSet<>();
        g.add(seed);
        for (int pass = 0; pass <= MAX_MERGE_PASSES; pass++) {
            if (x1 - x0 + 1 > PixelBloodPuddle.MAX || y1 - y0 + 1 > PixelBloodPuddle.MAX) return null;
            boolean grew = false;
            for (PixelBloodPuddle o : list) {
                if (o.empty() || g.contains(o) || !intersects(o, x0, x1, y0, y1)) continue;
                g.add(o);
                x0 = Math.min(x0, o.minPx); x1 = Math.max(x1, o.maxPx); y0 = Math.min(y0, o.minPy); y1 = Math.max(y1, o.maxPy);
                grew = true;
            }
            if (!grew) return new ArrayList<>(g);
        }
        return null;
    }

    /** Merges the whole group into its biggest puddle (the others are removed from the list by the caller via Result). */
    private PixelBloodPuddle absorbInto(List<PixelBloodPuddle> group) {
        PixelBloodPuddle target = group.get(0);
        for (PixelBloodPuddle p : group) if (area(p) > area(target)) target = p;
        for (PixelBloodPuddle p : group) if (p != target) { target.absorb(p); list.remove(p); }
        return target;
    }

    private static long area(PixelBloodPuddle p) { return (long) p.width() * p.height(); }

    /** Cascading merges of `p` with the puddles it touches (1 pixel), up to MAX_MERGE_PASSES; returns the puddles that were absorbed. */
    List<PixelBloodPuddle> mergeTouching(PixelBloodPuddle p) {
        List<PixelBloodPuddle> removed = new ArrayList<>();
        PixelBloodPuddle cur = p;
        for (int pass = 0; pass < MAX_MERGE_PASSES; pass++) {
            PixelBloodPuddle hit = null;
            List<PixelBloodPuddle> grp = null;
            for (PixelBloodPuddle o : list) {
                if (o == cur || o.empty() || cur.empty() || !touching(cur, o)) continue;
                grp = group(cur, Math.min(cur.minPx, o.minPx), Math.max(cur.maxPx, o.maxPx), Math.min(cur.minPy, o.minPy), Math.max(cur.maxPy, o.maxPy));
                if (grp != null) { hit = o; break; }
            }
            if (hit == null) break;
            PixelBloodPuddle target = absorbInto(grp);
            for (PixelBloodPuddle g : grp) if (g != target) removed.add(g);
            cur = target;
        }
        if (cur != p && !removed.contains(p)) removed.add(p);   // p itself was absorbed into a bigger neighbour
        return removed;
    }

    private static boolean touching(PixelBloodPuddle a, PixelBloodPuddle b) {
        return a.maxPx + 1 >= b.minPx && b.maxPx + 1 >= a.minPx && a.maxPy + 1 >= b.minPy && b.maxPy + 1 >= a.minPy;
    }

    /** Checks the invariant: no two rectangles overlap and none exceeds 160 x 160 (used by the tests and /fa blood info). */
    boolean consistent() {
        for (int i = 0; i < list.size(); i++) {
            PixelBloodPuddle a = list.get(i);
            if (a.width() > PixelBloodPuddle.MAX || a.height() > PixelBloodPuddle.MAX) return false;
            for (int j = i + 1; j < list.size(); j++) {
                PixelBloodPuddle b = list.get(j);
                if (!a.empty() && !b.empty() && intersects(b, a.minPx, a.maxPx, a.minPy, a.maxPy)) return false;
            }
        }
        return true;
    }
}
