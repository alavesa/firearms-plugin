package fi.alavesa.firearms;

import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import java.util.HashMap;
import java.util.Map;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Ray-based bullets. A shot is INSTANT (hitscan) out to the gun's hitscan-range; past that it becomes a
 * simulated projectile (no entity) that is stepped every tick: it slows down (drag), drops (gravity) and
 * ray-traces each tick's segment, so it can still hit at 30 blocks but not 100. Damage falls off linearly
 * from the hitscan range to the max range. Pass-through blocks (wood, wool, bars, water, lava, powder snow)
 * are flown through if there is only ONE layer of them; a second layer in a row stops the bullet.
 * Block hits leave a crater (an ItemDisplay you texture) that fades after a while.
 */
public final class Ballistics {

    /** True while the plugin itself applies gun/grenade damage - FireController.onMelee must not cancel it. */
    public static volatile boolean applyingDamage = false;

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final List<Bullet> bullets = new ArrayList<>();
    private final Deque<UUID> craters = new ArrayDeque<>();
    private Set<Material> pass = EnumSet.noneOf(Material.class);
    private Set<Material> ignore = EnumSet.noneOf(Material.class);

    private static final class Bullet {
        final Player shooter; final GunType gun; final double dmgMult;
        Location pos; Vector vel; double traveled; String ammo;
        Bullet(Player s, GunType g, Location p, Vector v, double m) { shooter = s; gun = g; pos = p; vel = v; dmgMult = m; }
    }

    /** Result of a trace: whichever came first. */
    private static final class Hit {
        Entity entity; Block block; BlockFace face; Location point; double dist; int penetrations; Vector dir;
    }

    public Ballistics(FirearmsPlugin plugin, Registry registry) {
        this.plugin = plugin;
        this.registry = registry;
        load();
    }

    public void load() {
        pass = parse(plugin.getConfig().getStringList("ballistics.pass-through"));
        ignore = parse(plugin.getConfig().getStringList("ballistics.ignore"));
    }

    @SuppressWarnings("unchecked")
    private static Set<Material> parse(List<String> names) {
        Set<Material> out = EnumSet.noneOf(Material.class);
        for (String n : names) {
            String s = n.trim();
            if (s.startsWith("#")) {
                Tag<Material> tag = Bukkit.getTag(Tag.REGISTRY_BLOCKS, NamespacedKey.minecraft(s.substring(1).toLowerCase()), Material.class);
                if (tag != null) out.addAll(tag.getValues());
            } else {
                try { out.add(Material.valueOf(s.toUpperCase())); } catch (IllegalArgumentException ignored) { }
            }
        }
        return out;
    }

    private boolean passable(Material m) { return pass.contains(m) || ignore.contains(m); }

    // ------------------------------------------------------------------ firing

    /**
     * Fire one pellet. `dir` is the aim with its spread. Since 0.37 the shot leaves the gun's BARREL: the barrel locator of
     * the weapon .bbmodel carried through the rig's live transform (hip / sights, sway, cant, camera lead, the fire clip),
     * or guns.yml muzzle: without one ({@link WeaponBallisticsOriginSolver}). The origin is guarded against walls - a barrel
     * poking into a block is pulled back to the eye side of that block - and the ray converges onto the crosshair: it is
     * aimed at the point the eye's aim ray reaches at hitscan range, so the shot lands where the player looks whatever
     * the gun's pose (the barrel's own forward is used for the tracer and the flash, not for the hit).
     * `ballistics.origin: eye` restores the 0.36 ray from the eye.
     */
    public void fire(Player shooter, GunType gun, Vector dir, double dmgMult) { fire(shooter, gun, dir, dmgMult, true); }

