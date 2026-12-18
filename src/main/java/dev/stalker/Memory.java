package dev.stalker;

import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.logging.Logger;

/**
 * What the Stalker has learned: who spends time near whom, what each player
 * looks like (skin + gear), and how they move. Movement is stored as RELATIVE
 * offsets only (never world coordinates), and nothing is ever stored about chat.
 */
final class Memory {

    /** What a player looked like the last time the Stalker saw them. */
    static final class Profile {
        String name = "Unknown";
        String skinValue, skinSignature;
        ItemStack helmet, chest, legs, boots, hand;

        /** True if we can dress an NPC like this player: saved texture, or a normal-looking name to look up. */
        boolean hasSkin(boolean lookupByName) {
            return skinValue != null || (lookupByName && name.matches("[A-Za-z0-9_]{3,16}"));
        }
    }

    private final File file;
    private final Logger log;

    /** bond.get(A).get(B) = seconds A and B spent near each other. */
    final Map<UUID, Map<UUID, Double>> bond = new HashMap<>();
    final Map<UUID, Profile> profiles = new HashMap<>();
    /** Saved (relative) movement clips, kept for players who left. */
    private final Map<UUID, List<double[]>> clips = new HashMap<>();
    /** Live rolling buffer, RAM only: x,y,z,yaw,pitch,worldHash */
    private final Map<UUID, ArrayDeque<double[]>> live = new HashMap<>();
    private long lastDecay = System.currentTimeMillis();

    Memory(File dataFolder, Logger log) {
        this.file = new File(dataFolder, "memory.yml");
        this.log = log;
    }

    // ───────────────────────── learning ─────────────────────────

    void bondAdd(UUID a, UUID b, double seconds) {
        bond.computeIfAbsent(a, k -> new HashMap<>()).merge(b, seconds, Double::sum);
        bond.computeIfAbsent(b, k -> new HashMap<>()).merge(a, seconds, Double::sum);
    }

    /** Called every 2 ticks for each tracked player. */
    void sample(Player p, int maxSamples) {
        Location l = p.getLocation();
        double wh = l.getWorld().getUID().hashCode();
        ArrayDeque<double[]> d = live.computeIfAbsent(p.getUniqueId(), k -> new ArrayDeque<>());
        double[] last = d.peekLast();
        if (last != null) {
            double dx = l.getX() - last[0], dy = l.getY() - last[1], dz = l.getZ() - last[2];
            if (last[5] != wh || dx * dx + dy * dy + dz * dz > 64) d.clear();   // teleport / world change
        }
        d.addLast(new double[]{l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch(), wh});
        while (d.size() > maxSamples) d.pollFirst();
    }

    /** Remember skin + armor. */
    void snapshot(Player p) {
        Profile pr = profiles.computeIfAbsent(p.getUniqueId(), k -> new Profile());
        pr.name = p.getName();
        try {
            for (ProfileProperty pp : p.getPlayerProfile().getProperties()) {
                if (pp.getName().equals("textures")) {
                    pr.skinValue = pp.getValue();
                    pr.skinSignature = pp.getSignature();
                }
            }
        } catch (Throwable ignored) { }
        if (pr.skinValue == null) trySkinsRestorer(pr, p);   // cracked servers: ask SkinsRestorer
        PlayerInventory inv = p.getInventory();
        pr.helmet = clone(inv.getHelmet());
        pr.chest = clone(inv.getChestplate());
        pr.legs = clone(inv.getLeggings());
        pr.boots = clone(inv.getBoots());
        pr.hand = clone(inv.getItemInMainHand());
    }

    /** Best effort: on cracked servers the real skin usually lives in SkinsRestorer. */
    private static void trySkinsRestorer(Profile pr, Player p) {
        try {
            Class<?> prov = Class.forName("net.skinsrestorer.api.SkinsRestorerProvider");
            Object api = prov.getMethod("get").invoke(null);
            Class<?> apiIface = Class.forName("net.skinsrestorer.api.SkinsRestorer");
            Object storage = apiIface.getMethod("getPlayerStorage").invoke(api);
            Class<?> storageIface = Class.forName("net.skinsrestorer.api.storage.PlayerStorage");
            Object opt = storageIface.getMethod("getSkinForPlayer", UUID.class, String.class)
                    .invoke(storage, p.getUniqueId(), p.getName());
            if (opt instanceof Optional<?> o && o.isPresent()) {
                Class<?> propCls = Class.forName("net.skinsrestorer.api.property.SkinProperty");
                Object prop = o.get();
                String value = (String) propCls.getMethod("getValue").invoke(prop);
                String sig = (String) propCls.getMethod("getSignature").invoke(prop);
                if (value != null && !value.isEmpty()) { pr.skinValue = value; pr.skinSignature = sig; }
            }
        } catch (Throwable ignored) { }
    }

    /** Player left: keep their last few seconds of movement. */
    void onQuit(Player p, int clipSamples) {
        snapshot(p);
        ArrayDeque<double[]> d = live.remove(p.getUniqueId());
        if (d != null && d.size() >= 10) {
            List<double[]> all = new ArrayList<>(d);
            clips.put(p.getUniqueId(), relative(all.subList(Math.max(0, all.size() - clipSamples), all.size())));
        }
    }

