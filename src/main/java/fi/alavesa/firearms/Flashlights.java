package fi.alavesa.firearms;

import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Flashlights (0.38): a guns.yml entry with {@code kind: flashlight}. It is drawn and animated exactly like a gun - the
 * display rig, the walk / run sway and camera lead, the model's own walk / run / idle loops - and left-click switches it
 * on and off instead of firing. While on:
 * <ul>
 * <li>the world is lit by client-side LIGHT blocks (nothing is placed on the server): the beam is cast from the model's
 *     {@code barrel} locator (or guns.yml muzzle) along a <b>smoothed</b> look direction - the beam swings a little behind
 *     a turn and settles ({@code light.smoothing-ticks}), the way a real torch beam lags the hand - and the air cell just
 *     before what it hits gets light {@code light.level}, falling off with the distance; a cross of cells around it on the
 *     struck face spills, and one or two cells along the beam light the air near the torch. Only air cells; every change is
 *     sent to the players in range and undone when the beam moves on, the light goes off, or the holder leaves;</li>
 * <li>the model's {@code beam} parts (a translucent cone, if the .bbmodel has one) are shown full bright and its {@code lens}
 *     parts lit ({@link DisplayRig#lamp});</li>
 * <li>a post effect darkens the edge of the holder's own view a little and warms the centre ({@link FlashlightPostFx}).</li>
 * </ul>
 */
public final class Flashlights {
    private final FirearmsPlugin plugin;
    private final Registry registry;

    private static final class St {
        boolean on; Vector dir; int toggled = -1000; boolean post;
        final Map<Location, Integer> lit = new LinkedHashMap<>();        // cell -> level shown
        final Map<Location, Set<UUID>> viewers = new HashMap<>();        // cell -> who saw it
    }
    private final Map<UUID, St> states = new HashMap<>();

    public Flashlights(FirearmsPlugin plugin, Registry registry) { this.plugin = plugin; this.registry = registry; }

    public boolean on(Player p) { St s = states.get(p.getUniqueId()); return s != null && s.on; }

    private double cfg(GunType g, String key, double def) {
        ConfigurationSection s = g == null ? null : g.light();
        if (s != null && s.contains(key)) return s.getDouble(key);
        return plugin.getConfig().getDouble("flashlight." + key, def);
    }
    private boolean cfgBool(GunType g, String key, boolean def) {
        ConfigurationSection s = g == null ? null : g.light();
        if (s != null && s.contains(key)) return s.getBoolean(key);
        return plugin.getConfig().getBoolean("flashlight." + key, def);
    }

    /** Left-click: on / off (debounced - a held trigger is a stream of swings). */
    void toggle(Player p, GunType g) {
        St st = states.computeIfAbsent(p.getUniqueId(), k -> new St());
        int now = plugin.getServer().getCurrentTick();
        if (now - st.toggled < 6) return;
        st.toggled = now;
        set(p, g, !st.on);
    }

    void set(Player p, GunType g, boolean on) {
        St st = states.computeIfAbsent(p.getUniqueId(), k -> new St());
        if (st.on == on) return;
        st.on = on;
        String snd = g != null && g.sound() != null && !g.sound().isEmpty() && !g.sound().startsWith("minecraft:") ? g.sound() : plugin.getConfig().getString("flashlight.sound", "minecraft:block.lever.click");
        p.getWorld().playSound(p.getLocation(), snd, 0.6f, on ? 1.4f : 1.1f);
        if (plugin.rig() != null) plugin.rig().lamp(p, on);
        boolean wantPost = on && cfgBool(g, "post-effect", true) && PostEffects.available();
        if (wantPost != st.post) { st.post = wantPost; PostEffects.set(p, FlashlightPostFx.ID, wantPost); }
        if (!on) { st.dir = null; clear(p, st); }
    }

    /** Every tick: the beam of every lit flashlight. */
    public void tick() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            St st = states.get(p.getUniqueId());
            GunType g = registry.gunOf(p.getInventory().getItemInMainHand());
            boolean holds = g != null && g.isFlashlight() && p.getGameMode() != org.bukkit.GameMode.SPECTATOR;
            if (!holds) { if (st != null && st.on) set(p, g, false); continue; }
            if (st == null || !st.on) continue;
            beam(p, g, st);
        }
    }

    private void beam(Player p, GunType g, St st) {
        World w = p.getWorld();
        Location eye = p.getEyeLocation();
        Vector look = eye.getDirection();
        double k = ComposableWeaponAnimator.smoothing(cfg(g, "smoothing-ticks", 3));
        if (st.dir == null) st.dir = look.clone();
        else { st.dir.add(look.clone().subtract(st.dir).multiply(k)); if (st.dir.lengthSquared() < 1e-9) st.dir = look.clone(); else st.dir.normalize(); }
        WeaponBallisticsOriginSolver.Origin o = plugin.origins() != null ? plugin.origins().barrel(p, g) : null;
        Location from = o != null ? o.point() : eye.clone();
        double range = Math.max(2, cfg(g, "range", 24));
        int level = (int) Math.max(1, Math.min(15, Math.round(cfg(g, "level", 15))));
        RayTraceResult hit = w.rayTraceBlocks(from, st.dir, range, FluidCollisionMode.NEVER, true);
        double d = hit != null ? hit.getHitPosition().distance(from.toVector()) : range;
        Map<Location, Integer> want = new LinkedHashMap<>();
        // the spot: the air cell just before the struck face (or the end of the beam in the open)
        Location end = hit != null ? hit.getHitPosition().toLocation(w).subtract(st.dir.clone().multiply(0.3)) : from.clone().add(st.dir.clone().multiply(range - 0.5));
        double falloff = 1 - Math.pow(Math.min(1, d / range), 2) * cfg(g, "falloff", 0.5);
        int spot = (int) Math.max(1, Math.round(level * falloff));
        add(want, end.getBlock(), spot);
        if (hit != null && hit.getHitBlockFace() != null && cfgBool(g, "spill", true)) {
            // a cross of neighbours on the struck face: the beam's pool of light
            BlockFace f = hit.getHitBlockFace();
            Block centre = end.getBlock();
            int sp = Math.max(1, spot - (int) Math.round(cfg(g, "spill-drop", 4)));
            for (BlockFace n : around(f)) add(want, centre.getRelative(n), sp);
        }
        // the air along the beam near the torch: lights the floor and walls the holder walks past
        if (cfgBool(g, "trail", true)) {
            double t1 = Math.min(2.5, d * 0.35), t2 = d * 0.6;
            if (d > 1.5) add(want, from.clone().add(st.dir.clone().multiply(t1)).getBlock(), Math.max(1, (int) Math.round(level * 0.6)));
            if (d > 6) add(want, from.clone().add(st.dir.clone().multiply(t2)).getBlock(), Math.max(1, (int) Math.round(level * 0.7 * falloff)));
        }
        apply(p, st, want, cfg(g, "view-range", 48));
    }

    private static BlockFace[] around(BlockFace f) {
        return switch (f) {
            case UP, DOWN -> new BlockFace[]{BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST};
            case NORTH, SOUTH -> new BlockFace[]{BlockFace.UP, BlockFace.DOWN, BlockFace.EAST, BlockFace.WEST};
            default -> new BlockFace[]{BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH};
        };
    }

    private void add(Map<Location, Integer> want, Block b, int level) {
        if (!b.getType().isAir()) return;
        if (plugin.trigger() != null && plugin.trigger().isEnvelopeCell(b.getLocation())) return;   // the trigger's client-side cell lives there
        want.merge(b.getLocation(), level, Math::max);
    }

    /** Send the difference between what is lit and what should be: new / changed cells as LIGHT, gone ones restored. */
    private void apply(Player holder, St st, Map<Location, Integer> want, double viewRange) {
        List<Player> near = new ArrayList<>();
        double r2 = viewRange * viewRange;
        for (Player v : holder.getWorld().getPlayers()) if (v.getLocation().distanceSquared(holder.getLocation()) <= r2) near.add(v);
        // gone
        for (var it = st.lit.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (want.containsKey(e.getKey()) && want.get(e.getKey()).equals(e.getValue())) continue;
            restore(e.getKey(), st.viewers.remove(e.getKey()));
            it.remove();
        }
        // new / changed
        int budget = plugin.getConfig().getInt("flashlight.max-cells-per-tick", 8);
        for (var e : want.entrySet()) {
            if (st.lit.containsKey(e.getKey())) continue;
            if (budget-- <= 0) break;
            Location cell = e.getKey();
            if (!cell.isChunkLoaded() || !cell.getBlock().getType().isAir()) continue;
            BlockData light = Material.LIGHT.createBlockData();
            if (light instanceof Levelled lv) lv.setLevel(Math.max(1, Math.min(15, e.getValue())));
            Set<UUID> seen = new HashSet<>();
            for (Player v : near) { v.sendBlockChange(cell, light); seen.add(v.getUniqueId()); }
            st.lit.put(cell, e.getValue());
            st.viewers.put(cell, seen);
        }
    }

    private void restore(Location cell, Set<UUID> viewers) {
        if (viewers == null || !cell.isChunkLoaded()) return;
        BlockData real = cell.getBlock().getBlockData();
        for (UUID id : viewers) { Player v = plugin.getServer().getPlayer(id); if (v != null && v.isOnline() && v.getWorld() == cell.getWorld()) v.sendBlockChange(cell, real); }
    }

    private void clear(Player p, St st) {
        for (var e : new ArrayList<>(st.lit.keySet())) restore(e, st.viewers.remove(e));
        st.lit.clear();
    }

    public void forget(Player p) {
        St st = states.remove(p.getUniqueId());
        if (st == null) return;
        clear(p, st);
        if (st.post && p.isOnline()) PostEffects.set(p, FlashlightPostFx.ID, false);
    }

    public void clearAll() { for (Player p : plugin.getServer().getOnlinePlayers()) forget(p); states.clear(); }
}
