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
 * Since 0.41 the first-person shield is a RIG of its own ({@link DisplayRig#showOff} next to a gun, the main rig when held
 * alone): its .bbmodel is converted like a gun's (parts, clips, poses.bin), it sways with the animator like the gun (one body),
 * plays its own equip animation when drawn - {@code equip_gun} next to a gun, {@code equip} alone - stretched to the shield's
 * equip-seconds, and its walk / run / idle loops. The raise is the rig's hip-to-"aim" move ({@link #raiseT}: lowered-hand to
 * raised-hand, raised-pose on top) and the lowered / lean pose comes in as an extra layer ({@link #shieldLayer}). Being
 * nearer the camera than the gun inside the same depth slice, the shield hides the gun behind it. A gun may be paired only
 * while its weight with its attachments is at most shield.max-gun-weight; held alone the shield covers a wider cone
 * (coverage-alone-degrees) and lets nothing through.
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
        int lastQ = -1000, qPress = -1000, offTry = -1000, raiseSeen = -1000, lastClick = -1000, lastHint = -1000;
        double raiseW, leanW;                      // linear progress 0..1, eased when read
        boolean weighted;
        boolean paired;                            // 0.41: a gun in the main hand next to the off-hand shield
        int equipUntil = -1000;                    // 0.41: the equip animation runs until this tick (no raising before)
        String offRigOf;                           // 0.41: the shield id the off-hand rig was shown for (null = none)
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
            if (g != null && registry.effectiveWeight(main, g) > plugin.getConfig().getDouble("shield.max-gun-weight", 100)) return null;   // 0.41: attachments count
            return s;
        }
        return registry.shieldOf(main);
    }
    /** Can this gun item be held together with a shield (its weight with attachments under shield.max-gun-weight)? */
    public boolean pairable(ItemStack gunItem) {
        GunType g = registry.gunOf(gunItem);
        return g != null && registry.effectiveWeight(gunItem, g) <= plugin.getConfig().getDouble("shield.max-gun-weight", 100);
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
        if (up && now() < st.equipUntil) return;   // 0.41: still drawing it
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
                // the client's key repeat starts ~10 ticks after the press (the 1st repeat of a HELD Q is no second tap), then comes
                // every 1-2 ticks
                boolean first = n - st.qPress >= 6 && n - st.qPress <= 12 && !st.leanHeld;
                if (!st.leaning) { lean(p, st, true); st.qPress = n; st.leanHeld = false; }
                else if (repeat || first) st.leanHeld = true;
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
        if (st != null && st.offRigOf != null && plugin.rig() != null) plugin.rig().hideOff(p);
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
                if (st != null && st.offRigOf != null) { if (plugin.rig() != null) plugin.rig().hideOff(p); st.offRigOf = null; }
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
            st.paired = st.slot == EquipmentSlot.OFF_HAND && registry.gunOf(p.getInventory().getItemInMainHand()) != null;
            // 0.41: the off-hand shield rig comes and goes with the item in the off hand; drawing it plays its equip animation
            if (st.slot == EquipmentSlot.OFF_HAND) {
                boolean showing = plugin.rig() != null && plugin.rig().showingOff(p);
                boolean other = !s.id().equals(st.offRigOf);
                // a rig that could not be shown (its pack part is missing, a spectator) is tried again every 2 s, not every tick:
                // each try restarted the equip time and its sound, and the shield could never be raised
                if (p.getGameMode() != org.bukkit.GameMode.SPECTATOR && !p.isDead() && (other || (!showing && n - st.offTry >= 40))) { st.offTry = n; equipOff(p, st, s, other); }
            } else if (st.offRigOf != null) { if (plugin.rig() != null) plugin.rig().hideOff(p); st.offRigOf = null; }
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

    /** The shield appeared in the OFF hand: its rig (a second one next to the gun's) and its equip animation - equip_gun next to
     *  a gun, equip alone - stretched to equip-seconds, during which it cannot be raised. */
    private void equipOff(Player p, St st, ShieldType s, boolean drawn) {
        GunType g = registry.shieldGun(s.id());
        st.offRigOf = s.id();
        if (g == null || plugin.rig() == null || !registry.displayMode(g.model())) return;
        ItemStack off = p.getInventory().getItemInOffHand();
        plugin.rig().showOff(p, g, off);
        if (!drawn) return;   // the same shield again: only its rig comes back
        boolean paired = registry.gunOf(p.getInventory().getItemInMainHand()) != null;
        String clip = paired && plugin.rig().hasClip(p, true, "equip_gun") ? "equip_gun" : "equip";
        int ticks = equipTicks(g, clip);
        if (plugin.rig().hasClip(p, true, clip)) plugin.rig().playOff(p, clip, ticks, null);
        st.equipUntil = now() + ticks;
        equipSound(p, g);
    }

    /** The shield was selected into the MAIN hand (FireController): its own rig, the `equip` animation, the equip time. */
    public void equipMain(Player p, ItemStack item) {
        ShieldType s = registry.shieldOf(item);
        GunType g = s == null ? null : registry.shieldGun(s.id());
        if (g == null || plugin.rig() == null) return;
        St st = st(p);
        st.type = s;
        if (registry.displayMode(g.model())) {
            plugin.rig().show(p, g, item);
            int ticks = equipTicks(g, "equip");
            if (plugin.rig().hasClip(p, false, "equip")) plugin.rig().play(p, "equip", ticks, null);
            st.equipUntil = now() + ticks;
        } else st.equipUntil = now() + (int) Math.round(g.equipSeconds() * 20);
        equipSound(p, g);
    }
    private int equipTicks(GunType g, String clip) {
        if (g.equipSeconds() > 0) return Math.max(1, (int) Math.round(g.equipSeconds() * 20));
        int c = registry.clipTicks(g.model(), clip);
        return c > 0 ? c : 10;
    }
    private void equipSound(Player p, GunType g) {
        boolean custom = g.equipSound() != null && !g.equipSound().isEmpty();
        p.playSound(p.getLocation(), custom ? g.equipSound() : plugin.getConfig().getString("shield.sound-equip", "minecraft:item.armor.equip_iron"), custom ? 1f : 0.7f, custom ? 1f : 0.8f);
    }

    /** The shield rig's "aim" progress: the eased raise (0 lowered, 1 up). */
    double raiseT(Player p) { St st = states.get(p.getUniqueId()); return st == null ? 0 : ComposableWeaponAnimator.ease(st.raiseW); }

    private static double[] blend(double[] a, double[] b, double t) {
        double[] o = new double[Math.min(a.length, b.length)];
        for (int i = 0; i < o.length; i++) o[i] = a[i] + (b[i] - a[i]) * t;
        return o;
    }

    /** The shield rig's extra layer about its hand point (view space): the lowered-pose while down, the lean-pose while leaning
     *  out (the shield moves the other way from the gun), blended by the eased progress. Null = nothing extra. */
    double[][] shieldLayer(Player p) {
        St st = states.get(p.getUniqueId());
        if (st == null || st.type == null) return null;
        double r = ComposableWeaponAnimator.ease(st.raiseW), l = ComposableWeaponAnimator.ease(st.leanW);
        double[] lowered = st.type.pose("lowered"), lean = st.type.pose("lean");
        double wl = 1 - r, wn = r * l;
        if (wl < 1e-4 && wn < 1e-4) return null;
        double[] off = {lowered[0] * wl + lean[0] * wn, lowered[1] * wl + lean[1] * wn, lowered[2] * wl + lean[2] * wn};
        double[] rot = {lowered[3] * wl + lean[3] * wn, lowered[4] * wl + lean[4] * wn, lowered[5] * wl + lean[5] * wn};
        return DisplayRig.mul(DisplayRig.translate(off[0] / 16.0, off[1] / 16.0, -off[2] / 16.0), DisplayRig.rotXYZ(rot));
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
        boolean alone = !st.paired;   // 0.41: both hands on the shield: a wider cone, nothing through
        if (ang > (alone ? st.type.coverageAloneDegrees() : st.type.coverageDegrees())) return -1;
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
        return alone ? 0 : Math.max(0, Math.min(1, st.type.damageThrough()));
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
