package fi.alavesa.firearms;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * /viewmodel: each player's own placement of the first-person gun - one offset (right, up, forward) for EVERY gun,
 * applied by the display rig for that player only, at once, without touching the pack. Each value is -5..5 in
 * sixteenths of a block (the unit of a model pixel). Where a gun sits relative to the other guns is the model's
 * own business (/firearms pose, baked into the pack for everybody); this only shifts the whole view for one player.
 * Stored in plugins/Firearms/viewmodels.yml.
 */
public final class Viewmodels implements org.bukkit.command.CommandExecutor, TabCompleter {
    /** One player's offset in sixteenths of a block: right, up, forward - and their locomotion-sway switch. */
    public static final class Setting {
        public double x, y, z;
        /** false = this player's client has View Bobbing off (they said so with /viewmodel bobbing off): no walk / run sway
         *  on their gun. A server cannot read that client option, so it is the player's own switch. */
        public boolean bobbing = true;
        /** 0.46: this player's own hand-flip choice (/viewmodel hands flip on|off); null = the gun's / config.yml's setting. */
        public Boolean flipHands;
        boolean isDefault() { return x == 0 && y == 0 && z == 0 && bobbing && flipHands == null; }
    }

    static final double MAX = 5.0;

    private final FirearmsPlugin plugin;
    private final Map<UUID, Setting> settings = new ConcurrentHashMap<>();
    private final File file;

