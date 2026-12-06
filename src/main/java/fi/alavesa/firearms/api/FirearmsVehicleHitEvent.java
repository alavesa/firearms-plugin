package fi.alavesa.firearms.api;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.bukkit.util.Vector;

/**
 * A Firearms bullet hit something that is a vehicle or a vehicle part (0.38): a Bukkit vehicle, an invisible physics
 * mob a car plugin rides on, or any entity tagged with a word like {@code vehicle}, {@code car}, {@code seat},
 * {@code _part} or {@code sbv} - including the {@link org.bukkit.entity.Interaction} hitboxes vehicle plugins put on
 * their doors, windows, wheels and panels. Fired BEFORE Firearms applies its own plain damage to the vehicle's health.
 * <p>
 * A vehicle plugin (SuperbVehicles) listens, maps {@link #getHitEntity()} to its own part, and does what it likes with
 * {@link #getPoint()} and {@link #getDirection()} (a bullet hole in the part's local frame, a cracked window, a punctured
 * tyre, engine damage); it then {@link #setCancelled(boolean) cancels} the event so Firearms applies no damage of its
 * own, or changes {@link #setDamage(double)} and lets Firearms deal the rest to the vehicle entity. {@link #getAp()} is
 * the round's armour-penetration rating (mags.yml {@code ap}), {@link #getPenetrations()} the number of thin walls the
 * bullet already went through.
 */
public final class FirearmsVehicleHitEvent extends Event implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();

    private final Player shooter;
    private final Entity hitEntity;
    private final String gunId;
    private final String ammoId;
    private final Location point;
    private final Vector direction;
    private final double ap;
    private final int penetrations;
    private double damage;
    private boolean cancelled;

    public FirearmsVehicleHitEvent(Player shooter, Entity hitEntity, String gunId, String ammoId, double damage, Location point, Vector direction, double ap, int penetrations) {
        this.shooter = shooter; this.hitEntity = hitEntity; this.gunId = gunId; this.ammoId = ammoId; this.damage = damage;
        this.point = point; this.direction = direction; this.ap = ap; this.penetrations = penetrations;
    }

    /** Who fired (never null for a bullet). */
    public Player getShooter() { return shooter; }
    /** The entity the ray struck: the vehicle itself or one of its hitbox entities. */
    public Entity getHitEntity() { return hitEntity; }
    public String getGunId() { return gunId; }
    /** The round type (mags.yml ammo id), or "" when unknown. */
    public String getAmmoId() { return ammoId; }
    /** Where the ray struck, in the world. */
    public Location getPoint() { return point.clone(); }
    /** The bullet's travel direction (unit). */
    public Vector getDirection() { return direction.clone(); }
    public double getAp() { return ap; }
    public int getPenetrations() { return penetrations; }
    /** The damage Firearms is about to apply to the vehicle entity (already with falloff and the vehicle multiplier). */
    public double getDamage() { return damage; }
    public void setDamage(double damage) { this.damage = Math.max(0, damage); }

    @Override public boolean isCancelled() { return cancelled; }
    @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
