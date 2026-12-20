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
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Veylora: the first player, who joined and never left. Optional, server-wide and permanent once started.
 * She has a position in the overworld that survives restarts, senses (see VeyloraSenses), a mind (see VeyloraBrain),
 * places to find, a lore progress that is posted to Discord, and a log file of everything she does.
 */
final class VeyloraManager implements Listener {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final StalkerPlugin plugin;
    private final DiscordHook discord;
    private final VeyloraBrain brain;
    private final VeyloraSenses senses;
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
        this.senses = new VeyloraSenses(plugin);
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

    private String clueTitle(String id) {
        return lore.getString("books." + id + ".title", id.equals("crypt_remains") ? "her remains" : id);
    }

    // ───────────────────────── lifecycle ─────────────────────────

    void load() {
        loadLore();
        Bukkit.getPluginManager().registerEvents(senses, plugin);
        if (!stateFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(stateFile);
        started = y.getBoolean("started", false);
        if (!started) return;
        senses.active = true;
        senses.load(y);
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
        senses.active = true;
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

    private List<Player> peopleIn(World w) {
        List<Player> l = new ArrayList<>();
        for (Player p : w.getPlayers()) if (!untouchable(p)) l.add(p);
        return l;
    }

    private String where() {
        String mode = plugin.getConfig().getString("veylora.discord.coordinates", "approximate").toLowerCase(Locale.ROOT);
        return switch (mode) {
            case "hidden" -> "";
            case "exact" -> "x " + Math.round(x) + ", z " + Math.round(z);
            default -> "around x " + (Math.round(x / 100.0) * 100) + ", z " + (Math.round(z / 100.0) * 100);
        };
    }

    private static String ago(long ms) {
        long m = ms / 60_000L;
        if (m < 1) return "less than a minute";
        if (m < 60) return m + " min";
        long h = m / 60;
        if (h < 48) return h + " h";
        return (h / 24) + " days";
    }

    private void tell(CommandSender to, String msg) { if (to != null) to.sendMessage(msg); }

    /** What she is doing right now, from her real state. */
    private String doingText(boolean masked) {
        long now = System.currentTimeMillis();
        if (now < restUntil) return "resting in her crypt";
        if (now < holdUntil) return "standing still, watching";
        return switch (goalType) {
            case "PLAYER" -> {
                String who = masked ? senses.lbl(goalPlayer) : goalPlayer;
                Player t = Bukkit.getPlayerExact(goalPlayer);
                String dist = t == null || t.getWorld() != world() ? ""
                        : " (about " + (Math.round(Math.hypot(t.getLocation().getX() - x, t.getLocation().getZ() - z) / 10.0) * 10) + " blocks behind)";
                yield "following " + who + dist;
            }
            case "SITE" -> "walking to one of her places";
            case "POINT" -> "wandering";
            default -> "standing still, listening";
        };
    }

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

    private Set<String> allClueIds() {
        Set<String> ids = new LinkedHashSet<>();
        for (VeyloraStructures.Clue c : clueBlocks) ids.add(c.id());
        return ids;
    }

    private int totalClues() { return allClueIds().size(); }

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
        String title = clueTitle(id);
        log("CLUE", p.getName() + " found '" + id + "' (" + clues.size() + "/" + total + ")");
        senses.addEvent("clue", p.getName() + " found " + title + ".", senses.lbl(p.getName()) + " found " + title + ".");
        senses.note(senses.lbl(p.getName()) + " found " + title + ".", day());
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
        setGoalPlayer(p.getName(), 10);                 // she notices whoever found her things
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
        senses.feel(x, z, peopleIn(w), 30);            // her feelings follow what she sees, even while standing still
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
            List<Player> ps = peopleIn(w);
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
        var cfg = plugin.getConfig();
        double radius = cfg.getDouble("veylora.presence.radius", 110);
        List<Player> people = peopleIn(w);
        for (Player p : people) senses.markRange(p, Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z) <= radius,
                Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z));
        senses.checkVisits(w, sites.values(), people);
        if (now < restUntil) return;

        double base = cfg.getDouble("veylora.presence.base-chance", 0.25);
        long gap = cfg.getLong("veylora.presence.min-seconds-between", 25) * 1000L;
        boolean nightOnly = cfg.getBoolean("veylora.presence.only-at-night", true);
        List<Double> mults = cfg.getDoubleList("veylora.presence.phase-multipliers");
        double mult = mults.isEmpty() ? 1.0 : mults.get(Math.min(phase, mults.size()) - 1);

