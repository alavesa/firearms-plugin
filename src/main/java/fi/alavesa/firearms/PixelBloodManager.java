package fi.alavesa.firearms;

import fi.alavesa.firearms.PixelBloodPuddle.Basis;
import fi.alavesa.firearms.PixelBloodPuddle.PlaneKey;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Display;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;

/**
 * Live pixel blood (0.44). Every puddle is one axis-aligned TextDisplay drawn with the pack font firearms:blood_pixel
 * (see {@link BloodPixelFontPackBuilder}): pixels are added, darkened, merged and erased at runtime, the pack never reloads.
 *
 * <p>Geometry: a plane is (world, face, signed distance n along the face normal). On it a pixel is the integer cell
 * (gpx, gpy) = floor(16 * u), floor(16 * v) with u / v from {@link Basis}. The display sits at the bottom-centre of the
 * tight pixel rectangle, 0.003 blocks outward, at uniform scale 0.25 (10 font units * 0.025 * 0.25 = 1/16 block), so
 * every pixel stays on its exact world texel whatever the rectangle does.</p>
 *
 * <p>Loop safety: every raycast is at most {@link #MAX_STEPS} segments, every merge at most
 * {@link PuddlePlane#MAX_MERGE_PASSES} passes, a settling wave a handful of waves, erosion one pass per puddle per step.</p>
 */
public final class PixelBloodManager implements Listener {
    static final int MAX_STEPS = 24;
    private static final double GRAVITY = 0.035, DRAG = 0.98, PX = PixelBloodPuddle.PIXEL;
    private static final String TAG = "firearms_blood";

    private final FirearmsPlugin plugin;
    private final Map<PlaneKey, PuddlePlane> planes = new HashMap<>();
    private final List<PixelBloodPuddle> all = new ArrayList<>();
    private final Set<PixelBloodPuddle> dirtyQueue = new LinkedHashSet<>();
    private final List<Front> fronts = new ArrayList<>();
    private BukkitTask task;
    private long now;
    private int burstsThisTick;

    public PixelBloodManager(FirearmsPlugin plugin) { this.plugin = plugin; }

    public void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    /** onDisable: cancel the task, despawn every canvas, forget everything. */
    public void shutdown() {
        if (task != null) { task.cancel(); task = null; }
        bleedUntil.clear();
        clearAll();
    }

    // ---- config -------------------------------------------------------------------------------------------------

    public boolean enabled() { return plugin.getConfig().getBoolean("blood.enabled", true); }
    private double lifetimeTicks() { return Math.max(1, plugin.getConfig().getDouble("blood-lifetime-seconds", 300)) * 20; }
    private int maxEntities() { return Math.max(1, plugin.getConfig().getInt("max-active-blood-entities", 200)); }
    private boolean gradual() { return plugin.getConfig().getBoolean("gradual-fade-enabled", true); }
    private int mergeGap() { return plugin.getConfig().getInt("blood.merge-gap-pixels", 12); }
    private double surfaceOffset() { return plugin.getConfig().getDouble("blood.surface-offset", PixelBloodPuddle.OFFSET); }
    private int[] range(String path, int a, int b) {
        List<Integer> l = plugin.getConfig().getIntegerList("blood." + path);
        return l.size() >= 2 ? new int[]{Math.min(l.get(0), l.get(1)), Math.max(l.get(0), l.get(1))} : new int[]{a, b};
    }

    // ---- public API (other plugins' wounds, /fa blood) ------------------------------------------------------------

    public int decalCount() { return all.size(); }
    public int count() { return all.size(); }

    // ---- bleeding players (0.44: re-added on the pixel engine) -------------------------------------------------------

    private final Map<UUID, Long> bleedUntil = new HashMap<>();   // who is bleeding, until which blood tick

    /** A shot player keeps dripping for `ticks`: small droplets under their feet every blood.bleed-interval-ticks. */
    public void startBleeding(UUID who, int ticks) { if (enabled()) bleedUntil.merge(who, now + Math.max(1, ticks), Math::max); }
    public void stopBleeding(UUID who) { bleedUntil.remove(who); }
    public boolean isBleeding(UUID who) { Long t = bleedUntil.get(who); return t != null && t > now; }

    private void tickBleeding() {
        if (bleedUntil.isEmpty() || !enabled()) return;
        if (now % Math.max(1, plugin.getConfig().getInt("blood.bleed-interval-ticks", 10)) != 0) return;
        for (Iterator<Map.Entry<UUID, Long>> it = bleedUntil.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            Player p = plugin.getServer().getPlayer(e.getKey());
            if (e.getValue() <= now || p == null || !p.isOnline() || p.isDead()) { it.remove(); continue; }
            Location at = p.getLocation().add(0, 0.3, 0);
            splash(p.getWorld(), at, new Vector(0, -1, 0), plugin.getConfig().getDouble("blood.floor-range", 3.0), 0.3);
        }
    }

