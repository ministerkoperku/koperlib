package com.koper.koper_lib.core;

import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// /koperlib physics giants: a fleet of titans in front of you, to look at, fly into and measure.
// spawn <count> <blocks each> <airliner|bus|slab>, fly <blocks per second>, stop, stats, clear.
// jenga <layers> [scale] is a tower of separate bodies with real physics, jenga small <layers> [towers] is
// Sable-sized 3 x 1 x 1 pieces in many towers, knock takes two planks out of every tower
public final class KhysicsGiants {
    public static final List<String> SHAPES = List.of("airliner", "bus", "slab");
    private static final List<Long> FLEET = new ArrayList<>();

    private KhysicsGiants() {}

    private record Cell(int x, int y, int z, BlockState state) {}

    private static final BlockState HULL = Blocks.QUARTZ_BLOCK.defaultBlockState();
    private static final BlockState BELLY = Blocks.SMOOTH_STONE.defaultBlockState();
    private static final BlockState STRIPE = Blocks.LAPIS_BLOCK.defaultBlockState();
    private static final BlockState GLASS = Blocks.GLASS.defaultBlockState();
    private static final BlockState FLOOR = Blocks.SPRUCE_PLANKS.defaultBlockState();
    private static final BlockState WING = Blocks.IRON_BLOCK.defaultBlockState();

    private static List<Cell> build(String shape, int scale) {
        Set<Long> taken = new HashSet<>();
        List<Cell> out = new ArrayList<>();
        java.util.function.Consumer<Cell> put = cell -> {
            long key = BlockPos.asLong(cell.x, cell.y, cell.z);
            if (taken.add(key)) out.add(cell);
        };
        switch (shape) {
            case "bus" -> {
                int length = scale * 12, width = scale * 3, height = scale * 4;
                for (int x = 0; x < length; x++) for (int y = 0; y < height; y++) for (int z = 0; z < width; z++) {
                    boolean shell = x == 0 || x == length - 1 || y == 0 || y == height - 1 || z == 0 || z == width - 1;
                    boolean deck = y % Math.max(4, scale) == 0;
                    if (!shell && !deck) continue;
                    boolean window = (z == 0 || z == width - 1) && y % Math.max(4, scale) > 1 && x % 5 < 3;
                    put.accept(new Cell(x, y, z, window ? GLASS : deck && !shell ? FLOOR : y < height / 4 ? STRIPE : HULL));
                }
            }
            case "slab" -> {
                int side = scale * 8;
                for (int x = 0; x < side; x++) for (int z = 0; z < side; z++) for (int y = 0; y < 3; y++)
                    put.accept(new Cell(x, y, z, (x + z) % 7 == 0 ? STRIPE : HULL));
            }
            default -> {
                // fuselage: a tube with decks, windows and a tapered nose and tail. wings and fin as thick plates
                int length = scale * 14, radius = scale * 2;
                for (int x = 0; x < length; x++) {
                    float t = x / (float)(length - 1);
                    float taper = t < 0.1f ? (float)Math.sqrt(t / 0.1f) : t > 0.8f ? 1f - (t - 0.8f) / 0.2f * 0.75f : 1f;
                    int r = Math.max(2, Math.round(radius * taper));
                    for (int y = -r; y <= r; y++) for (int z = -r; z <= r; z++) {
                        int d = y * y + z * z;
                        if (d > r * r) continue;
                        boolean shell = d > (r - 1.2f) * (r - 1.2f);
                        boolean deck = y % Math.max(4, scale) == 0 && y < r - 1;
                        if (!shell && !deck) continue;
                        boolean window = shell && Math.abs(y) < r / 3 + 1 && y % 4 == 1 && x % 3 < 2 && t > 0.1f && t < 0.85f;
                        put.accept(new Cell(x, y, z, window ? GLASS : !shell ? FLOOR : y < -r / 2 ? BELLY : HULL));
                    }
                }
                int span = scale * 13, root = scale * 4, thick = Math.max(2, scale / 2);
                for (int side : new int[] {-1, 1}) for (int s = 0; s < span; s++) {
                    int chord = Math.max(3, root - root * s * 3 / (span * 4));
                    int start = length * 2 / 5 + s / 3;
                    for (int c = 0; c < chord; c++) for (int h = 0; h < thick; h++)
                        put.accept(new Cell(start + c, -radius / 3 + h + s / 8, side * (s + radius - 1), WING));
                }
                int fin = scale * 5;
                for (int h = 0; h < fin; h++) for (int c = 0; c < Math.max(4, scale * 4 - h / 2); c++) for (int z = 0; z < thick; z++)
                    put.accept(new Cell(length - 1 - c - h / 2, radius / 2 + h, z, STRIPE));
                for (int side : new int[] {-1, 1}) for (int s = 0; s < scale * 5; s++) for (int c = 0; c < Math.max(3, scale * 2 - s / 3); c++)
                    put.accept(new Cell(length - 1 - c - s / 3, 0, side * (s + 1), WING));
            }
        }
        return out;
    }

