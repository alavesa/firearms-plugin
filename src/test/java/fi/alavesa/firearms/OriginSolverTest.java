package fi.alavesa.firearms;

import org.bukkit.Location;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The view-space to world maths of the barrel / port solver and the rig's camera-frame helpers (0.37). */
class OriginSolverTest {

    @Test
    void viewSpaceGoesIntoTheWorldAlongTheCamera() {
        Location eye = new Location(null, 10, 65, 10);
        Vector fwd = new Vector(0, 0, 1);                       // looking south (+Z)
        // view space: +X right, +Y up, +Z toward the camera. Looking south, the camera's right is west (-X).
        Location p = WeaponBallisticsOriginSolver.toWorld(eye, fwd, 0.5, -0.25, -1.0, 0);
        assertEquals(10 - 0.5, p.getX(), 1e-9, "right of a south-facing camera is -X");
        assertEquals(65 - 0.25, p.getY(), 1e-9);
        assertEquals(10 + 1.0, p.getZ(), 1e-9, "-Z in view space is ahead");
        Vector d = WeaponBallisticsOriginSolver.toWorldDirection(fwd, 0, 0, -1);
        assertEquals(0, d.getX(), 1e-9); assertEquals(1, d.getZ(), 1e-9);
        // the crouch glide lifts the camera (the point rides with the camera, not with the pose's eye)
        Location g = WeaponBallisticsOriginSolver.toWorld(eye, fwd, 0, 0, 0, 0.2);
        assertEquals(65.2, g.getY(), 1e-9);
        // looking east (+X): right is south (+Z)
        Location q = WeaponBallisticsOriginSolver.toWorld(eye, new Vector(1, 0, 0), 1, 0, 0, 0);
        assertEquals(11, q.getZ(), 1e-9); assertEquals(10, q.getX(), 1e-9);
    }

    @Test
    void lookingStraightDownStillHasARight() {
        Vector right = WeaponBallisticsOriginSolver.right(new Vector(0, -1, 0));
        assertEquals(1, right.length(), 1e-9);
        Vector d = WeaponBallisticsOriginSolver.toWorldDirection(new Vector(0, -1, 0), 0, 0, -1);
        assertEquals(-1, d.getY(), 1e-9);
    }

    @Test
    void theGlideIsAWorldUpOffsetInTheCameraFrame() {
        // level camera: the camera 0.3 above the rig origin = the parts move up by 0.3 in the frame
        double[][] level = DisplayRig.upInCamera(0, -0.3);
        assertEquals(0, level[0][0], 1e-12); assertEquals(-0.3, level[1][0], 1e-12); assertEquals(0, level[2][0], 1e-12);
        // looking 90 degrees down: world up is the camera's forward
        double[][] down = DisplayRig.upInCamera(90, 1.0);
        assertEquals(0, down[1][0], 1e-9); assertEquals(1, Math.abs(down[2][0]), 1e-9);
        // the client's camera glide: half the remaining distance per tick, so 0.35 blocks is under 1 mm after 9 ticks
        double cam = 1.62, target = 1.27;
        int ticks = 0;
        while (Math.abs(cam - target) >= 5e-4) { cam += (target - cam) * 0.5; ticks++; }
        assertTrue(ticks >= 8 && ticks <= 10, "the glide lasts about nine ticks: " + ticks);
    }
}
