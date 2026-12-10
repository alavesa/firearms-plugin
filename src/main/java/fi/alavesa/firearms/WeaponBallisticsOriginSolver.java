package fi.alavesa.firearms;

import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.joml.Vector3f;

/**
 * Where a shot really leaves the gun and where the brass really pops out: the weapon .bbmodel's {@code barrel} and
 * {@code shell_eject} locators, carried through the first-person rig's live transform chain and into the world (0.37).
 * <pre>
 *   P_world = P_camera + R_view * ( layer(sway, cant, lead, sprint) * hand(aimT) * M_part(frame) * P_locator )
 * </pre>
 * {@code M_part} is the owning bone's matrix of the pose on screen this tick (models/poses.bin, the same numbers the rig
 * sends the client), {@code hand} the hip-to-sights chain and {@code layer} the animator's layers - exactly what
 * {@link DisplayRig} multiplies for the part entities, so the point IS the barrel the player sees, mid-reload, mid-sway,
 * crouched or on the sights ({@link DisplayRig#locator}). {@code R_view} turns the view frame (+X right, +Y up, -Z ahead)
 * into the world along the camera; the camera's crouch glide (the eye the client is still lerping) is included.
 * <p>
 * Without a rig or a locator the 0.36 numbers stand in: guns.yml {@code muzzle:} / {@code eject:} (right, up, forward
 * from the eye), still carried by the rig's pose when there is one ({@link DisplayRig#muzzle}).
 * <p>
 * The barrel origin is guarded ({@link Ballistics#muzzleGuard}): a barrel poking into a block is pulled back along the
 * eye-to-barrel line to just in front of the first block face, so a player flush against a thin wall never fires
 * through it from the far side. {@link Origin#clipped} says when that happened.
 */
public final class WeaponBallisticsOriginSolver {
    /** Which reference point of the weapon. 0.38 adds the four attachment mounts of the weapon .bbmodel (locator_barrel,
     *  locator_grip, locator_sight, locator_stock) and ATTACH, the snap point of an attachment's own .bbmodel. New values
     *  are appended: poses.bin stores the ordinal. */
    public enum Role {
        BARREL, SHELL_EJECT, MOUNT_BARREL, MOUNT_GRIP, MOUNT_SIGHT, MOUNT_STOCK, ATTACH,
        /** 0.40: locator_side (rail: flashlight / laser) and locator_magazine (the AMMO_CONVERSION kit's magazine / receiver). */
        MOUNT_SIDE, MOUNT_MAGAZINE;
        public boolean mount() { return this == MOUNT_BARREL || this == MOUNT_GRIP || this == MOUNT_SIGHT || this == MOUNT_STOCK || this == MOUNT_SIDE || this == MOUNT_MAGAZINE; }
        /** The attachment slot name of a mount role (barrel / grip / sight / stock / side / ammo_conversion), or null. */
        public String slot() {
            if (!mount()) return null;
            return this == MOUNT_MAGAZINE ? "ammo_conversion" : name().substring(6).toLowerCase(java.util.Locale.ROOT);
        }
        public static Role mountOf(String slot) {
            if (slot == null) return null;
            return switch (slot.toLowerCase(java.util.Locale.ROOT)) {
                case "barrel", "muzzle" -> MOUNT_BARREL;
                case "grip", "underbarrel" -> MOUNT_GRIP;
                case "sight", "optic", "scope" -> MOUNT_SIGHT;
                case "stock" -> MOUNT_STOCK;
                case "side", "rail", "laser", "flashlight" -> MOUNT_SIDE;
                case "ammo_conversion", "ammo-conversion", "caliber", "magazine", "mag", "conversion" -> MOUNT_MAGAZINE;
                default -> null;
            };
        }
    }

    /** A resolved point: where, which way it points (unit), whether it came from a .bbmodel locator, and whether the wall
     *  guard moved it. */
    public record Origin(Location point, Vector direction, boolean fromLocator, boolean clipped) { }

    private final FirearmsPlugin plugin;

    public WeaponBallisticsOriginSolver(FirearmsPlugin plugin) { this.plugin = plugin; }

    /** The barrel: the muzzle point in the world (wall-guarded) and the barrel's live forward. */
    public Origin barrel(Player p, GunType gun) {
        Location eye = p.getEyeLocation();
        Vector fwd = eye.getDirection();
        float[] live = plugin.rig() != null ? plugin.rig().locator(p, Role.BARREL) : null;
        Location point; Vector dir;
        if (live != null) {
            point = toWorld(eye, fwd, live[0], live[1], live[2], plugin.rig().cameraGlide(p));
            dir = toWorldDirection(fwd, live[3], live[4], live[5]);
        } else {
            double[] m = gun.muzzle() == null ? new double[]{0.35, -0.22, 0.7} : gun.muzzle();
            if (plugin.rig() != null) m = plugin.rig().muzzle(p, m);
            point = toWorld(eye, fwd, m[0], m[1], -m[2], plugin.rig() != null ? plugin.rig().cameraGlide(p) : 0);
            dir = fwd.clone();
        }
        Location guarded = Ballistics.muzzleGuard(eye, point);
        boolean clipped = guarded.distanceSquared(point) > 1e-8;
        return new Origin(guarded, dir, live != null, clipped);
    }