    /** A bullet hit `target` at `wound`, travelling along `dir`: the exit jet + the micro splatter. */
    public void bleed(LivingEntity target, Location wound, Vector dir) {
        if (wound == null || wound.getWorld() == null) return;
        burst(wound.getWorld(), wound.toVector(), dir, 1.0);
    }

    /** A splash of blood from `from` along `dir`: the first surface within `range` blocks gets the burst. */
    public boolean splash(World w, Location from, Vector dir, double range, double volume) {
        if (dir.lengthSquared() < 1e-9) return false;
        Vector d = dir.clone().normalize();
        RayTraceResult r = w.rayTraceBlocks(from, d, range, FluidCollisionMode.NEVER, true);
        Vector origin = r == null ? from.toVector().add(d.clone().multiply(Math.min(range, 2))) : r.getHitPosition().subtract(d.clone().multiply(0.5));
        return burst(w, origin, d, volume) > 0;
    }

    // ---- the burst ----------------------------------------------------------------------------------------------

    /** Where a droplet came to rest. */
    private record Landing(Basis basis, int nMilli, int gpx, int gpy, Vector pos) { }

    private int burst(World w, Vector origin, Vector dirIn, double volume) {
        if (!enabled()) return 0;
        Vector dir = dirIn == null || dirIn.lengthSquared() < 1e-9 ? new Vector(0, -1, 0) : dirIn.clone().normalize();
        boolean full = burstsThisTick++ < Math.max(1, plugin.getConfig().getInt("blood.max-bursts-per-tick", 2));
        double q = full ? 1.0 : 0.3, vf = Math.max(0.3, Math.min(3.0, volume));
        SplittableRandom r = new SplittableRandom(w.getGameTime() * 31L + System.nanoTime());
        long seed = r.nextLong();
        Probe probe = new Probe(w);
        int[] prim = range("primary-droplets", 12, 24), micro = range("micro-droplets", 16, 32), cone = range("spray-cone-degrees", 10, 22), core = range("core-radius", 3, 8);
        int n1 = (int) Math.max(2, Math.round(between(r, prim) * q * Math.min(1.5, vf)));
        int n2 = (int) Math.max(2, Math.round(between(r, micro) * q));
        double coneMax = between(r, cone);
        Vector start = origin.clone().add(dir.clone().multiply(0.35));
        int total = 0;
        boolean mainDone = false;
        for (int i = 0; i < n1; i++) {
            double ang = i == 0 ? 0 : Math.toRadians(r.nextDouble() * coneMax);
            Vector v = spread(dir, ang, r.nextDouble() * Math.PI * 2).multiply(0.35 + r.nextDouble() * 0.35);
            Landing l = fly(w, start, v);
            if (l == null) continue;
            if (!mainDone) {
                mainDone = true;
                int rr = (int) Math.max(2, Math.round(between(r, core) * Math.sqrt(vf)));
                int d0 = 140 + r.nextInt(81);
                total += cluster(probe, l, rr, d0, seed);
                if (l.basis.face == BlockFace.UP && fronts.size() < 32) {
                    int[] st = range("settle-ticks", 10, 25);
                    int waves = Math.max(2, (st[0] + r.nextInt(st[1] - st[0] + 1)) / 3);
                    fronts.add(new Front(w.getUID(), l.basis, l.nMilli, l.gpx, l.gpy, rr, 1 + r.nextInt(2), waves, now + 2 + r.nextInt(2), seed));
                }
            } else total += cluster(probe, l, 1 + r.nextInt(2), 70 + r.nextInt(90), seed ^ i);
        }
        double mr = plugin.getConfig().getDouble("blood.micro-radius", 4.0);
        for (int i = 0; i < n2; i++) {
            double ux = r.nextDouble() * 2 - 1, uy = r.nextDouble() * 2 - 1, uz = r.nextDouble() * 2 - 1;
            if (ux * ux + uy * uy + uz * uz < 1e-4) continue;
            Vector v = new Vector(ux, uy > 0.4 ? -uy * 0.6 : uy, uz).normalize().multiply(Math.min(0.6, mr * (0.05 + r.nextDouble() * 0.07)));
            Landing l = fly(w, origin, v);
            if (l == null) continue;
            int d = 20 + r.nextInt(80);
            total += put(probe, l.basis, l.nMilli, l.gpx, l.gpy, d);
            if (r.nextInt(100) < 35) {   // a 2-4 pixel streak, one pixel wide, along the surface tangent
                int len = 2 + r.nextInt(3), sx, sy;
                double du = v.getX() * l.basis.ux + v.getY() * l.basis.uy + v.getZ() * l.basis.uz, dv = v.getX() * l.basis.vx + v.getY() * l.basis.vy + v.getZ() * l.basis.vz;
                boolean wall = l.basis.face != BlockFace.UP && l.basis.face != BlockFace.DOWN;
                if (wall || Math.abs(dv) >= Math.abs(du)) { sx = 0; sy = wall ? 1 : (dv >= 0 ? 1 : -1); } else { sx = du >= 0 ? 1 : -1; sy = 0; }
                for (int k = 1; k <= len; k++) total += put(probe, l.basis, l.nMilli, l.gpx + sx * k, l.gpy + sy * k, Math.max(8, d - k * 14));
            }
        }
        return total;
    }

