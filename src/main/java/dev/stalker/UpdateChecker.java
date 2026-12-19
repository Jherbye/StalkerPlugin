package dev.stalker;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scheduler.BukkitTask;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Checks Modrinth for a newer release and tells the console and online ops. */
final class UpdateChecker implements Listener {

    private static final String SLUG = "thewatcher-horror-experience";
    private static final String PAGE = "https://modrinth.com/plugin/" + SLUG;

    private final StalkerPlugin plugin;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String current;
    private volatile String latest = null;
    private BukkitTask task;

    UpdateChecker(StalkerPlugin plugin) {
        this.plugin = plugin;
        this.current = readVersion();
    }

    private String readVersion() {
        try (InputStream in = plugin.getResource("plugin.yml")) {
            if (in == null) return "0";
            return YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8)).getString("version", "0");
        } catch (Exception e) {
            return "0";
        }
    }

    void start() {
        if (!plugin.getConfig().getBoolean("update-checker.enabled", true)) return;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::check, 200L, 20L * 60 * 60 * 6);
    }

    void stop() {
        if (task != null) task.cancel();
    }

    private void check() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.modrinth.com/v2/project/" + SLUG + "/version"))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "TheWatcher-Stalker/" + current + " (" + PAGE + ")")
                    .GET().build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) return;
            JsonArray versions = JsonParser.parseString(res.body()).getAsJsonArray();
            boolean pre = plugin.getConfig().getBoolean("update-checker.include-prereleases", false);
            for (JsonElement el : versions) {                       // Modrinth lists the newest first
                JsonObject v = el.getAsJsonObject();
                String type = v.has("version_type") ? v.get("version_type").getAsString() : "release";
                if (!pre && !type.equals("release")) continue;
                String number = v.get("version_number").getAsString();
                if (isNewer(number, current)) {
                    boolean fresh = !number.equals(latest);
                    latest = number;
                    if (fresh) {
                        plugin.getLogger().warning("A new version is available: " + number + " (you have " + current + "). Download: " + PAGE);
                        if (plugin.getConfig().getBoolean("update-checker.notify-ops", true))
                            Bukkit.getScheduler().runTask(plugin, () -> {
                                for (Player p : Bukkit.getOnlinePlayers()) if (isStaff(p)) notify(p);
                            });
                    }
                } else {
                    latest = null;
                }
                return;                                             // only the newest matching release matters
            }
        } catch (Exception ignored) { }
    }

    private boolean isStaff(Player p) { return p.isOp() || p.hasPermission("stalker.admin"); }

    private void notify(Player p) {
        String v = latest;
        if (v == null) return;
        p.sendMessage(Component.text("[Stalker] ", NamedTextColor.YELLOW)
                .append(Component.text("Update available: " + v + " (you have " + current + "). ", NamedTextColor.GRAY))
                .append(Component.text("Click to download", NamedTextColor.AQUA).clickEvent(ClickEvent.openUrl(PAGE))));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (latest == null || !plugin.getConfig().getBoolean("update-checker.notify-ops", true)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline() && isStaff(p)) notify(p); }, 60L);
    }

    /** True if a is a higher version than b (compares the number groups, so 1.10.0 beats 1.9.0). */
    static boolean isNewer(String a, String b) {
        List<Integer> x = nums(a), y = nums(b);
        for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
            int p = i < x.size() ? x.get(i) : 0, q = i < y.size() ? y.get(i) : 0;
            if (p != q) return p > q;
        }
        return false;
    }

    private static List<Integer> nums(String s) {
        List<Integer> out = new ArrayList<>();
        for (String part : s.split("[^0-9]+")) {
            if (part.isEmpty()) continue;
            try { out.add(Integer.parseInt(part)); } catch (NumberFormatException ignored) { }
            if (out.size() >= 3) break;
        }
        return out;
    }
}
