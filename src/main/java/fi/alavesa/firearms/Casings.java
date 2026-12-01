package fi.alavesa.firearms;

import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.util.BoundingBox;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** Ejected shell casings: an ItemDisplay per shot thrown out of the ejection port at a random angle, tumbling
 *  in the air (interpolated rotation), falling with gravity, landing and lying there for a while. */
public final class Casings {

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final List<Shell> shells = new ArrayList<>();

    private static final class Shell {
        ItemDisplay d; Location pos; Vector vel; Vector spinAxis; float spin, angle; int age; boolean landed; int landedAt;
    }

    public Casings(FirearmsPlugin plugin, Registry registry) { this.plugin = plugin; this.registry = registry; }

    /**
     * One shell out of the ejection port. Since 0.37 the port is the weapon .bbmodel's {@code shell_eject} locator carried
     * through the rig's live pose ({@link WeaponBallisticsOriginSolver#shellEject}) and the shell is thrown along the
     * locator's right-upward normal; guns.yml {@code eject:} (right, up, forward from the eye) stands in without one.
     * The casing model is the brass compiled out of the weapon .bbmodel when it has some ({@link Registry#casingModel}).
     */
    public void eject(Player p, GunType gun, Vector dir) {
        if (!plugin.getConfig().getBoolean("casings.enabled", true)) return;
        var r = ThreadLocalRandom.current();
        Location eye = p.getEyeLocation();
        Vector fwd = dir.clone().normalize();
        Vector right = fwd.clone().crossProduct(new Vector(0, 1, 0));
        if (right.lengthSquared() < 1e-6) right = new Vector(1, 0, 0);
        right.normalize();
        Vector up = right.clone().crossProduct(fwd).normalize();
        WeaponBallisticsOriginSolver.Origin port = plugin.origins() != null ? plugin.origins().shellEject(p, gun) : null;
        Location at;
        Vector vel;
        if (port != null) {
            at = port.point();
            // along the port's own normal, with the scatter real brass has
            Vector n = port.direction().clone().normalize();
            double speed = plugin.getConfig().getDouble("casings.speed", 0.16) * (0.85 + r.nextDouble() * 0.3);
            vel = n.multiply(speed).add(new Vector((r.nextDouble() - 0.5) * 0.04, r.nextDouble() * 0.02, (r.nextDouble() - 0.5) * 0.04));
        } else {
            double[] e = gun.eject() == null ? new double[]{0.25, -0.15, 0.4} : gun.eject();
            at = eye.clone().add(right.clone().multiply(e[0])).add(up.clone().multiply(e[1])).add(fwd.clone().multiply(e[2]));
            if (!at.getBlock().getType().isAir()) at = eye.clone();
            // random ejection: mostly to the right, a bit up and back, with scatter
            vel = right.clone().multiply(0.10 + r.nextDouble() * 0.08)
                .add(up.clone().multiply(0.12 + r.nextDouble() * 0.08))
                .add(fwd.clone().multiply(-0.04 + r.nextDouble() * 0.06))
                .add(new Vector((r.nextDouble() - 0.5) * 0.04, 0, (r.nextDouble() - 0.5) * 0.04));
        }
        float scale = (float) plugin.getConfig().getDouble("casings.scale", 0.35);
        Shell s = new Shell();
        s.pos = at; s.vel = vel;
        s.spinAxis = new Vector(r.nextDouble() - 0.5, r.nextDouble() - 0.5, r.nextDouble() - 0.5).normalize();
        s.spin = (float) Math.toRadians(25 + r.nextDouble() * 40);
        s.angle = (float) (r.nextDouble() * Math.PI * 2);
        s.d = at.getWorld().spawn(at, ItemDisplay.class, d -> {
            d.setItemStack(registry.buildCasing(registry.casingModel(gun)));
            d.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
            d.setPersistent(false);
            d.setTeleportDuration(1);
            d.setInterpolationDuration(1);
            d.setInterpolationDelay(0);
            // no brightness override: a casing is lit by the block it lands in, like any item (dark in the dark)
            d.setTransformation(new Transformation(new Vector3f(), rot(s.spinAxis, s.angle), new Vector3f(scale, scale, scale), new Quaternionf()));
            d.addScoreboardTag("firearms_casing");
        });
        shells.add(s);
        int max = plugin.getConfig().getInt("casings.max", 300);
        while (shells.size() > max) { Shell old = shells.remove(0); if (old.d.isValid()) old.d.remove(); }
    }

