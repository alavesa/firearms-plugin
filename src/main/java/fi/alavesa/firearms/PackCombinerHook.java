package fi.alavesa.firearms;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.nio.file.Path;

/**
 * Reflection bridge to PackCombiner (no compile-time dependency, nothing breaks when PackCombiner is absent or too old).
 * Usage in a pack-producing plugin:
 *   - after (re)building the pack:      PackCombinerHook.register(plugin.getName(), zipPath, PRIORITY); PackCombinerHook.updated(plugin.getName(), true);
 *   - before pushing the pack to a player or opening an extra HTTP port:   if (PackCombinerHook.handlingDelivery()) skip it;
 *   - onDisable:                         PackCombinerHook.unregister(plugin.getName());
 */
public final class PackCombinerHook {
    private PackCombinerHook() { }

    private static Object service() {
        try {
            Plugin pc = Bukkit.getPluginManager().getPlugin("PackCombiner");
            if (pc == null || !pc.isEnabled()) return null;
            Class<?> type = Class.forName("fi.alavesa.packcombiner.api.PackCombinerService", true, pc.getClass().getClassLoader());
            var reg = Bukkit.getServicesManager().getRegistration(type);
            return reg == null ? null : reg.getProvider();
        } catch (Throwable t) { return null; }
    }

    private static Object call(String name, Class<?>[] types, Object... args) {
        Object s = service();
        if (s == null) return null;
        try { Method m = s.getClass().getMethod(name, types); m.setAccessible(true); return m.invoke(s, args); }
        catch (Throwable t) { return null; }
    }

    public static boolean present() { return service() != null; }

    /** True only while PackCombiner is delivering a good combined pack; evaluate at send time. */
    public static boolean handlingDelivery() { return Boolean.TRUE.equals(call("isCombinerHandlingDelivery", new Class<?>[0])); }

    public static void register(String pluginId, Path zipOrDir, int priority) { call("registerSource", new Class<?>[]{String.class, Path.class, int.class}, pluginId, zipOrDir, priority); }

    public static void unregister(String pluginId) { call("unregisterSource", new Class<?>[]{String.class}, pluginId); }

    public static void updated(String pluginId, boolean push) { call("notifySourceUpdated", new Class<?>[]{String.class, boolean.class}, pluginId, push); }
}