    private static List<Cell> buildAtLeast(String shape, int blocks) {
        // surface grows with the square of the scale. each try builds a whole hull, so jump close, then
        // settle on the smallest scale that still makes the count
        int scale = 2;
        List<Cell> cells = build(shape, scale);
        while (cells.size() < blocks) {
            double grow = Math.sqrt((double)blocks / Math.max(1, cells.size()));
            scale = Math.max(scale + 1, (int)Math.floor(scale * Math.min(grow, 3.0)));
            cells = build(shape, scale);
        }
        while (scale > 2) {
            List<Cell> smaller = build(shape, scale - 1);
            if (smaller.size() < blocks) break;
            cells = smaller;
            scale--;
        }
        return cells;
    }

    // 64 x 2000000 blocks and 256 towers of 1024 layers are legal command lines, and both ran the server
    // out of memory. a body costs as much as a hundred blocks before its first one
    private static boolean fits(CommandSourceStack source, long bodies, long blocksEach) {
        long room = Runtime.getRuntime().maxMemory() / 512;
        if (bodies * (blocksEach + 128) <= room) return true;
        source.sendFailure(Component.literal("[giants] " + bodies + " bodies of " + blocksEach
            + " blocks do not fit in this game's memory, at most " + room / (blocksEach + 128) + " of them do"));
        return false;
    }

    public static int spawn(CommandSourceStack source, int count, int blocks, String shape) {
        if (!fits(source, count, blocks)) return 0;
        ServerLevel level = source.getLevel();
        long started = System.nanoTime();
        List<Cell> cells = buildAtLeast(shape, blocks);
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        double sumX = 0, sumY = 0, sumZ = 0;
        for (Cell cell : cells) {
            minX = Math.min(minX, cell.x); maxX = Math.max(maxX, cell.x);
            minY = Math.min(minY, cell.y); maxY = Math.max(maxY, cell.y);
            minZ = Math.min(minZ, cell.z); maxZ = Math.max(maxZ, cell.z);
            sumX += cell.x; sumY += cell.y; sumZ += cell.z;
        }
        int n = cells.size();
        float cx = Math.round(sumX / n), cy = Math.round(sumY / n), cz = Math.round(sumZ / n);
        List<BlockState> states = new ArrayList<>(n);
        float[] offsets = new float[n * 3];
        for (int i = 0; i < n; i++) {
            Cell cell = cells.get(i);
            states.add(cell.state);
            offsets[i * 3] = cell.x - cx;
            offsets[i * 3 + 1] = cell.y - cy;
            offsets[i * 3 + 2] = cell.z - cz;
        }
        int spacingX = maxX - minX + 24, spacingZ = maxZ - minZ + 24;
        int columns = (int)Math.ceil(Math.sqrt(count));
        Vec3 at = source.getPosition();
        float baseY = (float)at.y + (cy - minY) + 12f;
        int made = 0;
        for (int i = 0; i < count; i++) {
            float x = (float)at.x + (i % columns - (columns - 1) * 0.5f) * spacingX + 0.5f;
            float z = (float)at.z + (i / columns + 1) * spacingZ + 0.5f;
            long id = KoperPhys.spawnBody(level, states, offsets, x, baseY, z, new float[] {0f, 0f, 0f, 1f});
            if (id > 0) { FLEET.add(id); made++; }
        }
        final int total = made;
        double ms = (System.nanoTime() - started) / 1.0e6;
        source.sendSuccess(() -> Component.literal(String.format("[giants] %d x %d blocks (%s) in %.0f ms", total, n, shape, ms)), true);
        return made;
    }

    // no gravity while flying: the point is a fleet that keeps moving, not one that lands. fly 0 hangs
    // it in the air, stop lets it fall
    public static int fly(CommandSourceStack source, float speed) { return fly(source, speed, false); }

    public static int stop(CommandSourceStack source) { return fly(source, 0f, true); }

    private static int fly(CommandSourceStack source, float speed, boolean fall) {
        FLEET.removeIf(id -> !KoperPhys.all().containsKey(id));
        for (long id : FLEET) {
            var data = KoperPhys.all().get(id);
            KoperPhysBridge.setGravityScale(data.worldHandle(), id, fall ? 1f : 0f);
            KoperPhysBridge.setVelocity(data.worldHandle(), id, speed, 0f, 0f);
        }
        source.sendSuccess(() -> Component.literal("[giants] " + FLEET.size() + " bodies at " + speed + " b/s"), false);
        return FLEET.size();
    }

    // ---- jenga: three planks a layer, every plank its own body. a plank is 9 x 3 x 2 blocks times the scale.
    // jenga small is Sable's size, 3 x 1 x 1 pieces, and many towers in a grid to get to thousands of bodies

    private static final List<List<long[]>> JENGA = new ArrayList<>();

