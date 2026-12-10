package fi.alavesa.firearms;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The weapon modification menu (0.38): a 26.3 dialog opened with the gun in hand ({@code /firearms attachments}). One
 * dropdown per slot - BARREL, GRIP, SIGHT, STOCK - listing what is mounted and every compatible attachment in the player's
 * inventory, a stat preview of the current loadout, and Apply: the chosen attachments move from the inventory onto the
 * gun's PDC (the ones taken off come back), the rig re-attaches the models at once, and the menu re-opens with the new
 * numbers. The dialog is the server's own (Paper's dialog API, textured by the client); the NxGUI plugin's menus are not
 * driven from here - no NxGUI API is on this build. A gun whose model has no mount locator for a slot still takes the
 * attachment (the stats apply); it is only not drawn.
 */
final class AttachmentMenu implements Listener {
    private static final String NS = "firearms";
    private static final String NONE = "none";

    private final FirearmsPlugin plugin;
    private final Registry registry;

    AttachmentMenu(FirearmsPlugin plugin, Registry registry) { this.plugin = plugin; this.registry = registry; }

    private static final String DEFAULT = "__default";

    /** Open the menu for the gun in the player's main hand. False when nothing suitable is held. Slots the weapon does not
     *  support (guns.yml allowed-slots) are not offered: they are listed as LOCKED in the text and have no dropdown. */
    boolean open(Player p) {
        ItemStack held = p.getInventory().getItemInMainHand();
        GunType gun = registry.gunOf(held);
        if (gun == null || gun.isFlashlight()) return false;
        if (registry.ensureDefaults(held, gun)) p.getInventory().setItemInMainHand(held);
        Map<WeaponBallisticsOriginSolver.Role, AttachmentType> mounted = registry.mounted(held);
        List<DialogInput> inputs = new ArrayList<>();
        List<String> locked = new ArrayList<>();
        for (WeaponBallisticsOriginSolver.Role slot : Registry.SLOT_ORDER) {
            if (!registry.slotAllowed(gun, slot)) { locked.add(label(slot)); continue; }
            AttachmentType cur = mounted.get(slot);
            AttachmentType def = registry.defaultAttachment(gun, slot);
            boolean revert = def != null && registry.revertsToDefault(gun);
            List<SingleOptionDialogInput.OptionEntry> entries = new ArrayList<>();
            // "none" = bare rail; with a stock part configured and revert-to-default-on-remove it reads "stock part" and re-mounts it
            if (revert) entries.add(SingleOptionDialogInput.OptionEntry.create(DEFAULT, Component.text("- stock: " + plain(def.name()) + " -", NamedTextColor.GRAY), cur == null || cur == def));
            else entries.add(SingleOptionDialogInput.OptionEntry.create(NONE, Component.text("- none (bare rail) -", NamedTextColor.GRAY), cur == null));
            Map<String, AttachmentType> options = new LinkedHashMap<>();
            if (cur != null && !(revert && cur == def)) options.put(cur.id(), cur);
            if (!revert && def != null) options.putIfAbsent(def.id(), def);   // a stock part is always available (it is the gun's own)
            for (ItemStack it : p.getInventory().getStorageContents()) {
                AttachmentType a = registry.attachmentOf(it);
                if (a != null && a.slot() == slot && registry.canMount(gun, a) && !a.isDefault()) options.putIfAbsent(a.id(), a);
            }
            for (AttachmentType a : options.values()) {
                Component label = Component.text(plain(a.name()) + (cur == a ? "  (mounted)" : ""), NamedTextColor.WHITE);
                entries.add(SingleOptionDialogInput.OptionEntry.create(a.id(), label, cur == a));
            }
            boolean hasMount = plugin.rig() != null && plugin.rig().hasMount(gun, slot);
            Component label = Component.text(label(slot) + (hasMount ? "" : "  (not drawn on this gun)"), hasMount ? NamedTextColor.YELLOW : NamedTextColor.GRAY);
            inputs.add(DialogInput.singleOption(slot.slot(), label, entries).width(300).labelVisible(true).build());
        }
        Component body = stats(gun, mounted);
        if (!locked.isEmpty()) body = body.append(Component.text("Locked on this weapon: " + String.join(", ", locked), NamedTextColor.DARK_RED)).append(Component.newline());
        DialogBase base = DialogBase.builder(Component.text("Weapon attachments - " + plain(gun.name()), NamedTextColor.GOLD))
            .canCloseWithEscape(true).pause(false)
            .afterAction(DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE)
            .body(List.of(DialogBody.plainMessage(body, 300)))
            .inputs(inputs)
            .build();
        ActionButton apply = ActionButton.builder(Component.text("Apply", NamedTextColor.GREEN)).width(140).action(DialogAction.customClick(Key.key(NS, "attachments/apply"), null)).build();
        ActionButton close = ActionButton.builder(Component.text("Close", NamedTextColor.GRAY)).width(140).action(DialogAction.customClick(Key.key(NS, "attachments/close"), null)).build();
        Dialog dialog = Dialog.create(b -> b.empty().base(base).type(DialogType.multiAction(List.of(apply), close, 1)));
        p.showDialog(dialog);
        return true;
    }

