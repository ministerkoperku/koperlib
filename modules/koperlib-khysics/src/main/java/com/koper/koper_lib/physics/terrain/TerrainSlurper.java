package com.koper.koper_lib.physics.terrain;

import com.koper.koper_lib.physics.scope.KhysScope;
import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

// feeds the Rust section terrain: polls what physics wants, reads 16^3 occupancy off the chunk,
// ships it as a 512-byte bitset. budgeted per tick so a monster kontra can't stall the server.
// replaces the old O(r^3) scan bubble — no radius cap, only touched sections ever re-mesh.
public final class TerrainSlurper {

    private TerrainSlurper() {}

    private static final int WANT_BUF_SECTIONS = 8192;
    private static final int UPLOAD_BUDGET_PER_TICK = 32;
    private static final int[] WANT_BUFFER = new int[WANT_BUF_SECTIONS * 3];
    private static final Map<ServerLevel, Map<Long, Integer>> COLLISION_SUPPRESSIONS =
        Collections.synchronizedMap(new WeakHashMap<>());

    // A fixed joint can live inside a thin world block. The section mesh only knows occupied
    // cells, so addons can temporarily remove that one cell from Rapier terrain while keeping
    // the real Minecraft block in place as the visible mount.
    public static void suppressBlockCollision(ServerLevel level, BlockPos pos) {
        Map<Long, Integer> levelSuppressions = COLLISION_SUPPRESSIONS.computeIfAbsent(
            level, ignored -> new ConcurrentHashMap<>());
        int count = levelSuppressions.merge(pos.asLong(), 1, Integer::sum);
        if (count != 1) return;
        long wh = KoperPhys.worldHandleIfKontras(level);
        if (wh > 0)
            KoperPhysBridge.setTerrainBlock(wh, pos.getX(), pos.getY(), pos.getZ(), false);
    }

    public static void restoreBlockCollision(ServerLevel level, BlockPos pos) {
        Map<Long, Integer> levelSuppressions = COLLISION_SUPPRESSIONS.get(level);
        if (levelSuppressions == null) return;
        long key = pos.asLong();
        Integer count = levelSuppressions.get(key);
        if (count == null) return;
        if (count > 1) {
            levelSuppressions.put(key, count - 1);
            return;
        }
        levelSuppressions.remove(key);
        if (levelSuppressions.isEmpty()) COLLISION_SUPPRESSIONS.remove(level);
        long wh = KoperPhys.worldHandleIfKontras(level);
        if (wh > 0) {
            // the REAL block. level.getBlockState serves a kontra's own block in an air cell it sits
            // over, so ending a suppression right after the wand (the bearing just left the world,
            // the new body sits exactly there) wrote that body's bearing into the terrain as solid:
            // its wheel, which lives in that cell by design, was stuck in stone and the car never moved
            BlockState state = KoperPhys.realBlockState(level, pos);
            sendBlock(level, wh, pos, state);
        }
    }

    public static boolean isBlockCollisionSuppressed(ServerLevel level, BlockPos pos) {
        Map<Long, Integer> levelSuppressions = COLLISION_SUPPRESSIONS.get(level);
        return levelSuppressions != null && levelSuppressions.containsKey(pos.asLong());
    }

    // once per server tick per physics world that has live kontras
    public static void pump(ServerLevel level, long worldHandle) {
        // big enough that chunks nobody loaded can't fill the list and starve the ones that are there.
        // kept between ticks, this runs every tick for a list that is empty most of them
        int[] buf = WANT_BUFFER;
        int count = KoperPhysBridge.wantedSections(worldHandle, buf, WANT_BUF_SECTIONS);
        if (count <= 0) return;
        // a titan wants hundreds of sections at once and waits for all of them
        int budget = Math.clamp(count / 8, UPLOAD_BUDGET_PER_TICK, 256);
        var terrainScan = KhysScope.TERRAIN_SCAN.enter();
        try {
            int uploaded = 0;
            for (int i = 0; i < count && uploaded < budget; i++) {
                if (uploadSection(level, worldHandle, buf[i * 3], buf[i * 3 + 1], buf[i * 3 + 2])) uploaded++;
            }
        } finally {
            terrainScan.close();
        }
    }

    // synchronous, unbudgeted upload of every section overlapping the given block box (+pad below).
    // called right before a spawn cmd so the body NEVER steps without its floor — same cmd queue,
    // uploads land first.
    // 32^3 sections: a body about 500 blocks across. priming is synchronous on the server thread
    private static final long MAX_PRIME_SECTIONS = 32_768L;

