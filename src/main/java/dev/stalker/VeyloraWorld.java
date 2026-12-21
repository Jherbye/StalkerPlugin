package dev.stalker;

import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.Farmland;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * The places of Veylora's story that are generated from code: the old settlement (square, five houses, farm),
 * the friends' cabin, the unfinished lighthouse, and the sealed vault under her crypt.
 */
final class VeyloraWorld {

    /** A place where Communion can happen and where visits are noticed. */
    record Point(String name, String world, int x, int y, int z, int radius) { }

    record Complex(List<VeyloraStructures.Built> sites, List<Point> points, List<VeyloraStructures.Clue> clues) { }

    private VeyloraWorld() { }

    // ───────────────────────── helpers ─────────────────────────

    static int sy(World w, int x, int z) { return w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES); }

    /** Loads (and generates) every chunk in the rectangle, then runs "done" on the main thread. */
    static void loadChunks(StalkerPlugin plugin, World w, int minX, int minZ, int maxX, int maxZ, Runnable done) {
        List<CompletableFuture<Chunk>> fs = new ArrayList<>();
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++)
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) fs.add(w.getChunkAtAsync(cx, cz, true));
        CompletableFuture.allOf(fs.toArray(new CompletableFuture[0])).whenComplete((v, e) -> Bukkit.getScheduler().runTask(plugin, done));
    }

    static void door(VeyloraStructures.P p, int dx, int dy, int dz, Material m, BlockFace f) {
        Door lo = (Door) m.createBlockData();
        lo.setFacing(f);
        lo.setHalf(Bisected.Half.BOTTOM);
        p.b(dx, dy, dz).setBlockData(lo, false);
        Door hi = (Door) m.createBlockData();
        hi.setFacing(f);
        hi.setHalf(Bisected.Half.TOP);
        p.b(dx, dy + 1, dz).setBlockData(hi, false);
    }

    private static void writeSign(Block b, String... lines) {
        if (b.getState() instanceof Sign s) {
            SignSide side = s.getSide(Side.FRONT);
            for (int i = 0; i < Math.min(4, lines.length); i++) side.line(i, Component.text(lines[i]));
            s.update();
        }
    }

    static void wallSign(VeyloraStructures.P p, int dx, int dy, int dz, BlockFace facing, String... lines) {
        BlockData d = Material.OAK_WALL_SIGN.createBlockData();
        if (d instanceof Directional dir) dir.setFacing(facing);
        Block b = p.b(dx, dy, dz);
        b.setBlockData(d, false);
        writeSign(b, lines);
    }

    static void standingSign(VeyloraStructures.P p, int dx, int dy, int dz, String... lines) {
        Block b = p.b(dx, dy, dz);
        b.setType(Material.OAK_SIGN, false);
        writeSign(b, lines);
    }

    /** A dirt path between two points that follows the ground. */
    private static void path(World w, int x1, int z1, int x2, int z2) {
        int n = (int) Math.max(Math.abs(x2 - x1), Math.abs(z2 - z1));
        for (int i = 0; i <= n; i++) {
            int x = x1 + (int) Math.round((x2 - x1) * (double) i / Math.max(1, n));
            int z = z1 + (int) Math.round((z2 - z1) * (double) i / Math.max(1, n));
            Block b = w.getBlockAt(x, sy(w, x, z), z);
            Material m = b.getType();
            if (m == Material.GRASS_BLOCK || m == Material.DIRT || m == Material.COARSE_DIRT || m == Material.PODZOL)
                b.setType(Material.DIRT_PATH, false);
        }
    }

    // ───────────────────────── the settlement ─────────────────────────

    private static void house(VeyloraStructures.P p, Material wall, Material corner, Material floor, Material roof,
                              Material window, boolean tallWindows) {
        p.flatten(-5, 5, -5, 5, 7);
        p.fill(-3, 0, -3, 3, 0, 3, floor);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (Math.abs(dx) != 3 && Math.abs(dz) != 3) continue;
                boolean cornerCell = Math.abs(dx) == 3 && Math.abs(dz) == 3;
                for (int dy = 1; dy <= 3; dy++) {
                    boolean doorCell = dz == 3 && dx == 0 && dy <= 2;
                    boolean win = !cornerCell && !doorCell && (dy == 2 || (tallWindows && dy == 3));
                    p.set(dx, dy, dz, cornerCell ? corner : win ? window : wall);
                }
            }
        }
        p.fill(-2, 1, -2, 2, 3, 2, Material.AIR);
        p.fill(-3, 4, -3, 3, 4, 3, roof);
        p.fill(-2, 5, -2, 2, 5, 2, roof);
        door(p, 0, 1, 3, Material.OAK_DOOR, BlockFace.SOUTH);
        p.facing(-2, 1, -2, Material.CHEST, BlockFace.SOUTH);
        p.set(2, 1, -2, Material.CRAFTING_TABLE);
    }

    static Complex buildComplex(World w, int ax, int az, Random rng, Function<String, ItemStack> books) {
        String wn = w.getName();
        List<VeyloraStructures.Built> sites = new ArrayList<>();
        List<Point> points = new ArrayList<>();
        List<VeyloraStructures.Clue> clues = new ArrayList<>();
        List<int[]> pathEnds = new ArrayList<>();

        // the community square, with its notice board
        int sqY = sy(w, ax, az);
        VeyloraStructures.P sq = new VeyloraStructures.P(w, ax, sqY, az, rng);
        sq.flatten(-9, 9, -9, 9, 6);
        sq.fillMix(-6, 0, -6, 6, 0, 6, Material.STONE_BRICKS, Material.MOSSY_STONE_BRICKS, Material.COBBLESTONE, Material.STONE_BRICKS);
        sq.fill(0, 1, 0, 0, 3, 0, Material.OAK_FENCE);
        sq.set(0, 4, 0, Material.LANTERN);
        sq.fill(-3, 1, -7, 3, 3, -7, Material.OAK_PLANKS);
        wallSign(sq, -2, 2, -6, BlockFace.SOUTH, "Weekly build", "night: cancelled", "", "- Vey");
        wallSign(sq, 0, 2, -6, BlockFace.SOUTH, "FESTIVAL", "Saturday.", "Bring", "everyone.");
        wallSign(sq, 2, 2, -6, BlockFace.SOUTH, "Lost: pickaxe", "(Tobin)", "Found: Tobin", "(he was lost)");
        sq.facing(0, 1, -5, Material.BARREL, BlockFace.UP);
        VeyloraStructures.stash(sq.b(0, 1, -5), books.apply("festival_plans"));
        clues.add(new VeyloraStructures.Clue("festival_plans", wn, ax, sqY + 1, az - 5, true));
        points.add(new Point("square", wn, ax, sqY, az, 14));
        sites.add(new VeyloraStructures.Built("settlement", wn, ax, sqY, az, List.of()));

        // five friends' houses, each with a page in its chest
        Object[][] hs = {{"mira", -18, -8}, {"tobin", -16, 12}, {"juno", 16, 12}, {"pell", 18, -8}, {"k", 0, -22}};
        for (Object[] h : hs) {
            String id = (String) h[0];
            int hx = ax + (int) h[1], hz = az + (int) h[2];
            int hy = sy(w, hx, hz);
            VeyloraStructures.P p = new VeyloraStructures.P(w, hx, hy, hz, rng);
            switch (id) {
                case "mira" -> house(p, Material.OAK_PLANKS, Material.OAK_LOG, Material.OAK_PLANKS, Material.SPRUCE_PLANKS, Material.GLASS, true);
                case "tobin" -> house(p, Material.COBBLESTONE, Material.MOSSY_COBBLESTONE, Material.STONE, Material.COBBLESTONE, Material.COBBLESTONE, false);
                case "juno" -> house(p, Material.SPRUCE_PLANKS, Material.STRIPPED_SPRUCE_LOG, Material.SPRUCE_PLANKS, Material.SPRUCE_PLANKS, Material.SPRUCE_PLANKS, false);
                case "pell" -> house(p, Material.BIRCH_PLANKS, Material.BIRCH_LOG, Material.BIRCH_PLANKS, Material.BIRCH_PLANKS, Material.GLASS, false);
                default -> house(p, Material.DARK_OAK_PLANKS, Material.DARK_OAK_LOG, Material.DARK_OAK_PLANKS, Material.STONE_BRICKS, Material.GLASS, false);
            }
            ItemStack[] items = switch (id) {
                case "mira" -> new ItemStack[]{books.apply("friend_mira"), books.apply("mira_notes")};
                case "tobin" -> new ItemStack[]{books.apply("friend_tobin"), books.apply("expedition_log")};
                case "juno" -> new ItemStack[]{books.apply("friend_juno"), books.apply("juno_signs")};
                case "pell" -> new ItemStack[]{books.apply("friend_pell")};
                default -> new ItemStack[]{books.apply("friend_k"), books.apply("k_notes"), new ItemStack(Material.SOUL_LANTERN, 3)};
            };
            VeyloraStructures.stash(p.b(-2, 1, -2), items);
            if (id.equals("juno")) {                         // bad jokes outside, and a secret room that isn't secret
                wallSign(p, 4, 2, 0, BlockFace.EAST, "Do not trust", "the cow.");
                wallSign(p, 4, 2, 2, BlockFace.EAST, "Free stuff", "(not free)");
                p.fill(-1, 0, -5, 1, 3, -4, Material.SPRUCE_PLANKS);
                p.fill(0, 1, -5, 0, 2, -4, Material.AIR);
                p.fill(0, 1, -3, 0, 2, -3, Material.AIR);
                p.set(0, 1, -5, Material.LANTERN);
            }
            if (id.equals("k")) {                            // the beacon recipe: a soul lantern ringed in blue
                p.set(0, 1, 0, Material.DARK_OAK_PLANKS);
                p.set(0, 2, 0, Material.SOUL_LANTERN);
                p.set(1, 2, 0, Material.BLUE_STAINED_GLASS);
                p.set(-1, 2, 0, Material.BLUE_STAINED_GLASS);
                p.set(0, 2, 1, Material.BLUE_STAINED_GLASS);
                p.set(0, 2, -1, Material.BLUE_STAINED_GLASS);
            }
            clues.add(new VeyloraStructures.Clue("friend_" + id, wn, hx - 2, hy + 1, hz - 2, true));
            points.add(new Point(id.equals("k") ? "k_house" : id, wn, hx, hy, hz, 8));
            pathEnds.add(new int[]{hx, hz});
        }

        // Veylora's lot: only the foundation came back
        int vx = ax, vz = az + 22, vy = sy(w, vx, vz);
        VeyloraStructures.P lot = new VeyloraStructures.P(w, vx, vy, vz, rng);
        lot.flatten(-5, 5, -5, 5, 5);
        for (int dx = -3; dx <= 3; dx++)
            for (int dz = -3; dz <= 3; dz++)
                if (Math.abs(dx) == 3 || Math.abs(dz) == 3) lot.set(dx, 0, dz, Material.COBBLESTONE);
        standingSign(lot, 0, 1, -4, "Vey's house.", "Back soon.");
        pathEnds.add(new int[]{vx, vz});

        // the friends' old cabin
        int ox = ax - 34, oz = az + 2, oy = sy(w, ox, oz);
        VeyloraStructures.P oc = new VeyloraStructures.P(w, ox, oy, oz, rng);
        house(oc, Material.SPRUCE_PLANKS, Material.SPRUCE_LOG, Material.SPRUCE_PLANKS, Material.SPRUCE_PLANKS, Material.GLASS, false);
        VeyloraStructures.stash(oc.b(-2, 1, -2), books.apply("oldcabin_chat1"), books.apply("oldcabin_chat2"));
        oc.set(0, 1, 0, Material.SPRUCE_PLANKS);
        oc.set(0, 2, 0, Material.LANTERN);
        clues.add(new VeyloraStructures.Clue("oldcabin_chat", wn, ox - 2, oy + 1, oz - 2, true));
        points.add(new Point("oldcabin", wn, ox, oy, oz, 10));
        sites.add(new VeyloraStructures.Built("oldcabin", wn, ox, oy, oz, List.of()));
        pathEnds.add(new int[]{ox, oz});

        // the forgotten farm, somehow ready to harvest
        int fx = ax + 34, fz = az + 4, fy = sy(w, fx, fz);
        farm(w, fx, fz, fy, rng);
        points.add(new Point("farm", wn, fx, fy, fz, 5));
        pathEnds.add(new int[]{fx, fz});

        // the unfinished lighthouse, on the highest ground nearby
        int[][] cand = {{-30, -26}, {30, -26}, {-30, 28}, {30, 28}, {0, -40}};
        int lx = ax + cand[0][0], lz = az + cand[0][1], best = Integer.MIN_VALUE;
        for (int[] c : cand) {
            int cx = ax + c[0], cz = az + c[1], h = sy(w, cx, cz);
            if (w.getBlockAt(cx, h, cz).isLiquid()) continue;
            if (h > best) { best = h; lx = cx; lz = cz; }
        }
        int ly = sy(w, lx, lz);
        lighthouseStub(w, lx, ly, lz, rng);
        points.add(new Point("lighthouse", wn, lx, ly, lz, 14));
        sites.add(new VeyloraStructures.Built("lighthouse", wn, lx, ly, lz, List.of()));
        pathEnds.add(new int[]{lx, lz});

        for (int[] e : pathEnds) path(w, ax, az, e[0], e[1]);
        return new Complex(sites, points, clues);
    }

    private static void farm(World w, int fx, int fz, int fy, Random rng) {
        VeyloraStructures.P p = new VeyloraStructures.P(w, fx, fy, fz, rng);
        p.flatten(-5, 5, -5, 5, 4);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (dx == 0 && dz == 0) { p.set(dx, 0, dz, Material.WATER); continue; }
                Farmland fl = (Farmland) Material.FARMLAND.createBlockData();
                fl.setMoisture(fl.getMaximumMoisture());
                p.b(dx, 0, dz).setBlockData(fl, false);
                Ageable crop = (Ageable) Material.WHEAT.createBlockData();
                crop.setAge(crop.getMaximumAge());
                p.b(dx, 1, dz).setBlockData(crop, false);
            }
        }
        for (int dx = -4; dx <= 4; dx++)
            for (int dz = -4; dz <= 4; dz++)
                if ((Math.abs(dx) == 4 || Math.abs(dz) == 4) && !(dx == 0 && dz == 4)) p.set(dx, 1, dz, Material.OAK_FENCE);
    }

    /** Wheat grows back on the old farm, as if someone still tended it. */
    static void regrowFarm(World w, Point farm) {
        if (!w.isChunkLoaded(farm.x() >> 4, farm.z() >> 4)) return;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                Block b = w.getBlockAt(farm.x() + dx, farm.y() + 1, farm.z() + dz);
                if (b.getBlockData() instanceof Ageable a && a.getAge() < a.getMaximumAge()) {
                    a.setAge(a.getMaximumAge());
                    b.setBlockData(a, false);
                }
            }
        }
    }

    /** A tower stopped at the third floor, with a bucket of scaffolding left where someone dropped it. */
    private static void lighthouseStub(World w, int lx, int ly, int lz, Random rng) {
        VeyloraStructures.P p = new VeyloraStructures.P(w, lx, ly, lz, rng);
        p.flatten(-7, 7, -7, 7, 14);
        p.fillMix(-4, 0, -4, 4, 0, 4, Material.STONE_BRICKS, Material.STONE_BRICKS, Material.MOSSY_STONE_BRICKS);
        Material[] mix = {Material.STONE_BRICKS, Material.STONE_BRICKS, Material.STONE_BRICKS,
                Material.MOSSY_STONE_BRICKS, Material.CRACKED_STONE_BRICKS};
        for (int dy = 1; dy <= 12; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                for (int dz = -4; dz <= 4; dz++) {
                    if (Math.abs(dx) != 4 && Math.abs(dz) != 4) continue;
                    if (dy >= 11 && rng.nextInt(3) == 0) continue;           // unfinished top
                    p.set(dx, dy, dz, mix[rng.nextInt(mix.length)]);
                }
            }
        }
        p.fill(-3, 4, -3, 3, 4, 3, Material.STONE_BRICKS);
        p.fill(-3, 8, -3, 3, 8, 3, Material.STONE_BRICKS);
        for (int dy = 1; dy <= 11; dy++) p.facing(0, dy, -3, Material.LADDER, BlockFace.SOUTH);
        door(p, 0, 1, 4, Material.OAK_DOOR, BlockFace.SOUTH);
        wallSign(p, 2, 2, 5, BlockFace.SOUTH, "Vey's lighthouse", "Floor 4:", "soon.");
        p.fill(6, 1, 5, 6, 3, 5, Material.SCAFFOLDING);
        p.set(5, 1, 5, Material.CAULDRON);
    }

    // ───────────────────────── the crypt's sealed vault ─────────────────────────

    /** Where the three pressure plates are (in the crypt's main chamber). */
    static int[][] plates(VeyloraStructures.Built crypt) {
        return new int[][]{{crypt.x() + 2, crypt.y() - 5, crypt.z() + 3},
                {crypt.x() + 2, crypt.y() - 5, crypt.z() + 5},
                {crypt.x() + 2, crypt.y() - 5, crypt.z() + 7}};
    }

    private static int[][] doorCells(VeyloraStructures.Built crypt) {
        int[][] out = new int[4][];
        int i = 0;
        for (int dy = -5; dy <= -4; dy++) for (int dz = 4; dz <= 5; dz++) out[i++] = new int[]{crypt.x() + 4, crypt.y() + dy, crypt.z() + dz};
        return out;
    }

    /** Builds a sealed vault beside the crypt (works for crypts that already exist). Returns the Admin's log clue. */
    static VeyloraStructures.Clue buildVault(World w, VeyloraStructures.Built crypt, Random rng, Function<String, ItemStack> books) {
        VeyloraStructures.P p = new VeyloraStructures.P(w, crypt.x(), crypt.y(), crypt.z(), rng);
        p.fillMix(4, -6, 1, 10, -1, 8, Material.STONE_BRICKS, Material.STONE_BRICKS, Material.STONE_BRICKS,
                Material.MOSSY_STONE_BRICKS, Material.CRACKED_STONE_BRICKS);
        p.fill(5, -5, 2, 9, -2, 7, Material.AIR);
        for (int dy = -5; dy <= -4; dy++) for (int dz = 4; dz <= 5; dz++) p.set(4, dy, dz, Material.DEEPSLATE_BRICKS);   // the sealed door
        int[][] pl = plates(crypt);
        for (int[] c : pl) w.getBlockAt(c[0], c[1], c[2]).setType(Material.STONE_PRESSURE_PLATE, false);
        p.facing(9, -5, 4, Material.BARREL, BlockFace.UP);
        p.set(9, -5, 2, Material.SOUL_LANTERN);
        p.set(9, -5, 7, Material.SOUL_LANTERN);
        p.set(5, -5, 2, Material.SOUL_LANTERN);
        for (int i = 0; i < 5; i++) p.set(5 + rng.nextInt(5), -2, 2 + rng.nextInt(6), Material.COBWEB);
        VeyloraStructures.stash(p.b(9, -5, 4), books.apply("admin_log"));
        return new VeyloraStructures.Clue("admin_log", w.getName(), crypt.x() + 9, crypt.y() - 5, crypt.z() + 4, true);
    }

    static void openVault(World w, VeyloraStructures.Built crypt) {
        for (int[] c : doorCells(crypt)) w.getBlockAt(c[0], c[1], c[2]).setType(Material.AIR, false);
        w.playSound(new Location(w, crypt.x() + 3, crypt.y() - 4, crypt.z() + 4), Sound.BLOCK_PISTON_EXTEND, 1.0f, 0.6f);
    }
}
