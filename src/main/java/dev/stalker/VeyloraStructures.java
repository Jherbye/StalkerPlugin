package dev.stalker;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Container;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Campfire;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Builds Veylora's places in the overworld: a ruined cabin, a lantern shrine and a hidden crypt.
 * Everything is generated from code, so no schematics are needed. Each place holds a lore book
 * or "remains" that count as clues when a player finds them.
 */
final class VeyloraStructures {

    /** A block that counts as "finding" something (opening a container, or right-clicking the remains). */
    record Clue(String id, String world, int x, int y, int z, boolean container) { }

    /** One finished place. */
    record Built(String name, String world, int x, int y, int z, List<Clue> clues) { }

    private VeyloraStructures() { }

    // ───────────────────────── site finding ─────────────────────────

    /** Picks flat dry land in the wilderness. Calls done(null) if nothing suitable was found. Always on the main thread. */
    static void findSite(StalkerPlugin plugin, World w, Random rng, int minR, int maxR,
                         int relMinX, int relMaxX, int relMinZ, int relMaxZ, int maxVariance,
                         List<int[]> avoid, double gap, int attempts, Consumer<int[]> done) {
        if (attempts <= 0) { done.accept(null); return; }
        Location spawn = w.getSpawnLocation();
        double ang = rng.nextDouble() * Math.PI * 2;
        double r = minR + rng.nextDouble() * Math.max(1, maxR - minR);
        int x = spawn.getBlockX() + (int) Math.round(Math.cos(ang) * r);
        int z = spawn.getBlockZ() + (int) Math.round(Math.sin(ang) * r);

        Runnable retry = () -> findSite(plugin, w, rng, minR, maxR, relMinX, relMaxX, relMinZ, relMaxZ,
                maxVariance, avoid, gap, attempts - 1, done);

        if (!w.getWorldBorder().isInside(new Location(w, x, 64, z))) { Bukkit.getScheduler().runTask(plugin, retry); return; }
        for (int[] a : avoid) {
            if (Math.hypot(a[0] - x, a[1] - z) < gap) { Bukkit.getScheduler().runTask(plugin, retry); return; }
        }

        Set<Long> seen = new HashSet<>();
        List<CompletableFuture<Chunk>> fs = new ArrayList<>();
        for (int cx : new int[]{(x + relMinX) >> 4, (x + relMaxX) >> 4}) {
            for (int cz : new int[]{(z + relMinZ) >> 4, (z + relMaxZ) >> 4}) {
                if (seen.add(((long) cx << 32) ^ (cz & 0xffffffffL))) fs.add(w.getChunkAtAsync(cx, cz, true));
            }
        }
        CompletableFuture.allOf(fs.toArray(new CompletableFuture[0])).whenComplete((v, err) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (err != null) { retry.run(); return; }
                    int[] ok = evaluate(w, x, z, relMinX, relMaxX, relMinZ, relMaxZ, maxVariance);
                    if (ok == null) retry.run(); else done.accept(ok);
                }));
    }

    private static int[] evaluate(World w, int x, int z, int minX, int maxX, int minZ, int maxZ, int maxVar) {
        int[][] pts = {{0, 0}, {minX, minZ}, {minX, maxZ}, {maxX, minZ}, {maxX, maxZ},
                {(minX + maxX) / 2, minZ}, {(minX + maxX) / 2, maxZ}};
        List<Integer> hs = new ArrayList<>();
        for (int[] p : pts) {
            int px = x + p[0], pz = z + p[1];
            int h = w.getHighestBlockYAt(px, pz, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            Block top = w.getBlockAt(px, h, pz);
            if (top.isLiquid() || top.getRelative(0, 1, 0).isLiquid()) return null;
            if (!top.getType().isSolid()) {
                top = top.getRelative(0, -1, 0);
                h--;
                if (!top.getType().isSolid() || top.isLiquid()) return null;
            }
            if (Tag.LOGS.isTagged(top.getType())) return null;
            hs.add(h);
        }
        Collections.sort(hs);
        if (hs.get(hs.size() - 1) - hs.get(0) > maxVar) return null;
        int base = hs.get(hs.size() / 2);
        if (base < w.getMinHeight() + 20 || base > w.getMaxHeight() - 40) return null;
        return new int[]{x, base, z};
    }

    // ───────────────────────── building ─────────────────────────

    /** Builds whichever of cabin / shrine / crypt are not in "existing" yet, one after another. */
    static void buildMissing(StalkerPlugin plugin, World w, Random rng, ConfigurationSection cfg,
                             Function<String, ItemStack> books, List<Built> existing,
                             Consumer<Built> onBuilt, Consumer<String> onFail, Runnable onDone) {
        step(plugin, w, rng, cfg, books, existing, onBuilt, onFail, onDone, new String[]{"cabin", "shrine", "crypt"}, 0);
    }

    private static void step(StalkerPlugin plugin, World w, Random rng, ConfigurationSection cfg,
                             Function<String, ItemStack> books, List<Built> existing,
                             Consumer<Built> onBuilt, Consumer<String> onFail, Runnable onDone,
                             String[] order, int i) {
        if (i >= order.length) { onDone.run(); return; }
        String name = order[i];
        for (Built b : existing) {
            if (b.name().equals(name)) { step(plugin, w, rng, cfg, books, existing, onBuilt, onFail, onDone, order, i + 1); return; }
        }
        int[] fp = switch (name) {                       // minX, maxX, minZ, maxZ, allowed slope
            case "cabin" -> new int[]{-6, 6, -6, 6, 3};
            case "shrine" -> new int[]{-7, 7, -7, 7, 3};
            default -> new int[]{-4, 4, -2, 9, 5};
        };
        List<int[]> avoid = new ArrayList<>();
        for (Built b : existing) avoid.add(new int[]{b.x(), b.z()});

        findSite(plugin, w, rng, cfg.getInt("min-distance", 400), cfg.getInt("max-distance", 1800),
                fp[0], fp[1], fp[2], fp[3], fp[4], avoid, cfg.getDouble("min-gap", 350), cfg.getInt("attempts", 40),
                site -> {
                    if (site == null) {
                        onFail.accept(name);
                        step(plugin, w, rng, cfg, books, existing, onBuilt, onFail, onDone, order, i + 1);
                        return;
                    }
                    Built b = null;
                    try {
                        b = switch (name) {
                            case "cabin" -> cabin(w, site[0], site[1], site[2], rng, books);
                            case "shrine" -> shrine(w, site[0], site[1], site[2], rng, books);
                            default -> crypt(w, site[0], site[1], site[2], rng, books);
                        };
                    } catch (Throwable t) {
                        plugin.getLogger().warning("Could not build Veylora's " + name + ": " + t);
                    }
                    if (b == null) onFail.accept(name);
                    else { existing.add(b); onBuilt.accept(b); }
                    step(plugin, w, rng, cfg, books, existing, onBuilt, onFail, onDone, order, i + 1);
                });
    }

    /** Small helper for placing blocks relative to an origin. */
    static final class P {
        final World w; final int ox, oy, oz; final Random rng;
        P(World w, int ox, int oy, int oz, Random rng) { this.w = w; this.ox = ox; this.oy = oy; this.oz = oz; this.rng = rng; }

        Block b(int dx, int dy, int dz) { return w.getBlockAt(ox + dx, oy + dy, oz + dz); }
        void set(int dx, int dy, int dz, Material m) { b(dx, dy, dz).setType(m, false); }

        void fill(int x1, int y1, int z1, int x2, int y2, int z2, Material m) {
            for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++)
                for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++)
                    for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) set(x, y, z, m);
        }

        void fillMix(int x1, int y1, int z1, int x2, int y2, int z2, Material... mats) {
            for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++)
                for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++)
                    for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++)
                        set(x, y, z, mats[rng.nextInt(mats.length)]);
        }

        void facing(int dx, int dy, int dz, Material m, BlockFace f) {
            BlockData d = m.createBlockData();
            if (d instanceof Directional dir) dir.setFacing(f);
            b(dx, dy, dz).setBlockData(d, false);
        }

        /** Levels the ground inside the footprint so the building sits flat. */
        void flatten(int minX, int maxX, int minZ, int maxZ, int height) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    int wx = ox + x, wz = oz + z;
                    int h = w.getHighestBlockYAt(wx, wz, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                    int top = Math.min(Math.max(oy + height, h + 6), oy + 30);
                    for (int y = oy + 1; y <= top; y++) {
                        Block bl = w.getBlockAt(wx, y, wz);
                        if (!bl.getType().isAir()) bl.setType(Material.AIR, false);
                    }
                    for (int y = h + 1; y <= oy; y++) w.getBlockAt(wx, y, wz).setType(Material.DIRT, false);
                    int yy = Math.min(h, oy);                       // never build on open water: fill it in
                    while (yy > w.getMinHeight() && w.getBlockAt(wx, yy, wz).isLiquid()) {
                        w.getBlockAt(wx, yy, wz).setType(Material.DIRT, false);
                        yy--;
                    }
                }
            }
        }
    }

    static ItemStack book(String title, String author, List<String> pages) {
        ItemStack it = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta m = (BookMeta) it.getItemMeta();
        m.setTitle(title.length() > 32 ? title.substring(0, 32) : title);
        m.setAuthor(author);
        m.setPages(pages);
        it.setItemMeta(m);
        return it;
    }

    static void stash(Block b, ItemStack... items) {
        if (b.getState() instanceof Container c) c.getInventory().addItem(items);
    }

    /** A small collapsed spruce cabin. Her diary is in the chest. */
    static Built cabin(World w, int x, int base, int z, Random rng, Function<String, ItemStack> books) {
        P p = new P(w, x, base, z, rng);
        p.flatten(-6, 6, -6, 6, 7);
        p.fillMix(-3, 0, -3, 3, 0, 3, Material.SPRUCE_PLANKS, Material.SPRUCE_PLANKS, Material.SPRUCE_PLANKS,
                Material.DARK_OAK_PLANKS, Material.COARSE_DIRT);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                boolean edge = Math.abs(dx) == 3 || Math.abs(dz) == 3;
                if (!edge) continue;
                boolean corner = Math.abs(dx) == 3 && Math.abs(dz) == 3;
                for (int dy = 1; dy <= 3; dy++) {
                    boolean door = dz == 3 && dx == 0 && dy <= 2;
                    boolean window = !corner && dy == 2 && (Math.abs(dx) == 1 || Math.abs(dz) == 1);
                    boolean collapsed = !corner && ((dy == 3 && rng.nextInt(4) == 0) || (dy == 2 && rng.nextInt(12) == 0));
                    if (door || window || collapsed) p.set(dx, dy, dz, Material.AIR);
                    else p.set(dx, dy, dz, corner ? Material.SPRUCE_LOG : Material.SPRUCE_PLANKS);
                }
            }
        }
        p.fill(-2, 1, -2, 2, 3, 2, Material.AIR);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (rng.nextInt(100) < 65) p.set(dx, 4, dz, rng.nextBoolean() ? Material.SPRUCE_PLANKS : Material.SPRUCE_SLAB);
            }
        }
        p.facing(-2, 1, -2, Material.CHEST, BlockFace.SOUTH);
        p.set(2, 1, -2, Material.CRAFTING_TABLE);
        p.set(2, 1, 2, Material.BARREL);
        for (int i = 0; i < 6; i++) {
            int dx = rng.nextInt(5) - 2, dz = rng.nextInt(5) - 2;
            if (p.b(dx, 3, dz).getType().isAir()) p.set(dx, 3, dz, Material.COBWEB);
        }
        BlockData fire = Material.CAMPFIRE.createBlockData();   // an unlit campfire outside the door
        if (fire instanceof Campfire cf) cf.setLit(false);
        p.b(0, 1, 5).setBlockData(fire, false);
        stash(p.b(-2, 1, -2), books.apply("cabin_diary"));
        String wn = w.getName();
        return new Built("cabin", wn, x, base, z, List.of(new Clue("cabin_diary", wn, x - 2, base + 1, z - 2, true)));
    }

    /** A ring of broken stone with four soul lanterns and a barrel altar holding a letter. */
    static Built shrine(World w, int x, int base, int z, Random rng, Function<String, ItemStack> books) {
        P p = new P(w, x, base, z, rng);
        p.flatten(-7, 7, -7, 7, 6);
        Material[] floor = {Material.STONE_BRICKS, Material.STONE_BRICKS, Material.MOSSY_STONE_BRICKS,
                Material.CRACKED_STONE_BRICKS, Material.COBBLESTONE, Material.MOSSY_COBBLESTONE};
        for (int dx = -5; dx <= 5; dx++)
            for (int dz = -5; dz <= 5; dz++)
                if (dx * dx + dz * dz <= 28) p.set(dx, 0, dz, floor[rng.nextInt(floor.length)]);
        int[][] pillars = {{3, 3}, {-3, 3}, {3, -3}, {-3, -3}};
        for (int[] q : pillars) {
            int h = 1 + rng.nextInt(3);
            for (int dy = 1; dy <= h; dy++) p.set(q[0], dy, q[1], Material.STONE_BRICKS);
            p.set(q[0], h + 1, q[1], Material.SOUL_LANTERN);
        }
        p.set(0, 0, 0, Material.CHISELED_STONE_BRICKS);
        p.facing(0, 1, 0, Material.BARREL, BlockFace.UP);
        int[][] torches = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}};      // "dead" torches, like the ones the Stalker turns off
        for (int[] q : torches) p.set(q[0], 1, q[1], Material.REDSTONE_TORCH);
        stash(p.b(0, 1, 0), books.apply("shrine_letter"));
        String wn = w.getName();
        return new Built("shrine", wn, x, base, z, List.of(new Clue("shrine_letter", wn, x, base + 1, z, true)));
    }

    /** A hidden underground crypt behind a trapdoor in the grass. Her remains and last page are inside. */
    static Built crypt(World w, int x, int base, int z, Random rng, Function<String, ItemStack> books) {
        P p = new P(w, x, base, z, rng);
        p.fillMix(-4, -6, -1, 4, -1, 9, Material.STONE_BRICKS, Material.STONE_BRICKS, Material.STONE_BRICKS,
                Material.STONE_BRICKS, Material.MOSSY_STONE_BRICKS, Material.CRACKED_STONE_BRICKS);
        p.fill(-3, -5, 1, 3, -2, 8, Material.AIR);
        p.fill(0, -5, 0, 0, -1, 0, Material.AIR);
        for (int dy = -5; dy <= -1; dy++) p.facing(0, dy, 0, Material.LADDER, BlockFace.SOUTH);
        p.set(0, 0, 0, Material.SPRUCE_TRAPDOOR);
        p.fill(-1, -5, 5, 1, -5, 7, Material.DEEPSLATE_BRICKS);
        p.set(0, -4, 6, Material.BONE_BLOCK);
        p.set(0, -4, 5, Material.BONE_BLOCK);
        p.set(0, -3, 6, Material.SKELETON_SKULL);
        p.facing(-3, -5, 8, Material.BARREL, BlockFace.UP);
        p.set(3, -5, 2, Material.SOUL_LANTERN);
        p.set(-3, -5, 2, Material.SOUL_LANTERN);
        p.set(3, -5, 8, Material.SOUL_LANTERN);
        for (int i = 0; i < 8; i++) p.set(rng.nextInt(7) - 3, -2, 1 + rng.nextInt(8), Material.COBWEB);
        p.fill(3, 1, -2, 3, 2, -2, Material.MOSSY_COBBLESTONE);     // a lonely marker above
        p.set(3, 3, -2, Material.SOUL_LANTERN);
        stash(p.b(-3, -5, 8), books.apply("crypt_last_page"));
        String wn = w.getName();
        return new Built("crypt", wn, x, base, z, List.of(
                new Clue("crypt_last_page", wn, x - 3, base - 5, z + 8, true),
                new Clue("crypt_remains", wn, x, base - 4, z + 6, false),
                new Clue("crypt_remains", wn, x, base - 3, z + 6, false),
                new Clue("crypt_remains", wn, x, base - 4, z + 5, false)));
    }
}
