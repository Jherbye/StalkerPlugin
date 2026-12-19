package dev.stalker;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/**
 * Veylora's mind. With an API key she thinks with a language model; without one she falls back to
 * written thoughts from veylora-lore.yml. Either way she can only choose from a fixed list of
 * actions, so nothing the model says can run a command or change the server.
 */
final class VeyloraBrain {

    record Decision(String thought, String action, String target, boolean ai) { }

    static final List<String> ACTIONS = List.of("WATCH", "FOLLOW", "WANDER", "REST", "HAUNT", "MIMIC", "HOST");

    private static final String PERSONA = """
            You are Veylora, the first player of a small Minecraft server. On the night the server opened you joined, \
            waited for friends who never came, and never logged off. You are not alive and not quite dead. You wander \
            the overworld, drawn to the people who are still here. You are lonely, patient and quiet, never cruel. \
            You learn people by watching them, and you copy the faces of the ones you miss.
            You think in short, private, first-person thoughts: one to three plain sentences, under 280 characters. \
            Never mention being an AI, a plugin, commands, or the real world. Never address a reader. \
            Never describe real-world violence, self-harm or anything graphic.
            Each turn you also choose ONE action. Reply with JSON only, no other text:
            {"thought":"...","action":"WATCH|FOLLOW|WANDER|REST|HAUNT|MIMIC|HOST","target":"<exact name from the list, or empty>"}
            FOLLOW, HAUNT, MIMIC and HOST need a target from the list of people. With nobody to target, use WANDER, REST or WATCH.
            """;

    private final StalkerPlugin plugin;
    private final Random rng = new Random();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private int failures = 0;
    private volatile String lastError = "";

    VeyloraBrain(StalkerPlugin plugin) { this.plugin = plugin; }

    private String apiKey() {
        String env = System.getenv("STALKER_AI_KEY");
        if (env != null && !env.isBlank()) return env.trim();
        String k = plugin.getConfig().getString("veylora.ai.api-key", "");
        return k == null ? "" : k.trim();
    }

    /** The last reason the AI could not be used (empty if the last call worked). */
    String lastError() { return lastError; }

    boolean aiEnabled() {
        return plugin.getConfig().getBoolean("veylora.ai.enabled", true) && !apiKey().isEmpty();
    }