    /** 0.40: the round of the shot being resolved (a caliber kit changes it) and the muzzle-velocity multiplier of the shot being
     *  fired; main thread only, set by the FireController around fire(), restored per bullet in step(). Null / 1 = the gun's own. */
    private String ammoCtx; private double velocityCtx = 1.0;
    public void shotContext(String ammoId, double velocity) { ammoCtx = ammoId == null || ammoId.isEmpty() ? null : ammoId; velocityCtx = velocity <= 0 ? 1.0 : velocity; }
    private String ammoIdOf(GunType gun) {
        if (ammoCtx != null) return ammoCtx;
        if (!gun.usesMag()) return gun.ammoId();
        MagType m = registry.mag(gun.magId().split(",")[0].trim());
        return m != null ? m.ammoId() : "";
    }
    /** {@code flashLight} false (0.38: a suppressor) = no muzzle-flash light block. */
    public void fire(Player shooter, GunType gun, Vector dir, double dmgMult, boolean flashLight) {
        Location eye = shooter.getEyeLocation();
        dir = dir.clone().normalize();
        WeaponBallisticsOriginSolver.Origin barrel = plugin.origins() != null ? plugin.origins().barrel(shooter, gun) : null;
        Location muzzle = barrel != null ? barrel.point() : muzzle(plugin, shooter, gun, dir);
        boolean fromBarrel = barrel != null && !"eye".equalsIgnoreCase(plugin.getConfig().getString("ballistics.origin", "barrel"));
        Location from = fromBarrel ? muzzle.clone() : eye;
        Vector rayDir = dir;
        if (fromBarrel) {
            // converge: the eye's aim point at hitscan range (or the first thing the eye ray hits), seen from the barrel
            Hit eyeHit = trace(eye, dir, gun.hitscanRange(), shooter);
            Location target = eyeHit != null ? eyeHit.point : eye.clone().add(dir.clone().multiply(gun.hitscanRange()));
            Vector v = target.toVector().subtract(from.toVector());
            // the aim point is beside or behind the barrel's tip (a wall or a body right in front of the face): seen from there the
            // shot would go sideways or backwards - it goes from the eye, straight to what the crosshair is on
            if (v.dot(dir) <= 0.05) { from = eye.clone(); rayDir = dir; }
            else rayDir = v.normalize();
        }
        Hit hit = trace(from, rayDir, gun.hitscanRange(), shooter);
        Location end = hit != null ? hit.point : from.clone().add(rayDir.clone().multiply(gun.hitscanRange()));
        tracer(muzzle, end);
        if (flashLight) flash(shooter, muzzle);
        if (hit != null) { resolve(hit, shooter, gun, hit.dist, dmgMult); return; }
        if (gun.range() <= gun.hitscanRange()) return;
        // Projectile phase: continue from the end of the hitscan as a slowing, dropping ray bullet.
        Bullet bu = new Bullet(shooter, gun, end.clone(), rayDir.clone().multiply(Math.max(0.5, gun.speed() * velocityCtx)), dmgMult);
        bu.ammo = ammoCtx;
        bullets.add(bu);
    }

    int live() { return bullets.size(); }

    /** Every tick: step the live projectiles. */
    public void tick() {
        double drag = plugin.getConfig().getDouble("ballistics.projectile-drag", 0.06);
        double gravity = plugin.getConfig().getDouble("ballistics.projectile-gravity", 0.03);
        for (Iterator<Bullet> it = bullets.iterator(); it.hasNext(); ) {
            Bullet b = it.next();
            double step = b.vel.length();
            if (step < 0.15 || b.pos.getWorld() == null || !b.pos.isChunkLoaded()) { it.remove(); continue; }
            Vector dir = b.vel.clone().normalize();
            Hit hit = trace(b.pos, dir, step, b.shooter);
            if (hit != null) {
                tracer(b.pos, hit.point);
                String keep = ammoCtx; ammoCtx = b.ammo;
                try { resolve(hit, b.shooter, b.gun, b.gun.hitscanRange() + b.traveled + hit.dist, b.dmgMult); } finally { ammoCtx = keep; }
                it.remove();
                continue;
            }
            Location next = b.pos.clone().add(b.vel);
            tracer(b.pos, next);
            b.pos = next;
            b.traveled += step;
            b.vel.multiply(1.0 - drag);
            // dead straight until drop-start, then the arch (per gun `drop` = severity)
            if (b.gun.hitscanRange() + b.traveled > b.gun.dropStart()) b.vel.setY(b.vel.getY() - (b.gun.drop() > 0 ? b.gun.drop() : gravity));
            if (b.gun.hitscanRange() + b.traveled >= b.gun.range()) it.remove();
        }
    }

