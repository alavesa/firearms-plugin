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
        final List<Loc> locators = new ArrayList<>();      // 0.37: barrel / shell_eject points of the .bbmodel (poses.bin FPOSES2)
        Loc locator(WeaponBallisticsOriginSolver.Role role) { for (Loc l : locators) if (l.role == role) return l; return null; }
    }
    /** A locator in the frame of the rig part that carries it: position q and forward f in part space (gun px), part -1 = static. */
    record Loc(String name, WeaponBallisticsOriginSolver.Role role, int part, double[] q, double[] f) { }
    private static final class Active {
        String model; ModelPoses poses; GunType gun;
        List<NmsDisplay.Part> parts = new ArrayList<>();   // index = part index, null = not shown for this player (other hand variant)
        float[][] current;                                 // the pose being shown
        double[][][] lastSent;                             // per part: last transform sent (null = hidden)
        String clip; int frame = -1; double stretch = 1; int startTick; Runnable then;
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
        double flashRoll;                                  // 0.37: the muzzle flash's random roll about the barrel for this shot (radians)
    }

    private final FirearmsPlugin plugin;
    private final Registry registry;
    private final Map<String, ModelPoses> models = new HashMap<>();
    private final Map<UUID, Active> active = new HashMap<>();

    DisplayRig(FirearmsPlugin plugin, Registry registry) { this.plugin = plugin; this.registry = registry; }

    /** Read models/poses.bin (after /firearms pack and on enable). */
    void load() {
        models.clear();
        File f = new File(new File(plugin.getDataFolder(), "models"), "poses.bin");
        if (!f.isFile()) return;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(f), 1 << 16))) {
            String version = in.readUTF();
            if (!version.equals("FPOSES1") && !version.equals("FPOSES2")) throw new java.io.IOException("unknown poses.bin version " + version);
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
                for (int c = 0; c < clips; c++) { String key = in.readUTF(); int frames = in.readInt(); List<float[][]> list = new ArrayList<>(frames); for (int fr = 0; fr < frames; fr++) list.add(readFrame(in, parts)); mp.clips.put(key, list); }
                if (version.equals("FPOSES2")) {
                    int nl = in.readInt();
                    for (int l = 0; l < nl; l++) {
                        String ln = in.readUTF(); int role = in.readByte(); int part = in.readInt();
                        double[] q = new double[3], fw = new double[3];
                        for (int k = 0; k < 3; k++) q[k] = in.readDouble();
                        for (int k = 0; k < 3; k++) fw[k] = in.readDouble();
                        WeaponBallisticsOriginSolver.Role[] roles = WeaponBallisticsOriginSolver.Role.values();
                        if (role >= 0 && role < roles.length && part < parts) mp.locators.add(new Loc(ln, roles[role], part, q, fw));
                    }
                }
                models.put(name, mp);
            }
            plugin.getLogger().info("Display rig: poses for " + models.keySet());
        } catch (Exception e) { plugin.getLogger().warning("Display rig: could not read models/poses.bin: " + e); }
    }
    private static float[][] readFrame(DataInputStream in, int parts) throws java.io.IOException {
        float[][] out = new float[parts][];
        for (int i = 0; i < parts; i++) if (in.readByte() != 0) { float[] m = new float[12]; for (int k = 0; k < 12; k++) m[k] = in.readFloat(); out[i] = m; }
        return out;
    }

    private static int countNull(float[][] f) { int n = 0; for (float[] x : f) if (x == null) n++; return n; }
    boolean has(String model) { return models.containsKey(model); }
    boolean showing(Player p) { return active.containsKey(p.getUniqueId()); }
    /** Parts spawned for this player's rig (0 = no rig). */
    int partCount(Player p) { Active a = active.get(p.getUniqueId()); if (a == null) return 0; int n = 0; for (NmsDisplay.Part pt : a.parts) if (pt != null) n++; return n; }
    java.util.Set<String> loadedModels() { return models.keySet(); }

    /** Build the rig for this player's gun (called when the gun is selected). */
    void show(Player p, GunType gun, ItemStack held) {
        hide(p);
        ModelPoses mp = models.get(gun.model());
        if (mp == null || !NmsDisplay.available()) return;
        Active a = new Active();
        a.model = gun.model(); a.poses = mp; a.gun = gun;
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
            a.current = mp.rest;
            a.lastSent = new double[mp.partCmd.length][][];
            List<NmsDisplay.Part> real = new ArrayList<>(); for (NmsDisplay.Part pt : a.parts) if (pt != null) real.add(pt);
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
            if (staticTest) a.lastPitch = -1e9;   // never re-sent
            active.put(p.getUniqueId(), a);
            if (plugin.getConfig().getBoolean("display.rig.debug", false)) plugin.getLogger().info("Display rig for " + p.getName() + ": " + real.size() + " part(s), ids " + NmsDisplay.ids(real).subList(0, Math.min(5, real.size())) + "..., hidden in rest pose: " + countNull(mp.rest));
        } catch (Exception e) {
            plugin.getLogger().warning("Display rig for " + p.getName() + " failed: " + e);
            try { List<NmsDisplay.Part> real = new ArrayList<>(); for (NmsDisplay.Part pt : a.parts) if (pt != null) real.add(pt); NmsDisplay.remove(p, real); } catch (Exception ignored) { }
        }
    }

    void hide(Player p) {
        Active a = active.remove(p.getUniqueId());
        if (a == null) return;
        try { List<NmsDisplay.Part> real = new ArrayList<>(); for (NmsDisplay.Part pt : a.parts) if (pt != null) real.add(pt); if (a.spacer != null) real.add(a.spacer); NmsDisplay.remove(p, real); } catch (Exception ignored) { }
    }

    /** The spacer is on unless display.rig.spacer is false (then: the pre-0.34 pitch correction). */
    private boolean useSpacer() { return plugin.getConfig().getBoolean("display.rig.spacer", true); }

    /** Eye height minus the player's passenger point (the top of the hit box), for the pose the player is in now. */
    private static float spacerHeight(Player p) { return (float) (p.getEyeHeight() - p.getHeight()); }

    /** Play a clip on the rig: one pose per tick from the file, stretched to totalTicks when > 0; `then` runs at the end. */
    void play(Player p, String clip, int totalTicks, Runnable then) {
        Active a = active.get(p.getUniqueId());
        if (a == null) { if (then != null) then.run(); return; }
        List<float[][]> frames = a.poses.clips.get(clip);
        if (frames == null || frames.isEmpty()) { if (then != null) then.run(); return; }
        a.clip = clip; a.frame = 0; a.startTick = plugin.getServer().getCurrentTick();
        a.stretch = totalTicks > 0 ? (double) totalTicks / Math.max(1, frames.size() - 1) : 1.0;
        a.then = then;
        a.current = frames.get(0);
        // 0.37: every shot turns the flash by a random angle about the barrel, so no two flashes look alike
        if (clip.startsWith("fire") && plugin.getConfig().getBoolean("flash.random-roll", true)) a.flashRoll = java.util.concurrent.ThreadLocalRandom.current().nextDouble() * Math.PI * 2;
        send(p, a, 1, true);
    }

    /** Re-send every part with the current settings (after /viewmodel). */
    void refresh(Player p) {
        Active a = active.get(p.getUniqueId());
        if (a == null) return;
        GunType fresh = registry.gun(a.gun.id());   // a reload (aim-pose edit) made new GunType objects: read the new values
        if (fresh != null) a.gun = fresh;
        send(p, a, 2, true);
    }

    void stopClip(Player p) { Active a = active.get(p.getUniqueId()); if (a != null) { a.clip = null; a.then = null; } }

    void aim(Player p, boolean on) { Active a = active.get(p.getUniqueId()); if (a != null) a.aiming = on; }
    boolean playing(Player p) { Active a = active.get(p.getUniqueId()); return a != null && a.clip != null; }

    /** Every tick: advance clips, then send what changed (also when the pitch moved: the rig rides above the eyes). */
    void tick() {
        int now = plugin.getServer().getCurrentTick();
        for (var e : new ArrayList<>(active.entrySet())) {
            Player p = plugin.getServer().getPlayer(e.getKey());
            Active a = e.getValue();
            if (p == null || !p.isOnline()) { active.remove(e.getKey()); continue; }
            GunType heldNow = registry.gunOf(p.getInventory().getItemInMainHand());
            if (heldNow == null || !heldNow.id().equals(a.gun.id())) { hide(p); continue; }   // by id: a registry reload makes new GunType objects
            int duration = 1;
            // H <-> A is stepped here one tick at a time (0.33): every part gets the SAME hand transform for the step, so the
            // gun moves as one body (the client blending each part on its own tore the gun apart mid-swing). Since 0.35 the
            // step comes from the animator: a cubic ease over the gun's own transition time, composed with the crouch cant,
            // the sprint carry, the walk/run sway and the view-bob counter - all at once, never one instead of another.
            ComposableWeaponAnimator.State st = animator().state(p);
            FireController fc = plugin.controller();
            animator().tick(p, a.gun, st, new ComposableWeaponAnimator.Inputs(a.aiming, p.isSneaking(), p.isSprinting(),
                fc != null && fc.firedRecently(p, 10), a.clip != null && a.clip.startsWith("fire"), p.getPing(),
                plugin.viewmodels() == null || plugin.viewmodels().of(p).bobbing));
            double newT = animator().aimT(st);
            boolean stepping = Math.abs(newT - a.aimT) > 1e-9;
            a.aimT = newT;
            if (a.clip != null) {
                List<float[][]> frames = a.poses.clips.get(a.clip);
                int idx = (int) Math.floor((now - a.startTick) / a.stretch);
                if (idx >= frames.size()) {
                    a.clip = null; Runnable then = a.then; a.then = null;
                    a.current = blendPose(a.poses, a.aimT);
                    duration = 2;
                    if (then != null) then.run();
                } else if (idx != a.frame) { a.frame = idx; a.current = frames.get(idx); duration = Math.max(1, (int) Math.round(a.stretch)); }
                else duration = 0;
            } else if (stepping) {
                a.current = blendPose(a.poses, a.aimT);
            } else {
                float[][] want = a.aimT >= 1 && a.poses.clips.containsKey("aim") ? a.poses.clips.get("aim").get(0) : a.poses.rest;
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
            if (Double.isNaN(a.camEye) || Math.abs(a.camEye - eyeNow) > 1.5) a.camEye = eyeNow;
            a.camEye += (eyeNow - a.camEye) * 0.5;
            a.glide = a.spacer != null && plugin.getConfig().getBoolean("display.rig.crouch-glide", true) ? a.camEye - eyeNow : 0;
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
        }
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
        double[][] hand = handChain(a.poses, vm, a.aimT, a.gun.aimPose(), pivot);
        // the animator's layers in front: sway, crouch cant and sprint carry about the hand point, the view-bob counter about the camera
        ComposableWeaponAnimator.State st = animator().peek(p.getUniqueId());
        if (st != null && animator().enabled()) hand = mul(fromJoml(animator().layer(st, new org.joml.Vector3f((float) pivot[0], (float) pivot[1], (float) pivot[2]), true)), hand);
        List<Object> packets = new ArrayList<>();
        for (int i = 0; i < a.parts.size(); i++) {
            NmsDisplay.Part part = a.parts.get(i);
            if (part == null) continue;
            float[] m = a.current[i];
            double[][] tf;
            if (m == null) tf = hiddenTransform();
            else tf = transformFor(a.poses, i, m, hand, offC, rigScale(), (a.poses.partVariant[i] == 3 || a.poses.partVariant[i] == 4) ? a.flashRoll : 0);
            if (!all && same(tf, a.lastSent[i], tol)) continue;
            a.lastSent[i] = tf;
            if (all && i < 6 && plugin.getConfig().getBoolean("display.rig.debug", false))
                plugin.getLogger().info(String.format("rig part %d (%s, variant %d): %s translation [%.3f %.3f %.3f] scale [%.3f %.3f %.3f] pitch %.1f offC y %.3f z %.3f", i, a.poses.partCmd[i], a.poses.partVariant[i], m == null ? "HIDDEN" : "", tf[0][3], tf[1][3], tf[2][3],
                    Math.sqrt(tf[0][0]*tf[0][0]+tf[1][0]*tf[1][0]+tf[2][0]*tf[2][0]), Math.sqrt(tf[0][1]*tf[0][1]+tf[1][1]*tf[1][1]+tf[2][1]*tf[2][1]), Math.sqrt(tf[0][2]*tf[0][2]+tf[1][2]*tf[1][2]+tf[2][2]*tf[2][2]), pitch, offC[1][0], offC[2][0]));
            try { NmsDisplay.transform(part, tf, cameraMoved && duration == 0 ? pitchBlend() : duration); if (!all || a.spawned) { Object pk = NmsDisplay.updatePacket(part); if (pk != null) packets.add(pk); } }
            catch (Exception e) { plugin.getLogger().warning("Display rig update failed: " + e); }
        }
        // one bundle: the client applies every part's new transform in the same tick (single packets could straddle a
        // client tick and show half the gun a tick behind the other half)
        if (!packets.isEmpty()) a.lastSendTick = plugin.getServer().getCurrentTick();
        try { NmsDisplay.sendAll(p, packets); } catch (Exception e) { plugin.getLogger().warning("Display rig update failed: " + e); }
    }

    /** The rest pose blended toward the aim clip's pose by t, per part: translation and scale linearly, rotation as a
     *  quaternion. These are the parts' poses inside the gun (small moves); the big hip-to-aim move is the shared hand. */
    private static float[][] blendPose(ModelPoses mp, double t) {
        List<float[][]> aim = mp.clips.get("aim");
        if (aim == null || aim.isEmpty() || t <= 0) return mp.rest;
        float[][] b = aim.get(0);
        if (t >= 1) return b;
        float[][] out = new float[mp.rest.length][];
        for (int i = 0; i < out.length; i++) {
            float[] r = mp.rest[i], q = i < b.length ? b[i] : null;
            out[i] = r == null || q == null ? (t < 0.5 ? r : q) : lerpPose(r, q, (float) t);
        }
        return out;
    }
    /** Interpolate two 3x4 row-major part matrices; a mirrored and an unmirrored one cannot be blended (picked instead). */
    static float[] lerpPose(float[] a, float[] b, float t) {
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
    private double[][] handChain(ModelPoses mp, Viewmodels.Setting vm, double t, org.bukkit.configuration.ConfigurationSection aimPose, double[] pivotOut) {
        // hip (t 0): vanilla's hand point (0.56 right, 0.52 down, 0.72 ahead) + the player's /viewmodel offset; aim (t 1): the
        // gun centred under the eye line (display.rig.aim-hand), on top of which the model's aim clip (if any) and the gun's
        // aim-pose adjust apply. In between every term moves by t, so all parts share one rigid transform per step.
        boolean aiming = t > 0;
        double u = 1 - t;
        double[] hh = list3("display.rig.hand", new double[]{0.56, -0.52, -0.72}), ha = list3("display.rig.aim-hand", new double[]{0.06, -0.235, -1.1});
        double[] h = { hh[0] + (ha[0] - hh[0]) * t, hh[1] + (ha[1] - hh[1]) * t, hh[2] + (ha[2] - hh[2]) * t };
        double[] off0 = list3("display.rig.offset", new double[]{0, 0, 0});
        double[] extra = { off0[0] * u, off0[1] * u, off0[2] * u };
        // Aiming zooms the client's field of view (the aim.speed-multiplier: fov x (mult + 1) / 2), and the rig is a world
        // entity, so it would be magnified with the world. Everything in the aim placement is pushed out by the inverse, so
        // the gun keeps its screen size and spot: aim-hand is given in un-zoomed view units.
        double zoomComp = 1.0 + (2.0 / (1.0 + Math.max(0.05, plugin.getConfig().getDouble("aim.speed-multiplier", 0.35))) - 1.0) * t;
        double[][] tm = translate((h[0] + extra[0] + u * vm.x / 16.0) * zoomComp, (h[1] + extra[1] + u * vm.y / 16.0) * zoomComp, (h[2] + extra[2] - u * vm.z / 16.0) * zoomComp);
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

    /** How far above the pose's eye the camera still is (the crouch glide the rig is compensating), blocks; 0 at rest. */
    double cameraGlide(Player p) { Active a = active.get(p.getUniqueId()); return a == null ? 0 : a.glide; }

    /** Which of this gun's locators are loaded (for /firearms rig). */
    List<String> locatorNames(Player p) {
        Active a = active.get(p.getUniqueId());
        List<String> out = new ArrayList<>();
        if (a != null) for (Loc l : a.poses.locators) out.add(l.role() + "=" + l.name() + (l.part() >= 0 ? " (part " + l.part() + ")" : " (static)"));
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

    /** The entity transformation that puts part i where the item renderer would draw it, in the display's own frame. */
    private double[][] transformFor(ModelPoses mp, int i, float[] m, double[][] hand, double[][] offC, double rs, double roll) {
        double[][] M = {{m[0], m[1], m[2], m[3]}, {m[4], m[5], m[6], m[7]}, {m[8], m[9], m[10], m[11]}, {0, 0, 0, 1}};
        double[] pv = mp.partPivot[i];
        double[] Pw = { M[0][0]*pv[0]+M[0][1]*pv[1]+M[0][2]*pv[2]+M[0][3], M[1][0]*pv[0]+M[1][1]*pv[1]+M[1][2]*pv[2]+M[1][3], M[2][0]*pv[0]+M[2][1]*pv[1]+M[2][2]*pv[2]+M[2][3] };
        double k = mp.partK[i];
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
