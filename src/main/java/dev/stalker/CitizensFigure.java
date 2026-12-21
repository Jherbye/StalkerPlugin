package dev.stalker;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;

import java.lang.reflect.Method;

/**
 * Figure made from a Citizens player-NPC. Works for Java AND Bedrock (Geyser)
 * players. Uses reflection so Stalker builds without the Citizens jar, and an
 * anonymous (in-memory) registry so nothing is ever saved to Citizens' npcs.yml.
 * Only the haunted player is allowed to see the NPC (PlayerFilter allowlist).
 */
final class CitizensFigure implements FigureHandle {

    /** Last reason Citizens could not be used (shown by /stalker test). */
    static String lastError = "";

    private static Object registry;
    private static ClassLoader cl;

    private final Object npc;
    private Object filterObj;
    private Class<?> filterCls;
    private final Class<?> npcClass;

    private CitizensFigure(Object npc, Class<?> npcClass) {
        this.npc = npc;
        this.npcClass = npcClass;
    }

    static boolean available() {
        Plugin c = Bukkit.getPluginManager().getPlugin("Citizens");
        return c != null && c.isEnabled();
    }

    static String unavailableReason() {
        Plugin c = Bukkit.getPluginManager().getPlugin("Citizens");
        if (c == null) return "Citizens is not installed";
        if (!c.isEnabled()) return "Citizens is installed but NOT enabled (it failed to start; check the startup console for its error)";
        return "";
    }

    private static synchronized Object registry(Plugin citizens) throws Exception {
        if (registry == null) {
            cl = citizens.getClass().getClassLoader();
            Class<?> api = Class.forName("net.citizensnpcs.api.CitizensAPI", true, cl);
            Class<?> storeIface = Class.forName("net.citizensnpcs.api.npc.NPCDataStore", true, cl);
            Class<?> memStore = Class.forName("net.citizensnpcs.api.npc.MemoryNPCDataStore", true, cl);
            Object store = memStore.getConstructor().newInstance();
            registry = api.getMethod("createAnonymousNPCRegistry", storeIface).invoke(null, store);
        }
        return registry;
    }

    /** Destroys every NPC Stalker made. Call from onDisable. */
    static synchronized void shutdown() {
        if (registry == null) return;
        try {
            Class<?> regIface = Class.forName("net.citizensnpcs.api.npc.NPCRegistry", true, cl);
            regIface.getMethod("deregisterAll").invoke(registry);
        } catch (Throwable ignored) { }
        registry = null;
    }

    static FigureHandle create(StalkerPlugin plugin, Player viewer, Location at, ConfigurationSection c) {
        return create(plugin, viewer, at, c, null, true, false);
    }

    /**
     * @param prof        null = generic figure; otherwise copy this player's skin (and gear)
     */
    static FigureHandle create(StalkerPlugin plugin, Player viewer, Location at, ConfigurationSection c,
                               Memory.Profile prof, boolean copyArmor, boolean copyHand) {
        // hide-name: use a blank name so no name tag shows (Java AND Bedrock); fall back to a normal name if Citizens refuses it.
        boolean hide = plugin.getConfig().getBoolean("events.figure.hide-name", true);
        java.util.List<String> names = hide
                ? java.util.List.of(" ", "Stalker")
                : java.util.List.of(plugin.getConfig().getString("events.figure.citizens-name", "Stalker"));
        for (String n : names) {
            FigureHandle f = createWithName(plugin, viewer, at, c, prof, copyArmor, copyHand, n);
            if (f != null) return f;
        }
        return null;
    }