    private void resolve(Hit hit, Player shooter, GunType gun, double distance, double dmgMult) {
        if (hit.entity != null) {
            double f = falloff(gun, distance);
            // 0.38: a vehicle or one of its parts (a vehicle plugin's hitbox entity): the vehicle plugin gets the hit first -
            // FirearmsVehicleHitEvent carries the point, the direction, the round - and may take it over (cancel)
            if (vehicleLike(hit.entity)) {
                double amount = gun.damage() * dmgMult * f * plugin.getConfig().getDouble("damage.vehicle-multiplier", 1.0);
                String ammoId = ammoIdOf(gun);
                var ve = new fi.alavesa.firearms.api.FirearmsVehicleHitEvent(shooter, hit.entity, gun.id(), ammoId, amount, hit.point.clone(), hit.dir == null ? new Vector(0, 0, 1) : hit.dir.clone(), ammoAp(gun), hit.penetrations);
                plugin.getServer().getPluginManager().callEvent(ve);
                if (ve.isCancelled()) return;
                dmgMult = amount > 0 ? dmgMult * ve.getDamage() / amount : dmgMult;
            }
            // a part that is no creature itself is damaged through the event above only: the nearest mob is not its owner
            LivingEntity target = hit.entity instanceof LivingEntity le ? le : vehicleLike(hit.entity) ? null : owner(hit.entity, shooter);
            if (target == null) return;
            if (target instanceof Player victim && shooter != null && !pvpAllowed(shooter, victim)) return;
            if (vehicleLike(target)) {
                // a car / machine: plain damage to its health (the vehicle plugin handles destruction), no blood, no zones
                double amount = gun.damage() * dmgMult * f * plugin.getConfig().getDouble("damage.vehicle-multiplier", 1.0);
                if (amount <= 0) return;
                applyingDamage = true;
                try { target.setNoDamageTicks(0); double hp = target.getHealth(); target.damage(amount, shooter); if (!target.isDead() && target.getHealth() >= hp - 0.001) { target.setNoDamageTicks(0); target.damage(amount); } }
                finally { applyingDamage = false; }
                hit.point.getWorld().playSound(hit.point, "minecraft:block.anvil.land", 0.4f, 1.9f);
                hit.point.getWorld().spawnParticle(Particle.CRIT, hit.point, 6, 0.1, 0.1, 0.1, 0.05);
                return;
            }
            // Shot through a penetrable wall: less damage per layer passed (ballistics.penetration-damage).
            double pen = Math.pow(Math.max(0, Math.min(1, plugin.getConfig().getDouble("ballistics.penetration-damage", 0.9))), hit.penetrations);
            String zone = zone(target, hit.point, plugin);
            double zoneMult = plugin.getConfig().getDouble("damage.zones." + zone, zone.equals("head") ? 3.0 : zone.equals("legs") ? 0.8 : zone.equals("arms") ? 0.7 : 1.0);
            double amount = gun.damage() * dmgMult * f * pen * zoneMult;
            if (amount <= 0) return;
            // 0.38: a raised shield in front of the victim takes the bullet (its round's ap in durability)
            if (plugin.shields() != null) {
                double through = plugin.shields().block(target, hit.dir, hit.point, Math.max(1, (int) Math.round(ammoAp(gun))), true);
                if (through >= 0) {
                    amount *= through;
                    if (shooter != null && shooter.isOnline()) shooter.playSound(shooter.getLocation(), "minecraft:item.shield.block", 0.5f, 1.3f);
                    if (amount <= 0.001) return;
                }
            }
            // 0.38: body armour - the vest covers the torso, a bulletproof helmet the head; arms and legs are bare
            boolean stoppedByArmor = false;
            if (plugin.armor() != null) {
                BallisticArmorAndHelmetManager.Outcome o = plugin.armor().bullet(target, zone, ammoAp(gun), amount, hit.point);
                amount = o.damage(); stoppedByArmor = o.stopped();
                if (o.hitArmor() && shooter != null && shooter.isOnline()) shooter.playSound(shooter.getLocation(), "minecraft:block.anvil.land", 0.35f, o.stopped() ? 1.9f : 1.5f);
            }
            if (amount <= 0.001) return;
            if (!vehicleLike(target) && plugin.blood() != null && !stoppedByArmor) {
                plugin.blood().bleed(target, hit.point, hit.dir);
                if (target instanceof Player bp) plugin.blood().startBleeding(bp.getUniqueId(), plugin.getConfig().getInt("blood.bleed-ticks", 200));   // a shot player keeps bleeding
            }
            applyingDamage = true;
            try {
                if (target instanceof Player victim && !plugin.getConfig().getBoolean("damage.hurt-animation", false)) {
                    hurtQuietly(victim, amount, shooter);
                } else {
                    target.setNoDamageTicks(0);          // fast fire must register every round
                    double hpBefore = target.getHealth();
                    target.damage(amount, shooter);
                    // PvP off (server.properties / world / region): the game cancels player-vs-player damage, so hits
                    // register (sounds, vest) but nothing happens. Force it through as source-less damage.
                    if (!target.isDead() && target.getHealth() >= hpBefore - 0.001 && plugin.getConfig().getBoolean("bypass-pvp", true)) {
                        target.setNoDamageTicks(0);
                        target.damage(amount);
                    }
                }
            } finally { applyingDamage = false; }
            // tell injury / stats plugins (players are hurt quietly: no EntityDamageEvent to listen to)
            String ammo = ammoIdOf(gun);
            plugin.getServer().getPluginManager().callEvent(new fi.alavesa.firearms.api.FirearmsHitEvent(
                fi.alavesa.firearms.api.FirearmsHitEvent.Kind.BULLET, shooter, target, gun.id(), ammo, zone, amount, hit.point.clone(), hit.penetrations));
            if (shooter != null && shooter.isOnline()) {
                shooter.playSound(shooter.getLocation(), "minecraft:entity.arrow.hit_player", 0.6f, zone.equals("head") ? 1.9f : 1.4f);
            }
            if (target instanceof Player victim && !victim.isDead() && plugin.hitAnimations() != null) plugin.hitAnimations().play(victim, zone, hit.point);
        } else if (hit.block != null) {
            World w = hit.block.getWorld();
            if (isLiquid(hit.block) || !hit.block.getType().isCollidable() && wet(hit.block)) {
                // a bullet into water / lava: a splash, never a bullet hole (0.37) - a fluid has no surface to hold one
                w.spawnParticle(Particle.SPLASH, hit.point, 12, 0.12, 0.05, 0.12, 0.1);
                w.spawnParticle(Particle.BUBBLE, hit.point, 4, 0.08, 0.02, 0.08, 0.02);
                w.playSound(hit.point, "minecraft:entity.generic.splash", 0.45f, 1.6f);
                return;
            }
            w.spawnParticle(Particle.BLOCK, hit.point, 6, 0.05, 0.05, 0.05, 0.02, hit.block.getBlockData());
            w.playSound(hit.point, "minecraft:block.stone.hit", 0.5f, 1.2f);
            crater(hit.block, hit.point, hit.face, hit.dir);
        }
    }

