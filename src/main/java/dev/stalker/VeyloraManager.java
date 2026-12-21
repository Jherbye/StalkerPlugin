package dev.stalker;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Container;
import org.bukkit.block.Lectern;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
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
import java.io.InputStream;
import java.io.InputStreamReader;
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
 * Veylora: the host of a server whose guests stopped coming. Optional, server-wide and permanent once started.
 * This class is the hub: her position, her places, her mind and her haunting. The story lives in VeyloraStory,
 * private talks in VeyloraCommunion, what she perceives in VeyloraSenses.
 */
final class VeyloraManager implements Listener {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int LORE_VERSION = 2;

    final StalkerPlugin plugin;
    final DiscordHook discord;
    final VeyloraBrain brain;
    final VeyloraSenses senses;
    final VeyloraStory story;
    final VeyloraCommunion communion;
    final Random rng = new Random();
    private final File stateFile, logFile, loreFile;
    YamlConfiguration lore = new YamlConfiguration();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Stalker-Veylora-IO");
        t.setDaemon(true);
        return t;
    });

    // ---- persistent state ----
    private boolean started;
    private long startedAt;
    private String worldName = "";
    private double x, z;
    private String goalType = "NONE";            // NONE | PLAYER | SITE | POINT
    private String goalPlayer = "";
    private double goalX, goalZ;
    private long goalUntil;
    private long lastThought;
    private final Deque<String> thoughts = new ArrayDeque<>();
    final Map<String, String[]> clues = new LinkedHashMap<>();                 // id -> {player, epochMs}
    final Map<String, VeyloraStructures.Built> sites = new LinkedHashMap<>();
    final List<VeyloraStructures.Clue> clueBlocks = new ArrayList<>();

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
        this.story = new VeyloraStory(plugin, this);
        this.communion = new VeyloraCommunion(plugin, this, story);
        this.stateFile = new File(plugin.getDataFolder(), "veylora.yml");
        this.logFile = new File(plugin.getDataFolder(), "veylora-log.txt");
        this.loreFile = new File(plugin.getDataFolder(), "veylora-lore.yml");
    }

    boolean isStarted() { return started; }

    // ───────────────────────── lore file ─────────────────────────

    /** The story changed in 2.0: an older lore file is backed up and replaced, then new entries are merged. */
    private void loadLore() {
        if (!loreFile.exists()) plugin.saveResource("veylora-lore.yml", false);
        try (InputStream in = plugin.getResource("veylora-lore.yml")) {
            int want = in == null ? 1 : YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8)).getInt("lore-version", 1);
            int have = YamlConfiguration.loadConfiguration(loreFile).getInt("lore-version", 1);
            if (have < want) {
                String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
                Files.copy(loreFile.toPath(), new File(plugin.getDataFolder(), "veylora-lore.yml.old-" + stamp).toPath());
                plugin.saveResource("veylora-lore.yml", true);
                plugin.getLogger().info("veylora-lore.yml was updated to the new story (your old file was backed up).");
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Could not check veylora-lore.yml: " + e.getMessage());
        }
        YamlMerge.merge(plugin, "veylora-lore.yml");
        lore = YamlConfiguration.loadConfiguration(loreFile);
    }

    String text(String path, String fallback) { return lore.getString(path, fallback); }

    ItemStack bookFor(String id) {
        String title = lore.getString("books." + id + ".title", "A torn page");
        List<String> pages = lore.getStringList("books." + id + ".pages");
        if (pages.isEmpty()) pages = List.of("The ink has run. Nothing can be read.");
        return VeyloraStructures.book(title, "Veylora", pages);
    }

    String clueTitle(String id) {
        String t = lore.getString("clues." + id + ".title", "");
        if (!t.isEmpty()) return t;
        return lore.getString("books." + id + ".title", id.equals("crypt_remains") ? "her remains" : id);
    }

    /** Turns {where:crypt} style markers into an approximate place, so Discord hints say where to look. */
    String fill(String s) {
        Matcher mt = Pattern.compile("\\{where:([a-z]+)\\}").matcher(s);
        StringBuilder sb = new StringBuilder();
        while (mt.find()) mt.appendReplacement(sb, Matcher.quoteReplacement(whereSite(mt.group(1))));
        mt.appendTail(sb);
        return sb.toString();
    }

    private String whereSite(String name) {
        VeyloraStructures.Built b = sites.get(name);
        String mode = plugin.getConfig().getString("veylora.discord.coordinates", "approximate").toLowerCase(Locale.ROOT);
        if (b == null || mode.equals("hidden")) return "somewhere in the wilderness";
        if (mode.equals("exact")) return "x " + b.x() + ", z " + b.z();
        return "around x " + (Math.round(b.x() / 100.0) * 100) + ", z " + (Math.round(b.z() / 100.0) * 100);
    }

    // ───────────────────────── lifecycle ─────────────────────────

    void load() {
        loadLore();
        var pm = Bukkit.getPluginManager();
        pm.registerEvents(senses, plugin);
        pm.registerEvents(story, plugin);
        pm.registerEvents(communion, plugin);
        if (!stateFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(stateFile);
        started = y.getBoolean("started", false);
        if (!started) return;
        senses.active = true;
        senses.load(y);
        story.load(y);
        startedAt = y.getLong("startedAt", System.currentTimeMillis());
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
        story.checkGates();
        resume();
    }

    private void resume() {
        log("SYSTEM", "The server started. Veylora is still here. Day " + day() + ", chapter " + story.chapter + ".");
        plugin.getLogger().info("Veylora is still here. Day " + day() + ", chapter " + story.chapter + ".");
        if (story.ending.equals("REST")) { plugin.getLogger().info("Veylora rested. The lighthouse is lit."); return; }
        if (plugin.getConfig().getBoolean("veylora.discord.post-restart", true))
            discord.send(text("discord.restart", "*The server restarted. She is still here.* (day {day})").replace("{day}", String.valueOf(day())));
        startLoops();
        // an existing Veylora gets the new places (and the new story) automatically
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
        startedAt = System.currentTimeMillis();
        story.chapter = 1;
        story.chapterAt = startedAt;
        story.loreVersion = LORE_VERSION;
        worldName = w.getName();
        Location sp = w.getSpawnLocation();
        x = sp.getX();
        z = sp.getZ();
        goalType = "NONE";
        save();
        log("SYSTEM", "Veylora joined the server. Started by " + by.getName() + ".");
        discord.send(fill(text("discord.chapter.1", text("discord.started", "*A player joined the server. They never left.*"))));
        by.sendMessage("§a[Stalker] Veylora has joined. She will never leave.");
        by.sendMessage("§7Building her places in the wilderness. This takes a minute; use /stalker veylora to see where.");
        startLoops();
        ensureSites(by);
    }

    void shutdown() {
        for (BukkitTask t : new BukkitTask[]{moveTask, presenceTask, thinkTask, saveTask}) if (t != null) t.cancel();
        story.stopTasks();
        communion.shutdown();
        if (started) {
            log("SYSTEM", "The server is stopping. Veylora stays.");
            save();
        }
        io.shutdown();
        try { io.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    /** The Rest ending: her session closes and the haunting stops for good. */
    void restWorld() {
        for (BukkitTask t : new BukkitTask[]{moveTask, presenceTask, thinkTask}) if (t != null) t.cancel();
        story.stopTasks();
        communion.shutdown();
        log("SYSTEM", "Veylora's session closed. She rests.");
    }

    void restartLoops() { if (started && !story.ending.equals("REST")) startLoops(); }

    private void startLoops() {
        for (BukkitTask t : new BukkitTask[]{moveTask, presenceTask, thinkTask, saveTask}) if (t != null) t.cancel();
        moveTask = Bukkit.getScheduler().runTaskTimer(plugin, this::moveTick, 200L, 600L);
        presenceTask = Bukkit.getScheduler().runTaskTimer(plugin, this::presenceTick, 300L, 400L);
        thinkTask = Bukkit.getScheduler().runTaskTimer(plugin, this::thinkTick, 400L, 1200L);
        saveTask = Bukkit.getScheduler().runTaskTimer(plugin, this::save, 6000L, 6000L);
        story.startTasks();
        communion.start();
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

    World world() {
        World w = worldName.isEmpty() ? null : Bukkit.getWorld(worldName);
        return w != null ? w : resolveWorld();
    }

    long day() { return Math.max(1, (System.currentTimeMillis() - startedAt) / 86_400_000L + 1); }

    boolean untouchable(Player p) {
        String perm = plugin.getConfig().getString("immune-permission", "stalker.immune");
        return perm != null && !perm.isEmpty() && p.hasPermission(perm);
    }

    List<Player> peopleIn(World w) {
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
        long mi = ms / 60_000L;
        if (mi < 1) return "less than a minute";
        if (mi < 60) return mi + " min";
        long h = mi / 60;
        if (h < 48) return h + " h";
        return (h / 24) + " days";
    }

    private void tell(CommandSender to, String msg) { if (to != null) to.sendMessage(msg); }

    private String doingText(boolean masked) {
        long now = System.currentTimeMillis();
        if (story.ending.equals("REST")) return "at rest";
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

    // ───────────────────────── building her world (also migrates old servers) ─────────────────────────

    private boolean allBuilt() {
        for (String n : List.of("cabin", "shrine", "crypt", "settlement", "oldcabin", "lighthouse"))
            if (!sites.containsKey(n)) return false;
        return story.vaultBuilt;
    }

    /** Builds whatever is missing, one step after another. Safe to run again: it never rebuilds what exists. */
    void ensureSites(CommandSender notify) {
        if (!started || building) return;
        World w = world();
        if (w == null) return;
        if (allBuilt()) { refreshBooks(w); return; }
        building = true;
        stepBase(w, notify);
    }

    private ConfigurationSection structuresCfg() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("veylora.structures");
        return c == null ? new YamlConfiguration() : c;
    }

    private void registerBuilt(VeyloraStructures.Built b, CommandSender notify) {
        sites.put(b.name(), b);
        clueBlocks.addAll(b.clues());
        log("BUILD", "Built her " + b.name() + " at " + b.x() + ", " + b.y() + ", " + b.z());
        tell(notify, "§7[Stalker] Built her " + b.name() + " at " + b.x() + ", " + b.y() + ", " + b.z());
        save();
    }

    private void stepBase(World w, CommandSender notify) {
        if (sites.containsKey("cabin") && sites.containsKey("shrine") && sites.containsKey("crypt")) { stepComplex(w, notify); return; }
        List<VeyloraStructures.Built> existing = new ArrayList<>(sites.values());
        VeyloraStructures.buildMissing(plugin, w, rng, structuresCfg(), this::bookFor, existing,
                b -> registerBuilt(b, notify),
                name -> {
                    log("BUILD", "Could not find a place for her " + name + " (it will be tried again at the next restart).");
                    tell(notify, "§e[Stalker] No suitable land found for the " + name + " yet. It will retry at the next restart.");
                },
                () -> stepComplex(w, notify));
    }

    private void stepComplex(World w, CommandSender notify) {
        if (sites.containsKey("settlement")) { stepVault(w, notify); return; }
        ConfigurationSection cfg = structuresCfg();
        List<int[]> avoid = new ArrayList<>();
        for (VeyloraStructures.Built b : sites.values()) avoid.add(new int[]{b.x(), b.z()});
        int minR = cfg.getInt("min-distance", 400), maxR = cfg.getInt("max-distance", 3000);
        int attempts = cfg.getInt("settlement-attempts", 16);
        tell(notify, "§7[Stalker] Looking for land for the old settlement...");
        VeyloraStructures.findSite(plugin, w, rng, minR, maxR, -10, 10, -10, 10, 6, avoid, 400, attempts, site -> {
            if (site == null) {
                log("BUILD", "Could not find land for the old settlement (it will be tried again at the next restart).");
                tell(notify, "§e[Stalker] No suitable land found for the old settlement yet. It will retry at the next restart.");
                stepVault(w, notify);
                return;
            }
            int ax = site[0], az = site[2];
            VeyloraWorld.loadChunks(plugin, w, ax - 46, az - 50, ax + 46, az + 34, () -> {
                try {
                    VeyloraWorld.Complex c = VeyloraWorld.buildComplex(w, ax, az, rng, this::bookFor);
                    for (VeyloraStructures.Built b : c.sites()) sites.put(b.name(), b);
                    clueBlocks.addAll(c.clues());
                    story.points.addAll(c.points());
                    log("BUILD", "Built the old settlement around " + ax + ", " + az + " (square, five houses, farm, the friends' cabin, the lighthouse site).");
                    tell(notify, "§7[Stalker] Built the old settlement at " + ax + ", " + site[1] + ", " + az);
                    save();
                } catch (Throwable t) {
                    plugin.getLogger().warning("Could not build the old settlement: " + t);
                    log("BUILD", "The old settlement failed to build: " + t);
                }
                stepVault(w, notify);
            });
        });
    }

    private void stepVault(World w, CommandSender notify) {
        VeyloraStructures.Built crypt = sites.get("crypt");
        if (crypt == null || story.vaultBuilt) { finishBuild(w, notify); return; }
        VeyloraWorld.loadChunks(plugin, w, crypt.x() + 3, crypt.z(), crypt.x() + 11, crypt.z() + 9, () -> {
            try {
                clueBlocks.add(VeyloraWorld.buildVault(w, crypt, rng, this::bookFor));
                story.vaultBuilt = true;
                log("BUILD", "Built the sealed vault under her crypt.");
                tell(notify, "§7[Stalker] Built the sealed vault under her crypt.");
                save();
            } catch (Throwable t) {
                plugin.getLogger().warning("Could not build the crypt vault: " + t);
            }
            finishBuild(w, notify);
        });
    }

    private void finishBuild(World w, CommandSender notify) {
        building = false;
        VeyloraStructures.Built cabin = sites.get("cabin");
        if (cabin != null && Math.hypot(x - w.getSpawnLocation().getX(), z - w.getSpawnLocation().getZ()) < 5) {
            x = cabin.x();
            z = cabin.z();
        }
        refreshBooks(w);
        story.checkGates();
        save();
        tell(notify, "§a[Stalker] Done. " + sites.size() + " places built. Check /stalker veylora for coordinates.");
    }

    /** Old servers: replace the three original books with the new story, once. */
    private void refreshBooks(World w) {
        if (story.loreVersion >= LORE_VERSION) return;
        story.loreVersion = LORE_VERSION;
        for (VeyloraStructures.Clue c : new ArrayList<>(clueBlocks)) {
            if (!c.container() || !List.of("cabin_diary", "shrine_letter", "crypt_last_page").contains(c.id())) continue;
            w.getChunkAtAsync(c.x() >> 4, c.z() >> 4, true).thenAccept(ch -> Bukkit.getScheduler().runTask(plugin, () -> {
                Block b = w.getBlockAt(c.x(), c.y(), c.z());
                if (b.getState() instanceof Container ct) {
                    ct.getInventory().clear();
                    ct.getInventory().addItem(bookFor(c.id()));
                }
            }));
        }
        log("SYSTEM", "Updated her old books to the new story.");
        save();
    }

    // ───────────────────────── clues ─────────────────────────

    Set<String> allClueIds() {
        Set<String> ids = new LinkedHashSet<>();
        for (VeyloraStructures.Clue c : clueBlocks) ids.add(c.id());
        return ids;
    }

    static String siteOfClue(String id) {
        if (id.startsWith("cabin_")) return "cabin";
        if (id.startsWith("shrine_")) return "shrine";
        if (id.startsWith("crypt_") || id.equals("admin_log")) return "crypt";
        if (id.startsWith("friend_") || id.equals("festival_plans")) return "settlement";
        if (id.startsWith("oldcabin_")) return "oldcabin";
        return "";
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
        story.playerFound(p, id);                                // every player's own journal fills in
        if (clues.containsKey(id)) return;
        clues.put(id, new String[]{p.getName(), String.valueOf(System.currentTimeMillis())});
        String title = clueTitle(id);
        log("CLUE", p.getName() + " found '" + id + "' (" + clues.size() + " found in total)");
        senses.addEvent("clue", p.getName() + " found " + title + ".", senses.lbl(p.getName()) + " found " + title + ".");
        senses.note(senses.lbl(p.getName()) + " found " + title + ".", day());
        if (plugin.getConfig().getBoolean("veylora.discord.post-discoveries", true)) {
            String msg = lore.getString("clues." + id + ".found", lore.getString("discord.found." + id, "**{player}** found something of hers."));
            if (id.startsWith("friend_")) msg += "\n> Pages: " + story.friendPages() + "/5";
            discord.send(fill(msg).replace("{player}", p.getName()));
        }
        setGoalPlayer(p.getName(), 10);                          // she notices whoever found her things
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) plugin.trigger("footsteps", p, false); }, 100L);
        story.checkGates();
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

    /** The place that the story is waiting on. She drifts toward whoever is closest to it. */
    private String focusSite() {
        return switch (story.chapter) {
            case 1, 2 -> "cabin";
            case 3 -> "settlement";
            case 4, 5 -> "shrine";
            case 6 -> "crypt";
            default -> "lighthouse";
        };
    }

    private void pickGoal(World w, double roam, long now, int followMinutes) {
        double r = rng.nextDouble();
        if (r < 0.2 && !sites.isEmpty()) {
            VeyloraStructures.Built b = new ArrayList<>(sites.values()).get(rng.nextInt(sites.size()));
            goalType = "SITE";
            goalX = b.x();
            goalZ = b.z();
            goalUntil = now + 10 * 60_000L;
        } else if (r < 0.5) {
            List<Player> ps = peopleIn(w);
            if (!ps.isEmpty()) {
                VeyloraStructures.Built focus = sites.get(focusSite());
                Player pick = ps.get(rng.nextInt(ps.size()));
                if (focus != null && rng.nextDouble() < 0.6) {
                    double best = Double.MAX_VALUE;
                    for (Player p : ps) {
                        double d = Math.hypot(p.getLocation().getX() - focus.x(), p.getLocation().getZ() - focus.z());
                        if (d < best) { best = d; pick = p; }
                    }
                }
                setGoalPlayer(pick.getName(), followMinutes);
                return;
            }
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
        for (Player p : people) {
            double d = Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z);
            senses.markRange(p, d <= radius, d);
        }
        senses.checkVisits(w, sites.values(), people);
        if (now < restUntil) return;

        boolean nightOnly = cfg.getBoolean("veylora.presence.only-at-night", true);
        long t = w.getTime();
        boolean night = t >= 13000 && t <= 23000;
        Set<UUID> fullHouse = story.fullHouse(people, night);       // friends together: she is happy, the haunting pauses
        boolean gentle = story.ending.equals("STAY");

        double base = cfg.getDouble("veylora.presence.base-chance", 0.25) * (gentle ? 0.4 : 1.0);
        long baseGap = cfg.getLong("veylora.presence.min-seconds-between", 25) * 1000L;
        long gap = Math.max(8_000L, (long) (baseGap * Math.max(0.35, 1.0 - 0.08 * (story.chapter - 1))));
        double mult = story.chapterMult() * (1.0 + Math.max(0, -story.serverTrust) / 200.0);

        for (Player p : people) {
            if (fullHouse.contains(p.getUniqueId())) continue;
            double d = Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z);
            if (d > radius) continue;
            Long last = lastEffect.get(p.getUniqueId());
            if (last != null && now - last < gap) continue;
            if (rng.nextDouble() > base * (1.0 - d / radius) * mult) continue;
            String ev = gentle ? "ambient" : pickEffect();              // gentle: a door opening, a distant song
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

        long tm = w.getTime();
        String when = (tm >= 13000 && tm <= 23000) ? "night" : "day";
        String weather = w.isThundering() ? "a thunderstorm" : w.hasStorm() ? "rain" : "a clear sky";
        f.append("S1 Day ").append(day()).append(" since you joined. It is ").append(when).append(", with ").append(weather).append(".\n");
        ids.add("S1");
        f.append("S2 You stand in ").append(senses.biomeName(w, x, z)).append(". ").append(placeDistances()).append("\n");
        ids.add("S2");
        f.append("S3 ").append(senses.feelings()).append(" Right now you are ").append(doingText(true)).append(".\n");
        ids.add("S3");
        f.append("S4 ").append(storyLine()).append("\n");
        ids.add("S4");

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

        int li = 1;
        for (VeyloraStructures.Built s : sites.values()) {
            String id = "L" + li++;
            f.append(id).append(" ").append(capitalize(VeyloraSenses.pretty(s.name()))).append(": ");
            Long last = senses.visitAt.get(s.name());
            String by = senses.visitBy.get(s.name());
            if (last == null) f.append("nobody has ever come near it.");
            else f.append("the last person near it was ").append(senses.lbl(by == null ? "someone" : by)).append(", ").append(ago(now - last)).append(" ago.");
            List<String> near = new ArrayList<>();
            for (Player p : people)
                if (Math.hypot(p.getLocation().getX() - s.x(), p.getLocation().getZ() - s.z()) <= 60) near.add(senses.lbl(p.getName()));
            f.append(near.isEmpty() ? " Nobody is near it right now." : " Near it right now: " + String.join(", ", near) + ".");
            for (String cid : allClueIds()) {
                if (!siteOfClue(cid).equals(s.name())) continue;
                String[] c = clues.get(cid);
                f.append(" ").append(capitalize(clueTitle(cid))).append(": ");
                f.append(c == null ? "not found by anyone yet." : "found by " + senses.lbl(c[0]) + " " + ago(now - parseLong(c[1])) + " ago.");
            }
            f.append("\n");
            ids.add(id);
        }
        say.addAll(placeStatements(now));

        List<VeyloraSenses.Event> evs = new ArrayList<>(senses.events);
        int from = Math.max(0, evs.size() - 10);
        int ei = 1;
        for (VeyloraSenses.Event e : evs.subList(from, evs.size())) {
            String id = "E" + ei++;
            f.append(id).append(" (").append(ago(now - e.at())).append(" ago) ").append(e.masked()).append("\n");
            ids.add(id);
            if (e.kind().equals("clue") && now - e.at() < 3_600_000L) say.add(capitalize(e.masked()) + " They know a little more of me now.");
        }
        if (evs.isEmpty()) { f.append("E0 Nothing has happened since your last thought.\n"); ids.add("E0"); }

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
            String lo = th.toLowerCase(Locale.ROOT);
            boolean claims = lo.contains("reading") || lo.contains("read my") || lo.contains("found my") || lo.contains("found me")
                    || lo.contains("opened my") || lo.contains("they found") || lo.contains("they are in my") || lo.contains("inside my");
            return !claims || discovery;
        };
        Supplier<VeyloraBrain.Decision> fallback = () -> factsDecision(say, seen);
        brain.think(user, fallback, labels, ids, ok, d -> applyDecision(d, labelToName));
    }

    private String storyLine() {
        if (story.ending.equals("STAY")) return "The lighthouse is lit and they chose to stay. You are at peace, gentle, and no longer alone.";
        return "Your story with the living is at stage " + story.chapter + " of 8. "
                + (story.chapter <= 2 ? "Hardly anyone knows who you were." : story.chapter <= 5 ? "They are piecing together what happened to you." : "They are close to the truth and to finishing the lighthouse.");
    }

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
            sb.append(VeyloraSenses.pretty(s.name())).append(d <= 40 ? " is right here" : " is " + d + " blocks away");
        }
        return capitalize(sb.toString()) + ".";
    }

    private List<String> placeStatements(long now) {
        List<String> out = new ArrayList<>();
        for (VeyloraStructures.Built s : sites.values()) {
            Long last = senses.visitAt.get(s.name());
            if (last == null) out.add("No one has ever come near " + VeyloraSenses.pretty(s.name()) + ".");
            else if (now - last > 6 * 3_600_000L) out.add("No one has been near " + VeyloraSenses.pretty(s.name()) + " in " + ago(now - last) + ".");
        }
        return out;
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return 0; }
    }

    static String capitalize(String s) {
        return s == null || s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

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

    void save() {
        if (!started) return;
        YamlConfiguration y = new YamlConfiguration();
        y.set("data-version", 3);
        y.set("started", true);
        y.set("startedAt", startedAt);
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
        story.save(y);
        try {
            plugin.getDataFolder().mkdirs();
            y.save(stateFile);
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not save veylora.yml: " + ex.getMessage());
        }
    }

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
        } catch (RuntimeException ignored) { }
    }

    // ───────────────────────── commands ─────────────────────────

    boolean command(CommandSender s, String[] a) {
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "veylora" -> veyloraCommand(s, a);
            case "site" -> siteCommand(s, a);
            case "book" -> bookCommand(s, a);
            default -> { return false; }
        }
        return true;
    }

    private void veyloraCommand(CommandSender s, String[] a) {
        if (a.length < 2) { for (String line : statusLines()) s.sendMessage(line); return; }
        if (!started) { s.sendMessage("§7[Stalker] Veylora has not joined yet."); return; }
        switch (a[1].toLowerCase(Locale.ROOT)) {
            case "chapter" -> {
                if (a.length < 4 || !a[2].equalsIgnoreCase("set")) { s.sendMessage("§7Usage: /stalker veylora chapter set <1-8>"); return; }
                try { story.setChapter(Integer.parseInt(a[3])); s.sendMessage("§a[Stalker] Chapter set to " + story.chapter + "."); }
                catch (NumberFormatException e) { s.sendMessage("§cThat is not a number."); }
            }
            case "trust" -> {
                if (a.length < 4) { s.sendMessage("§7Usage: /stalker veylora trust <player> <-100..100>"); return; }
                Player t = Bukkit.getPlayerExact(a[2]);
                if (t == null) { s.sendMessage("§cThat player is not online."); return; }
                try {
                    story.trust.put(t.getUniqueId(), Math.max(-100, Math.min(100, Integer.parseInt(a[3]))));
                    save();
                    s.sendMessage("§a[Stalker] " + t.getName() + "'s trust is now " + story.trust.get(t.getUniqueId()) + ".");
                } catch (NumberFormatException e) { s.sendMessage("§cThat is not a number."); }
            }
            case "endvote" -> {
                if (story.chapter != 8) { s.sendMessage("§7The vote only exists in chapter 8."); return; }
                story.endVote();
                s.sendMessage("§a[Stalker] The vote was counted.");
            }
            case "rescan" -> { ensureSites(s); s.sendMessage("§7[Stalker] Building anything that is missing..."); }
            case "transcript" -> {
                communion.transcript = a.length > 2 && a[2].equalsIgnoreCase("on");
                s.sendMessage("§7[Stalker] Communion transcripts in the log: " + (communion.transcript ? "ON (players' words are written to the log)" : "off"));
            }
            default -> s.sendMessage("§7Usage: /stalker veylora [chapter set <n> | trust <player> <n> | endvote | rescan | transcript on|off]");
        }
    }

    private void siteCommand(CommandSender s, String[] a) {
        if (!started) { s.sendMessage("§7[Stalker] Veylora has not joined yet."); return; }
        if (a.length >= 2 && a[1].equalsIgnoreCase("list")) {
            for (VeyloraWorld.Point p : story.allPoints()) s.sendMessage("§7- " + p.name() + ": §f" + p.x() + ", " + p.y() + ", " + p.z() + " §7(radius " + p.radius() + ")");
            return;
        }
        if (a.length >= 4 && a[1].equalsIgnoreCase("add") && s instanceof Player p) {
            String name = a[2].toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
            try {
                int r = Math.max(4, Math.min(60, Integer.parseInt(a[3])));
                Location l = p.getLocation();
                story.points.add(new VeyloraWorld.Point(name, l.getWorld().getName(), l.getBlockX(), l.getBlockY(), l.getBlockZ(), r));
                save();
                s.sendMessage("§a[Stalker] Added a place '" + name + "' where you stand. Communion works there now.");
            } catch (NumberFormatException e) { s.sendMessage("§cThe radius must be a number."); }
            return;
        }
        s.sendMessage("§7Usage: /stalker site add <name> <radius> | /stalker site list");
    }

    private void bookCommand(CommandSender s, String[] a) {
        if (!(s instanceof Player p) || a.length < 3 || !a[1].equalsIgnoreCase("place")) { s.sendMessage("§7Usage: /stalker book place <id>"); return; }
        if (lore.getConfigurationSection("books." + a[2]) == null) { s.sendMessage("§cNo book with that id in veylora-lore.yml."); return; }
        Block b = p.getLocation().getBlock();
        BlockData d = Material.LECTERN.createBlockData();
        if (d instanceof Directional dir) dir.setFacing(p.getFacing().getOppositeFace());
        b.setBlockData(d, false);
        if (b.getState() instanceof Lectern l) l.getInventory().setItem(0, bookFor(a[2]));
        s.sendMessage("§a[Stalker] Placed a lectern with '" + a[2] + "'.");
    }

    void journal(Player p) {
        if (!started) return;
        p.getInventory().addItem(story.journal(p)).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
    }

    // ───────────────────────── status (for staff) ─────────────────────────

    List<String> statusLines() {
        List<String> out = new ArrayList<>();
        if (!started) {
            out.add("§7[Stalker] Veylora has not joined yet. Use §f/stalker start veylora§7 when you are ready. It cannot be undone.");
            return out;
        }
        out.add("§a[Stalker] Veylora §7- day §f" + day() + "§7, chapter §f" + story.chapter + "/8"
                + (story.ending.isEmpty() ? "" : " §7(ending: §f" + story.ending + "§7)"));
        out.add("§7She is at §f" + Math.round(x) + ", " + Math.round(z) + " §7in §f" + worldName + "§7, " + doingText(false));
        out.add("§7Feelings: loneliness §f" + Math.round(senses.loneliness) + "§7, jealousy §f" + Math.round(senses.jealousy)
                + "§7. Server trust: §f" + Math.round(story.serverTrust) + "§7 (needs 40 for the lighthouse)");
        out.add("§7Clues found: §f" + clues.size() + "/" + allClueIds().size() + "§7. Friend pages: §f" + story.friendPages() + "/5"
                + "§7. Soul lanterns offered: §f" + story.offered + "/3§7. Plans completed: §f" + story.plans.size() + "/4");
        out.add("§7Crypt vault: §f" + (story.vaultOpen ? "open" : story.vaultBuilt ? "sealed" : "not built")
                + "§7, lighthouse: §f" + (story.lighthouseDone ? "lit" : "unfinished")
                + (story.chapter == 8 && story.ending.isEmpty() ? "§7, vote ends in §f" + ago(Math.max(0, story.voteEndsAt - System.currentTimeMillis())) + "§7 (" + story.votes.size() + " votes)" : ""));
        for (var s : sites.values()) out.add("§7- " + s.name() + ": §f" + s.x() + ", " + s.y() + ", " + s.z());
        if (!allBuilt()) out.add("§eSome places are still to build; use /stalker veylora rescan, or they retry at each restart.");
        out.add("§7Mind: §f" + (brain.aiEnabled() ? "AI (checked against real facts)" : "speaking from the facts (no API key)")
                + "§7, Discord: §f" + (discord.enabled() ? "on" : "off"));
        if (!brain.lastError().isEmpty()) out.add("§eLast AI note: §f" + brain.lastError());
        if (!thoughts.isEmpty()) out.add("§7Last thought: §o" + thoughts.peekLast());
        return out;
    }
}
