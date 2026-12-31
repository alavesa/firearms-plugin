package fi.alavesa.firearms;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Drives the shooter's screen flash ({@link MuzzleFlashPostFx}) from the server's per-player post-effect list (26.3).
 * Every shot that shows a flash ({@link AttachmentType.Loadout#flash()}: a suppressed shot shows none) starts a pulse at the
 * peak level and the pulse fades over {@code flash.screen.ticks} ticks, one level step per tick, so the flash is on screen for
 * 1-3 ticks whatever the fire rate; the next shot of full-auto fire restarts it. Own ids only: no other post effect of the
 * player (sights, flashlight look, flashbang) is ever removed or replaced here, and a pulse over a running sights shader
 * simply stacks on it.
 */
final class MuzzleFlashFx implements Listener {
    private static final class St { int peak, ttl, total; String applied; }

    private final FirearmsPlugin plugin;
    private final Map<UUID, St> states = new HashMap<>();

    MuzzleFlashFx(FirearmsPlugin plugin) { this.plugin = plugin; }

    boolean enabled() { return plugin.getConfig().getBoolean("flash.screen.enabled", true) && PostEffects.available(); }

    /** A flash-showing shot was fired by {@code p}. */
    void pulse(Player p, boolean aiming) {
        if (!enabled() || !p.isOnline()) return;
        double factor = aiming ? Math.max(0, Math.min(1, plugin.getConfig().getDouble("flash.screen.ads-factor", 0.6))) : 1.0;
        int peak = (int) Math.round(MuzzleFlashPostFx.LEVELS * factor);
        if (peak < 1) return;
        St st = states.computeIfAbsent(p.getUniqueId(), k -> new St());
        st.peak = peak;
        st.total = Math.max(1, Math.min(6, plugin.getConfig().getInt("flash.screen.ticks", 3)));
        st.ttl = st.total;
        show(p, st, levelOf(st));
    }

    /** Every tick: one fade step per running pulse; the last step takes the effect off. */
    void tick() {
        if (states.isEmpty()) return;
        for (var it = states.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            Player p = plugin.getServer().getPlayer(e.getKey());
            St st = e.getValue();
            if (p == null || !p.isOnline()) { it.remove(); continue; }
            st.ttl--;
            if (st.ttl <= 0) { show(p, st, 0); it.remove(); continue; }
            show(p, st, levelOf(st));
        }
    }

    /** The level for the ticks left: the peak at the start, stepping down to 1 on the last visible tick. */
    static int level(int peak, int ttl, int total) {
        if (ttl <= 0) return 0;
        return Math.max(1, (int) Math.ceil(peak * (double) ttl / Math.max(1, total)));
    }
    private int levelOf(St st) { return level(st.peak, st.ttl, st.total); }

    private void show(Player p, St st, int level) {
        String want = level > 0 ? MuzzleFlashPostFx.id(level) : null;
        if (java.util.Objects.equals(want, st.applied)) return;
        if (!PostEffects.swap(p, st.applied, want)) plugin.getLogger().warning("Muzzle flash post effect could not be applied: " + PostEffects.problem());
        st.applied = want;
    }

    /** Take the effect off at once (death, quit, shutdown): no fade. */
    void clear(Player p, boolean send) {
        St st = states.remove(p.getUniqueId());
        if (st == null || st.applied == null || !send || !p.isOnline()) return;
        PostEffects.swap(p, st.applied, null);
    }
    void clearAll() {
        for (Player p : plugin.getServer().getOnlinePlayers()) clear(p, true);
        states.clear();
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) { states.remove(e.getPlayer().getUniqueId()); }
    @EventHandler public void onDeath(PlayerDeathEvent e) { clear(e.getEntity(), true); }
    @EventHandler public void onRespawn(PlayerRespawnEvent e) { states.remove(e.getPlayer().getUniqueId()); }   // a new ServerPlayer: its list is empty again
}
