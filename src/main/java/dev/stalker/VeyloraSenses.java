package dev.stalker;

import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;

import java.util.*;

/**
 * What Veylora can actually perceive. Everything here is measured from the real server, never invented:
 * what players are doing, who is near whom, who came near her places, what really happened lately,
 * and the feelings that follow from it (loneliness, jealousy). The AI is only ever allowed to talk about these facts.
 */
final class VeyloraSenses implements Listener {

    /** Something that really happened. "real" keeps names for the log, "masked" is what the AI sees. */
    record Event(long at, String kind, String real, String masked) { }

    private final StalkerPlugin plugin;
    boolean active = false;

    // ---- remembered (saved in veylora.yml) ----
    double loneliness = 40, jealousy = 0;
    final Map<String, Double> watched = new LinkedHashMap<>();   // real name -> seconds she has watched them
    final Map<String, Long> visitAt = new HashMap<>();           // place -> last time anyone came near
    final Map<String, String> visitBy = new HashMap<>();         // place -> who
    final Deque<String> notebook = new ArrayDeque<>();           // her own records (names already masked if hidden)
    final Map<String, Integer> anon = new LinkedHashMap<>();     // real name -> number, used when names are hidden

    // ---- runtime ----
    final Deque<Event> events = new ArrayDeque<>();
    private final Map<UUID, Long> joinedAt = new HashMap<>();
    private final Map<UUID, int[]> work = new HashMap<>();       // {broken, placed} since the last thought
    private final Map<String, Long> lastNote = new HashMap<>();
    private final Set<UUID> inRange = new HashSet<>();

    VeyloraSenses(StalkerPlugin plugin) { this.plugin = plugin; }

    // ───────────────────────── names ─────────────────────────

    boolean names() { return plugin.getConfig().getBoolean("veylora.ai.send-player-names", true); }
    private boolean activityShared() { return plugin.getConfig().getBoolean("veylora.ai.share-activity", true); }

    /** The name the AI sees. Stable "Person1", "Person2"... when real names are hidden. */
    String lbl(String real) {
        if (names()) return real;
        Integer n = anon.get(real);
        if (n == null) { n = anon.size() + 1; anon.put(real, n); }
        return "Person" + n;
    }

    private boolean untouchable(Player p) {
        String perm = plugin.getConfig().getString("immune-permission", "stalker.immune");
        return perm != null && !perm.isEmpty() && p.hasPermission(perm);
    }

    // ───────────────────────── events ─────────────────────────

    void addEvent(String kind, String real, String masked) {
        long now = System.currentTimeMillis();
        events.addLast(new Event(now, kind, real, masked));
        while (events.size() > 40 || (!events.isEmpty() && events.peekFirst().at() < now - 3 * 3_600_000L)) events.pollFirst();
    }

    boolean recent(String kind, long withinMs) {
        long now = System.currentTimeMillis();
        for (Event e : events) if (e.kind().equals(kind) && now - e.at() <= withinMs) return true;
        return false;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        joinedAt.put(p.getUniqueId(), System.currentTimeMillis());
        if (active && !untouchable(p)) addEvent("join", p.getName() + " joined the server.", lbl(p.getName()) + " joined the server.");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        joinedAt.remove(p.getUniqueId());
        inRange.remove(p.getUniqueId());
        work.remove(p.getUniqueId());
        if (active && !untouchable(p)) addEvent("quit", p.getName() + " left the server.", lbl(p.getName()) + " left the server.");
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        if (!active || untouchable(p)) return;
        EntityDamageEvent last = p.getLastDamageCause();
        String why = last == null ? "" : " (" + last.getCause().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ")";
        addEvent("death", p.getName() + " died" + why + ".", lbl(p.getName()) + " died" + why + ".");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (active) work.computeIfAbsent(e.getPlayer().getUniqueId(), k -> new int[2])[0]++;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (active) work.computeIfAbsent(e.getPlayer().getUniqueId(), k -> new int[2])[1]++;
    }

    /** Called after each thought so the next one counts a fresh window. */
    void resetWork() { work.clear(); }

    void markRange(Player p, boolean inside, double dist) {
        UUID id = p.getUniqueId();
        boolean was = inRange.contains(id);
        long d = Math.round(dist / 10.0) * 10;
        if (inside && !was) {
            inRange.add(id);
            addEvent("range", p.getName() + " came within " + d + " blocks of her.", lbl(p.getName()) + " came within " + d + " blocks of you.");
        } else if (!inside && was) {
            inRange.remove(id);
            addEvent("range", p.getName() + " moved away from her.", lbl(p.getName()) + " moved out of your reach.");
        }
    }

