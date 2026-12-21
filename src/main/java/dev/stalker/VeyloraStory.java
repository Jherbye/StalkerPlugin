package dev.stalker;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Lectern;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.Lantern;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

/**
 * The shared story: eight chapters with gates that the whole server must meet, the three-plate crypt door,
 * the lighthouse blueprint (ghost outline and shape check), the lantern vote, and the two endings.
 */
final class VeyloraStory implements Listener {

    private static final Set<Material> BRICKS = Set.of(Material.STONE_BRICKS, Material.MOSSY_STONE_BRICKS,
            Material.CRACKED_STONE_BRICKS, Material.CHISELED_STONE_BRICKS, Material.DEEPSLATE_BRICKS,
            Material.DEEPSLATE_TILES, Material.POLISHED_DEEPSLATE, Material.CRACKED_DEEPSLATE_BRICKS);
    private static final List<String> HOUSES = List.of("mira", "tobin", "juno", "pell", "k_house", "oldcabin");

    private final StalkerPlugin plugin;
    private final VeyloraManager m;

    // ---- saved ----
    int chapter = 1;
    long chapterAt = System.currentTimeMillis(), lastHint;
    boolean communionCabin, vaultBuilt, vaultOpen, lighthouseDone;
    int offered, loreVersion;
    final Set<String> plans = new LinkedHashSet<>();
    final Map<UUID, Set<String>> found = new HashMap<>();
    double serverTrust;
    final Map<UUID, Integer> trust = new HashMap<>();
    long voteEndsAt;
    final Map<UUID, String> votes = new HashMap<>();
    String ending = "";
    final List<VeyloraWorld.Point> points = new ArrayList<>();

    // ---- runtime ----
    final Map<String, Long> hostilePoint = new HashMap<>();
    final Map<UUID, Long> blockUntil = new HashMap<>();
    private long lastFestival, lastMissingHint;
    private final List<BukkitTask> tasks = new ArrayList<>();

    VeyloraStory(StalkerPlugin plugin, VeyloraManager m) {
        this.plugin = plugin;
        this.m = m;
    }

    // ───────────────────────── numbers from the config ─────────────────────────

    int floors() { return plugin.getConfig().getInt("veylora.lighthouse.floors", 6); }
    int floorHeight() { return plugin.getConfig().getInt("veylora.lighthouse.floor-height", 4); }
    int panes() { return plugin.getConfig().getInt("veylora.lighthouse.panes", 12); }
    int ring() { return plugin.getConfig().getInt("veylora.lighthouse.blue-ring", 4); }
    int height() { return floors() * floorHeight(); }

    double chapterMult() {
        List<Double> l = plugin.getConfig().getDoubleList("veylora.presence.chapter-multipliers");
        if (!l.isEmpty()) return l.get(Math.min(chapter, l.size()) - 1);
        return 1.0 + 0.15 * (chapter - 1);
    }

    // ───────────────────────── tasks ─────────────────────────

    void startTasks() {
        stopTasks();
        tasks.add(Bukkit.getScheduler().runTaskTimer(plugin, this::platesTick, 100L, 10L));
        tasks.add(Bukkit.getScheduler().runTaskTimer(plugin, this::outlineTick, 100L, 20L));
        tasks.add(Bukkit.getScheduler().runTaskTimer(plugin, this::lighthouseTick, 200L, 100L));
        tasks.add(Bukkit.getScheduler().runTaskTimer(plugin, this::slowTick, 1200L, 1200L));
        tasks.add(Bukkit.getScheduler().runTaskTimer(plugin, this::farmTick, 6000L, 24000L));
    }

    void stopTasks() {
        for (BukkitTask t : tasks) t.cancel();
        tasks.clear();
    }

    // ───────────────────────── places ─────────────────────────

    List<VeyloraWorld.Point> allPoints() {
        List<VeyloraWorld.Point> out = new ArrayList<>(points);
        for (String n : List.of("cabin", "shrine", "crypt")) {
            VeyloraStructures.Built b = m.sites.get(n);
            boolean have = false;
            for (VeyloraWorld.Point p : out) if (p.name().equals(n)) have = true;
            if (b != null && !have) out.add(new VeyloraWorld.Point(n, b.world(), b.x(), b.y(), b.z(), n.equals("cabin") ? 12 : 14));
        }
        return out;
    }

