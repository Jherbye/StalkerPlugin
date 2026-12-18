package dev.stalker;

import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tameable;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.util.*;

/**
 * "The Borrowed Mob": a distant mob (a villager by default) freezes, turns to face the haunted
 * player, and two white eyes light up in its head. Only that player sees the eyes (particles).
 * If they stare at it or get close, the eyes vanish and the mob goes back to normal.
 *
 * The mob is frozen for everyone for a few seconds (the server can't freeze a mob for one player).
 * A marker is stored on the mob so it is always released, even after a crash or restart.
 */
final class BorrowedMob {

    static String lastFail = "";

    private static NamespacedKey key;
    private static final Map<UUID, LivingEntity> hosted = new HashMap<>();

    private BorrowedMob() { }

    static void init(StalkerPlugin plugin) {
        key = new NamespacedKey(plugin, "frozen");
    }

    /** Starts the event. Returns the borrowed mob, or null (reason in lastFail). */
    static LivingEntity start(StalkerPlugin plugin, Player viewer, ConfigurationSection c, Random rng, Runnable onEnd) {
        if (key == null) init(plugin);
        double min = c.getDouble("distance.min", 12), max = c.getDouble("distance.max", 40);
        if (max < min) { double t = min; min = max; max = t; }
        boolean named = c.getBoolean("skip-named-mobs", true);
        boolean los = c.getBoolean("require-line-of-sight", true);
        boolean mute = c.getBoolean("mute-mob", true);

        Set<String> types = new HashSet<>();
        for (String s : c.getStringList("mobs")) types.add(s.trim().toUpperCase(Locale.ROOT));
        if (types.isEmpty()) types.add("VILLAGER");

        Location vl = viewer.getLocation();
        List<LivingEntity> cand = new ArrayList<>();
        for (Entity e : viewer.getWorld().getNearbyEntities(vl, max, max, max)) {
            if (!(e instanceof LivingEntity) || e instanceof Player) continue;
            LivingEntity le = (LivingEntity) e;
            if (!types.contains(le.getType().name())) continue;
            double d = le.getLocation().distance(vl);
            if (d < min || d > max) continue;
            if (hosted.containsKey(le.getUniqueId())) continue;
            if (le.isDead() || !le.hasAI() || le.isInWater() || !le.isOnGround()) continue;
            if (named && le.customName() != null) continue;                     // never touch named/pet mobs
            if (le instanceof Tameable && ((Tameable) le).isTamed()) continue;
            if (le.isLeashed() || le.isInsideVehicle() || !le.getPassengers().isEmpty()) continue;
            if (los && !viewer.hasLineOfSight(le)) continue;
            cand.add(le);
        }
        if (cand.isEmpty()) {
            lastFail = "no " + String.join("/", types).toLowerCase(Locale.ROOT) + " within " + Math.round(min) + "-"
                    + Math.round(max) + " blocks" + (los ? " in clear line of sight" : "");
            return null;
        }
        LivingEntity m = cand.get(rng.nextInt(cand.size()));

        int maxTicks = c.getInt("max-seconds", 12) * 20;
        int eyesDelay = c.getInt("eyes-delay-ticks", 20);
        double releaseDist = c.getDouble("release-distance", 7.0);
        boolean vanishOnLook = c.getBoolean("vanish-on-look", true);
        double lookCos = Math.cos(Math.toRadians(c.getDouble("look-angle-degrees", 12)));
        int lookNeeded = c.getInt("look-ticks", 40);
        boolean dust = "DUST".equalsIgnoreCase(c.getString("eye-style", "END_ROD"));
        float dustSize = (float) c.getDouble("eye-dust-size", 0.6);

        freeze(m, mute);
        hosted.put(m.getUniqueId(), m);

        new BukkitRunnable() {
            int age = 0, look = 0;
            void end() { release(m); hosted.remove(m.getUniqueId()); onEnd.run(); cancel(); }
            @Override public void run() {
                if (!viewer.isOnline() || !m.isValid() || m.isDead() || viewer.getWorld() != m.getWorld()) { end(); return; }
                age += 2;
                if (age > maxTicks) { end(); return; }
                Location eye = viewer.getEyeLocation();
                Vector to = m.getEyeLocation().toVector().subtract(eye.toVector());
                double d = to.length();
                if (d < releaseDist) { end(); return; }
                if (vanishOnLook && age > eyesDelay) {
                    if (eye.getDirection().dot(to.clone().normalize()) > lookCos) {
                        look += 2;
                        if (look >= lookNeeded) { end(); return; }
                    } else look = 0;
                }
                Location ml = m.getLocation();                       // turn to face the viewer
                ml.setDirection(eye.toVector().subtract(m.getEyeLocation().toVector()));
                m.setRotation(ml.getYaw(), ml.getPitch());
                if (age >= eyesDelay) eyes(viewer, m, dust, dustSize);
            }
        }.runTaskTimer(plugin, 2L, 2L);

        lastFail = "";
        return m;
    }

    /** Two small white lights at the mob's eyes, seen only by the viewer. */
    private static void eyes(Player viewer, LivingEntity m, boolean dust, float size) {
        Location eye = m.getEyeLocation();
        double yaw = Math.toRadians(m.getLocation().getYaw());
        double fx = -Math.sin(yaw), fz = Math.cos(yaw);       // where the face points
        double sx = Math.cos(yaw), sz = Math.sin(yaw);        // sideways
        double forward = m.getWidth() * 0.45, side = m.getWidth() * 0.2;
        Object data = dust ? new Particle.DustOptions(Color.WHITE, size) : null;
        Particle particle = dust ? Particle.DUST : Particle.END_ROD;
        for (int sign = -1; sign <= 1; sign += 2) {
            Location p = eye.clone().add(fx * forward + sx * side * sign, 0.0, fz * forward + sz * side * sign);
            viewer.spawnParticle(particle, p, 1, 0, 0, 0, 0, data);
        }
    }

    private static void freeze(LivingEntity m, boolean mute) {
        m.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) (m.isSilent() ? 1 : 0));
        m.setAI(false);
        if (mute) m.setSilent(true);
    }

    static void release(LivingEntity m) {
        try {
            Byte wasSilent = m.getPersistentDataContainer().get(key, PersistentDataType.BYTE);
            m.setAI(true);
            m.setSilent(wasSilent != null && wasSilent == 1);
            m.getPersistentDataContainer().remove(key);
        } catch (Throwable ignored) { }
    }

    /** Safety net: a mob that was saved while frozen (crash/restart) gets released when it loads. */
    static void restoreIfFrozen(Entity e) {
        if (key == null || !(e instanceof LivingEntity)) return;
        LivingEntity le = (LivingEntity) e;
        if (hosted.containsKey(le.getUniqueId())) return;
        if (le.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) release(le);
    }

    static void releaseAll() {
        for (LivingEntity m : new ArrayList<>(hosted.values())) release(m);
        hosted.clear();
    }
}
