package dev.stalker;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.Lightable;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.*;

public final class StalkerPlugin extends JavaPlugin implements TabExecutor, Listener {

    private final Random rng = new Random();
    private final Map<UUID, Long> nextRoll = new HashMap<>();
    private final Set<UUID> hasFigure = new HashSet<>();
    private final Set<FigureHandle> figures = new HashSet<>();
    private final Map<UUID, Map<Location, BlockData>> fakedTorches = new HashMap<>();
    private BukkitTask loop;
    private String figureFailReason = "";
    private String figureBackend = "";
    private String citizensNote = "";
    private Memory memory;
    private BukkitTask memLoop;
    private int memTick = 0;
    private VeyloraManager veylora;
    private DiscordHook discord;
    private UpdateChecker updates;

    // ───────────────────────── lifecycle ─────────────────────────

    @Override
    public void onEnable() {
        saveDefaultConfig();
        updateConfig();
        var cmd = getCommand("stalker");
        if (cmd != null) { cmd.setExecutor(this); cmd.setTabCompleter(this); }
        startLoop();
        BorrowedMob.init(this);
        memory = new Memory(getDataFolder(), getLogger());
        memory.load();
        getServer().getPluginManager().registerEvents(this, this);
        // release any mob that was left frozen by a crash/restart
        Bukkit.getScheduler().runTask(this, () -> {
            for (World w : Bukkit.getWorlds()) for (org.bukkit.entity.Entity e : w.getEntities()) BorrowedMob.restoreIfFrozen(e);
        });
        memLoop = Bukkit.getScheduler().runTaskTimer(this, this::memoryTick, 20L, 2L);

        if (getCommand("journal") != null) getCommand("journal").setExecutor(this);
        discord = new DiscordHook(this);
        discord.start();
        veylora = new VeyloraManager(this, discord);
        getServer().getPluginManager().registerEvents(veylora, this);
        veylora.load();                       // if she was started before, she is still here
        updates = new UpdateChecker(this);
        updates.start();
    }

    @Override
    public void onDisable() {
        if (loop != null) loop.cancel();
        if (memLoop != null) memLoop.cancel();
        BorrowedMob.releaseAll();
        if (updates != null) updates.stop();
        if (veylora != null) veylora.shutdown();
        if (discord != null) discord.stop();
        if (memory != null) {
            for (Player p : Bukkit.getOnlinePlayers()) if (trackable(p)) memory.onQuit(p, 50);
            memory.save();
        }
        for (FigureHandle f : new ArrayList<>(figures)) f.remove();
        figures.clear();
        CitizensFigure.shutdown();
        for (var e : fakedTorches.entrySet()) {
            Player p = Bukkit.getPlayer(e.getKey());
            if (p == null) continue;
            for (var t : e.getValue().entrySet()) p.sendBlockChange(t.getKey(), t.getKey().getBlock().getBlockData());
        }
        fakedTorches.clear();
    }

    // ───────────────────────── config auto-update ─────────────────────────

