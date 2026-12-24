package fi.alavesa.firearms;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * Body armour against bullets (0.38, SCP: Containment Breach style). Nothing here adds health: a vest covers the torso and
 * a bulletproof helmet the head, each stopping rounds up to its ballistic class and wearing down by the round's {@code ap}
 * per hit on its own durability bar until it is destroyed; arms and legs are bare whatever is worn. See {@link ArmorType}
 * and {@link HelmetType}. Non-bulletproof helmets soften melee / fall / impact damage instead ({@link #onDamage}).
 * {@link #migrate} rewrites pre-0.38 vests (which carried a max-health modifier) in place.
 */
public final class BallisticArmorAndHelmetManager implements Listener {
    private final FirearmsPlugin plugin;
    private final Registry registry;

    public BallisticArmorAndHelmetManager(FirearmsPlugin plugin, Registry registry) { this.plugin = plugin; this.registry = registry; }

    /** The outcome of a bullet meeting the armour of its zone. */
    record Outcome(double damage, boolean stopped, boolean hitArmor) { }

    /**
     * A bullet of {@code ap} into {@code zone} (head / body / arms / legs) for {@code amount} damage: what gets through to
     * the wearer, after the vest (body) or helmet (head) took its share and durability. Arms and legs: everything.
     */
    Outcome bullet(LivingEntity target, String zone, double ap, double amount, Location at) {
        EntityEquipment eq = target.getEquipment();
        if (eq == null) return new Outcome(amount, false, false);
        int cost = Math.max(1, (int) Math.round(ap));
        if (zone.equals("body")) {
            ItemStack chest = eq.getChestplate();
            ArmorType vest = registry.vestOf(chest);
            if (vest == null) return new Outcome(amount, false, false);
            boolean stopped = ap <= vest.ballisticClass() + 1e-9;
            double through = amount * (1 - (stopped ? vest.mitigation() : vest.penetratedMitigation()));
            boolean broke = damage(chest, cost);
            effects(target, at, stopped, broke, "vest");
            if (broke) eq.setChestplate(null); else eq.setChestplate(chest);
            return new Outcome(Math.max(0, through), stopped, true);
        }
        if (zone.equals("head")) {
            ItemStack head = eq.getHelmet();
            HelmetType helmet = registry.helmetOf(head);
            if (helmet == null) return new Outcome(amount, false, false);
            boolean stopped = helmet.bulletproof() && ap <= helmet.ballisticClass() + 1e-9;
            double through = !helmet.bulletproof() ? amount : amount * (1 - (stopped ? helmet.mitigation() : helmet.penetratedMitigation()));
            boolean broke = damage(head, helmet.bulletproof() ? cost : 1);
            effects(target, at, stopped, broke, "helmet");
            if (broke) eq.setHelmet(null); else eq.setHelmet(head);
            return new Outcome(Math.max(0, through), stopped, true);
        }
        return new Outcome(amount, false, false);   // arms and legs: bare
    }

    private void effects(LivingEntity target, Location at, boolean stopped, boolean broke, String what) {
        var w = target.getWorld();
        Location fx = at != null ? at : target.getEyeLocation();
        if (broke) {
            w.playSound(fx, plugin.getConfig().getString("armor.sound-break", "minecraft:entity.item.break"), 1f, 0.8f);
            w.playSound(fx, "minecraft:block.wool.break", 1f, 0.7f);   // the kevlar shred
            w.spawnParticle(Particle.ITEM, fx, 10, 0.2, 0.2, 0.2, 0.1, new ItemStack(org.bukkit.Material.LEATHER));
            if (target instanceof Player p) p.sendActionBar(Component.text("Your " + what + " is destroyed!", NamedTextColor.RED));
        } else if (stopped) {
            w.playSound(fx, plugin.getConfig().getString("armor.sound-block", "minecraft:block.anvil.land"), 0.5f, 1.7f);
            w.spawnParticle(Particle.CRIT, fx, 6, 0.1, 0.1, 0.1, 0.08);
        } else {
            w.playSound(fx, "minecraft:item.armor.equip_chain", 0.7f, 0.6f);
        }
    }

    /** Durability off the item; true when it is used up (the caller removes it). */
    static boolean damage(ItemStack it, int cost) {
        ItemMeta meta = it.getItemMeta();
        if (!(meta instanceof Damageable d)) return false;
        int max = d.hasMaxDamage() ? d.getMaxDamage() : 5;
        int dmg = d.getDamage() + cost;
        if (dmg >= max) return true;
        d.setDamage(dmg);
        it.setItemMeta(meta);
        return false;
    }

    /** The points of a vest or helmet are spent by bullets (and, for a helmet that is no bullet stopper, by the blows of {@link #onDamage})
     *  - never by the game's own armour wear, which took one from both at every hit of anything (0.45). */
    @EventHandler(ignoreCancelled = true)
    public void onWear(org.bukkit.event.player.PlayerItemDamageEvent e) {
        if (registry.vestOf(e.getItem()) != null || registry.helmetOf(e.getItem()) != null) e.setCancelled(true);
    }

    /** Non-bulletproof helmets: melee, falls, contact and flying into walls hurt less; the helmet wears one point per hit. */
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onDamage(EntityDamageEvent e) {
        if (Ballistics.applyingDamage || !(e.getEntity() instanceof LivingEntity le) || le.getEquipment() == null) return;
        ItemStack head = le.getEquipment().getHelmet();
        HelmetType h = registry.helmetOf(head);
        if (h == null || h.protection() <= 0) return;
        switch (e.getCause()) {
            case FALL, ENTITY_ATTACK, ENTITY_SWEEP_ATTACK, CONTACT, FLY_INTO_WALL, BLOCK_EXPLOSION, ENTITY_EXPLOSION, FALLING_BLOCK -> { }
            default -> { return; }
        }
        e.setDamage(e.getDamage() * (1 - Math.min(0.95, h.protection())));
        if (e.getDamage() <= 0.01) return;
        boolean broke = damage(head, 1);
        if (broke) { le.getEquipment().setHelmet(null); effects(le, le.getEyeLocation(), false, true, "helmet"); }
        else le.getEquipment().setHelmet(head);
    }

    /** Pre-0.38 vests (extra max health, 40 half-hearts of soak) are rewritten in place to the new vest of the same id. */
    void migrate(PlayerInventory inv) {
        NamespacedKey health = new NamespacedKey(plugin, "vest_health");
        for (int i = 0; i < inv.getSize(); i++) migrateSlot(inv, i, inv.getItem(i), health);
        ItemStack chest = inv.getChestplate();
        if (chest != null && registry.vestOf(chest) != null && hasHealth(chest, health)) { ItemStack n = registry.buildVest(registry.vestOf(chest)); inv.setChestplate(n); }
    }
    private void migrateSlot(PlayerInventory inv, int slot, ItemStack it, NamespacedKey health) {
        ArmorType v = registry.vestOf(it);
        if (v == null || !hasHealth(it, health)) return;
        inv.setItem(slot, registry.buildVest(v));
    }
    private static boolean hasHealth(ItemStack it, NamespacedKey key) {
        ItemMeta meta = it.getItemMeta();
        if (meta == null || !meta.hasAttributeModifiers()) return false;
        var mods = meta.getAttributeModifiers(org.bukkit.attribute.Attribute.MAX_HEALTH);
        if (mods == null) return false;
        for (var m : mods) if (m.getKey().equals(key)) return true;
        return false;
    }
}