    public static int jenga(CommandSourceStack source, int layers, int scale) {
        return jenga(source, layers, 9 * scale, 3 * scale, 2 * scale, 1, 0);
    }

    // lift: the towers start this many blocks over the ground and drop, the same start a Sable tower gets
    // from `execute positioned ~ ~<lift> ~ run sable spawn jenga`
    public static int jengaSmall(CommandSourceStack source, int layers, int towers, int lift) {
        return jenga(source, layers, 3, 1, 1, towers, lift);
    }

    private static int jenga(CommandSourceStack source, int layers, int length, int wide, int high, int towers, int lift) {
        if (!fits(source, 3L * layers * towers, (long) length * wide * high)) return 0;
        ServerLevel level = source.getLevel();
        int across = (int)Math.ceil(Math.sqrt(towers));
        int spacing = length + 3;
        Vec3 ahead = Vec3.directionFromRotation(0f, source.getRotation().y);
        Vec3 at = source.getPosition().add(ahead.scale(length + 12 + (across - 1) * spacing * 0.5));
        long started = System.nanoTime();
        JENGA.clear();
        int made = 0;
        for (int tower = 0; tower < towers; tower++) {
            int ax = net.minecraft.util.Mth.floor(at.x) + (tower % across - (across - 1) / 2) * spacing;
            int az = net.minecraft.util.Mth.floor(at.z) + (tower / across - (across - 1) / 2) * spacing;
            int floor = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, ax, az) + lift;
            List<long[]> rows = new ArrayList<>(layers);
            for (int layer = 0; layer < layers; layer++) {
                boolean along = layer % 2 == 0;
                long[] row = new long[3];
                for (int slot = 0; slot < 3; slot++) {
                    int sx = along ? wide : length, sz = along ? length : wide;
                    BlockState plank = (layer + slot) % 3 == 0 ? Blocks.BIRCH_PLANKS.defaultBlockState() : Blocks.OAK_PLANKS.defaultBlockState();
                    int count = sx * high * sz;
                    List<BlockState> states = new ArrayList<>(count);
                    float[] offsets = new float[count * 3];
                    int index = 0;
                    for (int x = 0; x < sx; x++) for (int y = 0; y < high; y++) for (int z = 0; z < sz; z++) {
                        states.add(plank);
                        offsets[index * 3] = x - (sx - 1) * 0.5f;
                        offsets[index * 3 + 1] = y - (high - 1) * 0.5f;
                        offsets[index * 3 + 2] = z - (sz - 1) * 0.5f;
                        index++;
                    }
                    // a plank 3 wide centres on a block and a plank 2 high on a seam, keep every block on the grid
                    float shift = (slot - 1) * wide;
                    float cx = ax + (sx % 2 == 0 ? 0f : 0.5f) + (along ? shift : 0f);
                    float cz = az + (sz % 2 == 0 ? 0f : 0.5f) + (along ? 0f : shift);
                    float cy = floor + layer * high + (high - 1) * 0.5f + 0.5f;
                    long id = KoperPhys.spawnBody(level, states, offsets, cx, cy, cz, new float[] {0f, 0f, 0f, 1f});
                    row[slot] = id;
                    if (id > 0) { FLEET.add(id); made++; }
                }
                rows.add(row);
            }
            JENGA.add(rows);
        }
        final int total = made;
        final long blocks = (long)length * wide * high * total;
        double ms = (System.nanoTime() - started) / 1.0e6;
        source.sendSuccess(() -> Component.literal(String.format("[giants] jenga of %d bodies in %d towers, %d blocks, in %.0f ms. knock brings it down", total, towers, blocks, ms)), true);
        return made;
    }

    // two planks out of the layer a quarter up, in every tower
    public static int knock(CommandSourceStack source) {
        if (JENGA.isEmpty()) {
            source.sendFailure(Component.literal("[giants] no jenga to knock"));
            return 0;
        }
        int gone = 0;
        int layer = JENGA.get(0).size() / 4;
        for (List<long[]> rows : JENGA) {
            long[] row = rows.get(rows.size() / 4);
            for (int slot = 0; slot < 2; slot++) {
                if (KoperPhys.all().containsKey(row[slot])) { KoperPhys.destroyKontraktion(source.getServer(), row[slot]); gone++; }
            }
        }
        final int taken = gone;
        source.sendSuccess(() -> Component.literal("[giants] took " + taken + " planks out of layer " + layer), true);
        return gone;
    }

    public static int clear(CommandSourceStack source) {
        int count = 0;
        for (long id : FLEET) {
            if (KoperPhys.all().containsKey(id)) { KoperPhys.destroyKontraktion(source.getServer(), id); count++; }
        }
        FLEET.clear();
        JENGA.clear();
        final int gone = count;
        source.sendSuccess(() -> Component.literal("[giants] removed " + gone), true);
        return count;
    }

    public static int stats(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal(statsLine(source.getLevel())), false);
        return 1;
    }

    public static String statsLine(ServerLevel level) { return KoperPhys.giantsStatsLine(level); }
}