    private static double between(SplittableRandom r, int[] range) { return range[0] + r.nextDouble() * (range[1] - range[0]); }

    /** A direction `ang` radians off `axis`, turned `az` radians round it. */
    private static Vector spread(Vector axis, double ang, double az) {
        Vector helper = Math.abs(axis.getY()) < 0.9 ? new Vector(0, 1, 0) : new Vector(1, 0, 0);
        Vector a = axis.clone().crossProduct(helper).normalize(), b = axis.clone().crossProduct(a).normalize();
        return axis.clone().multiply(Math.cos(ang)).add(a.multiply(Math.cos(az) * Math.sin(ang))).add(b.multiply(Math.sin(az) * Math.sin(ang)));
    }

    /** A droplet's flight: at most MAX_STEPS segments of a gravity arc, each a bounded block raycast. */
    private Landing fly(World w, Vector from, Vector velocity) {
        Vector pos = from.clone(), vel = velocity.clone();
        for (int step = 0; step < MAX_STEPS; step++) {
            double len = vel.length();
            if (len < 1e-4) return null;
            int cx = (int) Math.floor((pos.getX() + vel.getX()) / 16.0), cz = (int) Math.floor((pos.getZ() + vel.getZ()) / 16.0);
            if (!w.isChunkLoaded(cx, cz)) return null;
            RayTraceResult hit = w.rayTraceBlocks(new Location(w, pos.getX(), pos.getY(), pos.getZ()), vel.clone().normalize(), len, FluidCollisionMode.NEVER, true);
            if (hit != null && hit.getHitBlock() != null) {
                BlockFace f = hit.getHitBlockFace();
                Basis b = f == null ? null : Basis.of(f);
                if (b == null) return null;
                Vector p = hit.getHitPosition();
                int nMilli = (int) Math.round(b.n(p.getX(), p.getY(), p.getZ()) * 1000.0);
                return new Landing(b, nMilli, (int) Math.floor(b.u(p.getX(), p.getY(), p.getZ()) * 16.0), (int) Math.floor(b.v(p.getX(), p.getY(), p.getZ()) * 16.0), p);
            }
            pos.add(vel);
            vel.setY(vel.getY() - GRAVITY).multiply(DRAG);
        }
        return null;
    }

    /** A round-ish blob of pixels around the landing: thick in the middle, a ragged value-noise rim. */
    private int cluster(Probe probe, Landing l, int radius, int centre, long seed) {
        int total = 0;
        for (int dx = -radius - 2; dx <= radius + 2; dx++) for (int dy = -radius - 2; dy <= radius + 2; dy++) {
            double dist = Math.hypot(dx, dy), edge = radius * (0.7 + 0.6 * noise(seed, l.gpx + dx, l.gpy + dy));
            if (dist > edge) continue;
            int d = (int) (centre * (1 - Math.pow(dist / Math.max(0.5, edge), 1.6)));
            total += put(probe, l.basis, l.nMilli, l.gpx + dx, l.gpy + dy, Math.max(8, d));
        }
        return total;
    }

    /** Smooth value noise in [0, 1): a 3 pixel lattice, bilinearly blended. */
    static double noise(long seed, int x, int y) {
        double fx = x / 3.0, fy = y / 3.0;
        int ix = (int) Math.floor(fx), iy = (int) Math.floor(fy);
        double tx = fx - ix, ty = fy - iy;
        tx = tx * tx * (3 - 2 * tx); ty = ty * ty * (3 - 2 * ty);
        double a = lattice(seed, ix, iy), b = lattice(seed, ix + 1, iy), c = lattice(seed, ix, iy + 1), d = lattice(seed, ix + 1, iy + 1);
        return (a + (b - a) * tx) + ((c + (d - c) * tx) - (a + (b - a) * tx)) * ty;
    }
    private static double lattice(long seed, int x, int y) {
        long h = seed * 0x9E3779B97F4A7C15L + x * 0xC2B2AE3D27D4EB4FL + y * 0x165667B19E3779F9L;
        h ^= h >>> 29; h *= 0xBF58476D1CE4E5B9L; h ^= h >>> 32;
        return (h >>> 11) / (double) (1L << 53);
    }

