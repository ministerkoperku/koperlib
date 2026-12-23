package com.koper.koper_lib.physics;

import com.koper.koper_lib.network.KhysHullFloodPayload;
import com.koper.koper_lib.panama.KoperPhysBridge;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

// the inside of a hull is dry. KhysHullAir already knows which cells of a body water cannot reach;
// here they become something the game can ask: world water in such a cell does not exist for entities
// (walk, do not swim, do not drown), for the camera (no underwater fog) and on screen (a depth mask,
// KhysDryHullClient). the book is built once per block change, every question after that is one
// pose transform and one hash lookup, so a big ship sailing costs nothing per tick. nothing here
// rebuilds chunk meshes or touches world water.
//
// a pocket is one connected stretch of hull air. a sealed pocket (no mouth) never floods. an open one
// follows the engine's flood value and fills from the bottom up, lowest cells first.
// non-full body blocks next to the air (seats, slabs, micro pieces) count as part of their pocket:
// a player sitting in a seat cell is still inside the cabin.
public final class KhysDryHull {

    private KhysDryHull() {}

    private static final Map<Long, Book> SERVER = new ConcurrentHashMap<>();

    // set by the client module: dry under the pose entities tick in (fluid checks of the local player)
    public static volatile CellTest CLIENT_DRY = (x, y, z) -> false;

    @FunctionalInterface
    public interface CellTest { boolean dry(double x, double y, double z); }

    /** One body's dry cells, keyed by local block position. */
    public static final class Book {
        public final long body;
        final String levelKey;
        private final Long2IntOpenHashMap pocketOf;
        private final long[][] pocketCells;
        private final boolean[] pocketOpen;
        private final int[] openYs;
        // block offset = local key + shift
        public final float shiftX, shiftY, shiftZ;
        final float cx, cy, cz, radius;
        volatile float flood;

        Book(long body, String levelKey, Long2IntOpenHashMap pocketOf, long[][] pocketCells, boolean[] pocketOpen,
             int[] openYs, float shiftX, float shiftY, float shiftZ, float cx, float cy, float cz, float radius) {
            this.body = body; this.levelKey = levelKey; this.pocketOf = pocketOf; this.pocketCells = pocketCells;
            this.pocketOpen = pocketOpen; this.openYs = openYs; this.shiftX = shiftX; this.shiftY = shiftY;
            this.shiftZ = shiftZ; this.cx = cx; this.cy = cy; this.cz = cz; this.radius = radius;
        }

        public int pocketCount() { return pocketCells.length; }

        /** Local block keys (BlockPos.asLong) of one pocket, air and the thin blocks inside it. */
        public long[] pocketCells(int pocket) { return pocketCells[pocket]; }

        /** True when the pocket has a mouth above it and floods with the hull. */
        public boolean pocketOpen(int pocket) { return pocketOpen[pocket]; }

        /** Pocket holding this local key, -1 when the cell is not hull air. */
        public int pocketAt(long localKey) { return pocketOf.getOrDefault(localKey, -1); }

        public float flood() { return flood; }

        public void flood(float value) { flood = Math.clamp(value, 0f, 1f); }

        // highest local y that has taken water in the open pockets, MIN_VALUE when dry
        public int wetY() {
            float f = flood;
            if (openYs.length == 0 || f <= 0.002f) return Integer.MIN_VALUE;
            if (f >= 0.998f) return Integer.MAX_VALUE;
            int wet = Math.round(f * openYs.length);
            return wet <= 0 ? Integer.MIN_VALUE : openYs[Math.min(wet, openYs.length) - 1];
        }

        public boolean dry(long localKey) {
            int pocket = pocketOf.getOrDefault(localKey, -1);
            if (pocket < 0) return false;
            if (!pocketOpen[pocket]) return true;
            return BlockPos.getY(localKey) > wetY();
        }

        public boolean empty() { return pocketCells.length == 0; }

        /** Local key of the cell holding a point given in the body frame (block offset space). */
        public long keyAt(double lx, double ly, double lz) {
            return BlockPos.asLong((int) Math.round(lx - shiftX), (int) Math.round(ly - shiftY), (int) Math.round(lz - shiftZ));
        }