    /** With {@code bypass-pvp: false} the server's own rules decide (0.45: a quiet hit lowers health directly and never asked them):
     *  the world's PvP switch and the scoreboard team's friendly fire. */
    boolean pvpAllowed(Player shooter, Player victim) {
        if (plugin.getConfig().getBoolean("bypass-pvp", true)) return true;
        if (!victim.getWorld().getPVP()) return false;
        org.bukkit.scoreboard.Team t = plugin.getServer().getScoreboardManager().getMainScoreboard().getEntryTeam(shooter.getName());
        return t == null || t.allowFriendlyFire() || !t.hasEntry(victim.getName());
    }

    /** Water in any form a block can hold it: a fluid, a waterlogged block, or a plant that only exists under water. */
    static boolean wet(Block b) {
        if (isLiquid(b)) return true;
        Material m = b.getType();
        if (m == Material.SEAGRASS || m == Material.TALL_SEAGRASS || m == Material.KELP || m == Material.KELP_PLANT) return true;
        return b.getBlockData() instanceof org.bukkit.block.data.Waterlogged wl && wl.isWaterlogged();
    }

    /** Water, lava, a bubble column, or a fluid state the block reports (waterlogged blocks count as solid: they have a shape). */
    static boolean isLiquid(Block b) {
        Material m = b.getType();
        return b.isLiquid() || m == Material.WATER || m == Material.LAVA || m == Material.BUBBLE_COLUMN;
    }