    VeyloraWorld.Point pointNamed(String name) {
        for (VeyloraWorld.Point p : allPoints()) if (p.name().equals(name)) return p;
        return null;
    }

    /** The important place this player is standing in, if any. */
    VeyloraWorld.Point pointAt(Player p) {
        Location l = p.getLocation();
        VeyloraWorld.Point best = null;
        double bd = Double.MAX_VALUE;
        for (VeyloraWorld.Point pt : allPoints()) {
            if (pt.name().equals("farm") || !pt.world().equals(l.getWorld().getName())) continue;
            double h = Math.hypot(l.getX() - pt.x(), l.getZ() - pt.z());
            double v = Math.abs(l.getY() - pt.y());
            if (h > pt.radius() || v > (pt.name().equals("crypt") ? 16 : 12)) continue;
            if (h < bd) { bd = h; best = pt; }
        }
        return best;
    }

    // ───────────────────────── clues and chapters ─────────────────────────

    void playerFound(Player p, String id) {
        found.computeIfAbsent(p.getUniqueId(), k -> new LinkedHashSet<>()).add(id);
    }

    boolean hasFriend(UUID u, String plan) {
        Set<String> s = found.get(u);
        return s != null && s.contains("friend_" + plan);
    }

    int friendPages() {
        int n = 0;
        for (String k : m.clues.keySet()) if (k.startsWith("friend_")) n++;
        return n;
    }

    private boolean gate(int n) {
        return switch (n) {
            case 2 -> m.clues.containsKey("cabin_diary");
            case 3 -> communionCabin;
            case 4 -> friendPages() >= 5;
            case 5 -> m.clues.containsKey("shrine_letter") && offered >= 3;
            case 6 -> plans.size() >= 4;
            case 7 -> m.clues.containsKey("admin_log");
            case 8 -> lighthouseDone;
            default -> false;
        };
    }

    void checkGates() {
        if (!m.isStarted() || !ending.isEmpty()) return;
        while (chapter < 8 && gate(chapter + 1)) openChapter(chapter + 1);
    }

    private void openChapter(int n) {
        chapter = n;
        chapterAt = System.currentTimeMillis();
        lastHint = 0;
        long hours = plugin.getConfig().getLong("veylora.vote.hours", 48);
        if (n == 8) voteEndsAt = chapterAt + hours * 3_600_000L;
        m.log("STORY", "Chapter " + n + " opened.");
        m.discord.send(m.fill(m.text("discord.chapter." + n, "**Chapter " + n + " has opened.** The server is getting closer."))
                .replace("{hours}", String.valueOf(hours)));
        m.save();
    }

    void fillBlank(String plan, Player p) {
        if (!plans.add(plan)) return;
        m.log("STORY", p.getName() + " learned the blank of the '" + plan + "' plan.");
        m.discord.send(m.text("discord.plan", "📐 **A plan was completed.** One more part of the lighthouse is clear. ({n}/4)")
                .replace("{n}", String.valueOf(plans.size())));
        checkGates();
        m.save();
    }