        for (Player p : people) {
            double d = Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z);
            if (d > radius) continue;
            Long last = lastEffect.get(p.getUniqueId());
            if (last != null && now - last < gap) continue;
            double chance = base * (1.0 - d / radius) * mult;
            if (rng.nextDouble() > chance) continue;
            String ev = pickEffect();
            if (ev != null && plugin.trigger(ev, p, nightOnly)) {
                lastEffect.put(p.getUniqueId(), now);
                senses.addEvent("haunt", "You made the " + ev + " effect happen around " + p.getName() + ".",
                        "You made the " + ev + " effect happen around " + senses.lbl(p.getName()) + ".");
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
        List<Player> people = peopleIn(w);

        if (people.isEmpty()) {                       // nobody here: a rare, quiet thought, no AI call
            if (now - lastThought >= idle && now - lastIdleThought >= idle) {
                lastIdleThought = now;
                lastThought = now;
                List<String> say = new ArrayList<>(placeStatements(now));
                say.addAll(lore.getStringList("thoughts.idle"));
                String thought = say.isEmpty() ? "I am still here." : say.get(rng.nextInt(say.size()));
                applyDecision(new VeyloraBrain.Decision(VeyloraBrain.clean(thought), rng.nextBoolean() ? "WANDER" : "REST", "", false, "", List.of()), Map.of());
            }
            return;
        }
        if (now - lastThought < interval) return;
        long windowMin = lastThought == 0 ? interval / 60_000L : Math.min(60, Math.max(1, (now - lastThought) / 60_000L));
        lastThought = now;

        double perception = cfg.getDouble("veylora.ai.perception-radius", 200);
        List<Player> sorted = new ArrayList<>(people);
        sorted.sort(Comparator.comparingDouble(p -> Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z)));
        final List<Player> seen = sorted.size() > 6 ? new ArrayList<>(sorted.subList(0, 6)) : sorted;

        StringBuilder f = new StringBuilder();
        Set<String> ids = new LinkedHashSet<>();
        Map<String, String> labelToName = new LinkedHashMap<>();
        Set<String> labels = new LinkedHashSet<>();
        List<String> say = new ArrayList<>();             // true sentences she can fall back on

        long t = w.getTime();
        String when = (t >= 13000 && t <= 23000) ? "night" : "day";
        String weather = w.isThundering() ? "a thunderstorm" : w.hasStorm() ? "rain" : "clear sky";
        f.append("S1 Day ").append(day()).append(" since you joined. It is ").append(when).append(", with ").append(weather).append(".\n");
        ids.add("S1");
        f.append("S2 You stand in ").append(senses.biomeName(w, x, z)).append(". ").append(placeDistances()).append("\n");
        ids.add("S2");
        f.append("S3 ").append(senses.feelings()).append(" Right now you are ").append(doingText(true)).append(".\n");
        ids.add("S3");