    // ---- depositing one pixel ------------------------------------------------------------------------------------

    /** Surface test + plane routing for one pixel; returns 1 if it was written. */
    private int put(Probe probe, Basis b, int nMilli, int gpx, int gpy, int delta) {
        if (delta <= 0 || !probe.supported(b, nMilli / 1000.0, gpx, gpy)) return 0;
        PlaneKey key = new PlaneKey(probe.world.getUID(), b.face, nMilli);
        PuddlePlane plane = planes.computeIfAbsent(key, k -> new PuddlePlane());
        PuddlePlane.Result r = plane.deposit(key, gpx, gpy, delta, mergeGap());
        PixelBloodPuddle owner = r.owner();
        touch(owner);
        if (r.created()) { ensureCapacity(owner); all.add(owner); }
        for (PixelBloodPuddle gone : r.removed()) unregister(gone, false);
        if (!r.removed().isEmpty() && !owner.empty()) { dirtyQueue.remove(owner); render(owner); }   // a merge: the new canvas is shown in the same tick the old one goes
        return 1;
    }

    private void touch(PixelBloodPuddle p) {
        p.lastModifiedTick = now;
        p.expireAtTick = now + (long) lifetimeTicks();
        if (p.dirty) dirtyQueue.add(p);
    }

    // ---- entity lifecycle ---------------------------------------------------------------------------------------

    private void configure(TextDisplay d, PixelBloodPuddle p) {
        d.setPersistent(false);
        d.setBillboard(Display.Billboard.FIXED);
        d.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
        d.setDefaultBackground(false);
        d.setShadowed(false);
        d.setSeeThrough(false);
        d.setAlignment(TextDisplay.TextAlignment.LEFT);
        d.setLineWidth(Integer.MAX_VALUE);
        d.setTextOpacity((byte) -1);
        d.setInterpolationDuration(0);
        d.setInterpolationDelay(0);
        d.setTeleportDuration(0);
        d.setGravity(false);
        d.setInvulnerable(true);
        d.setSilent(true);
        d.setViewRange(1.0f);
        d.addScoreboardTag(TAG);
        // pivot-offset-x / -y: a calibration in font units (0 = the vanilla centred / bottom-anchored layout), rotated into the plane
        double cx = plugin.getConfig().getDouble("blood.pivot-offset-x", 0), cy = plugin.getConfig().getDouble("blood.pivot-offset-y", 0);
        Vector3f shift = new Vector3f((float) (cx * 0.025 * PixelBloodPuddle.SCALE), (float) (cy * 0.025 * PixelBloodPuddle.SCALE), 0).rotate(p.basis.q);
        d.setTransformation(new Transformation(shift, new Quaternionf(p.basis.q), new Vector3f(PixelBloodPuddle.SCALE), new Quaternionf()));
    }

    /** Sends the puddle's canvas: spawns the display on first use, otherwise moves it and replaces the text in the same tick. */
    private void render(PixelBloodPuddle p) {
        if (p.empty()) { unregister(p, true); return; }
        World w = Bukkit.getWorld(p.key.worldId());
        if (w == null) { unregister(p, true); return; }
        double[] a = p.anchor();
        double off = surfaceOffset() - PixelBloodPuddle.OFFSET;
        double ax = a[0] + off * p.basis.nx, ay = a[1] + off * p.basis.ny, az = a[2] + off * p.basis.nz;
        if (!w.isChunkLoaded((int) Math.floor(ax) >> 4, (int) Math.floor(az) >> 4)) { unregister(p, true); return; }
        Location loc = new Location(w, ax, ay, az, 0f, 0f);
        int span = Math.max(p.width(), p.height());
        net.kyori.adventure.text.Component text = p.serialize();
        if (p.entity == null || !p.entity.isValid()) {
            p.entity = w.spawn(loc, TextDisplay.class, d -> { configure(d, p); d.text(text); d.setDisplayWidth(span / 8f + 1f); d.setDisplayHeight(span / 8f + 1f); });
            p.sentSpan = span;
        } else {
            if (Math.abs(p.ax - ax) > 1e-9 || Math.abs(p.ay - ay) > 1e-9 || Math.abs(p.az - az) > 1e-9) p.entity.teleport(loc);
            p.entity.text(text);
            if (span != p.sentSpan) { p.entity.setDisplayWidth(span / 8f + 1f); p.entity.setDisplayHeight(span / 8f + 1f); p.sentSpan = span; }
        }
        p.ax = ax; p.ay = ay; p.az = az;
    }

