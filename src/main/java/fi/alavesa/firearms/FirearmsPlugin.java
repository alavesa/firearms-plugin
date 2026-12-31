package fi.alavesa.firearms;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

public final class FirearmsPlugin extends JavaPlugin {

    Registry registry;
    Ballistics ballistics;
    private BarrierFreeTriggerController hold;
    private FireController controller;
    private Casings casings;
    private Grenades grenades;
    String duplicateJars;
    volatile boolean packRunning = false;

    private HitAnimations hitAnimations;
    PackHost packHost;
    FirearmsCommand command;
    DisplayRig rig;
    ComposableWeaponAnimator animator;
    PixelBloodManager blood;
    PostEffectTriggerController shaderTriggers;
    MuzzleFlashFx muzzleFx;
    WeaponBallisticsOriginSolver origins;
    Viewmodels viewmodels;
    Flash flash;
    Shields shields;
    Flashlights flashlights;
    Acoustics acoustics;
    BallisticArmorAndHelmetManager armor;
    AttachmentMenu attachmentMenu;
    /** 0.38: the attachment menu (a 26.3 dialog). */
    public AttachmentMenu attachmentMenu() { return attachmentMenu; }
    /** 0.38: vests and helmets (SCP:CB style: block, wear down, break). */
    public BallisticArmorAndHelmetManager armor() { return armor; }
    /** 0.38: shields - raise / lean state, blocking, the rig's shield overlay. */
    public Shields shields() { return shields; }
    /** 0.38: flashlights (guns.yml kind: flashlight) - the smoothed beam of client-side light, the lamp parts, the post effect. */
    public Flashlights flashlights() { return flashlights; }
    /** 0.38: indoors / outdoors - which variant of a gun sound plays. */
    public Acoustics acoustics() { return acoustics; }
    /** Where shots and casings leave the gun: the .bbmodel's barrel / shell_eject locators through the live rig (0.37). */
    public WeaponBallisticsOriginSolver origins() { return origins; }
    public Viewmodels viewmodels() { return viewmodels; }
    /** Re-colour the hands of every gun this player carries (after a skin change or a hand-flip switch). */
    public void refreshHandSkins(org.bukkit.entity.Player p) { if (controller != null) controller.refreshArms(p); }
    /** 0.42: per-weapon ADS / flashlight screen shaders (imported Shadertoy files). */
    public PostEffectTriggerController shaderTriggers() { return shaderTriggers; }
    /** 0.47.1: the shooter's screen flash (a post effect per shot). */
    public MuzzleFlashFx muzzleFx() { return muzzleFx; }