    private static Quaternionf rot(Vector axis, float angle) {
        return new Quaternionf().rotationAxis(angle, (float) axis.getX(), (float) axis.getY(), (float) axis.getZ());
    }

    /** World-space collision boxes of the blocks the shell is in now and will be in next (plus the one below). */
    private static List<BoundingBox> collisionBoxes(Location a, Location b) {
        List<BoundingBox> out = new ArrayList<>();
        java.util.Set<Block> blocks = new java.util.LinkedHashSet<>();
        blocks.add(a.getBlock()); blocks.add(b.getBlock()); blocks.add(b.getBlock().getRelative(org.bukkit.block.BlockFace.DOWN));
        for (Block blk : blocks) {
            if (blk.getType().isAir()) continue;
            try {
                for (BoundingBox box : blk.getCollisionShape().getBoundingBoxes())
                    out.add(box.clone().shift(blk.getX(), blk.getY(), blk.getZ()));
            } catch (Exception ignored) { }
        }
        return out;
    }

    /** The top of the first box the shell lands on moving from `from` to `to`: the box whose top it crosses
     *  downwards (or already sits inside) while being above it horizontally. NaN = still in the air. */
    static double landingY(List<BoundingBox> boxes, Vector from, Vector to) {
        double best = Double.NaN;
        for (BoundingBox box : boxes) {
            boolean overNow = to.getX() >= box.getMinX() && to.getX() <= box.getMaxX() && to.getZ() >= box.getMinZ() && to.getZ() <= box.getMaxZ();
            boolean overBefore = from.getX() >= box.getMinX() && from.getX() <= box.getMaxX() && from.getZ() >= box.getMinZ() && from.getZ() <= box.getMaxZ();
            if (!overNow && !overBefore) continue;
            double top = box.getMaxY();
            boolean crossed = from.getY() >= top - 1e-6 && to.getY() <= top;
            boolean inside = to.getY() >= box.getMinY() && to.getY() <= top && overNow;
            if (crossed || inside) if (Double.isNaN(best) || top > best) best = top;
        }
        return best;
    }

    public void tick() {
        int keep = plugin.getConfig().getInt("casings.seconds", 8) * 20;
        float scale = (float) plugin.getConfig().getDouble("casings.scale", 0.35);
        for (Iterator<Shell> it = shells.iterator(); it.hasNext(); ) {
            Shell s = it.next();
            s.age++;
            if (!s.d.isValid() || (s.landed && s.age - s.landedAt > keep) || s.age > keep + 100) { if (s.d.isValid()) s.d.remove(); it.remove(); continue; }
            if (s.landed) continue;
            s.vel.setY(s.vel.getY() - 0.045);
            s.vel.multiply(0.98);
            Location next = s.pos.clone().add(s.vel);
            if (!next.isChunkLoaded()) { s.d.remove(); it.remove(); continue; }
            // landing = the first COLLISION BOX the shell falls onto (slab, stair, carpet, snow layer, fence ...),
            // never the block's full cube: plants and other shapeless blocks are fallen through
            double surface = landingY(collisionBoxes(s.pos, next), s.pos.toVector(), next.toVector());
            if (!Double.isNaN(surface)) {
                // landed: sit on top of the surface it hit, stop tumbling, play a tiny tink
                Location rest = next.clone();
                rest.setY(surface + 0.03);
                s.landed = true; s.landedAt = s.age;
                s.d.setTransformation(new Transformation(new Vector3f(), new Quaternionf().rotationX((float) Math.toRadians(90)).mul(new Quaternionf().rotationY(s.angle)), new Vector3f(scale, scale, scale), new Quaternionf()));
                s.d.teleport(rest);
                rest.getWorld().playSound(rest, "minecraft:block.chain.fall", 0.25f, 1.9f + ThreadLocalRandom.current().nextFloat() * 0.3f);
                continue;
            }
            s.pos = next;
            s.angle += s.spin;
            s.d.setInterpolationDelay(0);
            s.d.setTransformation(new Transformation(new Vector3f(), rot(s.spinAxis, s.angle), new Vector3f(scale, scale, scale), new Quaternionf()));
            s.d.teleport(next);
        }
    }

    public void clearAll() {
        for (Shell s : shells) if (s.d.isValid()) s.d.remove();
        shells.clear();
        for (var w : plugin.getServer().getWorlds())
            for (var e : w.getEntitiesByClass(ItemDisplay.class))
                if (e.getScoreboardTags().contains("firearms_casing")) e.remove();
    }
}
