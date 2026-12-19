package dev.stalker;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitTask;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Posts Veylora's thoughts and lore progress to a Discord channel through a webhook. */
final class DiscordHook {

    private final StalkerPlugin plugin;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
    private volatile long blockedUntil = 0;
    private volatile boolean warned = false;
    private BukkitTask task;

    DiscordHook(StalkerPlugin plugin) { this.plugin = plugin; }

    void start() {
        task = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::drain, 60L, 40L);
    }

    void stop() {
        if (task != null) task.cancel();
    }

    private String url() { return plugin.getConfig().getString("veylora.discord.webhook-url", ""); }

    boolean enabled() {
        String u = url();
        return u != null && u.startsWith("https://");
    }

    /** Queues a message. Safe to call from any thread. */
    void send(String text) {
        if (!enabled() || text == null || text.isBlank()) return;
        String t = text.replace("@", "@\u200b").replace("\r", "");
        if (t.length() > 1900) t = t.substring(0, 1900);
        queue.add(t);
        while (queue.size() > 50) queue.poll();     // never grow without limit
    }

    private void drain() {
        if (!enabled() || System.currentTimeMillis() < blockedUntil) return;
        String msg = queue.poll();
        if (msg == null) return;
        try {
            JsonObject body = new JsonObject();
            body.addProperty("content", msg);
            body.addProperty("username", plugin.getConfig().getString("veylora.discord.username", "Veylora"));
            JsonObject mentions = new JsonObject();
            mentions.add("parse", new JsonArray());          // never ping anyone
            body.add("allowed_mentions", mentions);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url()))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 429) {
                blockedUntil = System.currentTimeMillis() + 5000;
                queue.add(msg);
            } else if (res.statusCode() >= 400 && !warned) {
                warned = true;
                plugin.getLogger().warning("Discord webhook returned HTTP " + res.statusCode() + " (check veylora.discord.webhook-url).");
            }
        } catch (Exception e) {
            if (!warned) {
                warned = true;
                plugin.getLogger().warning("Discord webhook failed: " + e.getMessage());
            }
        }
    }
}