    private static String label(WeaponBallisticsOriginSolver.Role slot) { return slot == WeaponBallisticsOriginSolver.Role.MOUNT_MAGAZINE ? "AMMO CONVERSION" : slot.slot().toUpperCase(); }

    /** The stat preview: the loadout's effect, one line per stat that changed, and the mounted names. */
    private Component stats(GunType gun, Map<WeaponBallisticsOriginSolver.Role, AttachmentType> mounted) {
        AttachmentType.Loadout lo = mounted.isEmpty() ? AttachmentType.Loadout.NONE : AttachmentType.Loadout.of(mounted.values());
        Component c = Component.text("Mounted: ", NamedTextColor.GRAY);
        if (mounted.isEmpty()) c = c.append(Component.text("nothing", NamedTextColor.DARK_GRAY));
        else {
            boolean first = true;
            for (var e : mounted.entrySet()) { c = c.append(Component.text((first ? "" : ", ") + plain(e.getValue().name()), NamedTextColor.WHITE)); first = false; }
        }
        c = c.append(Component.newline());
        c = c.append(line("Recoil", gun.recoil(), gun.recoil() * lo.recoil(), "°"));
        c = c.append(line("Side recoil", gun.hRecoil(), gun.hRecoil() * lo.hRecoil(), "°"));
        c = c.append(line("Hip spread", gun.accuracy(), gun.accuracy() * lo.spread(), "°"));
        int aimBase = plugin.animator() != null ? plugin.animator().aimTicks(gun) : 4;
        c = c.append(line("Sights in", aimBase, Math.max(1, aimBase + lo.aimTicks()), " ticks"));
        c = c.append(line("Sway", 100, 100 * lo.sway(), " %"));
        c = c.append(line("Loudness", 100, 100 * lo.volume(), " %"));
        if (!lo.flash()) c = c.append(Component.text("No muzzle flash", NamedTextColor.AQUA)).append(Component.newline());
        c = c.append(Component.text("Pick an attachment per slot (those in your inventory) and press Apply.", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, true));
        return c;
    }

    private static Component line(String label, double base, double now, String unit) {
        String b = fmt(base), n = fmt(now);
        NamedTextColor col = Math.abs(now - base) < 1e-9 ? NamedTextColor.GRAY : now < base ? NamedTextColor.GREEN : NamedTextColor.RED;
        Component c = Component.text(label + ": ", NamedTextColor.GRAY).append(Component.text(n + unit, col));
        if (!b.equals(n)) c = c.append(Component.text("  (was " + b + unit + ")", NamedTextColor.DARK_GRAY));
        return c.append(Component.newline());
    }
    private static String fmt(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.format(java.util.Locale.ROOT, "%.2f", v); }
    private static String plain(String legacy) { return legacy == null ? "" : legacy.replaceAll("&[0-9a-fk-or]", ""); }

