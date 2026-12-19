package fi.alavesa.firearms;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The hierarchical additive transform compositor of the display rig. Nothing here switches between states: every tick
 * each layer is weighted by its own smoothed weight and the layers are multiplied, so aiming, crouching, sprinting,
 * walking, turning the camera and a playing clip all act at the same time and blend into each other without a snap.
 * <pre>
 *   view = stabiliser * T(pivot + offset) * R(q) * T(-pivot) * hand(aimT) * part(keyframe)
 *          \_______/   \_________________________________/   \________/   \____________/
 *          counter       the layers about the hand point      hip <-> aim  the bone's own
 *          view-bob      q = sprint * stance * cameraLead * loco (eased)      clip matrix
 * </pre>
 * {@code hand(aimT)} is {@link DisplayRig}'s hip-to-aim chain, driven by the eased progress of this class
 * ({@link #aimT}); {@code part} comes from models/poses.bin and keeps playing (inspect, reload...) whatever the outer
 * layers do, which is why an inspect carries on while the gun glides onto the sights. The rotation layers are composed
 * in a fixed order - the sprint carry, the shield stance, the crouch cant (restored in 0.39), the idle / sights / inspect offsets (0.42, /fa anim), the camera lead, the locomotion sway (idle breathing +
 * walk / run figure-8) - each as its own quaternion, so no layer ever cancels or overwrites another; translations add.
 * Rotations are blended with slerp, translations with lerp; weights move with a cubic ease-in-out over configurable tick
 * counts (config.yml {@code sway:} and per gun {@code sway:} in guns.yml).
 * <p>
 * <b>Camera lead (0.37, {@code sway.camera-lead}).</b> The camera's angular velocity (yaw, pitch; degrees per tick,
 * smoothed, with the recoil the plugin itself sent subtracted) drives a lead rotation that points the gun a little
 * AHEAD into the turn - {@code tanh(omega * sensitivity) * max-degrees}, a soft clamp - and settles back to centre with
 * an exponential decay once the mouse stops. On the sights the vertical lead is exactly zero and the horizontal one is
 * a subtle 1-2 degrees under ordinary tracking, scaling with the yaw speed up to a bounded cap on a flick, plus a little
 * roll. A flick also charges {@link State#instability}, which decays over a few ticks and widens the spread of a shot
 * fired meanwhile ({@link #instability(Player)}, FireController).
 */
final class ComposableWeaponAnimator {
    /** Per-player layer state. All weights live in [0, 1]. */
    static final class State {
        double aimProgress;            // 0 = hip, 1 = sights, linear in time; the eased value is aimT()
        double cantProgress;           // 0.39: crouch cant, linear in time (restored; roll about the view axis only, never a vertical move)
        double sprintW, walkW, runW;   // smoothed weights
        double walkPhase, breathPhase; // radians
        double speed;                  // smoothed horizontal blocks/tick
        Vector lastPos; int lastTick = -1;
        final VanillaSwaySuppressor.BobEstimator bob = new VanillaSwaySuppressor.BobEstimator();
        // camera lead (0.37)
        double lastYaw = Double.NaN, lastPitch = Double.NaN;   // the camera a tick ago
        double omegaYaw, omegaPitch;                           // smoothed angular velocity, degrees per tick (+ = right / down)
        double leadYaw, leadPitch, leadRoll;                   // the lead rotation now, degrees
        double instability;                                    // 0..1: how hard the camera was just swung
        double debtYaw, debtPitch;                             // recoil the plugin sent that the camera has not shown yet
        // 0.38: the stance layer (Shields: the gun pulled down behind a raised shield, out past its edge when leaning) -
        // {right, up, back (blocks), x, y, z (degrees)} already weighted by the caller, null = none
        double[] stance;
        double inspectProgress;        // 0.42: inspect offset layer, linear in time (eased when read)
        Inputs lastIn;                 // the inputs of the last tick(): the shield's own compose reads them
        // the composed layer
        final Vector3f offset = new Vector3f();
        final Quaternionf rotation = new Quaternionf();
        // 0.42: the SHIELD's layer: locomotion sway + camera lead only. A shield never takes the sprint carry or the crouch cant.
        final Vector3f shieldOffset = new Vector3f();
        final Quaternionf shieldRotation = new Quaternionf();
        final Matrix4f stabiliser = new Matrix4f();
        double lastDist;
    }

    /** What the rest of the plugin knows about the player this tick. {@code locomotionSway} is the player's own switch
     *  (/viewmodel bobbing off = a client with View Bobbing off): false zeroes the walk / run sway, nothing else. */
    record Inputs(boolean aiming, boolean sneaking, boolean sprinting, boolean firedRecently, boolean clipPlaying, int pingMs, boolean locomotionSway, double[] stance, double swayMult, int aimTicksAdd, boolean inspecting) {
        Inputs(boolean aiming, boolean sneaking, boolean sprinting, boolean firedRecently, boolean clipPlaying, int pingMs, boolean locomotionSway, double[] stance, double swayMult, int aimTicksAdd) { this(aiming, sneaking, sprinting, firedRecently, clipPlaying, pingMs, locomotionSway, stance, swayMult, aimTicksAdd, false); }
        Inputs(boolean aiming, boolean sneaking, boolean sprinting, boolean firedRecently, boolean clipPlaying, int pingMs) { this(aiming, sneaking, sprinting, firedRecently, clipPlaying, pingMs, true, null, 1, 0, false); }
        Inputs(boolean aiming, boolean sneaking, boolean sprinting, boolean firedRecently, boolean clipPlaying, int pingMs, boolean locomotionSway) { this(aiming, sneaking, sprinting, firedRecently, clipPlaying, pingMs, locomotionSway, null, 1, 0, false); }
        Inputs(boolean aiming, boolean sneaking, boolean sprinting, boolean firedRecently, boolean clipPlaying, int pingMs, boolean locomotionSway, double[] stance) { this(aiming, sneaking, sprinting, firedRecently, clipPlaying, pingMs, locomotionSway, stance, 1, 0, false); }
    }

    private final FirearmsPlugin plugin;
    private final Map<UUID, State> states = new HashMap<>();

    ComposableWeaponAnimator(FirearmsPlugin plugin) { this.plugin = plugin; }

    State state(Player p) { return states.computeIfAbsent(p.getUniqueId(), k -> new State()); }
    State peek(UUID id) { return states.get(id); }
    void forget(UUID id) { states.remove(id); }
    void clearAll() { states.clear(); }

    // ------------------------------------------------------------------ config

    /** A number from the gun's own sway: section when it has it, else config.yml sway.<key>, else the default. */
    double cfg(GunType gun, String key, double def) {
        ConfigurationSection s = gun == null ? null : gun.sway();
        if (s != null && s.contains(key)) return s.getDouble(key);
        return plugin == null ? def : plugin.getConfig().getDouble("sway." + key, def);
    }
    boolean cfgBool(GunType gun, String key, boolean def) {
        ConfigurationSection s = gun == null ? null : gun.sway();
        if (s != null && s.contains(key)) return s.getBoolean(key);
        return plugin == null ? def : plugin.getConfig().getBoolean("sway." + key, def);
    }
    double[] cfg3(GunType gun, String key, double[] def) {
        ConfigurationSection s = gun == null ? null : gun.sway();
        List<Double> l = s != null && s.contains(key) ? s.getDoubleList(key) : plugin == null ? null : plugin.getConfig().getDoubleList("sway." + key);
        return l != null && l.size() == 3 ? new double[]{l.get(0), l.get(1), l.get(2)} : def;
    }

    // ------------------------------------------------------------------ the editable stance states (0.42, /fa anim)

    /** The stance states whose offset (right, up, back; blocks) and rotation (pitch, yaw, roll; degrees) are live-editable. */
    static final List<String> STATES = List.of("IDLE", "CROUCH", "RUN", "ADS", "INSPECT_OFFSET");
    /** Config key (under sway:) of a state, or null for an unknown name. */
    static String keyOf(String state) {
        if (state == null) return null;
        return switch (state.toUpperCase(java.util.Locale.ROOT).replace('-', '_')) {
            case "IDLE" -> "idle";
            case "CROUCH" -> "cant";
            case "RUN" -> "sprint";
            case "ADS" -> "ads";
            case "INSPECT_OFFSET", "INSPECT" -> "inspect";
            default -> null;
        };
    }
    /** Shipped defaults of a state key: {offset x, y, z, rotation x, y, z}. */
    static double[] defaults(String key) {
        return switch (key) {
            case "cant" -> new double[]{-0.07, 0, 0, 0, 0, 40};
            case "sprint" -> new double[]{0.08, -0.10, 0.12, 12, 28, 10};
            default -> new double[6];
        };
    }
    /** The offset a state has right now for this weapon (its own sway: section, else config.yml, else the shipped default). */
    double[] stateOffset(GunType gun, String key) { return cfg3(gun, key + ".offset", java.util.Arrays.copyOfRange(defaults(key), 0, 3)); }
    /** The rotation a state has right now. The crouch cant keeps reading its 0.39 {@code cant.degrees} as a roll when no rotation is set. */
    double[] stateRotation(GunType gun, String key) {
        double[] d = java.util.Arrays.copyOfRange(defaults(key), 3, 6);
        if (key.equals("cant")) {
            d[2] = cfg(gun, "cant.degrees", d[2]);
            ConfigurationSection own = gun == null ? null : gun.sway();
            // a gun's own cant.degrees (0.39 config) beats the global rotation; its own rotation beats both
            if (own != null && own.contains("cant.degrees") && !own.contains("cant.rotation")) return d;
        }
        return cfg3(gun, key + ".rotation", d);
    }

    /** Ticks a hip <-> sights transition takes: guns.yml aim-transition-time-ms / aim-transition-ticks (also under sway:),
     *  else config sway.aim-transition-*, else display.rig.aim-ticks. */
    int aimTicks(GunType gun) {
        ConfigurationSection s = gun == null ? null : gun.sway();
        if (s != null) {
            if (s.contains("aim-transition-time-ms")) return Math.max(1, (int) Math.round(s.getDouble("aim-transition-time-ms") / 50.0));
            if (s.contains("aim-transition-ticks")) return Math.max(1, s.getInt("aim-transition-ticks"));
        }
        if (plugin == null) return 4;
        var c = plugin.getConfig();
        if (c.contains("sway.aim-transition-time-ms")) return Math.max(1, (int) Math.round(c.getDouble("sway.aim-transition-time-ms") / 50.0));
        if (c.contains("sway.aim-transition-ticks")) return Math.max(1, c.getInt("sway.aim-transition-ticks"));
        return Math.max(1, c.getInt("display.rig.aim-ticks", 4));
    }

    boolean enabled() { return plugin == null || plugin.getConfig().getBoolean("sway.enabled", true); }
    /** shader (default: the pack's item shader cancels the client's view bobbing on the rig), server (the 0.35 estimate), off. */
    String stabilizerMode() {
        if (plugin == null) return "off";
        String m = plugin.getConfig().getString("sway.stabilizer.mode", plugin.getConfig().getBoolean("pack.viewmodel-shader", true) ? "shader" : "server");
        return m == null ? "shader" : m.trim().toLowerCase(java.util.Locale.ROOT);
    }

    // ------------------------------------------------------------------ maths

    /** Cubic ease-in-out on [0, 1]. */
    static double ease(double t) {
        t = Math.max(0, Math.min(1, t));
        return t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
    }
    private static double clamp01(double v) { return v < 0 ? 0 : v > 1 ? 1 : v; }
    /** Move a linear progress toward its target by one tick of a `ticks`-long transition. */
    static double step(double progress, double target, int ticks) {
        double d = 1.0 / Math.max(1, ticks);
        return target > progress ? Math.min(target, progress + d) : Math.max(target, progress - d);
    }
    /** Exponential smoothing factor for a time constant in ticks. */
    static double smoothing(double tauTicks) { return tauTicks <= 0 ? 1 : 1 - Math.exp(-1.0 / tauTicks); }
    /** Rotation from XYZ Euler angles in degrees: the same product Rx * Ry * Rz as {@link DisplayRig#rotXYZ} (the display
     *  rotation convention the pack generator writes with). */
    static Quaternionf quatXYZ(double[] deg) {
        return new Quaternionf().rotateX((float) Math.toRadians(deg[0])).rotateY((float) Math.toRadians(deg[1])).rotateZ((float) Math.toRadians(deg[2]));
    }
    /** An angle difference folded into [-180, 180). */
    static double wrapDegrees(double d) {
        d %= 360.0;
        if (d >= 180) d -= 360; else if (d < -180) d += 360;
        return d;
    }

    // ------------------------------------------------------------------ camera lead (pure functions, unit tested)

    /** The hip-fire lead for an angular velocity: a soft clamp, {@code tanh(omega * sensitivity) * maxDegrees}, signed like omega. */
    static double leadHip(double omega, double sensitivity, double maxDegrees) {
        if (maxDegrees <= 0) return 0;
        return Math.tanh(omega * sensitivity) * maxDegrees;
    }
    /** The sights lead for a yaw velocity: {@code baseDegrees} at {@code baseVelocity} degrees per tick (ordinary tracking
     *  gives 1-2 degrees), growing with the speed and saturating at {@code maxDegrees} on a flick; signed like omega. */
    static double leadAim(double omegaYaw, double baseDegrees, double baseVelocity, double maxDegrees) {
        if (maxDegrees <= 0 || baseVelocity <= 0) return 0;
        double b = Math.min(baseDegrees, maxDegrees * 0.95);
        double k = atanh(b / maxDegrees) / baseVelocity;      // so that |omega| = baseVelocity gives exactly baseDegrees
        return Math.tanh(omegaYaw * k) * maxDegrees;
    }
    private static double atanh(double x) { return 0.5 * Math.log((1 + x) / (1 - x)); }
    /** One tick of the lead toward its target: a fast exponential rise into the turn, a slower exponential settle back
     *  toward centre (critically damped - no overshoot, no oscillation). */
    static double approach(double current, double target, double riseTicks, double settleTicks) {
        boolean rising = Math.abs(target) > Math.abs(current) && Math.signum(target) == Math.signum(current) || current == 0 || Math.signum(target) != Math.signum(current) && target != 0;
        return current + (target - current) * smoothing(rising ? riseTicks : settleTicks);
    }
    /** The flick accumulator: charged by the camera speed, drained exponentially (6-12 ticks) once the camera settles. */
    static double instabilityStep(double value, double speedDegPerTick, double gain, double decayTicks) {
        double v = value * Math.exp(-1.0 / Math.max(1, decayTicks));
        v += Math.max(0, speedDegPerTick) * gain;
        return clamp01(v);
    }
    /** Consume recoil the plugin itself sent out of an observed camera delta, so a kick is not read as the player's own flick. */
    static double[] consumeDebt(double observed, double debt) {
        if (debt == 0 || observed == 0 || Math.signum(observed) != Math.signum(debt)) return new double[]{observed, debt};
        double used = Math.signum(observed) * Math.min(Math.abs(observed), Math.abs(debt));
        return new double[]{observed - used, debt - used};
    }
    /** The lead as a rotation in view space (+X right, +Y up, +Z toward the camera; the gun points along -Z): a yaw lead
     *  to the right turns the muzzle toward +X (about -Y), a pitch lead downward turns it toward -Y (about -X), the roll
     *  banks the gun into the turn about the view axis. Signs are config (camera-lead.yaw-sign / pitch-sign) in case a
     *  client shows them the other way. */
    static Quaternionf leadQuaternion(double leadYawDeg, double leadPitchDeg, double rollDeg, double yawSign, double pitchSign) {
        return new Quaternionf()
            .rotateY((float) Math.toRadians(-leadYawDeg * yawSign))
            .rotateX((float) Math.toRadians(-leadPitchDeg * pitchSign))
            .rotateZ((float) Math.toRadians(rollDeg));
    }

    /** The eased hip (0) to sights (1) progress. */
    double aimT(State st) { return ease(st.aimProgress); }
    double aimT(Player p) { State st = states.get(p.getUniqueId()); return st == null ? 0 : aimT(st); }
    /** 0.39: the eased crouch-cant weight, already faded out by aiming (the sights always win). The cant is a ROLL about the
     *  view axis plus a sideways shift - it has no vertical term, so Shift never moves the gun up or down on the screen. */
    double cantT(State st) { return ease(st.cantProgress) * (1 - aimT(st)); }
    /** How hard this player just swung the camera, 0..1 (FireController widens the spread by it). */
    double instability(Player p) { State st = states.get(p.getUniqueId()); return st == null ? 0 : st.instability; }
    /** FireController sent this much camera recoil to the player this tick: it will show up in the camera a round trip
     *  later and must not count as the player turning. */
    void recoilSent(UUID id, double yawDeg, double pitchDeg) {
        State st = states.get(id);
        if (st == null) return;
        st.debtYaw += yawDeg; st.debtPitch += pitchDeg;
    }

    // ------------------------------------------------------------------ per tick

    /** Advance every layer one tick from what the server sees of the player. */
    void tick(Player p, GunType gun, State st, Inputs in) {
        int now = plugin.getServer().getCurrentTick();
        // ---- movement estimate: the server sees positions, not the client's velocity
        Vector pos = p.getLocation().toVector();
        double dist = 0;
        if (st.lastPos != null && st.lastTick == now - 1) {
            double dx = pos.getX() - st.lastPos.getX(), dz = pos.getZ() - st.lastPos.getZ();
            dist = Math.sqrt(dx * dx + dz * dz);
            if (dist > 3) dist = 0;   // a teleport is not a step
        }
        boolean consecutive = st.lastTick == now - 1;
        st.lastPos = pos; st.lastTick = now; st.lastDist = dist;
        st.speed += (dist - st.speed) * 0.35;
        st.bob.tick(dist, p.isOnGround(), p.isSwimming(), p.isDead(), cfg(gun, "stabilizer.walk-distance-factor", 0.6), cfg(gun, "stabilizer.smoothing", 0.3));

        // ---- camera angular velocity (horizontal moves and the crouch eye drop never enter here: angles only)
        tickCamera(gun, st, in, p.getLocation().getYaw(), p.getLocation().getPitch(), consecutive);

        // ---- stance progress (time based, eased when read). 0.39: the crouch cant is back (roll only; the rig's glide handles height)
        st.cantProgress = step(st.cantProgress, in.sneaking && cfgBool(gun, "cant.enabled", true) ? 1 : 0, Math.max(1, (int) Math.round(cfg(gun, "cant.ticks", aimTicks(gun)))));
        st.aimProgress = step(st.aimProgress, in.aiming ? 1 : 0, Math.max(1, aimTicks(gun) + in.aimTicksAdd()));   // 0.38: attachments add / take ticks
        st.stance = in.stance();
        st.lastIn = in;
        st.inspectProgress = step(st.inspectProgress, in.inspecting() ? 1 : 0, Math.max(1, (int) Math.round(cfg(gun, "inspect.ticks", 6))));
        boolean carry = in.sprinting && !in.aiming && !in.firedRecently && !in.clipPlaying && cfgBool(gun, "sprint.enabled", true) && (in.stance() == null);
        st.sprintW += ((carry ? 1 : 0) - st.sprintW) * smoothing(cfg(gun, "sprint.ticks", 6) / 3.0);

        // ---- locomotion weights from the speed estimate
        double walkSpeed = Math.max(0.01, cfg(gun, "walk.speed", 0.12)), runSpeed = Math.max(walkSpeed + 0.01, cfg(gun, "run.speed", 0.24));
        double walkT = clamp01(st.speed / walkSpeed), runT = clamp01((st.speed - walkSpeed) / (runSpeed - walkSpeed));
        if (in.sprinting && st.speed > walkSpeed * 0.5) runT = Math.max(runT, 0.5);   // the server's own flag: a sprinter is running even when the position stream lags
        double k = smoothing(cfg(gun, "blend-ticks", 3));
        st.walkW += (walkT - st.walkW) * k;
        st.runW += (runT - st.runW) * k;

        // ---- phases: the walk phase is distance driven (vanilla's walkDist * pi), so it stays in step with the camera bob
        st.walkPhase += dist * cfg(gun, "walk.phase-per-block", 0.6 * Math.PI);
        if (st.walkPhase > 2 * Math.PI) st.walkPhase -= 2 * Math.PI;
        st.breathPhase += 2 * Math.PI / Math.max(8, cfg(gun, "idle.period-ticks", 64));
        if (st.breathPhase > 2 * Math.PI) st.breathPhase -= 2 * Math.PI;

        compose(gun, st, in);
    }

    /** The camera-lead layer's state from this tick's camera angles (also used by the tests with synthetic angles). */
    void tickCamera(GunType gun, State st, Inputs in, double yaw, double pitch, boolean consecutive) {
        boolean on = cfgBool(gun, "camera-lead.enabled", true);
        double dYaw = 0, dPitch = 0;
        if (consecutive && !Double.isNaN(st.lastYaw)) {
            dYaw = wrapDegrees(yaw - st.lastYaw);
            dPitch = pitch - st.lastPitch;
            if (Math.abs(dYaw) > 90 || Math.abs(dPitch) > 90) { dYaw = 0; dPitch = 0; }   // a teleport / respawn, not a flick
        }
        st.lastYaw = yaw; st.lastPitch = pitch;
        // the plugin's own recoil is a camera motion the player did not make: take it out of the observed delta first
        double[] y = consumeDebt(dYaw, st.debtYaw); dYaw = y[0]; st.debtYaw = y[1];
        double[] pch = consumeDebt(dPitch, st.debtPitch); dPitch = pch[0]; st.debtPitch = pch[1];
        double debtDecay = Math.exp(-1.0 / Math.max(1, cfg(gun, "camera-lead.recoil-debt-ticks", 20)));
        st.debtYaw *= debtDecay; st.debtPitch *= debtDecay;
        if (Math.abs(st.debtYaw) < 1e-3) st.debtYaw = 0;
        if (Math.abs(st.debtPitch) < 1e-3) st.debtPitch = 0;
        double kv = smoothing(cfg(gun, "camera-lead.velocity-ticks", 2));
        st.omegaYaw += (dYaw - st.omegaYaw) * kv;
        st.omegaPitch += (dPitch - st.omegaPitch) * kv;
        if (Math.abs(st.omegaYaw) < 1e-4) st.omegaYaw = 0;
        if (Math.abs(st.omegaPitch) < 1e-4) st.omegaPitch = 0;
        // the flick accumulator feeds the shot's spread (FireController), on or off the sights
        st.instability = instabilityStep(st.instability, Math.hypot(dYaw, dPitch), cfg(gun, "camera-lead.instability-gain", 0.05), cfg(gun, "camera-lead.instability-decay-ticks", 8));
        if (!on || !enabled()) { st.leadYaw = st.leadPitch = st.leadRoll = 0; return; }
        double aimT = aimT(st);
        // hip: lead into the turn on both axes; sights: horizontal only, 1-2 degrees under ordinary tracking, more on a flick
        double hipYaw = leadHip(st.omegaYaw, cfg(gun, "camera-lead.hip.sensitivity", 0.09), cfg(gun, "camera-lead.hip.max-degrees", 6.0));
        double hipPitch = leadHip(st.omegaPitch, cfg(gun, "camera-lead.hip.sensitivity", 0.09), cfg(gun, "camera-lead.hip.max-degrees", 6.0) * cfg(gun, "camera-lead.hip.pitch-share", 0.7));
        double aimYaw = leadAim(st.omegaYaw, cfg(gun, "camera-lead.aim.base-degrees", 1.5), cfg(gun, "camera-lead.aim.base-velocity", 2.5), cfg(gun, "camera-lead.aim.max-degrees", 5.0));
        double targetYaw = hipYaw + (aimYaw - hipYaw) * aimT;
        double targetPitch = hipPitch * (1 - aimT);                      // exactly zero on the sights
        double rise = cfg(gun, "camera-lead.rise-ticks", 2), settle = cfg(gun, "camera-lead.settle-ticks", 5);
        st.leadYaw = approach(st.leadYaw, targetYaw, rise, settle);
        st.leadPitch = approach(st.leadPitch, targetPitch, rise, settle);
        double roll = cfg(gun, "camera-lead.hip.roll-coupling", 0.15) + (cfg(gun, "camera-lead.aim.roll-coupling", 0.3) - cfg(gun, "camera-lead.hip.roll-coupling", 0.15)) * aimT;
        st.leadRoll = st.leadYaw * roll;
        if (Math.abs(st.leadYaw) < 1e-4) st.leadYaw = 0;
        if (Math.abs(st.leadPitch) < 1e-4) st.leadPitch = 0;
        if (Math.abs(st.leadRoll) < 1e-4) st.leadRoll = 0;
    }

    /** Idle breathing + walk / run figure-8 into `off` / `q` (shared by the gun's and the shield's layer). */
    private void locomotion(GunType gun, State st, Inputs in, double swayScale, Vector3f off, Quaternionf qLoco) {
        double loco = Math.min(1, st.walkW + st.runW);
        // a player whose client has View Bobbing off (they told us: /viewmodel bobbing off) gets no locomotion sway at all
        double locoOn = in.locomotionSway() ? 1.0 : 0.0;
        // idle breathing (slow pitch / vertical drift, fading out as the player starts to move) +
        // walking / running (a figure-8: x = A cos t, y = B sin 2t, roll on the lateral and pitch on the vertical beat)
        double idleA = (1 - loco) * swayScale * cfg(gun, "idle.scale", 1.0);
        if (idleA > 1e-4) {
            double[] ia = cfg3(gun, "idle.amplitude", new double[]{0.0015, 0.004, 0.0});
            off.add((float) (ia[0] * Math.sin(st.breathPhase * 0.5) * idleA), (float) (ia[1] * Math.sin(st.breathPhase) * idleA), (float) (ia[2] * Math.sin(st.breathPhase) * idleA));
            qLoco.rotateX((float) Math.toRadians(cfg(gun, "idle.pitch", 0.35) * Math.sin(st.breathPhase + 0.6) * idleA));
            qLoco.rotateZ((float) Math.toRadians(cfg(gun, "idle.roll", 0.15) * Math.sin(st.breathPhase * 0.5) * idleA));
        }
        double wA = st.walkW * (1 - st.runW) * swayScale * locoOn * cfg(gun, "walk.scale", 1.0), rA = st.runW * swayScale * locoOn * cfg(gun, "run.scale", 1.0);
        if (wA + rA > 1e-4) {
            double[] wa = cfg3(gun, "walk.amplitude", new double[]{0.012, 0.008, 0.0}), ra = cfg3(gun, "run.amplitude", new double[]{0.024, 0.016, 0.006});
            double c = Math.cos(st.walkPhase), s1 = Math.sin(st.walkPhase), s2 = Math.sin(2 * st.walkPhase);
            off.add((float) ((wa[0] * wA + ra[0] * rA) * c), (float) ((wa[1] * wA + ra[1] * rA) * s2), (float) ((wa[2] * wA + ra[2] * rA) * s2));
            qLoco.rotateZ((float) Math.toRadians((cfg(gun, "walk.roll", 1.2) * wA + cfg(gun, "run.roll", 2.5) * rA) * s1));
            qLoco.rotateX((float) Math.toRadians((cfg(gun, "walk.pitch", 0.8) * wA + cfg(gun, "run.pitch", 1.6) * rA) * s2));
        }
    }

    private Quaternionf leadLayer(GunType gun, State st, double ads) {
        return ads <= 1e-6 ? new Quaternionf() : leadQuaternion(st.leadYaw * ads, st.leadPitch * ads, st.leadRoll * ads, cfg(gun, "camera-lead.yaw-sign", 1), cfg(gun, "camera-lead.pitch-sign", 1));
    }

    private static void addScaled(Vector3f off, double[] v, double w) { off.add((float) (v[0] * w), (float) (v[1] * w), (float) (v[2] * w)); }
    private static Quaternionf scaledEuler(double[] deg, double w) { return quatXYZ(new double[]{deg[0] * w, deg[1] * w, deg[2] * w}); }

    /** Blend the layers into one offset + rotation (about the hand point) and the stabiliser matrix. */
    void compose(GunType gun, State st, Inputs in) {
        Vector3f off = st.offset.zero();
        Quaternionf rot = st.rotation.identity();
        if (!enabled()) { st.stabiliser.identity(); return; }
        double aimT = aimT(st), cantE = cantT(st);
        // 0.39: on the sights there is NO sway of any kind, not configurable: every sway layer (breathing, walk / run, camera
        // lead, sprint carry) is weighted by (1 - aimT) and is exactly zero at aimT = 1. Reload / inspect clips still play.
        double ads = 1 - aimT;
        double swayScale = ads * Math.max(0, in.swayMult()) * (1 - cantE * (1 - cfg(gun, "cant.sway-multiplier", 0.6)));   // 0.38: a grip / stock steadies the sway
        Quaternionf qLoco = new Quaternionf();
        locomotion(gun, st, in, swayScale, off, qLoco);
        Quaternionf qLead = leadLayer(gun, st, ads);   // zero when the mouse is still; horizontal only on the sights
        // --- stance layer (0.38): the shield stance - the gun down behind a raised shield, out past its edge on a lean.
        Quaternionf qStance = new Quaternionf();
        if (st.stance != null) {
            off.add((float) st.stance[0], (float) st.stance[1], (float) st.stance[2]);
            qStance.set(quatXYZ(new double[]{st.stance[3], st.stance[4], st.stance[5]}));
        }
        // --- CROUCH (0.39 / 0.42): the tactical side cant. cant.offset + cant.rotation (pitch, yaw, roll; falls back to a roll of
        // cant.degrees), weighted by the eased crouch progress and faded out by aiming. Shields never get this layer.
        Quaternionf qCant = new Quaternionf();
        if (cantE > 1e-4) {
            addScaled(off, stateOffset(gun, "cant"), cantE);
            qCant.set(scaledEuler(stateRotation(gun, "cant"), cantE));
        }
        // --- RUN: the sprint carry, the gun pulled in and turned across the chest / muzzle up (per gun), eased
        Quaternionf qSprint = new Quaternionf();
        double sE = ease(st.sprintW) * ads;
        if (sE > 1e-4) {
            addScaled(off, stateOffset(gun, "sprint"), sE);
            qSprint.slerp(quatXYZ(stateRotation(gun, "sprint")), (float) sE);
        }
        // --- IDLE (0.42): a static hip-pose adjustment, faded out as the gun goes onto the sights
        Quaternionf qIdle = new Quaternionf();
        if (ads > 1e-4) {
            addScaled(off, stateOffset(gun, "idle"), ads);
            qIdle.set(scaledEuler(stateRotation(gun, "idle"), ads));
        }
        // --- ADS (0.42): an extra adjustment on top of the aim-pose, weighted by the sights progress
        Quaternionf qAds = new Quaternionf();
        if (aimT > 1e-4) {
            addScaled(off, stateOffset(gun, "ads"), aimT);
            qAds.set(scaledEuler(stateRotation(gun, "ads"), aimT));
        }
        // --- INSPECT_OFFSET (0.42): held while an inspect clip plays, so the gun can be tilted into view for it
        Quaternionf qInspect = new Quaternionf();
        double iE = ease(st.inspectProgress);
        if (iE > 1e-4) {
            addScaled(off, stateOffset(gun, "inspect"), iE);
            qInspect.set(scaledEuler(stateRotation(gun, "inspect"), iE));
        }
        // the fixed composition order - independent layers, multiplied, never one instead of another
        rot.mul(qSprint).mul(qStance).mul(qCant).mul(qIdle).mul(qAds).mul(qInspect).mul(qLead).mul(qLoco);
        // the counter view-bob. Since 0.36 the pack's item shader removes the client's bobbing from the rig exactly, on the
        // client, every frame (sway.stabilizer.mode: shader) - the server-side estimate (mode: server, the 0.35 way, a ping
        // behind) remains for a server that ships the pack without the core shader.
        if ("server".equalsIgnoreCase(stabilizerMode()) && cfgBool(gun, "stabilizer.enabled", true) && st.bob.active()) {
            double lead = cfg(gun, "stabilizer.lead-ticks", -1);
            if (lead < 0) lead = 1 + Math.min(10, in.pingMs() / 50.0);
            st.stabiliser.set(st.bob.counter(lead, Math.max(0, Math.min(1.5, cfg(gun, "stabilizer.strength", 1.0)))));
        } else st.stabiliser.identity();
    }

    /**
     * 0.42: the layer of a SHIELD rig. The shield keeps the walking / running sway (breathing, the figure-8, the camera lead -
     * all of them) but takes no posture at all: no sprint carry (the sideways pull-in), no crouch cant (the side roll), and
     * none of the gun's static state offsets. Only the shield's own {@code idle.offset / idle.rotation} (if set) applies.
     */
    void composeShield(GunType shield, State st) {
        Vector3f off = st.shieldOffset.zero();
        Quaternionf rot = st.shieldRotation.identity();
        Inputs in = st.lastIn;
        if (in == null || !enabled()) return;
        double ads = 1 - aimT(st);
        Quaternionf qLoco = new Quaternionf();
        locomotion(shield, st, in, ads * Math.max(0, in.swayMult()), off, qLoco);   // no cant sway-multiplier: nothing is canted
        Quaternionf qIdle = new Quaternionf();
        if (ads > 1e-4) {
            addScaled(off, stateOffset(shield, "idle"), ads);
            qIdle.set(scaledEuler(stateRotation(shield, "idle"), ads));
        }
        rot.mul(qIdle).mul(leadLayer(shield, st, ads)).mul(qLoco);
    }

    // ------------------------------------------------------------------ outputs

    /** The composed layer in view space (+X right, +Y up, +Z toward the camera): rotation and offset about `pivot`, with
     *  the view-bob counter in front when `withStabiliser`. Identity for a player without state. */
    Matrix4f layer(State st, Vector3f pivot, boolean withStabiliser) { return layer(st, pivot, withStabiliser, false); }
    /** {@code shield}: the shield's own layer (sway + lead only, no sprint / crouch posture). */
    Matrix4f layer(State st, Vector3f pivot, boolean withStabiliser, boolean shield) {
        Matrix4f m = new Matrix4f();
        if (st == null) return m;
        Vector3f o = shield ? st.shieldOffset : st.offset;
        m.translate(pivot.x + o.x, pivot.y + o.y, pivot.z + o.z).rotate(shield ? st.shieldRotation : st.rotation).translate(-pivot.x, -pivot.y, -pivot.z);
        return withStabiliser ? new Matrix4f(st.stabiliser).mul(m) : m;
    }

    /** A view-space point (right, up, back) carried through the sway + stance + lead + sprint layers (not the stabiliser: it
     *  cancels the camera's motion, which the world around the point undergoes too). The muzzle for tracers and flashes. */
    Vector3f carry(State st, Vector3f pivot, Vector3f viewPoint) {
        if (st == null) return new Vector3f(viewPoint);
        return layer(st, pivot, false).transformPosition(new Vector3f(viewPoint));
    }
    /** A view-space direction carried through the same layers (rotation only). */
    Vector3f carryDirection(State st, Vector3f viewDir) {
        if (st == null) return new Vector3f(viewDir);
        return st.rotation.transform(new Vector3f(viewDir));
    }

    /** Is every layer at rest (nothing worth a send)? */
    boolean resting(State st) {
        return st.offset.lengthSquared() < 1e-10 && Math.abs(st.rotation.w) > 0.9999999
            && st.shieldOffset.lengthSquared() < 1e-10 && Math.abs(st.shieldRotation.w) > 0.9999999 && st.stabiliser.equals(new Matrix4f(), 1e-7f);
    }
}
