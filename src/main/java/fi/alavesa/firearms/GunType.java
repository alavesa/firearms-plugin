package fi.alavesa.firearms;

/** One gun definition (guns.yml). Immutable; the Registry rebuilds these on reload. */
public record GunType(
    String id,
    String name,
    String model,
    double weight,          // kg -> walk-speed penalty while held
    boolean auto,           // default fire mode: auto (hold to spray) or semi (one per click)
    boolean switchable,     // fire-mode: "semi,auto" -> right-click toggles the mode per gun item
    double fireRate,        // rounds per second
    double damage,          // at full strength (inside hitscan range), per pellet
    int magazine,           // rounds the gun holds
    String magId,           // magazine type, or "" for round-by-round (pump) guns
    String ammoId,          // round type used when magId is "" (pump/tube guns)
    boolean pumpAction,     // reload one round at a time, interruptible by firing
    double reloadSeconds,   // mag swap time, or seconds per round for pump-action
    double hitscanRange,    // instant-hit distance
    double range,           // max travel distance
    double speed,           // projectile blocks/tick after the hitscan range
    double accuracy,        // hip spread, degrees
    double aimAccuracy,     // sneaking spread, degrees
    double recoil,          // vertical kick, degrees
    double hRecoil,         // horizontal kick, +-degrees
    double falloffMin,      // damage multiplier at max range
    int pellets,
    String sound,
    float pitch,
    double[] muzzle,        // where the tracer / flash starts: right, up, forward (blocks) from the eye
    double[] flashAt,       // muzzle flash position in MODEL pixels for the baked fire frames, or null = auto
    org.bukkit.configuration.ConfigurationSection display,  // optional first/third-person display override (guns.yml display:)
    String casing,          // casing model (custom_model_data string), "" = no casings
    double[] eject,         // ejection port: right, up, forward (blocks) from the eye
    org.bukkit.configuration.ConfigurationSection arms,     // per-gun first-person arms override (guns.yml arms:)
    double dropStart,       // blocks the bullet flies dead straight before gravity starts to arch it
    double drop,            // per-tick downward velocity gain once arching (severity of the arch)
    org.bukkit.configuration.ConfigurationSection animNames, // per-gun animation-name keywords (guns.yml anim-names:)
    org.bukkit.configuration.ConfigurationSection animCfg,   // per-gun clip settings: anim.<clip>.frames, anim.max-frames
    String reloadSound,     // optional: played when a reload starts (e.g. firearms:ak_reload); "" = default
    String equipSound,      // optional: played when the gun is drawn
    String emptySound,      // optional: dry-fire click
    double equipSeconds,    // draw time: the equip clip is stretched/compressed to this and the gun can't fire meanwhile (0 = clip length / 0.5 s)
    java.util.List<String> hideGroups,  // .bbmodel group names (or patterns with *) left out of the pack: spare magazines, alternative stocks...
    java.util.List<String> skipAnimations,  // .bbmodel animation names (or patterns with *) not baked at all, e.g. [*_semi*]
    double knockback,       // push on the SHOOTER per shot, blocks per tick against the aim (added to their motion: a nudge, not a stop)
    String fireDetect,      // how a held trigger is detected: "hold" (the barrier-free mining-stream trigger, the default; "barrier" = the same) or "rhythm" (tap cadence only)
    double shake,           // camera shake per shot: random extra yaw/pitch jitter in degrees over the recoil ticks, returning to centre
    org.bukkit.configuration.ConfigurationSection aimPose,  // guns.yml aim-pose: the fixed aim-state transform A of the display rig (offset/rotation/scale in view space)
    org.bukkit.configuration.ConfigurationSection sway,     // guns.yml sway: per-gun sway / sprint carry / aim-transition overrides (ComposableWeaponAnimator); null = config.yml sway:
    String kind,            // 0.38: "gun" (default) or "flashlight" (left-click switches the light; no shots, no magazine)
    org.bukkit.configuration.ConfigurationSection light     // 0.38: guns.yml light: per-flashlight beam settings (level, range, smoothing-ticks ...); null = config.yml flashlight:
) {
    public boolean isFlashlight() { return "flashlight".equalsIgnoreCase(kind); }
    /** 0.41: a shield (shields.yml) seen as the rig model it is drawn as: never fires, its "aim" is the raise. */
    public boolean isShield() { return "shield".equalsIgnoreCase(kind); }
    public boolean rhythm() { return "rhythm".equalsIgnoreCase(fireDetect); }
    public long shotIntervalMs() { return fireRate <= 0 ? 1000 : Math.round(1000.0 / fireRate); }
    public boolean usesMag() { return magId != null && !magId.isEmpty() && !magId.equalsIgnoreCase("none"); }
}
