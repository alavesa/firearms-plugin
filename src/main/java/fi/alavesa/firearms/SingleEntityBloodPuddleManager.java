package fi.alavesa.firearms;

import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.function.Function;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Blood as lightweight single-entity decals (0.42; replaces the 0.35 grid of connected tiles). Every decal is exactly ONE
 * {@link ItemDisplay}, taken from a small pool of idle displays and given back to it when the decal goes.
 * <ul>
 * <li><b>Floor puddles</b> lie flush on the real collision surface (full blocks, slabs, stairs, snow layers: the surface
 *     solver reads the block's VoxelShape and the puddle sits {@code blood.surface-offset} = 0.002 above it) and are
 *     turned along the bullet's horizontal exit vector. They grow over 15-40 ticks, their anchor sliding forward along the
 *     vector, and the growth never stretches a texture: the puddle is drawn by one of four generated stage models
 *     ({@code blood/floor_1..4}, 16 / 32 / 48 / 64 px squares at the same 64 px per block) and the model is swapped when the
 *     size passes a stage. A hit near an existing puddle feeds it (volume, size, stage) instead of stacking a second one.</li>
 * <li><b>Wall decals</b> are an impact blob with a streak below it ({@code blood/wall_1..7}, 16 px wide, 16..96 px tall).
 *     Over 40-120 ticks the streak droops: the quad's height grows, accelerating, with its top fixed on the wall, until it
 *     reaches the drip length or the floor. When it touches the floor (found with a ray down the wall, so a slab or a
 *     stair counts at its real height) a secondary floor puddle is born at the foot of the wall, spreading away from it.</li>
 * <li><b>Lifetime and cap</b>: a decal stays {@code blood-lifetime-seconds} (default 300) from its last feeding, dries to the
 *     "dried" texture set at {@code blood.dry-at} of that, and when {@code max-active-blood-decals} is reached the OLDEST one
 *     shrinks away and its entity is recycled for the new one, so entity count (and TPS) stays flat.</li>
 * </ul>
 * Tangent frames (U, V, n right-handed: U x V = n): UP (+X, -Z), DOWN (+X, +Z), NORTH (-X, +Y), SOUTH (+X, +Y),
 * EAST (-Z, +Y), WEST (+Z, +Y). A model's visible face has texture-right along +U and texture-up along +V.
 */
public final class SingleEntityBloodPuddleManager implements Listener {
    public static final String TAG = "firearms_blood";
    static final String MODEL_DIR = "blood/";
    /** 0.43: a procedural puddle family has this many growth stages (stage_0 .. stage_4). */
    public static final int PROC_STAGES = 5;
    /** Wall stage k is a 16 px wide, WALL_H[k-1] px tall texture shown 0.25 blocks wide and WALL_H/64 blocks tall. */
    public static final int[] WALL_H = {16, 22, 30, 40, 54, 72, 96};
    public static final int WALL_STAGES = WALL_H.length;
    static final double PX = 1.0 / 64.0;

    /**
     * Where a face's surface really is on a block AND how much of the face it covers (0.37): {@code coord} is the
     * block-relative coordinate along the face's normal axis (a bottom slab's top: 0.5), {@code u0..u1} / {@code v0..v1}
     * the footprint of the supporting collision boxes in the face's tangent space (block-local, 0..1). A tile is scaled
     * and shifted onto that footprint, so no part of the quad ever hangs over open air - the top of a fence post gets a
     * 4 px tile, a trapdoor edge a 3 px strip, a full block the full 16 px tile.
     */
    record Surface(double coord, double u0, double u1, double v0, double v1) {
        double su() { return Math.max(0, u1 - u0); }
        double sv() { return Math.max(0, v1 - v0); }
        double uc() { return (u0 + u1) / 2; }
        double vc() { return (v0 + v1) / 2; }
        boolean full() { return su() >= 0.995 && sv() >= 0.995; }
        /** Big enough to be worth a tile at all (a 1 px sliver is not). */
        boolean usable() { return su() >= 0.12 && sv() >= 0.12; }
    }

    /**
     * A texture set ("style") of the 32 tiles. Three are built in and generated; any style listed in blood.styles whose
     * textures lie in models/blood/&lt;style&gt;/ is used as drawn (the default style's files may also sit in models/blood/
     * itself, as in 0.35). /firearms pack writes every generated tile into those folders once (blood.export-templates), so
     * a texture artist starts from the real tiles instead of a blank. Colours are the pool / splat base RGB, alphas the
     * opacity of the two stages, spatter the density of the dots around a lone splat, wobble the rim waviness, shine > 0 a
     * wet highlight (fresh blood), shine < 0 flaked-off pixels (dried blood).
     */
    public record Style(String name, double weight, int poolR, int poolG, int poolB, int splatR, int splatG, int splatB,
                        int poolAlpha, int splatAlpha, double spatter, double wobble, double shine) {
        public Style withWeight(double w) { return new Style(name, w, poolR, poolG, poolB, splatR, splatG, splatB, poolAlpha, splatAlpha, spatter, wobble, shine); }
    }
    public static final Map<String, Style> BUILTIN = new java.util.LinkedHashMap<>();
    static {
        BUILTIN.put("default", new Style("default", 1.0, 118, 8, 10, 150, 16, 18, 242, 205, 0.14, 1.0, 0.0));
        BUILTIN.put("fresh",   new Style("fresh",   1.0, 168, 12, 16, 198, 28, 30, 236, 215, 0.24, 1.0, 0.35));    // bright, wet, glossy, spattery
        BUILTIN.put("dried",   new Style("dried",   0.6, 84, 24, 16, 104, 38, 26, 230, 190, 0.08, 0.8, -0.3));   // brown-red, matte, flaking rim
    }
    /** The styles in use, from config blood.styles (names) and blood.style-weights; unknown names get the default palette
     *  (their textures are expected in models/blood/&lt;name&gt;/). Never empty. */
    public static List<Style> styles(org.bukkit.configuration.Configuration cfg) {
        List<String> names = cfg == null ? List.of() : cfg.getStringList("blood.styles");
        if (names == null || names.isEmpty()) names = new ArrayList<>(BUILTIN.keySet());
        List<Style> out = new ArrayList<>();
        for (String raw : names) {
            if (raw == null) continue;
            String n = raw.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
            if (n.isEmpty()) continue;
            Style base = BUILTIN.getOrDefault(n, BUILTIN.get("default"));
            double w = cfg != null && cfg.contains("blood.style-weights." + n) ? cfg.getDouble("blood.style-weights." + n) : base.weight();
            out.add(new Style(n, Math.max(0, w), base.poolR(), base.poolG(), base.poolB(), base.splatR(), base.splatG(), base.splatB(), base.poolAlpha(), base.splatAlpha(), base.spatter(), base.wobble(), base.shine()));
        }
        if (out.isEmpty()) out.add(BUILTIN.get("default"));
        return out;
    }
    /** A style by weight (blood.styles / blood.style-weights). */
    public String pickStyle() {
        List<Style> all = styles(plugin.getConfig());
        double total = 0; for (Style st : all) total += st.weight();
        if (total <= 0) return all.get(0).name();
        double r = ThreadLocalRandom.current().nextDouble() * total;
        for (Style st : all) { r -= st.weight(); if (r <= 0) return st.name(); }
        return all.get(all.size() - 1).name();
    }


    // ------------------------------------------------------------------ decals

    /** One blood decal = one display entity. */
    static final class Decal {
        final int id; final UUID world; final boolean wall; final BlockFace face;
        final double x, y, z;               // the anchor on the surface (floor: the centre; wall: the top of the streak), lift included
        final int bx, by, bz;               // the block the decal lies on (its removal removes the decal)
        final int fx, fy, fz;               // the block in front of the face (a block placed there covers the decal)
        final double dx, dz;                // floor: the horizontal exit direction (unit), wall: unused
        final double yaw;                   // floor: the puddle's random rotation about world Y
        final int family;                   // floor: the procedural texture family
        double biasX, biasZ;                // floor: the drift of the puddle's centre toward where the blood comes from (blocks)
        final String style;
        boolean dried;
        ItemDisplay disp;
        int born, touched;
        int stage;                          // the model currently shown (floor 0..4, wall 1..7)
        // floor puddle
        double volume, size, startSize, targetSize;
        // wall streak
        double h, startH, targetH, floorY = Double.NaN, poolX, poolY, poolZ;
        boolean reachesFloor, poolSpawned; int poolBx, poolBy, poolBz;
        // shared growth clock
        int growStart, growTicks; boolean growing;
        Decal(int id, UUID world, boolean wall, BlockFace face, double x, double y, double z, Block on, Block front, double dx, double dz, String style, double yaw, int family) {
            this.id = id; this.world = world; this.wall = wall; this.face = face; this.x = x; this.y = y; this.z = z;
            this.bx = on.getX(); this.by = on.getY(); this.bz = on.getZ();
            this.fx = front.getX(); this.fy = front.getY(); this.fz = front.getZ();
            this.dx = dx; this.dz = dz; this.style = style;
            this.yaw = yaw; this.family = family;
        }
    }

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final Map<Integer, Decal> decals = new LinkedHashMap<>();   // oldest (least recently fed) first
    private final ArrayDeque<UUID> idle = new ArrayDeque<>();           // pooled, emptied displays
    private int nextId = 1;
    private final Map<Long, List<Decal>> puddleIndex = new HashMap<>();   // chunk bucket -> floor puddles (O(1) merge lookups)
    private final Map<UUID, Integer> bleedUntil = new HashMap<>();        // who is bleeding, until which game tick
    private Function<UUID, Location> bleedPoint = id -> { Player pl = Bukkit.getPlayer(id); return pl == null ? null : pl.getLocation(); };
    private org.bukkit.scheduler.BukkitTask bleeder;
    private final Vector3f tmpT = new Vector3f(), tmpS = new Vector3f();
    private final Quaternionf tmpQ = new Quaternionf(), tmpId = new Quaternionf();
    private org.bukkit.scheduler.BukkitTask ticker;

    public SingleEntityBloodPuddleManager(FirearmsPlugin plugin, Registry registry) {
        this.plugin = plugin;
        this.registry = registry;
    }

    public void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        ticker = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 20L, 2L);
        bleeder = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tickBleeding, 20L, Math.max(2, plugin.getConfig().getInt("blood.procedural.bleed-interval-ticks", 10)));
        // leftovers of a crash: entities are non-persistent, but a world that was not saved cleanly may still hold them
        int swept = 0;
        for (World w : plugin.getServer().getWorlds()) for (Entity e : w.getEntitiesByClass(ItemDisplay.class)) if (e.getScoreboardTags().contains(TAG)) { e.remove(); swept++; }
        if (swept > 0) plugin.getLogger().info("Blood: removed " + swept + " leftover decal(s).");
    }

    public boolean enabled() { return plugin.getConfig().getBoolean("blood.enabled", true); }
    /** Decals alive now (puddles and wall streaks). */
    public int decalCount() { return decals.size(); }
    /** Idle displays waiting in the pool. */
    public int pooledCount() { return idle.size(); }
    private double cfg(String k, double d) { return plugin.getConfig().getDouble("blood." + k, d); }
    private int cfgI(String k, int d) { return plugin.getConfig().getInt("blood." + k, d); }
    private int lifetimeTicks() { return (int) Math.max(40, plugin.getConfig().getDouble("blood-lifetime-seconds", 300) * 20); }
    private int maxActive() { return Math.max(1, plugin.getConfig().getInt("max-active-blood-decals", 200)); }
    private int now() { return plugin.getServer().getCurrentTick(); }

    // ------------------------------------------------------------------ sizes and stages (pure, unit tested)

    /** The wall stage for a streak of this height (blocks): the smallest texture at least that tall, 1..7. */
    static int wallStage(double height) {
        for (int k = 1; k <= WALL_STAGES; k++) if (height <= WALL_H[k - 1] * PX + 1e-9) return k;
        return WALL_STAGES;
    }
    /** Puddle size (blocks across) for a volume: the initial (large) size at nothing, growing with the square root of the
     *  volume at {@code bleed-growth-k}, clamped to the maximum. */
    double sizeFor(double volume) {
        double base = cfg("procedural.initial-scale", 1.8), max = Math.max(base, cfg("procedural.max-scale", 4.2)), k = cfg("procedural.growth-k", 1.6);
        return Math.max(base, Math.min(max, base + k * Math.sqrt(Math.max(0, volume))));
    }
    /** The growth stage 0..4 of a puddle of this size: the share of the way from the initial to the maximum size, in fifths. */
    static int stageOf(double size, double base, double max) {
        if (max <= base) return 0;
        double f = (size - base) / (max - base);
        return Math.max(0, Math.min(PROC_STAGES - 1, (int) Math.floor(f * PROC_STAGES)));
    }
    int stageFor(double size) { double base = cfg("procedural.initial-scale", 1.8); return stageOf(size, base, Math.max(base, cfg("procedural.max-scale", 4.2))); }
    int families() { return Math.max(1, plugin.getConfig().getInt("blood.procedural.families", 16)); }
    static double ease(double t) { t = Math.max(0, Math.min(1, t)); return t * t * (3 - 2 * t); }
    /** The wall streak's droop: slow at first, then gravity pulls it. */
    static double droop(double t) { t = Math.max(0, Math.min(1, t)); return Math.pow(t, 1.6); }

    // ------------------------------------------------------------------ entry points

    /** A bullet wound: a burst of particles, a spurt along the bullet onto the wall / floor beyond the victim (the exit
     *  vector), the pool under the victim, and random spurts. All of one texture set. */
    public void bleed(LivingEntity target, Location wound, Vector dir) {
        if (!enabled() || dir == null || target instanceof ArmorStand) return;
        World w = target.getWorld();
        w.spawnParticle(Particle.BLOCK, wound, 14, 0.15, 0.2, 0.15, 0.08, Material.REDSTONE_BLOCK.createBlockData());
        double per = cfg("per-hit", 0.5), range = cfg("range", 4.0);
        String style = pickStyle();
        var rnd = ThreadLocalRandom.current();
        Vector dh = horizontal(dir);
        // the exit spray: on along the bullet from the wound
        splash(w, wound, dir.clone().normalize(), range, per, style);
        // the pool under the victim, a little further along the shot
        Location feet = target.getLocation();
        Vector under = dh.clone().multiply(0.25);
        floorUnder(w, feet.clone().add(under).add(0, 0.4, 0), cfg("floor-range", 3.0), per * 0.8, dh, style);
        int extra = cfgI("extra", 2);
        for (int i = 0; i < extra; i++) {
            Location from = feet.clone().add(rnd.nextDouble() * 1.2 - 0.6, 0.6 + rnd.nextDouble() * 0.8, rnd.nextDouble() * 1.2 - 0.6);
            Vector d = new Vector(rnd.nextDouble() * 2 - 1, rnd.nextDouble() * 0.6 - 0.6, rnd.nextDouble() * 2 - 1);
            if (d.lengthSquared() < 1e-4) continue;
            splash(w, from, d.normalize(), range, per * 0.6, style);
        }
    }

    /** Blood flying from `from` along `dir`: the first block face within `range` receives `volume` (1.0 = a full-size share).
     *  Public for other plugins (melee, explosions). Returns whether a decal was fed or made. */
    public boolean splash(World w, Location from, Vector dir, double range, double volume) { return splash(w, from, dir, range, volume, pickStyle()); }

    /** As above with a given texture set (a name from blood.styles, e.g. "fresh", "dried"). */
    public boolean splash(World w, Location from, Vector dir, double range, double volume, String style) {
        if (!enabled() || volume <= 0) return false;
        RayTraceResult hit = w.rayTraceBlocks(from, dir, range, FluidCollisionMode.NEVER, true);
        if (hit == null || hit.getHitBlock() == null || hit.getHitBlockFace() == null) return false;
        BlockFace face = hit.getHitBlockFace();
        if (normal(face) == null) return false;
        Location at = hit.getHitPosition().toLocation(w);
        String st = style == null ? pickStyle() : style;
        if (face == BlockFace.UP || face == BlockFace.DOWN) return floor(hit.getHitBlock(), face, at, volume, horizontal(dir), st);
        return wall(hit.getHitBlock(), face, at, volume, st);
    }

    /** A horizontal unit vector along `dir` (a random one when the shot was straight up / down). */
    static Vector horizontal(Vector dir) {
        Vector h = new Vector(dir.getX(), 0, dir.getZ());
        if (h.lengthSquared() < 1e-6) { double a = ThreadLocalRandom.current().nextDouble() * Math.PI * 2; return new Vector(Math.cos(a), 0, Math.sin(a)); }
        return h.normalize();
    }

    /** A floor puddle under `from` (looking down up to `range` blocks). */
    private boolean floorUnder(World w, Location from, double range, double volume, Vector flow, String style) {
        RayTraceResult hit = w.rayTraceBlocks(from, new Vector(0, -1, 0), range, FluidCollisionMode.NEVER, true);
        if (hit == null || hit.getHitBlock() == null || hit.getHitBlockFace() != BlockFace.UP) return false;
        return floor(hit.getHitBlock(), BlockFace.UP, hit.getHitPosition().toLocation(w), volume, flow, style);
    }

    // ------------------------------------------------------------------ floor puddles

    /** The item model key of a procedural puddle: firearms:blood/puddle_f<family>_s<stage>. */
    static String puddleKey(int family, int stage) { return "blood/puddle_f" + family + "_s" + stage; }
    private ItemStack puddleStack(int family, int stage) {
        ItemStack st = new ItemStack(Material.PAPER);
        st.setData(DataComponentTypes.ITEM_MODEL, Key.key("firearms", puddleKey(family, stage)));
        return st;
    }

    private static long bucket(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }
    private static long bucketOf(double x, double z) { return bucket((int) Math.floor(x / 16.0), (int) Math.floor(z / 16.0)); }

    /** Feed the puddle near this point, or lay a new LARGE one flush on the surface (UP; a ceiling gets the same puddle upside down
     *  - there the entity is only shown). The surface is the host block's real collision top: full block, slab, stair, snow layer. */
    boolean floor(Block b, BlockFace face, Location hit, double volume, Vector flow, String style) {
        World w = b.getWorld();
        if (face != BlockFace.UP) return false;
        double lx = clamp01(hit.getX() - b.getX()), ly = clamp01(hit.getY() - b.getY()), lz = clamp01(hit.getZ() - b.getZ());
        Surface sf = surface(b, face, lx, ly, lz);
        if (sf == null || !sf.usable()) return false;
        double coord = coordWorld(b, face, sf.coord());
        double lift = cfg("surface-offset", 0.003);
        Decal near = findPuddle(w, hit.getX(), hit.getZ(), coord + lift);
        if (near != null) { feed(near, volume, hit.getX(), hit.getZ()); return true; }
        makeRoom();
        Block front = b.getRelative(0, 1, 0);
        var rnd = ThreadLocalRandom.current();
        Decal d = new Decal(nextId++, w.getUID(), false, face, hit.getX(), coord + lift, hit.getZ(), b, front, flow.getX(), flow.getZ(), style, rnd.nextDouble() * Math.PI * 2, rnd.nextInt(families()));
        d.volume = Math.min(Math.max(volume, 0.05), cfg("max-volume", 6.0));
        d.size = d.startSize = fitSize(d, cfg("procedural.initial-scale", 1.8));   // starts LARGE: a heavily scaled carpet, never a droplet
        d.targetSize = Math.max(d.size, fitSize(d, sizeFor(d.volume)));
        d.stage = stageFor(d.size);
        int t = now();
        d.born = d.touched = t;
        ItemDisplay disp = acquire(new Location(w, d.x, d.y, d.z), puddleStack(d.family, d.stage), floorTransform(d, d.size));
        if (disp == null) return false;
        d.disp = disp;
        decals.put(d.id, d);
        puddleIndex.computeIfAbsent(bucketOf(d.x, d.z), k -> new ArrayList<>()).add(d);
        startGrowth(d, t);
        return true;
    }

    /** The existing puddle within the merge radius on the same surface level (|dy| < 0.15), found through the chunk buckets. */
    private Decal findPuddle(World w, double x, double z, double y) {
        UUID id = w.getUID();
        double reach = cfg("procedural.merge-radius", 1.5);
        int cx = (int) Math.floor(x / 16.0), cz = (int) Math.floor(z / 16.0);
        Decal best = null; double bestD = Double.MAX_VALUE;
        for (int ox = -1; ox <= 1; ox++) for (int oz = -1; oz <= 1; oz++) {
            List<Decal> list = puddleIndex.get(bucket(cx + ox, cz + oz));
            if (list == null) continue;
            for (Decal d : list) {
                if (!d.world.equals(id) || Math.abs(d.y - y) > 0.15) continue;
                double dist = Math.hypot(d.x - x, d.z - z);
                if (dist <= reach && dist < bestD) { best = d; bestD = dist; }
            }
        }
        return best;
    }

    /** More blood in an existing puddle: its volume grows, the timer is refreshed, and the SAME display is warped in place - its scale
     *  eased over 8 ticks, its centre drifting toward where the blood came from, its model upgraded when a stage threshold is crossed.
     *  Nothing is respawned. */
    private void feed(Decal d, double volume, double fromX, double fromZ) {
        d.volume = Math.min(cfg("max-volume", 6.0), d.volume + volume);
        d.dried = false;
        d.targetSize = Math.max(d.size, fitSize(d, sizeFor(d.volume)));
        // the creep: the centre leans toward the source, never further than a fifth of the puddle's size
        double ox = fromX - d.x, oz = fromZ - d.z, len = Math.hypot(ox, oz);
        if (len > 1e-3) {
            double lim = 0.2 * d.targetSize, step = Math.min(len, 0.08 * d.targetSize);
            d.biasX += ox / len * step; d.biasZ += oz / len * step;
            double bl = Math.hypot(d.biasX, d.biasZ);
            if (bl > lim) { d.biasX *= lim / bl; d.biasZ *= lim / bl; }
        }
        int t = now();
        d.touched = t;
        decals.remove(d.id); decals.put(d.id, d);   // most recently fed goes last
        startGrowth(d, t);
    }

    private void startGrowth(Decal d, int t) {
        d.startSize = d.size; d.startH = d.h;
        d.growStart = t;
        d.growTicks = d.wall ? Math.max(2, cfgI("drip-ticks-min", 40)) : Math.max(2, cfgI("procedural.interpolation-ticks", 8));
        d.growing = true;
    }

    /** The largest size <= `want` whose rim lies on the same surface level all round (a puddle at a ledge shrinks to fit instead
     *  of hanging in the air, but never below procedural.edge-fit-min, so a puddle in a 1-wide corridor stays a carpet). */
    double fitSize(Decal d, double want) {
        World w = plugin.getServer().getWorld(d.world);
        if (w == null || !plugin.getConfig().getBoolean("blood.edge-fit", true)) return want;
        double min = Math.min(want, cfg("procedural.edge-fit-min", 1.2));
        double size = want;
        for (int tries = 0; tries < 4 && size > min; tries++) {
            if (rimSupported(w, d, size)) return size;
            size = Math.max(min, size * 0.85);
        }
        return size;
    }
    /** At least 6 of the 8 rim points lie on the puddle's own surface level (a wall corner or a 1-block gap in the ring is fine). */
    private boolean rimSupported(World w, Decal d, double size) {
        double r = size * 0.4;
        double cx = d.x + d.biasX, cz = d.z + d.biasZ;
        int ok = 0;
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4;
            Location from = new Location(w, cx + Math.cos(a) * r, d.y + 0.25, cz + Math.sin(a) * r);
            RayTraceResult hit = w.rayTraceBlocks(from, new Vector(0, -1, 0), 0.5, FluidCollisionMode.NEVER, true);
            if (hit != null && Math.abs(hit.getHitPosition().getY() - d.y) <= 0.07) ok++;
        }
        return ok >= 6;
    }

    /** The display transformation of a puddle: the model's flat quad (at 0.05 / 16 above the model's floor) lifted onto the entity's
     *  y, scaled to `size` blocks, turned by its random yaw, centre drifted. Explicit components, not a Matrix4f: the server splits a
     *  matrix with an SVD whose rotation halves can flip between updates (the 0.41 spinning-parts bug). */
    private Transformation floorTransform(Decal d, double size) {
        double drift = d.targetSize > 0 ? Math.min(1.0, (size - cfg("procedural.initial-scale", 1.8)) / Math.max(0.1, d.targetSize - cfg("procedural.initial-scale", 1.8) + 1e-6)) : 1.0;
        tmpT.set((float) d.biasX, 0.496875f, (float) d.biasZ);
        tmpQ.identity().rotateY((float) d.yaw);
        tmpS.set((float) size, 1f, (float) size);
        return new Transformation(new Vector3f(tmpT), new Quaternionf(tmpQ), new Vector3f(tmpS), new Quaternionf(tmpId.identity()));
    }

    // ------------------------------------------------------------------ bleeding players

    /** A player who is shot keeps bleeding for `ticks` more ticks (refreshed by every hit); while they do, blood is shed under them. */
    public void startBleeding(UUID who, int ticks) { if (enabled()) bleedUntil.merge(who, now() + Math.max(1, ticks), Math::max); }
    public void stopBleeding(UUID who) { bleedUntil.remove(who); }
    public boolean isBleeding(UUID who) { Integer t = bleedUntil.get(who); return t != null && t > now(); }
    /** Where a bleeding player's blood lands (the unconscious ragdoll's position, else the player's own). Null = none. */
    public void bleedPointProvider(Function<UUID, Location> p) { this.bleedPoint = p; }

    private void tickBleeding() {
        if (bleedUntil.isEmpty() || !enabled()) return;
        int t = now();
        double per = cfg("procedural.bleed-growth-rate", 0.2);
        for (Iterator<Map.Entry<UUID, Integer>> it = bleedUntil.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            Player p = Bukkit.getPlayer(e.getKey());
            if (e.getValue() <= t || p == null || !p.isOnline() || p.isDead()) { it.remove(); continue; }
            Location at = bleedPoint.apply(e.getKey());
            if (at == null || at.getWorld() == null) continue;
            shed(at, per, p.getLocation().getDirection().setY(0));
        }
    }

    /** Blood lands on the ground under `at` (a downward trace that ignores fluids; water, lava and bubble columns reject it). */
    public boolean shed(Location at, double volume, Vector flow) {
        World w = at.getWorld();
        RayTraceResult hit = w.rayTraceBlocks(at.clone().add(0, 0.4, 0), new Vector(0, -1, 0), cfg("floor-range", 3.0) + 0.4, FluidCollisionMode.NEVER, true);
        if (hit == null || hit.getHitBlock() == null || hit.getHitBlockFace() != BlockFace.UP) return false;
        Block b = hit.getHitBlock();
        if (Ballistics.isLiquid(b)) return false;
        Location p = hit.getHitPosition().toLocation(w);
        if (Ballistics.isLiquid(w.getBlockAt(p.getBlockX(), (int) Math.floor(p.getY() + 0.02), p.getBlockZ())) || Ballistics.isLiquid(b.getRelative(0, 1, 0))) return false;   // the floor of a pool: no blood
        Vector f = flow == null || flow.lengthSquared() < 1e-6 ? new Vector(1, 0, 0) : flow;
        return floor(b, BlockFace.UP, at.getY() > p.getY() ? new Location(w, at.getX(), p.getY(), at.getZ()) : p, volume, f, "default");
    }

    // ------------------------------------------------------------------ wall streaks

    /** An impact on a side face: a blob with a streak that droops down the wall and pours onto the floor. */
    boolean wall(Block b, BlockFace face, Location hit, double volume, String style) {
        World w = b.getWorld();
        int[] n = normal(face);
        if (n == null || face == BlockFace.UP || face == BlockFace.DOWN) return false;
        double lx = clamp01(hit.getX() - b.getX()), ly = clamp01(hit.getY() - b.getY()), lz = clamp01(hit.getZ() - b.getZ());
        Surface sf = surface(b, face, lx, ly, lz);
        if (sf == null || !sf.usable()) return false;
        double coord = coordWorld(b, face, sf.coord());
        double off = cfg("surface-offset", 0.002);
        // the same wall spot again lengthens the streak that is already there
        Decal near = findStreak(w, face, hit, b);
        if (near != null) { lengthen(near, volume); return true; }
        makeRoom();
        double top = hit.getY() + 0.10;
        double ax = n[0] != 0 ? coord + off * n[0] : hit.getX(), az = n[2] != 0 ? coord + off * n[2] : hit.getZ();
        Block front = b.getRelative(n[0], n[1], n[2]);
        Decal d = new Decal(nextId++, w.getUID(), true, face, ax, top, az, b, front, 0, 0, style, 0, 0);
        d.h = d.startH = WALL_H[0] * PX;
        planDrip(d, w, volume);
        d.stage = wallStage(d.h);
        int t = now();
        d.born = d.touched = t;
        ItemDisplay disp = acquire(new Location(w, d.x, d.y, d.z), registry.buildDecal(model(style, true, d.stage)), wallTransform(d, d.h));
        if (disp == null) return false;
        d.disp = disp;
        decals.put(d.id, d);
        startGrowth(d, t);
        d.growTicks = (int) (cfgI("drip-ticks-min", 40) + ThreadLocalRandom.current().nextInt(Math.max(1, cfgI("drip-ticks-max", 120) - cfgI("drip-ticks-min", 40) + 1)));
        return true;
    }

    private Decal findStreak(World w, BlockFace face, Location hit, Block on) {
        UUID id = w.getUID();
        for (Decal d : decals.values()) {
            if (!d.wall || d.face != face || !d.world.equals(id) || d.bx != on.getX() || d.by != on.getY() || d.bz != on.getZ()) continue;
            double lateral = face == BlockFace.NORTH || face == BlockFace.SOUTH ? Math.abs(d.x - hit.getX()) : Math.abs(d.z - hit.getZ());
            if (lateral <= 0.2 && hit.getY() <= d.y + 0.1 && hit.getY() >= d.y - d.h - 0.1) return d;
        }
        return null;
    }

    /** Decide how far the streak droops: the configured drip length (more blood, longer), cut at the floor when it is closer. */
    private void planDrip(Decal d, World w, double volume) {
        double lo = cfg("drip-min", 0.5), hi = Math.max(lo, cfg("drip-max", 1.4));
        double want = (lo + ThreadLocalRandom.current().nextDouble() * (hi - lo)) * (0.75 + Math.min(1.0, volume));
        int[] n = normal(d.face);
        // the floor below the wall: a ray down just in front of the face, so a slab or a stair counts at its real height
        Location from = new Location(w, d.x + n[0] * 0.12, d.y, d.z + n[2] * 0.12);
        RayTraceResult fr = w.rayTraceBlocks(from, new Vector(0, -1, 0), cfg("drip-floor-range", 6.0), FluidCollisionMode.NEVER, true);
        d.floorY = Double.NaN; d.reachesFloor = false; d.poolSpawned = false;
        double max = want;
        if (fr != null && fr.getHitBlock() != null && fr.getHitBlockFace() == BlockFace.UP) {
            double floorY = fr.getHitPosition().getY();
            double room = d.y - floorY - 0.004;
            d.floorY = floorY; d.poolX = fr.getHitPosition().getX(); d.poolY = floorY; d.poolZ = fr.getHitPosition().getZ();
            d.poolBx = fr.getHitBlock().getX(); d.poolBy = fr.getHitBlock().getY(); d.poolBz = fr.getHitBlock().getZ();
            if (room <= want) { max = Math.max(WALL_H[0] * PX * 0.5, room); d.reachesFloor = true; }
        }
        d.targetH = Math.max(d.h, Math.min(max, WALL_H[WALL_STAGES - 1] * PX));
        if (max < d.h) { d.h = d.startH = Math.max(0.05, max); d.targetH = d.h; }
    }

    private void lengthen(Decal d, double volume) {
        World w = plugin.getServer().getWorld(d.world);
        if (w == null) return;
        int t = now();
        d.touched = t; d.dried = false;
        decals.remove(d.id); decals.put(d.id, d);
        if (d.targetH - d.h > 0.05 || d.poolSpawned) { setModelIfChanged(d, false); return; }   // still running, or its pool already formed
        double bonus = (0.3 + 0.5 * Math.min(1, volume)) * cfg("drip-max", 1.4) * 0.4;
        double room = Double.isNaN(d.floorY) ? Double.MAX_VALUE : d.y - d.floorY - 0.004;
        d.reachesFloor = bonus + d.h >= room && !Double.isNaN(d.floorY);
        d.targetH = Math.min(WALL_H[WALL_STAGES - 1] * PX, Math.min(room, d.h + bonus));
        startGrowth(d, t);
        d.growTicks = Math.max(20, d.growTicks / 2);
    }

    private Transformation wallTransform(Decal d, double h) {
        // the top of the quad stays on the wall: the quad's centre hangs h/2 below the anchor
        Vector3f tr = new Vector3f(0, (float) (-h / 2), 0);
        return new Transformation(tr, frame(d.face), new Vector3f((float) (16 * PX), (float) h, 1f), new Quaternionf());
    }

    // ------------------------------------------------------------------ the tick: growth, drip, drying, lifetime

    private void tick() {
        if (decals.isEmpty()) return;
        int t = now();
        int life = lifetimeTicks();
        int dryAt = (int) (life * Math.max(0.05, Math.min(0.99, cfg("dry-at", 0.7))));
        List<Decal> gone = new ArrayList<>();
        for (Decal d : new ArrayList<>(decals.values())) {
            if (d.disp == null || !d.disp.isValid()) { gone.add(d); continue; }   // chunk unloaded / entity removed: the decal is gone
            if (d.growing) grow(d, t);
            int age = t - d.touched;
            if (age >= life) { gone.add(d); continue; }
            if (age >= dryAt && !d.dried && d.wall) { d.dried = true; setModelIfChanged(d, true); }
        }
        for (Decal d : gone) retire(d, d.disp != null && d.disp.isValid());
    }

    private void grow(Decal d, int t) {
        double f = (t - d.growStart) / (double) Math.max(1, d.growTicks);
        boolean done = f >= 1;
        if (d.wall) {
            double k = droop(f);
            d.h = d.startH + (d.targetH - d.startH) * k;
            if (done) d.h = d.targetH;
            int stage = wallStage(d.h);
            boolean swap = stage != d.stage;
            d.stage = stage;
            if (swap) d.disp.setItemStack(registry.buildDecal(model(d.dried ? "dried" : d.style, true, stage)));
            push(d, wallTransform(d, d.h), swap ? 0 : 2);
            if (done) {
                d.growing = false;
                if (d.reachesFloor && !d.poolSpawned) pourOntoFloor(d);
            }
        } else {
            double k = ease(f);
            d.size = d.startSize + (d.targetSize - d.startSize) * k;
            if (done) d.size = d.targetSize;
            upgradeStage(d);
            push(d, floorTransform(d, d.targetSize), Math.max(1, d.growTicks));   // the client eases it (interpolation-ticks, 8 = 400 ms)
            if (done) d.growing = false;
        }
    }

    /** When the puddle's size has crossed a stage threshold, ONLY the item model of the same display changes. */
    private void upgradeStage(Decal d) {
        int stage = stageFor(d.size);
        if (stage == d.stage) return;
        d.stage = stage;
        ItemStack cur = d.disp.getItemStack();
        if (cur == null || cur.getType().isAir()) cur = new ItemStack(Material.PAPER);
        cur.setData(DataComponentTypes.ITEM_MODEL, Key.key("firearms", puddleKey(d.family, stage)));
        d.disp.setItemStack(cur);
    }

    /** The streak touched the floor: a puddle forms at the foot of the wall and spreads away from it. */
    private void pourOntoFloor(Decal d) {
        d.poolSpawned = true;
        World w = plugin.getServer().getWorld(d.world);
        if (w == null) return;
        Block floorBlock = w.getBlockAt(d.poolBx, d.poolBy, d.poolBz);
        if (floorBlock.getType().isAir()) return;
        int[] n = normal(d.face);
        Location at = new Location(w, d.poolX + n[0] * 0.14, d.poolY, d.poolZ + n[2] * 0.14);
        Block base = w.getBlockAt(at);
        Block under = w.getBlockAt(at.getBlockX(), (int) Math.floor(d.poolY - 0.01), at.getBlockZ());
        floor(under.getType().isAir() ? floorBlock : under, BlockFace.UP, at, cfg("drip-pool-volume", 0.45), new Vector(n[0], 0, n[2]), d.dried ? "dried" : d.style);
    }

    /** Send a transformation, blended over `ticks` on the client (0 = snap). */
    private void push(Decal d, Transformation tf, int ticks) {
        ItemDisplay e = d.disp;
        e.setInterpolationDuration(ticks);
        e.setInterpolationDelay(0);
        e.setTransformation(tf);
    }

    private void setModelIfChanged(Decal d, boolean dry) {
        if (d.disp == null || !d.disp.isValid() || !d.wall) return;
        d.disp.setItemStack(registry.buildDecal(model(dry || d.dried ? "dried" : d.style, true, d.stage)));
    }

    // ------------------------------------------------------------------ the display pool

    /** A display with this model and transformation at `at`: an idle one from the pool, else a new one. */
    private ItemDisplay acquire(Location at, ItemStack stack, Transformation tf) {
        World w = at.getWorld();
        float range = (float) cfg("view-range", 1.0);
        while (!idle.isEmpty()) {
            Entity e = Bukkit.getEntity(idle.pollFirst());
            if (!(e instanceof ItemDisplay d) || !d.isValid() || !d.getWorld().equals(w)) { if (e != null) e.remove(); continue; }
            d.setInterpolationDuration(0);
            d.setTeleportDuration(0);
            d.teleport(at);
            d.setItemStack(stack);
            d.setViewRange(range);
            d.setTransformation(tf);
            return d;
        }
        try {
            return w.spawn(at, ItemDisplay.class, disp -> {
                disp.setItemStack(stack);
                disp.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
                disp.setPersistent(false);
                disp.addScoreboardTag(TAG);
                disp.setViewRange(range);
                disp.setBillboard(org.bukkit.entity.Display.Billboard.FIXED);
                disp.setShadowRadius(0f); disp.setShadowStrength(0f);
                disp.setInterpolationDelay(0); disp.setInterpolationDuration(Math.max(1, cfgI("procedural.interpolation-ticks", 8)));
                disp.setTransformation(tf);
            });
        } catch (Exception e) {
            plugin.getLogger().fine("blood decal failed: " + e);
            return null;
        }
    }

    /** Give a display back: emptied and kept for reuse while the pool has room, else removed. */
    private void release(ItemDisplay e) {
        if (e == null || !e.isValid()) return;
        if (idle.size() >= cfgI("pool-size", 24)) { e.remove(); return; }
        e.setInterpolationDuration(0);
        e.setItemStack(new ItemStack(Material.AIR));
        e.setTransformation(new Transformation(new Vector3f(), new Quaternionf(), new Vector3f(0, 0, 0), new Quaternionf()));
        idle.addLast(e.getUniqueId());
    }

    /** Take a decal away. `fade`: shrink it out over blood.fade-ticks first, then recycle the display. */
    private void retire(Decal d, boolean fade) {
        decals.remove(d.id);
        if (!d.wall) { List<Decal> bl = puddleIndex.get(bucketOf(d.x, d.z)); if (bl != null) { bl.remove(d); if (bl.isEmpty()) puddleIndex.remove(bucketOf(d.x, d.z)); } }
        ItemDisplay e = d.disp;
        d.disp = null; d.growing = false;
        if (e == null || !e.isValid()) return;
        int ticks = Math.max(1, cfgI("fade-ticks", 12));
        if (!fade || ticks <= 1) { release(e); return; }
        e.setInterpolationDuration(ticks);
        e.setInterpolationDelay(0);
        Transformation cur = e.getTransformation();
        e.setTransformation(new Transformation(cur.getTranslation(), cur.getLeftRotation(), d.wall ? new Vector3f(0.001f, 0.001f, 1f) : new Vector3f(0.001f, 1f, 0.001f), cur.getRightRotation()));
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> release(e), ticks + 1L);
    }

    /** Make room for one more: the oldest decal fades out and its display goes back to the pool. */
    private void makeRoom() {
        int cap = maxActive();
        while (decals.size() >= cap) {
            Iterator<Decal> it = decals.values().iterator();
            if (!it.hasNext()) break;
            retire(it.next(), true);
        }
    }

    private String model(String style, boolean wall, int stage) { return modelName(style, wall, stage); }

    // ------------------------------------------------------------------ the surface solver

    /**
     * Where the surface of `face` really is on this block, under the block-local point (lx, ly, lz), from the block's
     * collision shape: the extreme of the collision boxes whose footprint holds the point (a bottom slab's top is at 0.5,
     * three snow layers at 0.25, a trapdoor at 0.1875, a stair's step at 0.5 or 1.0 depending where you hit). Returned as
     * the block-relative coordinate along the face's normal axis (0..1), or null when there is nothing to lie on: an empty
     * collision shape (air, flowers, one snow layer), a liquid, or a face pressed against the next block.
     */
    static Double faceCoord(Block b, BlockFace face, double lx, double ly, double lz) {
        Surface s = surface(b, face, lx, ly, lz);
        return s == null ? null : s.coord();
    }

    /** As {@link #faceCoord}, with the footprint of the supporting boxes (see {@link Surface}). Null = nothing to lie on. */
    static Surface surface(Block b, BlockFace face, double lx, double ly, double lz) {
        int[] n = normal(face);
        if (n == null || b.getType().isAir() || b.isLiquid() || b.getType() == Material.WATER || b.getType() == Material.LAVA || b.getType() == Material.BUBBLE_COLUMN) return null;
        Collection<BoundingBox> boxes;
        try { boxes = b.getCollisionShape().getBoundingBoxes(); } catch (Exception e) { return null; }
        if (boxes == null || boxes.isEmpty()) return null;
        int axis = axisOf(n);
        boolean positive = n[axis] > 0;
        double[] p = {lx, ly, lz};
        Double best = null, any = null;
        for (BoundingBox box : boxes) {
            double v = positive ? max(box, axis) : min(box, axis);
            any = any == null ? v : positive ? Math.max(any, v) : Math.min(any, v);
            if (contains(box, axis, p)) best = best == null ? v : positive ? Math.max(best, v) : Math.min(best, v);
        }
        double coord = best != null ? best : any;
        // a surface flush with the block boundary is only a surface if the next block does not press against it
        if (positive ? coord >= 1 - 1e-4 : coord <= 1e-4) {
            Block next = b.getRelative(n[0], n[1], n[2]);
            if (next.isLiquid()) return null;
            try {
                for (BoundingBox box : next.getCollisionShape().getBoundingBoxes()) {
                    boolean touching = positive ? min(box, axis) <= 1e-4 : max(box, axis) >= 1 - 1e-4;
                    if (touching && contains(box, axis, p)) return null;
                }
            } catch (Exception ignored) { }
        }
        return footprint(boxes, face, coord);
    }

    /** The union footprint, in the face's tangent space (block-local 0..1), of the collision boxes whose face lies at
     *  `coord` (a stair's two steps are two different surfaces: only the boxes at THIS level count). */
    static Surface footprint(Collection<BoundingBox> boxes, BlockFace face, double coord) {
        int[] n = normal(face), U = uAxis(face), V = vAxis(face);
        int axis = axisOf(n);
        boolean positive = n[axis] > 0;
        double u0 = 1, u1 = 0, v0 = 1, v1 = 0;
        for (BoundingBox box : boxes) {
            double v = positive ? max(box, axis) : min(box, axis);
            if (Math.abs(v - coord) > 1e-4) continue;
            double[] ur = range(box, U), vr = range(box, V);
            u0 = Math.min(u0, ur[0]); u1 = Math.max(u1, ur[1]);
            v0 = Math.min(v0, vr[0]); v1 = Math.max(v1, vr[1]);
        }
        if (u1 <= u0 || v1 <= v0) return null;
        return new Surface(coord, clamp01(u0), clamp01(u1), clamp01(v0), clamp01(v1));
    }
    /** A box's extent along a signed tangent axis, as block-local tangent coordinates (0..1, growing along the axis). */
    private static double[] range(BoundingBox box, int[] axisVec) {
        int a = axisOf(axisVec);
        double lo = min(box, a), hi = max(box, a);
        return axisVec[a] > 0 ? new double[]{lo, hi} : new double[]{1 - hi, 1 - lo};
    }
    /** Block-local coordinate on a signed tangent axis for a tangent value t (0..1). */
    static double fromLocal(int[] axisVec, double t) { return axisVec[axisOf(axisVec)] > 0 ? t : 1 - t; }

    private static double coordWorld(Block b, BlockFace face, double coord) {
        int axis = axisOf(normal(face));
        return (axis == 0 ? b.getX() : axis == 1 ? b.getY() : b.getZ()) + coord;
    }
    private static double min(BoundingBox box, int axis) { return axis == 0 ? box.getMinX() : axis == 1 ? box.getMinY() : box.getMinZ(); }
    private static double max(BoundingBox box, int axis) { return axis == 0 ? box.getMaxX() : axis == 1 ? box.getMaxY() : box.getMaxZ(); }
    /** Does the box's footprint on the two axes other than `axis` hold the point (with a little slack)? */
    private static boolean contains(BoundingBox box, int axis, double[] p) {
        for (int a = 0; a < 3; a++) {
            if (a == axis) continue;
            if (p[a] < min(box, a) - 1e-4 || p[a] > max(box, a) + 1e-4) return false;
        }
        return true;
    }
    private static double clamp01(double v) { return v < 0 ? 0 : v > 1 ? 1 : v; }

    // ------------------------------------------------------------------ tangent frames

    static int[] normal(BlockFace f) {
        return switch (f) {
            case UP -> new int[]{0, 1, 0}; case DOWN -> new int[]{0, -1, 0};
            case NORTH -> new int[]{0, 0, -1}; case SOUTH -> new int[]{0, 0, 1};
            case EAST -> new int[]{1, 0, 0}; case WEST -> new int[]{-1, 0, 0};
            default -> null;
        };
    }
    /** Texture-right of the tile, in world axes. */
    static int[] uAxis(BlockFace f) {
        return switch (f) {
            case UP, DOWN, SOUTH -> new int[]{1, 0, 0};
            case NORTH -> new int[]{-1, 0, 0};
            case EAST -> new int[]{0, 0, -1};
            case WEST -> new int[]{0, 0, 1};
            default -> new int[]{1, 0, 0};
        };
    }
    /** Texture-up of the tile, in world axes. */
    static int[] vAxis(BlockFace f) {
        return switch (f) {
            case UP -> new int[]{0, 0, -1};
            case DOWN -> new int[]{0, 0, 1};
            default -> new int[]{0, 1, 0};
        };
    }
    static int axisOf(int[] n) { return n[0] != 0 ? 0 : n[1] != 0 ? 1 : 2; }

    /** The display rotation that lays the flat model on the face: model X -> U, model Y -> V, model Z -> normal. (The
     *  item display renderer turns the item 180 degrees about Y before drawing; the model's north face is the visible one,
     *  textured so it reads right that way.) */
    static Quaternionf frame(BlockFace f) {
        int[] u = uAxis(f), v = vAxis(f), n = normal(f);
        Matrix3f m = new Matrix3f(u[0], u[1], u[2], v[0], v[1], v[2], n[0], n[1], n[2]);   // column-major: columns = U, V, n
        return new Quaternionf().setFromNormalized(m);
    }


    // ------------------------------------------------------------------ world changes

    /** A block changed: decals lying on it, or covered by a block now in front of them, are removed. */
    private void blockChanged(Block b) {
        if (decals.isEmpty()) return;
        UUID w = b.getWorld().getUID();
        List<Decal> drop = new ArrayList<>();
        for (Decal d : decals.values()) {
            if (!d.world.equals(w)) continue;
            boolean on = d.bx == b.getX() && d.by == b.getY() && d.bz == b.getZ();
            boolean covered = d.fx == b.getX() && d.fy == b.getY() && d.fz == b.getZ();
            if (on || covered) drop.add(d);
        }
        for (Decal d : drop) retire(d, false);
    }

    @EventHandler(ignoreCancelled = true) public void onBreak(BlockBreakEvent e) { blockChanged(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void onPlace(BlockPlaceEvent e) { blockChanged(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void onBurn(BlockBurnEvent e) { blockChanged(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void onFade(BlockFadeEvent e) { blockChanged(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void onExplode(BlockExplodeEvent e) { for (Block b : e.blockList()) blockChanged(b); }
    @EventHandler(ignoreCancelled = true) public void onEntityExplode(EntityExplodeEvent e) { for (Block b : e.blockList()) blockChanged(b); }
    @EventHandler(ignoreCancelled = true) public void onPiston(BlockPistonExtendEvent e) { blockChanged(e.getBlock()); for (Block b : e.getBlocks()) { blockChanged(b); blockChanged(b.getRelative(e.getDirection())); } }
    @EventHandler(ignoreCancelled = true) public void onPistonBack(BlockPistonRetractEvent e) { blockChanged(e.getBlock()); for (Block b : e.getBlocks()) { blockChanged(b); blockChanged(b.getRelative(e.getDirection())); } }
    @EventHandler public void onWorldUnload(WorldUnloadEvent e) {
        UUID w = e.getWorld().getUID();
        for (Decal d : new ArrayList<>(decals.values())) if (d.world.equals(w)) { retire(d, false); if (d.disp != null) d.disp.remove(); }
        idle.removeIf(id -> { Entity en = Bukkit.getEntity(id); if (en == null) return true; if (en.getWorld().getUID().equals(w)) { en.remove(); return true; } return false; });
    }

    /** Remove every decal and every pooled display (the plugin keeps running). */
    public void clearDecals() {
        for (Decal d : new ArrayList<>(decals.values())) { if (d.disp != null) d.disp.remove(); }
        decals.clear(); puddleIndex.clear();
        for (UUID id : idle) { Entity e = Bukkit.getEntity(id); if (e != null) e.remove(); }
        idle.clear();
        for (World w : plugin.getServer().getWorlds()) for (Entity e : w.getEntitiesByClass(ItemDisplay.class)) if (e.getScoreboardTags().contains(TAG)) e.remove();
    }

    /** Remove everything and stop the tick (disable). */
    public void clearAll() {
        clearDecals();
        if (ticker != null) { ticker.cancel(); ticker = null; }
        if (bleeder != null) { bleeder.cancel(); bleeder = null; }
        bleedUntil.clear();
    }

    // ------------------------------------------------------------------ the pack: stage models per style

    /** custom_model_data string of a wall stage model: blood/wall_5 (default style), blood/fresh/wall_5 ... (floor puddles are procedural: puddleKey) */
    public static String modelName(String style, boolean wall, int stage) {
        String s = style == null || style.isEmpty() || style.equals("default") ? "" : style + "/";
        return MODEL_DIR + s + (wall ? "wall_" : "floor_") + stage;
    }
    /** Where an artist's own texture of a stage lives: models/blood/&lt;style&gt;/&lt;floor|wall&gt;_&lt;stage&gt;.png. */
    public static java.io.File textureFile(java.io.File modelsDir, String style, boolean wall, int stage) {
        return new java.io.File(new java.io.File(new java.io.File(modelsDir, "blood"), style), (wall ? "wall_" : "floor_") + stage + ".png");
    }

    /** The generated texture of a wall stage: 16 px wide, WALL_H[stage-1] px tall. An impact blob at the top, a streak
     *  running down to a rounded drop at the bottom edge of the image, a second thinner trail from stage 3. */
    public static byte[] wallPng(int stage, long seed, Style style) throws IOException {
        if (style == null) style = BUILTIN.get("default");
        stage = Math.max(1, Math.min(WALL_STAGES, stage));
        int W = 16, H = WALL_H[stage - 1];
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
        double[] ring = noiseRing(seed, 16);
        double bx = 8, by = Math.min(5.5, H * 0.35), br = 4.2;
        double dropY = H - 2.6;
        for (int py = 0; py < H; py++) for (int px = 0; px < W; px++) {
            double x = px + 0.5, y = py + 0.5, h = hash(px, py, seed);
            double dx = x - bx, dy = y - by, ang = Math.atan2(dy, dx);
            boolean inside = Math.hypot(dx, dy) <= br * (1 + 0.18 * ringAt(ring, ang));
            double toRim = br - Math.hypot(dx, dy);
            if (H > 16) {
                // the main streak: 3 px at the blob, thinning to 2, wandering a little, ending in a round drop
                double sx = 8 + Math.sin(y * 0.35 + seed) * 0.7;
                double halfW = y < dropY - 2 ? 1.6 - 0.5 * (y - by) / Math.max(1, H) : 1.9 - Math.max(0, (y - (dropY - 2))) * 0.0;
                if (y > by && y <= dropY && Math.abs(x - sx) <= Math.max(1.25, halfW)) inside = true;
                if (Math.hypot(x - sx, y - dropY) <= 2.1) inside = true;
                if (stage >= 3) {
                    double tx = 4.6 + Math.sin(y * 0.5 + seed * 0.3) * 0.5, tEnd = H * (stage >= 5 ? 0.78 : 0.6);
                    if (y > by + 1 && y <= tEnd && Math.abs(x - tx) <= 0.9) inside = true;
                    if (Math.hypot(x - tx, y - tEnd) <= 1.4) inside = true;
                }
            }
            int argb = 0;
            if (inside) {
                double shade = 0.82 + 0.18 * h, rim = toRim < 0 ? 1 : (toRim < 1.2 ? 0.75 + 0.25 * toRim / 1.2 : 1);
                double gloss = style.shine() > 0 && h > 0.88 ? 1 + style.shine() : 1;
                int r = (int) (style.poolR() * shade * rim * gloss), g = (int) (style.poolG() * shade * (gloss > 1 ? 1 + style.shine() * 0.8 : 1)), b = (int) (style.poolB() * shade * (gloss > 1 ? 1 + style.shine() * 0.8 : 1));
                int a = style.poolAlpha();
                if (style.shine() < 0 && h > 0.35 && h < 0.35 - style.shine() * 0.5) a -= 90;
                argb = (clamp(a) << 24) | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
            } else if (Math.hypot(dx, dy) < br * 1.7 && h < style.spatter() * 0.8 && py > 0) {
                argb = (190 << 24) | (clamp((int) (style.splatR() * 0.93)) << 16) | (clamp((int) (style.splatG() * 0.9)) << 8) | clamp((int) (style.splatB() * 0.9));
            }
            img.setRGB(px, py, argb);
        }
        return png(img);
    }

    private static byte[] png(BufferedImage img) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
    private static double[] noiseRing(long seed, int n) {
        double[] r = new double[n];
        for (int i = 0; i < n; i++) r[i] = hash(i, 91, seed) * 2 - 1;
        return r;
    }
    /** Smooth periodic value noise over an angle (radians). */
    private static double ringAt(double[] ring, double ang) {
        double u = (ang / (2 * Math.PI) + 1) % 1.0 * ring.length;
        int i = (int) Math.floor(u), j = (i + 1) % ring.length;
        double f = u - i, s = f * f * (3 - 2 * f);
        return ring[i % ring.length] * (1 - s) + ring[j] * s;
    }
    private static double wrap(double a) { while (a > Math.PI) a -= 2 * Math.PI; while (a < -Math.PI) a += 2 * Math.PI; return a; }
    private static double hash(int x, int y, long seed) {
        long h = x * 374761393L + y * 668265263L + seed * 2246822519L;
        h = (h ^ (h >>> 13)) * 1274126177L;
        return ((h ^ (h >>> 16)) & 0xFFFFFF) / (double) 0x1000000;
    }
    private static int clamp(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
}