    /** Damage a player WITHOUT the red hurt flash / hurt animation: absorption and health are lowered directly.
     *  A lethal hit goes through the normal damage call so the kill is credited and the death message is right. */
    private void hurtQuietly(Player victim, double amount, Player shooter) {
        double abs = victim.getAbsorptionAmount();
        double fromAbs = Math.min(abs, amount);
        double rest = amount - fromAbs;
        double hp = victim.getHealth();
        if (hp - rest <= 0.001) {
            victim.setNoDamageTicks(0);
            double before = victim.getHealth();
            victim.damage(Math.max(amount, hp + 1), shooter);
            if (!victim.isDead() && victim.getHealth() >= before - 0.001) { victim.setNoDamageTicks(0); victim.damage(Math.max(amount, hp + 1)); }
            if (!victim.isDead() && victim.getHealth() >= before - 0.001) victim.setHealth(0);
            return;
        }
        if (fromAbs > 0) victim.setAbsorptionAmount(abs - fromAbs);
        if (rest > 0) victim.setHealth(hp - rest);
        victim.getWorld().playSound(victim.getLocation(), "minecraft:entity.player.hurt", 0.8f, 1.0f);
        victim.sendActionBar(net.kyori.adventure.text.Component.text("Hit!", net.kyori.adventure.text.format.NamedTextColor.RED));
    }

    /** The armour-penetration rating of the round this gun fires (mags.yml ammo `ap`, default 1). */
    double ammoAp(GunType gun) {
        AmmoType a = registry.ammo(ammoIdOf(gun));
        return a == null ? 1.0 : a.ap();
    }

    /** 1.0 inside the hitscan range, then linear down to falloff-min at the max range. */
    static double falloff(GunType gun, double distance) {
        if (distance <= gun.hitscanRange()) return 1.0;
        double span = Math.max(0.001, gun.range() - gun.hitscanRange());
        double t = Math.min(1.0, (distance - gun.hitscanRange()) / span);
        return 1.0 - t * (1.0 - gun.falloffMin());
    }

    // ------------------------------------------------------------------ tracing

    /** Trace along dir for at most maxDist, flying through pass-through blocks (one layer) and ignored ones. */
    private Hit trace(Location from, Vector dir, double maxDist, Player shooter) {
        World w = from.getWorld();
        Location cur = from.clone();
        double left = maxDist;
        double used = 0;
        int penetrations = 0;
        for (int hop = 0; hop < 8 && left > 0.01; hop++) {
            RayTraceResult ent = w.rayTraceEntities(cur, dir, left, 0.25, e -> target(e, shooter));
            RayTraceResult blk = w.rayTraceBlocks(cur, dir, left, FluidCollisionMode.ALWAYS, true);
            double ed = ent != null && ent.getHitEntity() != null ? ent.getHitPosition().distance(cur.toVector()) : Double.MAX_VALUE;
            double bd = blk != null && blk.getHitBlock() != null ? blk.getHitPosition().distance(cur.toVector()) : Double.MAX_VALUE;
            if (ed == Double.MAX_VALUE && bd == Double.MAX_VALUE) return null;
            if (ed <= bd) {
                Hit h = new Hit();
                h.entity = ent.getHitEntity();
                h.point = ent.getHitPosition().toLocation(w);
                h.dir = dir.clone();
                h.dist = used + ed;
                h.penetrations = penetrations;
                return h;
            }
            Block b = blk.getHitBlock();
            Material type = b.getType();
            if (!passable(type)) {
                Hit h = new Hit();
                h.block = b; h.face = blk.getHitBlockFace();
                h.point = blk.getHitPosition().toLocation(w);
                h.dist = used + bd;
                h.dir = dir.clone();
                return h;
            }
            // Pass-through: step through this block to its far side.
            Location exit = blk.getHitPosition().toLocation(w).add(dir.clone().multiply(0.05));
            int steps = 0;
            while (exit.getBlock().equals(b) && steps++ < 40) exit.add(dir.clone().multiply(0.05));
            exit.add(dir.clone().multiply(0.02));
            Material beyond = exit.getBlock().getType();
            if (pass.contains(type) && !ignore.contains(type) && pass.contains(beyond) && !ignore.contains(beyond)) {
                // A second layer right behind it: the bullet stops in the first block.
                Hit h = new Hit();
                h.block = b; h.face = blk.getHitBlockFace();
                h.point = blk.getHitPosition().toLocation(w);
                h.dist = used + bd;
                h.dir = dir.clone();
                return h;
            }
            if (!ignore.contains(type)) penetrations++;    // a real wall layer passed (barriers etc. don't count)
            double d = exit.distance(cur);
            used += d; left -= d; cur = exit;
        }
        return null;
    }

