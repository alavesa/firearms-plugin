package fi.alavesa.firearms;

import org.bukkit.GameMode;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Runs the imported Shadertoy shaders ({@link ShadertoyToMinecraftTranslator}) per weapon (0.42).
 * <ul>
 *   <li><b>ADS</b>: the held gun's {@code ads-shader:} (guns.yml), overridden by the {@code ads-shader:} of the SIGHT attachment
 *       mounted on it (attachments.yml), runs while the player aims down the sights.</li>
 *   <li><b>Flashlight</b>: the {@code flashlight-shader:} of a flashlight gun (guns.yml, kind: flashlight) or of the SIDE rail
 *       light on the held gun (attachments.yml) runs while that light is on.</li>
 * </ul>
 * The activation channel is the server-side post effect list of the player (26.3: {@code ServerPlayer.addPostEffect} +
 * {@code ClientboundPostEffectsPacket}, the same channel the flashbang and the flashlight look use and rig-verified): a
 * post effect cannot read plugin state, so each shader is shipped as N effects {@code firearms:st_<id>_<k>} whose
 * {@code Intensity} is k / N, and a smoothed 0..1 state (the aim progress, the light's on-progress) is stepped through
 * them - a fade that starts the tick the player aims and ends the tick they stop. Leaving the sights, swapping the weapon,
 * dropping it, dying, quitting: the effect is removed in that same tick, no fade (a swap must never carry the old
 * weapon's scope into the new one). Two channels (ADS, flashlight) can run at once, each its own effect.
 */
final class PostEffectTriggerController implements Listener {
    private static final class Channel {
        String shader;          // the library id wanted / shown, null = none
        double value;           // smoothed 0..1
        int level;              // the level shown now (0 = no effect)
        String applied;         // the post effect id on the player's list, null = none
    }
    private static final class St { final Channel ads = new Channel(), light = new Channel(); }

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final Map<UUID, St> states = new HashMap<>();
    private volatile ShadertoyToMinecraftTranslator.Library library = new ShadertoyToMinecraftTranslator.Library();
    private final java.util.Set<String> warned = new java.util.HashSet<>();

    PostEffectTriggerController(FirearmsPlugin plugin, Registry registry) { this.plugin = plugin; this.registry = registry; }

    ShadertoyToMinecraftTranslator.Library library() { return library; }
    void library(ShadertoyToMinecraftTranslator.Library lib) { this.library = lib; warned.clear(); }
    boolean enabled() { return plugin.getConfig().getBoolean("shaders.enabled", true) && PostEffects.available(); }

    /** Every tick: aim and light progress, the effect swaps. */
    void tick() {
        if (!enabled() || library.byId.isEmpty()) { if (!states.isEmpty()) clearAll(); return; }
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            St st = states.get(p.getUniqueId());
            ItemStack held = p.getInventory().getItemInMainHand();
            GunType g = registry.gunOf(held);
            boolean live = g != null && !g.isShield() && p.getGameMode() != GameMode.SPECTATOR && !p.isDead();
            String adsWant = null, lightWant = null;
            double adsTarget = 0, lightTarget = 0;
            if (live) {
                if (!g.isFlashlight()) {
                    adsWant = resolve(adsShaderName(held, g), "ads");
                    if (adsWant != null && plugin.controller() != null && plugin.controller().isAiming(p)) adsTarget = aimStrength(p);
                }
                lightWant = resolve(flashlightShaderName(held, g), "flashlight");
                if (lightWant != null && plugin.flashlights() != null && plugin.flashlights().on(p)) lightTarget = 1;
            }
            if (st == null) {
                if (adsWant == null && lightWant == null) continue;
                st = new St();
                states.put(p.getUniqueId(), st);
            }
            step(p, st.ads, adsWant, adsTarget, cfgTicks("ads-fade-in-ticks", 3), cfgTicks("ads-fade-out-ticks", 2));
            step(p, st.light, lightWant, lightTarget, cfgTicks("flashlight-fade-in-ticks", 4), cfgTicks("flashlight-fade-out-ticks", 4));
            if (st.ads.shader == null && st.light.shader == null && st.ads.applied == null && st.light.applied == null) states.remove(p.getUniqueId());
        }
        // players that left the server are cleaned by the quit event; a state without a player (a crash path) is dropped here
        states.keySet().removeIf(id -> plugin.getServer().getPlayer(id) == null);
    }

    /** The player's aim progress (the animator's eased hip -> sights value); the sights hold at 1. Falls back to 1 without it. */
    private double aimStrength(Player p) {
        double t = plugin.animator() == null ? 1 : plugin.animator().aimT(p);
        return Math.max(0, Math.min(1, t));
    }

    private int cfgTicks(String key, int def) { return Math.max(1, plugin.getConfig().getInt("shaders." + key, def)); }

    /** One channel for one tick. */
    private void step(Player p, Channel ch, String want, double target, int fadeIn, int fadeOut) {
        List<String> remove = new ArrayList<>(2), add = new ArrayList<>(2);
        if (!java.util.Objects.equals(ch.shader, want)) {
            // another weapon / another shader / none: the old effect goes NOW, the new one starts from 0
            if (ch.applied != null) remove.add(ch.applied);
            ch.applied = null; ch.level = 0; ch.value = 0;
            ch.shader = want;
        }
        if (ch.shader != null) {
            double d = target > ch.value ? 1.0 / fadeIn : -1.0 / fadeOut;
            ch.value = target > ch.value ? Math.min(target, ch.value + d) : Math.max(target, ch.value + d);
            int levels = library.levels;
            int level = (int) Math.round(ch.value * levels);
            if (target >= 1 && ch.value >= 1) level = levels;
            if (level != ch.level || (level > 0 && ch.applied == null)) {
                if (ch.applied != null) remove.add(ch.applied);
                ch.applied = level > 0 ? library.effect(ch.shader, level) : null;
                if (ch.applied != null) add.add(ch.applied);
                ch.level = level;
            }
        }
        if (!remove.isEmpty() || !add.isEmpty()) {
            if (!PostEffects.update(p, remove, add)) plugin.getLogger().warning("Shader post effect could not be applied: " + PostEffects.problem());
        }
    }

    // ------------------------------------------------------------------ what the held weapon asks for

    /** The ads-shader of the held gun: the mounted SIGHT's own wins, else the gun's guns.yml entry. */
    String adsShaderName(ItemStack held, GunType g) {
        AttachmentType sight = registry.mounted(held).get(WeaponBallisticsOriginSolver.Role.MOUNT_SIGHT);
        String s = sight == null ? null : registry.attachmentString(sight, "ads-shader");
        if (s != null) return s;
        ConfigurationSection c = registry.gunSection(g);
        return c == null ? null : blankToNull(c.getString("ads-shader"));
    }

    /** The flashlight-shader of a flashlight gun, or of the rail light in the held gun's SIDE slot. */
    String flashlightShaderName(ItemStack held, GunType g) {
        if (g.isFlashlight()) { ConfigurationSection c = registry.gunSection(g); return c == null ? null : blankToNull(c.getString("flashlight-shader")); }
        AttachmentType side = registry.sideLight(held);
        return side == null ? null : registry.attachmentString(side, "flashlight-shader");
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    /** A name from the config -> a library id, with one console warning per missing name. */
    private String resolve(String name, String folder) {
        if (name == null) return null;
        String id = library.resolve(name, folder);
        if (id == null || !library.has(id)) {
            if (warned.add(name)) plugin.getLogger().warning("Shader '" + name + "' is not in plugins/Firearms/shaders/ (or failed to translate: see the /firearms pack report) - no screen effect for it.");
            return null;
        }
        return id;
    }

    // ------------------------------------------------------------------ clean up

    /** Take every effect of this player off (quit / death: no fade). */
    void clear(Player p, boolean send) {
        St st = states.remove(p.getUniqueId());
        if (st == null || !send || !p.isOnline()) return;
        List<String> remove = new ArrayList<>(2);
        if (st.ads.applied != null) remove.add(st.ads.applied);
        if (st.light.applied != null) remove.add(st.light.applied);
        if (!remove.isEmpty()) PostEffects.update(p, remove, List.of());
    }
    void clearAll() {
        for (Player p : plugin.getServer().getOnlinePlayers()) clear(p, true);
        states.clear();
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) { states.remove(e.getPlayer().getUniqueId()); }
    @EventHandler public void onDeath(PlayerDeathEvent e) { clear(e.getEntity(), true); }
    @EventHandler public void onRespawn(PlayerRespawnEvent e) { states.remove(e.getPlayer().getUniqueId()); }   // a new ServerPlayer: its effect list is empty again
}
