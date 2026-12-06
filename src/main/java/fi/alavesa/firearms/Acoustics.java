package fi.alavesa.firearms;

import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Where a shot is fired decides how it sounds (0.38). A fan of short rays from the shooter's eye (straight up, four
 * at 45 degrees up, eight level) finds how much of the surroundings is wall and ceiling within {@code acoustics.probe-range}
 * blocks: the share that hits is the <b>enclosure</b> (0 = open sky all round, 1 = a closed room). Indoors (enclosure at
 * or above {@code acoustics.indoor-threshold}) the gun plays its <b>reverb</b> variant - the sound {@code <id>_reverb} the
 * pack carries (an .ogg of that name next to the original, or the one /firearms pack rendered with ffmpeg) - and outdoors
 * the plain one. A sound with no reverb variant (a vanilla id) gets the poor man's room instead: one or two quiet,
 * slightly lower echoes a few ticks later, scaled by the enclosure. The probe is cached per player for a few ticks.
 */
final class Acoustics {
    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final Map<UUID, double[]> cache = new HashMap<>();   // player -> {tick, enclosure}

    Acoustics(FirearmsPlugin plugin, Registry registry) { this.plugin = plugin; this.registry = registry; }

    private boolean enabled() { return plugin.getConfig().getBoolean("acoustics.enabled", true); }

    /** 0..1: how enclosed the space around this player's head is (see the class comment). */
    double enclosure(Player p) {
        int now = plugin.getServer().getCurrentTick();
        double[] c = cache.get(p.getUniqueId());
        if (c != null && now - c[0] < plugin.getConfig().getInt("acoustics.cache-ticks", 10)) return c[1];
        double e = probe(p.getEyeLocation(), plugin.getConfig().getDouble("acoustics.probe-range", 12), plugin.getConfig().getDouble("acoustics.ceiling-weight", 2.0));
        cache.put(p.getUniqueId(), new double[]{now, e});
        return e;
    }

    /** The enclosure of a point: weighted share of probe rays that hit a block within `range`. Pure geometry, unit tested. */
    static double probe(Location eye, double range, double ceilingWeight) {
        World w = eye.getWorld();
        if (w == null) return 0;
        double hits = 0, total = 0;
        // straight up: the ceiling, weighted (a roof is what makes a room ring)
        total += ceilingWeight; if (ray(w, eye, new Vector(0, 1, 0), range)) hits += ceilingWeight;
        // four rays 45 degrees up, eight level
        for (int i = 0; i < 4; i++) { double a = Math.PI / 4 + i * Math.PI / 2; total += 1; if (ray(w, eye, new Vector(Math.cos(a) * 0.707, 0.707, Math.sin(a) * 0.707), range)) hits++; }
        for (int i = 0; i < 8; i++) { double a = i * Math.PI / 4; total += 1; if (ray(w, eye, new Vector(Math.cos(a), 0, Math.sin(a)), range)) hits++; }
        return total <= 0 ? 0 : hits / total;
    }

    private static boolean ray(World w, Location from, Vector dir, double range) {
        try {
            RayTraceResult r = w.rayTraceBlocks(from, dir, range, FluidCollisionMode.NEVER, true);
            return r != null && r.getHitBlock() != null;
        } catch (Exception e) { return false; }
    }

    boolean indoors(Player p) { return enabled() && enclosure(p) >= plugin.getConfig().getDouble("acoustics.indoor-threshold", 0.5); }

    /** The id to play for this sound here: the reverb variant indoors when the pack has one, else the sound itself. */
    String variant(Player p, String id) {
        if (!enabled() || id == null || id.isEmpty() || !indoors(p)) return id;
        String rv = id + "_reverb";
        return registry.hasSound(rv) ? rv : id;
    }

    /** Play a gunshot (or any gun sound) from the shooter with the room taken into account. */
    void play(Player shooter, Location at, String id, float volume, float pitch) {
        if (id == null || id.isEmpty()) return;
        World w = at.getWorld();
        if (!enabled()) { w.playSound(at, id, volume, pitch); return; }
        double e = enclosure(shooter);
        boolean in = e >= plugin.getConfig().getDouble("acoustics.indoor-threshold", 0.5);
        String rv = id + "_reverb";
        if (in && registry.hasSound(rv)) { w.playSound(at, rv, volume, pitch); return; }
        w.playSound(at, id, volume, pitch);
        if (!in || !plugin.getConfig().getBoolean("acoustics.fallback-echo", true)) return;
        // no rendered reverb for this sound: a couple of quiet, lower echoes stand in, louder the more enclosed the room
        float g = (float) Math.min(1, (e - 0.3) / 0.7);
        int d1 = Math.max(1, plugin.getConfig().getInt("acoustics.echo-ticks", 2));
        var sched = plugin.getServer().getScheduler();
        sched.runTaskLater(plugin, () -> { if (at.isChunkLoaded()) w.playSound(at, id, volume * 0.42f * g, Math.max(0.5f, pitch * 0.92f)); }, d1);
        sched.runTaskLater(plugin, () -> { if (at.isChunkLoaded()) w.playSound(at, id, volume * 0.2f * g, Math.max(0.5f, pitch * 0.85f)); }, d1 * 2L + 1);
    }

    void forget(UUID id) { cache.remove(id); }
}