    private static boolean target(Entity e, Player shooter) {
        if (e == shooter || e.isDead()) return false;
        if (e instanceof org.bukkit.entity.Interaction) return !e.getScoreboardTags().contains("firearms_crater");   // BetterModel-style hitboxes
        if (!(e instanceof LivingEntity le)) return vehicleLike(e);   // boats, minecarts and the hitbox entities of vehicle plugins (0.45)
        if (e instanceof Player p && (p.getGameMode() == org.bukkit.GameMode.SPECTATOR || p.getGameMode() == org.bukkit.GameMode.CREATIVE)) return false;
        if (e instanceof org.bukkit.entity.ArmorStand as && as.isMarker()) return false;
        return !le.isInvulnerable();
    }

    /** A hit on an Interaction hitbox (custom-model mobs) is credited to the nearest living non-player it belongs to. */
    private static LivingEntity owner(Entity hit, Player shooter) {
        if (hit instanceof LivingEntity le) return le;
        LivingEntity best = null; double bd = 9;
        for (Entity e : hit.getNearbyEntities(3, 3, 3)) {
            if (!(e instanceof LivingEntity le) || e instanceof Player || e == shooter || e.isDead() || e instanceof org.bukkit.entity.ArmorStand) continue;
            double d = e.getLocation().distanceSquared(hit.getLocation());
            if (d < bd) { bd = d; best = le; }
        }
        return best;
    }

    /** Cars and other machinery: boats/minecarts, the invisible physics mobs car plugins ride on, anything tagged as a
     *  vehicle part. They are not shot, do not bleed and do not count as "a player was hit". */
    private static boolean vehicleLike(Entity e) {
        // a horse, a pig or a camel is a Vehicle to Bukkit, and an invisible mob may just have drunk a potion: creatures count as
        // machinery only when they are tagged, or invisible, without AI and carrying the vehicle's display (0.45)
        if (e instanceof org.bukkit.entity.Vehicle && !(e instanceof LivingEntity)) return true;
        if (e instanceof LivingEntity le && !(e instanceof Player) && le.isInvisible() && !le.hasAI()) return true;
        for (String t : e.getScoreboardTags()) if (vehicleTag(t)) return true;
        return false;
    }

    /** A tag a vehicle plugin puts on its entities, by whole words ("sbv_hull", "car", "car_seat_2"): "scarecrow" is no car. */
    static boolean vehicleTag(String tag) {
        String l = tag.toLowerCase(java.util.Locale.ROOT);
        if (l.startsWith("sbv") || l.startsWith("superbvehicles")) return true;
        for (String w : l.split("[^a-z]+")) if (w.equals("car") || w.equals("cars") || w.equals("vehicle") || w.equals("vehicles") || w.equals("seat") || w.equals("aimlock")) return true;
        return l.endsWith("_part");
    }

    /** Where on the body the bullet landed: head / body / arms / legs - by the height fraction of the hitbox, and (0.38) by
     *  the lateral offset from the body's own centre line for the arms: a hit in the body band further than
     *  damage.zones.arm-lateral blocks from the axis, measured across the body's facing (the body yaw, not the head), is
     *  an arm - the limbs a vest never covers. */
    static String zone(LivingEntity target, Location point, FirearmsPlugin plugin) {
        double h = target.getHeight();
        if (h < 1.2) return "body";
        double frac = (point.getY() - target.getLocation().getY()) / h;
        if (frac >= plugin.getConfig().getDouble("damage.zones.head-from", 0.75)) return "head";
        if (frac <= plugin.getConfig().getDouble("damage.zones.legs-to", 0.4)) return "legs";
        if (target instanceof Player || target.getWidth() >= 0.5) {
            double armFrom = plugin.getConfig().getDouble("damage.zones.arm-lateral", 0.19);
            if (armFrom > 0 && Math.abs(lateral(target, point)) >= armFrom) return "arms";
        }
        return "body";
    }

    /** Sideways offset of a point from the body's centre line, across the body's facing (blocks; + = the body's right). */
    static double lateral(LivingEntity target, Location point) {
        double yaw = Math.toRadians(target.getBodyYaw());
        // the body's right in world space for a yaw (Minecraft: yaw 0 = south (+Z), right = west (-X))
        double rx = -Math.cos(yaw), rz = -Math.sin(yaw);
        Location c = target.getLocation();
        return (point.getX() - c.getX()) * rx + (point.getZ() - c.getZ()) * rz;
    }

