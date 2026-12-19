package dev.stalker;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Veylora: the first player, who joined and never left. Optional, server-wide and permanent once started.
 * She has a position in the overworld that survives restarts, a mind (see VeyloraBrain), places to find,
 * a lore progress that is posted to Discord, and a log file of everything she does.
 */
final class VeyloraManager implements Listener {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final StalkerPlugin plugin;
    private final DiscordHook discord;
    private final VeyloraBrain brain;
    private final Random rng = new Random();
    private final File stateFile, logFile, loreFile;
    private YamlConfiguration lore = new YamlConfiguration();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Stalker-Veylora-IO");
        t.setDaemon(true);
        return t;
    });

    // ---- persistent state ----
    private boolean started, revealed;
    private long startedAt;
    private int phase = 1;
    private String worldName = "";
    private double x, z;
    private String goalType = "NONE";            // NONE | PLAYER | SITE | POINT
    private String goalPlayer = "";
    private double goalX, goalZ;
    private long goalUntil;
    private long lastThought;
    private final Deque<String> thoughts = new ArrayDeque<>();
    private final Map<String, String[]> clues = new LinkedHashMap<>();                 // id -> {player, epochMs}
    private final Map<String, VeyloraStructures.Built> sites = new LinkedHashMap<>();
    private final List<VeyloraStructures.Clue> clueBlocks = new ArrayList<>();

    // ---- runtime only ----
    private long restUntil, holdUntil, lastIdleThought;
    private boolean building;
    private int stepCount;
    private String lastAction = "WATCH";
    private final Map<UUID, Long> lastEffect = new HashMap<>();
    private BukkitTask moveTask, presenceTask, thinkTask, saveTask;

    VeyloraManager(StalkerPlugin plugin, DiscordHook discord) {
        this.plugin = plugin;
        this.discord = discord;
        this.brain = new VeyloraBrain(plugin);
        this.stateFile = new File(plugin.getDataFolder(), "veylora.yml");
        this.logFile = new File(plugin.getDataFolder(), "veylora-log.txt");
        this.loreFile = new File(plugin.getDataFolder(), "veylora-lore.yml");
    }

    boolean isStarted() { return started; }

    // ───────────────────────── lore file ─────────────────────────

    private void loadLore() {
        if (!loreFile.exists()) plugin.saveResource("veylora-lore.yml", false);
        YamlMerge.merge(plugin, "veylora-lore.yml");
        lore = YamlConfiguration.loadConfiguration(loreFile);
    }

    private String text(String path, String fallback) { return lore.getString(path, fallback); }

    private ItemStack bookFor(String id) {
        String title = lore.getString("books." + id + ".title", "A torn page");
        List<String> pages = lore.getStringList("books." + id + ".pages");
        if (pages.isEmpty()) pages = List.of("The ink has run. Nothing can be read.");
        return VeyloraStructures.book(title, "Veylora", pages);
    }

    // ───────────────────────── lifecycle ─────────────────────────

    void load() {
        loadLore();
        if (!stateFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(stateFile);
        started = y.getBoolean("started", false);
        if (!started) return;
        revealed = y.getBoolean("revealed", false);
        startedAt = y.getLong("startedAt", System.currentTimeMillis());
        phase = Math.max(1, Math.min(3, y.getInt("phase", 1)));
        worldName = y.getString("world", "");
        x = y.getDouble("x");
        z = y.getDouble("z");
        goalType = y.getString("goal.type", "NONE");
        goalPlayer = y.getString("goal.player", "");
        goalX = y.getDouble("goal.x");
        goalZ = y.getDouble("goal.z");
        goalUntil = y.getLong("goal.until", 0);
        lastThought = y.getLong("lastThought", 0);
        thoughts.addAll(y.getStringList("thoughts"));
        ConfigurationSection cs = y.getConfigurationSection("clues");
        if (cs != null) for (String id : cs.getKeys(false))
            clues.put(id, new String[]{cs.getString(id + ".by", "someone"), cs.getString(id + ".at", "0")});
        ConfigurationSection ss = y.getConfigurationSection("sites");
        if (ss != null) for (String n : ss.getKeys(false))
            sites.put(n, new VeyloraStructures.Built(n, ss.getString(n + ".world", worldName),
                    ss.getInt(n + ".x"), ss.getInt(n + ".y"), ss.getInt(n + ".z"), List.of()));
        for (String s : y.getStringList("clueBlocks")) {
            String[] f = s.split("\\|");
            if (f.length != 6) continue;
            try {
                clueBlocks.add(new VeyloraStructures.Clue(f[0], f[1], Integer.parseInt(f[2]), Integer.parseInt(f[3]),
                        Integer.parseInt(f[4]), Boolean.parseBoolean(f[5])));
            } catch (NumberFormatException ignored) { }
        }
        resume();
    }

    private void resume() {
        log("SYSTEM", "The server started. Veylora is still here. Day " + day() + ", phase " + phase + ".");
        plugin.getLogger().info("Veylora is still here. Day " + day() + ".");
        if (plugin.getConfig().getBoolean("veylora.discord.post-restart", true))
            discord.send(text("discord.restart", "*The server restarted. She is still here.* (day {day})").replace("{day}", String.valueOf(day())));
        startLoops();
        Bukkit.getScheduler().runTaskLater(plugin, () -> ensureSites(null), 20L * 20);
    }

    /** /stalker start veylora. There is deliberately no way to undo this from inside the game. */
    void start(CommandSender by) {
        if (started) {
            by.sendMessage("§7[Stalker] Veylora is already here. She has been since day 1.");
            return;
        }
        World w = resolveWorld();
        if (w == null) {
            by.sendMessage("§c[Stalker] Could not find the overworld. Set veylora.world in config.yml.");
            return;
        }
        started = true;
        revealed = false;
        startedAt = System.currentTimeMillis();
        phase = 1;
        worldName = w.getName();
        Location sp = w.getSpawnLocation();
        x = sp.getX();
        z = sp.getZ();
        goalType = "NONE";
        save();
        log("SYSTEM", "Veylora joined the server. Started by " + by.getName() + ".");
        discord.send(text("discord.started", "*A player joined the server. They never left.*"));
        by.sendMessage("§a[Stalker] Veylora has joined. She will never leave.");
        by.sendMessage("§7Building her places in the wilderness. This takes a moment; use /stalker veylora to see where.");
        startLoops();
        ensureSites(by);
    }

    void shutdown() {
        if (moveTask != null) moveTask.cancel();
        if (presenceTask != null) presenceTask.cancel();
        if (thinkTask != null) thinkTask.cancel();
        if (saveTask != null) saveTask.cancel();
        if (started) {
            log("SYSTEM", "The server is stopping. Veylora stays.");
            save();
        }
        io.shutdown();
        try { io.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    void restartLoops() { if (started) startLoops(); }

    private void startLoops() {
        for (BukkitTask t : new BukkitTask[]{moveTask, presenceTask, thinkTask, saveTask}) if (t != null) t.cancel();
        moveTask = Bukkit.getScheduler().runTaskTimer(plugin, this::moveTick, 200L, 600L);
        presenceTask = Bukkit.getScheduler().runTaskTimer(plugin, this::presenceTick, 300L, 400L);
        thinkTask = Bukkit.getScheduler().runTaskTimer(plugin, this::thinkTick, 400L, 1200L);
        saveTask = Bukkit.getScheduler().runTaskTimer(plugin, this::save, 6000L, 6000L);
    }

    // ───────────────────────── helpers ─────────────────────────

    private World resolveWorld() {
        String n = plugin.getConfig().getString("veylora.world", "");
        if (n != null && !n.isBlank()) {
            World w = Bukkit.getWorld(n);
            if (w != null) return w;
        }
        for (World w : Bukkit.getWorlds()) if (w.getEnvironment() == World.Environment.NORMAL) return w;
        return null;
    }

    private World world() {
        World w = worldName.isEmpty() ? null : Bukkit.getWorld(worldName);
        return w != null ? w : resolveWorld();
    }

    private long day() { return Math.max(1, (System.currentTimeMillis() - startedAt) / 86_400_000L + 1); }

    private boolean untouchable(Player p) {
        String perm = plugin.getConfig().getString("immune-permission", "stalker.immune");
        return perm != null && !perm.isEmpty() && p.hasPermission(perm);
    }

    private String where() {
        String mode = plugin.getConfig().getString("veylora.discord.coordinates", "approximate").toLowerCase(Locale.ROOT);
        return switch (mode) {
            case "hidden" -> "";
            case "exact" -> "x " + Math.round(x) + ", z " + Math.round(z);
            default -> "around x " + (Math.round(x / 100.0) * 100) + ", z " + (Math.round(z / 100.0) * 100);
        };
    }

    private void tell(CommandSender to, String msg) { if (to != null) to.sendMessage(msg); }

    // ───────────────────────── her places ─────────────────────────

    private void ensureSites(CommandSender notify) {
        if (!started || building) return;
        World w = world();
        if (w == null) return;
        if (sites.size() >= 3) return;
        building = true;
        ConfigurationSection cfg = plugin.getConfig().getConfigurationSection("veylora.structures");
        if (cfg == null) cfg = new YamlConfiguration();
        List<VeyloraStructures.Built> existing = new ArrayList<>(sites.values());
        VeyloraStructures.buildMissing(plugin, w, rng, cfg, this::bookFor, existing,
                b -> {
                    sites.put(b.name(), b);
                    clueBlocks.addAll(b.clues());
                    log("BUILD", "Built her " + b.name() + " at " + b.x() + ", " + b.y() + ", " + b.z());
                    tell(notify, "§7[Stalker] Built her " + b.name() + " at " + b.x() + ", " + b.y() + ", " + b.z());
                    save();
                },
                name -> {
                    log("BUILD", "Could not find a place for her " + name + " (it will be tried again at the next restart).");
                    tell(notify, "§e[Stalker] No suitable land found for the " + name + " yet. It will retry at the next restart.");
                },
                () -> {
                    building = false;
                    VeyloraStructures.Built cabin = sites.get("cabin");
                    if (cabin != null && Math.hypot(x - w.getSpawnLocation().getX(), z - w.getSpawnLocation().getZ()) < 5) {
                        x = cabin.x();
                        z = cabin.z();
                    }
                    save();
                    tell(notify, "§a[Stalker] Done. " + sites.size() + "/3 places built. Check /stalker veylora for coordinates.");
                });
    }

    private int totalClues() {
        Set<String> ids = new HashSet<>();
        for (VeyloraStructures.Clue c : clueBlocks) ids.add(c.id());
        return ids.size();
    }

    private String clueAt(Location l, boolean container) {
        if (l == null || l.getWorld() == null) return null;
        for (VeyloraStructures.Clue c : clueBlocks) {
            if (c.container() == container && c.world().equals(l.getWorld().getName())
                    && c.x() == l.getBlockX() && c.y() == l.getBlockY() && c.z() == l.getBlockZ()) return c.id();
        }
        return null;
    }

    @EventHandler
    public void onOpen(InventoryOpenEvent e) {
        if (!started || !(e.getPlayer() instanceof Player p)) return;
        String id = clueAt(e.getInventory().getLocation(), true);
        if (id != null) foundClue(id, p);
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (!started || e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND) return;
        if (e.getClickedBlock() == null) return;
        String id = clueAt(e.getClickedBlock().getLocation(), false);
        if (id != null) foundClue(id, e.getPlayer());
    }

    private void foundClue(String id, Player p) {
        if (clues.containsKey(id)) return;
        clues.put(id, new String[]{p.getName(), String.valueOf(System.currentTimeMillis())});
        int total = totalClues();
        phase = (total > 0 && clues.size() >= total) ? 3 : 2;
        log("CLUE", p.getName() + " found '" + id + "' (" + clues.size() + "/" + total + ")");
        if (plugin.getConfig().getBoolean("veylora.discord.post-discoveries", true)) {
            discord.send(text("discord.found." + id, "**{player}** found something of hers.").replace("{player}", p.getName())
                    + "\n> Progress: " + clues.size() + "/" + total);
        }
        if (phase == 3 && !revealed) {
            revealed = true;
            log("STORY", "The server has uncovered who Veylora is.");
            if (plugin.getConfig().getBoolean("veylora.discord.post-discoveries", true))
                discord.send(text("discord.revealed", "**The server has uncovered who Veylora was.** She knows."));
        }
        // she notices whoever found her things
        setGoalPlayer(p.getName(), 10);
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) plugin.trigger("footsteps", p, false); }, 100L);
        save();
    }

    // ───────────────────────── movement ─────────────────────────

    private void setGoalPlayer(String name, int minutes) {
        goalType = "PLAYER";
        goalPlayer = name;
        goalUntil = System.currentTimeMillis() + minutes * 60_000L;
        holdUntil = 0;
    }

    private void moveTick() {
        if (!started) return;
        World w = world();
        if (w == null) return;
        long now = System.currentTimeMillis();
        if (now < holdUntil) return;
        var cfg = plugin.getConfig();
        double speed = cfg.getDouble("veylora.speed-blocks-per-step", 40);
        double follow = cfg.getDouble("veylora.follow-distance", 70);
        double roam = cfg.getDouble("veylora.roam-radius", 2500);

        if (!goalType.equals("NONE") && now > goalUntil) goalType = "NONE";
        if (goalType.equals("PLAYER")) {
            Player t = Bukkit.getPlayerExact(goalPlayer);
            if (t == null || t.getWorld() != w) goalType = "NONE";
            else { goalX = t.getLocation().getX(); goalZ = t.getLocation().getZ(); }
        }
        if (goalType.equals("NONE")) pickGoal(w, roam, now, cfg.getInt("veylora.follow-minutes", 10));

        double dx = goalX - x, dz = goalZ - z, dist = Math.hypot(dx, dz);
        double stop = goalType.equals("PLAYER") ? follow : 8;
        if (dist <= stop) {
            if (!goalType.equals("PLAYER")) goalType = "NONE";
            return;
        }
        double step = Math.min(speed, dist - stop);
        double nx = x + dx / dist * step, nz = z + dz / dist * step;
        if (!w.getWorldBorder().isInside(new Location(w, nx, 64, nz))) { goalType = "NONE"; return; }
        x = nx;
        z = nz;
        if (++stepCount % 10 == 0) log("MOVE", "She is at " + Math.round(x) + ", " + Math.round(z) + ".");
    }

    private void pickGoal(World w, double roam, long now, int followMinutes) {
        double r = rng.nextDouble();
        if (r < 0.2 && !sites.isEmpty()) {
            VeyloraStructures.Built b = new ArrayList<>(sites.values()).get(rng.nextInt(sites.size()));
            goalType = "SITE";
            goalX = b.x();
            goalZ = b.z();
            goalUntil = now + 10 * 60_000L;
        } else if (r < 0.45) {
            List<Player> ps = new ArrayList<>();
            for (Player p : w.getPlayers()) if (!untouchable(p)) ps.add(p);
            if (!ps.isEmpty()) { setGoalPlayer(ps.get(rng.nextInt(ps.size())).getName(), followMinutes); return; }
            randomPoint(w, roam, now);
        } else {
            randomPoint(w, roam, now);
        }
    }

    private void randomPoint(World w, double roam, long now) {
        Location sp = w.getSpawnLocation();
        double a = rng.nextDouble() * Math.PI * 2, d = rng.nextDouble() * roam;
        goalType = "POINT";
        goalX = sp.getX() + Math.cos(a) * d;
        goalZ = sp.getZ() + Math.sin(a) * d;
        goalUntil = now + 20 * 60_000L;
    }

    // ───────────────────────── her presence (the haunting) ─────────────────────────

    private void presenceTick() {
        if (!started) return;
        World w = world();
        if (w == null) return;
        long now = System.currentTimeMillis();
        if (now < restUntil) return;
        var cfg = plugin.getConfig();
        double radius = cfg.getDouble("veylora.presence.radius", 110);
        double base = cfg.getDouble("veylora.presence.base-chance", 0.25);
        long gap = cfg.getLong("veylora.presence.min-seconds-between", 25) * 1000L;
        boolean nightOnly = cfg.getBoolean("veylora.presence.only-at-night", true);
        List<Double> mults = cfg.getDoubleList("veylora.presence.phase-multipliers");
        double mult = mults.isEmpty() ? 1.0 : mults.get(Math.min(phase, mults.size()) - 1);

        for (Player p : w.getPlayers()) {
            double d = Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z);
            if (d > radius) continue;
            Long last = lastEffect.get(p.getUniqueId());
            if (last != null && now - last < gap) continue;
            double chance = base * (1.0 - d / radius) * mult;
            if (rng.nextDouble() > chance) continue;
            String ev = pickEffect();
            if (ev != null && plugin.trigger(ev, p, nightOnly)) {
                lastEffect.put(p.getUniqueId(), now);
                if (cfg.getBoolean("veylora.log-effects", true))
                    log("HAUNT", ev + " on " + p.getName() + " (" + Math.round(d) + " blocks away)");
            }
        }
    }

    private String pickEffect() {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("veylora.presence.events");
        if (s == null) return "footsteps";
        double total = 0;
        for (String k : s.getKeys(false)) total += Math.max(0, s.getDouble(k));
        if (total <= 0) return null;
        double r = rng.nextDouble() * total;
        for (String k : s.getKeys(false)) {
            r -= Math.max(0, s.getDouble(k));
            if (r < 0) return k.toLowerCase(Locale.ROOT);
        }
        return null;
    }

    // ───────────────────────── her mind ─────────────────────────

    private void thinkTick() {
        if (!started) return;
        World w = world();
        if (w == null) return;
        var cfg = plugin.getConfig();
        long now = System.currentTimeMillis();
        long interval = cfg.getLong("veylora.ai.thought-interval-minutes", 8) * 60_000L;
        long idle = cfg.getLong("veylora.ai.idle-thought-minutes", 120) * 60_000L;

        List<Player> people = new ArrayList<>();
        for (Player p : w.getPlayers()) if (!untouchable(p)) people.add(p);

        if (people.isEmpty()) {                       // nobody here: a rare, quiet thought, no AI call
            if (now - lastThought >= idle && now - lastIdleThought >= idle) {
                lastIdleThought = now;
                lastThought = now;
                applyDecision(brain.scripted(lore.getStringList("thoughts.idle"), Set.of()), Map.of());
            }
            return;
        }
        if (now - lastThought < interval) return;
        lastThought = now;

        boolean names = cfg.getBoolean("veylora.ai.send-player-names", true);
        Map<String, String> labelToName = new LinkedHashMap<>();
        StringBuilder who = new StringBuilder();
        int n = 1;
        for (Player p : people) {
            if (labelToName.size() >= 8) break;
            String label = names ? p.getName() : "Person" + n++;
            labelToName.put(label.toLowerCase(Locale.ROOT), p.getName());
            double d = Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z);
            if (who.length() > 0) who.append(", ");
            who.append(label).append(" (about ").append(Math.round(d / 10.0) * 10).append(" blocks away)");
        }
        Set<String> labels = new LinkedHashSet<>();
        for (String k : labelToName.keySet()) {
            // restore the display casing used in the prompt
            String real = labelToName.get(k);
            labels.add(names ? real : k.substring(0, 1).toUpperCase(Locale.ROOT) + k.substring(1));
        }

        long t = w.getTime();
        String when = (t >= 13000 && t <= 23000) ? "night" : "day";
        String phaseText = switch (phase) {
            case 1 -> "Nobody knows you exist yet.";
            case 2 -> "Some of them have found traces of you.";
            default -> "They know who you were.";
        };
        StringBuilder found = new StringBuilder();
        for (String id : clues.keySet()) {
            if (found.length() > 0) found.append(", ");
            found.append(lore.getString("books." + id + ".title", id));
        }
        StringBuilder past = new StringBuilder();
        int shown = 0;
        for (Iterator<String> it = thoughts.descendingIterator(); it.hasNext() && shown < 4; shown++)
            past.append("- ").append(it.next()).append("\n");

        String user = "Day " + day() + " since you joined the server.\n"
                + "It is " + when + " in the world. " + phaseText + "\n"
                + "People in your world: " + who + ".\n"
                + "What the living have found of you: " + (found.length() == 0 ? "nothing yet" : found) + ".\n"
                + (past.length() == 0 ? "" : "Your recent thoughts:\n" + past)
                + "What do you think, and what do you do next?";

        brain.think(user, lore.getStringList("thoughts." + phase), labels, d -> applyDecision(d, labelToName));
    }

    private void applyDecision(VeyloraBrain.Decision d, Map<String, String> labelToName) {
        if (!started) return;
        long now = System.currentTimeMillis();
        String thought = d.thought();
        lastAction = d.action();
        thoughts.addLast(thought);
        while (thoughts.size() > 20) thoughts.pollFirst();

        Player target = null;
        if (d.target() != null && !d.target().isEmpty()) {
            String real = labelToName.get(d.target().toLowerCase(Locale.ROOT));
            if (real != null) target = Bukkit.getPlayerExact(real);
        }
        log("THOUGHT", "[" + (d.ai() ? "ai" : "written") + "] " + thought + " | action=" + d.action()
                + (target != null ? " target=" + target.getName() : ""));
        if (plugin.getConfig().getBoolean("veylora.discord.post-thoughts", true)) {
            StringBuilder sb = new StringBuilder("🕯️ *" + thought + "*\n> Day " + day() + " · " + d.action().toLowerCase(Locale.ROOT));
            String loc = where();
            if (!loc.isEmpty()) sb.append(" · ").append(loc);
            discord.send(sb.toString());
        }

        int followMinutes = plugin.getConfig().getInt("veylora.follow-minutes", 10);
        boolean nightOnly = plugin.getConfig().getBoolean("veylora.presence.only-at-night", true);
        switch (d.action()) {
            case "FOLLOW" -> { if (target != null) setGoalPlayer(target.getName(), followMinutes); else goalType = "NONE"; }
            case "WANDER" -> goalType = "NONE";
            case "REST" -> {
                VeyloraStructures.Built crypt = sites.get("crypt");
                if (crypt != null) { goalType = "SITE"; goalX = crypt.x(); goalZ = crypt.z(); goalUntil = now + 15 * 60_000L; }
                restUntil = now + 10 * 60_000L;
            }
            case "HAUNT" -> {
                if (target != null) {
                    String[] opts = {"footsteps", "ambient", "torches", "figure"};
                    String ev = opts[rng.nextInt(opts.length)];
                    boolean ok = plugin.trigger(ev, target, nightOnly);
                    log("HAUNT", ev + " on " + target.getName() + (ok ? "" : " (not possible right now)"));
                    setGoalPlayer(target.getName(), followMinutes);
                }
            }
            case "MIMIC", "HOST" -> {
                if (target != null) {
                    String ev = d.action().toLowerCase(Locale.ROOT);
                    boolean ok = plugin.trigger(ev, target, nightOnly);
                    log("HAUNT", ev + " on " + target.getName() + (ok ? "" : " (not possible right now)"));
                }
            }
            default -> holdUntil = now + 2 * 60_000L;           // WATCH: stand still for a while
        }
        save();
    }

    // ───────────────────────── files ─────────────────────────

    private void save() {
        if (!started) return;
        YamlConfiguration y = new YamlConfiguration();
        y.set("data-version", 1);
        y.set("started", true);
        y.set("revealed", revealed);
        y.set("startedAt", startedAt);
        y.set("phase", phase);
        y.set("world", worldName);
        y.set("x", Math.round(x * 10) / 10.0);
        y.set("z", Math.round(z * 10) / 10.0);
        y.set("goal.type", goalType);
        y.set("goal.player", goalPlayer);
        y.set("goal.x", Math.round(goalX));
        y.set("goal.z", Math.round(goalZ));
        y.set("goal.until", goalUntil);
        y.set("lastThought", lastThought);
        y.set("thoughts", new ArrayList<>(thoughts));
        for (var e : clues.entrySet()) {
            y.set("clues." + e.getKey() + ".by", e.getValue()[0]);
            y.set("clues." + e.getKey() + ".at", e.getValue()[1]);
        }
        for (var s : sites.values()) {
            y.set("sites." + s.name() + ".world", s.world());
            y.set("sites." + s.name() + ".x", s.x());
            y.set("sites." + s.name() + ".y", s.y());
            y.set("sites." + s.name() + ".z", s.z());
        }
        List<String> cb = new ArrayList<>();
        for (VeyloraStructures.Clue c : clueBlocks)
            cb.add(c.id() + "|" + c.world() + "|" + c.x() + "|" + c.y() + "|" + c.z() + "|" + c.container());
        y.set("clueBlocks", cb);
        try {
            plugin.getDataFolder().mkdirs();
            y.save(stateFile);
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not save veylora.yml: " + ex.getMessage());
        }
    }

    /** Appends a line to veylora-log.txt (on a background thread). */
    void log(String type, String msg) {
        String line = "[" + LocalDateTime.now().format(TS) + "] " + type + ": " + msg + System.lineSeparator();
        try {
            io.execute(() -> {
                try {
                    plugin.getDataFolder().mkdirs();
                    if (logFile.exists() && logFile.length() > 5_000_000L) {
                        Files.move(logFile.toPath(), new File(plugin.getDataFolder(), "veylora-log.old.txt").toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    Files.writeString(logFile.toPath(), line, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException ignored) { }
            });
        } catch (RuntimeException ignored) { }       // executor already shut down
    }

    // ───────────────────────── status (for staff) ─────────────────────────

    List<String> statusLines() {
        List<String> out = new ArrayList<>();
        if (!started) {
            out.add("§7[Stalker] Veylora has not joined yet. Use §f/stalker start veylora§7 when you are ready. It cannot be undone.");
            return out;
        }
        out.add("§a[Stalker] Veylora §7- day §f" + day() + "§7, story phase §f" + phase + "/3" + (revealed ? " §7(her story is known)" : ""));
        out.add("§7She is at §f" + Math.round(x) + ", " + Math.round(z) + " §7in §f" + worldName + "§7, doing: §f" + lastAction.toLowerCase(Locale.ROOT)
                + (goalType.equals("PLAYER") ? " §7(following §f" + goalPlayer + "§7)" : ""));
        out.add("§7Clues found: §f" + clues.size() + "/" + totalClues()
                + (clues.isEmpty() ? "" : " §7(" + String.join(", ", clues.keySet()) + ")"));
        for (var s : sites.values()) out.add("§7- her " + s.name() + ": §f" + s.x() + ", " + s.y() + ", " + s.z());
        if (sites.size() < 3) out.add("§e" + (3 - sites.size()) + " place(s) still to build; she retries at each restart.");
        out.add("§7Mind: §f" + (brain.aiEnabled() ? "AI" : "written thoughts only (no API key)")
                + "§7, Discord: §f" + (discord.enabled() ? "on" : "off"));
        if (!brain.lastError().isEmpty()) out.add("§eLast AI error: §f" + brain.lastError());
        if (!thoughts.isEmpty()) out.add("§7Last thought: §o" + thoughts.peekLast());
        return out;
    }
}
