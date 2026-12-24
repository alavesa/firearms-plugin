package fi.alavesa.firearms;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * {@code /fa anim ...} (0.42): live editing of every stance state's translation offset and Euler rotation, per weapon or as the
 * global default, applied to the running {@link ComposableWeaponAnimator} at once and written back to the YAML.
 * <pre>
 *   /fa anim offset <weapon|default> <state> <x> <y> <z>        right, up, back in blocks (~ keeps, ~0.01 adds)
 *   /fa anim rotate <weapon|default> <state> <pitch> <yaw> <roll>   degrees
 *   /fa anim info   <weapon|default> <state>
 *   /fa anim reset  <weapon|default> <state>
 * </pre>
 * States: IDLE, CROUCH, RUN, ADS, INSPECT_OFFSET. {@code weapon} is a gun id, a shield id, {@code held} (the rig the player is
 * holding) or {@code default}. A gun's values go to guns.yml {@code guns.<id>.sway.<state>}, a shield's to shields.yml, the
 * default to config.yml {@code sway.<state>}. Shields have no CROUCH / RUN posture, so those states are refused for them.
 */
final class WeaponAnimCommand {
    private static final double MAX_OFFSET = 2.0, MAX_ROTATION = 360.0;
    private final FirearmsPlugin plugin;

    WeaponAnimCommand(FirearmsPlugin plugin) { this.plugin = plugin; }

    /** One resolved target: a gun, a shield, or the global default. */
    private record Target(String label, GunType gun, ShieldType shield) {
        boolean isDefault() { return gun == null && shield == null; }
    }

    boolean run(CommandSender sender, String[] args) {
        // args[0] = "anim"
        if (!sender.hasPermission("firearms.admin")) { sender.sendMessage(Component.text("No permission.", NamedTextColor.RED)); return true; }
        if (args.length < 4) return usage(sender);
        String verb = args[1].toLowerCase(Locale.ROOT);
        Target t = resolve(sender, args[2]);
        if (t == null) { sender.sendMessage(Component.text("Unknown weapon: " + args[2] + "  (a gun id, a shield id, held or default)", NamedTextColor.RED)); return true; }
        String key = ComposableWeaponAnimator.keyOf(args[3]);
        if (key == null) { sender.sendMessage(Component.text("Unknown state: " + args[3] + "  (" + String.join(", ", ComposableWeaponAnimator.STATES) + ")", NamedTextColor.RED)); return true; }
        if (t.shield() != null && !key.equals("idle")) {
            sender.sendMessage(Component.text(t.label() + " is a shield: shields keep the walk / run sway but have no " + args[3].toUpperCase(Locale.ROOT) + " posture. Only IDLE can be offset on a shield.", NamedTextColor.YELLOW));
            return true;
        }
        switch (verb) {
            case "info" -> { info(sender, t, key, args[3]); return true; }
            case "offset", "move", "position" -> { return edit(sender, t, key, args, true); }
            case "rotate", "rotation", "rot" -> { return edit(sender, t, key, args, false); }
            case "reset", "clear" -> { return reset(sender, t, key, args[3]); }
            default -> { return usage(sender); }
        }
    }

    private boolean usage(CommandSender s) {
        s.sendMessage(Component.text("/fa anim offset <weapon|default> <state> <x> <y> <z>   (blocks: right, up, back; ~ keeps, ~0.02 adds)", NamedTextColor.YELLOW));
        s.sendMessage(Component.text("/fa anim rotate <weapon|default> <state> <pitch> <yaw> <roll>   (degrees)", NamedTextColor.YELLOW));
        s.sendMessage(Component.text("/fa anim info <weapon|default> <state>   |   /fa anim reset <weapon|default> <state>", NamedTextColor.YELLOW));
        s.sendMessage(Component.text("states: " + String.join(", ", ComposableWeaponAnimator.STATES) + "   weapon: a gun / shield id, held, or default", NamedTextColor.GRAY));
        return true;
    }

