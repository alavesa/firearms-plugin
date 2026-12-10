package fi.alavesa.firearms;

import org.bukkit.configuration.ConfigurationSection;

import java.util.Set;

/**
 * One weapon attachment (attachments.yml, 0.38). It goes into one of four slots - BARREL (suppressors, compensators,
 * muzzle brakes), GRIP (foregrips), SIGHT (red dots, holographics, scopes), STOCK - of any gun whose .bbmodel has the
 * matching mount locator ({@code locator_barrel} ...). Its own .bbmodel carries a snap locator ({@code attach} /
 * {@code snap_point} / {@code mount}): the attachment is placed so that its snap frame coincides with the weapon's mount
 * frame, {@code T_att(t) = T_bone(t) · T(mount) · T(snap)^-1}, every tick, on the live rig. A BARREL attachment with its
 * own {@code barrel} / {@code muzzle} locator moves the shot's origin, tracer and flash to its tip.
 * <p>
 * {@code stats} are multiplicative deltas: {@code recoil: -0.25} = 25 % less vertical recoil; {@code h-recoil},
 * {@code spread}, {@code sway} (the animator's sway amplitude), {@code volume} (the shot's loudness; a suppressor -0.6),
 * {@code pitch} (added to the shot pitch), {@code aim-ticks} (added to the sights transition), {@code flash: false} (no
 * muzzle-flash light), {@code sound-suffix: _suppressed} (the shot plays {@code <sound>_suppressed} when the pack has it), {@code sound: <id>} (the shot plays
 * exactly that sound), {@code radius: 25} (the shot is heard within 25 blocks at most), {@code damage} / {@code velocity} / {@code fire-rate} deltas.
 */
public record AttachmentType(String id, String name, String model, WeaponBallisticsOriginSolver.Role slot, Set<String> fits, ConfigurationSection stats,
                             ConfigurationSection light, ConfigurationSection caliber, boolean isDefault) {
    /** The 0.38 shape: no light, no caliber, an aftermarket part. */
    public AttachmentType(String id, String name, String model, WeaponBallisticsOriginSolver.Role slot, Set<String> fits, ConfigurationSection stats) {
        this(id, name, model, slot, fits, stats, null, null, false);
    }
    /** A SIDE attachment with a {@code light:} section is a rail flashlight (beam from its {@code beam_origin} locator). */
    public boolean isLight() { return light != null && slot == WeaponBallisticsOriginSolver.Role.MOUNT_SIDE; }
    /** An AMMO_CONVERSION kit: swaps the magazine / round type and applies the caliber's numbers. */
    public boolean isCaliber() { return slot == WeaponBallisticsOriginSolver.Role.MOUNT_MAGAZINE && caliber != null; }
    /** The magazine ids this kit accepts (comma list in {@code caliber.mag}), or empty. */
    public java.util.List<String> caliberMags() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (caliber != null) for (String s : caliber.getString("mag", "").split(",")) if (!s.isBlank()) out.add(s.trim().toLowerCase(java.util.Locale.ROOT));
        return out;
    }
    /** The loose round type this kit loads into a round-by-round (pump) gun, or "". */
    public String caliberAmmo() { return caliber == null ? "" : caliber.getString("ammo", "").trim().toLowerCase(java.util.Locale.ROOT); }
    public boolean fits(GunType gun) { return gun != null && (fits.contains("*") || fits.contains(gun.id())); }
    double stat(String key, double def) { return stats == null ? def : stats.getDouble(key, def); }
    boolean statBool(String key, boolean def) { return stats == null ? def : stats.getBoolean(key, def); }
    String statString(String key, String def) { return stats == null ? def : stats.getString(key, def); }

    /** The combined effect of a set of attachments on a shot and on the rig. Multipliers start at 1, additions at 0.
     *  0.40: {@code damage} / {@code velocity} / {@code fireRate} come from an AMMO_CONVERSION caliber (or any attachment's
     *  stats), {@code radius} is the audible-range cap in blocks of the quietest mounted part (0 = none). */
    public record Loadout(double recoil, double hRecoil, double spread, double sway, double volume, double pitch, int aimTicks, boolean flash, String soundSuffix,
                          double damage, double velocity, double fireRate, double radius, String sound, double weight) {
        public static final Loadout NONE = new Loadout(1, 1, 1, 1, 1, 0, 0, true, "", 1, 1, 1, 0, "", 0);
        public static Loadout of(java.util.Collection<AttachmentType> mounted) {
            double recoil = 1, h = 1, spread = 1, sway = 1, vol = 1, pitch = 0, dmg = 1, vel = 1, rate = 1, radius = 0, weight = 0; int aim = 0; boolean flash = true; String suffix = "", sound = ""; boolean subsonic = false;
            for (AttachmentType a : mounted) {
                weight += a.stat("weight", 0);   // 0.41: kg on the gun - the shield pairing limit and the walk-speed penalty count it
                recoil *= 1 + a.stat("recoil", 0); h *= 1 + a.stat("h-recoil", 0); spread *= 1 + a.stat("spread", 0); sway *= 1 + a.stat("sway", 0);
                vol *= 1 + a.stat("volume", 0); pitch += a.stat("pitch", 0); aim += (int) Math.round(a.stat("aim-ticks", 0));
                dmg *= 1 + a.stat("damage", 0); vel *= 1 + a.stat("velocity", 0); rate *= 1 + a.stat("fire-rate", 0);
                double r = a.stat("radius", 0); if (r > 0) radius = radius <= 0 ? r : Math.min(radius, r);
                if (!a.statBool("flash", true)) flash = false;
                String sf = a.statString("sound-suffix", ""); if (sf != null && !sf.isEmpty()) suffix = sf;
                String so = a.statString("sound", ""); if (so != null && !so.isEmpty()) sound = so;   // an absolute shot sound (firearms:attachments.suppressor_fire)
                if (a.caliber != null) {   // a caliber's own numbers (caliber: damage / velocity / fire-rate / recoil / ... as multiplier deltas)
                    dmg *= 1 + a.caliber.getDouble("damage", 0); vel *= 1 + a.caliber.getDouble("velocity", 0); rate *= 1 + a.caliber.getDouble("fire-rate", 0);
                    recoil *= 1 + a.caliber.getDouble("recoil", 0); h *= 1 + a.caliber.getDouble("h-recoil", 0); spread *= 1 + a.caliber.getDouble("spread", 0);
                    vol *= 1 + a.caliber.getDouble("volume", 0);
                    double cr = a.caliber.getDouble("radius", 0); if (cr > 0) radius = radius <= 0 ? cr : Math.min(radius, cr);
                    if (a.caliber.getBoolean("subsonic", false)) subsonic = true;
                    String cs = a.caliber.getString("sound-suffix", ""); if (cs != null && !cs.isEmpty()) suffix = cs;
                }
            }
            if (subsonic && !flash) vol *= 0.7;   // a subsonic round through a suppressor is quieter again
            return new Loadout(Math.max(0, recoil), Math.max(0, h), Math.max(0, spread), Math.max(0, sway), Math.max(0, vol), pitch, aim, flash, suffix,
                Math.max(0.05, dmg), Math.max(0.1, vel), Math.max(0.1, rate), radius, sound, Math.max(0, weight));
        }
    }
}
