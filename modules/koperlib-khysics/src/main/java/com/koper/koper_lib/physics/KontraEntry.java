package com.koper.koper_lib.physics;

import com.mojang.math.OctahedralGroup;
import com.koper.koper_lib.physics.shape.KhysShapeCache;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.*;

// all data for one live kontraktion — physics + render state
public class KontraEntry {

    private final String levelKey;
    private final long worldHandle;

    // resting on the world grid (Rust align-assist finished) — while true this kontra is
    // exposed to vanilla as REAL solid blocks instead of the SAT pushout
    public volatile boolean aligned = false;
    private OctahedralGroup alignedRotation = OctahedralGroup.IDENTITY;
    // null = follow the global default from khysics.json, set only by /koperlib physics aero <id>
    private volatile AeroMode aeroOverride = null;

    // local BlockPos (rounded offset from centroid) → state
    public final Map<BlockPos, BlockState> blocks;
    // local BlockPos → exact float offset [ox,oy,oz] (sub-block precision for restore/render)
    public final Map<BlockPos, float[]> blockOffsets;

    // render arrays — flat [ox,oy,oz per block], states parallel
    private float[] currentOffsets;
    private final List<BlockState> currentStates;

    public final Map<BlockPos, BlockEntity> blockEntities;
    public final Map<BlockPos, net.minecraft.nbt.CompoundTag> localData;
    // what each cell's local data last meant to physics (KoperPhys.localDataChanged): a change that
    // leaves it alone, a burner's fuel count every tick, skips the whole-body material and buoyancy push
    public final Map<BlockPos, Object> physicsSignatures = new java.util.concurrent.ConcurrentHashMap<>();
    // whatever addons want remembered about the whole body (KhysBody.stash). saved in kontras.bin
    public final net.minecraft.nbt.CompoundTag stash = new net.minecraft.nbt.CompoundTag();
    // no stored shape map anymore. it used to be filled at every write site and every new local-data
    // write site was one more place to forget, so micro blocks kept a stale shape. resolve it live.

    // THE world→kontra remap guarantee: local BlockPos → the world BlockPos this block was
    // assembled from. addons use it to move their own connection graphs onto the body. it is
    // persisted and carried through splits because a connector endpoint must survive restarts.
    public final Map<BlockPos, BlockPos> assembledFrom = new LinkedHashMap<>();

    // world pos this block came from at assembly, or null for a block added on the live grid
    public BlockPos originWorldPos(BlockPos local) { return assembledFrom.get(local); }
    // reverse lookup — which local slot did this world block become
    public BlockPos localForWorld(BlockPos worldPos) {
        for (var e : assembledFrom.entrySet()) if (e.getValue().equals(worldPos)) return e.getKey();
        return null;
    }

    // bounding sphere radius from centroid — used for fast coarse collision reject
    // updated whenever blocks are added/removed so we don't recompute every tick
    public float cachedRadius = 2f;

    // world-cell(asLong) → state, valid only for the exact transform it was built with. a resting
    // aligned kontra rebuilds this once and every collision query after that is a hashmap hit
    private volatile Map<Long, BlockState> solidCells;
    private volatile float[] solidStamp;
    private volatile it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> logicCells = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private volatile it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockPos> logicOwners = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> logicCellScratch = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockPos> logicOwnerScratch = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet logicChanged = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private final float[] logicStamp = new float[7];
    private volatile boolean logicStampValid;
    private boolean logicStampAligned;

    // a giant in motion has no world cells, see KoperPhys.parkLogic
    public boolean logicParked;
    void forgetLogicCells() {
        logicCells.clear();
        logicOwners.clear();
        logicCellScratch.clear();
        logicOwnerScratch.clear();
        logicStampValid = false;
    }
    public it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> logicCells() { return logicCells; }
    public BlockPos logicOwner(long cell) { return logicOwners.get(cell); }
    public it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockPos> logicOwners() { return logicOwners; }
    public it.unimi.dsi.fastutil.longs.LongOpenHashSet logicChangedCells() { return logicChanged; }
    public void invalidateLogicCells() { if (!editsCellByCell()) logicStampValid = false; }

    // ---- giants: edits touch one cell, not the whole body
    // from here up an edit is a single write to each book instead of a rebuild of it. below this line
    // everything rebuilds like it always did, there it costs nothing and the exact old behaviour stays
    public static final int GIANT_BLOCKS = 2048;
    public boolean isGiant() { return blocks.size() >= GIANT_BLOCKS; }
    private boolean editsCellByCell() { return blocks != null && isGiant(); }

