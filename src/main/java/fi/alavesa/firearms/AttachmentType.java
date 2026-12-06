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
 * muzzle-flash light), {@code sound-suffix: _suppressed} (the shot plays {@code <sound>_suppressed} when the pack has it).
 */
public record AttachmentType(String id, String name, String model, WeaponBallisticsOriginSolver.Role slot, Set<String> fits, ConfigurationSection stats) {
    public boolean fits(GunType gun) { return gun != null && (fits.contains("*") || fits.contains(gun.id())); }
    double stat(String key, double def) { return stats == null ? def : stats.getDouble(key, def); }
    boolean statBool(String key, boolean def) { return stats == null ? def : stats.getBoolean(key, def); }
    String statString(String key, String def) { return stats == null ? def : stats.getString(key, def); }

    /** The combined effect of a set of attachments on a shot and on the rig. Multipliers start at 1, additions at 0. */
    public record Loadout(double recoil, double hRecoil, double spread, double sway, double volume, double pitch, int aimTicks, boolean flash, String soundSuffix) {
        public static final Loadout NONE = new Loadout(1, 1, 1, 1, 1, 0, 0, true, "");
        public static Loadout of(java.util.Collection<AttachmentType> mounted) {
            double recoil = 1, h = 1, spread = 1, sway = 1, vol = 1, pitch = 0; int aim = 0; boolean flash = true; String suffix = "";
            for (AttachmentType a : mounted) {
                recoil *= 1 + a.stat("recoil", 0); h *= 1 + a.stat("h-recoil", 0); spread *= 1 + a.stat("spread", 0); sway *= 1 + a.stat("sway", 0);
                vol *= 1 + a.stat("volume", 0); pitch += a.stat("pitch", 0); aim += (int) Math.round(a.stat("aim-ticks", 0));
                if (!a.statBool("flash", true)) flash = false;
                String sf = a.statString("sound-suffix", ""); if (sf != null && !sf.isEmpty()) suffix = sf;
            }
            return new Loadout(Math.max(0, recoil), Math.max(0, h), Math.max(0, spread), Math.max(0, sway), Math.max(0, vol), pitch, aim, flash, suffix);
        }
    }
}
