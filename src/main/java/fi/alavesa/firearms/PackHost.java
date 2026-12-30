package fi.alavesa.firearms;

import com.sun.net.httpserver.HttpServer;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;

import java.io.File;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * Gets Firearms-pack.zip to every player - on join and again right after /firearms pack - ADDED to whatever
 * packs the server already sends, under a fixed id so re-sending replaces only ours. Three ways (pack.host.mode):
 *   self   - a built-in HTTP server on pack.host.port (the port must be reachable by players; it can NOT be the
 *            Minecraft port, that one is taken by the server itself)
 *   upload - after every pack build the zip is uploaded to a public file host (catbox.moe)
 *            and that link is sent; no port to open
 *   url    - you host the zip yourself at pack.host.url (re-upload after each /firearms pack)
 */
public final class PackHost implements org.bukkit.event.Listener {
    private static final UUID PACK_ID = UUID.nameUUIDFromBytes("fi.alavesa.firearms.pack".getBytes(StandardCharsets.UTF_8));
    private final FirearmsPlugin plugin;
    private HttpServer server;
    private SamePortHttp samePort;
    private volatile String sha1 = "";
    private volatile String uploadedUrl = "", uploadedSha1 = "";
    private String lastProblem = "";
    private long lastFailLog;

    public PackHost(FirearmsPlugin plugin) { this.plugin = plugin; }

    public boolean enabled() { return plugin.getConfig().getBoolean("pack.host.enabled", true); }
    /** Configured mode; "auto" (the default) = same-port: the zip is served on the Minecraft port itself. */
    public String configuredMode() { return plugin.getConfig().getString("pack.host.mode", "auto").toLowerCase(Locale.ROOT).trim(); }
    /** auto mode: 0 = same-port, 1 = upload (the port could not be hooked), 2 = the built-in server (the upload failed too). */
    private volatile int fallback;
    /** The mode in effect right now. */
    public String mode() {
        String m = configuredMode();
        if (m.equals("auto")) return fallback == 0 ? "same-port" : fallback == 1 ? "upload" : "self";
        return m;
    }

    static boolean rpEngineInstalled() {
        try { Class.forName("ai.resourcepack.engine.api.Models"); } catch (Throwable t) { return false; }
        return org.bukkit.Bukkit.getPluginManager().getPlugin("RPEngine") != null;
    }

    /** rpengine mode: unpack Firearms-pack.zip into plugins/RPEngine/content/firearms (assets/ + overrides/) and let
     *  RP Engine merge, build, host and send it with everything else. Returns true when RP Engine should reload. */
    public boolean installIntoRpEngine() {
        File f = zip();
        if (!f.exists() || !rpEngineInstalled()) return false;
        File pack = new File(new File(((ai.resourcepack.engine.RPEnginePlugin) org.bukkit.Bukkit.getPluginManager().getPlugin("RPEngine")).getDataFolder(), "content"), "firearms");
        File assets = new File(pack, "assets"), overrides = new File(pack, "overrides");
        try {
            pack.mkdirs();
            // a pack.yml makes this a regular RP Engine pack (assets/ + overrides/ are copied into its build); without
            // one the folder would be read as a bare BetterModel plugin folder and only models/ + players/ would count
            File meta = new File(pack, "pack.yml");
            String want = "name: Firearms\nauthor: Firearms plugin (generated - do not edit)\nversion: " + plugin.getPluginMeta().getVersion() + "\n";
            if (!meta.exists() || !Files.readString(meta.toPath()).equals(want)) Files.writeString(meta.toPath(), want);
            // unchanged since the last hand-over? (same zip hash) then nothing to do and no rebuild needed
            File stamp = new File(pack, ".firearms-sha1");
            refreshHash();
            String content = contentSha1(f);   // the models/textures only: pack-report.txt changes on every build
            if (stamp.exists() && Files.readString(stamp.toPath()).trim().equals(content) && assets.exists()) { handoverChanged = false; return true; }
            // wipe what we wrote last time (only our two folders), then unpack
            for (File dir : new File[]{assets, overrides}) if (dir.exists()) deleteTree(dir);
            boolean any = false;
            try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(new java.io.FileInputStream(f))) {
                java.util.zip.ZipEntry e;
                while ((e = in.getNextEntry()) != null) {
                    if (e.isDirectory()) continue;
                    String n = e.getName().replace('\\', '/');
                    File out;
                    if (n.startsWith("assets/firearms/")) out = new File(assets, n.substring("assets/firearms/".length()));
                    else if (n.startsWith("assets/minecraft/")) out = new File(overrides, n.substring("assets/minecraft/".length()));
                    else continue;   // pack.mcmeta, pack-report.txt: RP Engine's own
                    if (!out.toPath().normalize().startsWith(pack.toPath().normalize())) continue;
                    out.getParentFile().mkdirs();
                    Files.copy(in, out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    any = true;
                }
            }
            if (any) { lastProblem = ""; Files.writeString(stamp.toPath(), content); handoverChanged = true; plugin.getLogger().info("Pack host: Firearms pack unpacked into plugins/RPEngine/content/firearms - RP Engine builds, hosts and sends it with the server's pack."); }
            return any;
        } catch (Exception e) {
            lastProblem = "could not hand the pack to RP Engine: " + e.getMessage();
            plugin.getLogger().warning("Pack host: " + lastProblem);
            return false;
        }
    }