    // blocks around a point of the body, for whoever has one entity and one small box to test. walking the
    // cells of the box beats walking all 200 000 blocks, up to a box of about 48 blocks a side
    public interface CellVisitor { void visit(BlockPos local, float[] offset); }
    private static final double CELL_WALK_REACH = 24.0;

    public void forEachBlockNear(double x, double y, double z, double reach, CellVisitor visitor) {
        forEachBlockIn(x - reach, y - reach, z - reach, x + reach, y + reach, z + reach, visitor);
    }

    public void forEachBlockIn(double minX, double minY, double minZ, double maxX, double maxY, double maxZ, CellVisitor visitor) {
        boolean walk = isGiant() && maxX - minX <= CELL_WALK_REACH * 2 && maxY - minY <= CELL_WALK_REACH * 2
            && maxZ - minZ <= CELL_WALK_REACH * 2;
        if (!walk) {
            for (var entry : blockOffsets.entrySet()) if (entry.getValue() != null) visitor.visit(entry.getKey(), entry.getValue());
            return;
        }
        // local keys sit within a block of their offsets, whatever fraction this body's centroid had
        int x0 = (int)Math.floor(minX) - 1, y0 = (int)Math.floor(minY) - 1, z0 = (int)Math.floor(minZ) - 1;
        int x1 = (int)Math.ceil(maxX) + 1, y1 = (int)Math.ceil(maxY) + 1, z1 = (int)Math.ceil(maxZ) + 1;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int cx = x0; cx <= x1; cx++) for (int cy = y0; cy <= y1; cy++) for (int cz = z0; cz <= z1; cz++) {
            float[] offset = blockOffsets.get(at.set(cx, cy, cz));
            if (offset != null) visitor.visit(at, offset);
        }
    }

    // the block whose cube holds the middle of this world cell, null when none does. rounding the point to a
    // key looked right and was not: a body two blocks wide has its blocks at half offsets, so a drift of
    // 5e-6 rounded to the block next door or to none at all
    public BlockPos localAt(BlockPos world, float[] pos, float[] rot) {
        float dx = world.getX() + 0.5f - pos[0], dy = world.getY() + 0.5f - pos[1], dz = world.getZ() + 0.5f - pos[2];
        float far = cachedRadius + 1f;
        if (dx * dx + dy * dy + dz * dz > far * far) return null;
        var p = new org.joml.Quaternionf(rot[0], rot[1], rot[2], rot[3]).conjugate().transform(new org.joml.Vector3f(dx, dy, dz));
        BlockPos[] best = {null};
        float[] nearest = {Float.MAX_VALUE};
        forEachBlockNear(p.x, p.y, p.z, 1, (local, off) -> {
            float x = Math.abs(off[0] - p.x), y = Math.abs(off[1] - p.y), z = Math.abs(off[2] - p.z);
            float d = x * x + y * y + z * z;
            if (Math.max(x, Math.max(y, z)) > 0.501f || d >= nearest[0] || !blocks.containsKey(local)) return;
            nearest[0] = d;
            best[0] = local.immutable();
        });
        return best[0];
    }

    // the flat arrays exist for the few callers that want them. rebuilt when one of them asks
    private boolean renderStale;
    void markRenderStale() { renderStale = true; }
    private void freshenRender() {
        if (!renderStale) return;
        renderStale = false;
        var arrays = renderArrays();
        rebuildRenderData(arrays.offsets(), arrays.states());
    }

    // a giant resting on the world grid: one block is one world cell, so one edit is one write. fires
    // no neighbour update beyond what the caller does, and the cell books stay valid across it
    void editProjectedCell(long kontraId, BlockPos local, BlockState now, float[] pos, float[] rot, com.koper.koper_lib.physics.cell.KhysCellIndex.Cells index) {
        // the margins above were measured over the old blocks: a new one has none, so no more skipping
        logicSlack.kill();
        float[] off = blockOffsets.get(local);
        if (off == null) off = lastRemovedOffset;
        if (off == null) return;
        float[] world = KoperPhys.localToWorld(off[0], off[1], off[2], pos, rot);
        long cell = BlockPos.asLong((int)Math.floor(world[0]), (int)Math.floor(world[1]), (int)Math.floor(world[2]));
        Map<Long, BlockState> solid = solidCells;
        if (now == null || now.isAir()) {
            logicCells.remove(cell);
            logicOwners.remove(cell);
            index.removePhysical(cell, kontraId);
            if (solid != null) solid.remove(cell);
            return;
        }
        BlockState worldState = KoperPhys.stateToWorld(now, rot);
        logicCells.put(cell, worldState);
        logicOwners.put(cell, local.immutable());
        index.addPhysical(cell, kontraId);
        if (solid != null) solid.put(cell, now);
    }
    // world cells of the blocks around a point, for a body that has none while it moves. only the cells
    // that were not there yet come back, so nested callers each return their own
    it.unimi.dsi.fastutil.longs.LongArrayList lendCells(float[] pos, float[] rot, net.minecraft.world.phys.Vec3 centre, double reach) {
        var lent = new it.unimi.dsi.fastutil.longs.LongArrayList();
        float[] at = KoperPhys.worldToLocalPoint((float)centre.x, (float)centre.y, (float)centre.z, pos, rot);
        float[][] axes = KoperPhys.quaternionAxes(rot);
        KoperPhys.ObbCellTest test = KoperPhys.obbCellTest(axes);
        double ex = .5 * (Math.abs(axes[0][0]) + Math.abs(axes[1][0]) + Math.abs(axes[2][0])) - 1e-4;
        double ey = .5 * (Math.abs(axes[0][1]) + Math.abs(axes[1][1]) + Math.abs(axes[2][1])) - 1e-4;
        double ez = .5 * (Math.abs(axes[0][2]) + Math.abs(axes[1][2]) + Math.abs(axes[2][2])) - 1e-4;
        float[] c = new float[3];
        forEachBlockNear(at[0], at[1], at[2], reach, (local, off) -> {
            double dx = off[0] - at[0], dy = off[1] - at[1], dz = off[2] - at[2];
            if (dx * dx + dy * dy + dz * dz > (reach + 1) * (reach + 1)) return;
            BlockState state = blocks.get(local);
            if (state == null || state.isAir()) return;
            BlockState seen = KoperPhys.stateToWorld(state, rot);
            BlockPos owner = local.immutable();
            KoperPhys.localToWorld(off[0], off[1], off[2], pos, rot, c);
            for (int x = (int)Math.floor(c[0] - ex); x <= (int)Math.floor(c[0] + ex); x++)
                for (int y = (int)Math.floor(c[1] - ey); y <= (int)Math.floor(c[1] + ey); y++)
                    for (int z = (int)Math.floor(c[2] - ez); z <= (int)Math.floor(c[2] + ez); z++) {
                        if (!test.touches(c, x, y, z)) continue;
                        long cell = BlockPos.asLong(x, y, z);
                        if (logicCells.putIfAbsent(cell, seen) != null) continue;
                        logicOwners.put(cell, owner);
                        lent.add(cell);
                    }
        });
        return lent;
    }

    void returnCells(it.unimi.dsi.fastutil.longs.LongArrayList cells) {
        for (long cell : cells) {
            logicCells.remove(cell);
            logicOwners.remove(cell);
        }
    }

    // grid edits drop the offset before the books hear about the removal
    float[] lastRemovedOffset;
    public boolean logicCellsDirty() { return !logicStampValid; }

    public it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> rebuildLogicCells(float[] pos, float[] rot) {
        float[] stamp = logicStamp;
        boolean snap = aligned;
        if (logicStampValid && logicStampAligned == snap && stamp[0]==pos[0] && stamp[1]==pos[1] && stamp[2]==pos[2]
                && stamp[3]==rot[0] && stamp[4]==rot[1] && stamp[5]==rot[2] && stamp[6]==rot[3])
            return logicCells;
        if (logicStampValid && logicStampAligned == snap && logicCellsStillHold(pos, rot, snap)) {
            logicSlackReuses++;
            if (!PoseSlack.CHECK) return logicCells;
            var keptCells = logicCells;
            var keptOwners = logicOwners;
            logicStampValid = false;
            var fresh = rebuildLogicCells(pos, rot);
            if (!sameCells(keptCells, keptOwners, fresh, logicOwners))
                PoseSlack.mismatch("logic cells, " + fresh.size() + " fresh vs " + keptCells.size() + " kept, snap=" + snap);
            return fresh;
        }
        var cells = logicCellScratch;
        var owners = logicOwnerScratch;
        cells.clear();
        owners.clear();
        if (snap) alignedRotation = KhysShapeCache.gridRotation(rot);
        float[][] axes = KoperPhys.quaternionAxes(rot);
        KoperPhys.ObbCellTest cellTest = KoperPhys.obbCellTest(axes);
        float ex = .5f * (Math.abs(axes[0][0]) + Math.abs(axes[1][0]) + Math.abs(axes[2][0]));
        float ey = .5f * (Math.abs(axes[0][1]) + Math.abs(axes[1][1]) + Math.abs(axes[2][1]));
        float ez = .5f * (Math.abs(axes[0][2]) + Math.abs(axes[1][2]) + Math.abs(axes[2][2]));
        var projectedStates = logicProjected = new IdentityHashMap<BlockState, BlockState>();
        boolean axisAligned = KoperPhys.axisAligned(axes);
        float[] center = new float[3];
        PoseSlack slack = logicSlack;
        slack.start(pos, rot);
        // only a body snapped to the grid keeps margins: there they are three floors per block. for a
        // turned one the SAT margins cost about what a rebuild costs and are nearly always tiny anyway
        // (measured: the skip did not pay for itself, see the review's L25)
        if (!snap) slack.kill();
        for (var e : blockOffsets.entrySet()) {
            BlockState state = blocks.get(e.getKey());
            if (state == null || state.isAir()) continue;
            BlockState worldState = projectedStates.get(state);
            if (worldState == null) {
                worldState = KoperPhys.stateToWorld(state, rot);
                projectedStates.put(state, worldState);
            }
            float[] off = e.getValue();
            KoperPhys.localToWorld(off[0], off[1], off[2], pos, rot, center);
            slack.offset(off[0], off[1], off[2]);
            // Rust calls a body aligned within a few hundredths of a cell, and a deck resting on
            // the ground sits ~1e-4 into it. projecting that exact pose gave a block two cells or
            // none, and an aligned body collides ONLY through these cells: fresh decks you could
            // walk into. aligned means one block, one cell
            if (snap) {
                slack.floorOf(center[0]); slack.floorOf(center[1]); slack.floorOf(center[2]);
                long cell = BlockPos.asLong((int)Math.floor(center[0]), (int)Math.floor(center[1]), (int)Math.floor(center[2]));
                if (cells.putIfAbsent(cell, worldState) == null) owners.put(cell, e.getKey());
                continue;
            }
            int minX=(int)Math.floor(center[0]-ex+(axisAligned ? 1e-4f : 0f));
            int minY=(int)Math.floor(center[1]-ey+(axisAligned ? 1e-4f : 0f));
            int minZ=(int)Math.floor(center[2]-ez+(axisAligned ? 1e-4f : 0f));
            int maxX=(int)Math.floor(center[0]+ex-(axisAligned ? 1e-4f : 0f));
            int maxY=(int)Math.floor(center[1]+ey-(axisAligned ? 1e-4f : 0f));
            int maxZ=(int)Math.floor(center[2]+ez-(axisAligned ? 1e-4f : 0f));
            for (int x = minX; x <= maxX; x++)
                for (int y = minY; y <= maxY; y++)
                    for (int z = minZ; z <= maxZ; z++)
                        if (axisAligned || cellTest.touches(center, x, y, z)) {
                            long cell = BlockPos.asLong(x, y, z);
                            if (cells.putIfAbsent(cell, worldState) == null) {
                                owners.put(cell, e.getKey());
                            }
                        }
        }
        logicOwnerScratch = logicOwners;
        logicCellScratch = logicCells;
        logicOwners = owners;
        logicCells = cells;
        stamp[0]=pos[0]; stamp[1]=pos[1]; stamp[2]=pos[2];
        stamp[3]=rot[0]; stamp[4]=rot[1]; stamp[5]=rot[2]; stamp[6]=rot[3];
        logicStampAligned = snap;
        logicStampValid = true;
        logicOrient = KoperPhys.orientationBits(rot, false);
        logicGridRotation = snap ? alignedRotation : null;
        return cells;
    }

    // ---- the exact skip (L25). a resting body drifts a hair every tick and the books above compared the
    // pose bit for bit, so it rebuilt every tick for nothing. now: same answer provable -> same books
    private final PoseSlack logicSlack = new PoseSlack();
    private long[] logicOrient;
    private IdentityHashMap<BlockState, BlockState> logicProjected;
    private OctahedralGroup logicGridRotation;
    /** Rebuilds skipped because the drifted pose provably gives the same cells. Server thread only. */
    public static int logicSlackReuses;

    private static boolean sameCells(Map<Long, BlockState> a, Map<Long, BlockPos> ao, Map<Long, BlockState> b, Map<Long, BlockPos> bo) {
        if (a.size() != b.size()) return false;
        for (var e : a.entrySet()) {
            if (b.get(e.getKey()) != e.getValue()) return false;
            if (!Objects.equals(ao.get(e.getKey()), bo.get(e.getKey()))) return false;
        }
        return true;
    }

    private boolean logicCellsStillHold(float[] pos, float[] rot, boolean snap) {
        if (!logicSlack.holds(pos, rot)) return false;
        // states turn by argmax over rotated directions: the same comparisons, the same states
        // (the bits are strict: exact zeros tie and a hair breaks the tie. when they differ, ask each
        // state this body actually has, which is exact and only as strict as the states need)
        if (!Arrays.equals(logicOrient, KoperPhys.orientationBits(rot, false))) {
            if (logicProjected == null) return false;
            for (var e : logicProjected.entrySet())
                if (KoperPhys.stateToWorld(e.getKey(), rot) != e.getValue()) return false;
        }
        return snap && KhysShapeCache.gridRotation(rot) == logicGridRotation;
    }

    public Map<Long, BlockState> solidCells(float[] pos, float[] rot) {
        Map<Long, BlockState> c = solidCells;
        float[] s = solidStamp;
        if (c != null && s != null
                && s[0] == pos[0] && s[1] == pos[1] && s[2] == pos[2]
                && s[3] == rot[0] && s[4] == rot[1] && s[5] == rot[2] && s[6] == rot[3]) {
            return c;
        }
        Map<Long, BlockState> m = new HashMap<>(blocks.size() * 2);
        for (var e : blockOffsets.entrySet()) {
            BlockState st = blocks.get(e.getKey());
            if (st == null) continue;
            float[] off = e.getValue();
            float[] w = KoperPhys.localToWorld(off[0], off[1], off[2], pos, rot);
            m.put(BlockPos.asLong((int)Math.floor(w[0]), (int)Math.floor(w[1]), (int)Math.floor(w[2])), st);
        }
        solidStamp = new float[]{ pos[0], pos[1], pos[2], rot[0], rot[1], rot[2], rot[3] };
        solidCells = m;
        return m;
    }

    public void invalidateSolidCells() { if (editsCellByCell()) return; solidCells = null; solidStamp = null; }

    private volatile KontraGrid grid;
    // cells added by an edit that is still running its own onPlace. a mod may reshape the cell (and its
    // neighbours) inside that callback; nothing about the cell goes to clients until the add is
    // published with the state the cell ended up with. see KontraGrid.setBlock
    final java.util.Set<BlockPos> unpublishedAdds = new java.util.HashSet<>();
    // block entity syncs asked for while their cell was held; sent right after the add
    final java.util.Set<BlockPos> deferredBlockEntitySyncs = new java.util.HashSet<>();
    private BlockEntity[] blockEntityTickScratch = new BlockEntity[0];

    public BlockEntity[] snapshotBlockEntities() {
        int size = blockEntities.size();
        if (blockEntityTickScratch.length < size)
            blockEntityTickScratch = new BlockEntity[Math.max(size, blockEntityTickScratch.length * 2 + 1)];
        int i = 0;
        for (BlockEntity be : blockEntities.values()) blockEntityTickScratch[i++] = be;
        java.util.Arrays.fill(blockEntityTickScratch, i, blockEntityTickScratch.length, null);
        return blockEntityTickScratch;
    }

    // the BEs whose block actually hands out a server ticker. a chest has none, so a hull of 150k blocks
    // and a thousand chests used to pay a getTicker per chest per tick for nothing. vanilla keeps the
    // same kind of list. rebuilt when either map was written; the age cap catches writes that slipped
    // past the overrides (putIfAbsent, compute, iterator remove)
    private BlockEntity[] tickingBes = new BlockEntity[0];
    private BlockPos[] tickingLocals = new BlockPos[0];
    private BlockState[] tickingStates = new BlockState[0];
    private net.minecraft.world.level.block.entity.BlockEntityTicker<?>[] tickingTickers =
        new net.minecraft.world.level.block.entity.BlockEntityTicker<?>[0];
    private int tickingCount;
    private int tickingBlockEdits = -1, tickingBeEdits = -1, tickingBlockSize = -1, tickingBeSize = -1, tickingAge;
    private static final int TICKING_MAX_AGE = 40;

    @SuppressWarnings("unchecked")
    int refreshTickingBlockEntities(KontraGrid grid, net.minecraft.world.level.Level level) {
        int blockEdits = ((KoperNoAirMap) blocks).edits, beEdits = ((KoperBlockEntityMap) blockEntities).edits;
        if (++tickingAge < TICKING_MAX_AGE && blockEdits == tickingBlockEdits && beEdits == tickingBeEdits
            && blocks.size() == tickingBlockSize && blockEntities.size() == tickingBeSize) return tickingCount;
        tickingAge = 0;
        tickingBlockEdits = blockEdits;
        tickingBeEdits = beEdits;
        tickingBlockSize = blocks.size();
        tickingBeSize = blockEntities.size();
        int n = 0;
        for (BlockEntity be : snapshotBlockEntities()) {
            if (be == null) break;
            if (be.isRemoved()) continue;
            BlockPos local = grid.toLocal(be.getBlockPos());
            if (blockEntities.get(local) != be) continue;
            BlockState state = blocks.get(local);
            if (state == null) continue;
            var ticker = state.getTicker(level,
                (net.minecraft.world.level.block.entity.BlockEntityType<BlockEntity>) be.getType());
            if (ticker == null) continue;
            if (n == tickingBes.length) {
                int grown = n * 2 + 4;
                tickingBes = Arrays.copyOf(tickingBes, grown);
                tickingLocals = Arrays.copyOf(tickingLocals, grown);
                tickingStates = Arrays.copyOf(tickingStates, grown);
                tickingTickers = Arrays.copyOf(tickingTickers, grown);
            }
            tickingBes[n] = be;
            tickingLocals[n] = local;
            tickingStates[n] = state;
            tickingTickers[n] = ticker;
            n++;
        }
        Arrays.fill(tickingBes, n, tickingBes.length, null);
        Arrays.fill(tickingStates, n, tickingStates.length, null);
        Arrays.fill(tickingTickers, n, tickingTickers.length, null);
        return tickingCount = n;
    }

    BlockEntity tickingBe(int i) { return tickingBes[i]; }
    BlockPos tickingLocal(int i) { return tickingLocals[i]; }
    BlockState tickingState(int i) { return tickingStates[i]; }
    net.minecraft.world.level.block.entity.BlockEntityTicker<?> tickingTicker(int i) { return tickingTickers[i]; }

    public KontraGrid grid(long kontraId) {
        KontraGrid g = grid;
        if (g == null || g.kontraId() != kontraId) grid = g = new KontraGrid(kontraId, this);
        return g;
    }

    public KontraEntry(String levelKey, long worldHandle,
                           List<BlockState> states, float[] offsets) {
        this(levelKey, worldHandle, states, offsets, null);
    }

    public KontraEntry(String levelKey, long worldHandle,
                       List<BlockState> states, float[] offsets, int[] locals) {
        if (offsets.length != states.size() * 3 || locals != null && locals.length != offsets.length)
            throw new IllegalArgumentException("Mismatched block geometry and local keys");
        this.levelKey = levelKey;
        this.worldHandle = worldHandle;
        this.currentOffsets = offsets.clone();
        this.currentStates = new ArrayList<>(states);
        this.blocks = new KoperNoAirMap();
        this.blockEntities = new KoperBlockEntityMap();
        this.localData = new LinkedHashMap<>();
        this.blockOffsets = new LinkedHashMap<>();

        int n = states.size();
        float maxR = 0;
        for (int i = 0; i < n; i++) {
            int lx = locals == null ? Math.round(offsets[i * 3]) : locals[i * 3];
            int ly = locals == null ? Math.round(offsets[i * 3 + 1]) : locals[i * 3 + 1];
            int lz = locals == null ? Math.round(offsets[i * 3 + 2]) : locals[i * 3 + 2];
            BlockPos lp = new BlockPos(lx, ly, lz);
            if (locals != null && blocks.containsKey(lp))
                throw new IllegalArgumentException("Duplicate local block key " + lp);
            blocks.put(lp, states.get(i));
            blockOffsets.put(lp, new float[]{offsets[i * 3], offsets[i * 3 + 1], offsets[i * 3 + 2]});
            float r = (float)Math.sqrt(offsets[i*3]*offsets[i*3] + offsets[i*3+1]*offsets[i*3+1] + offsets[i*3+2]*offsets[i*3+2]);
            if (r > maxR) maxR = r;
        }
        // +1 covers the block half-diagonal (sqrt(3)/2 ≈ 0.87), +0.5 extra margin
        this.cachedRadius = maxR + 1.5f;
    }

    /** boxes for one local block, 0-1 space, local-data geometry included */
    public List<AABB> shapeAt(BlockPos local) {
        BlockState state = blocks.get(local);
        if (state == null) return KhysShapeCache.FULL_CUBE;
        return KhysShapeCache.get(state, localData.get(local));
    }

    public List<AABB> alignedShapeAt(BlockPos local) {
        return KhysShapeCache.inWorldAxes(shapeAt(local), alignedRotation);
    }

    /** Live view of this body's blocks whose Block is an instance of {@code blockType}, in map order. */
    public Map<BlockPos, BlockState> blocksOfType(Class<?> blockType) { return ((KoperNoAirMap) blocks).ofType(blockType); }

    /** The sum KoperPhys.blockStamp hashes, kept current at every write. */
    long blockStampSum() { return ((KoperNoAirMap) blocks).stampSum(); }

    public String levelKey()    { return levelKey; }
    public long   worldHandle() { return worldHandle; }
    public float[] offsets()    { freshenRender(); return currentOffsets; }

    // a body of nothing but plain blocks (planks, stone: the Block class itself) and no block entity. no
    // block of it reacts to a neighbour, carries a signal or ticks, so it needs neither the boundary scan nor
    // world cells while it moves; with 10k jenga pieces those were most of the server tick. per offsets
    // array, which every block edit replaces
    private Object inertStamp;
    private boolean inert;

    private Object fluidStamp;
    private boolean fluid;

    /** Any block of this body holds a fluid. Cached per offsets array like {@link #inert()}. */
    public boolean holdsFluid() {
        Object stamp = offsets();
        if (stamp != fluidStamp) {
            boolean any = false;
            for (BlockState state : blocks.values()) if (!state.getFluidState().isEmpty()) { any = true; break; }
            fluid = any;
            fluidStamp = stamp;
        }
        return fluid;
    }

    public boolean inert() {
        Object stamp = offsets();
        if (stamp != inertStamp) {
            boolean plain = blockEntities.isEmpty();
            if (plain) for (BlockState state : blocks.values())
                if (state.getBlock().getClass() != net.minecraft.world.level.block.Block.class) { plain = false; break; }
            inert = plain;
            inertStamp = stamp;
        }
        return inert;
    }
    public int    blockCount()  { return blocks.size(); }
    public AeroMode aeroMode()  { return aeroOverride != null ? aeroOverride : KoperPhys.defaultAeroMode(levelKey()); }
    public AeroMode aeroOverride() { return aeroOverride; }
    public void setAeroMode(AeroMode mode) { aeroOverride = mode; }

    public List<BlockState> states() {
        freshenRender();
        return Collections.unmodifiableList(currentStates);
    }

    // appends one block — extends the flat offset array
    public void addBlock(BlockPos local, BlockState state, float ox, float oy, float oz) {
        invalidateSolidCells();
        invalidateLogicCells();
        blocks.put(local, state);
        blockOffsets.put(local, new float[]{ox, oy, oz});
        // copying the whole flat array per placed block adds up to megabytes a tick on a titan
        if (isGiant()) {
            renderStale = true;
            float reach = (float)Math.sqrt(ox*ox + oy*oy + oz*oz) + 1.5f;
            if (reach > cachedRadius) cachedRadius = reach;
            return;
        }
        currentStates.add(state);
        float[] grown = new float[currentOffsets.length + 3];
        System.arraycopy(currentOffsets, 0, grown, 0, currentOffsets.length);
        int idx = currentOffsets.length;
        grown[idx]     = ox;
        grown[idx + 1] = oy;
        grown[idx + 2] = oz;
        currentOffsets = grown;
        // expand bounding sphere if this block is farther than current radius
        float r = (float)Math.sqrt(ox*ox + oy*oy + oz*oz) + 1.5f;
        if (r > cachedRadius) cachedRadius = r;
    }

    // parallel arrays built from the live blocks map — feeds KenderSpawnPayload (respawn + player join).
    // locals carries OUR key for every block. the client used to re-derive it as round(offset) and the
    // two drifted apart the moment the centroid moved: dropped state updates, neighbours not found so
    // no face culling, block entities looked up under a name nobody had. it ships the key now.
    public record RenderArrays(float[] offsets, int[] stateIds, int[] locals, List<BlockState> states) {}
    public RenderArrays renderArrays() {
        int n = blocks.size();
        float[] offs = new float[n * 3];
        int[] ids = new int[n];
        int[] locals = new int[n * 3];
        List<BlockState> sl = new ArrayList<>(n);
        int i = 0;
        for (var e : blocks.entrySet()) {
            BlockPos lp = e.getKey();
            float[] off = blockOffsets.get(lp);
            offs[i*3]   = off != null ? off[0] : lp.getX();
            offs[i*3+1] = off != null ? off[1] : lp.getY();
            offs[i*3+2] = off != null ? off[2] : lp.getZ();
            locals[i*3] = lp.getX(); locals[i*3+1] = lp.getY(); locals[i*3+2] = lp.getZ();
            ids[i] = Block.getId(e.getValue());
            sl.add(e.getValue());
            i++;
        }
        return new RenderArrays(offs, ids, locals, sl);
    }

    // call after a block is removed — rebuilds from the current blocks map
    public void rebuildRenderData(float[] newOffsets, List<BlockState> newStates) {
        invalidateSolidCells();
        invalidateLogicCells();
        currentOffsets = newOffsets.clone();
        currentStates.clear();
        currentStates.addAll(newStates);
        // recompute radius since blocks may have been removed (radius can shrink)
        float maxR = 0;
        for (int i = 0; i < newOffsets.length / 3; i++) {
            float ox = newOffsets[i*3], oy = newOffsets[i*3+1], oz = newOffsets[i*3+2];
            float r = (float)Math.sqrt(ox*ox + oy*oy + oz*oz);
            if (r > maxR) maxR = r;
        }
        this.cachedRadius = maxR + 1.5f;
    }

    static final class KoperBlockEntityMap extends LinkedHashMap<BlockPos, BlockEntity> {
        int edits;

        @Override
        public BlockEntity put(BlockPos key, BlockEntity value) {
            edits++;
            return super.put(key, value);
        }

        @Override
        public BlockEntity remove(Object key) {
            BlockEntity old = super.remove(key);
            if (old != null) edits++;
            return old;
        }

        @Override
        public void clear() {
            super.clear();
            edits++;
        }
    }

    // air in a body is a collider with nothing in it, and it rode along into every save. whoever tries
    // it gets told once with a trace and the write is dropped
    static final class KoperNoAirMap extends LinkedHashMap<BlockPos, BlockState> {
        private static final java.util.concurrent.atomic.AtomicInteger TOLD = new java.util.concurrent.atomic.AtomicInteger();
        int edits;

        @Override
        public BlockState put(BlockPos key, BlockState value) {
            if (value != null && value.isAir()) {
                if (TOLD.getAndIncrement() < 20)
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KontraEntry] refused air at local {}",
                        key, new Throwable("air written into a body"));
                return get(key);
            }
            BlockState old = super.put(key, value);
            edits++;
            noted(key, old, value);
            return old;
        }

        @Override
        public BlockState remove(Object key) {
            BlockState old = super.remove(key);
            if (old != null) edits++;
            if (old != null && key instanceof BlockPos pos) noted(pos, old, null);
            return old;
        }

        @Override
        public void clear() {
            super.clear();
            edits++;
            byType.clear();
            stampSum = 0L;
            tracked = 0;
        }

        // what every tick-loop over a body really wants is "the few blocks of this kind" and "has it
        // changed", and asking that by walking 200 000 entries per tick per addon is where a server's
        // tick went. the map keeps both answers current at every write
        private final Map<Class<?>, LinkedHashMap<BlockPos, BlockState>> byType = new HashMap<>();
        private long stampSum;
        private int tracked;

        private void noted(BlockPos pos, BlockState old, BlockState now) {
            if (old != null) {
                stampSum -= KoperPhys.mixCell(pos.getX(), pos.getY(), pos.getZ(), Block.getId(old));
                tracked--;
            }
            if (now != null) {
                stampSum += KoperPhys.mixCell(pos.getX(), pos.getY(), pos.getZ(), Block.getId(now));
                tracked++;
            }
            for (var entry : byType.entrySet()) {
                if (now != null && entry.getKey().isInstance(now.getBlock())) entry.getValue().put(pos, now);
                else if (old != null) entry.getValue().remove(pos);
            }
        }

        // an iterator's remove() goes past the overrides above. nothing in the library does that today,
        // an addon might, and then the books get redone instead of quietly lying
        private void recount() {
            if (tracked == size()) return;
            byType.clear();
            stampSum = 0L;
            tracked = 0;
            for (var entry : entrySet()) noted(entry.getKey(), null, entry.getValue());
        }

        Map<BlockPos, BlockState> ofType(Class<?> blockType) {
            recount();
            LinkedHashMap<BlockPos, BlockState> found = byType.get(blockType);
            if (found == null) {
                found = new LinkedHashMap<>();
                for (var entry : entrySet())
                    if (blockType.isInstance(entry.getValue().getBlock())) found.put(entry.getKey(), entry.getValue());
                byType.put(blockType, found);
            }
            return Collections.unmodifiableMap(found);
        }

        long stampSum() {
            recount();
            return stampSum;
        }

        @Override
        public void putAll(Map<? extends BlockPos, ? extends BlockState> all) {
            for (var e : all.entrySet()) put(e.getKey(), e.getValue());
        }
    }
}