    /** Forgets a puddle: from its plane, the lists, and (despawn) the world. */
    private void unregister(PixelBloodPuddle p, boolean fromPlane) {
        all.remove(p);
        dirtyQueue.remove(p);
        PuddlePlane plane = planes.get(p.key);
        if (plane != null) {
            if (fromPlane) plane.list.remove(p);
            if (plane.list.isEmpty()) planes.remove(p.key);
        }
        if (p.entity != null) { try { p.entity.remove(); } catch (RuntimeException ignored) { } p.entity = null; }
    }

    private void ensureCapacity(PixelBloodPuddle incoming) {
        int max = maxEntities();
        for (int guard = 0; guard < all.size() + 1; guard++) {
            long live = all.stream().filter(p -> p.expireAtTick > now).count();
            if (live < max) break;
            PixelBloodPuddle oldest = null;
            for (PixelBloodPuddle p : all) if (p != incoming && p.expireAtTick > now && (oldest == null || p.lastModifiedTick < oldest.lastModifiedTick)) oldest = p;
            if (oldest == null) break;
            if (gradual()) oldest.expireAtTick = 0; else unregister(oldest, true);
        }
        for (int guard = 0; guard < 64 && all.size() > max * 5 / 4; guard++) {   // fading ones are only tolerated up to +25 %
            PixelBloodPuddle oldest = null;
            for (PixelBloodPuddle p : all) if (p != incoming && (oldest == null || p.lastModifiedTick < oldest.lastModifiedTick)) oldest = p;
            if (oldest == null) break;
            unregister(oldest, true);
        }
    }

    public void clearAll() {
        for (PixelBloodPuddle p : new ArrayList<>(all)) { if (p.entity != null) { try { p.entity.remove(); } catch (RuntimeException ignored) { } } }
        all.clear(); planes.clear(); dirtyQueue.clear(); fronts.clear();
        // anything a crash / reload left behind
        for (World w : Bukkit.getWorlds()) for (org.bukkit.entity.Entity e : w.getEntitiesByClass(TextDisplay.class)) if (e.getScoreboardTags().contains(TAG)) e.remove();
    }

    // ---- the tick -----------------------------------------------------------------------------------------------

    private void tick() {
        now++;
        burstsThisTick = 0;
        for (int i = fronts.size() - 1; i >= 0; i--) {
            Front f = fronts.get(i);
            if (f.nextTick > now) continue;
            if (!wave(f)) fronts.remove(i);
        }
        int budget = Math.max(1, plugin.getConfig().getInt("blood.max-rebuilds-per-tick", 16));
        if (!dirtyQueue.isEmpty()) {
            List<PixelBloodPuddle> batch = new ArrayList<>(budget);
            for (PixelBloodPuddle p : dirtyQueue) { batch.add(p); if (batch.size() >= budget) break; }
            for (PixelBloodPuddle p : batch) { dirtyQueue.remove(p); render(p); }
        }
        tickBleeding();
        if (now % Math.max(1, plugin.getConfig().getInt("blood.fade-step-ticks", 10)) == 0) decay();
    }

    /** Every fade step: expired puddles lose their rim (or vanish), vanished entities come back. */
    private void decay() {
        boolean gradual = gradual();
        for (PixelBloodPuddle p : new ArrayList<>(all)) {
            if (p.expireAtTick <= now) {
                if (!gradual || p.empty()) { unregister(p, true); continue; }
                for (int[] px : p.perimeter()) p.reducePixel(px[0], px[1], 70);
                if (p.empty()) { unregister(p, true); continue; }
                p.dirty = true; dirtyQueue.add(p);
            } else if (p.entity != null && !p.entity.isValid() && !p.entity.isDead()) {
                p.entity = null; p.dirty = true; dirtyQueue.add(p);
            } else if (p.entity != null && p.entity.isDead()) { p.entity = null; p.dirty = true; dirtyQueue.add(p); }
        }
    }

    // ---- the settling wave ---------------------------------------------------------------------------------------

    /** The main pool spreading after the impact: excess density flows to a ring of new pixels, a capped number of waves. */
    private static final class Front {
        final UUID world; final Basis basis; final int nMilli, cx, cy, step; final long seed;
        double r; int waves; long nextTick;
        Front(UUID world, Basis basis, int nMilli, int cx, int cy, double r, int step, int waves, long nextTick, long seed) {
            this.world = world; this.basis = basis; this.nMilli = nMilli; this.cx = cx; this.cy = cy; this.r = r; this.step = step; this.waves = waves; this.nextTick = nextTick; this.seed = seed;
        }
    }

