package fi.alavesa.firearms;

import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.ItemStack;

/**
 * 0.47: the hands exist in first person, for the player holding the gun, and nowhere else.
 * <p>
 * Where they live: the display rig's hand parts are client-side item displays sent as packets to the HOLDER only - never
 * world entities, so they cannot be persistent, cannot sit in an item frame and cannot be seen by anybody else. The item the
 * gun is everywhere else (ground, frame, inventory, armor stand, third person) is the rest model, which carries no hand
 * pieces ({@code hands.hide-outside-first-person}). What this listener adds: the rig of a gun that is leaving the hand is taken
 * down at once, not at the next rig tick - on a drop, on putting it into an item frame or onto an armor stand, on death - so a
 * disembodied pair of hands never hangs in the air for a tick. (Switching slot and quitting are handled by FireController, any
 * other way a gun leaves the main hand by the rig's own per-tick check of the held item.) If the gun turns out to stay in the
 * hand (the frame was full, another plugin cancelled) the rig is shown again next tick.
 */
final class HandsFirstPersonGuard implements Listener {
    private final FirearmsPlugin plugin;
    HandsFirstPersonGuard(FirearmsPlugin plugin) { this.plugin = plugin; }

    private boolean holdsRigGun(Player p) { return plugin.rig() != null && plugin.rig().showing(p) && plugin.registry.rigGunOf(p.getInventory().getItemInMainHand()) != null; }

    /** Take the rig down now; bring it back next tick if the gun is still in the main hand. */
    private void leaving(Player p) {
        GunType gun = plugin.registry.rigGunOf(p.getInventory().getItemInMainHand());
        if (gun == null || plugin.rig() == null || !plugin.rig().showing(p)) return;
        plugin.rig().hide(p);
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!p.isOnline() || p.isDead() || plugin.rig().showing(p)) return;
            ItemStack held = p.getInventory().getItemInMainHand();
            GunType now = plugin.registry.rigGunOf(held);
            if (now != null && now.id().equals(gun.id())) plugin.rig().show(p, now, held);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        if (plugin.registry.rigGunOf(e.getItemDrop().getItemStack()) == null) return;
        Player p = e.getPlayer();
        if (plugin.rig() == null || !plugin.rig().showing(p)) return;
        plugin.rig().hide(p);   // the dropped stack is gone from the hand (the event fires before the slot empties); a spare copy shows again next tick
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!p.isOnline() || p.isDead() || plugin.rig().showing(p)) return;
            ItemStack held = p.getInventory().getItemInMainHand();
            GunType now = plugin.registry.rigGunOf(held);
            if (now != null) plugin.rig().show(p, now, held);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFrame(PlayerInteractEntityEvent e) {
        if (e.getRightClicked() instanceof ItemFrame && holdsRigGun(e.getPlayer())) leaving(e.getPlayer());   // ItemFrame covers GlowItemFrame
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStand(PlayerArmorStandManipulateEvent e) {
        if (holdsRigGun(e.getPlayer())) leaving(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStandAt(PlayerInteractAtEntityEvent e) {
        if (e.getRightClicked() instanceof ArmorStand && holdsRigGun(e.getPlayer())) leaving(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        if (plugin.rig() != null && plugin.rig().showing(p)) plugin.rig().hide(p);   // the dropped guns on the ground are the hand-free rest model
    }
}