    public Viewmodels(FirearmsPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "viewmodels.yml");
        load();
    }

    /** The offset in force for this player (stock when none). */
    public Setting of(Player p) {
        Setting s = settings.get(p.getUniqueId());
        return s == null ? new Setting() : s;
    }

    static double clamp(double v) { return !Double.isFinite(v) ? 0 : Math.max(-MAX, Math.min(MAX, v)); }

    private void load() {
        settings.clear();
        if (!file.exists()) return;
        YamlConfiguration y;
        try { y = GunFiles.strict(file); }
        catch (java.io.IOException ex) { broken = true; plugin.getLogger().severe("[config] " + ex.getMessage() + "  -> no player offsets are loaded, and the file is not written until it is fixed"); return; }
        for (String id : y.getKeys(false)) {
            UUID u; try { u = UUID.fromString(id); } catch (IllegalArgumentException e) { continue; }
            var sec = y.getConfigurationSection(id);
            if (sec == null) continue;
            // 0.26 wrote per-gun sections ("*" / gun id, in blocks); only the "*" one is carried over, in pixels
            if (sec.contains("x")) read(u, sec.getDouble("x"), sec.getDouble("y"), sec.getDouble("z"), sec.getBoolean("bobbing", true), sec.contains("flip-hands") ? sec.getBoolean("flip-hands") : null);
            else if (sec.getConfigurationSection("*") != null) { var g = sec.getConfigurationSection("*"); read(u, g.getDouble("x") * 16, g.getDouble("y") * 16, g.getDouble("z") * 16, true); }
        }
    }
    private void read(UUID u, double x, double y, double z, boolean bobbing) { read(u, x, y, z, bobbing, null); }
    private void read(UUID u, double x, double y, double z, boolean bobbing, Boolean flip) {
        Setting s = new Setting(); s.x = clamp(x); s.y = clamp(y); s.z = clamp(z); s.bobbing = bobbing; s.flipHands = flip;
        if (!s.isDefault()) settings.put(u, s);
    }

    private boolean broken;

    private void save() {
        if (broken) return;
        YamlConfiguration y = new YamlConfiguration();
        for (var e : settings.entrySet()) { String k = e.getKey().toString(); y.set(k + ".x", e.getValue().x); y.set(k + ".y", e.getValue().y); y.set(k + ".z", e.getValue().z); if (!e.getValue().bobbing) y.set(k + ".bobbing", false); if (e.getValue().flipHands != null) y.set(k + ".flip-hands", e.getValue().flipHands); }
        try { GunFiles.save(y, file); } catch (Exception ex) { plugin.getLogger().warning("viewmodels.yml could not be saved: " + ex.getMessage()); }
    }

    /** The player's locomotion-sway switch (/viewmodel bobbing on|off, /firearms bobbing on|off). */
    public void setBobbing(Player p, boolean on) {
        Setting s = settings.get(p.getUniqueId());
        if (s == null) { s = new Setting(); settings.put(p.getUniqueId(), s); }
        s.bobbing = on;
        if (s.isDefault()) settings.remove(p.getUniqueId());
        save();
    }

    /** The player's own hand-flip choice: true / false, null = follow the gun's and config.yml's setting (/viewmodel hands flip on|off|default). */
    public void setFlipHands(Player p, Boolean flip) {
        Setting s = settings.get(p.getUniqueId());
        if (s == null) { s = new Setting(); settings.put(p.getUniqueId(), s); }
        s.flipHands = flip;
        if (s.isDefault()) settings.remove(p.getUniqueId());
        save();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        // console / admin form: /viewmodel <player> <right> <up> <forward> | reset | show
        if (args.length >= 2 && (!(sender instanceof Player) || sender.hasPermission("firearms.admin"))) {
            Player other = plugin.getServer().getPlayerExact(args[0]);
            if (other != null) {
                String[] rest = java.util.Arrays.copyOfRange(args, 1, args.length);
                boolean ok = apply(other, rest);
                if (ok) { Setting now = of(other); sender.sendMessage(Component.text(other.getName() + " viewmodel offset: " + fmt(now.x) + " " + fmt(now.y) + " " + fmt(now.z), NamedTextColor.GREEN)); }
                else sender.sendMessage(Component.text("/viewmodel <player> <right> <up> <forward> | reset | show", NamedTextColor.YELLOW));
                return true;
            }
        }
        if (!(sender instanceof Player p)) { sender.sendMessage("Players only."); return true; }
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) { help(p); return true; }
        if (!apply(p, args)) { help(p); return true; }
        Setting now = of(p);
        if (args[0].equalsIgnoreCase("bobbing") || args[0].equalsIgnoreCase("sway") || args[0].equalsIgnoreCase("hands")) return true;
        p.sendMessage(Component.text("Viewmodel offset: right " + fmt(now.x) + ", up " + fmt(now.y) + ", forward " + fmt(now.z) + (now.isDefault() ? " (stock)" : "") + (now.bobbing ? "" : "; walk/run sway off"), NamedTextColor.GREEN));
        return true;
    }

    /** Parse and store an offset command for `p`; false = bad syntax. Refreshes the rig. */
    private boolean apply(Player p, String[] args) {
        String sub = args.length == 0 ? "show" : args[0].toLowerCase(Locale.ROOT);
        int i = sub.equals("offset") || sub.equals("set") ? 1 : 0;
        if (sub.equals("reset")) { settings.remove(p.getUniqueId()); }
        else if (sub.equals("show") || sub.equals("get")) { }
        else if (sub.equals("hands") || sub.equals("hand")) {
            // /viewmodel hands flip on|off|default  - which arm's skin each hand wears (0.46)
            String what = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
            if (!what.equals("flip") && !what.equals("show") && !what.isEmpty()) return false;
            if (what.equals("flip")) {
                if (args.length < 3) return false;
                String v = args[2].toLowerCase(Locale.ROOT);
                Boolean flip;
                if (v.equals("on") || v.equals("true") || v.equals("yes")) flip = Boolean.TRUE;
                else if (v.equals("off") || v.equals("false") || v.equals("no")) flip = Boolean.FALSE;
                else if (v.equals("default") || v.equals("reset") || v.equals("auto")) flip = null;
                else return false;
                setFlipHands(p, flip);
                plugin.refreshHandSkins(p);
            }
            Boolean now = of(p).flipHands;
            p.sendMessage(Component.text("Hand texture flip: " + (now == null ? "default (the gun's / server setting: " + (plugin.getConfig().getBoolean("hands.flip", false) ? "flipped" : "normal") + ")" : now ? "ON (each hand wears the other arm's skin, mirrored)" : "OFF (normal)"), NamedTextColor.GREEN));
            return true;
        }
        else if (sub.equals("bobbing") || sub.equals("sway")) {
            if (args.length < 2) return false;
            String v = args[1].toLowerCase(Locale.ROOT);
            boolean on = v.equals("on") || v.equals("true") || v.equals("yes");
            if (!on && !(v.equals("off") || v.equals("false") || v.equals("no"))) return false;
            setBobbing(p, on);
            p.sendMessage(Component.text(on ? "Walk / run sway on your gun: ON (your client has View Bobbing on)." : "Walk / run sway on your gun: OFF (matches a client with View Bobbing off; aiming, crouch cant, reload and inspect are unchanged).", NamedTextColor.GREEN));
            plugin.rig().refresh(p);
            return true;
        }
        else {
            if (args.length < i + 3) return false;
            Setting s = new Setting();
            s.bobbing = of(p).bobbing;   // moving the gun must not switch the walk sway back on
            s.flipHands = of(p).flipHands;
            try {
                for (int k = i; k < i + 3; k++) if (!Double.isFinite(Double.parseDouble(args[k]))) return false;   // "NaN" parses, and a NaN pose hides the gun
                s.x = clamp(Double.parseDouble(args[i]));
                s.y = clamp(Double.parseDouble(args[i + 1]));
                s.z = clamp(Double.parseDouble(args[i + 2]));
            } catch (NumberFormatException e) { return false; }
            if (s.isDefault()) settings.remove(p.getUniqueId()); else settings.put(p.getUniqueId(), s);
        }
        save();
        plugin.rig().refresh(p);
        return true;
    }

    private void help(Player p) {
        p.sendMessage(Component.text("/viewmodel <right> <up> <forward>   move your guns on screen; each -5..5, 1 = one sixteenth of a block (a model pixel)", NamedTextColor.YELLOW));
        p.sendMessage(Component.text("/viewmodel reset   |   /viewmodel show   |   /viewmodel bobbing on|off   (off = your client has View Bobbing off: no walk / run sway)", NamedTextColor.YELLOW));
        p.sendMessage(Component.text("/viewmodel hands flip on|off|default   (on = each hand wears the OTHER arm's skin, mirrored - for a skin whose arms look wrong the way round)", NamedTextColor.YELLOW));
        p.sendMessage(Component.text("Yours only, every gun, applied at once; no pack reload.", NamedTextColor.GRAY));
    }

    private static String fmt(double v) { return String.valueOf(Math.round(v * 100) / 100.0); }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) out.addAll(List.of("0", "reset", "show", "bobbing", "hands"));
        else if (args.length == 2 && args[0].equalsIgnoreCase("bobbing")) out.addAll(List.of("on", "off"));
        else if (args.length == 2 && args[0].equalsIgnoreCase("hands")) out.addAll(List.of("flip", "show"));
        else if (args.length == 3 && args[0].equalsIgnoreCase("hands")) out.addAll(List.of("on", "off", "default"));
        else if (args.length <= 3) out.add("0");
        String last = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(x -> !x.startsWith(last));
        return out;
    }
}