    /** One wave; false when the front is done. */
    private boolean wave(Front f) {
        World w = Bukkit.getWorld(f.world);
        if (w == null || f.waves <= 0 || f.r > 30) return false;
        PlaneKey key = new PlaneKey(f.world, f.basis.face, f.nMilli);
        PuddlePlane plane = planes.get(key);
        if (plane == null) return false;
        Probe probe = new Probe(w);
        int rIn = (int) Math.ceil(f.r), rOut = rIn + f.step, pool = 0;
        List<int[]> ring = new ArrayList<>();
        for (int dx = -rOut; dx <= rOut; dx++) for (int dy = -rOut; dy <= rOut; dy++) {
            double dist = Math.hypot(dx, dy);
            int gx = f.cx + dx, gy = f.cy + dy;
            if (dist <= f.r) {
                PixelBloodPuddle own = plane.ownerOf(gx, gy);
                if (own == null) continue;
                int d = own.density(gx, gy);
                if (d > 110) { int take = (int) ((d - 110) * 0.18); if (take > 0) { own.reducePixel(gx, gy, take); touch(own); pool += take; } }
            } else if (dist <= rOut && noise(f.seed, gx, gy) > 0.22) ring.add(new int[]{gx, gy});
        }
        if (!ring.isEmpty() && pool > 0) {
            int each = Math.min(70, pool / ring.size() + 1);
            for (int[] c : ring) put(probe, f.basis, f.nMilli, c[0], c[1], each);
        }
        f.r = rOut;
        f.waves--;
        f.nextTick = now + 2 + (f.waves & 1);
        return f.waves > 0;
    }

    // ---- surface test ---------------------------------------------------------------------------------------------

    /** Per-burst cache of block collision boxes: "is there solid, dry, exposed ground under this pixel". */
    private static final class Probe {
        private static final double[][] NONE = new double[0][];
        final World world;
        private final Map<Long, double[][]> boxes = new HashMap<>();
        private final Map<Long, Boolean> occluding = new HashMap<>();
        Probe(World w) { this.world = w; }

        private static long key(int x, int y, int z) { return ((long) x & 0x3FFFFFF) << 38 | ((long) z & 0x3FFFFFF) << 12 | ((long) y & 0xFFF); }

        private double[][] boxesAt(int x, int y, int z) {
            long k = key(x, y, z);
            double[][] c = boxes.get(k);
            if (c != null) return c;
            c = NONE;
            if (y >= world.getMinHeight() && y < world.getMaxHeight() && world.isChunkLoaded(x >> 4, z >> 4)) {
                Block b = world.getBlockAt(x, y, z);
                Material m = b.getType();
                if (!b.isEmpty() && !b.isLiquid() && m != Material.WATER && m != Material.LAVA && m != Material.BUBBLE_COLUMN) {
                    Collection<BoundingBox> shape = b.getCollisionShape().getBoundingBoxes();
                    c = new double[shape.size()][];
                    int i = 0;
                    for (BoundingBox bb : shape) c[i++] = new double[]{bb.getMinX() + x, bb.getMinY() + y, bb.getMinZ() + z, bb.getMaxX() + x, bb.getMaxY() + y, bb.getMaxZ() + z};
                }
            }
            boxes.put(k, c);
            return c;
        }

        private boolean blocked(int x, int y, int z) {
            long k = key(x, y, z);
            Boolean c = occluding.get(k);
            if (c != null) return c;
            boolean r = true;   // unloaded = treat as blocked, never load a chunk
            if (y >= world.getMinHeight() && y < world.getMaxHeight() && world.isChunkLoaded(x >> 4, z >> 4)) { Block o = world.getBlockAt(x, y, z); r = o.getType().isOccluding() || Ballistics.wet(o); }   // blood dissolves in water: no puddle under it
            occluding.put(k, r);
            return r;
        }

        /** True if the pixel centre lies on a collision box face at plane distance n, with open air on the outside. */
        boolean supported(Basis b, double n, int gpx, int gpy) {
            double u = (gpx + 0.5) * PX, v = (gpy + 0.5) * PX;
            double[] p = {u * b.ux + v * b.vx + n * b.nx, u * b.uy + v * b.vy + n * b.ny, u * b.uz + v * b.vz + n * b.nz};
            int axis = b.nx != 0 ? 0 : b.ny != 0 ? 1 : 2, sign = b.nx + b.ny + b.nz;
            double[][] cand = boxesAt((int) Math.floor(p[0] - 0.005 * b.nx), (int) Math.floor(p[1] - 0.005 * b.ny), (int) Math.floor(p[2] - 0.005 * b.nz));
            boolean on = false;
            for (double[] box : cand) {
                boolean ok = true;
                for (int a = 0; a < 3 && ok; a++) {
                    if (a == axis) ok = Math.abs((sign > 0 ? box[3 + a] : box[a]) - p[a]) <= 0.01;
                    else ok = p[a] >= box[a] && p[a] <= box[3 + a];
                }
                if (ok) { on = true; break; }
            }
            return on && !blocked((int) Math.floor(p[0] + 0.005 * b.nx), (int) Math.floor(p[1] + 0.005 * b.ny), (int) Math.floor(p[2] + 0.005 * b.nz));
        }
    }