    private Target resolve(CommandSender sender, String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.equals("default") || n.equals("global")) return new Target("default", null, null);
        if (n.equals("held") && sender instanceof Player p) {
            GunType g = plugin.registry.rigGunOf(p.getInventory().getItemInMainHand());
            if (g == null) { ShieldType s = plugin.registry.shieldOf(p.getInventory().getItemInOffHand()); if (s != null) return new Target(s.id(), plugin.registry.shieldGun(s.id()), s); return null; }
            if (g.isShield()) { ShieldType s = plugin.registry.shield(g.id()); return s == null ? null : new Target(s.id(), g, s); }
            return new Target(g.id(), g, null);
        }
        GunType g = plugin.registry.gun(n);
        if (g != null) return new Target(g.id(), g, null);
        ShieldType s = plugin.registry.shield(n);
        if (s != null) return new Target(s.id(), plugin.registry.shieldGun(s.id()), s);
        return null;
    }

    // ------------------------------------------------------------------ read / write

    private static String path(String key, boolean offset) { return key + (offset ? ".offset" : ".rotation"); }

    /** The effective values for the target: its own section, else the default. */
    private double[] current(Target t, String key, boolean offset) {
        ComposableWeaponAnimator a = plugin.animator();
        GunType g = t.gun();
        return offset ? a.stateOffset(g, key) : a.stateRotation(g, key);
    }

    private boolean hasOwn(Target t, String key, boolean offset) {
        if (t.isDefault()) return true;
        var sw = t.gun() == null ? null : t.gun().sway();
        return sw != null && sw.contains(path(key, offset));
    }

    private void info(CommandSender s, Target t, String key, String stateName) {
        double[] off = current(t, key, true), rot = current(t, key, false);
        String src = t.isDefault() ? "config.yml sway." + key : (hasOwn(t, key, true) || hasOwn(t, key, false) ? (t.shield() != null ? "shields.yml" : "guns.yml") + " " + t.label() + ".sway." + key + " (own)" : "default (config.yml sway." + key + ")");
        s.sendMessage(Component.text(t.label() + " " + stateName.toUpperCase(Locale.ROOT) + "  (" + src + ")", NamedTextColor.GOLD));
        s.sendMessage(Component.text("  translation (x right, y up, z back; blocks): " + fmt(off), NamedTextColor.YELLOW));
        s.sendMessage(Component.text("  rotation (pitch, yaw, roll; degrees):         " + fmt(rot), NamedTextColor.YELLOW));
    }

    private boolean edit(CommandSender s, Target t, String key, String[] args, boolean offset) {
        if (args.length < 7) return usage(s);
        double[] v = current(t, key, offset).clone();
        try {
            for (int i = 0; i < 3; i++) {
                double x = rel(args[4 + i], v[i]);
                if (!Double.isFinite(x)) throw new NumberFormatException(args[4 + i]);
                double lim = offset ? MAX_OFFSET : MAX_ROTATION;
                v[i] = Math.max(-lim, Math.min(lim, x));
            }
        } catch (NumberFormatException ex) { s.sendMessage(Component.text("Numbers please: " + ex.getMessage(), NamedTextColor.RED)); return true; }
        // an offset edit alone must not drop the other half: write both halves of the state so the section reads back whole
        double[] other = current(t, key, !offset);
        if (!write(s, t, key, offset ? v : other, offset ? other : v)) return true;
        apply(t);
        s.sendMessage(Component.text(t.label() + " " + args[3].toUpperCase(Locale.ROOT) + ": " + (offset ? "offset " : "rotation ") + fmt(v) + "  -> saved to " + file(t) + ", live now", NamedTextColor.GREEN));
        return true;
    }

    private boolean reset(CommandSender s, Target t, String key, String stateName) {
        if (t.isDefault()) {
            plugin.getConfig().set("sway." + path(key, true), null);
            plugin.getConfig().set("sway." + path(key, false), null);
            plugin.saveConfig();
        } else if (!write(s, t, key, null, null)) return true;
        apply(t);
        s.sendMessage(Component.text(t.label() + " " + stateName.toUpperCase(Locale.ROOT) + " reset to " + (t.isDefault() ? "the shipped defaults" : "the default (config.yml sway." + key + ")") + "; saved to " + file(t) + ", live now", NamedTextColor.GREEN));
        return true;
    }

    private String file(Target t) { return t.isDefault() ? "config.yml" : t.shield() != null ? "shields.yml" : plugin.registry.sourceOf(t.label()) != null ? plugin.registry.sourceOf(t.label()) : "guns.yml"; }

    /** Write (or with null remove) the state's offset + rotation. */
    private boolean write(CommandSender s, Target t, String key, double[] off, double[] rot) {
        if (t.isDefault()) {
            plugin.getConfig().set("sway." + path(key, true), off == null ? null : list(off));
            plugin.getConfig().set("sway." + path(key, false), rot == null ? null : list(rot));
            plugin.saveConfig();
            return true;
        }
        String where = file(t);
        try {
            GunFiles.Place at;
            if (t.shield() != null) { File f = new File(plugin.getDataFolder(), "shields.yml"); at = new GunFiles.Place(f, GunFiles.strict(f), "shields." + t.label() + "."); }
            else at = GunFiles.place(plugin.getDataFolder(), t.label());   // guns.yml, or the gun's own guns/<id>.yml
            if (at == null) { s.sendMessage(Component.text(t.label() + " is in no file any more - run /firearms reload.", NamedTextColor.RED)); return false; }
            String base = "sway." + key + ".";
            at.set(base + "offset", off == null ? null : list(off));
            at.set(base + "rotation", rot == null ? null : list(rot));
            at.save();
        } catch (java.io.IOException ex) { s.sendMessage(Component.text("Nothing was written to " + where + ": " + ex.getMessage(), NamedTextColor.RED)); return false; }
        return true;
    }

    /** Re-read the registry (a per-weapon edit) and re-send every rig so the change shows on the gun in the hand. */
    private void apply(Target t) {
        if (!t.isDefault()) plugin.registry.load();
        if (plugin.rig() != null) plugin.rig().refreshAll();
    }

    // ------------------------------------------------------------------ tab completion

    List<String> tab(CommandSender sender, String[] args) {
        if (args.length == 2) return filter(Stream.of("offset", "rotate", "info", "reset"), args[1]);
        if (args.length == 3) {
            List<String> ids = new ArrayList<>(List.of("default", "held"));
            ids.addAll(plugin.registry.gunIds());
            ids.addAll(plugin.registry.shieldIds());
            return filter(ids.stream(), args[2]);
        }
        if (args.length == 4) return filter(ComposableWeaponAnimator.STATES.stream(), args[3]);
        if (args.length >= 5 && args.length <= 7 && (args[1].equalsIgnoreCase("offset") || args[1].equalsIgnoreCase("rotate"))) {
            Target t = resolve(sender, args[2]);
            String key = ComposableWeaponAnimator.keyOf(args[3]);
            if (t != null && key != null) {
                double[] v = current(t, key, args[1].equalsIgnoreCase("offset"));
                return filter(Stream.of(String.valueOf(Math.round(v[args.length - 5] * 1000) / 1000.0), "~", "0"), args[args.length - 1]);
            }
            return List.of("~", "0");
        }
        return List.of();
    }

    // ------------------------------------------------------------------ small helpers

    private static double rel(String a, double cur) {
        if (a.equals("~")) return cur;
        return FirearmsCommand.rel(a, cur);
    }
    private static List<Double> list(double[] v) { return List.of(round(v[0]), round(v[1]), round(v[2])); }
    private static double round(double d) { return Math.round(d * 10000) / 10000.0; }
    private static String fmt(double[] v) { return "[" + round(v[0]) + ", " + round(v[1]) + ", " + round(v[2]) + "]"; }
    private static List<String> filter(Stream<String> options, String prefix) {
        String p = prefix.toLowerCase(Locale.ROOT);
        return options.filter(o -> o.toLowerCase(Locale.ROOT).startsWith(p)).toList();
    }
}
