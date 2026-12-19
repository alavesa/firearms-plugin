package fi.alavesa.firearms;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The unconscious / downed state (0.43). A player who is shot hard enough - health at or under
 * {@code unconscious.health-threshold}, {@code hit-shock-threshold} hits inside {@code hit-shock-window-seconds}, or a lethal
 * non-head shot while the lethal buffer is ready - collapses for {@code duration-seconds}:
 * <ul>
 *   <li>a JoltRagdolls physics ragdoll ({@link JoltRagdollBridge}) takes their place and the real player is hidden from everyone,
 *       or - without JoltRagdolls - the player lies prone, visible (the fallback), at their own position;</li>
 *   <li>every weapon, interaction, inventory, movement and block action is cancelled and the first-person rig is stowed
 *       (the held stack is never touched: its weapon_instance_uuid, ammo and attachments are exactly what they were, and the
 *       rig comes back by itself on the first tick after waking);</li>
 *   <li>two pooled invisible Interaction hitboxes (head, body) follow the ragdoll's live position and are the target of bullets and
 *       grenades: a hit is routed to the real player's health ({@code unconscious-damage-multiplier}), so the player stays killable;
 *       at 0 the session ends, the player is put at the ragdoll's final position and dies for real, credited to the shooter;</li>
 *   <li>blood is shed under the ragdoll every {@code bleed-interval-ticks} ({@link SingleEntityBloodPuddleManager});</li>
 *   <li>on waking (timer or {@code /fa revive}) the player stands at the ragdoll's exact final position, moved only as far as
 *       needed (a bounded search) to a spot where a 0.6 x 1.8 x 0.6 body fits, with low health and a short slowness.</li>
 * </ul>
 * All state is keyed by UUID; everything runs on the main thread.
 */
public final class UnconsciousStateManager implements Listener {
    private static final Set<UUID> DOWN = ConcurrentHashMap.newKeySet();
    /** Is this player unconscious right now? (static: the hit filter of Ballistics and the rig ask it without a plugin reference). */
    public static boolean isDown(UUID id) { return DOWN.contains(id); }
    static final String TAG = "firearms_ragdoll";

    private static final class Session {
        final UUID id; final int start; int end;
        Object body; boolean physics;
        UUID bodyBox, headBox;
        UUID attacker; String weapon = "";
        Location torso, head, lastSafe;
        float walkSpeed; boolean hid;
        int lastBleed, lastBar;
        Session(UUID id, int start, int end) { this.id = id; this.start = start; this.end = end; }
    }

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final JoltRagdollBridge bridge;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> boxOwner = new HashMap<>();          // hitbox entity -> the downed player
    private final Set<UUID> headBoxes = new java.util.HashSet<>();
    private final Map<UUID, Deque<Integer>> hits = new HashMap<>();   // the shock window
    private final Map<UUID, Integer> bufferReady = new HashMap<>();   // the lethal buffer: next tick it may be used again
    private final ArrayDeque<UUID> boxPool = new ArrayDeque<>();
    private org.bukkit.scheduler.BukkitTask task;
    private final Vector scratch = new Vector();

    public UnconsciousStateManager(FirearmsPlugin plugin, Registry registry) {
        this.plugin = plugin; this.registry = registry;
        this.bridge = new JoltRagdollBridge(plugin);
    }