        /** Local key at a world point under a pose, or Long.MIN_VALUE when the point is past the hull. */
        public long keyAt(double x, double y, double z, float[] pos, float[] rot) {
            double dx = x - pos[0], dy = y - pos[1], dz = z - pos[2];
            double qx = -rot[0], qy = -rot[1], qz = -rot[2], qw = rot[3];
            double tx = 2 * (qy * dz - qz * dy), ty = 2 * (qz * dx - qx * dz), tz = 2 * (qx * dy - qy * dx);
            double lx = dx + qw * tx + qy * tz - qz * ty;
            double ly = dy + qw * ty + qz * tx - qx * tz;
            double lz = dz + qw * tz + qx * ty - qy * tx;
            double ex = lx - cx, ey = ly - cy, ez = lz - cz;
            if (ex * ex + ey * ey + ez * ez > radius * radius) return Long.MIN_VALUE;
            return keyAt(lx, ly, lz);
        }
    }

    /** Where a point sits: which body, which pocket. */
    public record Hit(Book book, long localKey, int pocket) {
        public boolean dry() { return book.dry(localKey); }
    }

    // ── building ────────────────────────────────────────────────────────────

    public static Book build(long body, String levelKey, KhysHullAir.Scan scan, java.util.Collection<BlockPos> blocks,
                             Predicate<BlockPos> thin, float shiftX, float shiftY, float shiftZ) {
        if (scan == null) return null;
        byte[] grid = scan.grid;
        int layer = scan.layer(), sx = scan.sx, sz = scan.sz;
        int[] label = new int[grid.length];
        Arrays.fill(label, -1);
        List<LongArrayList> cells = new ArrayList<>();
        List<Boolean> open = new ArrayList<>();
        int[] queue = new int[grid.length];
        for (int start = 0; start < grid.length; start++) {
            if (grid[start] != 0 || label[start] >= 0) continue;
            int pocket = cells.size();
            LongArrayList list = new LongArrayList();
            boolean mouth = false;
            int head = 0, tail = 0;
            queue[tail++] = start;
            label[start] = pocket;
            while (head < tail) {
                int at = queue[head++];
                list.add(BlockPos.asLong(scan.localX(at), scan.localY(at), scan.localZ(at)));
                if (at + layer < grid.length && scan.mouthAt(at + layer)) mouth = true;
                int x = at % sx, z = at / sx % sz;
                int[] next = {x > 0 ? at - 1 : -1, x < sx - 1 ? at + 1 : -1, z > 0 ? at - sx : -1,
                    z < sz - 1 ? at + sx : -1, at - layer, at + layer};
                for (int n : next) {
                    if (n < 0 || n >= grid.length || grid[n] != 0 || label[n] >= 0) continue;
                    label[n] = pocket;
                    queue[tail++] = n;
                }
            }
            cells.add(list);
            open.add(mouth);
        }
        if (cells.isEmpty()) return null;
        // thin blocks touching a pocket belong to it
        for (BlockPos p : blocks) {
            if (!thin.test(p)) continue;
            int at = scan.at(p.getX(), p.getY(), p.getZ());
            if (at < 0) continue;
            int x = at % sx, z = at / sx % sz;
            int[] next = {x > 0 ? at - 1 : -1, x < sx - 1 ? at + 1 : -1, z > 0 ? at - sx : -1,
                z < sz - 1 ? at + sx : -1, at - layer, at + layer};
            for (int n : next) {
                if (n < 0 || n >= grid.length || label[n] < 0) continue;
                cells.get(label[n]).add(p.asLong());
                break;
            }
        }
        Long2IntOpenHashMap pocketOf = new Long2IntOpenHashMap();
        pocketOf.defaultReturnValue(-1);
        long[][] pocketCells = new long[cells.size()][];
        boolean[] pocketOpen = new boolean[cells.size()];
        it.unimi.dsi.fastutil.ints.IntArrayList ys = new it.unimi.dsi.fastutil.ints.IntArrayList();
        for (int i = 0; i < cells.size(); i++) {
            pocketCells[i] = cells.get(i).toLongArray();
            pocketOpen[i] = open.get(i);
            for (long key : pocketCells[i]) {
                pocketOf.put(key, i);
                if (pocketOpen[i]) ys.add(BlockPos.getY(key));
            }
        }
        int[] openYs = ys.toIntArray();
        Arrays.sort(openYs);
        float hx = (scan.sx - 2) * 0.5f, hy = (scan.sy - 2) * 0.5f, hz = (scan.sz - 2) * 0.5f;
        float cx = scan.minX + hx - 0.5f + shiftX, cy = scan.minY + hy - 0.5f + shiftY, cz = scan.minZ + hz - 0.5f + shiftZ;
        float radius = (float) Math.sqrt(hx * hx + hy * hy + hz * hz) + 1f;
        return new Book(body, levelKey, pocketOf, pocketCells, pocketOpen, openYs, shiftX, shiftY, shiftZ, cx, cy, cz, radius);
    }

