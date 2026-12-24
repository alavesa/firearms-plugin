package fi.alavesa.firearms;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.DataInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The first-person gun as a rig of client-side item_display entities, one per part, riding the player and
 * billboarded to the camera, so the client places them in front of the eyes itself every frame and blends each
 * pose change over a tick: the animation is as smooth as the client's frame rate, and the pack carries only the
 * part geometry (no frames). Poses come from models/poses.bin, written by /firearms pack for guns in display mode.
 * <p>
 * Maths (verified in the 26.3 client): a CENTER-billboarded display's local frame is the camera frame (+Z
 * forward, +X left, +Y up); the item display renderer then turns the item 180 degrees about Y and draws the
 * item model centred. Vanilla draws a first-person item at view-space (0.56, -0.52, -0.72) after the item's own
 * firstperson_righthand transform, with the model centred at (8,8,8). The rig reproduces exactly that chain.
 * <p>
 * Since 0.34 the parts ride a client-side spacer ({@link NmsDisplay#createSpacer}) that puts their origin exactly
 * at the eye, in every pose. Before, they rode the player's passenger point 0.18 above the eye (0.23 sneaking) and
 * the server corrected for it whenever the pitch changed - one round trip late, which was the gun swaying when
 * looking up and down and dipping when crouching. Now nothing depends on the pitch: the server sends a pose only
 * when the pose changes, and a new spacer height only when the player's own pose (standing, sneaking, swimming)
 * changes.
 */
final class DisplayRig {
    static final class ModelPoses {
        String[] partCmd; int[] partVariant; double[] partK; double[][] partPivot;
        double[] fpRotation, fpTranslation, fpScale;
        float[][] rest;
        final Map<String, List<float[][]>> clips = new LinkedHashMap<>();
        final java.util.Set<String> looping = new java.util.HashSet<>();   // clips Blockbench loops
        boolean staticFromIdle;                            // the model has no static animation; its idle stands in for one
        final List<Loc> locators = new ArrayList<>();      // 0.37: barrel / shell_eject points of the .bbmodel (poses.bin FPOSES2)
        Loc locator(WeaponBallisticsOriginSolver.Role role) { for (Loc l : locators) if (l.role == role) return l; return null; }
    }
    /** A locator in the frame of the rig part that carries it: position q and forward f in part space (gun px), part -1 = static;
     *  r (0.38, FPOSES3) = the locator's rotation in part space as a row-major 3x3 - the frame an attachment snaps onto. */
    record Loc(String name, WeaponBallisticsOriginSolver.Role role, int part, double[] q, double[] f, double[] r) {
        Loc(String name, WeaponBallisticsOriginSolver.Role role, int part, double[] q, double[] f) { this(name, role, part, q, f, new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1}); }
    }
    /** 0.38: an attachment riding the rig - its part, the model, the part-space placement of the model's centre. */
    private static final class Mount {
        WeaponBallisticsOriginSolver.Role slot; String model; NmsDisplay.Part part; Loc at; double[][] snapInv; double[][] lastSent;
        double[] barrelQ, barrelF;   // the attachment's own barrel tip in the carrying part's space, or null
    }
    private static final class Active {
        String model; ModelPoses poses; GunType gun;
        List<NmsDisplay.Part> parts = new ArrayList<>();   // index = part index, null = not shown for this player (other hand variant)
        float[][] current;                                 // the pose being shown
        double[][][] lastSent;                             // per part: last transform sent (null = hidden)
        // 0.41: a part that is hidden (a flash off its frames, a bullet the reload scales in, the beam of a lamp that is off) is
        // sent at scale 0 WHERE IT LAST WAS, and every change of visibility goes out with interpolation 0. Before, hidden meant
        // "scale 0 at the rig's origin" (the camera) blended over the tick: a part appearing lerped from the eye to its place -
        // the muzzle flash that flew across the screen as a cube, the cartridge that shot out of the barrel on a reload.
        double[][][] lastShown; boolean[] visible;
        // 0.42: the muzzle flash is a child of the live BARREL locator while it is on screen: per flash part, the flash's rotation
        // relative to the barrel's part and its pivot's offset in that part's frame, taken from the first flash frame of a shot
        double[][][] flashRef; double[] flashScale0;
        // 0.45: the model animation on the bones. NEVER null: "static" (the holding pose of the .bbmodel) from the moment the gun is
        // drawn, a one-shot (fire, reload, inspect, equip ...) while it runs, and "static" again the tick it ends. Walking,
        // running, crouching and aiming live in the animator's layers in front of it and have no way to touch it.
        String activeModelAnimation = BBModelAnimations.STATIC; int staticSince;
        boolean holding() { return BBModelAnimations.STATIC.equals(activeModelAnimation); }
        /** Back to the holding pose, whatever was playing. */
        void hold() { activeModelAnimation = BBModelAnimations.STATIC; then = null; loop = false; frame = -1; }
        int frame = -1; double stretch = 1; int startTick; Runnable then;
        boolean aiming, spawned;
        double aimT;                                       // 0 = the hip pose H shown, 1 = the aim pose A; stepped by the server between them
        double lastPitch = 1e9; boolean lastSneak;
        NmsDisplay.Part spacer;                            // between the player and the parts: puts the rig origin at the eye
        float spacerHeight;                                // eye height - passenger point, sent last
        boolean swayShown;                                 // the animator's layers were away from rest at the last send
        int lastSendTick = -1000;
        // 0.37: the client's camera glides to a new eye height (crouch, stand up: half the way per tick, Camera.tick) while
        // the rig's origin jumps with the pose. camEye mirrors that glide; glide = camera - pose eye, compensated per tick.
        double camEye = Double.NaN, glide; boolean glideShown;
        double lastEye = Double.NaN;                       // 0.38: the pose's eye height last tick - a change starts the glide, pre-advanced by the ping
        double flashRoll;                                  // 0.37: the muzzle flash's random roll about the barrel for this shot (radians)
        // 0.38: the watchdog. The 26.3 client repositions a passenger only while that passenger is in its ticking-entity
        // list (ClientLevel.tickPassenger: `passenger instanceof Player || tickingEntities.contains(passenger)`); a part
        // whose last chunk section stopped ticking (a teleport, a respawn, a chunk the client dropped) is never moved
        // again and hangs in the air where the player was. The rig is therefore re-mounted and, when idle, re-spawned.
        int lastRemount = -1000, lastRespawn = -1000; boolean remountAsked, respawnAsked;
        boolean flashHidden;                               // 0.40: a suppressor (flash: false) is mounted - the model's muzzle flash parts (3 / 4) stay hidden
        boolean lampOn;                                    // 0.38: flashlight on - the beam parts (variant 5) shown, the lens parts (6) full bright
        boolean loop;                                      // 0.38: the playing clip is a locomotion loop (walk / run / idle) the rig started itself
        final List<Mount> mounts = new ArrayList<>(); String mountStamp = "";     // 0.38: the attachments on the gun
        // 0.41: a shield is a rig of its own - in the OFF hand next to a gun (a second Active with its own spacer) or alone in
        // the main hand. Its hand points come from shields.yml, its "aim" progress is the raise, and Shields hands it an
        // extra view-space layer (the lowered / lean pose) applied about the hand point.
        boolean off; double[] hipHand, aimHand; boolean playerOffset = true, zoom = true; double[][] extra;
    }

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final Map<String, ModelPoses> models = new HashMap<>();
    private final Map<UUID, Active> active = new HashMap<>();

    DisplayRig(FirearmsPlugin plugin, Registry registry) { this.plugin = plugin; this.registry = registry; }

    /** Read models/poses.bin (after /firearms pack and on enable). */
    void load() {
        Map<String, ModelPoses> read = new HashMap<>();
        File f = new File(new File(plugin.getDataFolder(), "models"), "poses.bin");
        if (!f.isFile()) { models.clear(); return; }
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(f), 1 << 16))) {
            String version = in.readUTF();
            if (!version.equals("FPOSES1") && !version.equals("FPOSES2") && !version.equals("FPOSES3") && !version.equals("FPOSES4")) throw new java.io.IOException("unknown poses.bin version " + version);
            int n = in.readInt();
            for (int m = 0; m < n; m++) {
                ModelPoses mp = new ModelPoses();
                String name = in.readUTF();
                int parts = in.readInt();
                mp.partCmd = new String[parts]; mp.partVariant = new int[parts]; mp.partK = new double[parts]; mp.partPivot = new double[parts][3];
                for (int i = 0; i < parts; i++) { mp.partCmd[i] = in.readUTF(); mp.partVariant[i] = in.readByte(); mp.partK[i] = in.readDouble(); for (int a = 0; a < 3; a++) mp.partPivot[i][a] = in.readDouble(); }
                mp.fpRotation = new double[3]; mp.fpTranslation = new double[3]; mp.fpScale = new double[3];
                for (int a = 0; a < 3; a++) mp.fpRotation[a] = in.readDouble(); for (int a = 0; a < 3; a++) mp.fpTranslation[a] = in.readDouble(); for (int a = 0; a < 3; a++) mp.fpScale[a] = in.readDouble();
                mp.rest = readFrame(in, parts);
                int clips = in.readInt();
                for (int c = 0; c < clips; c++) { String key = in.readUTF(); int flags = version.equals("FPOSES4") ? in.readByte() : 0; if ((flags & 1) != 0) mp.looping.add(key); if ((flags & 2) != 0) mp.staticFromIdle = true; int frames = in.readInt(); List<float[][]> list = new ArrayList<>(frames); for (int fr = 0; fr < frames; fr++) list.add(readFrame(in, parts)); mp.clips.put(key, list); }
                if (!version.equals("FPOSES1")) {
                    int nl = in.readInt();
                    for (int l = 0; l < nl; l++) {
                        String ln = in.readUTF(); int role = in.readByte(); int part = in.readInt();
                        double[] q = new double[3], fw = new double[3], r = {1, 0, 0, 0, 1, 0, 0, 0, 1};
                        for (int k = 0; k < 3; k++) q[k] = in.readDouble();
                        for (int k = 0; k < 3; k++) fw[k] = in.readDouble();
                        if (!version.equals("FPOSES2")) for (int k = 0; k < 9; k++) r[k] = in.readDouble();
                        WeaponBallisticsOriginSolver.Role[] roles = WeaponBallisticsOriginSolver.Role.values();
                        if (role >= 0 && role < roles.length && part < parts) mp.locators.add(new Loc(ln, roles[role], part, q, fw, r));
                    }
                }
                read.put(name, mp);
            }
            models.clear(); models.putAll(read);   // all or nothing: a damaged file never leaves half the guns without a rig
            showFailed.clear(); noPoses.clear();
            plugin.getLogger().info("Display rig: poses for " + models.keySet());
        } catch (Exception e) { plugin.getLogger().warning("Display rig: could not read models/poses.bin (" + e + ") - the poses loaded before stay in use; run /firearms pack to write it again"); }
    }
    private static float[][] readFrame(DataInputStream in, int parts) throws java.io.IOException {
        float[][] out = new float[parts][];
        for (int i = 0; i < parts; i++) if (in.readByte() != 0) { float[] m = new float[12]; for (int k = 0; k < 12; k++) m[k] = in.readFloat(); out[i] = m; }
        return out;
    }

    private static int countNull(float[][] f) { int n = 0; for (float[] x : f) if (x == null) n++; return n; }
    /** The holding pose now: the "static" clip (looped or held as Blockbench says), or the rest matrices of a model without one. */
    private static float[][] holdPose(Active a, int now) {
        List<float[][]> f = a.poses.clips.get(BBModelAnimations.STATIC);
        if (f == null || f.isEmpty()) return a.poses.rest;
        if (f.size() == 1) return f.get(0);
        int t = Math.max(0, now - a.staticSince);
        return f.get(a.poses.looping.contains(BBModelAnimations.STATIC) ? t % Math.max(1, f.size() - 1) : Math.min(t, f.size() - 1));
    }
    /** What this player's gun bones are playing ("static" at rest), null without a rig. */
    String activeModelAnimation(Player p) { Active a = active.get(p.getUniqueId()); return a == null ? null : a.activeModelAnimation; }
    /** Client-side entities of every rig on the server (for /firearms doctor). */
    int entityCount() { int n = 0; for (Map<UUID, Active> m : List.of(active, offhand)) for (Active a : m.values()) n += riders(a).size() + (a.spacer == null ? 0 : 1); return n; }
    int rigCount() { return active.size() + offhand.size(); }
    /** Rigs whose player is gone: always 0 unless something is wrong. */
    int orphanRigs() { int n = 0; for (Map<UUID, Active> m : List.of(active, offhand)) for (UUID id : m.keySet()) if (plugin.getServer().getPlayer(id) == null) n++; return n; }
    List<String> clipsOf(String model) { ModelPoses mp = models.get(model); return mp == null ? List.of() : new ArrayList<>(mp.clips.keySet()); }
    private final Map<UUID, Integer> showFailed = new HashMap<>();             // no new try before this tick (a failure is not repeated 20 times a second)
    private final java.util.Set<String> noPoses = new java.util.HashSet<>();   // models already reported as missing from poses.bin

    boolean has(String model) { return models.containsKey(model); }
    boolean showing(Player p) { return active.containsKey(p.getUniqueId()); }
    /** Parts spawned for this player's rig (0 = no rig). */
    int partCount(Player p) { Active a = active.get(p.getUniqueId()); if (a == null) return 0; int n = 0; for (NmsDisplay.Part pt : a.parts) if (pt != null) n++; return n; }
    java.util.Set<String> loadedModels() { return models.keySet(); }

    /** Build the rig for this player's gun (called when the gun is selected). */
    void show(Player p, GunType gun, ItemStack held) { show(p, gun, held, false); }
    /** 0.41: the off-hand rig (a shield next to a gun): a second Active with its own spacer, hand points from shields.yml. */
    void showOff(Player p, GunType shieldGun, ItemStack held) { show(p, shieldGun, held, true); }
    boolean showingOff(Player p) { return offhand.containsKey(p.getUniqueId()); }
    private final Map<UUID, Active> offhand = new HashMap<>();

    private void shieldHands(Active a, GunType gun, boolean off) {
        ShieldType sh = plugin.shields() == null ? null : registry.shield(gun.id());
        a.off = off; a.playerOffset = false; a.zoom = false;
        a.hipHand = sh == null ? (off ? ShieldType.DEF_LOWERED_HAND_OFF.clone() : ShieldType.DEF_LOWERED_HAND_MAIN.clone()) : sh.hand(false, off);
        a.aimHand = sh == null ? (off ? ShieldType.DEF_RAISED_HAND_OFF.clone() : ShieldType.DEF_RAISED_HAND_MAIN.clone()) : sh.hand(true, off);
    }

    private void show(Player p, GunType gun, ItemStack held, boolean off) {
        if (off) hideOff(p); else hide(p);
        ModelPoses mp = models.get(gun.model());
        if (mp == null) {
            if (noPoses.add(gun.model())) plugin.getLogger().severe("Display rig: no poses for model '" + gun.model() + "' (gun " + gun.id() + ") - it is INVISIBLE in first person until the pack is built: /firearms pack");
            return;
        }
        if (!NmsDisplay.available()) return;
        if (showFailed.getOrDefault(p.getUniqueId(), Integer.MIN_VALUE) > plugin.getServer().getCurrentTick()) return;
        if (p.getGameMode() == org.bukkit.GameMode.SPECTATOR) return;
        if (off && !gun.isShield()) return;
        Active a = new Active();
        a.model = gun.model(); a.poses = mp; a.gun = gun;
        if (gun.isShield()) shieldHands(a, gun, off);
        boolean slim = ArmSkin.slim(p);
        boolean hasSlim = false; for (int v : mp.partVariant) if (v == 2) hasSlim = true;
        float range = (float) plugin.getConfig().getDouble("display.rig.view-range", 1.0);
        try {
            ItemStack src = held.clone();
            BBModelHandSkinCompiler.bind(plugin, registry, p, src, gun);   // the holder's live profile skin on the hand parts (variants 1/2)
            for (int i = 0; i < mp.partCmd.length; i++) {
                int v = mp.partVariant[i];
                boolean show = v == 0 || v == 3 || v == 4 || (v == 1 && !(slim && hasSlim)) || (v == 2 && slim && hasSlim);
                if (!show) { a.parts.add(null); continue; }
                ItemStack stack = src.clone();
                stack.setAmount(1);
                registry.setModel(stack, mp.partCmd[i]);
                NmsDisplay.Part part = NmsDisplay.create(p, stack, range);
                // 0.37: the muzzle flash (the model's own, variant 3, or the generated cube, 4) is drawn full bright whatever
                // the room's light; every other part takes the light where it is, like a held item
                if ((v == 3 || v == 4) && plugin.getConfig().getBoolean("flash.fullbright", true)) NmsDisplay.brightness(part, 15, 15);
                a.parts.add(part);
            }
            a.staticSince = plugin.getServer().getCurrentTick();
            a.current = holdPose(a, a.staticSince);
            a.lastSent = new double[mp.partCmd.length][][];
            a.lastShown = new double[mp.partCmd.length][][]; a.visible = new boolean[mp.partCmd.length];
            a.flashRef = new double[mp.partCmd.length][][]; a.flashScale0 = new double[mp.partCmd.length];
            if (!gun.isShield()) buildMounts(p, a, held, range);   // 0.38: the attachments
            List<NmsDisplay.Part> real = new ArrayList<>(); for (NmsDisplay.Part pt : a.parts) if (pt != null) real.add(pt);
            for (Mount m : a.mounts) real.add(m.part);
            boolean staticTest = plugin.getConfig().getBoolean("display.rig.static-test", false);
            if (staticTest) {
                // DEBUG: every part parked 2 blocks ahead of the eyes, identity transform, not riding - "do the entities show at all?"
                var eye = p.getEyeLocation(); var at = eye.clone().add(eye.getDirection().multiply(2));
                for (NmsDisplay.Part pt : real) { NmsDisplay.moveTo(pt, at.getX(), at.getY(), at.getZ()); NmsDisplay.transform(pt, identity(), 0); }
                plugin.getLogger().info("Display rig STATIC TEST for " + p.getName() + ": " + real.size() + " part(s) at " + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ());
            } else send(p, a, 0, true);
            for (NmsDisplay.Part pt : real) NmsDisplay.spawn(p, pt);
            if (!staticTest) {
                if (useSpacer()) {
                    a.spacerHeight = spacerHeight(p);
                    a.spacer = NmsDisplay.createSpacer(p, a.spacerHeight);
                    NmsDisplay.spawn(p, a.spacer);
                    NmsDisplay.ride(p, List.of(a.spacer));
                    NmsDisplay.ride(p, a.spacer, real);
                } else NmsDisplay.ride(p, real);
            }
            a.spawned = true;
            a.lastRemount = a.lastRespawn = plugin.getServer().getCurrentTick();
            if (staticTest) a.lastPitch = -1e9;   // never re-sent
            (a.off ? offhand : active).put(p.getUniqueId(), a);
            if (!a.off && plugin.flashlights() != null && plugin.flashlights().on(p)) lamp(p, true);   // a rig built again (world change, respawn) keeps the lamp it had
            if (plugin.getConfig().getBoolean("display.rig.debug", false)) plugin.getLogger().info("Display rig for " + p.getName() + ": " + real.size() + " part(s), ids " + NmsDisplay.ids(real).subList(0, Math.min(5, real.size())) + "..., hidden in rest pose: " + countNull(mp.rest));
        } catch (Exception e) {
            plugin.getLogger().warning("Display rig for " + p.getName() + " failed: " + e);
            showFailed.put(p.getUniqueId(), plugin.getServer().getCurrentTick() + 100);
            (a.off ? offhand : active).remove(p.getUniqueId());
            remove(p, a);   // parts, attachments and spacer: whatever of it was sent already
        }
    }

    void hide(Player p) { remove(p, active.remove(p.getUniqueId())); }
    void hideOff(Player p) { remove(p, offhand.remove(p.getUniqueId())); }
    private void remove(Player p, Active a) {
        if (a == null) return;
        try { List<NmsDisplay.Part> real = new ArrayList<>(); for (NmsDisplay.Part pt : a.parts) if (pt != null) real.add(pt); if (a.spacer != null) real.add(a.spacer); for (Mount m : a.mounts) real.add(m.part); NmsDisplay.remove(p, real); }
        catch (Exception ex) { plugin.getLogger().warning("Display rig of " + p.getName() + " could not be removed: " + ex); }
    }
    void forget(UUID id) { showFailed.remove(id); active.remove(id); offhand.remove(id); }

    /**
     * 0.38: the attachments of the gun item as rig parts. For each mounted attachment whose slot the weapon model has a
     * mount locator for ({@code Loc} with a MOUNT_* role, carried by rig part i with its position q and frame R in part
     * space): the attachment model's snap frame S = [R_s | P_s] (anim-index attach, from the attachment .bbmodel's `attach`
     * locator; (8,8,8) and identity without one) is laid onto the mount frame, so the attachment model's pixels map into
     * part space by  T = [R | q] · S^-1 . Its own barrel tip, if it has one, is carried into part space the same way and
     * replaces the weapon's barrel while mounted ({@link #locator}).
     */
    private void buildMounts(Player p, Active a, ItemStack held, float range) throws Exception {
        a.mounts.clear();
        a.mountStamp = registry.mountStamp(held);
        a.flashHidden = !registry.loadout(held).flash();
        if (!plugin.getConfig().getBoolean("attachments.enabled", true)) return;
        for (var e : registry.mounted(held).entrySet()) {
            Loc at = a.poses.locator(e.getKey());
            if (at == null) continue;   // the weapon model has no such mount: the attachment works (stats) but is not drawn
            AttachmentType type = e.getValue();
            Mount m = new Mount();
            m.slot = e.getKey(); m.model = type.model(); m.at = at;
            double[] snap = registry.attachSnap(type.model());
            double[][] S = snap == null ? translate(8, 8, 8) : new double[][]{{snap[3], snap[4], snap[5], snap[0]}, {snap[6], snap[7], snap[8], snap[1]}, {snap[9], snap[10], snap[11], snap[2]}, {0, 0, 0, 1}};
            m.snapInv = invertAffine(S);
            double[] tip = registry.attachBarrel(type.model());
            if (tip != null && (e.getKey() == WeaponBallisticsOriginSolver.Role.MOUNT_BARREL || e.getKey() == WeaponBallisticsOriginSolver.Role.MOUNT_SIDE)) {   // 0.40: a rail light's beam_origin rides the same way
                double[][] T = mul(frame(at), m.snapInv);
                m.barrelQ = apply(T, tip);
                m.barrelF = normalise(linear(T, new double[]{0, 0, -1}));
            }
            m.part = NmsDisplay.create(p, registry.modelItem(type.model() + "__rig"), range);
            var eye = p.getEyeLocation();
            NmsDisplay.moveTo(m.part, eye.getX(), eye.getY(), eye.getZ());
            a.mounts.add(m);
        }
    }
    /** [R | q] of a locator in its part's space. */
    private static double[][] frame(Loc l) {
        double[] r = l.r();
        return new double[][]{{r[0], r[1], r[2], l.q()[0]}, {r[3], r[4], r[5], l.q()[1]}, {r[6], r[7], r[8], l.q()[2]}, {0, 0, 0, 1}};
    }
    /** Blockbench's bone rotation order (Z, then Y, then X) in degrees. */
    static double[][] rotZYXdeg(double xd, double yd, double zd) {
        double x = Math.toRadians(xd), y = Math.toRadians(yd), z = Math.toRadians(zd);
        double[][] rx = {{1,0,0,0},{0,Math.cos(x),-Math.sin(x),0},{0,Math.sin(x),Math.cos(x),0},{0,0,0,1}};
        double[][] ry = {{Math.cos(y),0,Math.sin(y),0},{0,1,0,0},{-Math.sin(y),0,Math.cos(y),0},{0,0,0,1}};
        double[][] rz = {{Math.cos(z),-Math.sin(z),0,0},{Math.sin(z),Math.cos(z),0,0},{0,0,1,0},{0,0,0,1}};
        return mul(mul(rz, ry), rx);
    }
    /** Inverse of an affine 4x4 whose 3x3 is a rotation times a scale (as every locator frame here is). */
    static double[][] invertAffine(double[][] m) {
        double[][] r = identity();
        // general 3x3 inverse by cofactors (scale may be non-uniform)
        double a = m[0][0], b = m[0][1], c = m[0][2], d = m[1][0], e = m[1][1], f = m[1][2], g = m[2][0], h = m[2][1], i = m[2][2];
        double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        if (Math.abs(det) < 1e-12) return r;
        double[][] inv = {{(e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det}, {(f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det}, {(d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det}};
        for (int row = 0; row < 3; row++) for (int col = 0; col < 3; col++) r[row][col] = inv[row][col];
        double[] t = {m[0][3], m[1][3], m[2][3]};
        for (int row = 0; row < 3; row++) r[row][3] = -(inv[row][0] * t[0] + inv[row][1] * t[1] + inv[row][2] * t[2]);
        return r;
    }
    private static double[] normalise(double[] v) { double l = Math.sqrt(v[0]*v[0]+v[1]*v[1]+v[2]*v[2]); return l < 1e-9 ? new double[]{0, 0, -1} : new double[]{v[0]/l, v[1]/l, v[2]/l}; }

    /** Does this gun's model have a mount locator for the slot (the attachment is drawn there)? */
    boolean hasMount(GunType gun, WeaponBallisticsOriginSolver.Role slot) {
        ModelPoses mp = gun == null ? null : models.get(gun.model());
        return mp != null && slot != null && mp.locator(slot) != null;
    }

    /** The gun item's attachments changed (the menu): re-create the attachment parts of a live rig. */
    void refreshAttachments(Player p) {
        Active a = active.get(p.getUniqueId());
        if (a == null) return;
        try {
            List<NmsDisplay.Part> old = new ArrayList<>(); for (Mount m : a.mounts) old.add(m.part);
            if (!old.isEmpty()) NmsDisplay.remove(p, old);
            buildMounts(p, a, p.getInventory().getItemInMainHand(), (float) plugin.getConfig().getDouble("display.rig.view-range", 1.0));
            if (a.flashRef != null) java.util.Arrays.fill(a.flashRef, null);
            for (Mount m : a.mounts) { NmsDisplay.transform(m.part, hiddenTransform(), 0); NmsDisplay.spawn(p, m.part); }
            if (a.spacer != null) NmsDisplay.ride(p, a.spacer, riders(a));
            send(p, a, 1, true);
        } catch (Exception e) { plugin.getLogger().warning("Display rig attachments failed: " + e); }
    }

    /** Every real part riding the spacer (the gun's parts and the overlay), in riding order. */
    private static List<NmsDisplay.Part> riders(Active a) {
        List<NmsDisplay.Part> real = new ArrayList<>();
        for (NmsDisplay.Part pt : a.parts) if (pt != null) real.add(pt);
        for (Mount m : a.mounts) real.add(m.part);
        return real;
    }

    /** The client may have lost the rig (a respawn, a world change, a far teleport): drop ours, the controller shows a
     *  fresh one next tick. Remove packets for entities the client no longer has are harmless. */
    void invalidate(Player p) { hide(p); hideOff(p); }
    /** Re-send the riding packets next tick (a vehicle plugin mounted / dismounted the player: the server's own passenger
     *  packet for the player ejects everything the client had riding them, our spacer included). */
    void remount(Player p) { Active a = active.get(p.getUniqueId()); if (a != null) a.remountAsked = true; Active o = offhand.get(p.getUniqueId()); if (o != null) o.remountAsked = true; }
    /** Re-spawn the rig's entities next tick at the player's current place (a teleport: the parts' client-side chunk
     *  sections may have stopped ticking, and such a passenger is never moved again by the 26.3 client). */
    void respawnSoon(Player p) { Active a = active.get(p.getUniqueId()); if (a != null) a.respawnAsked = true; Active o = offhand.get(p.getUniqueId()); if (o != null) o.respawnAsked = true; }

    /** The flashlight: show the beam parts and light the lens parts (variants 5 / 6), or hide / unlight them. */
    void lamp(Player p, boolean on) {
        Active a = active.get(p.getUniqueId());
        if (a == null || a.lampOn == on) return;
        a.lampOn = on;
        try {
            List<Object> packets = new ArrayList<>();
            for (int i = 0; i < a.parts.size(); i++) {
                NmsDisplay.Part part = a.parts.get(i);
                if (part == null) continue;
                int v = a.poses.partVariant[i];
                if (v == 5 || v == 6) {
                    if (on) NmsDisplay.brightness(part, 15, 15); else NmsDisplay.brightnessOff(part);
                    a.lastSent[i] = null;   // the transform is re-sent on the next send (shown / hidden)
                    Object pk = NmsDisplay.updatePacket(part); if (pk != null) packets.add(pk);
                }
            }
            NmsDisplay.sendAll(p, packets);
        } catch (Exception e) { plugin.getLogger().warning("Display rig lamp update failed: " + e); }
        send(p, a, 1, true);
    }
    boolean lampOn(Player p) { Active a = active.get(p.getUniqueId()); return a != null && a.lampOn; }

    /** Re-send the two riding packets: player -> spacer, spacer -> parts. Visually free on a client that still has them. */
    private void reride(Player p, Active a) {
        if (a.spacer == null) return;
        try { NmsDisplay.ride(p, List.of(a.spacer)); NmsDisplay.ride(p, a.spacer, riders(a)); } catch (Exception e) { plugin.getLogger().warning("Display rig remount failed: " + e); }
    }

    /** Spawn the rig's entities again under their existing ids, at the player's eye, with their current transforms, and
     *  mount them: the client replaces the old entities (or creates them where it lost them). One bundle. */
    private void respawn(Player p, Active a) {
        if (a.spacer == null) return;
        try {
            var eye = p.getEyeLocation();
            List<Object> packets = new ArrayList<>();
            List<NmsDisplay.Part> real = riders(a);
            NmsDisplay.moveTo(a.spacer, eye.getX(), eye.getY(), eye.getZ());
            packets.addAll(NmsDisplay.spawnPackets(a.spacer));
            for (NmsDisplay.Part pt : real) { NmsDisplay.moveTo(pt, eye.getX(), eye.getY(), eye.getZ()); packets.addAll(NmsDisplay.spawnPackets(pt)); }
            packets.add(NmsDisplay.ridePacket(p, List.of(a.spacer)));
            packets.add(NmsDisplay.ridePacket(a.spacer, real));
            NmsDisplay.sendAll(p, packets);
            a.lastRespawn = a.lastRemount = plugin.getServer().getCurrentTick();
            if (plugin.getConfig().getBoolean("display.rig.debug", false)) plugin.getLogger().info("Display rig for " + p.getName() + " re-spawned (" + real.size() + " parts)");
        } catch (Exception e) { plugin.getLogger().warning("Display rig respawn failed: " + e); }
    }

    /** Bukkit events that break a client-side rig; registered by the plugin. */
    final class Watch implements org.bukkit.event.Listener {
        @org.bukkit.event.EventHandler public void onRespawn(org.bukkit.event.player.PlayerRespawnEvent e) { invalidate(e.getPlayer()); }
        @org.bukkit.event.EventHandler public void onWorld(org.bukkit.event.player.PlayerChangedWorldEvent e) { invalidate(e.getPlayer()); }
        @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.MONITOR, ignoreCancelled = true)
        public void onTeleport(org.bukkit.event.player.PlayerTeleportEvent e) {
            if (e.getTo() == null) return;
            if (e.getTo().getWorld() != e.getFrom().getWorld()) invalidate(e.getPlayer()); else respawnSoon(e.getPlayer());
        }
        @org.bukkit.event.EventHandler public void onMode(org.bukkit.event.player.PlayerGameModeChangeEvent e) { if (e.getNewGameMode() == org.bukkit.GameMode.SPECTATOR) { hide(e.getPlayer()); hideOff(e.getPlayer()); } }
        @org.bukkit.event.EventHandler public void onMount(org.bukkit.event.entity.EntityMountEvent e) { if (e.getEntity() instanceof Player p) remount(p); }
        @org.bukkit.event.EventHandler public void onDismount(org.bukkit.event.entity.EntityDismountEvent e) { if (e.getEntity() instanceof Player p) remount(p); }
    }
    org.bukkit.event.Listener listener() { return new Watch(); }

    /** The spacer is on unless display.rig.spacer is false (then: the pre-0.34 pitch correction). */
    private boolean useSpacer() { return plugin.getConfig().getBoolean("display.rig.spacer", true); }

    /** Eye height minus the player's passenger point (the top of the hit box), for the pose the player is in now. */
    private static float spacerHeight(Player p) { return (float) (p.getEyeHeight() - p.getHeight()); }

    /** Play a clip on the rig: one pose per tick from the file, stretched to totalTicks when > 0; `then` runs at the end. */
    void play(Player p, String clip, int totalTicks, Runnable then) { play(active.get(p.getUniqueId()), p, clip, totalTicks, then); }
    /** The same on the off-hand rig (a shield next to a gun). */
    void playOff(Player p, String clip, int totalTicks, Runnable then) { play(offhand.get(p.getUniqueId()), p, clip, totalTicks, then); }
    /** Does this rig's model have the clip? (The shield picks equip_gun / equip by it.) */
    boolean hasClip(Player p, boolean off, String clip) { Active a = (off ? offhand : active).get(p.getUniqueId()); return a != null && a.poses.clips.containsKey(clip); }
    private void play(Active a, Player p, String clip, int totalTicks, Runnable then) {
        if (a == null) { if (then != null) then.run(); return; }
        List<float[][]> frames = a.poses.clips.get(clip);
        if (frames == null || frames.isEmpty()) { if (then != null) then.run(); return; }
        a.activeModelAnimation = clip; a.loop = false; a.frame = 0; a.startTick = plugin.getServer().getCurrentTick();
        a.stretch = totalTicks > 0 ? (double) totalTicks / Math.max(1, frames.size() - 1) : 1.0;
        a.then = then;
        a.current = frames.get(0);
        // 0.37: every shot turns the flash by a random angle about the barrel, so no two flashes look alike
        if (clip.startsWith("fire") && a.flashRef != null) java.util.Arrays.fill(a.flashRef, null);   // 0.42: every shot re-reads where its flash sits against the barrel
        if (clip.startsWith("fire") && plugin.getConfig().getBoolean("flash.random-roll", true)) a.flashRoll = java.util.concurrent.ThreadLocalRandom.current().nextDouble() * Math.PI * 2;
        send(p, a, 1, true);
    }

    /** Re-send every part with the current settings (after /viewmodel). */
    void refresh(Player p) {
        Active a = active.get(p.getUniqueId());
        if (a == null) return;
        GunType fresh = registry.gunOrShield(a.gun.id());   // a reload (aim-pose edit) made new GunType objects: read the new values
        if (fresh != null) { a.gun = fresh; if (fresh.isShield()) shieldHands(a, fresh, a.off); }
        send(p, a, 2, true);
        Active o = offhand.get(p.getUniqueId());
        if (o != null) { GunType f2 = registry.gunOrShield(o.gun.id()); if (f2 != null) { o.gun = f2; shieldHands(o, f2, true); } send(p, o, 2, true); }
    }

    void stopClip(Player p) { Active a = active.get(p.getUniqueId()); if (a != null && !a.holding()) a.hold(); }

    void aim(Player p, boolean on) { Active a = active.get(p.getUniqueId()); if (a != null) a.aiming = on; }
    boolean playing(Player p) { Active a = active.get(p.getUniqueId()); return a != null && !a.holding(); }

    /** Every tick: advance clips, then send what changed (also when the pitch moved: the rig rides above the eyes). */
    void tick() {
        int now = plugin.getServer().getCurrentTick();
        for (var e : new ArrayList<>(active.entrySet())) {
            Player p = plugin.getServer().getPlayer(e.getKey());
            Active a = e.getValue();
            if (p == null || !p.isOnline()) { active.remove(e.getKey()); continue; }
            GunType heldNow = registry.rigGunOf(p.getInventory().getItemInMainHand());
            if (heldNow == null || !heldNow.id().equals(a.gun.id())) { hide(p); continue; }   // by id: a registry reload makes new GunType objects
            try { tickOne(p, a, now, true); } catch (Exception ex) { broke(p, a, ex); }
        }
        for (var e : new ArrayList<>(offhand.entrySet())) {
            Player p = plugin.getServer().getPlayer(e.getKey());
            Active a = e.getValue();
            if (p == null || !p.isOnline()) { offhand.remove(e.getKey()); continue; }
            ShieldType sh = registry.shieldOf(p.getInventory().getItemInOffHand());
            if (sh == null || !sh.id().equals(a.gun.id())) { hideOff(p); continue; }
            try { tickOne(p, a, now, !active.containsKey(e.getKey())); }   // the animator ticks once per player: the main rig does it when there is one
            catch (Exception ex) { broke(p, a, ex); }
        }
    }

    /** One player's rig failed: take it down (it is built again in 5 s) and leave everybody else's alone. */
    private void broke(Player p, Active a, Exception ex) {
        plugin.getLogger().log(java.util.logging.Level.WARNING, "Display rig of " + p.getName() + " (" + a.gun.id() + ", " + a.activeModelAnimation + ") failed and is rebuilt in 5 s", ex);
        showFailed.put(p.getUniqueId(), plugin.getServer().getCurrentTick() + 100);
        if (a.off) hideOff(p); else hide(p);
    }

    private void tickOne(Player p, Active a, int now, boolean driveAnimator) {
        {
            int duration = 1;
            // H <-> A is stepped here one tick at a time (0.33): every part gets the SAME hand transform for the step, so the
            // gun moves as one body (the client blending each part on its own tore the gun apart mid-swing). Since 0.35 the
            // step comes from the animator: a cubic ease over the gun's own transition time, composed with the crouch cant,
            // the sprint carry, the walk/run sway and the view-bob counter - all at once, never one instead of another.
            ComposableWeaponAnimator.State st = animator().state(p);
            FireController fc = plugin.controller();
            double[] stance = plugin.shields() != null && !a.gun.isShield() ? plugin.shields().gunStance(p) : null;
            ItemStack heldStack = p.getInventory().getItemInMainHand();
            AttachmentType.Loadout lo = a.gun.isShield() ? AttachmentType.Loadout.NONE : registry.loadout(heldStack);
            if (driveAnimator) animator().tick(p, a.gun, st, new ComposableWeaponAnimator.Inputs(a.aiming, p.isSneaking(), p.isSprinting(),
                fc != null && fc.firedRecently(p, 10), a.activeModelAnimation.startsWith("fire"), p.getPing(),
                plugin.viewmodels() == null || plugin.viewmodels().of(p).bobbing, stance, lo.sway(), lo.aimTicks(), a.activeModelAnimation.startsWith("inspect")));
            if (a.gun.isShield()) animator().composeShield(a.gun, st);   // 0.42: the shield's own layer: sway, no sprint / crouch posture
            if (!a.gun.isShield() && !a.mountStamp.equals(registry.mountStamp(heldStack))) refreshAttachments(p);   // mounted / unmounted elsewhere than the menu
            // 0.41: a shield's "aim" is its raise (Shields), and its lowered / lean pose comes in as an extra layer
            if (a.gun.isShield() && plugin.shields() != null) { a.extra = plugin.shields().shieldLayer(p); }
            double newT = a.gun.isShield() && plugin.shields() != null ? plugin.shields().raiseT(p) : animator().aimT(st);
            boolean stepping = Math.abs(newT - a.aimT) > 1e-9;
            a.aimT = newT;
            // A model WITHOUT a holding pose of its own may animate its bones while the player moves (clips named walk / run in the
            // .bbmodel). One with a "static" never does: its walk, run, crouch and aim come from the animator alone, on top of it.
            String wantLoop = a.aiming || stepping ? null : loopClip(a, st);
            if (a.loop && !a.holding() && !a.activeModelAnimation.equals(wantLoop)) { a.hold(); a.current = blendPose(a, now); duration = 3; }
            if (a.holding() && wantLoop != null) { play(a, p, wantLoop, 0, null); a.loop = true; }
            if (!a.holding()) {
                List<float[][]> frames = a.poses.clips.get(a.activeModelAnimation);
                if (!(a.stretch > 0) || !Double.isFinite(a.stretch)) a.stretch = 1.0;
                int idx = (int) Math.floor((now - a.startTick) / a.stretch);
                if (frames == null || idx >= frames.size()) {
                    if (a.loop && frames != null) { a.frame = 0; a.startTick = now; a.current = frames.get(0); duration = 1; }   // around again
                    else {
                        Runnable then = a.then;
                        a.hold();                       // the one-shot is over: the holding pose, never the raw modelled one
                        a.current = blendPose(a, now);
                        duration = 2;
                        if (then != null) then.run();
                    }
                } else if (idx != a.frame) { a.frame = idx; a.current = frames.get(idx); duration = Math.max(1, (int) Math.round(a.stretch)); }
                else duration = 0;
            } else {
                float[][] want = blendPose(a, now);
                if (want != a.current) { a.current = want; duration = 1; }
                else duration = 0;
            }
            boolean switchAim = stepping;   // a step moves every part
            if (stepping) duration = 1;
            // 0.36: no wall shrink any more. The rig is drawn at its real size (display.rig.scale, 1.0); the pack's core
            // shader (CoreShaders.ITEM_VSH) squeezes the rig's depth into the front slice of the depth buffer, so a wall can
            // never be drawn over it, and the muzzle guard in Ballistics keeps shots honest when the barrel is in a block.
            if (a.spacer != null) {
                float h = spacerHeight(p);
                if (Math.abs(h - a.spacerHeight) > 1e-3) {
                    a.spacerHeight = h;
                    try { NmsDisplay.spacerHeight(a.spacer, h); NmsDisplay.update(p, a.spacer); } catch (Exception ex) { plugin.getLogger().warning("Display rig spacer update failed: " + ex); }
                }
            }
            // 0.37: the crouch glide. The client's camera does not jump to the new eye height when the pose changes: Camera.tick
            // moves it half the remaining way every tick (verified in the 26.3 client), while the rig's origin (the spacer,
            // the pose's eye) jumps at once. For those ~6 ticks the gun turned about a point below (crouching) or above
            // (standing up) the camera - the old pitch sway and the dip, back whenever Shift was pressed. The same glide is
            // mirrored here and the parts are shifted by it in the camera frame, so the rig stays on the camera through it.
            double eyeNow = p.getEyeHeight();
            if (Double.isNaN(a.camEye) || Math.abs(a.camEye - eyeNow) > 1.5) { a.camEye = eyeNow; a.lastEye = eyeNow; }
            if (Math.abs(eyeNow - a.lastEye) > 1e-6) {
                // 0.38: the pose changed. The CLIENT changed it half a ping ago (Player.tick runs updatePlayerPose on the
                // client too, verified in the 26.3 client) and this tick's packet lands half a ping from now, so by then the
                // client's camera has done ~ping/50 steps of its glide: start the mirror that far in, or the compensation
                // lifts the gun to where the camera WAS and it bobs back down (the 0.37 crouch bounce).
                a.camEye = glideStart(a.camEye, eyeNow, plugin.getConfig().getBoolean("display.rig.glide-ping-compensation", true) ? p.getPing() : 0);
                a.lastEye = eyeNow;
            }
            a.camEye += (eyeNow - a.camEye) * 0.5;
            a.glide = a.spacer != null && plugin.getConfig().getBoolean("display.rig.crouch-glide", true) ? a.camEye - eyeNow : 0;
            a.glide = Math.max(-0.45, Math.min(0.45, a.glide));   // 0.39: a stand <-> crouch step is 0.35; nothing may ever lift the gun further
            if (Math.abs(a.glide) < 5e-4) { a.glide = 0; a.camEye = eyeNow; }
            boolean gliding = a.glide != 0 || a.glideShown;
            a.glideShown = a.glide != 0;
            if (gliding) { duration = Math.max(1, duration); switchAim = true; }   // every part moves with the camera, blended over the tick
            // the sway layers move every tick while the player walks or breathes: send with a short blend and skip steps too
            // small to see; once they settle, one last send puts the gun back exactly at rest
            boolean swaying = !animator().resting(st);
            double tol = 1e-4;
            if (swaying || a.swayShown) {
                if (duration == 0 && !switchAim) {
                    duration = Math.max(1, Math.min(4, plugin.getConfig().getInt("sway.interpolation-ticks", 1)));
                    tol = Math.max(1e-5, plugin.getConfig().getDouble("sway.min-step", 4e-4));
                }
                a.swayShown = swaying;
            }
            send(p, a, duration, switchAim, tol);
            // 0.38: the watchdog (see Active.lastRemount)
            int remountEvery = plugin.getConfig().getInt("display.rig.remount-ticks", 0);
            if (a.remountAsked || (remountEvery > 0 && now - a.lastRemount >= remountEvery)) { a.remountAsked = false; a.lastRemount = now; reride(p, a); }
            int respawnEvery = plugin.getConfig().getInt("display.rig.respawn-seconds", 0) * 20;
            boolean idle = a.holding() && !stepping && !gliding;
            if (a.respawnAsked || (respawnEvery > 0 && idle && now - a.lastRespawn >= respawnEvery)) { a.respawnAsked = false; respawn(p, a); }
        }
    }

    /** The locomotion loop the rig should be playing now, if the model has one: run while sprinting fast, walk while moving,
     *  idle while standing still (and the model has an idle clip); null = none. */
    private String loopClip(Active a, ComposableWeaponAnimator.State st) {
        if (!plugin.getConfig().getBoolean("anim.loops", true)) return null;
        if (a.poses.clips.containsKey(BBModelAnimations.STATIC) && !a.poses.staticFromIdle) return null;   // nothing overrides the holding pose
        if (st.runW > 0.5 && a.poses.clips.containsKey("run")) return "run";
        if (st.walkW > 0.5 && a.poses.clips.containsKey("walk")) return "walk";
        if (st.walkW > 0.5 && a.poses.clips.containsKey("run")) return "run";
        if (st.speed < 0.01 && st.walkW < 0.2 && a.poses.clips.containsKey("idle")) return "idle";
        return null;
    }

    /** Send the current pose: every part whose transform changed (or all when `all`). duration 0 = only things that
     *  moved because the camera pitch changed, sent without blending. */
    private void send(Player p, Active a, int duration, boolean all) { send(p, a, duration, all, 1e-4); }
    private void send(Player p, Active a, int duration, boolean all, double tol) {
        double pitch = p.getLocation().getPitch();
        boolean sneak = p.isSneaking();
        if (a.lastPitch == -1e9) return;   // debug tests: frozen
        // with the spacer the rig turns about the eye: the pitch and the pose need no correction from here
        boolean cameraMoved = a.spacer == null && (Math.abs(pitch - a.lastPitch) > 0.5 || sneak != a.lastSneak);
        if (!all && duration == 0 && !cameraMoved) return;
        a.lastPitch = pitch; a.lastSneak = sneak;
        // with the spacer the only correction left is the crouch glide: the camera sits `glide` above the rig's origin
        double[][] offC = a.spacer != null ? (a.glide != 0 ? upInCamera(pitch, -a.glide) : new double[][]{{0}, {0}, {0}}) : eyeOffsetInCamera(pitch, sneak);
        // H = the gun's hip pose + this player's /viewmodel offset; A = the fixed aim pose for everyone (guns.yml aim-pose,
        // on top of the aim clip's end pose), with no player offset, so a customised H never moves the shared sight line
        Viewmodels.Setting vm = plugin.viewmodels() != null ? plugin.viewmodels().of(p) : new Viewmodels.Setting();
        double[] pivot = new double[3];
        double[][] hand = handChain(a, a.poses, vm, a.aimT, a.gun.aimPose(), pivot);
        // 0.41: a shield's own extra layer (its lowered / lean pose from Shields), about the hand point
        if (a.extra != null) hand = mul(mul(mul(translate(pivot[0], pivot[1], pivot[2]), a.extra), translate(-pivot[0], -pivot[1], -pivot[2])), hand);
        // the animator's layers in front: sway, the shield stance, the camera lead and the sprint carry about the hand point (no crouch
        // layer since 0.38: Shift moves nothing), the view-bob counter about the camera
        ComposableWeaponAnimator.State st = animator().peek(p.getUniqueId());
        if (st != null && animator().enabled()) hand = mul(fromJoml(animator().layer(st, new org.joml.Vector3f((float) pivot[0], (float) pivot[1], (float) pivot[2]), true, a.gun.isShield())), hand);
        List<Object> packets = new ArrayList<>();
        for (int i = 0; i < a.parts.size(); i++) {
            NmsDisplay.Part part = a.parts.get(i);
            if (part == null) continue;
            float[] m = a.current[i];
            if (a.poses.partVariant[i] == 5 && !a.lampOn) m = null;   // the flashlight's beam: only while it is on
            if (a.flashHidden && (a.poses.partVariant[i] == 3 || a.poses.partVariant[i] == 4)) m = null;   // 0.40: a suppressed shot shows no flash
            if (a.poses.partVariant[i] == 3 || a.poses.partVariant[i] == 4) {
                // 0.42: the muzzle flash exists ONLY inside the first flash.window-ticks of a "fire" clip - never while idle, walking,
                // running, inspecting, reloading or between shots - and then it hangs on the live barrel locator, in this same bundle
                m = flashLive(a) ? anchorFlash(a, i, m) : null;
            }
            double[][] tf;
            boolean shown = m != null;
            if (!shown) tf = a.lastShown[i] != null ? zeroScale(a.lastShown[i]) : hiddenTransform();
            else tf = transformFor(a.poses, i, m, hand, offC, rigScale(), (a.poses.partVariant[i] == 3 || a.poses.partVariant[i] == 4) ? a.flashRoll : 0);
            if (!finite(tf)) { if (a.lastSent[i] != null) continue; tf = hiddenTransform(); shown = false; }   // 0.39: NaN / infinity never reaches the client
            boolean toggled = a.visible[i] != shown || a.lastSent[i] == null;
            a.visible[i] = shown;
            if (shown) a.lastShown[i] = tf;
            if (!all && !toggled && same(tf, a.lastSent[i], tol)) continue;
            a.lastSent[i] = tf;
            if (all && i < 6 && plugin.getConfig().getBoolean("display.rig.debug", false))
                plugin.getLogger().info(String.format("rig part %d (%s, variant %d): %s translation [%.3f %.3f %.3f] scale [%.3f %.3f %.3f] pitch %.1f offC y %.3f z %.3f", i, a.poses.partCmd[i], a.poses.partVariant[i], m == null ? "HIDDEN" : "", tf[0][3], tf[1][3], tf[2][3],
                    Math.sqrt(tf[0][0]*tf[0][0]+tf[1][0]*tf[1][0]+tf[2][0]*tf[2][0]), Math.sqrt(tf[0][1]*tf[0][1]+tf[1][1]*tf[1][1]+tf[2][1]*tf[2][1]), Math.sqrt(tf[0][2]*tf[0][2]+tf[1][2]*tf[1][2]+tf[2][2]*tf[2][2]), pitch, offC[1][0], offC[2][0]));
            try { NmsDisplay.transform(part, tf, toggled ? 0 : cameraMoved && duration == 0 ? pitchBlend() : duration); if (!all || a.spawned) { Object pk = NmsDisplay.updatePacket(part); if (pk != null) packets.add(pk); } }
            catch (Exception e) { plugin.getLogger().warning("Display rig update failed: " + e); }
        }
        // 0.38: the attachments: the carrying part's live matrix, the mount frame, the attachment's snap frame inverted - one
        // rigid chain with the gun, in the same bundle, so an attachment can never lag or float
        for (Mount m : a.mounts) {
            float[] pm = m.at.part() >= 0 && m.at.part() < a.current.length ? a.current[m.at.part()] : null;
            if (pm == null && m.at.part() >= 0 && m.at.part() < a.poses.rest.length) pm = a.poses.rest[m.at.part()];
            double[][] tf;
            if (pm == null && m.at.part() >= 0) tf = hiddenTransform();
            else {
                double[][] M = pm == null ? identity() : new double[][]{{pm[0], pm[1], pm[2], pm[3]}, {pm[4], pm[5], pm[6], pm[7]}, {pm[8], pm[9], pm[10], pm[11]}, {0, 0, 0, 1}};
                double[][] T = mul(mul(M, frame(m.at)), m.snapInv);   // attachment px -> gun px
                tf = transformForMatrix(T, new double[]{8, 8, 8}, 1.0, hand, offC, rigScale(), 0);
            }
            if (!all && same(tf, m.lastSent, tol)) continue;
            m.lastSent = tf;
            try { NmsDisplay.transform(m.part, tf, Math.max(1, duration)); Object pk = NmsDisplay.updatePacket(m.part); if (pk != null) packets.add(pk); }
            catch (Exception e) { plugin.getLogger().warning("Display rig attachment update failed: " + e); }
        }
        // one bundle: the client applies every part's new transform in the same tick (single packets could straddle a
        // client tick and show half the gun a tick behind the other half)
        if (!packets.isEmpty()) a.lastSendTick = plugin.getServer().getCurrentTick();
        try { NmsDisplay.sendAll(p, packets); } catch (Exception e) { plugin.getLogger().warning("Display rig update failed: " + e); }
    }

    /** The holding pose, blended toward the aim clip's pose by the aim progress, per part: translation and scale linearly, rotation as a
     *  quaternion. These are the parts' poses inside the gun (small moves); the big hip-to-aim move is the shared hand. */
    private static float[][] blendPose(Active a, int now) {
        ModelPoses mp = a.poses; double t = a.aimT;
        float[][] from = holdPose(a, now);
        List<float[][]> aim = mp.clips.get("aim");
        if (aim == null || aim.isEmpty() || t <= 0) return from;
        float[][] b = aim.get(0);
        if (t >= 1) return b;
        float[][] out = new float[from.length][];
        for (int i = 0; i < out.length; i++) {
            float[] r = from[i], q = i < b.length ? b[i] : null;
            out[i] = r == null || q == null ? (t < 0.5 ? r : q) : lerpPose(r, q, (float) t);
        }
        return out;
    }
    /** Interpolate two 3x4 row-major part matrices; a mirrored and an unmirrored one cannot be blended (picked instead). */
    static float[] lerpPose(float[] a, float[] b, float t) {
        if (!Float.isFinite(t)) t = 1f;   // 0.39: a 0/0 time fraction lands on the final keyframe instead of a NaN matrix
        t = Math.max(0f, Math.min(1f, t));
        float[] sa = new float[3], sb = new float[3];
        org.joml.Quaternionf qa = rotationOf(a, sa), qb = rotationOf(b, sb);
        if (qa == null || qb == null || Math.signum(sa[0]) != Math.signum(sb[0])) return t < 0.5f ? a : b;
        org.joml.Matrix3f r = new org.joml.Matrix3f().set(qa.slerp(qb, t));
        float[] s = new float[3]; for (int k = 0; k < 3; k++) s[k] = sa[k] + (sb[k] - sa[k]) * t;
        float[] o = new float[12];
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) o[row * 4 + col] = r.get(col, row) * s[col];
            o[row * 4 + 3] = a[row * 4 + 3] + (b[row * 4 + 3] - a[row * 4 + 3]) * t;
        }
        return o;
    }
    /** Rotation of a 3x4 row-major matrix, its column scales into `scale` (x negative when mirrored); null if degenerate. */
    private static org.joml.Quaternionf rotationOf(float[] m, float[] scale) {
        org.joml.Matrix3f r = new org.joml.Matrix3f();
        for (int col = 0; col < 3; col++) {
            float x = m[col], y = m[4 + col], z = m[8 + col];
            float len = (float) Math.sqrt(x * x + y * y + z * z);
            if (len < 1e-6f) return null;
            scale[col] = len;
            r.set(col, 0, x / len); r.set(col, 1, y / len); r.set(col, 2, z / len);
        }
        if (r.determinant() < 0) { scale[0] = -scale[0]; r.set(0, 0, -r.get(0, 0)); r.set(0, 1, -r.get(0, 1)); r.set(0, 2, -r.get(0, 2)); }
        return new org.joml.Quaternionf().setFromNormalized(r);
    }

    // ---------------------------------------------------------------- the maths

    /** T(hand) T(tr/16) R(rot) S(sc) T(-0.5): the gun's own first-person transform, then vanilla's hand placement. */
    private double[][] handChain(ModelPoses mp, Viewmodels.Setting vm, double t, org.bukkit.configuration.ConfigurationSection aimPose, double[] pivotOut) { return handChain(null, mp, vm, t, aimPose, pivotOut); }
    private double[][] handChain(Active a, ModelPoses mp, Viewmodels.Setting vm, double t, org.bukkit.configuration.ConfigurationSection aimPose, double[] pivotOut) {
        // hip (t 0): vanilla's hand point (0.56 right, 0.52 down, 0.72 ahead) + the player's /viewmodel offset; aim (t 1): the
        // gun centred under the eye line (display.rig.aim-hand), on top of which the model's aim clip (if any) and the gun's
        // aim-pose adjust apply. In between every term moves by t, so all parts share one rigid transform per step.
        // 0.41: a shield rig brings its own hand points (shields.yml lowered-hand / raised-hand), no /viewmodel offset, no zoom.
        boolean aiming = t > 0;
        double u = 1 - t;
        double[] hh = a != null && a.hipHand != null ? a.hipHand : list3("display.rig.hand", new double[]{0.56, -0.52, -0.72});
        double[] ha = a != null && a.aimHand != null ? a.aimHand : list3("display.rig.aim-hand", new double[]{0.06, -0.235, -1.1});
        boolean playerOffset = a == null || a.playerOffset, zoom = a == null || a.zoom;
        double[] h = { hh[0] + (ha[0] - hh[0]) * t, hh[1] + (ha[1] - hh[1]) * t, hh[2] + (ha[2] - hh[2]) * t };
        double[] off0 = playerOffset ? list3("display.rig.offset", new double[]{0, 0, 0}) : new double[]{0, 0, 0};
        double[] extra = { off0[0] * u, off0[1] * u, off0[2] * u };
        double vx = playerOffset ? vm.x : 0, vy = playerOffset ? vm.y : 0, vz = playerOffset ? vm.z : 0;
        // Aiming zooms the client's field of view (the aim.speed-multiplier: fov x (mult + 1) / 2), and the rig is a world
        // entity, so it would be magnified with the world. Everything in the aim placement is pushed out by the inverse, so
        // the gun keeps its screen size and spot: aim-hand is given in un-zoomed view units.
        double zoomComp = zoom ? 1.0 + (2.0 / (1.0 + Math.max(0.05, plugin.getConfig().getDouble("aim.speed-multiplier", 0.35))) - 1.0) * t : 1.0;
        double[][] tm = translate((h[0] + extra[0] + u * vx / 16.0) * zoomComp, (h[1] + extra[1] + u * vy / 16.0) * zoomComp, (h[2] + extra[2] - u * vz / 16.0) * zoomComp);
        if (pivotOut != null) { pivotOut[0] = tm[0][3]; pivotOut[1] = tm[1][3]; pivotOut[2] = tm[2][3]; }   // the hand point: where the sway layers turn the gun
        if (aiming && aimPose != null) {
            // the gun's aim-state adjust (guns.yml aim-pose / `/firearms pose <gun> aim ...`): offset in sixteenths of a block
            // (right, up, forward), rotation in degrees and a scale, applied about the hand point in view space
            double[] off = vec3(aimPose, "offset", new double[]{0, 0, 0}), rot = vec3(aimPose, "rotation", new double[]{0, 0, 0});
            for (int k = 0; k < 3; k++) { off[k] *= t; rot[k] *= t; }
            double sc0 = 1.0 + (aimPose.getDouble("scale", 1.0) - 1.0) * t;
            double[] hz = { h[0] * zoomComp, h[1] * zoomComp, h[2] * zoomComp };
            double[][] adj = mul(mul(mul(translate(hz[0] + off[0] / 16.0 * zoomComp, hz[1] + off[1] / 16.0 * zoomComp, hz[2] - off[2] / 16.0 * zoomComp), rotXYZ(rot)), scale(sc0, sc0, sc0)), translate(-hz[0], -hz[1], -hz[2]));
            tm = mul(adj, tm);
        }
        double[][] tr = translate(mp.fpTranslation[0] / 16, mp.fpTranslation[1] / 16, mp.fpTranslation[2] / 16);
        // the model's first-person rotation is the hip cant (barrel pointing inward); on the sights the gun runs parallel to the view
        double[][] r = plugin.getConfig().getBoolean("display.rig.aim-straight", true) ? rotXYZ(new double[]{mp.fpRotation[0] * u, mp.fpRotation[1] * u, mp.fpRotation[2] * u}) : rotXYZ(mp.fpRotation);
        double[][] sc = scale(mp.fpScale[0], mp.fpScale[1], mp.fpScale[2]);
        return mul(mul(mul(mul(tm, tr), r), sc), translate(-0.5, -0.5, -0.5));
    }
    /** The rig's fixed uniform scale about the eye (display.rig.scale, 1.0 = the real size). Not distance based since 0.36:
     *  a wall can no longer be drawn over the gun (depth partition in the pack's item shader), so nothing needs shrinking. */
    private double rigScale() { return Math.max(0.05, Math.min(1.0, plugin.getConfig().getDouble("display.rig.scale", 1.0))); }
    /** Ticks the client blends a pitch-only correction over (0 = at once: the least lag, the most stepping). */
    private int pitchBlend() { return Math.max(0, plugin.getConfig().getInt("display.rig.pitch-blend-ticks", 0)); }

    private static double[] vec3(org.bukkit.configuration.ConfigurationSection c, String key, double[] def) {
        List<Double> l = c.getDoubleList(key);
        return l.size() == 3 ? new double[]{l.get(0), l.get(1), l.get(2)} : def;
    }
    private ComposableWeaponAnimator animator() { return plugin.animator(); }

    /** A joml matrix as the row-major double[4][4] the rest of the rig computes with. */
    static double[][] fromJoml(org.joml.Matrix4f m) {
        double[][] r = new double[4][4];
        for (int row = 0; row < 4; row++) for (int col = 0; col < 4; col++) r[row][col] = m.get(col, row);
        return r;
    }

    /** The gun's muzzle (right, up, forward from the eye, in blocks) carried by the rig's pose of the moment: the hip -> sights
     *  move, the sway, the crouch cant and the sprint carry. Unchanged for a player without a rig. */
    double[] muzzle(Player p, double[] ruf) {
        Active a = active.get(p.getUniqueId());
        if (a == null || ruf == null || ruf.length < 3) return ruf;
        double t = a.aimT;
        double[] hh = list3("display.rig.hand", new double[]{0.56, -0.52, -0.72}), ha = list3("display.rig.aim-hand", new double[]{0.06, -0.235, -1.1});
        double zoomComp = 1.0 + (2.0 / (1.0 + Math.max(0.05, plugin.getConfig().getDouble("aim.speed-multiplier", 0.35))) - 1.0) * t;
        double[] h = { (hh[0] + (ha[0] - hh[0]) * t) * zoomComp, (hh[1] + (ha[1] - hh[1]) * t) * zoomComp, (hh[2] + (ha[2] - hh[2]) * t) * zoomComp };
        // view space: +X right, +Y up, +Z toward the camera; the muzzle rides with the hand point
        org.joml.Vector3f m = new org.joml.Vector3f((float) (ruf[0] + h[0] - hh[0]), (float) (ruf[1] + h[1] - hh[1]), (float) (-ruf[2] + h[2] - hh[2]));
        org.joml.Vector3f c = animator().carry(animator().peek(p.getUniqueId()), new org.joml.Vector3f((float) h[0], (float) h[1], (float) h[2]), m);
        return new double[]{c.x, c.y, -c.z};
    }

    /**
     * A locator of the gun on screen, in view space (+X right, +Y up, +Z toward the camera, blocks from the camera):
     * {x, y, z, dx, dy, dz} - position and the locator's forward (unit) - or null when this player shows no rig, the rig's
     * model has no such locator, or nothing is loaded. The chain is the one the parts are sent with: the part's matrix of
     * the pose on screen (the frame of a playing clip, the hip / sights blend, the rest), the hand chain at this tick's
     * aim progress and this player's /viewmodel offset, the animator's layers (sway, cant, camera lead, sprint) about the
     * hand point, the rig scale. The camera glide is not in here (it is a camera offset: see {@link #cameraGlide}).
     */
    float[] locator(Player p, WeaponBallisticsOriginSolver.Role role) {
        Active a = active.get(p.getUniqueId());
        if (a == null || a.poses == null) return null;
        Loc loc = a.poses.locator(role);
        if (role == WeaponBallisticsOriginSolver.Role.BARREL) for (Mount mt : a.mounts) if (mt.barrelQ != null && mt.slot == WeaponBallisticsOriginSolver.Role.MOUNT_BARREL) loc = new Loc(mt.model + " tip", role, mt.at.part(), mt.barrelQ, mt.barrelF);   // 0.38: a suppressor's own muzzle
        if (role == WeaponBallisticsOriginSolver.Role.MOUNT_SIDE) {   // 0.40: the rail attachment's own tip (a flashlight's beam_origin), not the rail itself
            loc = null;
            for (Mount mt : a.mounts) if (mt.barrelQ != null && mt.slot == WeaponBallisticsOriginSolver.Role.MOUNT_SIDE) loc = new Loc(mt.model + " beam", role, mt.at.part(), mt.barrelQ, mt.barrelF);
        }
        if (loc == null) return null;
        float[] m = null;
        if (loc.part() >= 0) {
            if (a.current != null && loc.part() < a.current.length) m = a.current[loc.part()];
            if (m == null && loc.part() < a.poses.rest.length) m = a.poses.rest[loc.part()];
        }
        double[][] M = m == null ? identity() : new double[][]{{m[0], m[1], m[2], m[3]}, {m[4], m[5], m[6], m[7]}, {m[8], m[9], m[10], m[11]}, {0, 0, 0, 1}};
        double[] P = apply(M, loc.q());
        double[] F = linear(M, loc.f());
        Viewmodels.Setting vm = plugin.viewmodels() != null ? plugin.viewmodels().of(p) : new Viewmodels.Setting();
        double[] pivot = new double[3];
        double[][] hand = handChain(a.poses, vm, a.aimT, a.gun.aimPose(), pivot);
        double[] view = apply(hand, new double[]{P[0] / 16, P[1] / 16, P[2] / 16});
        double[] vdir = linear(hand, F);
        ComposableWeaponAnimator.State st = animator() != null ? animator().peek(p.getUniqueId()) : null;
        org.joml.Vector3f pos = new org.joml.Vector3f((float) view[0], (float) view[1], (float) view[2]);
        org.joml.Vector3f dir = new org.joml.Vector3f((float) vdir[0], (float) vdir[1], (float) vdir[2]);
        if (st != null && animator().enabled()) {
            org.joml.Vector3f pv = new org.joml.Vector3f((float) pivot[0], (float) pivot[1], (float) pivot[2]);
            pos = animator().carry(st, pv, pos);
            dir = animator().carryDirection(st, dir);
        }
        pos.mul((float) rigScale());
        if (dir.lengthSquared() < 1e-12) dir.set(0, 0, -1); else dir.normalize();
        return new float[]{pos.x, pos.y, pos.z, dir.x, dir.y, dir.z};
    }

    /** Where the camera mirror starts when the pose's eye height changes: the client's camera has already glided
     *  ping/50 steps of its "half the remaining way per tick" toward the new height by the time this tick's packet lands. */
    static double glideStart(double camEyeBefore, double eyeNow, int pingMs) {
        int k = (int) Math.max(0, Math.round(pingMs / 50.0));
        return eyeNow + (camEyeBefore - eyeNow) * Math.pow(0.5, k);
    }

    /** How far above the pose's eye the camera still is (the crouch glide the rig is compensating), blocks; 0 at rest. */
    double cameraGlide(Player p) { Active a = active.get(p.getUniqueId()); return a == null ? 0 : a.glide; }

    /** Which of this gun's locators are loaded (for /firearms rig). */
    List<String> locatorNames(Player p) {
        Active a = active.get(p.getUniqueId());
        List<String> out = new ArrayList<>();
        if (a != null) for (Loc l : a.poses.locators) out.add(l.role() + "=" + l.name() + (l.part() >= 0 ? " (part " + l.part() + ")" : " (static)"));
        if (a != null) for (Mount m : a.mounts) out.add("mounted " + m.slot.slot() + ": " + m.model + (m.barrelQ != null ? " (own barrel tip)" : ""));
        return out;
    }

    private static double[] apply(double[][] m, double[] v) {
        return new double[]{ m[0][0]*v[0]+m[0][1]*v[1]+m[0][2]*v[2]+m[0][3], m[1][0]*v[0]+m[1][1]*v[1]+m[1][2]*v[2]+m[1][3], m[2][0]*v[0]+m[2][1]*v[1]+m[2][2]*v[2]+m[2][3] };
    }
    private static double[] linear(double[][] m, double[] v) {
        return new double[]{ m[0][0]*v[0]+m[0][1]*v[1]+m[0][2]*v[2], m[1][0]*v[0]+m[1][1]*v[1]+m[1][2]*v[2], m[2][0]*v[0]+m[2][1]*v[1]+m[2][2]*v[2] };
    }

    /** The holder's skin arrived or changed: the hand parts (variants 1/2) get a fresh copy of the held gun's colours. */
    void refreshItems(Player p, ItemStack held) {
        Active a = active.get(p.getUniqueId());
        if (a == null || held == null) return;
        try {
            List<Object> packets = new ArrayList<>();
            for (int i = 0; i < a.parts.size(); i++) {
                NmsDisplay.Part part = a.parts.get(i);
                int v = a.poses.partVariant[i];
                if (part == null || (v != 1 && v != 2)) continue;
                ItemStack stack = held.clone(); stack.setAmount(1);
                registry.setModel(stack, a.poses.partCmd[i]);
                NmsDisplay.item(part, stack);
                Object pk = NmsDisplay.updatePacket(part);
                if (pk != null) packets.add(pk);
            }
            NmsDisplay.sendAll(p, packets);
        } catch (Exception e) { plugin.getLogger().warning("Display rig hand refresh failed: " + e); }
    }

    /** Re-send every rig (after an aim-pose edit). */
    void refreshAll() { for (Player p : plugin.getServer().getOnlinePlayers()) refresh(p); }

    // ------------------------------------------------------------------ the muzzle flash (0.42)

    /** Is a muzzle flash allowed on screen now: only inside the first {@code flash.window-ticks} (default 2) ticks of a shot's fire clip. */
    private boolean flashLive(Active a) {
        if (!a.activeModelAnimation.startsWith("fire")) return false;
        int window = Math.max(1, plugin.getConfig().getInt("flash.window-ticks", 2));
        return plugin.getServer().getCurrentTick() - a.startTick < window;
    }

    /** The barrel locator of the rig: the mounted BARREL attachment's own tip when it has one (withMount), else the model's. */
    private Loc barrelLoc(Active a, boolean withMount) {
        Loc loc = a.poses.locator(WeaponBallisticsOriginSolver.Role.BARREL);
        if (withMount) for (Mount mt : a.mounts) if (mt.barrelQ != null && mt.slot == WeaponBallisticsOriginSolver.Role.MOUNT_BARREL) loc = new Loc(mt.model + " tip", WeaponBallisticsOriginSolver.Role.BARREL, mt.at.part(), mt.barrelQ, mt.barrelF);
        return loc;
    }

    /** The live matrix (model px -> gun px) of a rig part: the pose on screen, else the rest pose, identity for a static (-1) locator. */
    private double[][] partMatrix(Active a, int part) {
        if (part < 0) return identity();
        float[] m = a.current != null && part < a.current.length ? a.current[part] : null;
        if (m == null && part < a.poses.rest.length) m = a.poses.rest[part];
        return m == null ? identity() : new double[][]{{m[0], m[1], m[2], m[3]}, {m[4], m[5], m[6], m[7]}, {m[8], m[9], m[10], m[11]}, {0, 0, 0, 1}};
    }

    /**
     * The flash part's matrix hung on the live barrel locator (the frame's own matrix when the model has no barrel locator, or
     * null in, null out). At the first flash frame of a shot the flash's rotation and the offset of its pivot from the model's
     * barrel locator are read in the barrel part's frame; from then on the flash is the barrel part's live rotation times that
     * relation, with its pivot at the live locator (the mounted barrel's tip when there is one) plus the offset. The recoil, a
     * sway layer, the sights blend all move the barrel's part - so the flash moves with it, in the same packet bundle, and
     * can neither lag nor stay behind where the root bone is. The flash's own pop (its scale) is kept.
     */
    private float[] anchorFlash(Active a, int i, float[] frameM) {
        if (frameM == null) return null;
        Loc eff = barrelLoc(a, true), base = barrelLoc(a, false);
        if (eff == null || base == null || a.flashRef == null) return frameM;
        double[][] Me = partMatrix(a, eff.part()), Mb = partMatrix(a, base.part());
        double[][] Lo = lin3(Me), Lf = lin3(toMatrix(frameM));
        if (a.flashRef[i] == null) {
            double[][] iLo = inv3(Lo);
            if (iLo == null) return frameM;
            double[] pv = a.poses.partPivot[i];
            double[] pwf = apply(toMatrix(frameM), pv), ab = apply(Mb, base.q());
            double[] d = mulV3(iLo, new double[]{pwf[0] - ab[0], pwf[1] - ab[1], pwf[2] - ab[2]});
            double[][] ref = new double[4][];
            double[][] rel = mul3(iLo, Lf);
            ref[0] = rel[0]; ref[1] = rel[1]; ref[2] = rel[2]; ref[3] = d;
            a.flashRef[i] = ref;
            a.flashScale0[i] = Math.cbrt(Math.abs(det3(Lf)));
        }
        double[][] ref = a.flashRef[i];
        double[][] rel = {ref[0], ref[1], ref[2]};
        double s0 = a.flashScale0[i], s1 = Math.cbrt(Math.abs(det3(Lf)));
        double pop = s0 > 1e-9 && s1 > 1e-9 ? s1 / s0 : 1.0;
        double[][] L = mul3(Lo, rel);
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) L[r][c] *= pop;
        double[] aeff = apply(Me, eff.q()), off = mulV3(Lo, ref[3]);
        double[] pw = {aeff[0] + off[0], aeff[1] + off[1], aeff[2] + off[2]};
        double[] pv = a.poses.partPivot[i];
        double[] lp = mulV3(L, pv);
        float[] out = {(float) L[0][0], (float) L[0][1], (float) L[0][2], (float) (pw[0] - lp[0]),
                       (float) L[1][0], (float) L[1][1], (float) L[1][2], (float) (pw[1] - lp[1]),
                       (float) L[2][0], (float) L[2][1], (float) L[2][2], (float) (pw[2] - lp[2])};
        for (float f : out) if (!Float.isFinite(f)) return frameM;
        return out;
    }

    private static double[][] toMatrix(float[] m) { return new double[][]{{m[0], m[1], m[2], m[3]}, {m[4], m[5], m[6], m[7]}, {m[8], m[9], m[10], m[11]}, {0, 0, 0, 1}}; }
    static double[][] lin3(double[][] m) { return new double[][]{{m[0][0], m[0][1], m[0][2]}, {m[1][0], m[1][1], m[1][2]}, {m[2][0], m[2][1], m[2][2]}}; }
    static double[][] mul3(double[][] a, double[][] b) {
        double[][] r = new double[3][3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { double s = 0; for (int k = 0; k < 3; k++) s += a[i][k] * b[k][j]; r[i][j] = s; }
        return r;
    }
    static double[] mulV3(double[][] a, double[] v) { return new double[]{a[0][0]*v[0]+a[0][1]*v[1]+a[0][2]*v[2], a[1][0]*v[0]+a[1][1]*v[1]+a[1][2]*v[2], a[2][0]*v[0]+a[2][1]*v[1]+a[2][2]*v[2]}; }
    static double det3(double[][] m) {
        return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    }
    /** The inverse of a 3x3, or null when it is (nearly) singular - a part scaled away to nothing has no frame to hang a flash on. */
    static double[][] inv3(double[][] m) {
        double d = det3(m);
        if (Math.abs(d) < 1e-12) return null;
        double[][] r = new double[3][3];
        r[0][0] = (m[1][1] * m[2][2] - m[1][2] * m[2][1]) / d; r[0][1] = (m[0][2] * m[2][1] - m[0][1] * m[2][2]) / d; r[0][2] = (m[0][1] * m[1][2] - m[0][2] * m[1][1]) / d;
        r[1][0] = (m[1][2] * m[2][0] - m[1][0] * m[2][2]) / d; r[1][1] = (m[0][0] * m[2][2] - m[0][2] * m[2][0]) / d; r[1][2] = (m[0][2] * m[1][0] - m[0][0] * m[1][2]) / d;
        r[2][0] = (m[1][0] * m[2][1] - m[1][1] * m[2][0]) / d; r[2][1] = (m[0][1] * m[2][0] - m[0][0] * m[2][1]) / d; r[2][2] = (m[0][0] * m[1][1] - m[0][1] * m[1][0]) / d;
        return r;
    }

    /** The entity transformation that puts part i where the item renderer would draw it, in the display's own frame. */
    private double[][] transformFor(ModelPoses mp, int i, float[] m, double[][] hand, double[][] offC, double rs, double roll) {
        double[][] M = {{m[0], m[1], m[2], m[3]}, {m[4], m[5], m[6], m[7]}, {m[8], m[9], m[10], m[11]}, {0, 0, 0, 1}};
        return transformForMatrix(M, mp.partPivot[i], mp.partK[i], hand, offC, rs, roll);
    }
    /** The same for any matrix M (model px -> gun px) whose item model is centred at `pv` (px) and pre-scaled by k. */
    private double[][] transformForMatrix(double[][] M, double[] pv, double k, double[][] hand, double[][] offC, double rs, double roll) {
        double[] Pw = { M[0][0]*pv[0]+M[0][1]*pv[1]+M[0][2]*pv[2]+M[0][3], M[1][0]*pv[0]+M[1][1]*pv[1]+M[1][2]*pv[2]+M[1][3], M[2][0]*pv[0]+M[2][1]*pv[1]+M[2][2]*pv[2]+M[2][3] };
        // gun(blocks) = Pw/16 + (M3/k) r, r = the item model centred at the entity origin
        double[][] g = {{M[0][0]/k, M[0][1]/k, M[0][2]/k, Pw[0]/16}, {M[1][0]/k, M[1][1]/k, M[1][2]/k, Pw[1]/16}, {M[2][0]/k, M[2][1]/k, M[2][2]/k, Pw[2]/16}, {0, 0, 0, 1}};
        // the muzzle flash's random roll: about its own pivot, around the gun's barrel axis (model -Z / +Z)
        if (roll != 0) {
            double[][] rz = {{Math.cos(roll), -Math.sin(roll), 0, 0}, {Math.sin(roll), Math.cos(roll), 0, 0}, {0, 0, 1, 0}, {0, 0, 0, 1}};
            g = mul(mul(mul(translate(Pw[0] / 16, Pw[1] / 16, Pw[2] / 16), rz), translate(-Pw[0] / 16, -Pw[1] / 16, -Pw[2] / 16)), g);
        }
        double[][] view = mul(hand, g);                     // view space: +X right, +Y up, -Z forward
        // display.rig.scale: a uniform scale about the camera leaves the picture on screen exactly the same (perspective);
        // 1.0 since 0.36 (the shader, not a shrink, keeps the gun out of walls)
        if (rs != 1.0) view = mul(scale(rs, rs, rs), view);
        // A CENTER-billboarded display's local frame IS view space (+X right, +Y up, +Z toward the camera) - measured on a
        // real 26.3 client (0.30): a translation of (0.6, -0.2, -1.0) shows up right, slightly low, one block ahead. The item
        // renderer then turns the item 180 degrees about Y before drawing it, so the item-space geometry gets that flip.
        double[][] tf = mul(view, rotY180());
        for (int a = 0; a < 3; a++) tf[a][3] -= offC[a][0];
        return tf;
    }

    private double[][] hiddenTransform() { double[][] t = identity(); t[0][0] = t[1][1] = t[2][2] = 0; return t; }
    /** The same place, nothing drawn: the 3x3 zeroed, the translation kept (a part hides and reappears where it was). */
    static double[][] zeroScale(double[][] m) {
        double[][] t = identity();
        for (int r = 0; r < 3; r++) { for (int c = 0; c < 3; c++) t[r][c] = 0; t[r][3] = m[r][3]; }
        return t;
    }

    /** Where the rig's origin (the passenger point) sits relative to the eyes, in the camera frame. */
    private double[][] eyeOffsetInCamera(double pitchDeg, boolean sneak) {
        double up = sneak ? plugin.getConfig().getDouble("display.rig.eye-offset-sneak", 0.23) : plugin.getConfig().getDouble("display.rig.eye-offset", 0.18);
        return upInCamera(pitchDeg, up);
    }
    /** A world-up distance of the rig's origin above the camera, in the camera frame (what the parts are shifted down by). */
    static double[][] upInCamera(double pitchDeg, double up) {
        // camera frame = rotationYXZ(180 - yaw, -pitch, 0) applied to (0,0,1)=forward; world up in that frame depends on pitch only
        double p = Math.toRadians(-pitchDeg);
        // rotate world (0, up, 0) into the camera frame: inverse of the X rotation by -pitch
        double y = up * Math.cos(p), z = -up * Math.sin(p);
        return new double[][]{{0}, {y}, {z}};
    }

    private static boolean finite(double[][] m) {
        for (int i = 0; i < 3; i++) for (int j = 0; j < 4; j++) if (!Double.isFinite(m[i][j])) return false;
        return true;
    }
    private static boolean same(double[][] a, double[][] b, double tol) {
        if (b == null) return false;
        for (int i = 0; i < 3; i++) for (int j = 0; j < 4; j++) if (Math.abs(a[i][j] - b[i][j]) > tol) return false;
        return true;
    }
    private double[] list3(String key, double[] def) {
        List<Double> l = plugin.getConfig().getDoubleList(key);
        return l.size() == 3 ? new double[]{l.get(0), l.get(1), l.get(2)} : def;
    }
    static double[][] identity() { return new double[][]{{1,0,0,0},{0,1,0,0},{0,0,1,0},{0,0,0,1}}; }
    static double[][] translate(double x, double y, double z) { double[][] m = identity(); m[0][3] = x; m[1][3] = y; m[2][3] = z; return m; }
    static double[][] scale(double x, double y, double z) { double[][] m = identity(); m[0][0] = x; m[1][1] = y; m[2][2] = z; return m; }
    static double[][] rotY180() { return new double[][]{{-1,0,0,0},{0,1,0,0},{0,0,-1,0},{0,0,0,1}}; }
    /** Display rotations are XYZ Euler (the client applies X, then Y, then Z). */
    static double[][] rotXYZ(double[] deg) {
        double x = Math.toRadians(deg[0]), y = Math.toRadians(deg[1]), z = Math.toRadians(deg[2]);
        double[][] rx = {{1,0,0,0},{0,Math.cos(x),-Math.sin(x),0},{0,Math.sin(x),Math.cos(x),0},{0,0,0,1}};
        double[][] ry = {{Math.cos(y),0,Math.sin(y),0},{0,1,0,0},{-Math.sin(y),0,Math.cos(y),0},{0,0,0,1}};
        double[][] rz = {{Math.cos(z),-Math.sin(z),0,0},{Math.sin(z),Math.cos(z),0,0},{0,0,1,0},{0,0,0,1}};
        return mul(mul(rx, ry), rz);   // the same product the pack generator writes display rotations with
    }
    static double[][] mul(double[][] a, double[][] b) {
        double[][] r = new double[4][4];
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) { double s = 0; for (int k = 0; k < 4; k++) s += a[i][k] * b[k][j]; r[i][j] = s; }
        return r;
    }
}