    private static FigureHandle createWithName(StalkerPlugin plugin, Player viewer, Location at, ConfigurationSection c,
                                               Memory.Profile prof, boolean copyArmor, boolean copyHand, String name) {
        Object npcRef = null;
        try {
            Plugin citizens = Bukkit.getPluginManager().getPlugin("Citizens");
            if (citizens == null || !citizens.isEnabled()) return null;
            Object reg = registry(citizens);

            Class<?> regIface = Class.forName("net.citizensnpcs.api.npc.NPCRegistry", true, cl);
            Class<?> npcIface = Class.forName("net.citizensnpcs.api.npc.NPC", true, cl);

            Object npc = regIface.getMethod("createNPC", EntityType.class, String.class)
                    .invoke(reg, EntityType.PLAYER, name);
            npcRef = npc;

            Method getOrAddTrait = npcIface.getMethod("getOrAddTrait", Class.class);

            // Skin: the copied player's exact skin if we have it, else a Mojang account name.
            try {
                Class<?> skinTrait = findClass(citizens, "SkinTrait", "net.citizensnpcs.trait.SkinTrait");
                Object st = getOrAddTrait.invoke(npc, skinTrait);
                if (prof != null && prof.skinValue != null && prof.skinSignature != null) {
                    skinTrait.getMethod("setSkinPersistent", String.class, String.class, String.class)
                            .invoke(st, prof.name, prof.skinSignature, prof.skinValue);
                } else {
                    // The Stalker's own skin (texture + signature from mineskin.org), if configured.
                    String tex = plugin.getConfig().getString("events.figure.citizens-skin-texture", "");
                    String sig = plugin.getConfig().getString("events.figure.citizens-skin-signature", "");
                    boolean lookup = prof != null && c.getBoolean("lookup-skin-by-name", true) && prof.hasSkin(true);
                    if (!lookup && tex != null && sig != null && !tex.isBlank() && !sig.isBlank()) {
                        skinTrait.getMethod("setSkinPersistent", String.class, String.class, String.class)
                                .invoke(st, "stalker", sig.trim(), tex.trim());
                    } else {
                        // No saved texture (cracked / Floodgate): look up the player's name if it looks like a real
                        // account name, otherwise fall back to the generic figure skin.
                        String skin = plugin.getConfig().getString("events.figure.citizens-skin", "Herobrine");
                        if (lookup) skin = prof.name;
                        if (skin != null && !skin.isBlank())
                            skinTrait.getMethod("setSkinName", String.class).invoke(st, skin);
                    }
                }
            } catch (Throwable t) {
                plugin.getLogger().warning("Could not set Citizens skin: " + t);
            }

            // Gear: copy what the real player was wearing.
            if (prof != null && (copyArmor || copyHand)) {
                try {
                    Class<?> eqClass = findClass(citizens, "Equipment", "net.citizensnpcs.api.trait.trait.Equipment");
                    Class<?> slotClass = Class.forName(eqClass.getName() + "$EquipmentSlot", true, cl);
                    Object eq = getOrAddTrait.invoke(npc, eqClass);
                    Method set = eqClass.getMethod("set", slotClass, ItemStack.class);
                    if (copyArmor) {
                        equip(eq, set, slotClass, "HELMET", prof.helmet);
                        equip(eq, set, slotClass, "CHESTPLATE", prof.chest);
                        equip(eq, set, slotClass, "LEGGINGS", prof.legs);
                        equip(eq, set, slotClass, "BOOTS", prof.boots);
                    }
                    if (copyHand) equip(eq, set, slotClass, "HAND", prof.hand);
                } catch (Throwable t) {
                    plugin.getLogger().warning("Could not copy gear onto the Citizens NPC: " + t);
                }
            }

            // Hide the name above its head (best effort).
            try {
                Object data = npcIface.getMethod("data").invoke(npc);
                Class<?> storeCls = Class.forName("net.citizensnpcs.api.npc.MetadataStore", true, cl);
                storeCls.getMethod("setPersistent", String.class, Object.class)
                        .invoke(data, "nameplate-visible", false);
            } catch (Throwable ignored) { }

            // Invisible to everyone except the haunted player.
            // Newer Citizens (2.0.4x): PlayerFilter trait in allowlist mode. Older: VisibilityTrait.
            Class<?> filterCls = null;
            Object filterObj = null;
            try { filterCls = Class.forName("net.citizensnpcs.api.trait.trait.PlayerFilter", true, cl); }
            catch (ClassNotFoundException ignored) { }
            if (filterCls != null) {
                Object filter = getOrAddTrait.invoke(npc, filterCls);
                filterObj = filter;
                filterCls.getMethod("setAllowlist").invoke(filter);
                filterCls.getMethod("addPlayer", java.util.UUID.class).invoke(filter, viewer.getUniqueId());
            } else {
                Class<?> visTrait = findClass(citizens, "VisibilityTrait", "net.citizensnpcs.trait.VisibilityTrait");
                Object vt = getOrAddTrait.invoke(npc, visTrait);
                visTrait.getMethod("setVisible", boolean.class).invoke(vt, false);
                visTrait.getMethod("showToPlayer", Player.class).invoke(vt, viewer);
            }
            // (If neither exists an exception is thrown above, so the NPC is never spawned visible to everyone.)

            boolean ok = (boolean) npcIface.getMethod("spawn", Location.class).invoke(npc, at);
            if (!ok) {
                npcIface.getMethod("destroy").invoke(npc);
                lastError = "Citizens could not spawn the NPC at that spot";
                return null;
            }
            CitizensFigure fig = new CitizensFigure(npc, npcIface);
            fig.filterObj = filterObj;
            fig.filterCls = filterCls;
            try {   // re-apply after spawn, in case the spawn reset it
                Object data = npcIface.getMethod("data").invoke(npc);
                Class.forName("net.citizensnpcs.api.npc.MetadataStore", true, cl)
                        .getMethod("set", String.class, Object.class).invoke(data, "nameplate-visible", false);
                Entity e = fig.entity();
                if (e != null) e.setCustomNameVisible(false);
            } catch (Throwable ignored) { }
            return fig;
        } catch (Throwable t) {
            Throwable root = (t instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null)
                    ? ite.getCause() : t;
            lastError = root.toString();
            try {
                if (npcRef != null)
                    Class.forName("net.citizensnpcs.api.npc.NPC", true, cl).getMethod("destroy").invoke(npcRef);
            } catch (Throwable ignored) { }
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Citizens figure failed (check your Citizens version)", root);
            return null;
        }
    }

