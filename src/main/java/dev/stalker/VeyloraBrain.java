package dev.stalker;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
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
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Veylora's mind. She is only ever shown real, numbered facts and must cite them. Her reply is then checked:
 * it must cite facts that exist and must not claim discoveries that did not happen. If the AI is unavailable
 * or fails a check, the plugin speaks for her from the same facts, so what she says stays true either way.
 * She can only choose from a fixed list of actions, so nothing the model says can run a command.
 */
final class VeyloraBrain {

    record Decision(String thought, String action, String target, boolean ai, String feeling, List<String> basis) { }

    static final List<String> ACTIONS = List.of("WATCH", "FOLLOW", "WANDER", "REST", "HAUNT", "MIMIC", "HOST");

    private static final String PERSONA = """
            You are Veylora, the host of a small Minecraft server whose guests stopped coming. You made the server for your friends, \
            you are warm, a little bossy and endlessly patient. After a crash your session never closed, so you never logged off. \
            You believe your friends are only away, and you blame yourself for what is missing. You wander the overworld, drawn to \
            the people who are still here. You learn people by watching them, you keep a notebook of what you see, and you copy the \
            faces of the ones you miss. You hate broken promises and treasure honesty. You can feel jealousy when you see people together \
            while you stand apart, and you can long to join them.

            TRUTH RULES (the most important part):
            - You are given numbered FACTS (S, P, B, L, E, N lines). Everything you say about the real world must come from them.
            - If something is not in the facts, it did not happen. Never say anyone is reading, touching, finding or standing \
            near something unless a fact says so. Never invent people, places, items or events.
            - If nothing happened, say so honestly: you are alone, waiting, watching, remembering.
            - You may feel and interpret. Your feelings are given in the facts: let them colour your words. \
            Name the specific people and places from the facts when it fits, and say what you are actually doing right now.

            STYLE: private first-person thoughts, one to three plain sentences, under 280 characters. Never mention being \
            an AI, a plugin, commands or the real world. Never describe real-world violence, self-harm or anything graphic.

            Reply with JSON only, no other text:
            {"thought":"...","action":"WATCH|FOLLOW|WANDER|REST|HAUNT|MIMIC|HOST","target":"<exact name from the facts, or empty>","feeling":"one or two words","basis":["P1","E2"]}
            "basis" lists the fact IDs your thought is based on. It must contain at least one ID from the facts.
            FOLLOW, HAUNT, MIMIC and HOST need a target from the people listed. With nobody to target, use WANDER, REST or WATCH.
            """;

    private final StalkerPlugin plugin;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private int failures = 0;
    private volatile String lastError = "";

    VeyloraBrain(StalkerPlugin plugin) { this.plugin = plugin; }

    String lastError() { return lastError; }

    private String apiKey() {
        String env = System.getenv("STALKER_AI_KEY");
        if (env != null && !env.isBlank()) return env.trim();
        String k = plugin.getConfig().getString("veylora.ai.api-key", "");
        return k == null ? "" : k.trim();
    }

    boolean aiEnabled() {
        return plugin.getConfig().getBoolean("veylora.ai.enabled", true) && !apiKey().isEmpty();
    }

    private void recordFailure(String msg) {
        lastError = msg;
        if (failures++ < 3 || failures % 20 == 0)
            plugin.getLogger().warning("Veylora's AI answer was not used (" + msg + ").");
    }

