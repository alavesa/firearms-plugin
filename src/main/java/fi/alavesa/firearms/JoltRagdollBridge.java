package fi.alavesa.firearms;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The adapter between the unconscious state ({@link UnconsciousStateManager}) and the {@code JoltRagdolls} plugin (soft dependency).
 * <p>
 * JoltRagdolls' API was not available when this was written, so nothing here is hard-wired to its class or method names. At
 * start the bridge looks at the plugin's main object (and at any "manager" object it hands out) and picks, by name and by
 * parameter types, one method for each of: spawn a ragdoll of a player, read its torso position, read its head position, apply an
 * impulse, keep it from timing out, remove it. Every pick is logged ({@link #describe()}); {@code config.yml joltragdolls.*-method}
 * names force a method when the guess is wrong. Anything that is not found simply is not used: the bridge reports
 * {@link #available()} only when a spawn AND a position method were found, and otherwise the manager runs its own fallback downed
 * state (the player lies prone, visible, no physics).
 * <p>
 * Threading: JoltRagdolls solves physics off the main thread. This class is only ever called from the main thread and only READS
 * position snapshots (the plugin's own getters); no Bukkit object is touched from anywhere else.
 */
final class JoltRagdollBridge {
    /** A ragdoll that is not a physics body: the fallback downed state just follows the player. */
    static final class Fallback { final java.util.UUID player; Fallback(java.util.UUID p) { player = p; } }

    private final FirearmsPlugin plugin;
    private Plugin jolt;
    private Object manager;
    private Method spawn, despawn, torso, head, impulse, alive;
    private final List<Method> protect = new ArrayList<>();
    private boolean despawnOnManager, despawnNeedsPlayer;
    private final List<String> log = new ArrayList<>();

    JoltRagdollBridge(FirearmsPlugin plugin) { this.plugin = plugin; }

    boolean available() { return spawn != null && torso != null; }
    String describe() { return String.join("; ", log); }

    // ------------------------------------------------------------------ discovery

    /** Find JoltRagdolls and its methods. Logs what was picked (or why nothing was). */
    void detect() {
        spawn = despawn = torso = head = impulse = alive = null; protect.clear(); manager = null; jolt = null; log.clear();
        if (!plugin.getConfig().getBoolean("unconscious.joltragdolls-enabled", true)) { log.add("disabled in config (joltragdolls.enabled)"); return; }
        jolt = plugin.getServer().getPluginManager().getPlugin("JoltRagdolls");
        if (jolt == null || !jolt.isEnabled()) { log.add("JoltRagdolls not installed: the fallback downed state is used"); jolt = null; return; }
        try {
            manager = findManager(jolt);
            Object root = manager != null ? manager : jolt;
            log.add("JoltRagdolls " + jolt.getPluginMeta().getVersion() + ", API object " + root.getClass().getName());
            spawn = pick(root.getClass(), "spawn-method", new String[]{"spawn", "create", "ragdoll"}, m -> acceptsOnly(m, Player.class, org.bukkit.entity.LivingEntity.class, org.bukkit.entity.Entity.class, Location.class, Vector.class, boolean.class, double.class, float.class, int.class, java.util.UUID.class) && hasEntityParam(m));
            Class<?> ret = spawn != null ? spawn.getReturnType() : null;
            Class<?> body = ret != null && ret != void.class && ret != boolean.class ? ret : null;
            if (body != null) {
                torso = pick(body, "position-method", new String[]{"torso", "pelvis", "chest", "center", "getlocation", "getposition"}, m -> m.getParameterCount() == 0 && positionLike(m.getReturnType()));
                head = pick(body, "head-method", new String[]{"head", "skull"}, m -> m.getParameterCount() == 0 && positionLike(m.getReturnType()));
                impulse = pick(body, "impulse-method", new String[]{"impulse", "applyforce", "push", "knock"}, m -> m.getParameterCount() >= 1 && m.getParameterTypes()[0].isAssignableFrom(Vector.class) || m.getParameterCount() >= 1 && m.getParameterTypes()[0] == Vector.class);
                alive = pick(body, "alive-method", new String[]{"isvalid", "isalive", "isactive", "isremoved", "isspawned"}, m -> m.getParameterCount() == 0 && m.getReturnType() == boolean.class);
                for (String n : new String[]{"setlifetime", "setduration", "setpersistent", "setautoremove", "setremoveontimeout", "setcleanup", "setdespawn", "setexpire"}) {
                    for (Method m : body.getMethods()) if (m.getName().toLowerCase(Locale.ROOT).equals(n) && m.getParameterCount() == 1) { protect.add(m); break; }
                }
                // removal: on the body itself (no args), else on the manager taking the body, else taking the player
                despawn = pick(body, "despawn-method", new String[]{"remove", "despawn", "destroy", "delete", "discard"}, m -> m.getParameterCount() == 0);
                if (despawn == null && manager != null) {
                    despawn = pick(manager.getClass(), "despawn-method", new String[]{"remove", "despawn", "destroy", "delete", "discard"}, m -> m.getParameterCount() == 1 && (m.getParameterTypes()[0].isAssignableFrom(body) || m.getParameterTypes()[0] == Player.class || m.getParameterTypes()[0] == java.util.UUID.class));
                    despawnOnManager = despawn != null;
                    despawnNeedsPlayer = despawn != null && !despawn.getParameterTypes()[0].isAssignableFrom(body);
                }
            } else if (spawn != null) log.add("the spawn method returns nothing usable: ragdoll positions cannot be read");
            log.add("spawn=" + name(spawn) + " torso=" + name(torso) + " head=" + name(head) + " impulse=" + name(impulse) + " protect=" + protect.size() + " despawn=" + name(despawn));
            if (!available()) log.add("no spawn + position method found: the fallback downed state is used (force names with joltragdolls.spawn-method / position-method / ...)");
        } catch (Throwable t) { log.add("detection failed: " + t); spawn = null; }
    }

    private Object findManager(Plugin p) {
        for (Method m : p.getClass().getMethods()) {
            if (m.getParameterCount() != 0 || m.getDeclaringClass() == Object.class || Modifier.isStatic(m.getModifiers())) continue;
            String n = m.getName().toLowerCase(Locale.ROOT), rt = m.getReturnType().getSimpleName().toLowerCase(Locale.ROOT);
            if ((n.contains("ragdoll") || n.contains("manager") || n.equals("getapi") || n.equals("api")) && (rt.contains("manager") || rt.contains("ragdoll") || rt.contains("api"))) {
                try { Object o = m.invoke(p); if (o != null) return o; } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    private interface Pred { boolean test(Method m); }
    private Method pick(Class<?> c, String configKey, String[] names, Pred ok) {
        String forced = plugin.getConfig().getString("joltragdolls." + configKey, "");
        Method best = null;
        for (Method m : c.getMethods()) {
            if (m.getDeclaringClass() == Object.class) continue;
            String n = m.getName().toLowerCase(Locale.ROOT);
            if (!forced.isBlank()) { if (m.getName().equals(forced.trim()) && (best == null || m.getParameterCount() > best.getParameterCount())) best = m; continue; }
            boolean nameOk = false;
            for (String k : names) if (n.contains(k)) { nameOk = true; break; }
            if (!nameOk || !ok.test(m)) continue;
            if (best == null || score(m, names) > score(best, names)) best = m;
        }
        return best;
    }
    private static int score(Method m, String[] names) {
        String n = m.getName().toLowerCase(Locale.ROOT);
        int s = 0;
        for (int i = 0; i < names.length; i++) if (n.equals(names[i]) || n.equals("get" + names[i]) || n.equals(names[i] + "ragdoll")) s += 20 - i;
        for (int i = 0; i < names.length; i++) if (n.contains(names[i])) s += 5 - Math.min(4, i);
        return s * 10 + m.getParameterCount();   // among equals, the one that takes more of what we can supply (a location, a velocity)
    }
    private static boolean acceptsOnly(Method m, Class<?>... allowed) {
        for (Class<?> p : m.getParameterTypes()) { boolean ok = false; for (Class<?> a : allowed) if (a == p || (a.isAssignableFrom(p) && p != Object.class)) ok = true; if (!ok) return false; }
        return true;
    }
    private static boolean hasEntityParam(Method m) {
        for (Class<?> p : m.getParameterTypes()) if (p == Player.class || p == org.bukkit.entity.LivingEntity.class || p == org.bukkit.entity.Entity.class || p == java.util.UUID.class) return true;
        return false;
    }
    private static boolean positionLike(Class<?> t) {
        String n = t.getName();
        return t == Location.class || t == Vector.class || n.startsWith("org.joml.Vector3") || n.endsWith("Vec3") || n.endsWith("Vec3d");
    }
    private static String name(Method m) { return m == null ? "-" : m.getName(); }

    // ------------------------------------------------------------------ use (main thread only)

    /** Spawn a ragdoll of `victim` at `at`, moving with `velocity`. A {@link Fallback} when JoltRagdolls is absent or refused. */
    Object spawn(Player victim, Location at, Vector velocity) {
        if (available()) {
            try {
                Object root = manager != null ? manager : jolt;
                Class<?>[] pt = spawn.getParameterTypes();
                Object[] args = new Object[pt.length];
                boolean sawVec = false;
                for (int i = 0; i < pt.length; i++) {
                    Class<?> t = pt[i];
                    if (t == Player.class || t == org.bukkit.entity.LivingEntity.class || t == org.bukkit.entity.Entity.class) args[i] = victim;
                    else if (t == java.util.UUID.class) args[i] = victim.getUniqueId();
                    else if (t == Location.class) args[i] = at;
                    else if (t == Vector.class) args[i] = sawVec ? new Vector() : velocity.clone();
                    else if (t == boolean.class) args[i] = true;
                    else if (t == double.class) args[i] = 1.0;
                    else if (t == float.class) args[i] = 1.0f;
                    else if (t == int.class) args[i] = 0;
                    if (t == Vector.class) sawVec = true;
                }
                Object body = Modifier.isStatic(spawn.getModifiers()) ? spawn.invoke(null, args) : spawn.invoke(root, args);
                if (body != null && !(body instanceof Boolean)) {
                    for (Method m : protect) {
                        try {
                            Class<?> t = m.getParameterTypes()[0];
                            String n = m.getName().toLowerCase(Locale.ROOT);
                            if (t == boolean.class) m.invoke(body, n.contains("persist") ? true : false);
                            else if (t == int.class) m.invoke(body, Integer.MAX_VALUE / 4);
                            else if (t == long.class) m.invoke(body, Long.MAX_VALUE / 4);
                            else if (t == double.class) m.invoke(body, 1.0e9);
                            else if (t == float.class) m.invoke(body, 1.0e9f);
                        } catch (Throwable ignored) { }
                    }
                    if (velocity != null && impulse != null) impulse(body, velocity);
                    return body;
                }
            } catch (Throwable t) { plugin.getLogger().warning("JoltRagdolls spawn failed, using the fallback downed state: " + t); }
        }
        return new Fallback(victim.getUniqueId());
    }

    boolean isPhysics(Object body) { return body != null && !(body instanceof Fallback); }

    /** The ragdoll's torso now (world of `world`), or null when it cannot be read / is gone. */
    Location torso(Object body, World world) { return position(torso, body, world); }
    /** The ragdoll's head now: the torso lifted when the plugin exposes no head. */
    Location head(Object body, World world) {
        Location h = head != null ? position(head, body, world) : null;
        if (h != null) return h;
        Location t = position(torso, body, world);
        return t == null ? null : t.add(0, 0.5, 0);
    }
    private Location position(Method m, Object body, World world) {
        if (m == null || !isPhysics(body)) return null;
        try {
            Object o = m.invoke(body);
            if (o instanceof Location l) { Location c = l.clone(); if (c.getWorld() == null) c.setWorld(world); return c; }
            if (o instanceof Vector v) return v.toLocation(world);
            if (o != null) {   // org.joml.Vector3d / Vector3f and the like: x / y / z getters or public fields
                double x = comp(o, "x"), y = comp(o, "y"), z = comp(o, "z");
                if (!Double.isNaN(x) && !Double.isNaN(y) && !Double.isNaN(z)) return new Location(world, x, y, z);
            }
        } catch (Throwable ignored) { }
        return null;
    }
    private static double comp(Object o, String n) {
        try { Object v = o.getClass().getMethod(n).invoke(o); if (v instanceof Number num) return num.doubleValue(); } catch (Throwable ignored) { }
        try { Object v = o.getClass().getField(n).get(o); if (v instanceof Number num) return num.doubleValue(); } catch (Throwable ignored) { }
        try { Object v = o.getClass().getMethod("get" + Character.toUpperCase(n.charAt(0)) + n.substring(1)).invoke(o); if (v instanceof Number num) return num.doubleValue(); } catch (Throwable ignored) { }
        return Double.NaN;
    }

    /** Is the ragdoll still there? True for a fallback and when the plugin offers no check. */
    boolean alive(Object body) {
        if (!isPhysics(body)) return true;
        if (alive == null) return true;
        try {
            Object o = alive.invoke(body);
            boolean v = o instanceof Boolean b && b;
            return alive.getName().toLowerCase(Locale.ROOT).contains("removed") ? !v : v;
        } catch (Throwable t) { return true; }
    }

    /** A push on the body (a hit): ignored when the plugin has no such method. */
    void impulse(Object body, Vector v) {
        if (impulse == null || !isPhysics(body) || v == null) return;
        try {
            Class<?>[] pt = impulse.getParameterTypes();
            Object[] args = new Object[pt.length];
            for (int i = 0; i < pt.length; i++) args[i] = pt[i] == Vector.class ? v.clone() : pt[i] == double.class ? v.length() : pt[i] == float.class ? (float) v.length() : pt[i] == Location.class ? new Location(null, 0, 0, 0) : null;
            impulse.invoke(body, args);
        } catch (Throwable ignored) { }
    }

    /** Remove the ragdoll. Safe to call twice and for a fallback. */
    void despawn(Object body, Player victim) {
        if (!isPhysics(body) || despawn == null) return;
        if (victim == null && despawnOnManager && despawnNeedsPlayer) return;
        try {
            if (despawnOnManager) despawn.invoke(manager, despawnNeedsPlayer ? (despawn.getParameterTypes()[0] == java.util.UUID.class ? (Object) victim.getUniqueId() : victim) : body);
            else despawn.invoke(body);
        } catch (Throwable t) { plugin.getLogger().warning("JoltRagdolls despawn failed: " + t); }
    }
}