    /** Muzzle point in the world for this shot: eye + right/up/forward offsets from the gun. */
    public static Location muzzle(FirearmsPlugin plugin, Player p, GunType gun, Vector dir) {
        Location eye = p.getEyeLocation();
        double[] m = gun.muzzle() == null ? new double[]{0.35, -0.22, 0.7} : gun.muzzle();
        // the rig carries the muzzle with the gun: hip -> sights, sway, the crouch cant, the sprint carry
        if (plugin != null && plugin.rig() != null) m = plugin.rig().muzzle(p, m);
        Vector fwd = dir.clone().normalize();
        Vector right = fwd.clone().crossProduct(new Vector(0, 1, 0));
        if (right.lengthSquared() < 1e-6) right = new Vector(1, 0, 0);
        right.normalize();
        Vector up = right.clone().crossProduct(fwd).normalize();
        Location out = eye.clone().add(right.multiply(m[0])).add(up.multiply(m[1])).add(fwd.multiply(m[2]));
        return muzzleGuard(eye, out);
    }

    /**
     * The muzzle origin guard. The bullet RAY always starts at the eye (the camera), so a shot fired with the barrel in a
     * wall hits that wall from the inside of the room, never the far side. The visible muzzle (tracer start, flash light)
     * is checked the same way: since 0.36 the rig is drawn at its real size and only the shader keeps it in front of walls,
     * so the muzzle point itself may lie inside a block - then it is pulled back along the eye-to-muzzle line to just in
     * front of the first block face on that line (or the eye when the eye is right at the wall).
     */
    static Location muzzleGuard(Location eye, Location muzzle) {
        World w = eye.getWorld();
        Vector toMuzzle = muzzle.toVector().subtract(eye.toVector());
        double len = toMuzzle.length();
        if (w == null || len < 1e-6) return muzzle;
        RayTraceResult hit = w.rayTraceBlocks(eye, toMuzzle.clone().normalize(), len, FluidCollisionMode.NEVER, true);
        if (hit == null || hit.getHitBlock() == null) return muzzle.getBlock().getType().isAir() || !muzzle.getBlock().getType().isSolid() ? muzzle : eye.clone().add(toMuzzle.clone().normalize().multiply(0.1));
        double d = Math.max(0.1, hit.getHitPosition().distance(eye.toVector()) - 0.05);
        return eye.clone().add(toMuzzle.clone().normalize().multiply(d));
    }

    private final Map<Location, Integer> flashCells = new HashMap<>();