    /** 0.40: the beam origin of a rail flashlight (the SIDE attachment's {@code beam_origin} locator through the live rig), or null. */
    public Origin sideBeam(Player p) {
        Location eye = p.getEyeLocation();
        Vector fwd = eye.getDirection();
        float[] live = plugin.rig() != null ? plugin.rig().locator(p, Role.MOUNT_SIDE) : null;
        if (live == null) return null;
        Location point = toWorld(eye, fwd, live[0], live[1], live[2], plugin.rig().cameraGlide(p));
        return new Origin(Ballistics.muzzleGuard(eye, point), toWorldDirection(fwd, live[3], live[4], live[5]), true, false);
    }

    /** The ejection port: where the casing appears and the direction it is thrown (the locator's right-upward normal). */
    public Origin shellEject(Player p, GunType gun) {
        Location eye = p.getEyeLocation();
        Vector fwd = eye.getDirection();
        float[] live = plugin.rig() != null ? plugin.rig().locator(p, Role.SHELL_EJECT) : null;
        if (live != null) {
            Location point = toWorld(eye, fwd, live[0], live[1], live[2], plugin.rig().cameraGlide(p));
            Vector dir = toWorldDirection(fwd, live[3], live[4], live[5]);
            // the port must be in the open: a casing spawned inside a block would be stuck in it
            Location safe = inOpenAir(eye, point);
            return new Origin(safe, dir, true, safe != point);
        }
        double[] e = gun.eject() == null ? new double[]{0.25, -0.15, 0.4} : gun.eject();
        if (plugin.rig() != null) e = plugin.rig().muzzle(p, e);
        Location point = toWorld(eye, fwd, e[0], e[1], -e[2], plugin.rig() != null ? plugin.rig().cameraGlide(p) : 0);
        Vector right = right(fwd), up = right.clone().crossProduct(fwd).normalize();
        Vector dir = right.multiply(1.0).add(up.multiply(0.8)).add(fwd.clone().multiply(-0.2)).normalize();
        Location safe = inOpenAir(eye, point);
        return new Origin(safe, dir, false, safe != point);
    }

    // ------------------------------------------------------------------ the maths (pure, unit tested)

    /** The camera's right in the world for a forward vector (world up as the reference; straight up / down falls back to +X). */
    static Vector right(Vector fwd) {
        Vector right = fwd.clone().crossProduct(new Vector(0, 1, 0));
        if (right.lengthSquared() < 1e-6) right = new Vector(1, 0, 0);
        return right.normalize();
    }

    /** A view-space point (+X right, +Y up, +Z toward the camera, blocks) into the world at the camera: eye + glide up. */
    static Location toWorld(Location eye, Vector fwd, double vx, double vy, double vz, double cameraGlide) {
        Vector f = fwd.clone().normalize();
        Vector right = right(f), up = right.clone().crossProduct(f).normalize();
        return eye.clone().add(0, cameraGlide, 0).add(right.multiply(vx)).add(up.multiply(vy)).add(f.multiply(-vz));
    }

    /** A view-space direction into the world (unit). */
    static Vector toWorldDirection(Vector fwd, double vx, double vy, double vz) {
        Vector f = fwd.clone().normalize();
        Vector right = right(f), up = right.clone().crossProduct(f).normalize();
        Vector d = right.multiply(vx).add(up.multiply(vy)).add(f.multiply(-vz));
        return d.lengthSquared() < 1e-12 ? f : d.normalize();
    }

    /** A point inside a block is pulled back toward the eye to the first open spot on the line. */
    static Location inOpenAir(Location eye, Location point) {
        World w = eye.getWorld();
        if (w == null || point.getBlock().getType().isAir() || !point.getBlock().getType().isSolid()) return point;
        Vector to = point.toVector().subtract(eye.toVector());
        double len = to.length();
        if (len < 1e-6) return point;
        RayTraceResult hit = w.rayTraceBlocks(eye, to.clone().normalize(), len, FluidCollisionMode.NEVER, true);
        if (hit == null) return point;
        double d = Math.max(0.05, hit.getHitPosition().distance(eye.toVector()) - 0.08);
        return eye.clone().add(to.normalize().multiply(d));
    }

    /** Helper for callers holding joml vectors. */
    static Vector toBukkit(Vector3f v) { return new Vector(v.x, v.y, v.z); }
}