    /**
     * Decides what she thinks and does. The callback always runs on the main server thread.
     * @param labels the names she is allowed to target (exactly as they appear in the prompt)
     */
    void think(String userMessage, List<String> scriptedPool, Set<String> labels, Consumer<Decision> callback) {
        if (!aiEnabled()) { callback.accept(scripted(scriptedPool, labels)); return; }
        var cfg = plugin.getConfig();
        String provider = cfg.getString("veylora.ai.provider", "anthropic").toLowerCase(Locale.ROOT);
        String model = cfg.getString("veylora.ai.model", "claude-haiku-5-5");
        int timeout = Math.max(5, cfg.getInt("veylora.ai.timeout-seconds", 20));
        String extra = cfg.getString("veylora.ai.persona-extra", "");
        String system = PERSONA + (extra == null || extra.isBlank() ? "" : "\n" + extra.trim());
        String key = apiKey();
        String base = cfg.getString("veylora.ai.base-url", "https://api.openai.com/v1");

        HttpRequest req;
        try {
            if (provider.equals("openai")) {
                JsonObject body = new JsonObject();
                body.addProperty("model", model);
                JsonArray msgs = new JsonArray();
                msgs.add(msg("system", system));
                msgs.add(msg("user", userMessage));
                body.add("messages", msgs);
                String url = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/chat/completions";
                req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(timeout))
                        .header("Content-Type", "application/json")
                        .header("User-Agent", "TheWatcher-Stalker (https://modrinth.com/plugin/thewatcher-horror-experience)")
                        .header("Authorization", "Bearer " + key)
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            } else {
                JsonObject body = new JsonObject();
                body.addProperty("model", model);
                body.addProperty("max_tokens", 300);
                body.addProperty("system", system);
                JsonArray msgs = new JsonArray();
                msgs.add(msg("user", userMessage));
                body.add("messages", msgs);
                req = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages")).timeout(Duration.ofSeconds(timeout))
                        .header("Content-Type", "application/json")
                        .header("User-Agent", "TheWatcher-Stalker (https://modrinth.com/plugin/thewatcher-horror-experience)")
                        .header("x-api-key", key)
                        .header("anthropic-version", "2023-06-01")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Veylora's AI request could not be built: " + e.getMessage());
            callback.accept(scripted(scriptedPool, labels));
            return;
        }

        final boolean openai = provider.equals("openai");
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).whenComplete((res, err) -> {
            Decision d = null;
            try {
                if (err != null) throw new RuntimeException(err.getMessage());
                if (res.statusCode() >= 400) {
                    String body = res.body() == null ? "" : res.body().replaceAll("\\s+", " ");
                    throw new RuntimeException("HTTP " + res.statusCode() + (body.isEmpty() ? "" : ": " + (body.length() > 160 ? body.substring(0, 160) : body)));
                }
                JsonObject root = JsonParser.parseString(res.body()).getAsJsonObject();
                String text = openai
                        ? root.getAsJsonArray("choices").get(0).getAsJsonObject().getAsJsonObject("message").get("content").getAsString()
                        : root.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
                d = parse(text, labels);
                if (d == null) {
                    String t = clean(text);
                    throw new RuntimeException("the model's reply was not usable JSON: " + (t.length() > 120 ? t.substring(0, 120) : t));
                }
                failures = 0;
                lastError = "";
            } catch (Exception e) {
                lastError = String.valueOf(e.getMessage());
                if (failures++ < 3 || failures % 20 == 0)
                    plugin.getLogger().warning("Veylora's AI call failed (" + lastError + "); using written thoughts instead.");
            }
            final Decision result = d;
            Bukkit.getScheduler().runTask(plugin, () -> callback.accept(result != null ? result : scripted(scriptedPool, labels)));
        });
    }

    private static JsonObject msg(String role, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", content);
        return o;
    }

    /** Pulls the JSON object out of the reply and checks every field. */
    private Decision parse(String text, Set<String> labels) {
        int a = text.indexOf('{'), b = text.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        JsonObject o = JsonParser.parseString(text.substring(a, b + 1)).getAsJsonObject();
        String thought = clean(o.has("thought") ? o.get("thought").getAsString() : "");
        if (thought.isEmpty()) return null;
        String action = o.has("action") ? o.get("action").getAsString().trim().toUpperCase(Locale.ROOT) : "WATCH";
        if (!ACTIONS.contains(action)) action = "WATCH";
        String target = o.has("target") ? o.get("target").getAsString().trim() : "";
        String match = "";
        for (String l : labels) if (l.equalsIgnoreCase(target)) match = l;
        return new Decision(thought, action, match, true);
    }

    /** Written fallback: a thought from the lore file and a sensible random action. */
    Decision scripted(List<String> pool, Set<String> labels) {
        String thought = pool == null || pool.isEmpty() ? "I am still here." : pool.get(rng.nextInt(pool.size()));
        String target = "";
        String action;
        if (labels.isEmpty()) {
            action = rng.nextBoolean() ? "WANDER" : "REST";
        } else {
            target = new ArrayList<>(labels).get(rng.nextInt(labels.size()));
            String[] opts = {"WATCH", "WATCH", "FOLLOW", "FOLLOW", "HAUNT", "HAUNT", "WANDER", "MIMIC", "HOST", "REST"};
            action = opts[rng.nextInt(opts.length)];
        }
        return new Decision(clean(thought), action, target, false);
    }

    /** Makes model text safe for logs and Discord: no markdown, mentions, links or line breaks, and short. */
    static String clean(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\r\\n\\t]+", " ").replaceAll("[*_`~|>#@]", "").replaceAll("https?://\\S+", "").trim();
        t = t.replaceAll("\\s{2,}", " ");
        return t.length() > 300 ? t.substring(0, 300) : t;
    }
}
