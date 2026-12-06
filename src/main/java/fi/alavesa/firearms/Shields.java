package fi.alavesa.firearms;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Shields (0.38): a {@link ShieldType} item in the off hand next to a gun (or alone in a hand). Right-click raises and lowers
 * it; with it up the gun is pulled down behind it (the animator's stance layer) and cannot fire; Q leans the gun out past the
 * shield's edge to fire; F (reload) ends the lean. The raised shield stops every bullet, melee hit and projectile that
 * arrives inside its cone of coverage in front of the holder, each costing durability; at zero it breaks.
 * <p>
 * The first-person shield is one more display riding the rig's spacer ({@link DisplayRig} overlay): {@link #overlayModel}
 * names its model ({@code <model>__rig}, the copy of the shield model whose faces carry the rig's shader marker, so the
 * depth partition puts the shield and the gun in the same slice and the shield, being nearer, hides the gun behind it) and
 * {@link #overlayView} places it in view space, blended between the lowered / raised / lean poses of shields.yml.
 * <p>
 * <b>Why Q, and what "hold" means here.</b> The 26.3 client tells a server about very few keys: Q is the drop key (a drop
 * packet, cancelled here), E (inventory) sends nothing at all, F is the reload key already. Holding Q makes the client
 * repeat the drop at the operating system's key-repeat rate after its initial delay (KeyboardHandler.keyPress clicks the
 * key mapping on GLFW REPEAT as well as PRESS, verified), so a held key is a stream of drop events with a ~0.5 s gap after
 * the first: the lean is held while the stream keeps coming and released {@code shield.lean.release-ticks} after it stops.
 * A tap (no repeats at all) toggles the lean instead (mode {@code hybrid}, the default); {@code hold} and {@code toggle} are
 * the pure forms.
 */
public final class Shields implements Listener {
    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final NamespacedKey weightKey;

    static final class St {
        ShieldType type; EquipmentSlot slot;        // the shield in hand now (null = none)
        boolean raised, leaning, leanHeld;
        int lastQ = -1000, qPress = -1000, raiseSeen = -1000, lastClick = -1000, lastHint = -1000;
        double raiseW, leanW;                      // linear progress 0..1, eased when read
        boolean weighted;
    }
    private final Map<UUID, St> states = new HashMap<>();

    public Shields(FirearmsPlugin plugin, Registry registry) {
        this.plugin = plugin; this.registry = registry;
        this.weightKey = new NamespacedKey(plugin, "shield_weight");
    }

    private St st(Player p) { return states.computeIfAbsent(p.getUniqueId(), k -> new St()); }
    private boolean enabled() { return plugin.getConfig().getBoolean("shield.enabled", true); }
    private int now() { return plugin.getServer().getCurrentTick(); }

    // ------------------------------------------------------------------ what is in the hands

    /** The shield this player holds (off hand first, then main hand), or null. An off-hand shield next to a gun heavier
     *  than shield.max-gun-weight does not count (lowered, with a hint). */
    ShieldType heldShield(Player p) {
        ItemStack off = p.getInventory().getItemInOffHand(), main = p.getInventory().getItemInMainHand();
        ShieldType s = registry.shieldOf(off);
        if (s != null) {
            GunType g = registry.gunOf(main);
            if (g != null && g.weight() > plugin.getConfig().getDouble("shield.max-gun-weight", 100)) return null;
            return s;
        }
        return registry.shieldOf(main);
    }
    private EquipmentSlot shieldSlot(Player p) { return registry.shieldOf(p.getInventory().getItemInOffHand()) != null ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND; }

    public boolean raised(Player p) { St s = states.get(p.getUniqueId()); return s != null && s.type != null && s.raised; }
    public boolean leaning(Player p) { St s = states.get(p.getUniqueId()); return s != null && s.type != null && s.raised && s.leaning; }

    /** Can this player fire now? Not from behind a raised shield - unless leaning (or shield.fire-while-raised). */
    boolean canFire(Player p) {
        St s = states.get(p.getUniqueId());
        if (s == null || s.type == null || !s.raised || s.leaning || plugin.getConfig().getBoolean("shield.fire-while-raised", false)) return true;
        int n = now();
        if (n - s.lastHint > 20) { s.lastHint = n; p.sendActionBar(Component.text("Hold Q to lean out and fire", NamedTextColor.GRAY)); }
        return false;
    }

    // ------------------------------------------------------------------ input

    /** A right-click arrived while a gun is in the main hand: with a shield in the off hand it raises / lowers the shield
     *  (and the sight never comes up). True = consumed. */
    boolean handleRightClick(Player p, GunType gun) {
        if (!enabled()) return false;
        ShieldType s = heldShield(p);
        if (s == null) {
            if (registry.shieldOf(p.getInventory().getItemInOffHand()) != null && gun != null) {
                St st = st(p);
                if (now() - st.lastHint > 40) { st.lastHint = now(); p.sendActionBar(Component.text("This gun is too heavy to hold with a shield", NamedTextColor.GRAY)); }
            }
            return false;
        }
        toggle(p, s);
        return true;
    }

    private void toggle(Player p, ShieldType type) {
        St st = st(p);
        int n = now();
        st.type = type;
        if ("hold".equalsIgnoreCase(plugin.getConfig().getString("shield.raise", "toggle"))) {
            st.raiseSeen = n; st.lastClick = n;
            if (!st.raised) raise(p, st, true);
            return;
        }
        // the client repeats a HELD right-click every ~4 ticks (that is how the sight is held): only a click that comes after
        // a gap is a new press - the stream of a held button, and the main-/off-hand clicks of one press, toggle nothing
        boolean stream = n - st.lastClick <= plugin.getConfig().getInt("aim.hold-timeout-ticks", 7);
        st.lastClick = n;
        if (stream) return;
        raise(p, st, !st.raised);
    }

    private void raise(Player p, St st, boolean up) {
        if (st.raised == up) return;
        st.raised = up;
        if (!up) { st.leaning = false; st.leanHeld = false; }
        p.playSound(p.getLocation(), plugin.getConfig().getString(up ? "shield.sound-up" : "shield.sound-down", up ? "minecraft:item.armor.equip_iron" : "minecraft:item.armor.equip_chain"), 0.8f, up ? 0.9f : 1.1f);
        if (plugin.controller() != null) plugin.controller().shieldChanged(p, up);
    }

    /** Right-click with the shield in the MAIN hand (no gun), or in the off hand next to an empty / non-gun main hand. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        if (!enabled()) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        if (registry.gunOf(p.getInventory().getItemInMainHand()) != null) return;   // FireController routes that one here itself
        ShieldType s = heldShield(p);
        if (s == null) return;
        e.setCancelled(true);
        toggle(p, s);
    }

    /** Q while a shield is raised: the lean (see the class comment for hold / tap). */
    @EventHandler(priority = EventPriority.LOW)
    public void onDrop(PlayerDropItemEvent e) {
        if (!enabled()) return;
        Player p = e.getPlayer();
        St st = states.get(p.getUniqueId());
        if (st == null || st.type == null || !st.raised) return;
        if (registry.gunOf(p.getInventory().getItemInMainHand()) == null) return;   // nothing to lean out with
        e.setCancelled(true);
        int n = now();
        String mode = plugin.getConfig().getString("shield.lean.mode", "hybrid").toLowerCase(java.util.Locale.ROOT);
        boolean repeat = n - st.lastQ <= 3;   // the key-repeat stream (every 1-2 ticks); a new press comes later than that
        st.lastQ = n;
        switch (mode) {
            case "toggle" -> { if (!repeat) lean(p, st, !st.leaning); }
            case "hold" -> { if (!st.leaning) lean(p, st, true); st.leanHeld = true; }
            default -> {   // hybrid: a held key leans while held; a tap toggles
                if (!st.leaning) { lean(p, st, true); st.qPress = n; st.leanHeld = false; }
                else if (repeat) st.leanHeld = true;
                else lean(p, st, false);
            }
        }
    }

    private void lean(Player p, St st, boolean out) {
        if (st.leaning == out) return;
        st.leaning = out;
        if (!out) st.leanHeld = false;
        p.playSound(p.getLocation(), "minecraft:item.armor.equip_leather", 0.5f, out ? 1.3f : 1.0f);
    }

    /** F pressed: the lean ends, the gun goes back behind the shield (the reload starts there). */
    void stopLean(Player p) { St st = states.get(p.getUniqueId()); if (st != null && st.leaning) lean(p, st, false); }

    @EventHandler public void onQuit(PlayerQuitEvent e) { forget(e.getPlayer()); }

    void forget(Player p) {
        St st = states.remove(p.getUniqueId());
        if (st != null && st.weighted) weight(p, 0);
    }

    // ------------------------------------------------------------------ per tick

    public void tick() {
        int n = now();
        int raiseTicks = Math.max(1, plugin.getConfig().getInt("shield.raise-ticks", 5)), leanTicks = Math.max(1, plugin.getConfig().getInt("shield.lean.ticks", 4));
        int release = Math.max(2, plugin.getConfig().getInt("shield.lean.release-ticks", 12));
        boolean holdRaise = "hold".equalsIgnoreCase(plugin.getConfig().getString("shield.raise", "toggle"));
        int raiseTimeout = plugin.getConfig().getInt("aim.hold-timeout-ticks", 7);
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            ShieldType s = enabled() ? heldShield(p) : null;
            St st = states.get(p.getUniqueId());
            if (s == null) {
                if (st != null && (st.type != null || st.raiseW > 0)) {
                    st.type = null; st.raised = false; st.leaning = false; st.leanHeld = false;
                    st.raiseW = ComposableWeaponAnimator.step(st.raiseW, 0, raiseTicks); st.leanW = ComposableWeaponAnimator.step(st.leanW, 0, leanTicks);
                    if (st.weighted) weight(p, 0);
                    if (st.raiseW <= 0 && st.leanW <= 0) states.remove(p.getUniqueId());
                }
                continue;
            }
            if (st == null) st = st(p);
            if (st.type != s) { st.type = s; }
            st.slot = shieldSlot(p);
            if (holdRaise && st.raised && n - st.raiseSeen > raiseTimeout) raise(p, st, false);
            if (st.leaning && st.leanHeld && n - st.lastQ > release) lean(p, st, false);
            if (st.leaning && registry.gunOf(p.getInventory().getItemInMainHand()) == null) lean(p, st, false);
            st.raiseW = ComposableWeaponAnimator.step(st.raiseW, st.raised ? 1 : 0, raiseTicks);
            st.leanW = ComposableWeaponAnimator.step(st.leanW, st.leaning ? 1 : 0, leanTicks);
            boolean heavy = st.raised && s.weight() > 0;
            if (heavy != st.weighted) weight(p, heavy ? s.weight() : 0);
        }
    }

    private void weight(Player p, double kg) {
        AttributeInstance attr = p.getAttribute(Attribute.MOVEMENT_SPEED);
        St st = states.get(p.getUniqueId());
        if (attr == null) return;
        if (attr.getModifier(weightKey) != null) attr.removeModifier(weightKey);
        if (kg > 0) attr.addTransientModifier(new AttributeModifier(weightKey, -Math.min(0.6, kg * plugin.getConfig().getDouble("weight.speed-per-kg", 0.012)), AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        if (st != null) st.weighted = kg > 0;
    }

    // ------------------------------------------------------------------ the rig's view of it

    /** The model the rig shows for this player's shield ({@code <model>__rig}), or null for no shield. */
    String overlayModel(Player p) {
        St st = states.get(p.getUniqueId());
        if (st == null || st.type == null || !enabled()) return null;
        return st.type.model() + "__rig";
    }

    private static double[] blend(double[] a, double[] b, double t) {
        double[] o = new double[Math.min(a.length, b.length)];
        for (int i = 0; i < o.length; i++) o[i] = a[i] + (b[i] - a[i]) * t;
        return o;
    }

    /** The shield's placement in view space (+X right, +Y up, +Z toward the camera; the model centred on its (8,8,8)):
     *  lowered -> raised -> lean, blended by the eased raise / lean progress. Null = nothing to show. */
    double[][] overlayView(Player p) {
        St st = states.get(p.getUniqueId());
        if (st == null || st.type == null) return null;
        double r = ComposableWeaponAnimator.ease(st.raiseW), l = ComposableWeaponAnimator.ease(st.leanW);
        double[] up = blend(st.type.pose("raised"), st.type.pose("lean"), l);
        double[] pose = blend(st.type.pose("lowered"), up, r);
        double[][] m = DisplayRig.mul(DisplayRig.translate(pose[0] / 16.0, pose[1] / 16.0, -pose[2] / 16.0), DisplayRig.rotXYZ(new double[]{pose[3], pose[4], pose[5]}));
        return DisplayRig.mul(m, DisplayRig.scale(pose[6], pose[6], pose[6]));
    }

    /** The gun's stance for the animator: {right, up, back (blocks), x, y, z (degrees)} weighted by the raise progress
     *  (raised pose, or the lean pose while leaning); null = the gun is free. */
    double[] gunStance(Player p) {
        St st = states.get(p.getUniqueId());
        if (st == null || st.type == null) return null;
        double r = ComposableWeaponAnimator.ease(st.raiseW), l = ComposableWeaponAnimator.ease(st.leanW);
        if (r < 1e-4) return null;
        double[] g = blend(st.type.gunPose("raised"), st.type.gunPose("lean"), l);
        return new double[]{g[0] / 16.0 * r, g[1] / 16.0 * r, g[2] / 16.0 * r, g[3] * r, g[4] * r, g[5] * r};
    }

    // ------------------------------------------------------------------ blocking

    /**
     * A hit travelling along {@code dir} reaches {@code target}: does a raised shield take it? The shield covers a cone of
     * coverage-degrees about the holder's facing (yaw only). A blocked hit costs {@code cost} durability and plays the
     * block effects at {@code at}. Returns the share of the damage that still gets through (0 = all stopped), or -1 when
     * nothing was blocked.
     */
    double block(LivingEntity target, Vector dir, Location at, int cost, boolean bullet) {
        if (!(target instanceof Player p) || !enabled()) return -1;
        St st = states.get(p.getUniqueId());
        if (st == null || st.type == null || !st.raised) return -1;
        Vector facing = p.getLocation().getDirection(); facing.setY(0);
        Vector from = dir.clone().multiply(-1); from.setY(0);
        if (facing.lengthSquared() < 1e-9 || from.lengthSquared() < 1e-9) return -1;
        double ang = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, facing.normalize().dot(from.normalize())))));
        if (ang > st.type.coverageDegrees()) return -1;
        ItemStack it = st.slot == EquipmentSlot.OFF_HAND ? p.getInventory().getItemInOffHand() : p.getInventory().getItemInMainHand();
        if (registry.shieldOf(it) == null) return -1;
        boolean broke = damage(it, Math.max(1, cost));
        var w = p.getWorld();
        Location fx = at != null ? at : p.getEyeLocation();
        if (broke) {
            if (st.slot == EquipmentSlot.OFF_HAND) p.getInventory().setItemInOffHand(null); else p.getInventory().setItemInMainHand(null);
            w.playSound(fx, plugin.getConfig().getString("shield.sound-break", "minecraft:item.shield.break"), 1.0f, 0.9f);
            w.spawnParticle(Particle.CRIT, fx, 16, 0.25, 0.25, 0.25, 0.15);
            p.sendActionBar(Component.text("Your shield is destroyed!", NamedTextColor.RED));
            st.type = null; st.raised = false; st.leaning = false;
        } else {
            w.playSound(fx, plugin.getConfig().getString("shield.sound-block", "minecraft:item.shield.block"), 0.9f, bullet ? 1.2f : 1.0f);
            w.spawnParticle(bullet ? Particle.CRIT : Particle.ENCHANTED_HIT, fx, bullet ? 8 : 4, 0.12, 0.12, 0.12, 0.1);
            ItemMeta meta = it.getItemMeta();
            if (meta instanceof Damageable d && d.hasMaxDamage()) p.sendActionBar(Component.text("Shield " + (d.getMaxDamage() - d.getDamage()) + " / " + d.getMaxDamage(), NamedTextColor.AQUA));
        }
        return Math.max(0, Math.min(1, st.type.damageThrough()));
    }

    /** Durability off the shield item. True when it broke (the caller removes it). */
    private boolean damage(ItemStack it, int cost) {
        ItemMeta meta = it.getItemMeta();
        if (!(meta instanceof Damageable d)) return false;
        int max = d.hasMaxDamage() ? d.getMaxDamage() : 60;
        int dmg = d.getDamage() + cost;
        if (dmg >= max) return true;
        d.setDamage(dmg);
        it.setItemMeta(meta);
        return false;
    }

    /** Melee hits and arrows / other projectiles from the front are blocked like bullets (Ballistics calls block() itself). */
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onHit(EntityDamageByEntityEvent e) {
        if (Ballistics.applyingDamage || !enabled()) return;
        if (!(e.getEntity() instanceof Player victim)) return;
        St st = states.get(victim.getUniqueId());
        if (st == null || st.type == null || !st.raised) return;
        EntityDamageEvent.DamageCause c = e.getCause();
        boolean melee = c == EntityDamageEvent.DamageCause.ENTITY_ATTACK || c == EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK;
        boolean projectile = c == EntityDamageEvent.DamageCause.PROJECTILE;
        if (!(melee && st.type.blockMelee()) && !(projectile && st.type.blockProjectiles())) return;
        Location from = e.getDamager().getLocation();
        Vector dir = victim.getLocation().toVector().subtract(from.toVector());
        if (dir.lengthSquared() < 1e-9) return;
        double through = block(victim, dir.normalize(), victim.getEyeLocation().add(dir.clone().normalize().multiply(-0.4)), 1, false);
        if (through < 0) return;
        if (through <= 0) e.setCancelled(true); else e.setDamage(e.getDamage() * through);
    }

    public void clearAll() { for (Player p : plugin.getServer().getOnlinePlayers()) forget(p); states.clear(); }
}
