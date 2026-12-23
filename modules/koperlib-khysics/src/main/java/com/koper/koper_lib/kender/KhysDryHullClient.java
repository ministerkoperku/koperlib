package com.koper.koper_lib.kender;

import com.koper.koper_lib.network.KhysHullFloodPayload;
import com.koper.koper_lib.physics.KhysDryHull;
import com.koper.koper_lib.physics.KhysHullAir;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import org.joml.Quaternionf;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Client hull pockets are built from the synced body blocks. The mask clips the world's water
// faces against the rendered hull pose, then submits the pieces in vanilla's depth-only pass.
public final class KhysDryHullClient {

    private KhysDryHullClient() {}

    private static final class Entry {
        KenderClientState.KontraRenderData data;
        int version;
        long builtNs;
        KhysDryHull.Book book;
        final KhysHullWaterMask waterMask = new KhysHullWaterMask();
        int maskQuads;
        long maskTick = Long.MIN_VALUE;
        KhysDryHull.Book maskBook;
        boolean[] submerged = new boolean[0];
        long submergedTick = Long.MIN_VALUE;
        KhysDryHull.Book submergedBook;
    }

    // A/B switch for screenshots and bug hunts: false draws world water inside hulls again
    public static volatile boolean maskOn = true;

    private static final Map<Long, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static final Map<Long, Float> FLOODS = new ConcurrentHashMap<>();
    // a stretch of placements rebuilds a body every click; the old book keeps answering meanwhile
    private static final long REBUILD_GAP_NS = 150_000_000L;

    public static void init() {
        KhysDryHull.CLIENT_DRY = KhysDryHullClient::dryForEntities;
    }

    public static void flood(KhysHullFloodPayload payload) {
        for (int i = 0; i < payload.bodies().length; i++) {
            FLOODS.put(payload.bodies()[i], payload.floods()[i]);
            Entry e = ENTRIES.get(payload.bodies()[i]);
            if (e != null && e.book != null) e.book.flood(payload.floods()[i]);
        }
    }

    public static void clear() { ENTRIES.clear(); FLOODS.clear(); }

    static KhysDryHull.Book book(KenderClientState.KontraRenderData k) {
        Entry e = ENTRIES.computeIfAbsent(k.id, id -> new Entry());
        if (e.data == k && e.version == k.shapeVersion) return e.book;
        long now = System.nanoTime();
        if (e.data != null && now - e.builtNs < REBUILD_GAP_NS) return e.book;
        e.data = k;
        e.version = k.shapeVersion;
        e.builtNs = now;
        e.book = build(k);
        if (e.book != null) e.book.flood(FLOODS.getOrDefault(k.id, 0f));
        return e.book;
    }

    private static KhysDryHull.Book build(KenderClientState.KontraRenderData k) {
        if (k.offsets.length < 3 || k.localMap.size() < 5) return null;
        var blocks = new java.util.ArrayList<>(k.localMap.keySet());
        KhysHullAir.Scan scan = KhysHullAir.scan(k.id, blocks);
        if (scan == null) return null;
        float sx = k.offsets[0] - k.locals[0], sy = k.offsets[1] - k.locals[1], sz = k.offsets[2] - k.locals[2];
        return KhysDryHull.build(k.id, null, scan, blocks, p -> KhysDryHull.thin(k.localMap.get(p)), sx, sy, sz);
    }

    private static void prune() {
        ENTRIES.keySet().removeIf(id -> KenderClientState.getById(id) == null);
        FLOODS.keySet().removeIf(id -> KenderClientState.getById(id) == null);
    }

    // the local player's own fluid check, under the pose of the tick it moves in
    public static boolean dryForEntities(double x, double y, double z) {
        if (KenderClientState.isEmpty()) return false;
        for (var k : KenderBodyBuckets.near(x, y, z)) {
            KhysDryHull.Book book = book(k);
            if (book == null) continue;
            float[] p = KenderClientState.phasePos(k), r = KenderClientState.phaseRot(k);
            if (p == null || r == null) continue;
            long key = book.keyAt(x, y, z, p, r);
            if (key != Long.MIN_VALUE && book.dry(key)) return true;
        }
        return false;
    }