    public static void primeArea(ServerLevel level, long worldHandle,
                                 int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        int pad = 4;
        int sx0 = (minX - pad) >> 4, sx1 = (maxX + pad) >> 4;
        int sy0 = (minY - pad - 16) >> 4, sy1 = (maxY + pad) >> 4; // extra section straight down
        int sz0 = (minZ - pad) >> 4, sz1 = (maxZ + pad) >> 4;
        long sections = (long) (sx1 - sx0 + 1) * (sy1 - sy0 + 1) * (sz1 - sz0 + 1);
        // a body never spans more than its grid; anything bigger is a broken box, and walking it
        // synchronously hung the server for good (a 40 million block box from a bad save)
        if (sections <= 0 || sections > MAX_PRIME_SECTIONS) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[TerrainSlurper] refused to prime {} terrain sections for box "
                + "({}, {}, {}) .. ({}, {}, {}): the body will stream its terrain normally", sections, minX, minY, minZ, maxX, maxY, maxZ,
                new Throwable("oversized prime"));
            return;
        }
        var terrainScan = KhysScope.TERRAIN_SCAN.enter();
        try {
            for (int sx = sx0; sx <= sx1; sx++)
                for (int sy = sy0; sy <= sy1; sy++)
                    for (int sz = sz0; sz <= sz1; sz++)
                        uploadSection(level, worldHandle, sx, sy, sz);
        } finally {
            terrainScan.close();
        }
    }

    // relay a single block flip from the block-change mixin — Rust ignores uncached sections
    public static void blockChanged(ServerLevel level, BlockPos pos, BlockState state) {
        long wh = KoperPhys.worldHandleIfKontras(level);
        if (wh <= 0) return;
        sendBlock(level, wh, pos, state);
        KoperPhysBridge.setFluidBlock(wh, pos.getX(), pos.getY(), pos.getZ(), isWet(state));
        float[] surface = isSolid(level, pos, state) ? surface(state) : null;
        if (surface != null) KoperPhysBridge.setTerrainMaterial(wh, pos.getX(), pos.getY(), pos.getZ(), surface[0], surface[1]);
        else KoperPhysBridge.setTerrainMaterial(wh, pos.getX(), pos.getY(), pos.getZ(), Float.NaN, Float.NaN);
    }

    // [friction, restitution] of a world block a body would feel (ice, slime, honey), null for plain ground
    private static float[] surface(BlockState state) {
        var props = com.koper.koper_lib.physics.weight.KhysWeightBook.get(state);
        if (!com.koper.koper_lib.physics.weight.KhysBlockSurface.special(props.friction(), props.restitution())) return null;
        return new float[]{ props.friction(), props.restitution() };
    }

    private static boolean uploadSection(ServerLevel level, long wh, int sx, int sy, int sz) {
        int minY = level.getMinY(), maxY = level.getMaxY();
        int baseY = sy << 4;
        if (baseY + 15 < minY || baseY > maxY) {
            // out of the build range → forever air. upload zeros so Rust stops asking
            KoperPhysBridge.uploadSection(wh, sx, sy, sz, new long[64]);
            return true;
        }
        // not hasChunk + getChunk: a chunk still being generated "exists", and getChunk then parks
        // the server thread until it is finished. flying into new land hung the game for 1.5 s
        LevelChunk chunk = level.getChunkSource().getChunkNow(sx, sz);
        if (chunk == null) return false; // unloaded or unfinished — physics will keep wanting it, fine

        var section = chunk.getSection(chunk.getSectionIndexFromSectionY(sy));
        // once per section, not per block: the outer map is synchronized and was 1.2 % of the server
        // thread through 4096 lookups a section. null = nothing suppressed in this level
        Map<Long, Integer> suppressed = COLLISION_SUPPRESSIONS.get(level);
        SectionScan scan = scan(section, level, sx, sy, sz, minY, maxY, suppressed);
        // solids FIRST, fluids right behind — Rust drops fluid bits for sections it doesn't know yet.
        // always send the fluid set (even empty): a re-upload must clear stale water, Rust keeps
        // the old bits otherwise
        KoperPhysBridge.uploadSectionShaped(wh, sx, sy, sz, scan.bits(), scan.partial(), scan.boxes());
        KoperPhysBridge.uploadSectionFluids(wh, sx, sy, sz, scan.wet());
        KoperPhysBridge.uploadSectionMaterials(wh, sx, sy, sz, scan.surfaces());
        if (scan.anyWet() && com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Slurp] wet section {},{},{}", sx, sy, sz);
        return true;
    }

    // what one 16^3 section looks like to the physics: solid cubes, partial blocks with their boxes
    // (7 floats: cell index + min/max), water, and ice/slime/honey (3 floats: cell index, friction, restitution)
    public record SectionScan(long[] bits, long[] partial, float[] boxes, long[] wet, float[] surfaces, boolean anyWet) {}

    // what a block state means to the terrain, worked out once per state instead of once per block.
    // solid ignores suppression: that one is per position and checked per cell
    private record StateClass(boolean solid, boolean wet, float[] boxes, float[] surface) {
        boolean plainCube() { return solid && !wet && boxes == null && surface == null; }
        boolean nothing() { return !solid && !wet; }
    }

    private static final StateClass AIR_CLASS = new StateClass(false, false, null, null);

    // the shape comes from the 2-arg getCollisionShape, which serves the state's own cache and never
    // reads level or pos unless the block has a dynamic shape. those (bamboo, scaffolding, mod blocks
    // that look at their neighbours) are classified per cell and never memoised
    private static StateClass classify(BlockGetter level, BlockPos pos, BlockState bs) {
        if (bs.isAir()) return AIR_CLASS;
        boolean wet = isWet(bs);
        var shape = bs.getCollisionShape(level, pos);
        boolean solid = !bs.getFluidState().isSource() && !shape.isEmpty();
        if (!solid) return wet ? new StateClass(false, true, null, null) : AIR_CLASS;
        return new StateClass(true, wet, partialBoxes(shape), surface(bs));
    }

    private static boolean positionFree(BlockState bs) {
        return !bs.getBlock().hasDynamicShape();
    }

    // pure, so the probe can hold it against the old per-block walk without a server
    public static SectionScan scan(LevelChunkSection section, BlockGetter level, int sx, int sy, int sz,
                                   int minY, int maxY, Map<Long, Integer> suppressed) {
        long[] bits = new long[64];
        long[] partial = new long[64];
        long[] wet  = new long[64]; // water occupancy rides along — buoyancy reads these
        if (section.hasOnlyAir()) return new SectionScan(bits, partial, new float[0], wet, new float[0], false);
        int baseY = sy << 4;
        int bx = sx << 4, bz = sz << 4;
        var pos = new BlockPos.MutableBlockPos(bx, baseY, bz);
        boolean noSuppression = suppressed == null || suppressed.isEmpty();

        // one pass over the palette, not the blocks. a section of stone, ores and dirt is all plain
        // cubes, a section of sky and grass tufts is all nothing: neither needs the 4096 block walk.
        // a saved chunk comes back with a packed palette (only states it holds); a section generated
        // this session can still list the air it was filled over and then takes the walk.
        // maybeHas answers true early for the global palette and then we just walk
        var memo = new Reference2ObjectOpenHashMap<BlockState, StateClass>();
        boolean[] mixed = {false};
        boolean listed = !section.maybeHas(bs -> {
            if (!positionFree(bs)) { mixed[0] = true; return true; }
            if (!memo.containsKey(bs)) memo.put(bs, classify(level, pos, bs));
            return false;
        });
        if (listed && !mixed[0]) {
            boolean allNothing = true, allCubes = true;
            for (StateClass c : memo.values()) {
                if (!c.nothing()) allNothing = false;
                if (!c.plainCube()) allCubes = false;
            }
            if (allNothing) return new SectionScan(bits, partial, new float[0], wet, new float[0], false);
            if (allCubes) {
                int ly0 = Math.max(0, minY - baseY), ly1 = Math.min(15, maxY - baseY);
                // 256 cells a row of 4 longs: rows inside the build range are all ones
                for (int ly = ly0; ly <= ly1; ly++) for (int w = 0; w < 4; w++) bits[ly * 4 + w] = -1L;
                if (!noSuppression) {
                    for (Long key : suppressed.keySet()) {
                        int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
                        if (x >> 4 != sx || y >> 4 != sy || z >> 4 != sz) continue;
                        int idx = ((y & 15) * 16 + (z & 15)) * 16 + (x & 15);
                        bits[idx >> 6] &= ~(1L << (idx & 63));
                    }
                }
                return new SectionScan(bits, partial, new float[0], wet, new float[0], false);
            }
        }

        float[] boxes = new float[0];
        int boxCount = 0;
        boolean anyWet = false;
        float[] surfaces = new float[0]; // ice/slime/honey, 3 floats each
        int surfaceCount = 0;
        BlockState lastState = null;
        StateClass lastClass = AIR_CLASS;
        for (int ly = 0; ly < 16; ly++) {
            int wy = baseY + ly;
            if (wy < minY || wy > maxY) continue;
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    // straight from the section we already hold: chunk.getBlockState redid the bounds
                    // and section lookup for each of the 4096 blocks
                    BlockState bs = section.getBlockState(lx, ly, lz);
                    StateClass c;
                    if (bs == lastState) c = lastClass;
                    else if (positionFree(bs)) {
                        c = memo.get(bs);
                        if (c == null) { c = classify(level, pos, bs); memo.put(bs, c); }
                        lastState = bs; lastClass = c;
                    } else {
                        c = classify(level, pos.set(bx + lx, wy, bz + lz), bs);
                    }
                    if (c.nothing()) continue;
                    int idx = (ly * 16 + lz) * 16 + lx;
                    if (c.wet()) { wet[idx >> 6] |= 1L << (idx & 63); anyWet = true; }
                    if (!c.solid()) continue;
                    if (!noSuppression && suppressed.containsKey(BlockPos.asLong(bx + lx, wy, bz + lz))) continue;
                    float[] surface = c.surface();
                    if (surface != null) {
                        if ((surfaceCount + 1) * 3 > surfaces.length)
                            surfaces = java.util.Arrays.copyOf(surfaces, Math.max(48, surfaces.length * 2));
                        surfaces[surfaceCount * 3] = idx;
                        surfaces[surfaceCount * 3 + 1] = surface[0];
                        surfaces[surfaceCount * 3 + 2] = surface[1];
                        surfaceCount++;
                    }
                    float[] own = c.boxes();
                    if (own == null) { bits[idx >> 6] |= 1L << (idx & 63); continue; }
                    partial[idx >> 6] |= 1L << (idx & 63);
                    int count = own.length / 6;
                    if ((boxCount + count) * 7 > boxes.length)
                        boxes = java.util.Arrays.copyOf(boxes, Math.max(boxes.length * 2, (boxCount + count) * 7 + 64));
                    for (int b = 0; b < count; b++) {
                        int at = (boxCount + b) * 7;
                        boxes[at] = idx;
                        System.arraycopy(own, b * 6, boxes, at + 1, 6);
                    }
                    boxCount += count;
                }
            }
        }
        return new SectionScan(bits, partial, java.util.Arrays.copyOf(boxes, boxCount * 7), wet,
            java.util.Arrays.copyOf(surfaces, surfaceCount * 3), anyWet);
    }

    private static void sendBlock(ServerLevel level, long wh, BlockPos pos, BlockState state) {
        boolean solid = isSolid(level, pos, state);
        float[] own = solid ? partialBoxes(level, pos, state) : null;
        if (own == null) {
            KoperPhysBridge.setTerrainBlockShaped(wh, pos.getX(), pos.getY(), pos.getZ(), solid, new float[0]);
            return;
        }
        float[] boxes = new float[own.length / 6 * 7];
        for (int b = 0; b < own.length / 6; b++) System.arraycopy(own, b * 6, boxes, b * 7 + 1, 6);
        KoperPhysBridge.setTerrainBlockShaped(wh, pos.getX(), pos.getY(), pos.getZ(), true, boxes);
    }

    // past this many boxes a block stays a whole cube. stairs are 2, a fence 1 to 3
    private static final int MAX_PARTIAL_BOXES = 16;

    // the real collision boxes of a block that is not a whole cube, 6 floats each (min, max inside the
    // block), or null for a whole cube. a slab sent as a cube was a full block step for every wheel
    private static float[] partialBoxes(ServerLevel level, BlockPos pos, BlockState bs) {
        return partialBoxes(bs.getCollisionShape(level, pos));
    }

    private static float[] partialBoxes(net.minecraft.world.phys.shapes.VoxelShape shape) {
        if (shape == net.minecraft.world.phys.shapes.Shapes.block()
            || net.minecraft.world.level.block.Block.isShapeFullBlock(shape)) return null;
        var aabbs = shape.toAabbs();
        if (aabbs.isEmpty() || aabbs.size() > MAX_PARTIAL_BOXES) return null;
        float[] out = new float[aabbs.size() * 6];
        for (int i = 0; i < aabbs.size(); i++) {
            var a = aabbs.get(i);
            out[i * 6] = (float)a.minX; out[i * 6 + 1] = (float)a.minY; out[i * 6 + 2] = (float)a.minZ;
            out[i * 6 + 3] = (float)a.maxX; out[i * 6 + 4] = (float)a.maxY; out[i * 6 + 5] = (float)a.maxZ;
        }
        return out;
    }

    private static boolean isSolid(ServerLevel level, BlockPos pos, BlockState bs) {
        return isSolid(level, pos, bs, COLLISION_SUPPRESSIONS.get(level));
    }

    // air first, it's most of every section and costs a field read
    private static boolean isSolid(ServerLevel level, BlockPos pos, BlockState bs, Map<Long, Integer> suppressed) {
        return !bs.isAir()
            && (suppressed == null || !suppressed.containsKey(pos.asLong()))
            && !bs.getFluidState().isSource()
            && !bs.getCollisionShape(level, pos).isEmpty();
    }

    // flowing counts too — a boat in a river edge cell should still get pushed up a bit
    private static boolean isWet(BlockState bs) {
        return !bs.getFluidState().isEmpty();
    }
}
