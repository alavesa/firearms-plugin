package fi.alavesa.firearms;

import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Reflection bridge to the Lights plugin's {@code fi.alavesa.lights.api.LightsService} (no compile-time dependency; nothing
 * breaks when Lights is absent or older). The SIDE-rail flashlight drives the service's volumetric beam while it is on:
 * <pre>
 *   void updateDynamicBeam(UUID ownerId, Location origin, Vector direction, Color color, double maxRange, float intensity, float volumetricStrength)
 *   void removeDynamicBeam(UUID ownerId)
 * </pre>
 * {@link #active()} is evaluated every call, so a Lights that is disabled or reloaded mid-game hands the beam back to the plugin's
 * own client-side light blocks (see Flashlights) on the next tick.
 */
final class LightsBridge {
    private LightsBridge() { }

    private static Object service() {
        try {
            Plugin pl = Bukkit.getPluginManager().getPlugin("Lights");
            if (pl == null || !pl.isEnabled()) return null;
            Class<?> type = Class.forName("fi.alavesa.lights.api.LightsService", true, pl.getClass().getClassLoader());
            var reg = Bukkit.getServicesManager().getRegistration(type);
            return reg == null ? null : reg.getProvider();
        } catch (Throwable t) { return null; }
    }

    /** Is a LightsService registered right now? */
    static boolean active() { return service() != null; }

    /** True when the beam was handed to the service (the caller then skips its own light blocks), false when there is no service or the call failed. */
    static boolean update(UUID owner, Location origin, Vector direction, Color color, double maxRange, float intensity, float volumetric) {
        Object s = service();
        if (s == null) return false;
        try {
            Method m = s.getClass().getMethod("updateDynamicBeam", UUID.class, Location.class, Vector.class, Color.class, double.class, float.class, float.class);
            m.setAccessible(true);
            m.invoke(s, owner, origin.clone(), direction.clone(), color, maxRange, intensity, volumetric);
            return true;
        } catch (Throwable t) { return false; }
    }

    /** Remove the owner's beam. Safe when the service is gone. */
    static void remove(UUID owner) {
        Object s = service();
        if (s == null) return;
        try {
            Method m = s.getClass().getMethod("removeDynamicBeam", UUID.class);
            m.setAccessible(true);
            m.invoke(s, owner);
        } catch (Throwable ignored) { }
    }
}