    /** Relative movement clip for this player (live if online, saved if not), or null. */
    List<double[]> clipFor(UUID id, int samples) {
        ArrayDeque<double[]> d = live.get(id);
        if (d != null && d.size() >= 10) {
            List<double[]> all = new ArrayList<>(d);
            return relative(all.subList(Math.max(0, all.size() - samples), all.size()));
        }
        List<double[]> saved = clips.get(id);
        return saved != null && saved.size() >= 10 ? saved : null;
    }

    private static List<double[]> relative(List<double[]> abs) {
        double x0 = abs.get(0)[0], y0 = abs.get(0)[1], z0 = abs.get(0)[2];
        List<double[]> out = new ArrayList<>(abs.size());
        for (double[] s : abs) out.add(new double[]{s[0] - x0, s[1] - y0, s[2] - z0, s[3], s[4]});
        return out;
    }

    List<Map.Entry<UUID, Double>> top(UUID id, int n) {
        Map<UUID, Double> m = bond.get(id);
        if (m == null) return List.of();
        List<Map.Entry<UUID, Double>> l = new ArrayList<>(m.entrySet());
        l.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        return l.subList(0, Math.min(n, l.size()));
    }

    /** Old friendships fade if people stop playing together. */
    void decayIfDue(double perDayFactor) {
        long now = System.currentTimeMillis();
        double days = (now - lastDecay) / 86_400_000.0;
        if (days < 1.0) return;
        double f = Math.pow(perDayFactor, Math.floor(days));
        for (Map<UUID, Double> m : bond.values()) m.replaceAll((k, v) -> v * f);
        lastDecay = now;
    }

    private static ItemStack clone(ItemStack i) {
        return (i == null || i.getType().isAir()) ? null : i.clone();
    }

    // ───────────────────────── persistence ─────────────────────────

    void save() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("lastDecay", lastDecay);
        for (var a : bond.entrySet())
            for (var b : a.getValue().entrySet())
                y.set("bond." + a.getKey() + "." + b.getKey(), Math.round(b.getValue() * 10) / 10.0);
        for (var e : profiles.entrySet()) {
            String k = "profiles." + e.getKey() + ".";
            Profile p = e.getValue();
            y.set(k + "name", p.name);
            y.set(k + "skinValue", p.skinValue);
            y.set(k + "skinSignature", p.skinSignature);
            y.set(k + "helmet", p.helmet);
            y.set(k + "chest", p.chest);
            y.set(k + "legs", p.legs);
            y.set(k + "boots", p.boots);
            y.set(k + "hand", p.hand);
        }
        for (var e : clips.entrySet()) {
            List<String> rows = new ArrayList<>();
            for (double[] s : e.getValue())
                rows.add(String.format(Locale.ROOT, "%.2f,%.2f,%.2f,%.1f,%.1f", s[0], s[1], s[2], s[3], s[4]));
            y.set("clips." + e.getKey(), rows);
        }
        try { file.getParentFile().mkdirs(); y.save(file); }
        catch (IOException ex) { log.warning("Could not save memory.yml: " + ex.getMessage()); }
    }

    void load() {
        if (!file.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        lastDecay = y.getLong("lastDecay", System.currentTimeMillis());
        ConfigurationSection b = y.getConfigurationSection("bond");
        if (b != null) for (String a : b.getKeys(false)) {
            ConfigurationSection sub = b.getConfigurationSection(a);
            if (sub == null) continue;
            for (String o : sub.getKeys(false)) {
                try { bond.computeIfAbsent(UUID.fromString(a), k -> new HashMap<>()).put(UUID.fromString(o), sub.getDouble(o)); }
                catch (IllegalArgumentException ignored) { }
            }
        }
        ConfigurationSection pf = y.getConfigurationSection("profiles");
        if (pf != null) for (String id : pf.getKeys(false)) {
            try {
                ConfigurationSection s = pf.getConfigurationSection(id);
                if (s == null) continue;
                Profile p = new Profile();
                p.name = s.getString("name", "Unknown");
                p.skinValue = s.getString("skinValue");
                p.skinSignature = s.getString("skinSignature");
                p.helmet = s.getItemStack("helmet");
                p.chest = s.getItemStack("chest");
                p.legs = s.getItemStack("legs");
                p.boots = s.getItemStack("boots");
                p.hand = s.getItemStack("hand");
                profiles.put(UUID.fromString(id), p);
            } catch (IllegalArgumentException ignored) { }
        }
        ConfigurationSection cl = y.getConfigurationSection("clips");
        if (cl != null) for (String id : cl.getKeys(false)) {
            try {
                List<double[]> rows = new ArrayList<>();
                for (String r : cl.getStringList(id)) {
                    String[] f = r.split(",");
                    rows.add(new double[]{Double.parseDouble(f[0]), Double.parseDouble(f[1]), Double.parseDouble(f[2]),
                            Double.parseDouble(f[3]), Double.parseDouble(f[4])});
                }
                clips.put(UUID.fromString(id), rows);
            } catch (RuntimeException ignored) { }
        }
    }
}