    /**
     * 0.42: (re)read plugins/Firearms/shaders/ - translate every Shadertoy file and hand the library to the trigger controller.
     * {@code validate}: compile each translated shader with glslang when one is installed (the pack build does).
     */
    public ShadertoyToMinecraftTranslator.Library rescanShaders(boolean validate) {
        File dir = new File(getDataFolder(), "shaders");
        if (!dir.isDirectory()) {
            // first start: the four sample shaders, so the format and the config keys are visible
            for (String sample : new String[]{"ads/thermal_scope.glsl", "ads/acog_lens_vignette.glsl", "ads/sniper_blur.glsl", "flashlight/flashlight_cone_post.glsl"})
                if (getResource("shaders/" + sample) != null) saveResource("shaders/" + sample, false);
        }
        var validator = validate ? ShadertoyToMinecraftTranslator.glslang(getConfig().getString("shaders.glslang", "")) : null;
        var lib = ShadertoyToMinecraftTranslator.scan(dir, getConfig().getInt("shaders.levels", ShadertoyToMinecraftTranslator.DEFAULT_LEVELS), validator);
        if (validate && validator == null && !lib.byId.isEmpty()) lib.report.add("(no glslang found - the translated shaders were not compiled here; set shaders.glslang or the GLSLANG env to check them at pack time)");
        if (shaderTriggers != null) shaderTriggers.library(lib);
        return lib;
    }
    public Flash flash() { return flash; }
    public DisplayRig rig() { return rig; }
    public ComposableWeaponAnimator animator() { return animator; }
    /** Blood puddles; other plugins may call blood().splash(world, from, dir, range, volume) for their own wounds. */
    public PixelBloodManager blood() { return blood; }
    /** Guns, mags and the pack's models: Registry#modelItem("vfx/blood_splatter") gives an item showing any pack model. */
    public Registry registry() { return registry; }
    public FireController controller() { return controller; }
    /** The barrier-free trigger: hold state per player + the client-side envelope. */
    public BarrierFreeTriggerController trigger() { return hold; }
    public HitAnimations hitAnimations() { return hitAnimations; }
    public PackHost packHost() { return packHost; }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reloadConfig();   // strict (see below): a config.yml with a mistake is reported and never written over
        new File(getDataFolder(), "models/guns").mkdirs();
        // 0.45: the shipped config.yml had `locators:` in the middle of `pack:`, so every pack setting after it (viewmodel-shader, host ...)
        // stood under locators: and was never read. Put them where they belong, once; what is under pack: already is kept.
        if (!getConfig().getBoolean("config-045", false)) {
            var loc = getConfig().getConfigurationSection("locators");
            List<String> moved = new ArrayList<>();
            if (loc != null) for (String k : new ArrayList<>(loc.getKeys(false))) {
                if (k.equals("enabled") || !getConfig().contains("locators." + k, true)) continue;
                if (!getConfig().contains("pack." + k, true)) { getConfig().set("pack." + k, getConfig().get("locators." + k)); moved.add(k); }
                getConfig().set("locators." + k, null);
            }
            if (!moved.isEmpty()) getLogger().info("config.yml: moved from locators: to pack: where the plugin reads them: " + moved);
            if (!List.of("display", "composite").contains(getConfig().getString("anim.mode", "display").toLowerCase(java.util.Locale.ROOT))) {
                getLogger().info("config.yml: anim.mode " + getConfig().getString("anim.mode") + " no longer exists - display");
                getConfig().set("anim.mode", "display");
            }
            for (String dead : new String[]{"arms", "arms-default-off", "anim.root-rotation-sign", "anim.root-position-sign"}) getConfig().set(dead, null);
            getConfig().set("config-045", true);
            saveConfig();
            getLogger().info("0.45: static holding pose, exact rotations, one file per gun (plugins/Firearms/guns/) - run /firearms pack to rebuild the pack, then /firearms doctor.");
        }
        // 0.44: the unconscious state, JoltRagdolls bridge and the 0.40-0.43 blood systems are gone: drop their dead keys once.
        if (!getConfig().getBoolean("blood-044", false)) {
            for (String dead : new String[]{"unconscious", "joltragdolls", "blood.procedural", "blood.styles"}) getConfig().set(dead, null);
            getConfig().set("blood-044", true);
            saveConfig();
        }
        // 0.27: every gun is drawn by the display rig (anim.mode: display) - the only first person that can follow
        // /viewmodel per player and that the client's post effects (night vision goggles...) reach. Flip an old config once.
        if (!getConfig().getBoolean("display-default", false)) {
            getConfig().set("anim.mode", "display");
            getConfig().set("display-default", true);
            saveConfig();
            getLogger().info("anim.mode set to display (0.27): run /firearms pack to rebuild the pack for the display rig.");
        }
        // 0.34: the rig turns about the eye (display.rig.spacer), so it may shrink much further against walls without
        // the picture changing. An old config still has the 0.31 value 0.4, at which a gun pressed to a wall reaches into
        // it: lower it once (a value somebody chose themselves is left alone).
        if (!getConfig().getBoolean("rig-034", false)) {
            if (Math.abs(getConfig().getDouble("display.rig.scale", 0.2) - 0.4) < 1e-6) getConfig().set("display.rig.scale", 0.2);
            getConfig().set("rig-034", true);
            saveConfig();
        }
        // 0.36: the wall shrink is gone - the rig is drawn at its real size and the pack's core shader keeps it in front
        // of every wall (depth partition). An old config still has the shrink scale (0.2 / 0.4 ...): back to 1.0 once.
        // The sway used to keep a quarter of its amplitude on the sights; now the sights are dead still (aim-multiplier 0).
        if (!getConfig().getBoolean("rig-036", false)) {
            if (getConfig().getDouble("display.rig.scale", 1.0) < 0.999) getConfig().set("display.rig.scale", 1.0);
            if (Math.abs(getConfig().getDouble("sway.aim-multiplier", 0.0) - 0.25) < 1e-6) getConfig().set("sway.aim-multiplier", 0.0);
            if ("barrier".equalsIgnoreCase(getConfig().getString("hold.mode", "ahead"))) getConfig().set("hold.mode", "ahead");
            getConfig().set("rig-036", true);
            saveConfig();
            getLogger().info("0.36: wall shrink removed (display.rig.scale 1.0), sway off on the sights, barrier-free trigger - run /firearms pack to rebuild the pack (viewmodel shader, hold block).");
        }
        // 0.37: the shader no longer treats every opaque vertex within two blocks as the rig (blood puddles and ground items
        // swayed and showed through walls); the hands carry a colour marker instead, written when the skin is applied.
        // The stamp on every gun changes with it, so the colours are rewritten once - nothing else to migrate.
        if (!getConfig().getBoolean("rig-037", false)) {
            getConfig().set("rig-037", true);
            saveConfig();
            getLogger().info("0.37: strict viewmodel marker, camera-lead sway, .bbmodel locators - run /firearms pack to rebuild the pack (item shader, casing models, poses.bin locators).");
        }
        // 0.38: shields, flashlights, helmets, SCP:CB vests (no health bonus any more), reverb sounds, the rig watchdog
        if (!getConfig().getBoolean("rig-038", false)) {
            getConfig().set("rig-038", true);
            saveConfig();
            getLogger().info("0.38: shields (shields.yml), flashlights (guns.yml kind: flashlight), helmets, SCP:CB vests, indoor reverb - run /firearms pack to rebuild the pack (shield / helmet models, reverb sounds, flashlight post effect).");
        }
        registry = new Registry(this);
        registry.load();
        flash = new Flash(this);
        ballistics = new Ballistics(this, registry);
        hold = new BarrierFreeTriggerController(this, registry);
        getServer().getPluginManager().registerEvents(hold, this);
        casings = new Casings(this, registry);
        animator = new ComposableWeaponAnimator(this);
        rig = new DisplayRig(this, registry);
        rig.load();
        getServer().getPluginManager().registerEvents(new HandsFirstPersonGuard(this), this);   // 0.47: the hands leave with the gun at once (drop, item frame, armor stand, death)
        getServer().getPluginManager().registerEvents(rig.listener(), this);   // 0.38: the rig watchdog (respawn / world change / teleport / mount)
        origins = new WeaponBallisticsOriginSolver(this);
        shields = new Shields(this, registry);
        getServer().getPluginManager().registerEvents(shields, this);
        every("shields", 1L, 1L, shields::tick);
        acoustics = new Acoustics(this, registry);
        armor = new BallisticArmorAndHelmetManager(this, registry);
        getServer().getPluginManager().registerEvents(armor, this);
        attachmentMenu = new AttachmentMenu(this, registry);
        getServer().getPluginManager().registerEvents(attachmentMenu, this);
        shaderTriggers = new PostEffectTriggerController(this, registry);
        getServer().getPluginManager().registerEvents(shaderTriggers, this);
        var shaderLib = rescanShaders(false);
        if (!shaderLib.byId.isEmpty()) getLogger().info("Shadertoy shaders: " + shaderLib.byId.size() + " in plugins/Firearms/shaders/ (" + shaderLib.byId.keySet() + ") - run /firearms pack to put them in the pack.");
        every("shader triggers", 1L, 1L, shaderTriggers::tick);
        getServer().getScheduler().runTask(this, () -> getLogger().info("Flashlight beams: " + (getConfig().getBoolean("flashlight.use-lights-service", true) && LightsBridge.active()
            ? "the Lights plugin's volumetric beam (LightsService found)" : "client-side light cells (no Lights plugin, or flashlight.use-lights-service: false)")));
        muzzleFx = new MuzzleFlashFx(this);
        getServer().getPluginManager().registerEvents(muzzleFx, this);
        every("muzzle flash screen fx", 1L, 1L, muzzleFx::tick);
        flashlights = new Flashlights(this, registry);
        every("flashlights", 1L, 1L, flashlights::tick);
        blood = new PixelBloodManager(this);
        blood.start();
        controller = new FireController(this, registry, ballistics, casings);
        getServer().getPluginManager().registerEvents(controller, this);
        every("casings", 1L, 1L, casings::tick);
        grenades = new Grenades(this, registry);
        getServer().getPluginManager().registerEvents(grenades, this);
        every("grenades", 1L, 1L, grenades::tick);
        every("trigger", 1L, 1L, hold::tick);
        every("fire controller", 1L, 1L, controller::tick);
        every("display rig", 1L, 1L, rig::tick);
        every("trigger poll", 20L, 5L, hold::poll);
        every("ballistics", 1L, 1L, ballistics::tick);
        FirearmsCommand cmd = command = new FirearmsCommand(this);
        getCommand("firearms").setExecutor(cmd);
        getCommand("firearms").setTabCompleter(cmd);
        viewmodels = new Viewmodels(this);
        getCommand("viewmodel").setExecutor(viewmodels);
        getCommand("viewmodel").setTabCompleter(viewmodels);
        hitAnimations = new HitAnimations(this);
        if (hitAnimations.available()) {
            try { hitAnimations.sync(); } catch (Throwable t) { getLogger().warning("RP Engine rig sync failed: " + t); }
            getLogger().info("RP Engine found: flinch animations play as emotes from models/players/<rig>.bbmodel (hit-animations in config.yml).");
        }
        packHost = new PackHost(this);
        packHost.start();
        getServer().getPluginManager().registerEvents(new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler
            public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) { hold.forget(e.getPlayer().getUniqueId()); ArmSkin.forget(e.getPlayer().getUniqueId()); if (flash != null) flash.clear(e.getPlayer()); }
            @org.bukkit.event.EventHandler
            public void onDeath(org.bukkit.event.entity.PlayerDeathEvent e) { if (flash != null) flash.clear(e.getEntity()); }   // no blurred death screen
            @org.bukkit.event.EventHandler
            public void onJoinSkin(org.bukkit.event.player.PlayerJoinEvent e) { ArmSkin.load(FirearmsPlugin.this, e.getPlayer(), () -> controller.refreshArms(e.getPlayer())); }
        }, this);
        // Probe the item components once the server is fully up (the item-string parser is not usable during enable).
        getServer().getScheduler().runTaskLater(this, () -> {
            Registry.resetComponentProbe();
            for (GunType g : registry.guns()) try { registry.buildGun(g); break; } catch (Throwable t) { getLogger().warning("Gun " + g.id() + " cannot be built as an item: " + t); }
            getLogger().info("Components: swing-hide " + (Registry.swingOk ? "OK" : "unsupported") + ", adventure can_break "
                + (Registry.canBreakOk ? "OK" : "unsupported") + "; packet recoil " + (NmsRecoil.available() ? "OK" : "fallback")
                + "; display rig " + (NmsDisplay.available() ? "OK" : "unavailable: " + NmsDisplay.problem()));
            getLogger().info(hold.describe() + (getConfig().getBoolean("hold.hide-block", true) && hold.multiface() ? " - the pack hides every " + hold.holdBlock().getKey().getKey() + " on this server" : ""));
        }, 100L);
        // The #1 reason an update "did nothing": an older Firearms-x.y.z.jar left next to the new one. Paper
        // then loads only ONE of them (the first by name = the OLD one). Shout about it in the console and to ops.
        File[] jars = getDataFolder().getParentFile().listFiles((d, n) -> n.toLowerCase().startsWith("firearms") && n.toLowerCase().endsWith(".jar"));
        if (jars != null && jars.length > 1) {
            StringBuilder sb = new StringBuilder();
            for (File j : jars) sb.append(j.getName()).append(" ");
            duplicateJars = sb.toString().trim();
            getLogger().severe("=======================================================================");
            getLogger().severe("MULTIPLE Firearms jars in plugins/: " + duplicateJars);
            getLogger().severe("Paper only loads ONE of them (usually the OLD one). Delete the old jar and restart.");
            getLogger().severe("=======================================================================");
        }
        getServer().getPluginManager().registerEvents(new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler
            public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
                getServer().getScheduler().runTaskLater(FirearmsPlugin.this, () -> { if (e.getPlayer().isOnline()) packHost.send(e.getPlayer()); }, 40L);
                if (duplicateJars != null && e.getPlayer().hasPermission("firearms.admin"))
                    e.getPlayer().sendMessage(Component.text("[Firearms] Several Firearms jars in plugins/ (" + duplicateJars + ") - delete the old one and restart, or updates do nothing.", NamedTextColor.RED));
            }
        }, this);
        getLogger().info("Firearms enabled - guns: " + registry.gunIds() + ", mags: " + registry.magIds() + ", ammo: " + registry.ammoIds()
            + ". Drop .bbmodel files into plugins/Firearms/models and run /firearms pack.");
    }

    @Override
    public void onDisable() {
        // each step on its own: one that fails must not leave the others' entities and client-side blocks behind
        step("rigs", () -> { if (rig != null) for (org.bukkit.entity.Player p : getServer().getOnlinePlayers()) { rig.hide(p); rig.hideOff(p); } });
        step("shields", () -> { if (shields != null) shields.clearAll(); });
        step("flashlights", () -> { if (flashlights != null) flashlights.clearAll(); });
        step("flash", () -> { if (flash != null) flash.clearAll(); });
        step("blood", () -> { if (blood != null) blood.shutdown(); });
        step("shader triggers", () -> { if (shaderTriggers != null) shaderTriggers.clearAll(); });
        step("muzzle flash screen fx", () -> { if (muzzleFx != null) muzzleFx.clearAll(); });
        step("animator", () -> { if (animator != null) animator.clearAll(); });
        step("pack host", () -> { if (packHost != null) packHost.stop(); });
        step("fire controller", () -> { if (controller != null) controller.shutdown(); });
        step("trigger", () -> { if (hold != null) hold.clearAll(); });
        step("ballistics", () -> { if (ballistics != null) ballistics.clearAll(); });
        step("casings", () -> { if (casings != null) casings.clearAll(); });
        step("grenades", () -> { if (grenades != null) grenades.clearAll(); });
    }

    private void step(String name, Runnable r) {
        try { r.run(); } catch (Throwable t) { getLogger().log(java.util.logging.Level.WARNING, "Shutting down: " + name + " failed", t); }
    }

    // ------------------------------------------------------------------ guarded tasks (0.45)

    /** A repeating task of the plugin: when it last ran, how often it failed. */
    static final class Task { final String name; final int period; int lastRun = -1; long failures; String lastError = ""; long lastLog; Task(String name, int period) { this.name = name; this.period = period; } }
    private final List<Task> tasks = new ArrayList<>();
    List<Task> tasks() { return tasks; }

    /** Run a manager every `period` ticks. An exception is logged (once a minute at most) and the task goes on: one bad item or player
     *  never spams the console 20 times a second, and no other manager is touched by it. */
    void every(String name, long delay, long period, Runnable r) {
        Task t = new Task(name, (int) period);
        tasks.add(t);
        getServer().getScheduler().runTaskTimer(this, () -> {
            t.lastRun = getServer().getCurrentTick();
            try { r.run(); }
            catch (Throwable ex) {
                t.failures++;
                t.lastError = String.valueOf(ex);
                long now = System.currentTimeMillis();
                if (now - t.lastLog > 60_000) { t.lastLog = now; getLogger().log(java.util.logging.Level.SEVERE, "Task '" + name + "' failed (" + t.failures + " time(s) so far; it keeps running)", ex); }
            }
        }, delay, period);
    }

    // ------------------------------------------------------------------ config.yml is never lost to a typo (0.45)

    private String configProblem;
    /** What is wrong with config.yml, or null. */
    public String configProblem() { return configProblem; }

    @Override
    public void reloadConfig() {
        File f = new File(getDataFolder(), "config.yml");
        try {
            if (f.isFile()) GunFiles.strict(f);
            configProblem = null;
        } catch (Exception ex) {
            boolean first = !configLoaded;
            configProblem = ex.getMessage();
            getLogger().severe("[config] " + ex.getMessage() + "  -> " + (first ? "the shipped defaults are used" : "the settings loaded before stay in use") + " and the file is not touched; fix the line and run /fa reload");
            if (!first) return;
        }
        super.reloadConfig();
        configLoaded = true;
    }
    private boolean configLoaded;

    @Override
    public void saveConfig() {
        if (configProblem != null) { getLogger().warning("config.yml is not written: it has a mistake (" + configProblem + ")"); return; }
        super.saveConfig();
    }
}