    @EventHandler
    public void onClick(PlayerCustomClickEvent e) {
        Key id = e.getIdentifier();
        if (!id.namespace().equals(NS) || !id.value().startsWith("attachments/")) return;
        if (!(e.getCommonConnection() instanceof PlayerGameConnection conn)) return;
        Player p = conn.getPlayer();
        String action = id.value().substring("attachments/".length());
        if (action.equals("close")) { p.closeDialog(); return; }
        if (!action.equals("apply")) return;
        DialogResponseView view = e.getDialogResponseView();
        plugin.getServer().getScheduler().runTask(plugin, () -> { apply(p, view); if (!open(p)) p.closeDialog(); });
    }

    /** Move the chosen attachments between the inventory and the gun. Backend rules (0.40): a slot the weapon does not enable and
     *  an attachment that does not fit are refused here as well as hidden in the menu; stock parts are never taken from or given
     *  to the inventory; a changed caliber unloads the old rounds. */
    private void apply(Player p, DialogResponseView view) {
        ItemStack held = p.getInventory().getItemInMainHand();
        GunType gun = registry.gunOf(held);
        if (gun == null || view == null) return;
        PlayerInventory inv = p.getInventory();
        Map<WeaponBallisticsOriginSolver.Role, AttachmentType> mounted = registry.mounted(held);
        boolean changed = false, caliber = false;
        for (WeaponBallisticsOriginSolver.Role slot : Registry.SLOT_ORDER) {
            if (!registry.slotAllowed(gun, slot)) continue;
            String want = view.getText(slot.slot());
            if (want == null) continue;
            AttachmentType cur = mounted.get(slot);
            AttachmentType def = registry.defaultAttachment(gun, slot);
            AttachmentType next;
            if (want.equals(DEFAULT)) next = def;
            else if (want.equals(NONE)) next = null;
            else next = registry.attachment(want);
            if (cur == next) continue;
            if (next != null && (!registry.canMount(gun, next) || next.slot() != slot)) { p.sendMessage(Component.text(plain(next.name()) + " does not fit this weapon.", NamedTextColor.RED)); continue; }
            if (next != null && !next.isDefault() && next != def) {
                // take one from the inventory - the menu offered only what the player has
                int from = -1;
                for (int i = 0; i < inv.getSize(); i++) { AttachmentType a = registry.attachmentOf(inv.getItem(i)); if (a == next && i != inv.getHeldItemSlot()) { from = i; break; } }
                if (from < 0) { p.sendMessage(Component.text("You no longer have " + plain(next.name()) + ".", NamedTextColor.RED)); continue; }
                ItemStack it = inv.getItem(from);
                if (it.getAmount() > 1) it.setAmount(it.getAmount() - 1); else inv.setItem(from, null);
            }
            if (cur != null && !cur.isDefault() && cur != def) {
                var left = inv.addItem(registry.buildAttachment(cur));
                left.values().forEach(l -> p.getWorld().dropItemNaturally(p.getLocation(), l));
            }
            if (!registry.setMounted(held, slot, next)) continue;
            changed = true;
            if (slot == WeaponBallisticsOriginSolver.Role.MOUNT_MAGAZINE) caliber = true;
        }
        if (!changed) return;
        inv.setItemInMainHand(held);
        if (caliber) { plugin.controller().caliberChanged(p, held, gun); inv.setItemInMainHand(held); }
        p.playSound(p.getLocation(), plugin.getConfig().getString("attachments.sound", "minecraft:block.iron_trapdoor.close"), 0.7f, 1.4f);
        if (plugin.rig() != null) plugin.rig().refreshAttachments(p);
    }
}