    /**
     * Finds a Citizens class even if it moved between versions: try the known names first,
     * then search Citizens' own jar for a class with that simple name.
     */
    private static Class<?> findClass(Plugin citizens, String simple, String... candidates) throws ClassNotFoundException {
        for (String n : candidates) {
            try { return Class.forName(n, true, cl); } catch (ClassNotFoundException ignored) { }
        }
        try {
            java.net.URL loc = citizens.getClass().getProtectionDomain().getCodeSource().getLocation();
            try (java.util.jar.JarFile jf = new java.util.jar.JarFile(new java.io.File(loc.toURI()))) {
                for (var en = jf.entries(); en.hasMoreElements(); ) {
                    String name = en.nextElement().getName();
                    if (name.endsWith("/" + simple + ".class")) {
                        return Class.forName(name.substring(0, name.length() - 6).replace('/', '.'), true, cl);
                    }
                }
            }
        } catch (Exception ignored) { }
        throw new ClassNotFoundException(simple + " was not found in this Citizens version");
    }

    private static void equip(Object eq, Method set, Class<?> slotClass, String slot, ItemStack item) throws Exception {
        if (item == null) return;
        for (Object k : slotClass.getEnumConstants())
            if (((Enum<?>) k).name().equals(slot)) { set.invoke(eq, k, item); return; }
    }

    private Entity entity() {
        try { return (Entity) npcClass.getMethod("getEntity").invoke(npc); }
        catch (Throwable t) { return null; }
    }

    @Override public boolean isValid() {
        try {
            if (!(boolean) npcClass.getMethod("isSpawned").invoke(npc)) return false;
            Entity e = entity();
            return e != null && e.isValid();
        } catch (Throwable t) { return false; }
    }

    @Override public World world() {
        Entity e = entity();
        return e == null ? null : e.getWorld();
    }

    @Override public Location eye() {
        Entity e = entity();
        if (e == null) return null;
        return e instanceof LivingEntity le ? le.getEyeLocation() : e.getLocation().add(0, 1.62, 0);
    }

    @Override public void faceTowards(Location target) {
        try { npcClass.getMethod("faceLocation", Location.class).invoke(npc, target); }
        catch (Throwable ignored) { }
    }

    @Override public void wave() {
        Entity e = entity();
        if (e instanceof LivingEntity le) le.swingMainHand();
    }

    @Override public void allow(Player p) {
        try {
            if (filterObj != null) filterCls.getMethod("addPlayer", java.util.UUID.class).invoke(filterObj, p.getUniqueId());
        } catch (Throwable ignored) { }
    }

    @Override public void moveTo(Location to) {
        try {
            npcClass.getMethod("teleport", Location.class, PlayerTeleportEvent.TeleportCause.class)
                    .invoke(npc, to, PlayerTeleportEvent.TeleportCause.PLUGIN);
        } catch (Throwable t) {
            Entity e = entity();
            if (e != null) e.teleport(to);
        }
    }

    @Override public void remove() {
        try { npcClass.getMethod("destroy").invoke(npc); }
        catch (Throwable ignored) { }
    }
}
