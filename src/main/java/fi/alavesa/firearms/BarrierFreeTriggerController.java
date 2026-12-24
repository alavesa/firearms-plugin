package fi.alavesa.firearms;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hold-to-fire without barrier blocks: a deterministic trigger state machine fed by the client's own mining packets,
 * and a zero-collision client-side "envelope" that keeps those packets coming.
 * <p>
 * <b>What the client sends.</b> A Minecraft client reports a held left button only while it is MINING a block under the
 * crosshair (verified in the 26.3 client: {@code Minecraft.continueAttack} calls {@code continueDestroyBlock} and sends
 * a punch packet every tick only for a {@code BLOCK} hit; air and entities get one packet per press and nothing while the
 * button stays down). Mining starts with {@code START_DESTROY_BLOCK} (a left click on the block), is sustained by one
 * swing per tick, and ends with {@code ABORT_DESTROY_BLOCK} the moment the button is released or the crosshair leaves
 * the block. Those three are the press / sustain / release of the {@link Trigger} below; a hotbar change, a dropped
 * item, an opened inventory, death and quitting are hard releases.
 * <p>
 * <b>The envelope.</b> So that there is always a block under the crosshair, the player is shown - client side only, by
 * block-change packets, never in the world - a block with a full outline shape but <i>no collision box</i>: a multiface
 * block (sculk vein by default: {@code hold.block}) with all faces set is a hollow cube the raycast hits from outside
 * while players and bullets pass through it (the solid {@code BARRIER} of 0.33 pushed players and forced the crawl
 * pose when it got too close; it is still available as {@code hold.block: barrier}). The pack hides the block's model
 * and silences its hit sound ({@code hold.hide-block}: every block of that kind on the server becomes invisible, which
 * is why the default is the deep-dark sculk vein and not glow lichen). Two placements ({@code hold.mode}):
 * <ul>
 * <li>{@code ahead} (default): a 3x3x3 cluster {@code hold.distance} blocks out on the crosshair plus clusters along the
 *     arc a turning crosshair will sweep (the 0.33 placement), re-sent every {@code hold.refresh-ticks}. A nearer real block
 *     is mined instead (nothing breaks: block break speed is zero), an entity under the crosshair gets a cell just in
 *     front of it (the client picks entities over farther blocks). The only visible trace is the thin outline of a
 *     one-block face 7 blocks out.</li>
 * <li>{@code shell}: the 26 blocks around the player's eye block (radius {@code hold.shell-radius}) with their OUTWARD
 *     faces set - a closed envelope 1-2 blocks out that a crosshair cannot miss however fast it flicks, and a target
 *     nearer than the shell cannot be held on. Its outline would be drawn across the whole screen, so the pack then also
 *     carries a lines shader that clips outlines nearer than 2.6 blocks ({@code hold.shell-hide-outline}).</li>
 * </ul>
 * <b>Attributes while a gun is held</b> ({@link #poll}): {@code BLOCK_BREAK_SPEED} x 0 (no cracks, no particles, nothing
 * ever breaks - replaces the hidden Mining Fatigue of 0.33, still available as {@code hold.mining-fatigue}), the block
 * reach bonus for the far cluster, the weight slow-down and the huge attack speed that stops the held item dipping.
 * <p>
 * Right-click hold is NOT a consumable: the 26.3 client ignores every attack click while an item is in use
 * ({@code Minecraft.handleKeybinds} consumes them, {@code continueAttack} returns while {@code isUsingItem}), so a
 * consumable gun could not fire while aiming. The charged crossbow never starts a use, the client re-sends the use
 * packet every 4 ticks while the button is down, and {@link FireController} reads that stream with a short timeout.
 */
public final class BarrierFreeTriggerController implements Listener {

    /** The trigger of one player, as a pure state machine (ticks in, held out). */
    static final class Trigger {
        boolean holding;
        int pressTick = -1000, sustainTick = -1000, abortTick = -1000;

        /** START_DESTROY_BLOCK / a left click: the button went down this tick. */
        void press(int tick) { holding = true; pressTick = tick; sustainTick = tick; }
        /** A swing: the button is still down this tick (a swing with no press before it counts as the press). */
        void sustain(int tick) { if (!holding) press(tick); else sustainTick = tick; }
        /** ABORT_DESTROY_BLOCK: the client stopped mining - released, or the crosshair left the block for a moment. */
        void abort(int tick) { abortTick = tick; }
        /** A hard release: hotbar change, drop, inventory, death, quit. */
        void release() { holding = false; }

        /**
         * Is the trigger held this tick? Held while the swings keep coming; after they stop, for {@code momentumTicks} more
         * (a lag gap) - but only {@code abortGraceTicks} after an ABORT, which is the client's own word that it stopped.
         */
        boolean held(int now, int momentumTicks, int abortGraceTicks) {
            if (!holding) return false;
            if (now - sustainTick > Math.max(0, momentumTicks)) { holding = false; return false; }
            if (abortTick >= sustainTick && now - abortTick >= Math.max(0, abortGraceTicks)) { holding = false; return false; }
            return true;
        }
    }

    enum Mode { AHEAD, SHELL, OFF }

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final Map<UUID, Trigger> triggers = new ConcurrentHashMap<>();
    private final Map<UUID, Map<Location, Integer>> cells = new ConcurrentHashMap<>();
    private final Map<UUID, Vector> lastDir = new ConcurrentHashMap<>();
    private final Map<UUID, Location> lastEyeBlock = new ConcurrentHashMap<>();
    private final NamespacedKey reachKey, weightKey, atkKey, breakKey;
    private int tick = 0;

    public BarrierFreeTriggerController(FirearmsPlugin plugin, Registry registry) {
        this.plugin = plugin;
        this.registry = registry;
        this.reachKey = new NamespacedKey(plugin, "block_reach");
        this.weightKey = new NamespacedKey(plugin, "weight");
        this.atkKey = new NamespacedKey(plugin, "attack_speed");
        this.breakKey = new NamespacedKey(plugin, "no_break");
    }

    // ------------------------------------------------------------------ the trigger

    Trigger trigger(Player p) { return triggers.computeIfAbsent(p.getUniqueId(), k -> new Trigger()); }

    /** A left click / START_DESTROY arrived (FireController.onInteract). */
    public void press(Player p) { trigger(p).press(plugin.getServer().getCurrentTick()); }
    /** A swing arrived (FireController.onSwing). */
    public void sustain(Player p) { trigger(p).sustain(plugin.getServer().getCurrentTick()); }
    /** Is this player's trigger held right now? */
    public boolean held(Player p) {
        Trigger t = triggers.get(p.getUniqueId());
        return t != null && t.held(plugin.getServer().getCurrentTick(), plugin.getConfig().getInt("hold.momentum-ticks", 3), plugin.getConfig().getInt("hold.abort-grace-ticks", 2));
    }
    /** Ticks since the trigger was last confirmed down (a swing), or a large number. */
    public int sinceSustain(Player p) { Trigger t = triggers.get(p.getUniqueId()); return t == null ? 100000 : plugin.getServer().getCurrentTick() - t.sustainTick; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAbort(BlockDamageAbortEvent e) {
        if (registry.gunOf(e.getPlayer().getInventory().getItemInMainHand()) == null) return;
        trigger(e.getPlayer()).abort(plugin.getServer().getCurrentTick());
    }
    @EventHandler public void onHeld(PlayerItemHeldEvent e) { release(e.getPlayer()); }
    @EventHandler public void onDrop(PlayerDropItemEvent e) { release(e.getPlayer()); }
    @EventHandler public void onInventory(InventoryOpenEvent e) { if (e.getPlayer() instanceof Player p) release(p); }
    @EventHandler public void onDeath(PlayerDeathEvent e) { release(e.getEntity()); }
    @EventHandler public void onQuit(PlayerQuitEvent e) { forget(e.getPlayer().getUniqueId()); }

    private void release(Player p) { Trigger t = triggers.get(p.getUniqueId()); if (t != null) t.release(); }

    // ------------------------------------------------------------------ the envelope

    Mode mode() {
        String m = plugin.getConfig().getString("hold.mode", "ahead").trim().toLowerCase(Locale.ROOT);
        if (m.equals("shell") || m.equals("envelope") || m.equals("head")) return Mode.SHELL;
        if (m.equals("off") || m.equals("none") || m.equals("false") || plugin.getConfig().getDouble("hold.distance", 7.0) <= 0 && m.equals("ahead")) return Mode.OFF;
        return Mode.AHEAD;
    }

    /** The block shown client side: a multiface block (zero collision) or the barrier. */
    Material holdBlock() {
        String name = plugin.getConfig().getString("hold.block", "sculk_vein").trim().toUpperCase(Locale.ROOT);
        try { Material m = Material.valueOf(name); if (m.isBlock()) return m; } catch (IllegalArgumentException ignored) { }
        return Material.SCULK_VEIN;
    }

    /** True when the configured block is a multiface block (faces chosen per cell), false for a plain solid one. */
    boolean multiface() { return holdBlock().createBlockData() instanceof MultipleFacing; }

    /** The block data of one cell: for a multiface block the given faces (all six = a hollow cube). */
    BlockData cellData(Set<BlockFace> faces) {
        BlockData d = holdBlock().createBlockData();
        if (d instanceof MultipleFacing mf) for (BlockFace f : mf.getAllowedFaces()) mf.setFace(f, faces == null || faces.contains(f));
        return d;
    }

    static final Set<BlockFace> ALL_FACES = Set.of(BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST);

    /** Every tick: keep each auto-gun holder's envelope where it has to be. */
    public void tick() {
        tick++;
        if (tick % 10 == 0) for (Player p : plugin.getServer().getOnlinePlayers()) bounceOffhandGun(p, registry);   // safety net for every path
        Mode mode = mode();
        int refresh = Math.max(1, plugin.getConfig().getInt("hold.refresh-ticks", 2));
        boolean refreshNow = tick % refresh == 0;
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            ItemStack held = p.getInventory().getItemInMainHand();
            GunType gun = registry.gunOf(held);
            boolean auto = gun != null && !gun.isFlashlight() && registry.isAuto(held, gun) && !gun.rhythm() && mode != Mode.OFF && !p.isDead() && p.isValid();
            Map<Location, BlockData> want = new HashMap<>();
            int linger;
            if (auto && mode == Mode.SHELL) { shell(want, p); linger = 0; lastDir.remove(id); }
            else if (auto) linger = ahead(want, p);
            else { linger = 0; lastDir.remove(id); lastEyeBlock.remove(id); }
            Map<Location, Integer> mine = cells.get(id);
            if (mine != null) mine.keySet().removeIf(c -> c.getWorld() != p.getWorld());   // the client dropped the old world with its cells
            if (mine == null) {
                if (want.isEmpty()) continue;
                mine = new HashMap<>();
                cells.put(id, mine);
            }
            Map<Location, BlockData> send = new HashMap<>();
            for (var w : want.entrySet()) {
                // re-sent every `refresh` ticks, not only when new: a cell the server overwrote with the real block (spawn
                // protection, a protection plugin cancelling the click) is back before the client misses more than a shot
                if (!mine.containsKey(w.getKey()) || refreshNow) send.put(w.getKey(), w.getValue());
                mine.put(w.getKey(), tick);
            }
            Map<Location, BlockData> restore = new HashMap<>();
            for (var it = mine.entrySet().iterator(); it.hasNext(); ) {
                var en = it.next();
                if (en.getValue() != tick && tick - en.getValue() > linger) {
                    Location c = en.getKey();
                    if (c.getWorld() != null && c.isChunkLoaded()) restore.put(c, c.getBlock().getBlockData());
                    it.remove();
                }
            }
            if (!send.isEmpty()) p.sendMultiBlockChange(send);
            if (!restore.isEmpty()) p.sendMultiBlockChange(restore);
            if (mine.isEmpty()) cells.remove(id);
        }
    }

    /** Shell mode: the blocks around the eye block, each with the faces that point away from the player set. */
    private void shell(Map<Location, BlockData> want, Player p) {
        int r = Math.max(1, Math.min(3, plugin.getConfig().getInt("hold.shell-radius", 1)));
        Location eye = p.getEyeLocation();
        Block centre = eye.getBlock();
        lastEyeBlock.put(p.getUniqueId(), centre.getLocation());
        World w = p.getWorld();
        for (int dx = -r; dx <= r; dx++) for (int dy = -r; dy <= r; dy++) for (int dz = -r; dz <= r; dz++) {
            if (Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz))) != r) continue;   // the outer layer only
            Block b = centre.getRelative(dx, dy, dz);
            if (b.getY() < w.getMinHeight() || b.getY() >= w.getMaxHeight() || !b.getType().isAir()) continue;   // a real block there is mined instead
            Set<BlockFace> faces = new HashSet<>();
            if (dx == r) faces.add(BlockFace.EAST); if (dx == -r) faces.add(BlockFace.WEST);
            if (dy == r) faces.add(BlockFace.UP); if (dy == -r) faces.add(BlockFace.DOWN);
            if (dz == r) faces.add(BlockFace.SOUTH); if (dz == -r) faces.add(BlockFace.NORTH);
            want.put(b.getLocation(), cellData(faces));
        }
    }

    /** Ahead mode: the 0.33 cluster placement. Returns how long cells linger after the crosshair leaves them. */
    private int ahead(Map<Location, BlockData> want, Player p) {
        UUID id = p.getUniqueId();
        double maxDist = plugin.getConfig().getDouble("hold.distance", 7.0);
        double baseLead = plugin.getConfig().getDouble("hold.lead", 3.0);
        int baseLinger = plugin.getConfig().getInt("hold.linger-ticks", 3);
        int pingTicks = Math.min(10, (int) Math.ceil(Math.max(0, p.getPing()) / 50.0));   // the client is this far ahead of us
        double lead = baseLead > 0 ? baseLead + pingTicks : 0;
        BlockData fake = cellData(ALL_FACES);
        Set<Location> spots = new HashSet<>();
        Vector dir = p.getEyeLocation().getDirection();
        Vector prev = lastDir.put(id, dir.clone());
        addCluster(spots, p, dir, maxDist, pingTicks);
        if (prev != null && lead > 0) {
            // where the crosshair will be `lead` ticks from now at this turn rate, and every ~2 blocks of arc between
            // (a single cluster at the end left a gap the crosshair fell through on a fast flick)
            Vector pred = dir.clone().add(dir.clone().subtract(prev).multiply(lead));
            if (pred.lengthSquared() > 1e-6 && pred.normalize().dot(dir) < 0.999) {
                double arc = Math.acos(Math.max(-1, Math.min(1, pred.dot(dir)))) * maxDist;
                int steps = Math.min(6, Math.max(1, (int) Math.ceil(arc / 2.0)));
                for (int k = 1; k <= steps; k++) {
                    double t = (double) k / steps;
                    addCluster(spots, p, dir.clone().multiply(1 - t).add(pred.clone().multiply(t)), maxDist, pingTicks);
                }
            }
        }
        for (Location l : spots) want.put(l, fake);
        return baseLinger + pingTicks;
    }

    private void addCluster(Set<Location> out, Player p, Vector dir, double maxDist, int pingTicks) {
        Location center = spot(p, dir, maxDist, pingTicks);
        if (center == null) return;
        // a solid barrier must never touch the player; a zero-collision block may, but a cell at the eye hides the view
        BoundingBox guard = p.getBoundingBox().expand(multiface() ? 0.3 : 1.0, multiface() ? 0.3 : 0.6, multiface() ? 0.3 : 1.0);
        for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
            Block b = center.clone().add(dx, dy, dz).getBlock();
            if (!b.getType().isAir()) continue;
            if (guard.overlaps(BoundingBox.of(b))) continue;
            out.add(b.getLocation());
        }
    }

    /** Where the cluster goes for this look direction, or null for "none" (a real block is there to mine). */
    private Location spot(Player p, Vector dir, double maxDist, int pingTicks) {
        Location eye = p.getEyeLocation();
        Vector eyeV = eye.toVector();
        dir = dir.clone().normalize();
        World w = p.getWorld();
        double limit = maxDist;
        boolean need = true;
        RayTraceResult blockHit = w.rayTraceBlocks(eye, dir, maxDist, org.bukkit.FluidCollisionMode.NEVER, false);
        if (blockHit != null && blockHit.getHitBlock() != null) {
            double bd = blockHit.getHitPosition().distance(eyeV);
            if (bd < limit) {
                if (blockHit.getHitBlock().getType().getHardness() == 0f) {
                    // an insta-break block (grass, flowers...): the cell goes just in front of it - never right at the face
                    limit = bd - 0.3;
                    if (limit < plugin.getConfig().getDouble("hold.min-distance", 3.0)) return null;
                }
                else { limit = bd; need = false; }                                            // the client mines THAT
            }
        }
        RayTraceResult entHit = w.rayTraceEntities(eye, dir, limit, 0.3, e ->
            e != p && pickable(e) && !e.getBoundingBox().contains(eyeV)
            && !(e instanceof Player pl && pl.getGameMode() == org.bukkit.GameMode.SPECTATOR));
        if (entHit != null && entHit.getHitEntity() != null) {
            double ed = entHit.getHitPosition().distance(eyeV);
            // in front of the target by its own reach during our ping: on the client it is already that much nearer, and an
            // entity nearer than the cell wins the crosshair (= no swings at the one you are shooting at)
            double approach = Math.min(1.5, plugin.getConfig().getDouble("hold.entity-lead", 0.3) * (pingTicks + 1));
            if (ed < limit) { limit = Math.max(Math.min(ed - 0.6, 1.2), ed - 0.6 - approach); need = true; }
        }
        if (!need || limit < 1.2) return null;
        return eye.clone().add(dir.clone().multiply(limit)).getBlock().getLocation();
    }

    private static boolean pickable(Entity e) {
        return e instanceof org.bukkit.entity.LivingEntity || e instanceof org.bukkit.entity.Vehicle
            || e instanceof org.bukkit.entity.Hanging || e instanceof org.bukkit.entity.Interaction
            || e instanceof org.bukkit.entity.EnderCrystal;
    }

    // ------------------------------------------------------------------ attributes

    /** Every 5 ticks: block break speed zero, reach bonus (ahead mode), weight (walk speed), attack speed (no dip). */
    public void poll() {
        double reachBonus = plugin.getConfig().getDouble("hold.reach-bonus", 6.0);
        boolean breakZero = plugin.getConfig().getBoolean("hold.break-speed-zero", true);
        boolean fatigue = plugin.getConfig().getBoolean("hold.mining-fatigue", false);
        double perKg = plugin.getConfig().getDouble("weight.speed-per-kg", 0.012);
        boolean noDip = plugin.getConfig().getBoolean("hold.no-dip", true);
        Mode mode = mode();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            ItemStack held = p.getInventory().getItemInMainHand();
            GunType gun = registry.gunOf(held);
            boolean holding = gun != null;
            boolean auto = holding && !gun.isFlashlight() && registry.isAuto(held, gun) && !gun.rhythm();
            modifier(p.getAttribute(Attribute.BLOCK_INTERACTION_RANGE), reachKey, auto && mode == Mode.AHEAD && reachBonus != 0 ? reachBonus : 0, AttributeModifier.Operation.ADD_NUMBER);
            double weight = holding ? -Math.min(0.9, registry.effectiveWeight(held, gun) * perKg) : 0;   // 0.41: attachments weigh too
            modifier(p.getAttribute(Attribute.MOVEMENT_SPEED), weightKey, weight, AttributeModifier.Operation.ADD_SCALAR);
            // No "dip": after a click the client lowers the held item while the melee attack cooldown recovers.
            // A huge attack_speed makes that cooldown instant, so the gun stays up and the fire clip is visible.
            modifier(p.getAttribute(Attribute.ATTACK_SPEED), atkKey, holding && noDip ? 1000.0 : 0, AttributeModifier.Operation.ADD_NUMBER);
            // Block break speed x 0: the client's destroy progress stays 0 for ever - no cracks, no hit particles, nothing
            // breaks, and the mining stream (the held trigger) never ends on its own. The server's own progress is 0 too.
            modifier(p.getAttribute(Attribute.BLOCK_BREAK_SPEED), breakKey, holding && breakZero ? -1.0 : 0, AttributeModifier.Operation.MULTIPLY_SCALAR_1);
            PotionEffect mf = p.getPotionEffect(PotionEffectType.MINING_FATIGUE);
            if (holding && fatigue) {
                if (mf == null || mf.getAmplifier() < 3 || mf.getDuration() < 60)
                    p.addPotionEffect(new PotionEffect(PotionEffectType.MINING_FATIGUE, 200, 3, true, false, false));
            } else if (mf != null && mf.getAmplifier() == 3 && mf.isAmbient()) {
                p.removePotionEffect(PotionEffectType.MINING_FATIGUE);
            }
        }
    }

    private static void modifier(AttributeInstance attr, NamespacedKey key, double value, AttributeModifier.Operation op) {
        if (attr == null) return;
        AttributeModifier existing = attr.getModifier(key);
        if (existing != null && (value == 0 || existing.getAmount() != value)) attr.removeModifier(key);
        if (value != 0 && (existing == null || existing.getAmount() != value))
            attr.addModifier(new AttributeModifier(key, value, op, EquipmentSlotGroup.ANY));
    }

    /** A gun in the off-hand (creative drag, another plugin, a command) goes back into the inventory - never deleted. */
    public static void bounceOffhandGun(Player p, Registry registry) {
        ItemStack off = p.getInventory().getItemInOffHand();
        if (registry.gunOf(off) == null) return;
        p.getInventory().setItemInOffHand(null);
        p.getInventory().addItem(off).values().forEach(l -> p.getWorld().dropItemNaturally(p.getLocation(), l));
        p.updateInventory();
        p.sendActionBar(net.kyori.adventure.text.Component.text("Guns are two-handed - moved back to your inventory.", net.kyori.adventure.text.format.NamedTextColor.GRAY));
    }

    /** One line for /firearms hold and the enable log. */
    public String describe() {
        Mode m = mode();
        return "hold: mode " + m.name().toLowerCase(Locale.ROOT) + ", block " + holdBlock().getKey().getKey() + (multiface() ? " (zero collision)" : " (solid)")
            + (m == Mode.AHEAD ? ", " + plugin.getConfig().getDouble("hold.distance", 7.0) + " blocks out" : m == Mode.SHELL ? ", radius " + plugin.getConfig().getInt("hold.shell-radius", 1) : "")
            + ", momentum " + plugin.getConfig().getInt("hold.momentum-ticks", 3) + "t, abort grace " + plugin.getConfig().getInt("hold.abort-grace-ticks", 2) + "t"
            + (plugin.getConfig().getBoolean("hold.break-speed-zero", true) ? ", block break speed 0" : "");
    }

    /** Cells shown to this player right now (diagnostics). */
    /** Is this block one of the client-side envelope cells of any player right now? (The flashlight never lights those.) */
    public boolean isEnvelopeCell(Location at) {
        for (Map<Location, Integer> m : cells.values()) if (m.containsKey(at)) return true;
        return false;
    }
    public int cellCount(Player p) { Map<Location, Integer> m = cells.get(p.getUniqueId()); return m == null ? 0 : m.size(); }

    /** Restore every client-side cell and drop the attributes (disable / reload). */
    public void clearAll() {
        for (var e : cells.entrySet()) {
            Player p = plugin.getServer().getPlayer(e.getKey());
            if (p == null) continue;
            Map<Location, BlockData> restore = new HashMap<>();
            for (Location c : e.getValue().keySet())
                if (c.getWorld() != null && c.isChunkLoaded()) restore.put(c, c.getBlock().getBlockData());
            if (!restore.isEmpty()) p.sendMultiBlockChange(restore);
        }
        cells.clear();
        lastDir.clear();
        lastEyeBlock.clear();
        triggers.clear();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            modifier(p.getAttribute(Attribute.BLOCK_INTERACTION_RANGE), reachKey, 0, AttributeModifier.Operation.ADD_NUMBER);
            modifier(p.getAttribute(Attribute.MOVEMENT_SPEED), weightKey, 0, AttributeModifier.Operation.ADD_SCALAR);
            modifier(p.getAttribute(Attribute.ATTACK_SPEED), atkKey, 0, AttributeModifier.Operation.ADD_NUMBER);
            modifier(p.getAttribute(Attribute.BLOCK_BREAK_SPEED), breakKey, 0, AttributeModifier.Operation.MULTIPLY_SCALAR_1);
        }
    }

    public void forget(UUID id) { cells.remove(id); lastDir.remove(id); lastEyeBlock.remove(id); triggers.remove(id); }
}
