package fi.alavesa.firearms;

import io.papermc.paper.event.player.PlayerArmSwingEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Trigger, reload, recoil and first-person clips. Firing is driven by the trigger state machine of
 * {@link BarrierFreeTriggerController}: a left click presses it, the per-tick swings of the client's mining stream
 * (on the zero-collision envelope) sustain it, an ABORT releases it. An AUTO gun fires at its fire rate for as long as
 * the trigger reads held ({@link #tick}), a SEMI gun once per press.
 */
public final class FireController implements Listener {

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final Ballistics ballistics;
    private final Casings casings;
    private final NamespacedKey capKey, magTypeKey;

    private final Map<UUID, Long> nextShotAt = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastSwing = new ConcurrentHashMap<>();
    private final Map<UUID, BukkitTask> reloadTask = new ConcurrentHashMap<>();
    private final Set<UUID> reloadingMag = ConcurrentHashMap.newKeySet();
    private final Set<UUID> reloadingPump = ConcurrentHashMap.newKeySet();
    private final Map<UUID, List<BukkitTask>> animTasks = new ConcurrentHashMap<>();
    private final Map<UUID, String> currentClip = new ConcurrentHashMap<>();   // the clip playing for a player (fire, reload, inspect...)
    private final Map<UUID, Long> lastShotTick = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> drawUntil = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> aimSeen = new ConcurrentHashMap<>();     // last server tick a right-click arrived (the client repeats it every ~4 ticks while held)
    private final Map<UUID, Integer> lastSwingTick = new ConcurrentHashMap<>(); // last server tick a trigger pull (arm swing) arrived
    private final Map<UUID, Integer> rhythmPrevTap = new ConcurrentHashMap<>(); // rhythm guns: the tap before the last one
    private final Set<UUID> rhythmActive = ConcurrentHashMap.newKeySet();      // rhythm guns: taps came fast enough = treated as a held trigger
    private final Set<UUID> aiming = ConcurrentHashMap.newKeySet();          // players holding the sight
    private final Map<UUID, Vector> lastPos = new ConcurrentHashMap<>();      // position a tick ago: is the shooter standing still?
    private final Map<UUID, Integer> slowStamp = new ConcurrentHashMap<>();   // the latest knockback slow-down per player (older removals skip)
    private final NamespacedKey aimKey;

    public FireController(FirearmsPlugin plugin, Registry registry, Ballistics ballistics, Casings casings) {
        this.aimKey = new NamespacedKey(plugin, "aim");
        this.plugin = plugin;
        this.registry = registry;
        this.ballistics = ballistics;
        this.casings = casings;
        this.capKey = new NamespacedKey(plugin, "cap");
        this.magTypeKey = new NamespacedKey(plugin, "magtype");
    }

    // ------------------------------------------------------------------ trigger

    /** Every arm swing while a gun is held = a trigger pull. Cancelled so other players never see the punch. */
    @EventHandler(ignoreCancelled = true)
    public void onSwing(PlayerArmSwingEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player p = event.getPlayer();
        ItemStack item = p.getInventory().getItemInMainHand();
        GunType gun = registry.gunOf(item);
        if (gun == null) return;
        event.setCancelled(true);
        if (plugin.trigger() != null) plugin.trigger().sustain(p);
        trigger(p, gun, item);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player p = event.getPlayer();
        ItemStack item = p.getInventory().getItemInMainHand();
        GunType gun = registry.gunOf(item);
        boolean left = event.getAction() == Action.LEFT_CLICK_AIR || event.getAction() == Action.LEFT_CLICK_BLOCK;
        boolean right = event.getAction() == Action.RIGHT_CLICK_AIR || event.getAction() == Action.RIGHT_CLICK_BLOCK;
        if (gun != null) {
            if (left) {
                // Never cancel a left-click on an AIR block: that is the client mining the trigger envelope (a
                // client-side block), and Paper answers a cancelled one by re-sending the real block, which deletes the cell.
                if (event.getClickedBlock() == null || !event.getClickedBlock().getType().isAir()) event.setCancelled(true);
                if (plugin.trigger() != null) plugin.trigger().press(p);
                trigger(p, gun, item);
            } else if (right) {
                event.setCancelled(true);
                // 0.38: with a shield in the off hand the right-click raises / lowers the shield instead of the sight
                if (plugin.shields() != null && plugin.shields().handleRightClick(p, gun)) return;
                if (gun.isFlashlight()) return;   // a flashlight has no sight
                // HOLD to aim: the client re-sends the right-click every ~4 ticks while the button is down (the
                // charged crossbow never starts a continuous use), so "still held" = a click within the last few ticks
                aimSeen.put(p.getUniqueId(), plugin.getServer().getCurrentTick());
                // right-click during an inspect: the inspect stops and the gun goes onto the sight
                String clip = currentClip.get(p.getUniqueId());
                // (0.35: off by default - the inspect keeps playing while the gun glides onto the sights, the layers compose)
                if (plugin.getConfig().getBoolean("aim.cancels-inspect", false) && clip != null && clip.startsWith("inspect") && !aiming.contains(p.getUniqueId())) cancelClip(p);
                if (!aiming.contains(p.getUniqueId())) enterAim(p, gun, item);
            }
            return;
        }
        if ((left || right) && lost(p, item)) { event.setCancelled(true); return; }
        MagType mag = registry.magOf(item);
        if (mag != null && right) {
            event.setCancelled(true);
            fillMag(p, item, mag);
        }
    }

    /** A trigger pull arrived (an arm swing / left click): the input side. Rhythm guns read the tap cadence here -
     *  two taps within hold.rhythm-window-ticks = "held", and tick() keeps firing while taps keep coming. */
    private void trigger(Player p, GunType gun, ItemStack item) {
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();
        int tick = plugin.getServer().getCurrentTick();
        Long last = lastSwing.put(id, now);
        lastSwingTick.put(id, tick);
        if (gun.isFlashlight()) { if (plugin.flashlights() != null) plugin.flashlights().toggle(p, gun); return; }   // 0.38: the light, not a shot
        boolean auto = registry.isAuto(item, gun);
        if (gun.rhythm() && auto) {
            Integer prev = rhythmPrevTap.put(id, tick);
            int window = Math.max(1, plugin.getConfig().getInt("hold.rhythm-window-ticks", 6));
            if (prev != null && tick - prev > 0 && tick - prev <= window) rhythmActive.add(id);
        }
        if (!auto && last != null && now - last < 150) return;      // semi: ignore the per-tick hold stream
        fire(p, gun, item);
    }

    /** One shot if the gun can fire now (fire rate, draw, reload, rounds). */
    private void fire(Player p, GunType gun, ItemStack item) {
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();
        if (plugin.shields() != null && !plugin.shields().canFire(p)) return;   // 0.38: the gun is behind a raised shield (Q leans it out)
        if (reloadingMag.contains(id)) return;                       // a magazine swap cannot be interrupted
        Integer du = drawUntil.get(id);
        if (du != null && plugin.getServer().getCurrentTick() < du) return;   // still drawing the gun: no shooting
        Long next = nextShotAt.get(id);
        if (next != null && now < next) return;                      // fire-rate
        if (reloadingPump.contains(id)) cancelReload(p);             // pump reload: shooting interrupts it
        int rounds = registry.rounds(item);
        if (rounds <= 0) {
            nextShotAt.put(id, now + 250);
            p.playSound(p.getLocation(), gun.emptySound() == null || gun.emptySound().isEmpty() ? "minecraft:block.dispenser.fail" : gun.emptySound(), 0.8f, 1.6f);
            return;
        }
        AttachmentType.Loadout lo = registry.loadout(item);   // 0.38: the attachments' effect on this shot (0.40: + the caliber kit)
        nextShotAt.put(id, now + Math.max(20, Math.round(gun.shotIntervalMs() / lo.fireRate())));
        lastShotTick.put(id, (long) plugin.getServer().getCurrentTick());
        registry.setRounds(item, rounds - 1, capacity(item, gun));
        String shot = gun.sound() == null || gun.sound().isEmpty() || gun.sound().startsWith("minecraft:") ? registry.modelSound(gun.model(), "gunshot") : null;
        String soundId = shot != null ? shot : gun.sound();
        if (!lo.soundSuffix().isEmpty() && registry.hasSound(soundId + lo.soundSuffix())) soundId = soundId + lo.soundSuffix();   // a suppressor's / a caliber's own report
        var gcfg = registry.gunSection(gun);
        if (!lo.sound().isEmpty() && registry.hasSound(lo.sound())) soundId = lo.sound();                               // the attachment names its own sound
        else if (!lo.soundSuffix().isEmpty() && gcfg != null && gcfg.getString("sound" + lo.soundSuffix(), "").length() > 0 && registry.hasSound(gcfg.getString("sound" + lo.soundSuffix()))) soundId = gcfg.getString("sound" + lo.soundSuffix());   // guns.yml sound_suppressed: firearms:<weapon>.fire_suppressed
        float vol = shotVolume(gun, lo);
        // 0.38: indoors the reverb variant of the shot plays (Acoustics), outdoors the plain one
        if (plugin.acoustics() != null) plugin.acoustics().play(p, p.getLocation(), soundId, vol, (float) (gun.pitch() + lo.pitch()));
        else p.getWorld().playSound(p.getLocation(), soundId, vol, (float) (gun.pitch() + lo.pitch()));
        Vector aim = p.getEyeLocation().getDirection();
        ballistics.shotContext(registry.shotAmmo(gun, item), lo.velocity());
        try { for (int i = 0; i < gun.pellets(); i++) ballistics.fire(p, gun, spread(p, gun, lo), lo.damage(), lo.flash()); }
        finally { ballistics.shotContext(null, 1.0); }
        if (lo.flash() && plugin.muzzleFx() != null) plugin.muzzleFx().pulse(p, isAiming(p));   // 0.47.1: the flash on the shooter's screen (a suppressed shot shows none)
        if (registry.casingModel(gun) != null) casings.eject(p, gun, aim);
        recoil(p, gun, lo);
        knockback(p, gun, aim);
        playClip(p, gun, item, "fire");
    }

    /** The shot's sound volume. A sound is audible to 16 blocks x volume, so the audible RADIUS is the volume: the gun's base radius
     *  (guns.yml {@code sound-radius}, config {@code sound.radius}, default 19.2 = the old 1.2) times the attachments' loudness,
     *  capped by the quietest mounted part's {@code radius} (a suppressor: {@code radius: 25}). */
    float shotVolume(GunType gun, AttachmentType.Loadout lo) {
        double base = registry.gunSection(gun) != null && registry.gunSection(gun).contains("sound-radius") ? registry.gunSection(gun).getDouble("sound-radius") : plugin.getConfig().getDouble("sound.radius", 19.2);
        double radius = base * lo.volume();
        if (lo.radius() > 0) radius = Math.min(radius, lo.radius());
        return (float) Math.max(0.05, radius / 16.0);
    }

    /** Knockback on the shooter. Standing still: a short push back against the aim. Moving: NO push at all (a
     *  velocity packet replaces the client's motion and stops a sprint dead) - instead a brief movement-speed
     *  reduction, so the player keeps running, just a little slower for a few ticks. */
    private void knockback(Player p, GunType gun, Vector aim) {
        double k = gun.knockback() * (isAiming(p) ? plugin.getConfig().getDouble("knockback.aim-multiplier", 0.5) : 1.0);
        if (k <= 0) return;
        Vector was = lastPos.get(p.getUniqueId());
        Vector now = p.getLocation().toVector();
        double moved = was == null ? 0 : Math.hypot(now.getX() - was.getX(), now.getZ() - was.getZ());
        boolean still = moved < plugin.getConfig().getDouble("knockback.still-threshold", 0.03);
        if (still && p.isOnGround()) {
            Vector back = new Vector(-aim.getX(), 0, -aim.getZ());
            if (back.lengthSquared() < 1e-6) return;
            back.normalize().multiply(k);
            if (!NmsRecoil.sendMotion(p, back.getX(), 0.02, back.getZ())) p.setVelocity(back);
            return;
        }
        // moving (or airborne): slow, do not shove
        int ticks = Math.max(1, plugin.getConfig().getInt("knockback.slow-ticks", 4));
        double factor = Math.min(0.6, k * plugin.getConfig().getDouble("knockback.slow-per-unit", 2.0));   // 0.08 -> 16 % slower
        if (factor <= 0) return;
        var attr = p.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED);
        if (attr == null) return;
        var key = new org.bukkit.NamespacedKey(plugin, "knockback_slow");
        attr.removeModifier(key);
        attr.addTransientModifier(new org.bukkit.attribute.AttributeModifier(key, -factor, org.bukkit.attribute.AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        int stamp = slowStamp.merge(p.getUniqueId(), 1, Integer::sum);
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline() || slowStamp.getOrDefault(p.getUniqueId(), 0) != stamp) return;   // a newer shot re-armed it
            var a = p.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED);
            if (a != null) a.removeModifier(key);
            slowStamp.remove(p.getUniqueId());
        }, ticks);
    }

    private int capacity(ItemStack item, GunType gun) {
        if (!item.hasItemMeta()) return gun.magazine();
        return item.getItemMeta().getPersistentDataContainer().getOrDefault(capKey, PersistentDataType.INTEGER, gun.magazine());
    }

    /** Aim direction with the gun's spread: tighter when sneaking, looser moving / sprinting / airborne, and wider for a
     *  moment after the camera was swung hard (0.37: the animator's rotational instability, accuracy.flick-penalty). */
    private Vector spread(Player p, GunType gun) { return spread(p, gun, AttachmentType.Loadout.NONE); }
    private Vector spread(Player p, GunType gun, AttachmentType.Loadout lo) {
        double deg = (isAiming(p) ? gun.aimAccuracy() : gun.accuracy()) * lo.spread();
        Vector v = p.getVelocity();
        boolean moving = v.getX() * v.getX() + v.getZ() * v.getZ() > 0.006;
        if (p.isSprinting()) deg += plugin.getConfig().getDouble("accuracy.sprint-penalty", 2.5);
        else if (moving) deg += plugin.getConfig().getDouble("accuracy.moving-penalty", 1.0);
        if (!p.isOnGround()) deg += plugin.getConfig().getDouble("accuracy.air-penalty", 2.0);
        if (plugin.animator() != null) {
            double inst = plugin.animator().instability(p);
            if (inst > plugin.getConfig().getDouble("accuracy.flick-threshold", 0.05)) deg += inst * plugin.getConfig().getDouble("accuracy.flick-penalty", 4.0);
        }
        Vector dir = p.getEyeLocation().getDirection();
        if (deg <= 0) return dir;
        var r = ThreadLocalRandom.current();
        double yaw = Math.toRadians(r.nextGaussian() * deg * 0.5);
        double pitch = Math.toRadians(r.nextGaussian() * deg * 0.5);
        Vector up = new Vector(0, 1, 0);
        Vector right = dir.clone().crossProduct(up);
        if (right.lengthSquared() < 1e-6) right = new Vector(1, 0, 0);
        right.normalize();
        Vector trueUp = right.clone().crossProduct(dir).normalize();
        return dir.clone().add(right.multiply(Math.tan(yaw))).add(trueUp.multiply(Math.tan(pitch))).normalize();
    }

    /** Camera recoil: the kick is not a jolt but a SMOOTH camera movement - the shot's yaw/pitch is spread over
     *  recoil.kick-ticks with an ease-in-out profile (small first step, biggest in the middle, small last), then
     *  recoil.recovery of it drifts back over recoil.recovery-ticks the same way; shake (guns.yml) adds jitter that
     *  sums to zero. Every tick's increment of every running shot is added up and sent as ONE relative rotation
     *  packet by tick(): rotation only, no teleport, no movement-speed change. */
    private final Map<UUID, double[][]> recoilQueue = new ConcurrentHashMap<>();   // per player: [tick ahead][yaw, pitch]

    private void recoil(Player p, GunType gun) { recoil(p, gun, AttachmentType.Loadout.NONE); }
    private void recoil(Player p, GunType gun, AttachmentType.Loadout lo) {
        double mult = isAiming(p) ? plugin.getConfig().getDouble("recoil.aim-multiplier", 0.5) : 1.0;
        double up = gun.recoil() * mult * lo.recoil();
        double side = (ThreadLocalRandom.current().nextDouble() * 2 - 1) * gun.hRecoil() * mult * lo.hRecoil();
        double sh = gun.shake() * mult;
        if (up == 0 && side == 0 && sh == 0) return;
        int kickTicks = Math.max(1, plugin.getConfig().getInt("recoil.kick-ticks", 8));
        int recTicks = Math.max(1, plugin.getConfig().getInt("recoil.recovery-ticks", 12));
        double recovery = Math.max(0, Math.min(1, plugin.getConfig().getDouble("recoil.recovery", 0.5)));
        int total = kickTicks + recTicks;
        double[][] q = recoilQueue.computeIfAbsent(p.getUniqueId(), x -> new double[64][2]);
        var r = ThreadLocalRandom.current();
        double prevJy = 0, prevJp = 0;
        for (int i = 0; i < Math.min(total, q.length); i++) {
            double w = i < kickTicks ? ease(i + 1, kickTicks) - ease(i, kickTicks) : -recovery * (ease(i - kickTicks + 1, recTicks) - ease(i - kickTicks, recTicks));
            double jy = 0, jp = 0;
            if (sh > 0 && i < kickTicks - 1) { double f = 1 - (double) i / kickTicks; jy = (r.nextDouble() * 2 - 1) * sh * f; jp = (r.nextDouble() * 2 - 1) * sh * f; }
            q[i][0] += side * w + (jy - prevJy);
            q[i][1] += -up * w + (jp - prevJp);
            prevJy = jy; prevJp = jp;
        }
    }

    /** Cosine ease-in-out, 0..1 over n steps. */
    private static double ease(int i, int n) { double u = Math.max(0, Math.min(1, (double) i / n)); return (1 - Math.cos(u * Math.PI)) / 2; }

    /** Send this tick's summed recoil increment to every player with one queued. */
    private void tickRecoil() {
        for (var it = recoilQueue.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            double[][] q = e.getValue();
            double yaw = q[0][0], pitch = q[0][1];
            System.arraycopy(q, 1, q, 0, q.length - 1);
            q[q.length - 1] = new double[2];
            Player p = plugin.getServer().getPlayer(e.getKey());
            if (p == null || !p.isOnline()) { it.remove(); continue; }
            if (Math.abs(yaw) > 1e-4 || Math.abs(pitch) > 1e-4) {
                if (!NmsRecoil.sendRotation(p, (float) yaw, (float) pitch)) p.setRotation(p.getLocation().getYaw() + (float) yaw, p.getLocation().getPitch() + (float) pitch);
                if (plugin.animator() != null) plugin.animator().recoilSent(e.getKey(), yaw, pitch);   // not the player's own turn: no lead, no flick penalty
            } else {
                boolean empty = true;
                for (double[] d : q) if (d[0] != 0 || d[1] != 0) { empty = false; break; }
                if (empty) it.remove();
            }
        }
    }

    // ------------------------------------------------------------------ reload (F)

    @EventHandler
    public void onReloadKey(PlayerSwapHandItemsEvent event) {
        Player p = event.getPlayer();
        ItemStack item = p.getInventory().getItemInMainHand();
        GunType gun = registry.gunOf(item);
        if (gun == null) return;
        event.setCancelled(true);
        Integer du = drawUntil.get(p.getUniqueId());
        if (du != null && plugin.getServer().getCurrentTick() < du) return;   // still drawing: no reload, no inspect
        if (p.isSneaking() && plugin.flashlights() != null && plugin.flashlights().toggleSide(p)) return;   // 0.40: sneak + F = the rail flashlight on / off
        if (plugin.shields() != null) plugin.shields().stopLean(p);   // 0.38: F ends the lean - the gun reloads behind the shield
        if (gun.isFlashlight()) {   // nothing to load: F is the inspect
            playClip(p, gun, item, registry.pickVariant(gun.model(), "inspect", false, healthFraction(p)));
            String snd = registry.modelSound(gun.model(), "inspect");
            if (snd != null) p.getWorld().playSound(p.getLocation(), snd, 1f, 1f);
            return;
        }
        boolean started = gun.pumpAction() || !gun.usesMag() ? startPumpReload(p, gun, item) : startMagReload(p, gun, item);
        // Second use of the reload key: full gun or nothing to load -> the "inspect" animation.
        if (!started && !reloadingMag.contains(p.getUniqueId()) && !reloadingPump.contains(p.getUniqueId())) {
            playClip(p, gun, item, registry.pickVariant(gun.model(), "inspect", registry.rounds(item) <= 0, healthFraction(p)));
            String snd = registry.modelSound(gun.model(), "inspect");
            if (snd != null) p.getWorld().playSound(p.getLocation(), snd, 1f, 1f);
        }
    }

    /** 0.40: an AMMO_CONVERSION kit went on or off (or any change of what the gun accepts): whatever is loaded no longer fits, so
     *  the magazine comes back to the inventory with its rounds (a pump gun's rounds as loose ammo) and the gun is set up empty for
     *  the new caliber - capacity of its first accepted magazine. Nothing is lost, nothing stays loaded in a wrong caliber. */
    public void caliberChanged(Player p, ItemStack held, GunType gun) {
        cancelReload(p);
        PlayerInventory inv = p.getInventory();
        var meta = held.getItemMeta();
        var pdc = meta.getPersistentDataContainer();
        int rounds = registry.rounds(held);
        List<String> accepted = registry.acceptedMags(gun, held);
        List<ItemStack> back = new ArrayList<>();
        if (gun.usesMag() && !gun.pumpAction()) {
            String have = pdc.get(magTypeKey, PersistentDataType.STRING);
            if (have != null && accepted.contains(have)) return;   // same magazine family: nothing to do
            MagType old = have == null ? null : registry.mag(have);
            if (old != null) back.add(registry.buildMag(old, rounds));
            MagType next = accepted.isEmpty() ? null : registry.mag(accepted.get(0));
            if (next == null) return;
            pdc.set(magTypeKey, PersistentDataType.STRING, next.id());
            pdc.set(capKey, PersistentDataType.INTEGER, next.capacity());
            held.setItemMeta(meta);
            registry.setRounds(held, 0, next.capacity());
        } else {
            String oldAmmo = registry.shotAmmo(gun, null);
            // pump / tube gun: the rounds in the tube were of the previous caliber
            AmmoType old = registry.ammo(oldAmmo);
            String key = "ammo_loaded";
            String loaded = pdc.get(new org.bukkit.NamespacedKey(plugin, key), PersistentDataType.STRING);
            if (loaded != null) old = registry.ammo(loaded);
            String now = registry.acceptedAmmo(gun, held);
            if (loaded != null ? loaded.equals(now) : now.equals(gun.ammoId())) { pdc.set(new org.bukkit.NamespacedKey(plugin, key), PersistentDataType.STRING, now); held.setItemMeta(meta); return; }
            if (old != null && rounds > 0) back.add(registry.buildAmmo(old, rounds));
            pdc.set(new org.bukkit.NamespacedKey(plugin, key), PersistentDataType.STRING, now);
            held.setItemMeta(meta);
            registry.setRounds(held, 0, gun.magazine());
        }
        for (ItemStack b : back) inv.addItem(b).values().forEach(l -> p.getWorld().dropItemNaturally(p.getLocation(), l));
        p.sendActionBar(Component.text("Caliber changed: " + (back.isEmpty() ? "empty" : "old rounds returned to your inventory"), NamedTextColor.YELLOW));
    }

    private List<String> magIds(GunType gun) {
        List<String> out = new ArrayList<>();
        for (String s : gun.magId().split(",")) if (!s.isBlank()) out.add(s.trim().toLowerCase());
        return out;
    }

    private boolean startMagReload(Player p, GunType gun, ItemStack item) {
        UUID id = p.getUniqueId();
        if (reloadingMag.contains(id) || reloadingPump.contains(id)) return false;
        PlayerInventory inv = p.getInventory();
        List<String> accepted = registry.acceptedMags(gun, item);
        int bestSlot = -1, bestRounds = -1;
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack it = inv.getItem(i);
            MagType m = registry.magOf(it);
            if (m == null || !accepted.contains(m.id())) continue;
            int r = registry.rounds(it);
            if (r > bestRounds) { bestRounds = r; bestSlot = i; }
        }
        int current = registry.rounds(item);
        if (bestSlot == -1 || bestRounds <= 0 || bestRounds <= current) {
            p.sendActionBar(Component.text(bestSlot == -1 ? "No " + String.join("/", accepted) + " magazine" : current >= capacity(item, gun) ? "Magazine full" : "No fuller magazine", NamedTextColor.GRAY));
            return false;
        }
        final int slot = bestSlot;
        final String uid = uid(item);
        reloadingMag.add(id);
        boolean customReload = gun.reloadSound() != null && !gun.reloadSound().isEmpty();
        String reloadSnd = customReload ? gun.reloadSound() : registry.modelSound(gun.model(), "reload");
        p.getWorld().playSound(p.getLocation(), reloadSnd != null ? reloadSnd : "minecraft:item.crossbow.loading_start", 1f, reloadSnd != null ? 1f : 1.2f);
        p.sendActionBar(Component.text("Reloading...", NamedTextColor.YELLOW));
        String variant = registry.pickVariant(gun.model(), "reload", current <= 0, healthFraction(p));
        playClip(p, gun, item, variant);
        long ticks = Math.max(1, Math.round(gun.reloadSeconds() * 20));
        int clipTicks = registry.clipTicks(gun.model(), variant);
        if (clipTicks > 0 && plugin.getConfig().getBoolean("reload.use-clip-length", true)) ticks = clipTicks;   // the reload takes as long as its animation
        reloadTask.put(id, plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            reloadingMag.remove(id);
            reloadTask.remove(id);
            if (!p.isOnline()) return;
            ItemStack held = p.getInventory().getItemInMainHand();
            if (!uid.equals(uid(held))) return;                           // switched away: aborted
            ItemStack magItem = p.getInventory().getItem(slot);
            MagType newMag = registry.magOf(magItem);
            if (newMag == null || !accepted.contains(newMag.id())) return;
            int newRounds = registry.rounds(magItem);
            // Take ONE magazine from that stack.
            if (magItem.getAmount() > 1) magItem.setAmount(magItem.getAmount() - 1); else p.getInventory().setItem(slot, null);
            // The magazine that was in the gun comes back with whatever it still had.
            MagType oldMag = registry.mag(held.getItemMeta().getPersistentDataContainer().getOrDefault(magTypeKey, PersistentDataType.STRING, accepted.get(0)));
            if (oldMag != null) {
                ItemStack back = registry.buildMag(oldMag, registry.rounds(held));
                var left = p.getInventory().addItem(back);
                left.values().forEach(l -> p.getWorld().dropItemNaturally(p.getLocation(), l));
            }
            var meta = held.getItemMeta();
            meta.getPersistentDataContainer().set(magTypeKey, PersistentDataType.STRING, newMag.id());
            meta.getPersistentDataContainer().set(capKey, PersistentDataType.INTEGER, newMag.capacity());
            held.setItemMeta(meta);
            registry.setRounds(held, newRounds, newMag.capacity());
            p.getWorld().playSound(p.getLocation(), "minecraft:item.crossbow.loading_end", 1f, 1.3f);
            p.sendActionBar(Component.text(newRounds + " / " + newMag.capacity(), NamedTextColor.GREEN));
        }, ticks));
        return true;
    }

    /** Pump-action / tube guns: one round at a time; shooting interrupts and keeps what was loaded. */
    private boolean startPumpReload(Player p, GunType gun, ItemStack item) {
        UUID id = p.getUniqueId();
        if (reloadingMag.contains(id) || reloadingPump.contains(id)) return false;
        AmmoType ammo = registry.ammo(registry.acceptedAmmo(gun, item));
        if (ammo == null) { p.sendActionBar(Component.text("This gun has no ammo type configured", NamedTextColor.RED)); return false; }
        if (registry.rounds(item) >= gun.magazine()) return false;
        if (takeAmmo(p, ammo, 0) <= 0) { p.sendActionBar(Component.text("No " + plain(ammo.name()), NamedTextColor.GRAY)); return false; }
        final String uid = uid(item);
        reloadingPump.add(id);
        long per = Math.max(2, Math.round(gun.reloadSeconds() * 20));
        reloadTask.put(id, plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            if (!p.isOnline()) { cancelReload(p); return; }
            ItemStack held = p.getInventory().getItemInMainHand();
            if (!uid.equals(uid(held))) { cancelReload(p); return; }
            int r = registry.rounds(held);
            if (r >= gun.magazine() || takeAmmo(p, ammo, 1) <= 0) { cancelReload(p); return; }
            registry.setRounds(held, r + 1, gun.magazine());
            p.getWorld().playSound(p.getLocation(), "minecraft:block.chain.place", 0.8f, 1.6f);
            playClip(p, gun, held, "pump");
            p.sendActionBar(Component.text((r + 1) + " / " + gun.magazine(), NamedTextColor.YELLOW));
            if (r + 1 >= gun.magazine()) cancelReload(p);
        }, per, per));
        return true;
    }

    /** Count (take == 0) or remove `take` loose rounds of this type from the inventory. Returns the count available before taking. */
    private int takeAmmo(Player p, AmmoType ammo, int take) {
        PlayerInventory inv = p.getInventory();
        int have = 0;
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack it = inv.getItem(i);
            AmmoType a = registry.ammoOf(it);
            if (a == null || !a.id().equals(ammo.id())) continue;
            have += it.getAmount();
            if (take > 0) {
                int n = Math.min(take, it.getAmount());
                if (it.getAmount() - n <= 0) inv.setItem(i, null); else it.setAmount(it.getAmount() - n);
                take -= n;
            }
        }
        return have;
    }

    public void cancelReload(Player p) {
        UUID id = p.getUniqueId();
        BukkitTask t = reloadTask.remove(id);
        if (t != null) t.cancel();
        reloadingMag.remove(id);
        reloadingPump.remove(id);
    }

    /** Right-click a magazine: fill it from loose rounds of its ammo type. */
    private void fillMag(Player p, ItemStack magItem, MagType mag) {
        AmmoType ammo = registry.ammo(mag.ammoId());
        if (ammo == null) return;
        int rounds = registry.rounds(magItem);
        int need = mag.capacity() - rounds;
        if (need <= 0) { p.sendActionBar(Component.text("Magazine full", NamedTextColor.GRAY)); return; }
        int have = takeAmmo(p, ammo, 0);
        if (have <= 0) { p.sendActionBar(Component.text("No " + plain(ammo.name()), NamedTextColor.RED)); return; }
        int n = Math.min(need, have);
        takeAmmo(p, ammo, n);
        ItemStack filled = registry.buildMag(mag, rounds + n);
        if (magItem.getAmount() > 1) {
            magItem.setAmount(magItem.getAmount() - 1);
            var left = p.getInventory().addItem(filled);
            left.values().forEach(l -> p.getWorld().dropItemNaturally(p.getLocation(), l));
        } else {
            p.getInventory().setItemInMainHand(filled);
        }
        p.getWorld().playSound(p.getLocation(), "minecraft:block.chain.hit", 0.8f, 1.8f);
        p.sendActionBar(Component.text((rounds + n) + " / " + mag.capacity(), NamedTextColor.GREEN));
    }

    private static String plain(String legacy) { return legacy.replaceAll("&[0-9a-fk-or]", ""); }

    private String uid(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return "";
        return it.getItemMeta().getPersistentDataContainer().getOrDefault(registry.uidKey, PersistentDataType.STRING, "");
    }

    // ------------------------------------------------------------------ off-hand lock

    /** Guns never go into the off-hand, and nothing goes there while a gun is in the main hand. */
    @EventHandler(ignoreCancelled = true)
    public void onInvClick(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player p)) return;
        boolean offhandSlot = event.getClickedInventory() == p.getInventory() && event.getSlot() == 40;
        boolean holdingGun = registry.gunOf(p.getInventory().getItemInMainHand()) != null;
        boolean movingGun = registry.gunOf(event.getCursor()) != null || registry.gunOf(event.getCurrentItem()) != null
            || (event.getHotbarButton() >= 0 && registry.gunOf(p.getInventory().getItem(event.getHotbarButton())) != null);
        // 0.38: a shield is the one thing that may go into the off hand next to a gun
        boolean movingShield = registry.shieldOf(event.getCursor()) != null || registry.shieldOf(event.getCurrentItem()) != null
            || (event.getHotbarButton() >= 0 && registry.shieldOf(p.getInventory().getItem(event.getHotbarButton())) != null);
        if (movingShield && !movingGun) return;
        // CREATIVE mode: the client sends "clear the source slot" and "set slot 40" as two separate packets. Cancelling the
        // second one deleted the gun (the first had already gone through) - so let it land and bounce it back next tick.
        if (event instanceof org.bukkit.event.inventory.InventoryCreativeEvent) {
            if (offhandSlot && movingGun) plugin.getServer().getScheduler().runTask(plugin, () -> BarrierFreeTriggerController.bounceOffhandGun(p, registry));
            return;
        }
        if (event.getClick() == org.bukkit.event.inventory.ClickType.SWAP_OFFHAND && (movingGun || holdingGun || registry.gunOf(p.getInventory().getItemInOffHand()) != null)) { event.setCancelled(true); return; }
        if (offhandSlot && (movingGun || holdingGun)) { event.setCancelled(true); p.sendActionBar(Component.text("Guns are two-handed.", NamedTextColor.GRAY)); }
    }

    @EventHandler(ignoreCancelled = true)
    public void onInvDrag(org.bukkit.event.inventory.InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (!event.getRawSlots().contains(45)) return;   // 45 = off-hand in the player's own inventory view
        if (registry.gunOf(event.getOldCursor()) != null || registry.gunOf(p.getInventory().getItemInMainHand()) != null) event.setCancelled(true);
    }

    /** Equipping a gun: whatever sits in the off-hand is moved back into the inventory. */
    private void clearOffhand(Player p) {
        ItemStack off = p.getInventory().getItemInOffHand();
        if (off == null || off.getType().isAir()) return;
        if (registry.shieldOf(off) != null) return;   // 0.38: the shield stays
        p.getInventory().setItemInOffHand(null);
        var left = p.getInventory().addItem(off);
        left.values().forEach(l -> p.getWorld().dropItemNaturally(p.getLocation(), l));
        p.sendActionBar(Component.text("Guns are two-handed - off-hand item put away.", NamedTextColor.GRAY));
    }

    // ------------------------------------------------------------------ guns never punch / break

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (registry.gunOf(event.getPlayer().getInventory().getItemInMainHand()) != null) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onMelee(EntityDamageByEntityEvent event) {
        if (Ballistics.applyingDamage) return;   // our own bullet / grenade damage, not a punch
        if (event.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        if (event.getDamager() instanceof Player p && registry.gunOf(p.getInventory().getItemInMainHand()) != null)
            event.setCancelled(true);   // the bullet does the damage, never the punch
    }

    // ------------------------------------------------------------------ equip / quit

    @EventHandler
    public void onHeld(PlayerItemHeldEvent event) {
        Player p = event.getPlayer();
        plugin.getServer().getScheduler().runTask(plugin, () -> { if (p.isOnline()) { ItemStack nh = p.getInventory().getItemInMainHand(); if (registry.ensureCharged(nh)) p.getInventory().setItemInMainHand(nh); } });   // 0.43: the gun just taken in hand is charged
        cancelReload(p);
        exitAim(p, null, null, false);
        cancelClip(p);
        plugin.rig().hide(p);
        ItemStack next = p.getInventory().getItem(event.getNewSlot());
        if (registry.shieldOf(next) != null && plugin.shields() != null) {   // 0.41: a shield alone in the main hand is its own rig
            plugin.getServer().getScheduler().runTask(plugin, () -> { ItemStack held = p.getInventory().getItem(event.getNewSlot()); if (registry.shieldOf(held) != null) plugin.shields().equipMain(p, held); });
            return;
        }
        GunType gun = registry.gunOf(next);
        if (gun == null) return;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            ItemStack held = p.getInventory().getItem(event.getNewSlot());
            if (registry.gunOf(held) == gun) {
                clearOffhand(p);
                refreshArms(p);
                if (registry.displayMode(gun.model())) plugin.rig().show(p, gun, p.getInventory().getItem(event.getNewSlot()));
                boolean customEquip = gun.equipSound() != null && !gun.equipSound().isEmpty();
                p.playSound(p.getLocation(), customEquip ? gun.equipSound() : "minecraft:item.armor.equip_chain", customEquip ? 1f : 0.5f, customEquip ? 1f : 1.5f);
                int[] a = registry.anim(gun.model(), "equip");
                int ticks = gun.equipSeconds() > 0 ? (int) Math.round(gun.equipSeconds() * 20) : a != null ? registry.clipTicks(gun.model(), "equip") : 10;
                drawUntil.put(p.getUniqueId(), plugin.getServer().getCurrentTick() + ticks);
                playClip(p, gun, held, "equip", ticks);
            }
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        lostTold.remove(event.getPlayer().getUniqueId());
        cancelReload(event.getPlayer());
        exitAim(event.getPlayer(), null, null, false);
        cancelClip(event.getPlayer());
        plugin.rig().hide(event.getPlayer());
        UUID id = event.getPlayer().getUniqueId();
        plugin.rig().forget(id);
        slowStamp.remove(id); lastPos.remove(id); forcedAim.remove(id); aiming.remove(id);
        nextShotAt.remove(id); lastSwing.remove(id); lastShotTick.remove(id); drawUntil.remove(id); aimSeen.remove(id);
        lastSwingTick.remove(id); rhythmPrevTap.remove(id); rhythmActive.remove(id); recoilQueue.remove(id);
        if (plugin.animator() != null) plugin.animator().forget(id);
        if (plugin.flashlights() != null) plugin.flashlights().forget(event.getPlayer());
        if (plugin.acoustics() != null) plugin.acoustics().forget(id);
    }

    // ------------------------------------------------------------------ aiming down the sight

    private final Set<UUID> forcedAim = ConcurrentHashMap.newKeySet();   // /firearms aim <player> on: the sight held without a right-click (testing)
    /** Testing aid: hold or release the sight for a player from the console. */
    public void forceAim(Player p, boolean on) {
        ItemStack item = p.getInventory().getItemInMainHand();
        GunType gun = registry.gunOf(item);
        if (on) { if (gun == null) return; forcedAim.add(p.getUniqueId()); aimSeen.put(p.getUniqueId(), plugin.getServer().getCurrentTick()); if (!aiming.contains(p.getUniqueId())) enterAim(p, gun, item); }
        else { forcedAim.remove(p.getUniqueId()); exitAim(p, gun, item, true); }
    }

    /** Testing aid: one trigger pull from the console. */
    public void forceFire(Player p) { ItemStack item = p.getInventory().getItemInMainHand(); GunType gun = registry.gunOf(item); if (gun != null) fire(p, gun, item); }

    /** 0.38: the shield went up (the sight comes down) or came down. */
    void shieldChanged(Player p, boolean up) {
        if (up && aiming.contains(p.getUniqueId())) exitAim(p, registry.gunOf(p.getInventory().getItemInMainHand()), p.getInventory().getItemInMainHand(), false);
    }

    /** Sneaking counts as aiming too (config aim.sneak-aims), as it always did. */
    public boolean isAiming(Player p) { return aiming.contains(p.getUniqueId()) || (plugin.getConfig().getBoolean("aim.sneak-aims", true) && p.isSneaking()); }
    /** Did this player fire within the last `ticks` ticks? (The sprint carry drops the instant a shot goes off.) */
    public boolean firedRecently(Player p, int ticks) { Long t = lastShotTick.get(p.getUniqueId()); return t != null && plugin.getServer().getCurrentTick() - t <= ticks; }

    private static double healthFraction(Player p) {
        var max = p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
        double m = max == null ? 20.0 : max.getValue();
        return m <= 0 ? 1.0 : Math.max(0, Math.min(1, p.getHealth() / m));
    }

    /** One player's trouble (a broken item, a gun whose model fails) is theirs alone: the others' guns go on. Reported once a minute. */
    private void guarded(Player p, Runnable r) {
        try { r.run(); }
        catch (Throwable t) {
            failures++;
            long now = System.currentTimeMillis();
            if (now - failLogged < 60_000) return;
            failLogged = now;
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Fire controller failed for " + p.getName() + " (item " + p.getInventory().getItemInMainHand().getType() + ", gun " + registry.gunOf(p.getInventory().getItemInMainHand()) + ")", t);
        }
    }
    private long failures, failLogged;
    long failures() { return failures; }

    // ------------------------------------------------------------------ guns that no longer exist (0.45)

    private final Set<UUID> lostTold = ConcurrentHashMap.newKeySet();
    /** The stack of a deleted gun is a charged crossbow: it must not start shooting arrows. True = it is one (and the player knows). */
    private boolean lost(org.bukkit.entity.LivingEntity who, ItemStack it) {
        String id = registry.lostGun(it);
        if (id == null) return false;
        if (who instanceof Player p && lostTold.add(p.getUniqueId())) {
            p.sendMessage(Component.text("This gun ('" + id + "') no longer exists on this server; it does nothing.", NamedTextColor.GRAY));
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> lostTold.remove(p.getUniqueId()), 200L);
        }
        return true;
    }

    /** Every tick: release the sight when the right-click stream stopped; keep the client-side aim pose fresh. */
    public void tick() {
        int now = plugin.getServer().getCurrentTick();
        tickRecoil();
        for (Player pl : plugin.getServer().getOnlinePlayers()) guarded(pl, () -> {
            GunType held = registry.rigGunOf(pl.getInventory().getItemInMainHand());   // 0.41: a shield alone in the main hand is a rig too
            if (held != null) lastPos.put(pl.getUniqueId(), pl.getLocation().toVector()); else lastPos.remove(pl.getUniqueId());
            // 0.43: the third-person crossbow pose needs the dummy bolt: whatever discharged it (a vanilla use, a copied stack, another
            // plugin), a held gun gets it back within 5 ticks - not only on the events that were known to lose it
            if (now % 5 == pl.getEntityId() % 5) {
                ItemStack mh = pl.getInventory().getItemInMainHand(), oh = pl.getInventory().getItemInOffHand();
                if (registry.ensureCharged(mh)) pl.getInventory().setItemInMainHand(mh);
                if (registry.ensureCharged(oh)) pl.getInventory().setItemInOffHand(oh);
            }
            if (held != null && registry.displayMode(held.model()) && !plugin.rig().showing(pl)) plugin.rig().show(pl, held, pl.getInventory().getItemInMainHand());   // given / joined holding it 
        });
        // The held trigger: an AUTO gun keeps firing at its rate while the trigger state machine reads held - through the
        // one-tick gaps between envelope cells and a lagging swing or two (momentum), never past an ABORT for long.
        if (plugin.trigger() != null) for (Player p : plugin.getServer().getOnlinePlayers()) {
            ItemStack item = p.getInventory().getItemInMainHand();
            GunType gun = registry.gunOf(item);
            if (gun == null || gun.rhythm() || !registry.isAuto(item, gun)) continue;
            if (plugin.trigger().held(p)) guarded(p, () -> fire(p, gun, item));
        }
        // Rhythm guns: keep firing while taps keep arriving inside the window (the cadence stands in for a held button).
        int window = Math.max(1, plugin.getConfig().getInt("hold.rhythm-window-ticks", 6));
        for (UUID id : new ArrayList<>(rhythmActive)) {
            Player p = plugin.getServer().getPlayer(id);
            Integer ls = lastSwingTick.get(id);
            ItemStack item = p == null ? null : p.getInventory().getItemInMainHand();
            GunType gun = registry.gunOf(item);
            if (p == null || gun == null || !gun.rhythm() || !registry.isAuto(item, gun) || ls == null || now - ls > window) { rhythmActive.remove(id); rhythmPrevTap.remove(id); continue; }
            guarded(p, () -> fire(p, gun, item));
        }
        int timeout = plugin.getConfig().getInt("aim.hold-timeout-ticks", 7);
        for (UUID id : new ArrayList<>(aiming)) {
            Player p = plugin.getServer().getPlayer(id);
            if (p == null || !p.isOnline()) { aiming.remove(id); aimSeen.remove(id); continue; }
            Integer seen = aimSeen.get(id);
            ItemStack item = p.getInventory().getItemInMainHand();
            GunType gun = registry.gunOf(item);
            // While the trigger is held the client is "mining" the trigger envelope and sends NO right-clicks (it does not
            // use items while destroying a block), so the sight used to drop mid-spray: a live trigger stream keeps the aim.
            Integer ls = lastSwingTick.get(id);
            boolean firing = (ls != null && now - ls <= timeout) || forcedAim.contains(id);
            if (gun == null || seen == null || (now - seen > timeout && !firing)) { exitAim(p, gun, item, true); continue; }
            if (now % 5 == 0 && !animTasks.containsKey(id)) sendAimView(p, gun, item);   // a server inventory update may have overwritten it
        }
    }

    /** Right-click held: the sight comes up - the zoom is a movement-speed modifier (the client scales its field
     *  of view with that attribute), the pose is the gun's aim model shown CLIENT-SIDE by a slot packet. */
    private void enterAim(Player p, GunType gun, ItemStack item) {
        UUID id = p.getUniqueId();
        Integer du = drawUntil.get(id);
        if (du != null && plugin.getServer().getCurrentTick() < du) return;   // still drawing the gun
        // a reload started from the hip cannot be aimed through: the sight comes up again when it is done (a reload
        // started WHILE aiming keeps the aim - see startMagReload / startPumpReload, which never touch `aiming`)
        if (reloadingMag.contains(id) || reloadingPump.contains(id)) return;
        aiming.add(id);
        double mult = plugin.getConfig().getDouble("aim.speed-multiplier", 0.35);
        var attr = p.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED);
        if (attr != null) {
            if (attr.getModifier(aimKey) != null) attr.removeModifier(aimKey);
            attr.addTransientModifier(new org.bukkit.attribute.AttributeModifier(aimKey, mult - 1.0, org.bukkit.attribute.AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        }
        p.playSound(p.getLocation(), plugin.getConfig().getString("aim.sound-in", "minecraft:item.spyglass.use"), 0.6f, 1.3f);
        if (!animTasks.containsKey(id)) sendAimView(p, gun, item);
    }

    /** The aiming pose: the same gun item with the model "<model>_aim_1" (one baked pose, no frames), shown only
     *  to this client; the server's inventory keeps the rest model. Nothing happens for a gun without an aim clip. */
    private void sendAimView(Player p, GunType gun, ItemStack item) {
        if (registry.displayMode(gun.model())) { plugin.rig().aim(p, true); return; }
        if (registry.anim(gun.model(), "aim") == null || !NmsAimView.available()) return;
        ItemStack shown = item.clone();
        registry.setModel(shown, gun.model() + "_aim_1");
        NmsAimView.sendSlot(p, p.getInventory().getHeldItemSlot(), shown);
    }

    /** Leave the sight: zoom and slow-down removed, the real item shown again. gun/item may be null (slot change, quit). */
    private void exitAim(Player p, GunType gun, ItemStack item, boolean sound) {
        UUID id = p.getUniqueId();
        if (!aiming.remove(id)) return;
        aimSeen.remove(id);
        plugin.rig().aim(p, false);
        var attr = p.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED);
        if (attr != null && attr.getModifier(aimKey) != null) attr.removeModifier(aimKey);
        p.updateInventory();   // drops the client-side aim pose
        if (sound && gun != null) p.playSound(p.getLocation(), plugin.getConfig().getString("aim.sound-out", "minecraft:item.spyglass.stop_using"), 0.6f, 1.3f);
    }

    // ------------------------------------------------------------------ first-person clips

    /** Flip the held gun through <model>_<clip>_1..N (frames generated from the .bbmodel animation). */
    private void playClip(Player p, GunType gun, ItemStack item, String clip) { playClip(p, gun, item, clip, 0); }
    private void playClip(Player p, GunType gun, ItemStack item, String clip, int totalTicks) { playClip(p, gun, item, clip, totalTicks, null); }

    /** totalTicks > 0 stretches/compresses the clip to that length (equip-seconds); the last frame holds until then.
     *  then: what to do when the clip ends (null = back to the rest pose, or back into the aim loop while aiming). */
    private void playClip(Player p, GunType gun, ItemStack item, String clip, int totalTicks, Runnable then) {
        int[] a = registry.anim(gun.model(), clip);
        if (a == null) { if (then != null) then.run(); return; }
        if (registry.displayMode(gun.model())) { playOnRig(p, gun, item, clip, totalTicks, then); return; }
        // When each frame starts: the pack's own schedule (frames that did not change were not written, so the
        // previous one holds), else evenly spaced. totalTicks > 0 stretches the whole schedule to that length.
        int length = Math.max(1, registry.clipTicks(gun.model(), clip));
        int[] at = registry.frameStarts(gun.model(), clip);
        if (at == null) { at = new int[a[0]]; for (int i = 0; i < a[0]; i++) at[i] = i * a[1]; }
        double stretch = totalTicks > 0 ? (double) totalTicks / length : 1.0;
        final int holdUntil = Math.max(totalTicks, (int) Math.round(length * stretch));
        cancelClip(p);
        currentClip.put(p.getUniqueId(), clip);
        int slot = p.getInventory().getHeldItemSlot();
        String uid = uid(item);
        List<BukkitTask> tasks = new ArrayList<>();
        for (int i = 1; i <= a[0]; i++) {
            final int frame = i;
            tasks.add(plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                ItemStack cur = p.getInventory().getItem(slot);
                if (!uid.equals(uid(cur)) || p.getInventory().getHeldItemSlot() != slot) { cancelClip(p); return; }
                registry.setModel(cur, gun.model() + "_" + clip + "_" + frame);
            }, Math.round(at[i - 1] * stretch)));
        }
        // Sound keyframes from the .bbmodel (effects animator -> sounds.json by /firearms pack).
        for (String snd : registry.animSounds(gun.model(), clip)) {
            int colon = snd.indexOf(':');
            if (colon <= 0) continue;
            long sndAt; try { sndAt = Long.parseLong(snd.substring(0, colon)); } catch (NumberFormatException e) { continue; }
            String id = snd.substring(colon + 1);
            tasks.add(plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (p.isOnline() && uid.equals(uid(p.getInventory().getItem(slot)))) p.getWorld().playSound(p.getLocation(), id, 1f, 1f);
            }, Math.round(sndAt * stretch)));
        }
        tasks.add(plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            animTasks.remove(p.getUniqueId()); currentClip.remove(p.getUniqueId());
            ItemStack cur = p.getInventory().getItem(slot);
            if (!uid.equals(uid(cur))) return;
            if (then != null) { then.run(); return; }
            registry.setModel(cur, gun.model());
            if (aiming.contains(p.getUniqueId())) sendAimView(p, gun, cur);   // fire/reload while aiming: back onto the sight
        }, holdUntil));
        animTasks.put(p.getUniqueId(), tasks);
    }

    /** Display mode: the rig plays the clip (one pose per tick, blended by the client); the sound keyframes and the
     *  end-of-clip bookkeeping stay here so reloads, aiming and cancelling work exactly as with frames. */
    private void playOnRig(Player p, GunType gun, ItemStack item, String clip, int totalTicks, Runnable then) {
        int length = Math.max(1, registry.clipTicks(gun.model(), clip));
        double stretch = totalTicks > 0 ? (double) totalTicks / length : 1.0;
        final int holdUntil = Math.max(totalTicks, (int) Math.round(length * stretch));
        cancelClip(p);
        currentClip.put(p.getUniqueId(), clip);
        if (!plugin.rig().showing(p)) plugin.rig().show(p, gun, item);
        int slot = p.getInventory().getHeldItemSlot();
        String uid = uid(item);
        List<BukkitTask> tasks = new ArrayList<>();
        plugin.rig().play(p, clip, totalTicks, null);
        for (String snd : registry.animSounds(gun.model(), clip)) {
            int colon = snd.indexOf(':');
            if (colon <= 0) continue;
            long sndAt; try { sndAt = Long.parseLong(snd.substring(0, colon)); } catch (NumberFormatException e) { continue; }
            String id = snd.substring(colon + 1);
            tasks.add(plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (p.isOnline() && uid.equals(uid(p.getInventory().getItem(slot)))) p.getWorld().playSound(p.getLocation(), id, 1f, 1f);
            }, Math.round(sndAt * stretch)));
        }
        tasks.add(plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            animTasks.remove(p.getUniqueId()); currentClip.remove(p.getUniqueId());
            if (then != null) then.run();
        }, holdUntil));
        animTasks.put(p.getUniqueId(), tasks);
    }

    /** Put the player's skin colours on every gun they carry (the first-person arms). Safe to call often. */
    public void refreshArms(Player p) {
        if (!ArmSkin.ready(p.getUniqueId())) { ArmSkin.load(plugin, p, () -> refreshArms(p)); return; }
        PlayerInventory inv = p.getInventory();
        if (plugin.armor() != null) plugin.armor().migrate(inv);   // 0.38: pre-0.38 vests lose their health bonus
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack it = inv.getItem(i);
            GunType g = registry.gunOf(it);
            if (g == null) continue;
            ItemStack migrated = registry.migrateGun(it, g);   // old brick-based guns -> crossbow guns
            if (migrated != null) { registry.applySkin(migrated, g, p); inv.setItem(i, migrated); continue; }
            boolean fixed = registry.ensureCharged(it) | registry.ensureDefaults(it, g);   // 0.40: lost charge, stock parts of older guns
            if (registry.applySkin(it, g, p) || fixed) inv.setItem(i, it);
        }
        // a rig already on screen keeps clones of the stack: give its hand parts the new colours at once
        if (plugin.rig() != null && plugin.rig().showing(p)) plugin.rig().refreshItems(p, inv.getItemInMainHand());
    }

    /** The gun is a charged crossbow for its pose only: it must never actually loose the bolt. */
    @EventHandler(ignoreCancelled = true)
    public void onBowShoot(org.bukkit.event.entity.EntityShootBowEvent event) {
        if (lost(event.getEntity(), event.getBow())) { event.setCancelled(true); return; }
        if (registry.gunOf(event.getBow()) == null) return;
        event.setCancelled(true);
        if (event.getEntity() instanceof Player p) recharge(p);   // 0.40: the vanilla use discharged it - put the dummy bolt back
    }

    /** The dummy bolt of a held gun, restored now and a tick later (the vanilla use clears it after the event returns). */
    private void recharge(Player p) {
        Runnable fix = () -> {
            if (!p.isOnline()) return;
            ItemStack main = p.getInventory().getItemInMainHand(), off = p.getInventory().getItemInOffHand();
            if (registry.ensureCharged(main)) p.getInventory().setItemInMainHand(main);
            if (registry.ensureCharged(off)) p.getInventory().setItemInOffHand(off);
        };
        fix.run();
        plugin.getServer().getScheduler().runTask(plugin, fix);
    }

    @EventHandler(ignoreCancelled = true)
    public void onCrossbowLoad(io.papermc.paper.event.entity.EntityLoadCrossbowEvent event) {
        if (lost(event.getEntity(), event.getCrossbow())) { event.setCancelled(true); return; }
        if (registry.gunOf(event.getCrossbow()) == null) return;
        event.setCancelled(true);
        if (event.getEntity() instanceof Player p) recharge(p);
    }

    private void cancelClip(Player p) {
        plugin.rig().stopClip(p);
        currentClip.remove(p.getUniqueId());
        List<BukkitTask> t = animTasks.remove(p.getUniqueId());
        if (t == null) return;
        t.forEach(BukkitTask::cancel);
        for (ItemStack it : p.getInventory().getContents()) {
            GunType g = registry.gunOf(it);
            if (g != null && !registry.model(it).equals(g.model())) registry.setModel(it, g.model());
        }
    }

    public void shutdown() {
        for (Player p : plugin.getServer().getOnlinePlayers()) { cancelReload(p); cancelClip(p); }
    }

    static List<String> clips() { return Arrays.asList("fire", "reload", "equip", "equip_gun", "pump", "inspect", "aim", "walk", "run", "idle"); }
}