    /**
     * Adds any options that are missing from the server's config.yml (new in an update) and keeps
     * everything the owner already changed. A timestamped backup is saved first. Returns how many were added.
     */
    private int updateConfig() {
        try (java.io.InputStream in = getResource("config.yml")) {
            if (in == null) return 0;
            org.bukkit.configuration.file.YamlConfiguration def = org.bukkit.configuration.file.YamlConfiguration
                    .loadConfiguration(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            FileConfiguration cfg = getConfig();

            List<String> missing = new ArrayList<>();
            for (String key : def.getKeys(true)) {
                if (def.isConfigurationSection(key)) continue;           // only real values
                if (cfg.contains(key, true)) continue;                    // owner already has it
                // If the owner turned a parent into a plain value (e.g. "distance: 30"), don't overwrite it.
                boolean blocked = false;
                String[] parts = key.split("\\.");
                StringBuilder path = new StringBuilder();
                for (int i = 0; i < parts.length - 1; i++) {
                    if (i > 0) path.append('.');
                    path.append(parts[i]);
                    if (cfg.contains(path.toString(), true) && !(cfg.get(path.toString()) instanceof ConfigurationSection)) {
                        blocked = true;
                        break;
                    }
                }
                if (!blocked) missing.add(key);
            }
            if (missing.isEmpty()) return 0;

            java.io.File f = new java.io.File(getDataFolder(), "config.yml");
            if (f.exists()) {
                String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
                java.nio.file.Files.copy(f.toPath(), new java.io.File(getDataFolder(), "config-backup-" + stamp + ".yml").toPath());
            }
            for (String key : missing) {
                cfg.set(key, def.get(key));
                try {
                    cfg.setComments(key, def.getComments(key));
                    cfg.setInlineComments(key, def.getInlineComments(key));
                } catch (Throwable ignored) { }
            }
            saveConfig();
            getLogger().info("Config updated: added " + missing.size() + " new option(s) (your old config was backed up). New: "
                    + String.join(", ", missing.subList(0, Math.min(6, missing.size()))) + (missing.size() > 6 ? ", ..." : ""));
            return missing.size();
        } catch (Exception e) {
            getLogger().warning("Could not update config.yml: " + e.getMessage());
            return 0;
        }
    }

    private void startLoop() {
        if (loop != null) loop.cancel();
        int interval = Math.max(1, getConfig().getInt("check-interval-ticks", 40));
        loop = Bukkit.getScheduler().runTaskTimer(this, this::tick, interval, interval);
    }

    Memory memory() { return memory; }

    /** Used by Veylora: fires an event on a player right now. Returns false if the player isn't eligible. */
    boolean trigger(String event, Player p, boolean checkNight) {
        if (!eligible(p, checkNight)) return false;
        run(event, p);
        return true;
    }

    // ───────────────────────── main loop ─────────────────────────

    private void tick() {
        if (!getConfig().getBoolean("enabled", true)) return;
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!eligible(p, true)) { nextRoll.remove(p.getUniqueId()); continue; }
            Long next = nextRoll.get(p.getUniqueId());
            if (next == null) {
                nextRoll.put(p.getUniqueId(), now + secs("first-roll-delay-seconds", 30, 120));
                continue;
            }
            if (now < next) continue;
            nextRoll.put(p.getUniqueId(), now + secs("cooldown-seconds", 90, 300));
            String pick = pickEvent();
            if (pick != null) run(pick, p);
        }
    }

    private boolean eligible(Player p, boolean checkNight) {
        var cfg = getConfig();
        if (!p.isOnline() || p.isDead()) return false;
        String perm = cfg.getString("immune-permission", "stalker.immune");
        if (perm != null && !perm.isEmpty() && p.hasPermission(perm)) return false;
        for (String g : cfg.getStringList("ignore-gamemodes"))
            if (p.getGameMode().name().equalsIgnoreCase(g)) return false;
        World w = p.getWorld();
        List<String> worlds = cfg.getStringList("worlds");
        if (worlds.isEmpty()) { if (w.getEnvironment() != World.Environment.NORMAL) return false; }
        else if (!worlds.contains(w.getName())) return false;
        if (checkNight && cfg.getBoolean("night-only", true)) {
            long t = w.getTime();
            long s = cfg.getLong("night-start", 13000), e = cfg.getLong("night-end", 23000);
            boolean night = s <= e ? (t >= s && t <= e) : (t >= s || t <= e);
            if (!night) return false;
        }
        return true;
    }

    private String pickEvent() {
        ConfigurationSection w = getConfig().getConfigurationSection("weights");
        if (w == null) return null;
        double total = 0;
        for (String k : w.getKeys(false)) total += Math.max(0, w.getDouble(k));
        if (total <= 0) return null;
        double r = rng.nextDouble() * total;
        for (String k : w.getKeys(false)) {
            r -= Math.max(0, w.getDouble(k));
            if (r < 0) return k.equalsIgnoreCase("none") ? null : k.toLowerCase();
        }
        return null;
    }

    private void run(String event, Player p) {
        ConfigurationSection c = getConfig().getConfigurationSection("events." + event);
        if (c == null) return;
        switch (event) {
            case "footsteps" -> footsteps(p, c);
            case "ambient" -> ambient(p, c);
            case "figure" -> { figure(p, c); }
            case "mimic" -> { mimic(p, c, false); }
            case "host" -> { host(p, c); }
            case "torches" -> torches(p, c);
        }
    }

    // ───────────────────────── footsteps ─────────────────────────

    private void footsteps(Player p, ConfigurationSection c) {
        int steps = (int) Math.round(between(c, "steps", 4, 12));
        double startDist = between(c, "start-distance", 8, 16);
        double stopDist = c.getDouble("stop-distance", 3.0);
        double approach = c.getDouble("approach-per-step", 0.8);
        int interval = Math.max(1, c.getInt("step-interval-ticks", 9));
        double spread = c.getDouble("behind-spread-degrees", 50);
        boolean behind = c.getBoolean("behind-player", true);
        double angle = behind
                ? p.getLocation().getYaw() + 180 + (rng.nextDouble() * 2 - 1) * spread
                : rng.nextDouble() * 360;

        new BukkitRunnable() {
            int i = 0;
            double d = startDist;
            @Override public void run() {
                if (!p.isOnline() || i >= steps) { cancel(); return; }
                Location pl = p.getLocation();
                double rad = Math.toRadians(angle);
                Location g = ground(pl.getWorld(), pl.getX() - Math.sin(rad) * d, pl.getZ() + Math.cos(rad) * d, pl.getBlockY());
                if (g != null) {
                    Block under = g.getBlock().getRelative(0, -1, 0);
                    Sound s = under.getBlockData().getSoundGroup().getStepSound();
                    float vol = (float) between(c, "volume", 0.5, 0.9);
                    float pitch = (float) between(c, "pitch", 0.8, 1.0);
                    p.playSound(g, s, SoundCategory.PLAYERS, vol, pitch);
                }
                d = Math.max(stopDist, d - approach);
                i++;
            }
        }.runTaskTimer(this, 0L, interval);
    }

    // ───────────────────────── ambient sounds ─────────────────────────

    private void ambient(Player p, ConfigurationSection c) {
        List<String> raw = c.getStringList("sounds");
        List<String> keys = new ArrayList<>();
        List<Double> weights = new ArrayList<>();
        double total = 0;
        for (String line : raw) {
            String key = line; double wt = 1;
            int idx = line.lastIndexOf(':');
            if (idx > 0) {
                try { wt = Double.parseDouble(line.substring(idx + 1)); key = line.substring(0, idx); }
                catch (NumberFormatException ignored) { }
            }
            if (wt <= 0) continue;
            keys.add(key); weights.add(wt); total += wt;
        }
        if (keys.isEmpty()) return;
        int count = (int) Math.round(between(c, "count", 1, 2));
        long delay = 0;
        for (int n = 0; n < count; n++) {
            double r = rng.nextDouble() * total;
            String chosen = keys.get(0);
            for (int k = 0; k < keys.size(); k++) { r -= weights.get(k); if (r < 0) { chosen = keys.get(k); break; } }
            final String sound = chosen;
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!p.isOnline()) return;
                double dist = between(c, "distance", 6, 20);
                double rad = Math.toRadians(rng.nextDouble() * 360);
                Location pl = p.getLocation();
                Location at = pl.clone().add(-Math.sin(rad) * dist, rng.nextDouble() * 3 - 1, Math.cos(rad) * dist);
                p.playSound(at, sound, SoundCategory.AMBIENT,
                        (float) between(c, "volume", 0.4, 1.0), (float) between(c, "pitch", 0.6, 1.0));
            }, delay);
            delay += (long) between(c, "gap-ticks", 20, 100);
        }
    }

    // ───────────────────────── distant figure ─────────────────────────

    /** Returns where the figure spawned, or null (with figureFailReason set). */
    private Location figure(Player p, ConfigurationSection c) {
        if (hasFigure.contains(p.getUniqueId())) { figureFailReason = "you already have a figure out there"; return null; }
        Location pl = p.getLocation();
        double dist = between(c, "distance", 22, 40);
        double off = between(c, "angle-degrees", 25, 85) * (rng.nextBoolean() ? 1 : -1);
        double rad = Math.toRadians(pl.getYaw() + off);
        Location g = ground(pl.getWorld(), pl.getX() - Math.sin(rad) * dist, pl.getZ() + Math.cos(rad) * dist, pl.getBlockY());
        if (g == null) { figureFailReason = "no safe ground at the chosen spot (trees, water or caves). Try again in open terrain"; return null; }
        if (c.getBoolean("require-open-sky-nearby", false) && g.getWorld().getHighestBlockYAt(g) > g.getBlockY() + 1) { figureFailReason = "the chosen spot is under cover and require-open-sky-nearby is on"; return null; }

        FigureHandle m = spawnFigure(p, g, c);
        if (m == null) { figureFailReason = "the figure could not be spawned (" + citizensNote + ")"; return null; }
        figures.add(m);
        hasFigure.add(p.getUniqueId());

        int maxTicks = c.getInt("max-seconds", 25) * 20;
        double vanishDist = c.getDouble("vanish-distance", 12);
        boolean vanishOnLook = c.getBoolean("vanish-on-look", true);
        double lookCos = Math.cos(Math.toRadians(c.getDouble("look-angle-degrees", 10)));
        int lookNeeded = c.getInt("look-ticks", 12);
        boolean face = c.getBoolean("face-player", true);

        new BukkitRunnable() {
            int age = 0, look = 0;
            void end() { m.remove(); figures.remove(m); hasFigure.remove(p.getUniqueId()); cancel(); }
            @Override public void run() {
                if (!p.isOnline() || !m.isValid() || p.getWorld() != m.world()) { end(); return; }
                age += 2;
                if (age > maxTicks) { end(); return; }
                Location eye = p.getEyeLocation();
                Vector to = m.eye().toVector().subtract(eye.toVector());
                double d = to.length();
                if (d < vanishDist) { end(); return; }
                if (vanishOnLook) {
                    if (eye.getDirection().dot(to.clone().normalize()) > lookCos) {
                        look += 2;
                        if (look >= lookNeeded) { end(); return; }
                    } else look = 0;
                }
                if (face) m.faceTowards(eye);
            }
        }.runTaskTimer(this, 2L, 2L);
        return g;
    }

    /** Citizens NPC if available (works for Geyser/Bedrock), else Java-only Mannequin. */
    private FigureHandle spawnFigure(Player p, Location g, ConfigurationSection c) {
        String mode = c.getString("mode", "auto").toLowerCase(Locale.ROOT);
        citizensNote = "";
        if (mode.equals("citizens") || mode.equals("auto")) {
            if (!CitizensFigure.available()) {
                citizensNote = CitizensFigure.unavailableReason();
            } else {
                FigureHandle f = CitizensFigure.create(this, p, g, c);
                if (f != null) { figureBackend = "Citizens NPC"; return f; }
                citizensNote = "Citizens failed: " + CitizensFigure.lastError;
            }
            if (mode.equals("citizens")) return null;   // forced mode, don't silently fall back
        }
        figureBackend = "Mannequin (Java only)";
        return MannequinFigure.create(this, p, g);
    }

    // ───────────────────────── learning (memory) ─────────────────────────

    private boolean memOn() { return getConfig().getBoolean("memory.enabled", true); }

    /** Players with the immune permission are never learned or copied (their opt-out). */
    private boolean trackable(Player p) {
        String perm = getConfig().getString("immune-permission", "stalker.immune");
        return perm == null || perm.isEmpty() || !p.hasPermission(perm);
    }

    private void memoryTick() {
        if (!memOn() || memory == null) return;
        memTick++;
        var cfg = getConfig();
        int buf = Math.max(20, (int) (cfg.getDouble("memory.buffer-seconds", 12) * 10));
        List<Player> list = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!trackable(p) || p.isDead()) continue;
            list.add(p);
            memory.sample(p, buf);
        }
        if (memTick % 50 == 0) {                         // every 5 seconds: who is near whom?
            double r = cfg.getDouble("memory.bond-radius", 32.0);
            for (int i = 0; i < list.size(); i++) {
                for (int j = i + 1; j < list.size(); j++) {
                    Player a = list.get(i), b = list.get(j);
                    if (a.getWorld() != b.getWorld()) continue;
                    if (a.getLocation().distanceSquared(b.getLocation()) <= r * r)
                        memory.bondAdd(a.getUniqueId(), b.getUniqueId(), 5.0);
                }
            }
        }
        if (memTick % 300 == 0) for (Player p : list) memory.snapshot(p);   // every 30s: skin + gear
        long saveEvery = Math.max(1, cfg.getLong("memory.save-minutes", 5)) * 600L;
        if (memTick % saveEvery == 0) {
            memory.decayIfDue(cfg.getDouble("memory.decay-per-day", 0.92));
            memory.save();
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (memOn() && memory != null && trackable(e.getPlayer())) memory.onQuit(e.getPlayer(), 50);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        // wait a moment so Bedrock/Floodgate skins have applied
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline() && memOn() && memory != null && trackable(p)) memory.snapshot(p);
        }, 100L);
    }

    // ───────────────────────── mimic: it copies someone you know ─────────────────────────

    /** Returns where the mimic spawned, or null (with figureFailReason set). */
    private Location mimic(Player p, ConfigurationSection c, boolean testing) {
        if (memory == null || !memOn()) { figureFailReason = "memory is disabled in the config"; return null; }
        if (!CitizensFigure.available()) { figureFailReason = "mimic needs Citizens: " + CitizensFigure.unavailableReason(); return null; }
        if (hasFigure.contains(p.getUniqueId())) { figureFailReason = "you already have a figure out there"; return null; }

        double minBond = testing ? 1 : getConfig().getDouble("memory.min-bond-seconds", 1200);
        double away = c.getDouble("min-away-distance", 80);
        int samples = Math.max(10, (int) Math.round(between(c, "clip-seconds", 2, 5) * 10));

        Map<UUID, Double> bonds = memory.bond.get(p.getUniqueId());
        if (bonds == null || bonds.isEmpty()) { figureFailReason = "it hasn't learned anyone you spend time near yet"; return null; }

        List<UUID> ids = new ArrayList<>();
        List<Double> weights = new ArrayList<>();
        double total = 0;
        int noSkin = 0;
        boolean requireSkin = c.getBoolean("require-skin", true);
        for (var e : bonds.entrySet()) {
            if (e.getValue() < minBond) continue;
            UUID id = e.getKey();
            Memory.Profile prof = memory.profiles.get(id);
            if (prof == null || memory.clipFor(id, samples) == null) continue;
            if (requireSkin && !prof.hasSkin(c.getBoolean("lookup-skin-by-name", true))) { noSkin++; continue; }   // no usable skin
            Player other = Bukkit.getPlayer(id);
            if (other != null && other.isOnline() && other.getWorld() == p.getWorld()
                    && other.getLocation().distance(p.getLocation()) < away) continue;   // they're right there
            ids.add(id); weights.add(e.getValue()); total += e.getValue();
        }
        if (ids.isEmpty()) {
            figureFailReason = "nobody you're close to is offline or far away right now (or it hasn't learned enough yet)"
                    + (noSkin > 0 ? "; " + noSkin + " learned player(s) were skipped because no usable skin was found (cracked/Bedrock skins need SkinsRestorer or Floodgate skin upload)" : "");
            return null;
        }
        double r = rng.nextDouble() * total;
        UUID chosen = ids.get(0);
        for (int i = 0; i < ids.size(); i++) { r -= weights.get(i); if (r < 0) { chosen = ids.get(i); break; } }

        Memory.Profile prof = memory.profiles.get(chosen);
        List<double[]> clip = memory.clipFor(chosen, samples);
        if (clip == null) { figureFailReason = "no movement recorded for that player"; return null; }

        Location pl = p.getLocation();
        double dist = between(c, "distance", 18, 32);
        double off = between(c, "angle-degrees", 20, 70) * (rng.nextBoolean() ? 1 : -1);
        double rad = Math.toRadians(pl.getYaw() + off);
        Location g = ground(pl.getWorld(), pl.getX() - Math.sin(rad) * dist, pl.getZ() + Math.cos(rad) * dist, pl.getBlockY());
        if (g == null) { figureFailReason = "no safe ground at the chosen spot. Try again in open terrain"; return null; }

        FigureHandle f = CitizensFigure.create(this, p, g, c, prof,
                c.getBoolean("copy-armor", true), c.getBoolean("copy-hand-item", false));
        if (f == null) { figureFailReason = "the NPC could not be spawned (" + CitizensFigure.lastError + ")"; return null; }
        figureBackend = "Citizens NPC copying " + prof.name;
        figures.add(f);
        hasFigure.add(p.getUniqueId());

        double theta = c.getBoolean("rotate-clip", true) ? rng.nextDouble() * Math.PI * 2 : 0;
        double cos = Math.cos(theta), sin = Math.sin(theta);
        double thetaDeg = Math.toDegrees(theta);
        int holdTicks = (int) (c.getDouble("hold-seconds", 1.5) * 20);
        final boolean wave = c.getBoolean("wave", true);
        double vanishDist = c.getDouble("vanish-distance", 8);
        boolean vanishOnLook = c.getBoolean("vanish-on-look", true);
        double lookCos = Math.cos(Math.toRadians(c.getDouble("look-angle-degrees", 8)));
        int lookNeeded = c.getInt("look-ticks", 30);
        final Location start = g.clone();
        final double[] lastY = { g.getY() };

        new BukkitRunnable() {
            int i = 0, hold = 0, look = 0, age = 0;
            void end() { f.remove(); figures.remove(f); hasFigure.remove(p.getUniqueId()); cancel(); }
            @Override public void run() {
                if (!p.isOnline() || !f.isValid() || p.getWorld() != f.world()) { end(); return; }
                age += 2;
                if (age > 20 * 60) { end(); return; }
                Location eye = p.getEyeLocation();
                Location fe = f.eye();
                Vector to = fe.toVector().subtract(eye.toVector());
                if (to.length() < vanishDist) { end(); return; }
                if (vanishOnLook) {
                    if (eye.getDirection().dot(to.clone().normalize()) > lookCos) {
                        look += 2;
                        if (look >= lookNeeded) { end(); return; }
                    } else look = 0;
                }
                if (i < clip.size()) {
                    double[] s = clip.get(i++);
                    double x = start.getX() + s[0] * cos - s[2] * sin;
                    double z = start.getZ() + s[0] * sin + s[2] * cos;
                    Location gl = ground(start.getWorld(), x, z, (int) Math.floor(lastY[0]));
                    if (gl != null) lastY[0] = gl.getY();
                    f.moveTo(new Location(start.getWorld(), x, lastY[0], z, (float) (s[3] + thetaDeg), (float) s[4]));
                } else {
                    f.faceTowards(eye);                 // the clip is over: it just stands and looks at you
                    if (wave && hold % 10 == 0) f.wave();     // an empty chair, waving
                    hold += 2;
                    if (hold >= holdTicks) end();
                }
            }
        }.runTaskTimer(this, 2L, 2L);

        figureFailReason = "";
        mimicName = prof.name;
        return g;
    }
    private String mimicName = "";

    /** "about 30 blocks away, to your left" */
    private String where(Player p, Location at) {
        Location pl = p.getLocation();
        double dist = Math.hypot(at.getX() - pl.getX(), at.getZ() - pl.getZ());
        double target = Math.toDegrees(Math.atan2(-(at.getX() - pl.getX()), at.getZ() - pl.getZ()));
        double diff = ((target - pl.getYaw()) % 360 + 540) % 360 - 180;
        String side = Math.abs(diff) < 20 ? "straight ahead" : diff > 0 ? "to your right" : "to your left";
        return "about " + Math.round(dist) + " blocks away, " + side;
    }

    // ───────────────────────── host: a villager (or other mob) borrowed by the Stalker ─────────────────────────

    /** Returns the borrowed mob, or null (with figureFailReason set). */
    private org.bukkit.entity.LivingEntity host(Player p, ConfigurationSection c) {
        if (hasFigure.contains(p.getUniqueId())) { figureFailReason = "you already have a figure out there"; return null; }
        org.bukkit.entity.LivingEntity m = BorrowedMob.start(this, p, c, rng, () -> hasFigure.remove(p.getUniqueId()));
        if (m == null) { figureFailReason = BorrowedMob.lastFail; return null; }
        hasFigure.add(p.getUniqueId());
        return m;
    }

    @EventHandler
    public void onEntitiesLoad(org.bukkit.event.world.EntitiesLoadEvent e) {
        for (org.bukkit.entity.Entity en : e.getEntities()) BorrowedMob.restoreIfFrozen(en);
    }

    // ───────────────────────── torches → redstone torches (client-side) ─────────────────────────

    private void torches(Player p, ConfigurationSection c) {
        int radius = c.getInt("radius", 12);
        boolean soul = c.getBoolean("include-soul-torches", true);
        boolean lit = c.getBoolean("redstone-lit", false);
        int stagger = Math.max(0, c.getInt("stagger-ticks", 10));
        World w = p.getWorld();
        Location pl = p.getLocation();
        int px = pl.getBlockX(), py = pl.getBlockY(), pz = pl.getBlockZ();

        List<Block> found = new ArrayList<>();
        for (int x = px - radius; x <= px + radius; x++) {
            for (int z = pz - radius; z <= pz + radius; z++) {
                if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = py - radius; y <= py + radius; y++) {
                    Block b = w.getBlockAt(x, y, z);
                    Material t = b.getType();
                    if (t == Material.TORCH || t == Material.WALL_TORCH
                            || (soul && (t == Material.SOUL_TORCH || t == Material.SOUL_WALL_TORCH)))
                        found.add(b);
                }
            }
        }
        if (found.isEmpty()) return;
        Collections.shuffle(found, rng);
        int amount = Math.min(found.size(), (int) Math.round(between(c, "amount", 2, 6)));

        Map<Location, BlockData> store = fakedTorches.computeIfAbsent(p.getUniqueId(), k -> new HashMap<>());
        for (int i = 0; i < amount; i++) {
            Block b = found.get(i);
            Location loc = b.getLocation();
            BlockData orig = b.getBlockData();
            boolean wall = b.getType() == Material.WALL_TORCH || b.getType() == Material.SOUL_WALL_TORCH;
            BlockData fake = (wall ? Material.REDSTONE_WALL_TORCH : Material.REDSTONE_TORCH).createBlockData();
            if (wall && orig instanceof Directional od && fake instanceof Directional fd) fd.setFacing(od.getFacing());
            if (fake instanceof Lightable l) l.setLit(lit);

            long on = (long) i * stagger;
            long off = on + (long) (between(c, "revert-seconds", 8, 30) * 20);
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!p.isOnline()) return;
                store.put(loc, orig);
                p.sendBlockChange(loc, fake);
            }, on);
            Bukkit.getScheduler().runTaskLater(this, () -> {
                store.remove(loc);
                if (p.isOnline()) p.sendBlockChange(loc, loc.getBlock().getBlockData());
            }, off);
        }
    }

    // ───────────────────────── helpers ─────────────────────────

    private Location ground(World w, double x, double z, int refY) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        if (!w.isChunkLoaded(bx >> 4, bz >> 4)) return null;
        for (int y = refY + 4; y >= refY - 6; y--) {
            Block b = w.getBlockAt(bx, y, bz);
            if (b.getType().isSolid()
                    && w.getBlockAt(bx, y + 1, bz).isPassable()
                    && w.getBlockAt(bx, y + 2, bz).isPassable())
                return new Location(w, bx + 0.5, y + 1, bz + 0.5);
        }
        return null;
    }

    /** Reads section.min / section.max (or a plain number) and returns a random value between. */
    private double between(ConfigurationSection c, String path, double defMin, double defMax) {
        double a, b;
        if (c.isConfigurationSection(path)) {
            a = c.getDouble(path + ".min", defMin);
            b = c.getDouble(path + ".max", defMax);
        } else if (c.isSet(path)) { a = b = c.getDouble(path); }
        else { a = defMin; b = defMax; }
        if (b < a) { double t = a; a = b; b = t; }
        return a + rng.nextDouble() * (b - a);
    }

    private long secs(String path, double defMin, double defMax) {
        return (long) (between(getConfig(), path, defMin, defMax) * 1000);
    }

    // ───────────────────────── admin command (replies go to the sender only) ─────────────────────────

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (cmd.getName().equalsIgnoreCase("journal")) {
            if (s instanceof Player jp) veylora.journal(jp);
            return true;
        }
        if (a.length == 0) return false;
        if (a[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            int added = updateConfig();
            startLoop();
            if (veylora != null) veylora.restartLoops();
            nextRoll.clear();
            s.sendMessage("Stalker config reloaded." + (added > 0 ? " Added " + added + " new option(s) from this update." : ""));
            return true;
        }
        if (a[0].equalsIgnoreCase("start")) {
            if (a.length < 2 || !a[1].equalsIgnoreCase("veylora")) { s.sendMessage("§7[Stalker] Usage: /stalker start veylora"); return true; }
            veylora.start(s);
            return true;
        }
        if (a[0].equalsIgnoreCase("veylora") || a[0].equalsIgnoreCase("site") || a[0].equalsIgnoreCase("book")) {
            return veylora.command(s, a);
        }
        if (a[0].equalsIgnoreCase("memory")) {
            if (!(s instanceof Player p)) { s.sendMessage("Run this in-game as a player."); return true; }
            var top = memory.top(p.getUniqueId(), 5);
            if (top.isEmpty()) { p.sendMessage("§7[Stalker] It hasn't learned anyone around you yet."); return true; }
            p.sendMessage("§a[Stalker] Who it has learned around you (minutes spent nearby):");
            for (var e : top) {
                var pr = memory.profiles.get(e.getKey());
                p.sendMessage("§7- §f" + (pr == null ? e.getKey().toString().substring(0, 8) : pr.name)
                        + " §7" + Math.round(e.getValue() / 60.0) + " min"
                        + (pr == null ? "" : pr.skinValue != null ? " §a(skin saved)"
                        : pr.hasSkin(getConfig().getBoolean("events.mimic.lookup-skin-by-name", true)) ? " §e(skin by name)" : " §c(no skin yet)"));
            }
            return true;
        }
        if (a[0].equalsIgnoreCase("test")) {
            if (!(s instanceof Player p)) { s.sendMessage("Run this in-game as a player."); return true; }
            if (a.length < 2) { p.sendMessage("§cUsage: /stalker test <footsteps|ambient|figure|mimic|host|torches>"); return true; }
            String event = a[1].toLowerCase();
            ConfigurationSection c = getConfig().getConfigurationSection("events." + event);
            if (c == null) { p.sendMessage("§cUnknown event '" + event + "'. Use footsteps, ambient, figure, mimic, host or torches."); return true; }
            if (event.equals("figure")) {
                Location at = figure(p, c);
                if (at == null) { p.sendMessage("§c[Stalker] Figure did not spawn: " + figureFailReason + "."); return true; }
                p.sendMessage("§a[Stalker] Figure spawned (" + figureBackend + ") at §f"
                        + at.getBlockX() + ", " + at.getBlockY() + ", " + at.getBlockZ()
                        + " §a- " + where(p, at) + ".");
                p.sendMessage("§7It disappears if you stare at it or get too close.");
                if (!citizensNote.isEmpty()) p.sendMessage("§e[Stalker] Citizens was not used: " + citizensNote + ".");
                return true;
            }
            if (event.equals("host")) {
                org.bukkit.entity.LivingEntity m = host(p, c);
                if (m == null) { p.sendMessage("§c[Stalker] Nothing was borrowed: " + figureFailReason + "."); return true; }
                Location at = m.getLocation();
                p.sendMessage("§a[Stalker] Borrowed a §f" + m.getType().name().toLowerCase(Locale.ROOT) + "§a at §f"
                        + at.getBlockX() + ", " + at.getBlockY() + ", " + at.getBlockZ() + " §a- " + where(p, at) + ".");
                p.sendMessage("§7Its eyes light up in about a second. It lets go if you stare at it or get close.");
                return true;
            }
            if (event.equals("mimic")) {
                Location at = mimic(p, c, true);
                if (at == null) { p.sendMessage("§c[Stalker] Mimic did not start: " + figureFailReason + "."); return true; }
                p.sendMessage("§a[Stalker] Mimicking §f" + mimicName + "§a at §f"
                        + at.getBlockX() + ", " + at.getBlockY() + ", " + at.getBlockZ()
                        + " §a- " + where(p, at) + ".");
                p.sendMessage("§7It replays a few seconds of their real movement, then stares at you.");
                return true;
            }
            run(event, p);
            String hint = switch (event) {
                case "footsteps" -> "Listen behind you.";
                case "ambient" -> "You should hear a distant sound.";
                case "torches" -> "Nearby torches will flicker to redstone torches (needs torches within range).";
                default -> "";
            };
            p.sendMessage("§a[Stalker] Triggered '" + event + "'. §7" + hint);
            return true;
        }
        return false;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String alias, String[] a) {
        if (cmd.getName().equalsIgnoreCase("journal")) return List.of();
        if (a.length == 1) return List.of("reload", "test", "memory", "start", "veylora", "site", "book");
        if (a.length == 2 && a[0].equalsIgnoreCase("start")) return List.of("veylora");
        if (a.length == 2 && a[0].equalsIgnoreCase("test")) return List.of("footsteps", "ambient", "figure", "mimic", "host", "torches");
        return List.of();
    }
}