    // ---- block changes: erase the pixels the block carried ---------------------------------------------------------

    /** Removes the pixels resting on `b` (support = true) or buried by it (support = false: the air-side point lies in it). */
    private void erase(Block b, boolean support) {
        if (all.isEmpty()) return;
        UUID wid = b.getWorld().getUID();
        int bx = b.getX(), by = b.getY(), bz = b.getZ();
        for (PixelBloodPuddle p : new ArrayList<>(all)) {
            if (!p.key.worldId().equals(wid) || p.empty()) continue;
            Basis bs = p.basis;
            double u0 = Double.MAX_VALUE, u1 = -Double.MAX_VALUE, v0 = Double.MAX_VALUE, v1 = -Double.MAX_VALUE;
            for (int c = 0; c < 8; c++) {
                double cx = bx + (c & 1), cy = by + ((c >> 1) & 1), cz = bz + ((c >> 2) & 1);
                double u = bs.u(cx, cy, cz), v = bs.v(cx, cy, cz);
                u0 = Math.min(u0, u); u1 = Math.max(u1, u); v0 = Math.min(v0, v); v1 = Math.max(v1, v);
            }
            int x0 = Math.max(p.minPx, (int) Math.floor(u0 * 16)), x1 = Math.min(p.maxPx, (int) Math.ceil(u1 * 16) - 1);
            int y0 = Math.max(p.minPy, (int) Math.floor(v0 * 16)), y1 = Math.min(p.maxPy, (int) Math.ceil(v1 * 16) - 1);
            if (x0 > x1 || y0 > y1) continue;
            double n = p.n(), s = support ? -0.005 : 0.005;
            for (int gx = x0; gx <= x1; gx++) for (int gy = y0; gy <= y1; gy++) {
                if (p.density(gx, gy) == 0) continue;
                double u = (gx + 0.5) * PX, v = (gy + 0.5) * PX;
                double wx = u * bs.ux + v * bs.vx + n * bs.nx + s * bs.nx, wy = u * bs.uy + v * bs.vy + n * bs.ny + s * bs.ny, wz = u * bs.uz + v * bs.vz + n * bs.nz + s * bs.nz;
                if ((int) Math.floor(wx) == bx && (int) Math.floor(wy) == by && (int) Math.floor(wz) == bz) p.removePixel(gx, gy);
            }
            if (p.empty()) unregister(p, true);
            else if (p.dirty) dirtyQueue.add(p);
        }
    }

    @EventHandler(ignoreCancelled = true) public void onBreak(BlockBreakEvent e) { erase(e.getBlock(), true); }
    @EventHandler(ignoreCancelled = true) public void onBurn(BlockBurnEvent e) { erase(e.getBlock(), true); }
    @EventHandler(ignoreCancelled = true) public void onFade(BlockFadeEvent e) { erase(e.getBlock(), true); }
    @EventHandler(ignoreCancelled = true) public void onExplode(BlockExplodeEvent e) { for (Block b : e.blockList()) erase(b, true); }
    @EventHandler(ignoreCancelled = true) public void onEntityExplode(EntityExplodeEvent e) { for (Block b : e.blockList()) erase(b, true); }
    @EventHandler(ignoreCancelled = true) public void onPlace(BlockPlaceEvent e) { if (e.getBlockPlaced().getType().isOccluding()) erase(e.getBlockPlaced(), false); }

    /** A piston carries blocks away and pushes them over the pixels in front of them (0.45). */
    @EventHandler(ignoreCancelled = true, priority = org.bukkit.event.EventPriority.MONITOR) public void onExtend(org.bukkit.event.block.BlockPistonExtendEvent e) { pushed(e.getBlocks(), e.getDirection()); erase(e.getBlock().getRelative(e.getDirection()), false); }
    @EventHandler(ignoreCancelled = true, priority = org.bukkit.event.EventPriority.MONITOR) public void onRetract(org.bukkit.event.block.BlockPistonRetractEvent e) { pushed(e.getBlocks(), e.getDirection()); }
    private void pushed(List<Block> blocks, org.bukkit.block.BlockFace dir) { for (Block b : blocks) { erase(b, true); erase(b.getRelative(dir), false); } }

    @EventHandler public void onChunkUnload(ChunkUnloadEvent e) {
        UUID wid = e.getWorld().getUID();
        int cx = e.getChunk().getX(), cz = e.getChunk().getZ();
        for (PixelBloodPuddle p : new ArrayList<>(all))
            if (p.key.worldId().equals(wid) && p.entity != null && ((int) Math.floor(p.ax) >> 4) == cx && ((int) Math.floor(p.az) >> 4) == cz) unregister(p, true);
    }
    @EventHandler public void onWorldUnload(WorldUnloadEvent e) {
        UUID wid = e.getWorld().getUID();
        for (PixelBloodPuddle p : new ArrayList<>(all)) if (p.key.worldId().equals(wid)) unregister(p, true);
        fronts.removeIf(f -> f.world.equals(wid));
    }
    @EventHandler public void onPluginDisable(PluginDisableEvent e) { if (e.getPlugin() == plugin) shutdown(); }