    /** Records anyone who walks within 40 blocks of one of her places. */
    void checkVisits(World w, Collection<VeyloraStructures.Built> sites, Collection<Player> people) {
        long now = System.currentTimeMillis();
        for (VeyloraStructures.Built b : sites) {
            for (Player p : people) {
                if (p.getWorld() != w) continue;
                if (Math.hypot(p.getLocation().getX() - b.x(), p.getLocation().getZ() - b.z()) > 40) continue;
                Long last = visitAt.get(b.name());
                boolean fresh = last == null || now - last > 20 * 60_000L || !p.getName().equals(visitBy.get(b.name()));
                visitAt.put(b.name(), now);
                visitBy.put(b.name(), p.getName());
                if (fresh) addEvent("visit", p.getName() + " came near " + pretty(b.name()) + ".",
                        lbl(p.getName()) + " came near " + pretty(b.name()) + ".");
            }
        }
    }

    // ───────────────────────── feelings ─────────────────────────

    /** Feelings follow facts: company soothes her, seeing people together without her makes her jealous. */
    void feel(double hx, double hz, Collection<Player> people, long seconds) {
        double k = seconds / 30.0;
        double near = Double.MAX_VALUE;
        for (Player p : people) {
            double d = Math.hypot(p.getLocation().getX() - hx, p.getLocation().getZ() - hz);
            near = Math.min(near, d);
            if (d < 200) watched.merge(p.getName(), (double) seconds, Double::sum);
        }
        loneliness = near < 150 ? Math.max(0, loneliness - 1.5 * k) : Math.min(100, loneliness + 0.6 * k);

        boolean saw = false;
        double weight = 1;
        List<Player> list = new ArrayList<>(people);
        Memory mem = plugin.memory();
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                Player a = list.get(i), b = list.get(j);
                if (a.getWorld() != b.getWorld()) continue;
                if (a.getLocation().distance(b.getLocation()) > 32) continue;
                if (Math.hypot(a.getLocation().getX() - hx, a.getLocation().getZ() - hz) > 200) continue;
                saw = true;
                if (bond(mem, a, b) >= 3600) weight = 2;
            }
        }
        jealousy = saw ? Math.min(100, jealousy + 2.0 * weight * k) : Math.max(0, jealousy - 0.8 * k);
    }

    static double bond(Memory mem, Player a, Player b) {
        if (mem == null) return 0;
        Map<UUID, Double> m = mem.bond.get(a.getUniqueId());
        Double v = m == null ? null : m.get(b.getUniqueId());
        return v == null ? 0 : v;
    }

    static String pretty(String site) {
        return switch (site) {
            case "cabin" -> "your cabin";
            case "shrine" -> "the shrine";
            case "crypt" -> "your crypt";
            case "settlement" -> "the old settlement";
            case "oldcabin" -> "the friends' cabin";
            case "lighthouse" -> "the unfinished lighthouse";
            default -> "the " + site;
        };
    }

    static String level(double v) { return v < 25 ? "low" : v < 55 ? "moderate" : v < 80 ? "high" : "overwhelming"; }

    String feelings() {
        StringBuilder sb = new StringBuilder("Your feelings right now: loneliness " + level(loneliness)
                + ", jealousy " + level(jealousy) + ".");
        if (jealousy >= 55) sb.append(" You watched people walk together while you stood apart, and you want to step closer and join them.");
        if (loneliness >= 70) sb.append(" You ache for company.");
        return sb.toString();
    }

    List<String> tags() {
        List<String> t = new ArrayList<>();
        if (loneliness >= 55) t.add("lonely");
        if (jealousy >= 55) t.add("jealous");
        return t;
    }

    // ───────────────────────── describing people and places ─────────────────────────

    static String compass(double dx, double dz) {
        double ang = Math.toDegrees(Math.atan2(dx, -dz));
        if (ang < 0) ang += 360;
        String[] n = {"north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west"};
        return n[(int) Math.round(ang / 45.0) % 8];
    }

    static String duration(double seconds) {
        long m = Math.round(seconds / 60.0);
        if (m < 60) return m + " min";
        return (m / 60) + " h " + (m % 60) + " min";
    }

    String biomeName(World w, double x, double z) {
        try {
            int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
            if (!w.isChunkLoaded(bx >> 4, bz >> 4)) return "a place nobody has been to in a while";
            int by = w.getHighestBlockYAt(bx, bz);
            NamespacedKey k = w.getBiome(bx, by, bz).getKey();
            return k.getKey().replace('_', ' ');
        } catch (Throwable t) {
            return "somewhere unknown";
        }
    }

    private String held(Player p) {
        ItemStack it = p.getInventory().getItemInMainHand();
        return it.getType().isAir() ? "nothing" : it.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private String activity(Player p, World w, int[] wk) {
        List<String> bits = new ArrayList<>();
        if (p.isGliding()) bits.add("flying with an elytra");
        else if (p.isSwimming()) bits.add("swimming");
        else if (p.isInsideVehicle() && p.getVehicle() != null)
            bits.add("riding a " + p.getVehicle().getType().name().toLowerCase(Locale.ROOT).replace('_', ' '));
        else if (p.isSprinting()) bits.add("running");
        else if (p.isSneaking()) bits.add("sneaking");
        else bits.add("walking or standing");
        Location l = p.getLocation();
        if (l.getY() < w.getHighestBlockYAt(l) - 6) bits.add("underground");
        if (wk[0] >= 40) bits.add("mining or digging");
        else if (wk[1] >= 20) bits.add("building");
        if (l.getBlock().getLightLevel() <= 4) bits.add("in the dark");
        if (p.getHealth() <= 6) bits.add("badly hurt");
        return String.join(", ", bits);
    }

    private List<String> companions(Player p, World w) {
        List<String> with = new ArrayList<>();
        for (Player o : w.getPlayers()) {
            if (o == p || untouchable(o)) continue;
            if (o.getLocation().distance(p.getLocation()) <= 32) with.add(lbl(o.getName()));
        }
        return with;
    }

    /** One line about a player, from real measurements. */
    String person(Player p, World w, double hx, double hz, long windowMin, double perception) {
        Location l = p.getLocation();
        double dx = l.getX() - hx, dz = l.getZ() - hz, d = Math.hypot(dx, dz);
        StringBuilder sb = new StringBuilder();
        sb.append(Math.round(d / 10.0) * 10).append(" blocks away, to the ").append(compass(dx, dz)).append(".");
        if (d > perception) return sb.append(" Too far for you to see what they are doing.").toString();
        if (activityShared()) {
            int[] wk = work.getOrDefault(p.getUniqueId(), new int[2]);
            sb.append(" Right now: ").append(activity(p, w, wk)).append(", holding ").append(held(p)).append(".");
            sb.append(" In the last ").append(windowMin).append(" minutes they broke ").append(wk[0])
                    .append(" blocks and placed ").append(wk[1]).append(".");
        }
        sb.append(" Biome: ").append(biomeName(w, l.getX(), l.getZ())).append(".");
        List<String> with = companions(p, w);
        sb.append(with.isEmpty() ? " Nobody is with them." : " With them: " + String.join(", ", with) + ".");
        Long j = joinedAt.get(p.getUniqueId());
        if (j != null) sb.append(" Online for ").append(Math.max(1, (System.currentTimeMillis() - j) / 60000L)).append(" minutes.");
        double ws = watched.getOrDefault(p.getName(), 0.0);
        if (ws >= 60) sb.append(" You have watched them for ").append(duration(ws)).append(" in total.");
        return sb.toString();
    }

    /** Short version for her notebook. */
    String brief(Player p, World w) {
        int[] wk = work.getOrDefault(p.getUniqueId(), new int[2]);
        List<String> with = companions(p, w);
        return activity(p, w, wk) + ", " + (with.isEmpty() ? "alone" : "with " + String.join(", ", with));
    }

    // ───────────────────────── her notebook ─────────────────────────

    void note(String text, long day) {
        notebook.addLast("Day " + day + ": " + text);
        while (notebook.size() > 30) notebook.pollFirst();
    }

    /** Notes about the same person are at most one per 30 minutes. */
    boolean noteDue(String real) {
        long now = System.currentTimeMillis();
        Long last = lastNote.get(real);
        if (last != null && now - last < 30 * 60_000L) return false;
        lastNote.put(real, now);
        return true;
    }

    // ───────────────────────── saving ─────────────────────────

    void save(YamlConfiguration y) {
        y.set("feelings.loneliness", Math.round(loneliness * 10) / 10.0);
        y.set("feelings.jealousy", Math.round(jealousy * 10) / 10.0);
        List<Map.Entry<String, Double>> top = new ArrayList<>(watched.entrySet());
        top.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        List<String> w = new ArrayList<>();
        for (int i = 0; i < Math.min(20, top.size()); i++) w.add(top.get(i).getKey() + "|" + Math.round(top.get(i).getValue()));
        y.set("watched", w);
        List<String> v = new ArrayList<>();
        for (var e : visitAt.entrySet()) v.add(e.getKey() + "|" + e.getValue() + "|" + visitBy.getOrDefault(e.getKey(), ""));
        y.set("visits", v);
        y.set("notebook", new ArrayList<>(notebook));
        List<String> a = new ArrayList<>();
        for (var e : anon.entrySet()) a.add(e.getKey() + "|" + e.getValue());
        y.set("anon", a);
    }

    void load(YamlConfiguration y) {
        loneliness = y.getDouble("feelings.loneliness", 40);
        jealousy = y.getDouble("feelings.jealousy", 0);
        for (String s : y.getStringList("watched")) {
            String[] f = s.split("\\|");
            if (f.length == 2) try { watched.put(f[0], Double.parseDouble(f[1])); } catch (NumberFormatException ignored) { }
        }
        for (String s : y.getStringList("visits")) {
            String[] f = s.split("\\|", -1);
            if (f.length >= 2) try {
                visitAt.put(f[0], Long.parseLong(f[1]));
                if (f.length > 2) visitBy.put(f[0], f[2]);
            } catch (NumberFormatException ignored) { }
        }
        notebook.addAll(y.getStringList("notebook"));
        for (String s : y.getStringList("anon")) {
            String[] f = s.split("\\|");
            if (f.length == 2) try { anon.put(f[0], Integer.parseInt(f[1])); } catch (NumberFormatException ignored) { }
        }
    }
}