        // people
        int i = 1;
        for (Player p : seen) {
            String id = "P" + i++;
            String label = senses.lbl(p.getName());
            f.append(id).append(" ").append(label).append(": ").append(senses.person(p, w, x, z, windowMin, perception)).append("\n");
            ids.add(id);
            labelToName.put(label.toLowerCase(Locale.ROOT), p.getName());
            labels.add(label);
            double d = Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z);
            if (d <= perception) {
                say.add("I am " + (Math.round(d / 10.0) * 10) + " blocks from " + label + ". " + capitalize(senses.brief(p, w)) + ".");
                if (senses.noteDue(p.getName()))
                    senses.note("Watched " + label + ": " + senses.brief(p, w) + ", near " + senses.biomeName(w, p.getLocation().getX(), p.getLocation().getZ()) + ".", day());
            }
        }

        // who is bonded with whom
        Memory mem = plugin.memory();
        int bi = 1;
        for (int a = 0; a < seen.size() && bi <= 3; a++) {
            for (int b = a + 1; b < seen.size() && bi <= 3; b++) {
                Player pa = seen.get(a), pb = seen.get(b);
                double bond = VeyloraSenses.bond(mem, pa, pb);
                if (bond < 600) continue;
                String id = "B" + bi++;
                double apart = pa.getWorld() == pb.getWorld() ? pa.getLocation().distance(pb.getLocation()) : 9999;
                String la = senses.lbl(pa.getName()), lb = senses.lbl(pb.getName());
                f.append(id).append(" ").append(la).append(" and ").append(lb).append(" have spent ").append(VeyloraSenses.duration(bond))
                        .append(" together in total. ").append(apart <= 32 ? "They are together right now, " + Math.round(apart) + " blocks apart." : "They are apart right now.").append("\n");
                ids.add(id);
                if (apart <= 32) say.add(la + " and " + lb + " have walked together for " + VeyloraSenses.duration(bond) + ". I stay where they cannot see me.");
            }
        }

        // her places
        int li = 1;
        for (VeyloraStructures.Built s : sites.values()) {
            String id = "L" + li++;
            f.append(id).append(" Your ").append(s.name()).append(": ");
            Long last = senses.visitAt.get(s.name());
            String by = senses.visitBy.get(s.name());
            if (last == null) f.append("nobody has ever come near it.");
            else f.append("the last person near it was ").append(senses.lbl(by == null ? "someone" : by)).append(", ").append(ago(now - last)).append(" ago.");
            List<String> near = new ArrayList<>();
            for (Player p : people)
                if (Math.hypot(p.getLocation().getX() - s.x(), p.getLocation().getZ() - s.z()) <= 60) near.add(senses.lbl(p.getName()));
            f.append(near.isEmpty() ? " Nobody is near it right now." : " Near it right now: " + String.join(", ", near) + ".");
            for (String cid : allClueIds()) {
                if (!cid.startsWith(s.name() + "_")) continue;
                String[] c = clues.get(cid);
                f.append(" ").append(capitalize(clueTitle(cid))).append(": ");
                f.append(c == null ? "not found by anyone yet." : "found by " + senses.lbl(c[0]) + " " + ago(now - parseLong(c[1])) + " ago.");
            }
            f.append("\n");
            ids.add(id);
        }
        say.addAll(placeStatements(now));

        // what really happened
        List<VeyloraSenses.Event> evs = new ArrayList<>(senses.events);
        int from = Math.max(0, evs.size() - 10);
        int ei = 1;
        for (VeyloraSenses.Event e : evs.subList(from, evs.size())) {
            String id = "E" + ei++;
            f.append(id).append(" (").append(ago(now - e.at())).append(" ago) ").append(e.masked()).append("\n");
            ids.add(id);
            if (e.kind().equals("clue") && now - e.at() < 3_600_000L) say.add(capitalize(e.masked().replace("found", "found")) + " They know a little more of me now.");
        }
        if (evs.isEmpty()) { f.append("E0 Nothing has happened since your last thought.\n"); ids.add("E0"); }

        // her notebook
        List<String> nb = new ArrayList<>(senses.notebook);
        int ni = 1;
        for (String n : nb.subList(Math.max(0, nb.size() - 6), nb.size())) {
            String id = "N" + ni++;
            f.append(id).append(" ").append(n).append("\n");
            ids.add(id);
        }

        StringBuilder past = new StringBuilder();
        int shown = 0;
        for (Iterator<String> it = thoughts.descendingIterator(); it.hasNext() && shown < 3; shown++)
            past.append("- ").append(it.next()).append("\n");
        String user = "FACTS (everything you say about the real world must come from these lines):\n" + f
                + (past.length() == 0 ? "" : "\nYour own recent thoughts (do not repeat them):\n" + past)
                + "\nWhat do you think, and what do you do next? Reply with JSON only.";
        if (cfg.getBoolean("veylora.ai.log-facts", false)) log("FACTS", f.toString().replace("\n", " / "));
        senses.resetWork();

        final boolean discovery = senses.recent("clue", 40 * 60_000L) || senses.recent("visit", 40 * 60_000L);
        Predicate<String> ok = th -> {
            String s = th.toLowerCase(Locale.ROOT);
            boolean claims = s.contains("reading") || s.contains("read my") || s.contains("found my") || s.contains("found me")
                    || s.contains("opened my") || s.contains("they found") || s.contains("they are in my") || s.contains("inside my");
            return !claims || discovery;
        };
        Supplier<VeyloraBrain.Decision> fallback = () -> factsDecision(say, seen);
        brain.think(user, fallback, labels, ids, ok, d -> applyDecision(d, labelToName));
    }

    /** She speaks from the real facts when the AI is off or fails a check. */
    private VeyloraBrain.Decision factsDecision(List<String> say, List<Player> seen) {
        String thought = say.isEmpty() ? "Nothing has changed. I wait." : say.get(rng.nextInt(say.size()));
        String target = seen.isEmpty() ? "" : senses.lbl(seen.get(0).getName());
        String action;
        if (seen.isEmpty()) action = "WANDER";
        else if (senses.jealousy >= 60 || senses.loneliness >= 70) action = "FOLLOW";
        else action = rng.nextInt(5) == 0 ? "HAUNT" : "WATCH";
        return new VeyloraBrain.Decision(VeyloraBrain.clean(thought), action, target, false, "", List.of());
    }

    private String placeDistances() {
        if (sites.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (VeyloraStructures.Built s : sites.values()) {
            if (sb.length() > 0) sb.append(", ");
            long d = Math.round(Math.hypot(s.x() - x, s.z() - z) / 10.0) * 10;
            sb.append("your ").append(s.name()).append(d <= 40 ? " is right here" : " is " + d + " blocks away");
        }
        return capitalize(sb.toString()) + ".";
    }

    /** True sentences about her places, from real visit records. */
    private List<String> placeStatements(long now) {
        List<String> out = new ArrayList<>();
        for (VeyloraStructures.Built s : sites.values()) {
            Long last = senses.visitAt.get(s.name());
            if (last == null) out.add("No one has ever come near my " + s.name() + ".");
            else if (now - last > 6 * 3_600_000L) out.add("No one has been near my " + s.name() + " in " + ago(now - last) + ".");
        }
        return out;
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return 0; }
    }

    private static String capitalize(String s) {
        return s == null || s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Puts real names back where the AI only saw "Person1", so the log and Discord read naturally. */
    private String unmask(String text, Map<String, String> labelToName) {
        String out = text;
        for (var e : labelToName.entrySet())
            out = Pattern.compile(Pattern.quote(e.getKey()), Pattern.CASE_INSENSITIVE).matcher(out).replaceAll(Matcher.quoteReplacement(e.getValue()));
        return out;
    }

    private void applyDecision(VeyloraBrain.Decision d, Map<String, String> labelToName) {
        if (!started) return;
        long now = System.currentTimeMillis();
        lastAction = d.action();
        thoughts.addLast(d.thought());
        while (thoughts.size() > 20) thoughts.pollFirst();

        Player target = null;
        if (d.target() != null && !d.target().isEmpty()) {
            String real = labelToName.get(d.target().toLowerCase(Locale.ROOT));
            if (real != null) target = Bukkit.getPlayerExact(real);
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
                    if (ok) senses.addEvent("haunt", "You made the " + ev + " effect happen around " + target.getName() + ".",
                            "You made the " + ev + " effect happen around " + senses.lbl(target.getName()) + ".");
                    setGoalPlayer(target.getName(), followMinutes);
                }
            }
            case "MIMIC", "HOST" -> {
                if (target != null) {
                    String ev = d.action().toLowerCase(Locale.ROOT);
                    boolean ok = plugin.trigger(ev, target, nightOnly);
                    log("HAUNT", ev + " on " + target.getName() + (ok ? "" : " (not possible right now)"));
                    if (ok) senses.addEvent("haunt", "You made the " + ev + " effect happen around " + target.getName() + ".",
                            "You made the " + ev + " effect happen around " + senses.lbl(target.getName()) + ".");
                }
            }
            default -> holdUntil = now + 2 * 60_000L;           // WATCH: stand still for a while
        }

        String shown = unmask(d.thought(), labelToName);
        String doing = doingText(false);
        log("THOUGHT", "[" + (d.ai() ? "ai" : "facts") + "] " + shown + " | action=" + d.action()
                + (target != null ? " target=" + target.getName() : "")
                + (d.basis().isEmpty() ? "" : " basis=" + String.join(",", d.basis()))
                + (d.feeling().isEmpty() ? "" : " feeling=" + d.feeling()) + " | doing: " + doing);
        if (plugin.getConfig().getBoolean("veylora.discord.post-thoughts", true)) {
            StringBuilder sb = new StringBuilder("🕯️ *" + shown + "*\n> Day " + day() + " · " + doing);
            List<String> tags = new ArrayList<>(senses.tags());
            if (!d.feeling().isEmpty() && !tags.contains(d.feeling().toLowerCase(Locale.ROOT))) tags.add(d.feeling().toLowerCase(Locale.ROOT));
            if (!tags.isEmpty()) sb.append(" · ").append(String.join(", ", tags));
            String loc = where();
            if (!loc.isEmpty()) sb.append(" · ").append(loc);
            discord.send(sb.toString());
        }
        save();
    }

    // ───────────────────────── files ─────────────────────────

    private void save() {
        if (!started) return;
        YamlConfiguration y = new YamlConfiguration();
        y.set("data-version", 2);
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
        senses.save(y);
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
        out.add("§7She is at §f" + Math.round(x) + ", " + Math.round(z) + " §7in §f" + worldName + "§7, " + doingText(false));
        out.add("§7Feelings: loneliness §f" + Math.round(senses.loneliness) + "§7, jealousy §f" + Math.round(senses.jealousy) + "§7 (0-100)");
        out.add("§7Clues found: §f" + clues.size() + "/" + totalClues()
                + (clues.isEmpty() ? "" : " §7(" + String.join(", ", clues.keySet()) + ")"));
        for (var s : sites.values()) out.add("§7- her " + s.name() + ": §f" + s.x() + ", " + s.y() + ", " + s.z());
        if (sites.size() < 3) out.add("§e" + (3 - sites.size()) + " place(s) still to build; she retries at each restart.");
        out.add("§7Mind: §f" + (brain.aiEnabled() ? "AI (checked against real facts)" : "speaking from the facts (no API key)")
                + "§7, Discord: §f" + (discord.enabled() ? "on" : "off"));
        if (!brain.lastError().isEmpty()) out.add("§eLast AI note: §f" + brain.lastError());
        if (!thoughts.isEmpty()) out.add("§7Last thought: §o" + thoughts.peekLast());
        return out;
    }
}