    /** Muzzle flash: the air cell at the muzzle becomes a level-15 LIGHT block CLIENT-SIDE for every nearby
     *  player for 2 ticks, so the shooter and bystanders see the surroundings light up (no server block). */
    private void flash(Player shooter, Location muzzle) {
        if (!plugin.getConfig().getBoolean("flash.light", true)) return;
        Location cell = muzzle.getBlock().getLocation();
        if (!cell.getBlock().getType().isAir()) return;
        BlockData light = Material.LIGHT.createBlockData();
        double brightness = Math.max(0.1, Math.min(1.0, plugin.getConfig().getDouble("flash.brightness", 0.65)));
        if (light instanceof org.bukkit.block.data.Levelled lv) lv.setLevel(Math.max(1, Math.min(15, (int) Math.round(plugin.getConfig().getInt("flash.level", 15) * brightness))));
        double range = plugin.getConfig().getDouble("flash.range", 32);
        List<Player> viewers = new ArrayList<>();
        for (Player v : muzzle.getWorld().getPlayers()) if (v.getLocation().distanceSquared(muzzle) <= range * range) { v.sendBlockChange(cell, light); viewers.add(v); }
        int ticks = Math.max(1, plugin.getConfig().getInt("flash.ticks", 2));
        flashCells.merge(cell, 1, Integer::sum);
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            int left = flashCells.merge(cell, -1, Integer::sum);
            if (left <= 0) { flashCells.remove(cell); for (Player v : viewers) if (v.isOnline() && cell.isChunkLoaded()) v.sendBlockChange(cell, cell.getBlock().getBlockData()); }
        }, ticks);
    }

    private void tracer(Location a, Location b) {
        if (!plugin.getConfig().getBoolean("ballistics.tracer", true)) return;
        double step = Math.max(0.5, plugin.getConfig().getDouble("ballistics.tracer-step", 1.5));
        Vector d = b.toVector().subtract(a.toVector());
        double len = d.length();
        if (!Double.isFinite(len) || len < 0.01) return; // Infinity would make the loop below run forever
        d.normalize().multiply(step);
        Location p = a.clone();
        Particle.DustOptions dust = new Particle.DustOptions(Color.fromRGB(255, 225, 140), 0.55f);
        int guard = 512;
        for (double t = 0; t < len && guard-- > 0; t += step) {
            a.getWorld().spawnParticle(Particle.DUST, p, 1, 0, 0, 0, 0, dust);
            p.add(d);
        }
    }

    // ------------------------------------------------------------------ craters

    /**
     * A bullet hole. The surface is resolved again with {@link FluidCollisionMode#NEVER} from just before the impact
     * point along the bullet (0.37): whatever the hitscan saw, the hole goes on the first SOLID face there, and never
     * on a fluid. A face under water (the block in front of it is liquid or the hole would sit inside a waterlogged
     * block) gets no hole either unless craters.underwater is true.
     */
    private void crater(Block block, Location point, BlockFace face, Vector dir) {
        if (!plugin.getConfig().getBoolean("craters.enabled", true) || face == null || block == null) return;
        if (isLiquid(block)) return;
        World w = block.getWorld();
        if (dir != null && dir.lengthSquared() > 1e-6) {
            Vector d = dir.clone().normalize();
            Location from = point.clone().subtract(d.clone().multiply(0.15));
            RayTraceResult solid = w.rayTraceBlocks(from, d, 0.45, FluidCollisionMode.NEVER, true);
            if (solid == null || solid.getHitBlock() == null || solid.getHitBlockFace() == null || isLiquid(solid.getHitBlock())) return;
            block = solid.getHitBlock(); face = solid.getHitBlockFace(); point = solid.getHitPosition().toLocation(w);
        }
        if (!plugin.getConfig().getBoolean("craters.underwater", false)) {
            Block inFront = block.getRelative(face);
            if (wet(inFront) || wet(block)) return;
        }
        decal(block, point, face, plugin.getConfig().getString("craters.model", "crater"), (float) plugin.getConfig().getDouble("craters.size", 0.35), plugin.getConfig().getDouble("craters.seconds", 90));
    }

    /** A flat decal (crater, blood...) laid on a block face, fading after `seconds`. */
    private void decal(Block block, Location point, BlockFace face, String model, float size, double seconds) {
        World w = block.getWorld();
        Vector n = face.getDirection();
        Location at = point.clone().add(n.clone().multiply(0.015 + ThreadLocalRandom.current().nextDouble() * 0.01));
        ItemDisplay d = w.spawn(at, ItemDisplay.class, disp -> {
            disp.setItemStack(registry.buildDecal(model));
            disp.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
            disp.setPersistent(false);
            // no brightness override: a decal takes the light of the block it lies on, so blood is dark in the dark
            // (a fixed brightness made every splatter and crater glow at night)
            // FIXED shows the item flat with its face toward +Z; turn +Z onto the struck face's normal,
            // with a random spin around it so holes don't all look identical.
            Quaternionf q = new Quaternionf().rotationTo(new Vector3f(0, 0, 1), new Vector3f((float) n.getX(), (float) n.getY(), (float) n.getZ()));
            q.mul(new Quaternionf().rotationZ((float) (ThreadLocalRandom.current().nextDouble() * Math.PI * 2)));
            disp.setTransformation(new Transformation(new Vector3f(), q, new Vector3f(size, size, size), new Quaternionf()));
            disp.addScoreboardTag("firearms_crater");
        });
        craters.addLast(d.getUniqueId());
        int max = plugin.getConfig().getInt("craters.max-per-world", 400);
        while (craters.size() > max) removeCrater(craters.pollFirst());
        long life = Math.max(20, (long) (seconds * 20));
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> { craters.remove(d.getUniqueId()); removeCrater(d.getUniqueId()); }, life);
    }

    private void removeCrater(UUID id) {
        if (id == null) return;
        Entity e = plugin.getServer().getEntity(id);
        if (e != null) e.remove();
    }

    /** Remove every crater (disable) - also sweeps any left over from a crash. */
    public void clearAll() {
        for (UUID id : craters) removeCrater(id);
        craters.clear();
        for (World w : plugin.getServer().getWorlds())
            for (Entity e : w.getEntitiesByClass(ItemDisplay.class))
                if (e.getScoreboardTags().contains("firearms_crater")) e.remove();
        bullets.clear();
    }
}