    // the last time the camera stood in a dry pocket, and why it left one: a blink of underwater fog in a dry
    // cabin is reported once a second with the reason, so the next one shows what flipped
    private static long cameraDryNs;
    private static long cameraWarnNs;

    /** 0: not in a dry hull. 1: dry, the pocket reaches out of the water. 2: dry, the pocket is all under water. */
    public static int cameraState(double x, double y, double z) {
        int state = cameraStateRaw(x, y, z);
        long now = System.nanoTime();
        if (state != 0) cameraDryNs = now;
        else if (now - cameraDryNs < 300_000_000L && now - cameraWarnNs > 1_000_000_000L) {
            cameraWarnNs = now;
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[DryHull] camera left a dry pocket for a moment (underwater fog blinks): {} {}",
                    describe(x, y, z), renderCells(x, y, z, now));
        }
        return state;
    }

    // the cell the camera falls in under the drawn pose, which cameraState uses (describe uses the tick pose)
    private static String renderCells(double x, double y, double z, long now) {
        StringBuilder out = new StringBuilder();
        for (var k : KenderClientState.all()) {
            KhysDryHull.Book book = book(k);
            float[] p = KenderClientState.renderPos(k, now), r = KenderClientState.renderRot(k, now);
            if (book == null || p == null || r == null) continue;
            long key = book.keyAt(x, y, z, p, r);
            if (key == Long.MIN_VALUE) continue;
            BlockPos local = BlockPos.of(key);
            out.append(String.format(java.util.Locale.ROOT, "[drawn: body %d local %d %d %d pocket %d dry %s block %s]",
                k.id, local.getX(), local.getY(), local.getZ(), book.pocketAt(key), book.dry(key), k.localMap.get(local)));
        }
        return out.isEmpty() ? "[drawn: no hull]" : out.toString();
    }

    private static int cameraStateRaw(double x, double y, double z) {
        if (KenderClientState.isEmpty()) return 0;
        long now = System.nanoTime();
        Level level = Minecraft.getInstance().level;
        for (var k : KenderClientState.all()) {
            KhysDryHull.Book book = book(k);
            if (book == null) continue;
            float[] p = KenderClientState.renderPos(k, now), r = KenderClientState.renderRot(k, now);
            if (p == null || r == null) continue;
            long key = book.keyAt(x, y, z, p, r);
            if (key == Long.MIN_VALUE || !book.dry(key)) continue;
            int pocket = book.pocketAt(key);
            return level != null && submerged(level, k, book, pocket, p, r) ? 2 : 1;
        }
        return 0;
    }

    // the cells right above a pocket's top layer (past the hull's own blocks) all in world water, looked
    // up again twice a second
    private static boolean submerged(Level level, KenderClientState.KontraRenderData k, KhysDryHull.Book book, int pocket,
                                     float[] p, float[] r) {
        Entry e = ENTRIES.get(k.id);
        if (e == null || pocket < 0) return false;
        long tick = level.getGameTime();
        if (e.submergedBook != book || tick - e.submergedTick >= 10 || e.submerged.length != book.pocketCount()) {
            boolean[] out = new boolean[book.pocketCount()];
            for (int i = 0; i < out.length; i++) {
                long[] cells = book.pocketCells(i);
                int top = Integer.MIN_VALUE;
                for (long c : cells) top = Math.max(top, BlockPos.getY(c));
                int checked = 0;
                boolean all = true;
                for (long c : cells) {
                    if (BlockPos.getY(c) != top) continue;
                    BlockPos up = BlockPos.of(c).above();
                    for (int s = 0; s < 8 && k.localMap.containsKey(up); s++) up = up.above();
                    if (!water(level, world(book, BlockPos.asLong(up.getX(), up.getY(), up.getZ()), p, r))) { all = false; break; }
                    if (++checked >= 16) break;
                }
                out[i] = all && checked > 0;
            }
            e.submerged = out;
            e.submergedTick = tick;
            e.submergedBook = book;
        }
        return pocket < e.submerged.length && e.submerged[pocket];
    }

    private static boolean water(Level level, BlockPos pos) {
        return level.getFluidState(pos).is(FluidTags.WATER);
    }

    private static BlockPos world(KhysDryHull.Book book, long key, float[] p, float[] r) {
        double x = BlockPos.getX(key) + book.shiftX, y = BlockPos.getY(key) + book.shiftY, z = BlockPos.getZ(key) + book.shiftZ;
        double qx = r[0], qy = r[1], qz = r[2], qw = r[3];
        double tx = 2 * (qy * z - qz * y), ty = 2 * (qz * x - qx * z), tz = 2 * (qx * y - qy * x);
        return BlockPos.containing(x + qw * tx + qy * tz - qz * ty + p[0],
            y + qw * ty + qz * tx - qx * tz + p[1],
            z + qw * tz + qx * ty - qy * tx + p[2]);
    }

    // what the books say about a world point, for logs and omni reports
    public static String describe(double x, double y, double z) {
        StringBuilder out = new StringBuilder();
        for (var k : KenderClientState.all()) {
            KhysDryHull.Book book = book(k);
            if (book == null) continue;
            float[] p = KenderClientState.phasePos(k), r = KenderClientState.phaseRot(k);
            if (p == null || r == null) continue;
            long key = book.keyAt(x, y, z, p, r);
            if (key == Long.MIN_VALUE) continue;
            BlockPos local = BlockPos.of(key);
            Entry e = ENTRIES.get(k.id);
            out.append(String.format(java.util.Locale.ROOT, "[body %d local %d %d %d pocket %d dry %s flood %.2f block %s mask quads %d]",
                k.id, local.getX(), local.getY(), local.getZ(), book.pocketAt(key), book.dry(key), book.flood(),
                k.localMap.get(local), e == null ? 0 : e.maskQuads));
        }
        return out.isEmpty() ? "[no hull]" : out.toString();
    }

    /** Mask quads a body draws right now, for tests. */
    public static int maskQuads(long body) {
        Entry e = ENTRIES.get(body);
        return e == null ? 0 : e.maskQuads;
    }

    private static int pruneIn = 0;

    // one body's mask, under the pose it is drawn with. rx/ry/rz: body origin minus camera
    static void submitMask(SubmitNodeCollector collector, PoseStack poseStack, KenderClientState.KontraRenderData k,
                           float x, float y, float z,
                           double rx, double ry, double rz, Quaternionf rot) {
        if (++pruneIn > 600) { pruneIn = 0; prune(); }
        if (!maskOn) return;
        KhysDryHull.Book book = book(k);
        if (book == null) return;
        Entry e = ENTRIES.get(k.id);
        var level = Minecraft.getInstance().level;
        if (e == null || level == null) return;
        long tick = level.getGameTime();
        if (e.maskBook != book || tick - e.maskTick >= 2) {
            e.waterMask.collect(level, book, x, y, z, rot);
            e.maskBook = book;
            e.maskTick = tick;
        }
        float[] surface = e.waterMask.clipped(book, k.localMap, x, y, z, rot, rx, ry, rz);
        e.maskQuads = surface.length / 12;
        if (surface.length == 0) return;
        poseStack.pushPose();
        poseStack.translate(rx, ry, rz);
        poseStack.rotate(rot);
        collector.submitCustomGeometry(poseStack, RenderTypes.waterMask(), (pose, consumer) -> emitMask(pose, consumer, surface));
        poseStack.popPose();
    }

    private static void emitMask(PoseStack.Pose pose, com.mojang.blaze3d.vertex.VertexConsumer consumer, float[] quads) {
        // The surface can be seen from either side.
        for (int q = 0; q < quads.length; q += 12) {
            for (int c = 0; c < 4; c++)
                consumer.addVertex(pose, quads[q + c * 3], quads[q + c * 3 + 1], quads[q + c * 3 + 2]);
            for (int c = 3; c >= 0; c--)
                consumer.addVertex(pose, quads[q + c * 3], quads[q + c * 3 + 1], quads[q + c * 3 + 2]);
        }
    }

}