    public void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        bridge.detect();
        plugin.getLogger().info("Unconscious state: " + (bridge.available() ? "JoltRagdolls ragdolls" : "fallback downed pose") + " (" + bridge.describe() + ")");
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        plugin.blood().bleedPointProvider(id -> {
            Session s = sessions.get(id);
            if (s != null && s.torso != null) return s.torso;
            Player p = Bukkit.getPlayer(id);
            return p == null ? null : p.getLocation();
        });
        int swept = 0;
        for (World w : plugin.getServer().getWorlds()) for (Entity e : w.getEntitiesByClass(Interaction.class)) if (e.getScoreboardTags().contains(TAG)) { e.remove(); swept++; }
        if (swept > 0) plugin.getLogger().info("Unconscious: removed " + swept + " leftover hitbox(es).");
    }

    /** Disable: wake everybody where they are, remove every ragdoll and hitbox, stop the task. */
    public void shutdown() {
        for (UUID id : new ArrayList<>(sessions.keySet())) { Player p = Bukkit.getPlayer(id); if (p != null) wake(p, false); else sessions.remove(id); }
        DOWN.clear();
        for (UUID id : new ArrayList<>(boxPool)) { Entity e = Bukkit.getEntity(id); if (e != null) e.remove(); }
        boxPool.clear(); boxOwner.clear(); headBoxes.clear();
        if (task != null) { task.cancel(); task = null; }
    }

    private boolean enabled() { return plugin.getConfig().getBoolean("unconscious.enabled", true); }
    private double cfg(String k, double d) { return plugin.getConfig().getDouble("unconscious." + k, d); }
    private int now() { return plugin.getServer().getCurrentTick(); }
    public boolean down(Player p) { return DOWN.contains(p.getUniqueId()); }
    /** A short description for /firearms. */
    public String bridgeInfo() { return (bridge.available() ? "JoltRagdolls: " : "fallback pose: ") + bridge.describe(); }

    // ------------------------------------------------------------------ the trigger (called by Ballistics / Grenades before damage)

    /**
     * A hit of `amount` (zone-, armour- and shield-adjusted) is about to land on `victim`. Returns the damage to apply normally, or a
     * negative number when this manager took the hit over (a downed player's hit, or a lethal hit turned into a collapse).
     */
    public double beforeDamage(Player victim, double amount, String zone, Player shooter, String weaponId, Vector dir, Location point) {
        if (!enabled() || victim.getGameMode() == GameMode.CREATIVE || victim.getGameMode() == GameMode.SPECTATOR) return amount;
        UUID id = victim.getUniqueId();
        if (DOWN.contains(id)) { downedHit(victim, amount, zone, shooter, weaponId, dir, point); return -1; }
        int t = now();
        Deque<Integer> h = hits.computeIfAbsent(id, k -> new ArrayDeque<>());
        int window = (int) (cfg("hit-shock-window-seconds", 6) * 20);
        while (!h.isEmpty() && t - h.peekFirst() > window) h.pollFirst();
        h.addLast(t);
        double hp = victim.getHealth() + victim.getAbsorptionAmount();
        double after = hp - amount;
        boolean headshot = "head".equals(zone);
        if (after <= 0) {
            if (!headshot && plugin.getConfig().getBoolean("unconscious.lethal-buffer.enabled", true) && t >= bufferReady.getOrDefault(id, 0)) {
                bufferReady.put(id, t + (int) (plugin.getConfig().getDouble("unconscious.lethal-buffer.cooldown-seconds", 120) * 20));
                double pool = Math.min(victim.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue(), plugin.getConfig().getDouble("unconscious.lethal-buffer.downed-health", 8.0));
                victim.setAbsorptionAmount(0);
                victim.setHealth(Math.max(1.0, pool));
                collapse(victim, dir, shooter, weaponId, false);
                return -1;
            }
            return amount;   // a headshot, or the buffer is on cooldown: a real death
        }
        boolean shock = h.size() >= Math.max(1, (int) cfg("hit-shock-threshold", 4));
        if (after <= cfg("health-threshold", 6.0) || shock) {
            // the damage lands as usual, and the collapse follows one tick later when the player is still alive
            UUID atk = shooter == null ? null : shooter.getUniqueId();
            Vector d = dir == null ? new Vector() : dir.clone();
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Player pl = Bukkit.getPlayer(id);
                if (pl != null && pl.isOnline() && !pl.isDead() && !DOWN.contains(id) && pl.getHealth() > 0) collapse(pl, d, atk == null ? null : Bukkit.getPlayer(atk), weaponId, shock);
            });
        }
        return amount;
    }

    /** A burst of trauma not counted as a bullet (a grenade): the same rules through beforeDamage. */
    public double explosion(Player victim, double amount, Player thrower, String id) { return beforeDamage(victim, amount, "body", thrower, id, new Vector(), victim.getLocation()); }

    // ------------------------------------------------------------------ down

    /** Put `victim` into the unconscious state now (the trigger rules call this; so does /fa down). */
    public boolean collapse(Player victim, Vector dir, Player shooter, String weaponId, boolean shock) {
        if (!enabled() || DOWN.contains(victim.getUniqueId()) || victim.isDead() || !victim.isOnline()) return false;
        if (victim.getGameMode() == GameMode.CREATIVE || victim.getGameMode() == GameMode.SPECTATOR) return false;
        UUID id = victim.getUniqueId();
        int dur = (int) (cfg("duration-seconds", 20) * 20 + (shock ? cfg("duration-shock-bonus-seconds", 0) * 20 : 0));
        Session s = new Session(id, now(), now() + Math.max(40, dur));
        s.attacker = shooter == null ? null : shooter.getUniqueId();
        s.weapon = weaponId == null ? "" : weaponId;
        s.walkSpeed = victim.getWalkSpeed();
        s.lastSafe = victim.getLocation().clone();
        sessions.put(id, s);
        DOWN.add(id);
        hits.remove(id);
        // stow the rig and put the weapon away (the held stack is not touched)
        if (plugin.rig() != null) { plugin.rig().hide(victim); plugin.rig().hideOff(victim); }
        if (plugin.flashlights() != null && plugin.flashlights().on(victim)) { GunType g = registry.gunOf(victim.getInventory().getItemInMainHand()); plugin.flashlights().set(victim, g, false); }
        if (plugin.controller() != null) plugin.controller().downed(victim);
        // the body
        Vector push = dir == null ? new Vector() : dir.clone().multiply(0.6);
        Vector v = victim.getVelocity().clone().add(push);
        Location at = victim.getLocation().clone();
        s.body = bridge.spawn(victim, at, v);
        s.physics = bridge.isPhysics(s.body);
        s.torso = at.clone().add(0, 0.3, 0); s.head = at.clone().add(0, 0.5, 0);
        victim.setWalkSpeed(0f);
        victim.setSprinting(false);
        victim.setPose(Pose.SWIMMING, true);
        victim.setNoDamageTicks(0);
        if (s.physics) {
            for (Player viewer : Bukkit.getOnlinePlayers()) if (viewer != victim) viewer.hidePlayer(plugin, victim);
            victim.setCollidable(false);
            victim.setSilent(true);
            s.hid = true;
        }
        if (plugin.getConfig().getBoolean("unconscious.effects.darkness", true)) victim.addPotionEffect(new PotionEffect(PotionEffectType.DARKNESS, dur + 40, 0, false, false, false));
        if (plugin.getConfig().getBoolean("unconscious.effects.tinnitus", true)) victim.playSound(victim.getLocation(), "minecraft:block.note_block.bit", 0.35f, 2.0f);
        if (plugin.getConfig().getBoolean("unconscious.indicator", true)) victim.showTitle(net.kyori.adventure.title.Title.title(Component.text("UNCONSCIOUS", NamedTextColor.DARK_RED), Component.empty(),
            net.kyori.adventure.title.Title.Times.times(java.time.Duration.ofMillis(100), java.time.Duration.ofSeconds(2), java.time.Duration.ofMillis(500))));
        makeBoxes(s, victim.getWorld());
        plugin.blood().startBleeding(id, dur + 40);
        syncBody(victim, s, true);
        return true;
    }

    // ------------------------------------------------------------------ per tick

    private void tick() {
        if (sessions.isEmpty()) return;
        int t = now();
        for (Session s : new ArrayList<>(sessions.values())) {
            Player p = Bukkit.getPlayer(s.id);
            if (p == null || !p.isOnline() || p.isDead()) { cleanup(s, p, null); continue; }
            if (t >= s.end) { wake(p, true); continue; }
            syncBody(p, s, false);
            if (t - s.lastBleed >= Math.max(1, (int) cfg("bleed-interval-ticks", 15))) { s.lastBleed = t; plugin.blood().startBleeding(s.id, 60); }
            if (t - s.lastBar >= 10 && plugin.getConfig().getBoolean("unconscious.indicator", true)) {
                s.lastBar = t;
                p.sendActionBar(Component.text("UNCONSCIOUS  " + Math.max(0, (s.end - t + 19) / 20) + "s", NamedTextColor.RED));
                if (plugin.getConfig().getBoolean("unconscious.effects.tinnitus", true) && (t - s.start) % 60 == 0) p.playSound(p.getLocation(), "minecraft:block.note_block.bit", 0.2f, 1.9f);
            }
        }
    }

    /** Read the ragdoll's live position, move the hitboxes to it and (physics) keep the hidden player's camera on it. */
    private void syncBody(Player p, Session s, boolean first) {
        World w = p.getWorld();
        Location torso = null, head = null;
        if (s.physics) {
            if (!bridge.alive(s.body)) { s.physics = false; s.hid = false; showTo(p); p.setCollidable(true); p.setSilent(false); }
            else { torso = bridge.torso(s.body, w); head = bridge.head(s.body, w); }
        }
        if (torso == null) {   // the fallback: the player lies where they are
            Location l = p.getLocation();
            torso = l.clone().add(0, 0.3, 0); head = l.clone().add(0, 0.45, 0);
        }
        s.torso = torso; s.head = head;
        if (!Double.isFinite(torso.getX()) || !Double.isFinite(torso.getY()) || !Double.isFinite(torso.getZ())) return;
        if (isClear(w, torso.getX(), torso.getY() - 0.3, torso.getZ()) || first) s.lastSafe = new Location(w, torso.getX(), torso.getY() - 0.3, torso.getZ());
        // hitboxes: an axis-aligned stand-in for the prone body (1.4 x 0.65) and the head (0.5)
        Interaction body = box(s.bodyBox), hd = box(s.headBox);
        if (body == null || hd == null) { makeBoxes(s, w); body = box(s.bodyBox); hd = box(s.headBox); }
        if (body != null) body.teleport(new Location(w, torso.getX(), torso.getY() - 0.325, torso.getZ()));
        if (hd != null) hd.teleport(new Location(w, head.getX(), head.getY() - 0.25, head.getZ()));
        // the hidden player's camera rides the ragdoll's head (a prone eye sits about 0.4 above the feet)
        if (s.physics) {
            Location pl = p.getLocation();
            double ty = head.getY() - 0.4;
            if (pl.getWorld() != w || pl.distanceSquared(new Location(w, head.getX(), ty, head.getZ())) > 0.0009) {
                Location to = new Location(w, head.getX(), ty, head.getZ(), pl.getYaw(), pl.getPitch());
                p.teleport(to);
            }
        }
        p.setFireTicks(Math.min(p.getFireTicks(), 100));
    }

    private Interaction box(UUID id) { if (id == null) return null; Entity e = Bukkit.getEntity(id); return e instanceof Interaction i && i.isValid() ? i : null; }

    private void makeBoxes(Session s, World w) {
        removeBox(s.bodyBox); removeBox(s.headBox);
        Location at = s.torso != null ? s.torso : new Location(w, 0, 0, 0);
        Interaction b = acquireBox(w, at, 1.4f, 0.65f), h = acquireBox(w, at, 0.5f, 0.5f);
        if (b != null) { s.bodyBox = b.getUniqueId(); boxOwner.put(s.bodyBox, s.id); }
        if (h != null) { s.headBox = h.getUniqueId(); boxOwner.put(s.headBox, s.id); headBoxes.add(s.headBox); }
    }

    private Interaction acquireBox(World w, Location at, float width, float height) {
        while (!boxPool.isEmpty()) {
            Entity e = Bukkit.getEntity(boxPool.pollFirst());
            if (e instanceof Interaction i && i.isValid() && i.getWorld().equals(w)) { i.setInteractionWidth(width); i.setInteractionHeight(height); i.teleport(at); return i; }
            if (e != null) e.remove();
        }
        try {
            return w.spawn(at, Interaction.class, i -> {
                i.setInteractionWidth(width); i.setInteractionHeight(height);
                i.setPersistent(false); i.setResponsive(false); i.addScoreboardTag(TAG);
            });
        } catch (Exception e) { plugin.getLogger().fine("ragdoll hitbox failed: " + e); return null; }
    }

    private void removeBox(UUID id) {
        if (id == null) return;
        boxOwner.remove(id); headBoxes.remove(id);
        Entity e = Bukkit.getEntity(id);
        if (e instanceof Interaction i && i.isValid() && boxPool.size() < 16) { i.teleport(new Location(i.getWorld(), i.getX(), i.getWorld().getMinHeight() + 1, i.getZ())); boxPool.addLast(id); }
        else if (e != null) e.remove();
    }

    // ------------------------------------------------------------------ hits on the ragdoll (Ballistics asks these)

    /** The downed player a ragdoll hitbox belongs to, or null when `e` is not one. */
    public Player victimOfHitbox(Entity e) {
        if (e == null || !(e instanceof Interaction) || boxOwner.isEmpty()) return null;
        UUID owner = boxOwner.get(e.getUniqueId());
        return owner == null ? null : Bukkit.getPlayer(owner);
    }
    public boolean isHeadBox(Entity e) { return e != null && headBoxes.contains(e.getUniqueId()); }

    private void downedHit(Player victim, double amount, String zone, Player shooter, String weaponId, Vector dir, Location point) {
        Session s = sessions.get(victim.getUniqueId());
        if (s == null) return;
        if (shooter != null) { s.attacker = shooter.getUniqueId(); }
        if (weaponId != null && !weaponId.isEmpty()) s.weapon = weaponId;
        double dmg = amount * Math.max(0.1, cfg("unconscious-damage-multiplier", 1.5));
        World w = victim.getWorld();
        Location at = point != null ? point : s.torso;
        if (at != null) {
            w.spawnParticle(Particle.BLOCK, at, 12, 0.15, 0.1, 0.15, 0.05, Material.REDSTONE_BLOCK.createBlockData());
            w.playSound(at, "minecraft:entity.player.hurt", 0.8f, 0.8f);
        }
        if (s.torso != null) plugin.blood().shed(s.torso, plugin.getConfig().getDouble("unconscious.hit-blood-volume", 0.6), dir == null ? new Vector(1, 0, 0) : dir);
        if (dir != null) bridge.impulse(s.body, dir.clone().normalize().multiply(0.8));
        double hp = victim.getHealth() - dmg;
        if (hp <= 0.001) { execute(victim, s); return; }
        victim.setHealth(Math.min(victim.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue(), hp));
        victim.sendActionBar(Component.text("Hit!", NamedTextColor.RED));
    }

    /** The unconscious player died: put them where the ragdoll ended up, drop the ragdoll (so no second body appears), and kill for
     *  real with the shooter credited. */
    private void execute(Player victim, Session s) {
        Player killer = s.attacker == null ? null : Bukkit.getPlayer(s.attacker);
        Location end = s.torso != null ? s.torso.clone().add(0, -0.3, 0) : victim.getLocation();
        end(victim, s, end, true);
        plugin.blood().stopBleeding(victim.getUniqueId());
        Ballistics.applyingDamage = true;
        try {
            victim.setNoDamageTicks(0);
            victim.setHealth(Math.max(1.0, Math.min(victim.getHealth(), 1.0)));
            victim.damage(1000.0, killer);
            if (!victim.isDead()) { victim.setNoDamageTicks(0); victim.damage(1000.0); }
            if (!victim.isDead()) victim.setHealth(0);
        } finally { Ballistics.applyingDamage = false; }
    }

    // ------------------------------------------------------------------ wake / revive / cleanup

    /** Wake the player at the ragdoll's final position (cleared by a bounded search). `restoreHealth` false = a shutdown wake. */
    public boolean wake(Player p, boolean restoreHealth) {
        Session s = sessions.get(p.getUniqueId());
        if (s == null) return false;
        Location final0 = s.torso != null ? s.torso.clone().add(0, -0.3, 0) : p.getLocation();
        Location spot = safeSpot(final0, s.lastSafe);
        end(p, s, spot, true);
        if (restoreHealth) {
            double max = p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue();
            p.setHealth(Math.max(1.0, Math.min(max, cfg("wake-health", 5.0))));
            p.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, (int) (cfg("wake-slowness-seconds", 6) * 20), 1, false, false, true));
            p.sendActionBar(Component.text("You come to.", NamedTextColor.GRAY));
        }
        return true;
    }

    /** Take the session apart: ragdoll, hitboxes, visibility, flags; the player is put at `to` when given. */
    private void end(Player p, Session s, Location to, boolean teleport) {
        sessions.remove(s.id);
        DOWN.remove(s.id);
        bridge.despawn(s.body, p);
        removeBox(s.bodyBox); removeBox(s.headBox);
        showTo(p);
        p.setCollidable(true); p.setSilent(false);
        p.setWalkSpeed(s.walkSpeed > 0 ? s.walkSpeed : 0.2f);
        p.setPose(Pose.STANDING, false);
        p.removePotionEffect(PotionEffectType.DARKNESS);
        if (teleport && to != null && to.getWorld() != null) { Location t = to.clone(); t.setYaw(p.getLocation().getYaw()); t.setPitch(p.getLocation().getPitch()); p.teleport(t); }
        p.setFallDistance(0);
    }

    /** The session of a player who left / died by other means: the same teardown without moving anyone. */
    private void cleanup(Session s, Player p, Location to) {
        sessions.remove(s.id);
        DOWN.remove(s.id);
        if (p != null) bridge.despawn(s.body, p); else bridge.despawn(s.body, null);
        removeBox(s.bodyBox); removeBox(s.headBox);
        if (p != null) { showTo(p); p.setCollidable(true); p.setSilent(false); p.setWalkSpeed(s.walkSpeed > 0 ? s.walkSpeed : 0.2f); p.setPose(Pose.STANDING, false); p.removePotionEffect(PotionEffectType.DARKNESS); }
    }

    private void showTo(Player p) { for (Player viewer : Bukkit.getOnlinePlayers()) if (viewer != p) viewer.showPlayer(plugin, p); }

    // ------------------------------------------------------------------ the safe standing spot

    private static final int MAX_SEARCH = 120;   // a hard cap on the candidates tried

    /** `at` itself when a 0.6 x 1.8 x 0.6 body fits there; else the nearest fitting spot among +0.1..+1.0 up and +-0.5 sideways
     *  (at most 120 candidates, no lava, never under the world); else the last safe spot; else `at`. */
    Location safeSpot(Location at, Location lastSafe) {
        World w = at.getWorld();
        if (w == null) return at;
        double[] side = {0, 0.5, -0.5};
        List<double[]> cand = new ArrayList<>(33);
        for (double dx : side) for (double dz : side) {
            double sd = Math.abs(dx) + Math.abs(dz);
            for (int k = 0; k <= 10; k++) cand.add(new double[]{dx, k * 0.1, dz, sd + k * 0.1});
        }
        cand.sort((a, b) -> Double.compare(a[3], b[3]));
        int tried = 0;
        for (double[] c : cand) {
            if (++tried > MAX_SEARCH) break;
            if (isClear(w, at.getX() + c[0], at.getY() + c[1], at.getZ() + c[2])) return new Location(w, at.getX() + c[0], at.getY() + c[1], at.getZ() + c[2]);
        }
        if (lastSafe != null && lastSafe.getWorld() == w && isClear(w, lastSafe.getX(), lastSafe.getY(), lastSafe.getZ())) return lastSafe.clone();
        for (int k = 11; k <= 40; k++) if (isClear(w, at.getX(), at.getY() + k * 0.1, at.getZ())) return new Location(w, at.getX(), at.getY() + k * 0.1, at.getZ());   // up out of a block
        return at;
    }

    /** Does a player body (0.6 x 1.8 x 0.6) stand at (x, y, z) without touching a block, in lava, or under the world? */
    boolean isClear(World w, double x, double y, double z) {
        if (y < w.getMinHeight() + 0.5 || y > w.getMaxHeight() - 2) return false;
        BoundingBox box = new BoundingBox(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3);
        if (w.hasCollisionsIn(box)) return false;
        for (double dy : new double[]{0.0, 0.9, 1.7}) {
            Material m = w.getBlockAt((int) Math.floor(x), (int) Math.floor(y + dy), (int) Math.floor(z)).getType();
            if (m == Material.LAVA) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ lockout: every action of a downed player is cancelled

    private boolean locked(Player p) { return DOWN.contains(p.getUniqueId()); }

    @EventHandler(priority = EventPriority.LOWEST) public void onInteract(PlayerInteractEvent e) { if (locked(e.getPlayer())) { e.setCancelled(true); e.setUseItemInHand(org.bukkit.event.Event.Result.DENY); e.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY); } }
    @EventHandler(priority = EventPriority.LOWEST) public void onInteractEntity(PlayerInteractEntityEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onHeld(PlayerItemHeldEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onSwap(PlayerSwapHandItemsEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onDrop(PlayerDropItemEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onBreak(BlockBreakEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onPlace(BlockPlaceEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onClick(InventoryClickEvent e) { if (e.getWhoClicked() instanceof Player p && locked(p)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onDrag(InventoryDragEvent e) { if (e.getWhoClicked() instanceof Player p && locked(p)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onSneak(PlayerToggleSneakEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onMelee(EntityDamageByEntityEvent e) { if (e.getDamager() instanceof Player p && locked(p) && !Ballistics.applyingDamage) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onJump(com.destroystokyo.paper.event.player.PlayerJumpEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onSwing(io.papermc.paper.event.player.PlayerArmSwingEvent e) { if (locked(e.getPlayer())) e.setCancelled(true); }

    /** No self-movement: a position change is undone, a look change is kept. (A ragdoll's hidden player is moved by teleports, which this ignores.) */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!locked(e.getPlayer())) return;
        Location from = e.getFrom(), to = e.getTo();
        if (to == null) return;
        if (from.getX() != to.getX() || from.getZ() != to.getZ() || to.getY() > from.getY()) {
            Session s = sessions.get(e.getPlayer().getUniqueId());
            if (s != null && s.physics) return;   // the camera follows the ragdoll by teleport; do not fight it
            e.setTo(new Location(to.getWorld(), from.getX(), Math.min(to.getY(), from.getY()), from.getZ(), to.getYaw(), to.getPitch()));
        }
    }

    /** The placeholder is not hurt by the world's own crowding / suffocation / falling; ballistic and explosive damage never goes through
     *  here (it is routed to {@link #downedHit}), anything else - /kill, void, another plugin - still works. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p) || !locked(p)) return;
        switch (e.getCause()) {
            case SUFFOCATION, CRAMMING, FALL, FLY_INTO_WALL, HOT_FLOOR -> e.setCancelled(true);
            default -> { }
        }
    }
    @EventHandler(priority = EventPriority.LOWEST) public void onRegen(EntityRegainHealthEvent e) { if (e.getEntity() instanceof Player p && locked(p) && e.getRegainReason() != EntityRegainHealthEvent.RegainReason.CUSTOM) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOWEST) public void onTarget(EntityTargetLivingEntityEvent e) { if (e.getTarget() instanceof Player p && locked(p)) e.setCancelled(true); }

    // ------------------------------------------------------------------ lifecycle events

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        for (Session s : sessions.values()) if (s.hid) { Player v = Bukkit.getPlayer(s.id); if (v != null) e.getPlayer().hidePlayer(plugin, v); }
    }
    @EventHandler public void onQuit(PlayerQuitEvent e) { leave(e.getPlayer()); }
    @EventHandler public void onKick(PlayerKickEvent e) { leave(e.getPlayer()); }
    private void leave(Player p) {
        Session s = sessions.get(p.getUniqueId());
        hits.remove(p.getUniqueId()); bufferReady.remove(p.getUniqueId());
        plugin.blood().stopBleeding(p.getUniqueId());
        if (s == null) return;
        Location at = s.torso != null ? s.torso.clone().add(0, -0.3, 0) : null;
        boolean kill = plugin.getConfig().getBoolean("unconscious.kill-on-unconscious-disconnect", false);
        cleanup(s, p, null);
        if (at != null && at.getWorld() != null) p.teleport(safeSpot(at, s.lastSafe));   // they log out where the body lies
        if (kill) p.setHealth(0);
    }
    @EventHandler(priority = EventPriority.LOWEST) public void onDeath(PlayerDeathEvent e) {
        Session s = sessions.get(e.getEntity().getUniqueId());
        plugin.blood().stopBleeding(e.getEntity().getUniqueId());
        if (s != null) cleanup(s, e.getEntity(), null);   // dead by some other means: our ragdoll goes, JoltRagdolls makes the death body
        hits.remove(e.getEntity().getUniqueId());
    }
    @EventHandler public void onRespawn(PlayerRespawnEvent e) { hits.remove(e.getPlayer().getUniqueId()); bufferReady.remove(e.getPlayer().getUniqueId()); }
    @EventHandler public void onWorldUnload(WorldUnloadEvent e) {
        for (Session s : new ArrayList<>(sessions.values())) {
            Player p = Bukkit.getPlayer(s.id);
            if (p == null || p.getWorld().equals(e.getWorld())) cleanup(s, p, null);
        }
        boxPool.removeIf(id -> { Entity en = Bukkit.getEntity(id); if (en == null) return true; if (en.getWorld().equals(e.getWorld())) { en.remove(); return true; } return false; });
    }
}