    // ---- /firearms blood ------------------------------------------------------------------------------------------

    /** /fa blood [info] | debuggrid | clear [radius] | splash [x y z dx dy dz [volume]] */
    public boolean command(CommandSender sender, String[] args) {
        String verb = args.length > 1 ? args[1].toLowerCase() : "info";
        switch (verb) {
            case "clear" -> {
                int radius = -1;
                if (args.length > 2) { try { radius = Integer.parseInt(args[2]); } catch (NumberFormatException ex) { sender.sendMessage(Component.text("Radius must be a number of blocks.", NamedTextColor.RED)); return true; } }
                int n = 0;
                if (radius < 0 || !(sender instanceof Player pl)) { n = all.size(); clearAll(); }
                else {
                    Location c = pl.getLocation();
                    for (PixelBloodPuddle p : new ArrayList<>(all)) {
                        if (p.entity == null || !p.entity.getWorld().equals(c.getWorld())) continue;
                        if (p.entity.getLocation().distanceSquared(c) <= (double) radius * radius) { unregister(p, true); n++; }
                    }
                }
                sender.sendMessage(Component.text("Blood: removed " + n + " puddle(s).", NamedTextColor.GREEN));
            }
            case "debuggrid" -> {
                if (!(sender instanceof Player p)) { sender.sendMessage(Component.text("Look at a block face in game.", NamedTextColor.YELLOW)); return true; }
                RayTraceResult rt = p.rayTraceBlocks(10, FluidCollisionMode.NEVER);
                Basis b = rt == null || rt.getHitBlockFace() == null ? null : Basis.of(rt.getHitBlockFace());
                if (b == null) { sender.sendMessage(Component.text("Look at a block face within 10 blocks.", NamedTextColor.YELLOW)); return true; }
                Vector h = rt.getHitPosition();
                int gx0 = (int) Math.floor(b.u(h.getX(), h.getY(), h.getZ())) * 16, gy0 = (int) Math.floor(b.v(h.getX(), h.getY(), h.getZ())) * 16;
                int nMilli = (int) Math.round(b.n(h.getX(), h.getY(), h.getZ()) * 1000.0), put = 0;
                Probe probe = new Probe(p.getWorld());
                for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) put += put(probe, b, nMilli, gx0 + x, gy0 + y, ((x + y) & 1) == 0 ? 40 : 235);
                sender.sendMessage(Component.text("Blood debug grid: " + put + " of 256 pixels on the " + b.face + " face (a 16x16 checkerboard of the thinnest and the thickest shade).", NamedTextColor.GREEN));
            }
            case "splash" -> {
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().get(0);
                Location from; Vector dir; double vol = 1.0;
                try {
                    if (args.length >= 8) {
                        from = new Location(w, Double.parseDouble(args[2]), Double.parseDouble(args[3]), Double.parseDouble(args[4]));
                        dir = new Vector(Double.parseDouble(args[5]), Double.parseDouble(args[6]), Double.parseDouble(args[7]));
                        if (args.length >= 9) vol = Double.parseDouble(args[8]);
                    } else if (sender instanceof Player p) { from = p.getEyeLocation(); dir = from.getDirection(); if (args.length >= 3) vol = Double.parseDouble(args[2]); }
                    else { sender.sendMessage(Component.text("/firearms blood splash <x y z> <dx dy dz> [volume]", NamedTextColor.YELLOW)); return true; }
                } catch (NumberFormatException ex) { sender.sendMessage(Component.text("Numbers please: " + ex.getMessage(), NamedTextColor.RED)); return true; }
                boolean ok = splash(w, from, dir, 12, vol);
                sender.sendMessage(Component.text(ok ? "Blood: splashed (" + all.size() + " puddle(s) alive)." : "Blood: nothing in reach of the ray (12 blocks).", ok ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
            }
            default -> {
                long pixels = 0;
                for (PixelBloodPuddle p : all) pixels += p.activePixelCount;
                boolean ok = planes.values().stream().allMatch(PuddlePlane::consistent);
                sender.sendMessage(Component.text("Blood: " + all.size() + " puddle(s) (cap " + maxEntities() + "), " + planes.size() + " plane(s), " + pixels + " pixels, " + dirtyQueue.size() + " queued, " + fronts.size() + " settling; planes disjoint: " + ok
                    + ".   /firearms blood debuggrid | clear [radius] | splash [x y z dx dy dz [volume]]", NamedTextColor.GOLD));
            }
        }
        return true;
    }
}