    // non-full blocks are where a player can stand inside a hull cell
    public static boolean thin(BlockState state) {
        return state != null && !state.canOcclude();
    }

    // ── server ──────────────────────────────────────────────────────────────

    static void serverPush(long body, KontraEntry data, KhysHullAir.Scan scan) {
        BlockPos first = data.blocks.isEmpty() ? null : data.blocks.keySet().iterator().next();
        float[] ref = first != null ? data.blockOffsets.get(first) : null;
        float sx = ref == null ? 0f : ref[0] - first.getX(), sy = ref == null ? 0f : ref[1] - first.getY(),
            sz = ref == null ? 0f : ref[2] - first.getZ();
        Book book = build(body, data.levelKey(), scan, data.blocks.keySet(), p -> thin(data.blocks.get(p)), sx, sy, sz);
        Book old = book == null ? SERVER.remove(body) : SERVER.put(body, book);
        if (book != null && old != null) book.flood = old.flood;
    }

    public static Book book(long body) { return SERVER.get(body); }

    public static Hit hitAt(ServerLevel level, double x, double y, double z) {
        if (SERVER.isEmpty()) return null;
        String key = KoperPhys.levelKey(level);
        for (Book book : SERVER.values()) {
            if (!key.equals(book.levelKey)) continue;
            float[] pos = KoperPhys.cachedPos(book.body), rot = KoperPhys.cachedRot(book.body);
            if (pos == null || rot == null) continue;
            long local = book.keyAt(x, y, z, pos, rot);
            if (local == Long.MIN_VALUE) continue;
            int pocket = book.pocketAt(local);
            if (pocket >= 0) return new Hit(book, local, pocket);
        }
        return null;
    }

    public static boolean dryAt(ServerLevel level, double x, double y, double z) {
        Hit hit = hitAt(level, x, y, z);
        return hit != null && hit.dry();
    }

    private static final Map<Long, Float> SENT = new ConcurrentHashMap<>();
    private static int resendIn = 0;

    // flood values from the engine, to the books and to clients. a client needs them for the same
    // question its own player asks every tick, so they go out on change and every five seconds
    public static void tick(MinecraftServer server) {
        boolean resend = --resendIn <= 0;
        if (resend) resendIn = 100;
        Map<ServerLevel, List<Object[]>> out = new java.util.HashMap<>();
        var it = SERVER.values().iterator();
        while (it.hasNext()) {
            Book book = it.next();
            KontraEntry entry = KoperPhys.all().get(book.body);
            if (entry == null) { it.remove(); SENT.remove(book.body); continue; }
            if (book.openYs.length == 0) continue;
            float[] raw = KoperPhysBridge.bodyState(entry.worldHandle(), book.body);
            if (raw != null && raw.length > 40) book.flood(raw[40]);
            Float sent = SENT.get(book.body);
            float f = book.flood;
            boolean changed = sent == null || Math.abs(sent - f) >= 1f / 64f || (f == 0f) != (sent == 0f) || (f == 1f) != (sent == 1f);
            if (!changed && !resend) continue;
            ServerLevel level = KoperPhys.levelFor(entry);
            if (level == null) continue;
            SENT.put(book.body, f);
            out.computeIfAbsent(level, k -> new ArrayList<>()).add(new Object[]{book.body, f});
        }
        for (var e : out.entrySet()) {
            List<Object[]> list = e.getValue();
            long[] ids = new long[list.size()];
            float[] floods = new float[list.size()];
            for (int i = 0; i < list.size(); i++) { ids[i] = (Long) list.get(i)[0]; floods[i] = (Float) list.get(i)[1]; }
            com.koper.koper_lib.network.KoperNetworking.broadcastToLevel(e.getKey(), new KhysHullFloodPayload(ids, floods));
        }
    }

    public static void clear() { SERVER.clear(); SENT.clear(); }
}