    /** SHA-1 over the zip's asset entries (names + bytes), ignoring pack-report.txt and pack.mcmeta. */
    private static String contentSha1(File zip) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(new java.io.FileInputStream(zip))) {
            java.util.zip.ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                if (e.isDirectory() || !e.getName().startsWith("assets/")) continue;
                md.update(e.getName().getBytes(StandardCharsets.UTF_8));
                md.update(in.readAllBytes());
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static void deleteTree(File dir) throws java.io.IOException {
        try (var walk = Files.walk(dir.toPath())) { walk.sorted(java.util.Comparator.reverseOrder()).forEach(pth -> pth.toFile().delete()); }
    }
    public int port() { return plugin.getConfig().getInt("pack.host.port", 25580); }
    public File zip() { return new File(plugin.getDataFolder(), "Firearms-pack.zip"); }
    public String sha1() { return sha1; }

    // ------------------------------------------------------------------ 0.47: PackCombiner

    /** Source id / merge priority in PackCombiner (firearms wins clashes: its viewmodel item shader is the authoritative one). */
    private static final int COMBINER_PRIORITY = 500;
    private String notifiedSha1 = "";
    private boolean ownHostDeferred;   // self / upload hosting was left out while PackCombiner delivered: brought up when it stops doing so

    /** Is PackCombiner delivering a good combined pack right now? Asked at every send, so a combiner that failed gives the players back this plugin's own delivery. */
    private boolean combiner() { return !mode().equals("rpengine") && PackCombinerHook.handlingDelivery(); }

    /** At startup the combiner has not built its first pack yet: its mere presence is enough to leave the extra port / upload for later. */
    private boolean combinerExpected() { return !mode().equals("rpengine") && PackCombinerHook.present(); }

    /** Offer Firearms-pack.zip to PackCombiner (after every build; a pack that did not change is not announced again). */
    private void registerWithCombiner() {
        if (mode().equals("rpengine") || !PackCombinerHook.present() || sha1.isEmpty()) return;
        PackCombinerHook.register(plugin.getName(), zip().toPath(), COMBINER_PRIORITY);
        if (!sha1.equals(notifiedSha1)) { notifiedSha1 = sha1; PackCombinerHook.updated(plugin.getName(), true); plugin.getLogger().info("Pack host: Firearms-pack.zip handed to PackCombiner (priority " + COMBINER_PRIORITY + ")."); }
    }

    /** The combiner stopped delivering: open the port / upload this plugin left out meanwhile. */
    private void ensureOwnHost() {
        if (!ownHostDeferred) return;
        ownHostDeferred = false;
        plugin.getLogger().warning("Pack host: PackCombiner is not delivering any more - Firearms delivers its own pack again.");
        if (mode().equals("self")) startServer();
        else if (mode().equals("upload")) plugin.getServer().getScheduler().runTaskAsynchronously(plugin, this::prepareAsync);
    }

    public void start() {
        if (!enabled()) return;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        refreshHash();
        if (!mode().equals("rpengine")) retireRpEngineHandover();
        registerWithCombiner();
        switch (mode()) {
            case "same-port" -> startSamePort();
            case "rpengine" -> { plugin.getLogger().info("Pack host: RP Engine mode - the Firearms pack is merged into RP Engine's pack (content/firearms) and delivered by RP Engine."); handOver(this::reloadRpEngine); }
            case "self" -> { if (combinerExpected()) { ownHostDeferred = true; plugin.getLogger().info("Pack host: PackCombiner delivers the pack - the extra port " + port() + " stays closed."); } else startServer(); }
            case "upload" -> { if (combinerExpected()) { ownHostDeferred = true; plugin.getLogger().info("Pack host: PackCombiner delivers the pack - nothing is uploaded."); break; } plugin.getLogger().info("Pack host: " + (configuredMode().equals("auto") ? "auto mode - " : "upload mode - ") + "the pack is uploaded to a public file host after each build and that link is sent to players (no port to open)."); plugin.getServer().getScheduler().runTaskAsynchronously(plugin, this::prepareAsync); }
            case "url" -> plugin.getLogger().info("Pack host: url mode - players get " + plugin.getConfig().getString("pack.host.url", "") + " (re-upload the zip there after each /firearms pack).");
            default -> plugin.getLogger().warning("pack.host.mode must be auto, same-port, rpengine, self, upload or url (is '" + mode() + "') - nothing is sent.");
        }
    }

    /** Serve the zip on the Minecraft port: nothing to open, nothing to upload, and RP Engine never reads our files. */
    private void startSamePort() {
        if (samePort != null) return;
        SamePortHttp h = new SamePortHttp(plugin, this::zip);
        String problem = h.install();
        if (problem != null) {
            lastProblem = "could not hook the Minecraft port for pack downloads (" + problem + ")";
            plugin.getLogger().severe("Pack host NOT started: " + lastProblem + " - set pack.host.mode: upload or self.");
            if (configuredMode().equals("auto")) { fallback = 1; plugin.getLogger().warning("Pack host: falling back to upload mode."); plugin.getServer().getScheduler().runTaskAsynchronously(plugin, this::prepareAsync); }
            return;
        }
        samePort = h;
        lastProblem = "";
        plugin.getLogger().info("Pack host: same-port mode - Firearms-pack.zip is served on the Minecraft port (" + plugin.getServer().getPort() + ") as a second pack next to the server's own. Nothing to open. (Behind a Velocity/Bungee proxy use pack.host.mode: upload.)");
    }

    /** Not in rpengine mode any more: take our generated files out of plugins/RPEngine/content/firearms, so RP Engine
     *  stops reading a hundred thousand model files on the main thread at every start and reload. The players/ rigs
     *  (flinch emotes) stay - without a pack.yml the folder is a plain BetterModel-style folder again. */
    private void retireRpEngineHandover() {
        if (!rpEngineInstalled()) return;
        try {
            File pack = new File(new File(((ai.resourcepack.engine.RPEnginePlugin) org.bukkit.Bukkit.getPluginManager().getPlugin("RPEngine")).getDataFolder(), "content"), "firearms");
            boolean any = false;
            for (String n : new String[]{"assets", "overrides"}) { File d = new File(pack, n); if (d.isDirectory()) { deleteTree(d); any = true; } }
            for (String n : new String[]{"pack.yml", ".firearms-sha1"}) { File f = new File(pack, n); if (f.isFile() && f.delete()) any = true; }
            if (any) plugin.getLogger().info("Pack host: removed the Firearms pack from plugins/RPEngine/content/firearms (it is served by Firearms itself now; the emote rigs stay there). RP Engine rebuilds without it at its next reload or restart.");
        } catch (Exception e) { plugin.getLogger().warning("Pack host: could not clean plugins/RPEngine/content/firearms: " + e.getMessage()); }
    }

    private void startServer() {
        if (server != null) return;
        if (port() == plugin.getServer().getPort()) {
            lastProblem = "pack.host.port " + port() + " is the Minecraft port itself - the game server owns it, the pack host cannot use it. Pick another port (and open it), or set pack.host.mode: upload.";
            plugin.getLogger().severe("Pack host NOT started: " + lastProblem);
            return;
        }
        try {
            server = HttpServer.create(new InetSocketAddress("0.0.0.0", port()), 8);
            server.createContext("/", ex -> {
                File f = zip();
                if (!f.exists() || !ex.getRequestURI().getPath().endsWith(".zip")) { ex.sendResponseHeaders(404, -1); ex.close(); return; }
                byte[] data = Files.readAllBytes(f.toPath());
                ex.getResponseHeaders().add("Content-Type", "application/zip");
                ex.getResponseHeaders().add("Cache-Control", "no-cache");
                ex.sendResponseHeaders(200, data.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(data); }
            });
            server.setExecutor(null);
            server.start();
            lastProblem = "";
            plugin.getLogger().info("Pack host: serving Firearms-pack.zip on port " + port() + " - this port must be open to players (firewall / hosting panel). No way to open a port? Set pack.host.mode: upload.");
        } catch (Exception e) {
            lastProblem = "port " + port() + " could not be opened: " + e.getMessage() + " (in use? pick a free port, or set pack.host.mode: upload)";
            plugin.getLogger().severe("Pack host NOT started: " + lastProblem);
            server = null;
        }
    }

    public void stop() { PackCombinerHook.unregister(plugin.getName()); if (server != null) { server.stop(0); server = null; } if (samePort != null) { samePort.uninstall(); samePort = null; } }

    public void refreshHash() {
        try {
            File f = zip();
            if (!f.exists()) { sha1 = ""; return; }
            sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(f.toPath())));
        } catch (Exception e) { sha1 = ""; }
    }

    /** Off the main thread, after a pack build: refresh the hash and, in upload mode, upload the new zip. */
    public void prepareAsync() {
        refreshHash();
        registerWithCombiner();
        if (mode().equals("upload") && (combiner() || (ownHostDeferred && combinerExpected() && plugin.getServer().getCurrentTick() <= 20 * 60))) { ownHostDeferred = true; return; }   // the combined pack is what players get: no upload needed
        if (!mode().equals("upload") || sha1.isEmpty() || sha1.equals(uploadedSha1)) return;
        File f = zip();
        String url = null;
        try { url = uploadCatbox(f); } catch (Exception e) { plugin.getLogger().warning("catbox.moe upload failed: " + e.getMessage()); }
        if (url == null) {
            if (configuredMode().equals("auto") && fallback == 1) {
                fallback = 2;
                plugin.getLogger().warning("Pack host: upload failed - falling back to the built-in server on port " + port() + " (that port must then be open to players).");
                plugin.getServer().getScheduler().runTask(plugin, () -> { startServer(); sendAll(); });
                return;
            }
            lastProblem = "the pack could not be uploaded to a file host (no internet from the server? try again with /firearms pack, or use pack.host.mode: self / url)"; plugin.getLogger().severe("Pack host: " + lastProblem); return;
        }
        uploadedUrl = url; uploadedSha1 = sha1; lastProblem = "";
        plugin.getLogger().info("Pack host: uploaded Firearms-pack.zip -> " + url);
        plugin.getServer().getScheduler().runTask(plugin, this::sendAll);   // whoever joined while it was uploading
    }

    private static String multipart(String boundary, String field, String filename, byte[] data, String... extra) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < extra.length; i += 2) sb.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"").append(extra[i]).append("\"\r\n\r\n").append(extra[i + 1]).append("\r\n");
        sb.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"").append(field).append("\"; filename=\"").append(filename).append("\"\r\nContent-Type: application/zip\r\n\r\n");
        return sb.toString();
    }

    private String post(String url, String field, File f, String... extra) throws Exception {
        String boundary = "----firearms" + Long.toHexString(System.nanoTime());
        byte[] data = Files.readAllBytes(f.toPath());
        byte[] head = multipart(boundary, field, "Firearms-pack.zip", data, extra).getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[head.length + data.length + tail.length];
        System.arraycopy(head, 0, body, 0, head.length); System.arraycopy(data, 0, body, head.length, data.length); System.arraycopy(tail, 0, body, head.length + data.length, tail.length);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .header("User-Agent", "Firearms-plugin/" + plugin.getPluginMeta().getVersion() + " (Minecraft resource pack host)")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + res.statusCode() + ": " + res.body().trim());
        String out = res.body().trim();
        if (!out.startsWith("http")) throw new IllegalStateException("unexpected reply: " + out);
        return out;
    }

    private String uploadCatbox(File f) throws Exception { return post("https://catbox.moe/user/api.php", "fileToUpload", f, "reqtype", "fileupload"); }

    /** The host players reach us by: config pack.host.address, else the address this player connected with. */
    String addressFor(Player p) {
        String cfg = plugin.getConfig().getString("pack.host.address", "");
        if (cfg != null && !cfg.isBlank()) return cfg.trim();
        try { var vh = p.getVirtualHost(); if (vh != null && vh.getHostString() != null && !vh.getHostString().isBlank()) return vh.getHostString(); } catch (Throwable ignored) { }
        String ip = plugin.getServer().getIp();
        if (ip != null && !ip.isBlank()) return ip;
        try { return java.net.InetAddress.getLocalHost().getHostAddress(); } catch (Exception e) { return "localhost"; }
    }

    /** host:port the player reached the Minecraft server by (the handshake's address, or pack.host.address). */
    String hostPort(Player p) {
        String host = addressFor(p);
        int port = plugin.getServer().getPort();
        String cfg = plugin.getConfig().getString("pack.host.address", "");
        if (cfg == null || cfg.isBlank()) try { var vh = p.getVirtualHost(); if (vh != null && vh.getPort() > 0) port = vh.getPort(); } catch (Throwable ignored) { }
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";   // a bare IPv6 literal
        return host + ":" + port;
    }

    /** The URL this player should download, or null (with lastProblem set) when nothing can be sent. */
    public String urlFor(Player p) {
        switch (mode()) {
            case "rpengine" -> { return "(merged into RP Engine's pack)"; }
            case "same-port" -> { if (samePort == null) return null; return "http://" + hostPort(p) + "/firearms/" + (sha1.isEmpty() ? "pack" : sha1) + ".zip"; }
            case "self" -> { if (server == null) return null; return "http://" + addressFor(p) + ":" + port() + "/Firearms-pack.zip?v=" + (sha1.isEmpty() ? "0" : sha1.substring(0, 12)); }
            case "upload" -> { if (uploadedUrl.isEmpty() || !uploadedSha1.equals(sha1)) return null; return uploadedUrl; }
            case "url" -> { String u = plugin.getConfig().getString("pack.host.url", ""); return u == null || u.isBlank() ? null : u.trim(); }
            default -> { return null; }
        }
    }

    public void send(Player p) {
        if (!enabled()) return;
        if (sha1.isEmpty()) refreshHash();
        if (sha1.isEmpty()) return;
        if (mode().equals("rpengine")) return;   // RP Engine sends its merged pack itself
        if (combiner()) return;                  // 0.47: PackCombiner sends the one combined pack that contains ours
        if (ownHostDeferred && plugin.getServer().getCurrentTick() > 20 * 60) ensureOwnHost();   // a minute of grace: the combiner builds its first pack 3 s after start
        String url = urlFor(p);
        if (url == null) return;
        try {
            ResourcePackInfo info = ResourcePackInfo.resourcePackInfo(PACK_ID, URI.create(url), sha1);
            boolean required = plugin.getConfig().getBoolean("pack.host.required", false);
            Component prompt = Component.text(plugin.getConfig().getString("pack.host.prompt", "Firearms gun models"));
            p.sendResourcePacks(ResourcePackRequest.resourcePackRequest().packs(info).replace(false).required(required).prompt(prompt).build());
        } catch (Exception e) { plugin.getLogger().warning("Could not send the pack to " + p.getName() + ": " + e); }
    }

    private org.bukkit.scheduler.BukkitTask pendingReload;
    private volatile boolean handoverChanged;

    /** RP Engine rebuilds and zips the whole merged bundle inside reload(), on the main thread: with a big pack that
     *  is many seconds in which the server does not tick (Paper's watchdog prints a thread dump after 50 s, no crash).
     *  So the reload is batched: it runs `pack.host.rpengine-reload-delay` seconds after the LAST pack build, several
     *  /firearms pose tweaks in a row cost one pause, and admins are told it is coming. 0 = reload immediately,
     *  -1 = never reload from here (run /rp reload yourself, e.g. at a quiet time). */
    public void sendAll() {
        if (mode().equals("rpengine")) {
            handOver(this::scheduleRpReload);
            return;
        }
        for (Player p : plugin.getServer().getOnlinePlayers()) send(p);
    }

    /** Hash, unpack and compare off the main thread (thousands of files), then `then` on it when RP Engine has something new to build. */
    private void handOver(Runnable then) {
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            boolean ok; synchronized (this) { ok = installIntoRpEngine(); }
            if (!plugin.isEnabled()) return;
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (!ok) return;
                if (!handoverChanged) { plugin.getLogger().info("Pack host: the Firearms pack is unchanged - RP Engine keeps its current build."); return; }
                then.run();
            });
        });
    }

    private void scheduleRpReload() {
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zip())) { if (zf.size() > 20000) notifyAdmins("The Firearms pack has " + zf.size() + " files - RP Engine reads every one on the main thread at each reload and start (a minute or more, Paper's watchdog may restart the server). pack.host.mode: auto (same-port) is strongly recommended."); } catch (Exception ignored) { }
            int delay = plugin.getConfig().getInt("pack.host.rpengine-reload-delay", 20);
            if (delay < 0) { notifyAdmins("Firearms pack handed to RP Engine - run /rp reload when convenient (the server pauses while RP Engine rebuilds its pack)."); return; }
            if (pendingReload != null && !pendingReload.isCancelled()) pendingReload.cancel();
            if (delay == 0) { reloadRpEngine(); return; }
            notifyAdmins("Firearms pack handed to RP Engine - it rebuilds in " + delay + " s (the server pauses for the rebuild; more /firearms pose changes before then are batched into the same rebuild).");
            pendingReload = plugin.getServer().getScheduler().runTaskLater(plugin, () -> { pendingReload = null; reloadRpEngine(); }, delay * 20L);
    }

    private void reloadRpEngine() {
        long t0 = System.currentTimeMillis();
        try { ((ai.resourcepack.engine.RPEnginePlugin) org.bukkit.Bukkit.getPluginManager().getPlugin("RPEngine")).reload(); } catch (Throwable t) { plugin.getLogger().warning("RP Engine reload failed: " + t); return; }
        long ms = System.currentTimeMillis() - t0;
        plugin.getLogger().info("RP Engine rebuilt its pack in " + ms + " ms (the server did not tick meanwhile).");
        if (ms > 5000) notifyAdmins("RP Engine took " + (ms / 1000) + " s to rebuild the pack (the server paused). Fewer files help: keep anim.max-frames modest and let unmoved parts share files (automatic); or set pack.host.rpengine-reload-delay: -1 and run /rp reload at quiet times.");
    }

    private void notifyAdmins(String msg) {
        plugin.getLogger().info(msg);
        for (Player a : plugin.getServer().getOnlinePlayers()) if (a.hasPermission("firearms.admin")) a.sendMessage(Component.text("[Firearms] " + msg, NamedTextColor.YELLOW));
    }

    /** One line for /firearms pack and the console: what is being sent and what is wrong. */
    public String status() {
        if (!enabled()) return "pack host disabled (pack.host.enabled: false) - install the pack manually.";
        if (!lastProblem.isEmpty()) return "pack host PROBLEM: " + lastProblem;
        return switch (mode()) {
            case "rpengine" -> "pack host: RP Engine mode - the Firearms pack is part of RP Engine's pack (plugins/RPEngine/content/firearms) and RP Engine delivers it.";
            case "same-port" -> samePort == null ? "pack host not running." : "pack host: same-port mode - the zip is served on the Minecraft port itself (" + samePort.served() + " download(s) so far); players get http://<their server address>/firearms/<sha1>.zip" + (plugin.getConfig().getString("pack.host.address", "").isBlank() ? "" : ", pack.host.address=" + plugin.getConfig().getString("pack.host.address")) + ".";
            case "self" -> server == null ? "pack host not running." : "pack host: built-in server on port " + port() + " (open it to players; address = the one they connect with" + (plugin.getConfig().getString("pack.host.address", "").isBlank() ? "" : ", pack.host.address=" + plugin.getConfig().getString("pack.host.address")) + ").";
            case "upload" -> uploadedUrl.isEmpty() ? "pack host: upload mode, nothing uploaded yet (uploading / run /firearms pack)." : "pack host: " + (configuredMode().equals("auto") ? "auto (upload)" : "upload mode") + ", players get " + uploadedUrl + (uploadedSha1.equals(sha1) ? "" : " (OUTDATED - run /firearms pack)");
            case "url" -> "pack host: url mode, players get " + plugin.getConfig().getString("pack.host.url", "");
            default -> "pack host: unknown mode '" + mode() + "'";
        };
    }

    /** A client told us how our pack went: a failed download is the admin's problem to see, not the player's. */
    @org.bukkit.event.EventHandler
    public void onStatus(PlayerResourcePackStatusEvent e) {
        if (e.getID() == null || !e.getID().equals(PACK_ID)) return;
        var st = e.getStatus();
        if (st == PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED || st == PlayerResourcePackStatusEvent.Status.ACCEPTED || st == PlayerResourcePackStatusEvent.Status.DOWNLOADED) return;
        if (st == PlayerResourcePackStatusEvent.Status.DECLINED) return;
        String url = urlFor(e.getPlayer());
        String hint = switch (mode()) {
            case "same-port" -> "the client could not fetch " + url + " - is the server behind a proxy (Velocity/Bungee pass only the game protocol)? Then set pack.host.mode: upload. Otherwise set pack.host.address to the host players use.";
            case "self" -> "the client could not fetch " + url + " - port " + port() + " is not reachable from outside (open it in the firewall / hosting panel, or set pack.host.address to the public host/IP), or switch to pack.host.mode: upload (no port needed).";
            case "upload" -> "the client could not fetch " + url + " - the file host may be blocked for that player; try pack.host.mode: self or url.";
            default -> "the client could not fetch " + url + " - check that the URL serves the CURRENT Firearms-pack.zip (sha1 " + sha1 + ").";
        };
        lastProblem = st + " for " + e.getPlayer().getName() + ": " + hint;
        if (System.currentTimeMillis() - lastFailLog > 10_000) {
            lastFailLog = System.currentTimeMillis();
            plugin.getLogger().warning("Resource pack " + st + " for " + e.getPlayer().getName() + ": " + hint);
            for (Player a : plugin.getServer().getOnlinePlayers()) if (a.hasPermission("firearms.admin"))
                a.sendMessage(Component.text("[Firearms] pack " + st.name().toLowerCase(Locale.ROOT).replace('_', ' ') + " for " + e.getPlayer().getName() + ": " + hint, NamedTextColor.YELLOW));
        }
    }
}