    /** Soul lanterns at the shrine are offerings in chapter 4 and votes in chapter 8. */
    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!m.isStarted() || !ending.isEmpty()) return;
        Material t = e.getBlock().getType();
        boolean soul = t == Material.SOUL_LANTERN, white = t == Material.LANTERN;
        if (!soul && !white) return;
        VeyloraWorld.Point shrine = pointNamed("shrine");
        Location l = e.getBlock().getLocation();
        if (shrine == null || !l.getWorld().getName().equals(shrine.world())
                || Math.hypot(l.getX() - shrine.x(), l.getZ() - shrine.z()) > 12) return;
        Player p = e.getPlayer();
        if (chapter == 4 && soul) {
            offered++;
            m.log("STORY", p.getName() + " offered a soul lantern at the shrine (" + offered + ").");
            checkGates();
            m.save();
        } else if (chapter == 8) {
            votes.put(p.getUniqueId(), soul ? "STAY" : "REST");
            int stay = 0, rest = 0;
            for (String v : votes.values()) if ("REST".equals(v)) rest++; else stay++;
            m.log("STORY", p.getName() + " voted " + (soul ? "STAY" : "REST") + " (" + stay + " stay, " + rest + " rest).");
            m.discord.send(m.text("discord.vote", "🕯️ A lantern was lit at the shrine. Blue: {stay}. White: {rest}.")
                    .replace("{stay}", String.valueOf(stay)).replace("{rest}", String.valueOf(rest)));
            m.save();
        }
    }

    // ───────────────────────── crypt door: three plates, three players ─────────────────────────

    private void platesTick() {
        if (!m.isStarted() || vaultOpen || !vaultBuilt || chapter < 6) return;
        VeyloraStructures.Built crypt = m.sites.get("crypt");
        World w = m.world();
        if (crypt == null || w == null) return;
        Set<UUID> used = new HashSet<>();
        int covered = 0;
        for (int[] c : VeyloraWorld.plates(crypt)) {
            for (Player p : w.getPlayers()) {
                Location l = p.getLocation();
                if (l.getBlockX() == c[0] && l.getBlockY() == c[1] && l.getBlockZ() == c[2]
                        && !m.untouchable(p) && used.add(p.getUniqueId())) { covered++; break; }
            }
        }
        if (covered >= 3) {
            vaultOpen = true;
            VeyloraWorld.openVault(w, crypt);
            m.log("STORY", "Three players opened the vault under the crypt.");
            m.discord.send(m.fill(m.text("discord.vault", "🚪 **The crypt's inner door opened.** Three of you stood together.")));
            m.save();
        }
    }

    // ───────────────────────── the lighthouse ─────────────────────────

    private void dot(Player p, World w, double x, double y, double z) {
        p.spawnParticle(Particle.END_ROD, new Location(w, x, y, z), 1, 0, 0, 0, 0);
    }

    /** A ghost outline of the finished tower, shown only to players who read the matching plan. */
    private void outlineTick() {
        if (!m.isStarted() || chapter < 5 || plans.isEmpty() || !ending.isEmpty()) return;
        VeyloraStructures.Built lh = m.sites.get("lighthouse");
        World w = m.world();
        if (lh == null || w == null) return;
        int h = height(), fh = floorHeight();
        double cx = lh.x() + 0.5, cz = lh.z() + 0.5;
        int by = lh.y();
        for (Player p : w.getPlayers()) {
            if (Math.hypot(p.getLocation().getX() - lh.x(), p.getLocation().getZ() - lh.z()) > 70) continue;
            Set<String> mine = found.get(p.getUniqueId());
            if (mine == null) continue;
            if (plans.contains("mira") && mine.contains("friend_mira")) {
                for (int k = 0; k <= floors(); k++) {
                    double y = by + 1 + k * fh;
                    for (int i = -4; i <= 4; i += 2) {
                        dot(p, w, cx + i, y, cz - 4); dot(p, w, cx + i, y, cz + 4);
                        dot(p, w, cx - 4, y, cz + i); dot(p, w, cx + 4, y, cz + i);
                    }
                }
            }
            if (plans.contains("tobin") && mine.contains("friend_tobin")) {
                for (int y = by + 1; y <= by + h; y += 2)
                    for (int sx : new int[]{-4, 4}) for (int sz : new int[]{-4, 4}) dot(p, w, cx + sx, y, cz + sz);
            }
            if (plans.contains("juno") && mine.contains("friend_juno")) {
                for (int i = 0; i < panes(); i++) {
                    double a = 2 * Math.PI * i / panes();
                    dot(p, w, cx + Math.cos(a) * 3.5, by + h, cz + Math.sin(a) * 3.5);
                }
            }
            if (plans.contains("k") && mine.contains("friend_k")) {
                for (int i = 1; i <= 3; i++) p.spawnParticle(Particle.SOUL_FIRE_FLAME, new Location(w, cx, by + h + i, cz), 1, 0, 0, 0, 0);
                for (int i = 0; i < ring(); i++) {
                    double a = 2 * Math.PI * i / ring();
                    p.spawnParticle(Particle.SOUL_FIRE_FLAME, new Location(w, cx + Math.cos(a) * 1.5, by + h + 1, cz + Math.sin(a) * 1.5), 1, 0, 0, 0, 0);
                }
            }
        }
    }

    private static boolean isGlass(Material t) {
        String n = t.name();
        return n.endsWith("GLASS") || n.endsWith("GLASS_PANE");
    }

    private static boolean isBlue(Material t) {
        String n = t.name();
        return n.contains("BLUE") && !n.contains("LIGHT_BLUE") && (n.endsWith("GLASS") || n.endsWith("GLASS_PANE")
                || n.endsWith("CONCRETE") || n.endsWith("WOOL") || n.endsWith("ICE") || n.endsWith("TERRACOTTA") || n.endsWith("CANDLE"));
    }

    /** What the tower is still missing (empty means it passes). Never reveals the secret numbers. */
    List<String> scanLighthouse(World w, VeyloraStructures.Built lh) {
        List<String> missing = new ArrayList<>();
        int cx = lh.x(), cz = lh.z(), by = lh.y(), r = 12;
        for (int dx : new int[]{-r, r}) for (int dz : new int[]{-r, r})
            if (!w.isChunkLoaded((cx + dx) >> 4, (cz + dz) >> 4)) { missing.add("the area is not loaded"); return missing; }

        int topY = by;
        for (int y = by + 1; y <= by + 44; y++) {
            int cnt = 0;
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++)
                if (BRICKS.contains(w.getBlockAt(cx + dx, y, cz + dz).getType())) cnt++;
            if (cnt >= 16) topY = y;
        }
        int height = topY - by, need = height();
        if (height < need - 2) missing.add("the tower is not tall enough yet");
        else if (height > need + 6) missing.add("the tower is taller than the plans");

        int minX = 99, maxX = -99, minZ = 99, maxZ = -99;
        for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++)
            if (BRICKS.contains(w.getBlockAt(cx + dx, by + 1, cz + dz).getType())) {
                minX = Math.min(minX, dx); maxX = Math.max(maxX, dx); minZ = Math.min(minZ, dz); maxZ = Math.max(maxZ, dz);
            }
        if (maxX - minX + 1 < 7 || maxZ - minZ + 1 < 7) missing.add("a wide stone-brick base");

        boolean door = false;
        for (int dx = -6; dx <= 6 && !door; dx++) for (int dz = -6; dz <= 6 && !door; dz++)
            for (int y = by + 1; y <= by + 2; y++) if (Tag.DOORS.isTagged(w.getBlockAt(cx + dx, y, cz + dz).getType())) door = true;
        if (!door) missing.add("a door");

        int glass = 0;
        for (int y = Math.max(by + 1, topY - 4); y <= topY + 4; y++)
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++)
                if (isGlass(w.getBlockAt(cx + dx, y, cz + dz).getType())) glass++;
        if (glass < panes()) missing.add("a ring of glass in the lamp room");

        int[] lantern = null;
        for (int y = Math.max(by + 1, topY - 1); y <= topY + 8 && lantern == null; y++)
            for (int dx = -2; dx <= 2 && lantern == null; dx++) for (int dz = -2; dz <= 2; dz++)
                if (w.getBlockAt(cx + dx, y, cz + dz).getType() == Material.SOUL_LANTERN) { lantern = new int[]{cx + dx, y, cz + dz}; break; }
        if (lantern == null) missing.add("a soul lantern at the very top, in the center");
        else {
            int blue = 0;
            for (int dx = -3; dx <= 3; dx++) for (int dy = -2; dy <= 2; dy++) for (int dz = -3; dz <= 3; dz++)
                if (isBlue(w.getBlockAt(lantern[0] + dx, lantern[1] + dy, lantern[2] + dz).getType())) blue++;
            if (blue < ring()) missing.add("a ring of blue around the lantern");
        }
        return missing;
    }

    private void lighthouseTick() {
        if (!m.isStarted() || chapter != 7 || lighthouseDone) return;
        VeyloraStructures.Built lh = m.sites.get("lighthouse");
        World w = m.world();
        if (lh == null || w == null) return;
        boolean near = false;
        for (Player p : w.getPlayers())
            if (Math.hypot(p.getLocation().getX() - lh.x(), p.getLocation().getZ() - lh.z()) <= 64) near = true;
        if (!near) return;
        List<String> missing = scanLighthouse(w, lh);
        long now = System.currentTimeMillis();
        if (missing.isEmpty()) {
            int online = m.peopleIn(w).size();
            if (online >= 3 && serverTrust >= 40) {
                lighthouseDone = true;
                m.log("STORY", "The lighthouse passed the shape check.");
                m.discord.send(m.fill(m.text("discord.lighthouse", "🏮 **The lighthouse is lit.** Somebody finished what the group started.")));
                checkGates();
                m.save();
            } else if (now - lastMissingHint > 30 * 60_000L) {
                lastMissingHint = now;
                String why = (online < 3 ? "it takes at least three of you here together" : "")
                        + (online < 3 && serverTrust < 40 ? ", and " : "")
                        + (serverTrust < 40 ? "she does not trust the server enough yet (be honest with her)" : "");
                m.discord.send(m.text("discord.lighthouse-wait", "🏮 The tower stands complete, but {why}.").replace("{why}", why));
            }
        } else if (now - lastMissingHint > 6 * 3_600_000L) {
            lastMissingHint = now;
            m.discord.send(m.text("discord.lighthouse-missing", "🏗️ The tower is not finished yet. Still missing: {missing}.")
                    .replace("{missing}", String.join(", ", missing)));
        }
    }

    // ───────────────────────── hints, the vote, the farm ─────────────────────────

    private void slowTick() {
        if (!m.isStarted() || !ending.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (chapter == 8 && voteEndsAt > 0 && now >= voteEndsAt) { endVote(); return; }
        long stuck = plugin.getConfig().getLong("veylora.hints.stuck-hours", 24) * 3_600_000L;
        if (stuck > 0 && now - Math.max(chapterAt, lastHint) >= stuck) {
            lastHint = now;
            m.discord.send(m.fill(m.text("discord.stuck." + chapter, "*Still stuck? Chapter " + chapter + " is waiting.*")));
            m.save();
        }
    }

    private void farmTick() {
        if (!m.isStarted() || ending.equals("REST")) return;
        World w = m.world();
        VeyloraWorld.Point farm = pointNamed("farm");
        if (w != null && farm != null) VeyloraWorld.regrowFarm(w, farm);
    }

    void endVote() {
        int stay = 0, rest = 0;
        for (String v : votes.values()) if ("REST".equals(v)) rest++; else stay++;
        if (stay + rest == 0) {
            voteEndsAt = System.currentTimeMillis() + 24 * 3_600_000L;
            m.discord.send(m.text("discord.vote-empty", "🕯️ Nobody has chosen yet. The vote stays open for another day."));
            m.save();
            return;
        }
        playEnding(rest > stay ? "REST" : "STAY");
    }

    // ───────────────────────── the endings ─────────────────────────

    void playEnding(String res) {
        ending = res;
        m.log("STORY", "Ending: " + res);
        m.discord.send(m.text(res.equals("STAY") ? "discord.stay" : "discord.rest",
                res.equals("STAY") ? "🕯️ The lanterns are bright blue tonight. She is not alone anymore."
                        : "🕯️ The session closed. The beam went all the way home."));
        World w = m.world();
        if (w != null) scene(w, res);
        if (res.equals("STAY")) { m.senses.loneliness = 5; m.senses.jealousy = 0; }
        m.save();
        if (res.equals("REST")) Bukkit.getScheduler().runTaskLater(plugin, m::restWorld, 20L * 40);
    }

    private void melody(Player p) {
        float[] notes = {0.8f, 1.0f, 1.2f, 1.0f, 1.5f, 1.2f, 1.0f, 1.2f, 1.5f, 2.0f};
        for (int i = 0; i < notes.length; i++) {
            final float pitch = notes[i];
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!p.isOnline()) return;
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_HARP, 0.7f, pitch);
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 0.4f, pitch);
            }, i * 6L);
        }
    }

    private void scene(World w, String res) {
        // every old house lights up and its door opens
        for (VeyloraWorld.Point pt : allPoints()) {
            if (!HOUSES.contains(pt.name())) continue;
            Block lo = w.getBlockAt(pt.x(), pt.y() + 1, pt.z() + 3);
            Block hi = lo.getRelative(0, 1, 0);
            if (lo.getBlockData() instanceof Door dl) { dl.setOpen(true); lo.setBlockData(dl, false); }
            if (hi.getBlockData() instanceof Door dh) { dh.setOpen(true); hi.setBlockData(dh, false); }
            BlockData ld = Material.LANTERN.createBlockData();
            if (ld instanceof Lantern lan) lan.setHanging(true);
            Block lb = w.getBlockAt(pt.x(), pt.y() + 3, pt.z());
            if (lb.getType().isAir()) lb.setBlockData(ld, false);
        }
        // festival music for everyone nearby
        VeyloraWorld.Point sq = pointNamed("square");
        if (sq != null) for (Player p : w.getPlayers())
            if (Math.hypot(p.getLocation().getX() - sq.x(), p.getLocation().getZ() - sq.z()) <= 250) melody(p);
        // the shrine's lanterns burn bright blue
        VeyloraStructures.Built sh = m.sites.get("shrine");
        if (sh != null) {
            for (int sx : new int[]{-3, 3}) for (int sz : new int[]{-3, 3})
                w.spawnParticle(Particle.SOUL_FIRE_FLAME, new Location(w, sh.x() + sx + 0.5, sh.y() + 3, sh.z() + sz + 0.5), 60, 0.3, 0.8, 0.3, 0.02);
            Block b = w.getBlockAt(sh.x() + 1, sh.y() + 1, sh.z() + 1);          // the ending book appears
            BlockData d = Material.LECTERN.createBlockData();
            if (d instanceof Directional dir) dir.setFacing(BlockFace.WEST);
            b.setBlockData(d, false);
            if (b.getState() instanceof Lectern l) l.getInventory().setItem(0, m.bookFor(res.equals("STAY") ? "ending_stay" : "ending_rest"));
        }
        // a figure at the top of the lighthouse, then a beam of light
        VeyloraStructures.Built lh = m.sites.get("lighthouse");
        if (lh != null) {
            final Location top = new Location(w, lh.x() + 0.5, lh.y() + height() + 1, lh.z() + 0.5);
            List<Player> viewers = new ArrayList<>();
            for (Player p : w.getPlayers())
                if (Math.hypot(p.getLocation().getX() - lh.x(), p.getLocation().getZ() - lh.z()) <= 300) viewers.add(p);
            FigureHandle figure = null;
            if (!viewers.isEmpty() && CitizensFigure.available()) {
                ConfigurationSection fc = plugin.getConfig().getConfigurationSection("events.figure");
                figure = CitizensFigure.create(plugin, viewers.get(0), top, fc == null ? new YamlConfiguration() : fc, null, false, false);
                if (figure != null) for (int i = 1; i < viewers.size(); i++) figure.allow(viewers.get(i));
            }
            final FigureHandle fig = figure;
            new BukkitRunnable() {
                int t = 0;
                @Override public void run() {
                    t += 5;
                    w.spawnParticle(Particle.END_ROD, top.clone().add(0, 1, 0), 12, 0.2, 3, 0.2, 0.01);
                    if (t >= 160) { if (fig != null) fig.remove(); cancel(); }
                }
            }.runTaskTimer(plugin, 40L, 5L);
        }
    }

    // ───────────────────────── Full House ─────────────────────────

    /** Three or more friends together at the old square at night: she is happy and the haunting pauses for them. */
    Set<UUID> fullHouse(List<Player> people, boolean night) {
        Set<UUID> out = new HashSet<>();
        if (!plugin.getConfig().getBoolean("veylora.full-house.enabled", true) || !night || !ending.isEmpty()) return out;
        VeyloraWorld.Point sq = pointNamed("square");
        if (sq == null) return out;
        List<Player> near = new ArrayList<>();
        for (Player p : people)
            if (p.getWorld().getName().equals(sq.world())
                    && Math.hypot(p.getLocation().getX() - sq.x(), p.getLocation().getZ() - sq.z()) <= 30) near.add(p);
        if (near.size() < 3) return out;
        for (Player p : near) out.add(p.getUniqueId());
        long now = System.currentTimeMillis();
        if (now - lastFestival > 90_000L) {
            lastFestival = now;
            for (Player p : near) melody(p);
        }
        return out;
    }

    // ───────────────────────── journal ─────────────────────────

    ItemStack journal(Player p) {
        Set<String> mine = found.getOrDefault(p.getUniqueId(), Set.of());
        List<String> pages = new ArrayList<>();
        pages.add("Journal of " + p.getName() + "\n\nThe story is at chapter " + chapter + " of 8.\n\nYou have found " + mine.size() + " things.");
        for (String id : mine) {
            String line = m.lore.getString("clues." + id + ".journal", "");
            if (line.isEmpty()) continue;
            pages.add(m.clueTitle(id) + "\n\n" + line);
            if (pages.size() >= 40) break;
        }
        return VeyloraStructures.book("Journal", p.getName(), pages);
    }

    // ───────────────────────── staff ─────────────────────────

    void setChapter(int n) {
        chapter = Math.max(1, Math.min(8, n));
        chapterAt = System.currentTimeMillis();
        lastHint = 0;
        if (chapter == 8 && voteEndsAt == 0)
            voteEndsAt = chapterAt + plugin.getConfig().getLong("veylora.vote.hours", 48) * 3_600_000L;
        m.save();
    }

    // ───────────────────────── saving ─────────────────────────

    void save(YamlConfiguration y) {
        y.set("story.chapter", chapter);
        y.set("story.chapterAt", chapterAt);
        y.set("story.lastHint", lastHint);
        y.set("story.communionCabin", communionCabin);
        y.set("story.vaultBuilt", vaultBuilt);
        y.set("story.vaultOpen", vaultOpen);
        y.set("story.lighthouseDone", lighthouseDone);
        y.set("story.offered", offered);
        y.set("story.loreVersion", loreVersion);
        y.set("story.serverTrust", Math.round(serverTrust * 10) / 10.0);
        y.set("story.ending", ending);
        y.set("story.voteEndsAt", voteEndsAt);
        y.set("story.plans", new ArrayList<>(plans));
        List<String> v = new ArrayList<>();
        for (var e : votes.entrySet()) v.add(e.getKey() + "|" + e.getValue());
        y.set("story.votes", v);
        List<String> f = new ArrayList<>();
        for (var e : found.entrySet()) f.add(e.getKey() + "|" + String.join(",", e.getValue()));
        y.set("story.found", f);
        List<String> t = new ArrayList<>();
        for (var e : trust.entrySet()) t.add(e.getKey() + "|" + e.getValue());
        y.set("story.trust", t);
        List<String> pts = new ArrayList<>();
        for (VeyloraWorld.Point p : points) pts.add(p.name() + "|" + p.world() + "|" + p.x() + "|" + p.y() + "|" + p.z() + "|" + p.radius());
        y.set("story.points", pts);
    }

    void load(YamlConfiguration y) {
        chapter = Math.max(1, Math.min(8, y.getInt("story.chapter", 1)));
        chapterAt = y.getLong("story.chapterAt", System.currentTimeMillis());
        lastHint = y.getLong("story.lastHint", 0);
        communionCabin = y.getBoolean("story.communionCabin", false);
        vaultBuilt = y.getBoolean("story.vaultBuilt", false);
        vaultOpen = y.getBoolean("story.vaultOpen", false);
        lighthouseDone = y.getBoolean("story.lighthouseDone", false);
        offered = y.getInt("story.offered", 0);
        loreVersion = y.getInt("story.loreVersion", 0);
        serverTrust = y.getDouble("story.serverTrust", 0);
        ending = y.getString("story.ending", "");
        voteEndsAt = y.getLong("story.voteEndsAt", 0);
        plans.addAll(y.getStringList("story.plans"));
        for (String s : y.getStringList("story.votes")) {
            String[] f = s.split("\\|");
            if (f.length == 2) try { votes.put(UUID.fromString(f[0]), f[1]); } catch (IllegalArgumentException ignored) { }
        }
        for (String s : y.getStringList("story.found")) {
            String[] f = s.split("\\|", -1);
            if (f.length == 2) try {
                Set<String> set = new LinkedHashSet<>();
                for (String id : f[1].split(",")) if (!id.isEmpty()) set.add(id);
                found.put(UUID.fromString(f[0]), set);
            } catch (IllegalArgumentException ignored) { }
        }
        for (String s : y.getStringList("story.trust")) {
            String[] f = s.split("\\|");
            if (f.length == 2) try { trust.put(UUID.fromString(f[0]), Integer.parseInt(f[1])); } catch (IllegalArgumentException ignored) { }
        }
        for (String s : y.getStringList("story.points")) {
            String[] f = s.split("\\|");
            if (f.length == 6) try {
                points.add(new VeyloraWorld.Point(f[0], f[1], Integer.parseInt(f[2]), Integer.parseInt(f[3]),
                        Integer.parseInt(f[4]), Integer.parseInt(f[5])));
            } catch (NumberFormatException ignored) { }
        }
    }
}