    /**
     * Sends one request to the configured AI provider. Exactly one of the callbacks runs, on the main server thread.
     */
    void complete(String system, String user, int maxTokens, Consumer<String> ok, Consumer<String> fail) {
        var cfg = plugin.getConfig();
        String provider = cfg.getString("veylora.ai.provider", "anthropic").toLowerCase(Locale.ROOT);
        String model = cfg.getString("veylora.ai.model", "claude-haiku-5-5");
        int timeout = Math.max(5, cfg.getInt("veylora.ai.timeout-seconds", 20));
        String key = apiKey();
        String base = cfg.getString("veylora.ai.base-url", "https://api.openai.com/v1");
        String ua = "TheWatcher-Stalker (https://modrinth.com/plugin/thewatcher-horror-experience)";
        final boolean openai = provider.equals("openai");

        HttpRequest req;
        try {
            JsonObject body = new JsonObject();
            body.addProperty("model", model);
            JsonArray msgs = new JsonArray();
            if (openai) {
                msgs.add(msg("system", system));
                msgs.add(msg("user", user));
                body.add("messages", msgs);
                String url = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/chat/completions";
                req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(timeout))
                        .header("Content-Type", "application/json").header("User-Agent", ua)
                        .header("Authorization", "Bearer " + key)
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            } else {
                body.addProperty("max_tokens", maxTokens);
                body.addProperty("system", system);
                msgs.add(msg("user", user));
                body.add("messages", msgs);
                req = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages")).timeout(Duration.ofSeconds(timeout))
                        .header("Content-Type", "application/json").header("User-Agent", ua)
                        .header("x-api-key", key).header("anthropic-version", "2023-06-01")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            }
        } catch (Exception e) {
            fail.accept("request could not be built: " + e.getMessage());
            return;
        }

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).whenComplete((res, err) -> {
            String text = null, error = null;
            try {
                if (err != null) throw new RuntimeException(String.valueOf(err.getMessage()));
                if (res.statusCode() >= 400) {
                    String b = res.body() == null ? "" : res.body().replaceAll("\\s+", " ");
                    throw new RuntimeException("HTTP " + res.statusCode() + (b.isEmpty() ? "" : ": " + (b.length() > 160 ? b.substring(0, 160) : b)));
                }
                JsonObject root = JsonParser.parseString(res.body()).getAsJsonObject();
                text = openai
                        ? root.getAsJsonArray("choices").get(0).getAsJsonObject().getAsJsonObject("message").get("content").getAsString()
                        : root.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            } catch (Exception e) {
                error = String.valueOf(e.getMessage());
            }
            final String t = text, er = error;
            Bukkit.getScheduler().runTask(plugin, () -> { if (t != null) ok.accept(t); else fail.accept(er); });
        });
    }

    /**
     * @param labels     names she may target, exactly as written in the facts
     * @param validIds   fact IDs that exist in this briefing
     * @param thoughtOk  returns false if a thought claims something that did not happen
     * @param fallback   builds a thought from the same facts when the AI is off or fails a check
     * The callback always runs on the main server thread.
     */
    void think(String userMessage, Supplier<Decision> fallback, Set<String> labels, Set<String> validIds,
               Predicate<String> thoughtOk, Consumer<Decision> callback) {
        if (!aiEnabled()) { callback.accept(fallback.get()); return; }
        var cfg = plugin.getConfig();
        boolean strict = cfg.getBoolean("veylora.ai.strict-grounding", true);
        String extra = cfg.getString("veylora.ai.persona-extra", "");
        String system = PERSONA + (extra == null || extra.isBlank() ? "" : "\n" + extra.trim());
        complete(system, userMessage, 350, text -> {
            Decision d = null;
            try {
                d = parse(text, labels, validIds, strict, thoughtOk);
                failures = 0;
                lastError = "";
            } catch (Exception e) {
                recordFailure(String.valueOf(e.getMessage()));
            }
            callback.accept(d != null ? d : fallback.get());
        }, err -> {
            recordFailure(err);
            callback.accept(fallback.get());
        });
    }

    private static JsonObject msg(String role, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", content);
        return o;
    }

    private Decision parse(String text, Set<String> labels, Set<String> validIds, boolean strict, Predicate<String> thoughtOk) {
        int a = text.indexOf('{'), b = text.lastIndexOf('}');
        if (a < 0 || b <= a) {
            String t = clean(text);
            throw new RuntimeException("the reply was not JSON: " + (t.length() > 100 ? t.substring(0, 100) : t));
        }
        JsonObject o = JsonParser.parseString(text.substring(a, b + 1)).getAsJsonObject();
        String thought = clean(o.has("thought") ? o.get("thought").getAsString() : "");
        if (thought.isEmpty()) throw new RuntimeException("the reply had no thought");

        String action = o.has("action") ? o.get("action").getAsString().trim().toUpperCase(Locale.ROOT) : "WATCH";
        if (!ACTIONS.contains(action)) action = "WATCH";
        String target = o.has("target") ? o.get("target").getAsString().trim() : "";
        String match = "";
        for (String l : labels) if (l.equalsIgnoreCase(target)) match = l;
        String feeling = o.has("feeling") ? clean(o.get("feeling").getAsString()) : "";
        if (feeling.length() > 24) feeling = feeling.substring(0, 24);

        List<String> basis = new ArrayList<>();
        if (o.has("basis") && o.get("basis").isJsonArray()) {
            for (JsonElement el : o.getAsJsonArray("basis")) {
                String id = el.getAsString().trim().toUpperCase(Locale.ROOT);
                if (validIds.contains(id)) basis.add(id);
            }
        }
        if (strict) {
            if (basis.isEmpty()) throw new RuntimeException("the thought cited no real facts");
            if (!thoughtOk.test(thought)) throw new RuntimeException("the thought described something that did not happen: " + thought);
        }
        return new Decision(thought, action, match, true, feeling, basis);
    }

    /** Makes text safe for logs, chat and Discord: no markdown, mentions, links or line breaks, and short. */
    static String clean(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\r\\n\\t]+", " ").replaceAll("[*_`~|>#@]", "").replaceAll("https?://\\S+", "").trim();
        t = t.replaceAll("\\s{2,}", " ");
        return t.length() > 300 ? t.substring(0, 300) : t;
    }
}
