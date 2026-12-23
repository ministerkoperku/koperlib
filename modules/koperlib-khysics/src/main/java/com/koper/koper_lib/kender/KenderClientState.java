package com.koper.koper_lib.kender;

import com.mojang.math.OctahedralGroup;
import com.koper.koper_lib.api.core.KoperRec;
import com.koper.koper_lib.physics.shape.KhysShapeCache;
import com.koper.koper_lib.physics.scope.KhysScope;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import com.koper.koper_lib.physics.KoperPhys;

import java.util.Collection;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.Set;

// client physics state — double-buffered prev/curr so renderer can lerp between ticks
// netty thread writes, render thread reads — volatile refs = close enough for a game
public class KenderClientState {
    private static final com.koper.koper_lib.api.khysics.blockentity.KhysBlockEntityUpdates BLOCK_ENTITY_UPDATES =
        new com.koper.koper_lib.api.khysics.blockentity.KhysBlockEntityUpdates();

    public static com.koper.koper_lib.api.khysics.blockentity.KhysBlockEntityUpdates blockEntityUpdates() {
        return BLOCK_ENTITY_UPDATES;
    }
    public static final float TICK_NS = 50_000_000f;

    public static class KontraRenderData {
        public final long         id;
        public volatile float[]   prevPos;
        public volatile float[]   prevRot;
        public volatile float[]   currPos;
        public volatile float[]   currRot;
        private final float[]     renderPosScratch = new float[3];
        private final float[]     renderRotScratch = new float[4];
        public volatile long      prevServerTick;
        public volatile long      currServerTick;
        public volatile long      lastUpdateNanos;
        public volatile long      renderStartNanos;
        // server says this kontra rests on the world grid → it's real solid blocks client-side too
        public volatile boolean   aligned;
        private volatile OctahedralGroup alignedRotation = OctahedralGroup.IDENTITY;
        // every pose the server sent that the shared clock may still draw, see KenderPlayback
        public final KenderPlayback.History history = new KenderPlayback.History();
        public final float[]      offsets;
        // server-side key per block, flat [lx,ly,lz,...]. parallel to states/offsets.
        public final int[]        locals;
        public final BlockState[] states;
        public final byte[]       renderMasks;
        // same idea as renderMasks but for the fluid pass. a pool's interior cells have water on all
        // six sides and draw literally nothing, yet every one of them still cost a pooled state, a
        // pose push and a submit node EVERY FRAME. computed on block change, read per frame.
        public final byte[]       fluidMasks;
        // block ids in the shape Rust wants them, kept in step instead of rebuilt. create merging a
        // tank fires a state change for EVERY tank in the multiblock, and each one used to rebuild
        // this whole array, copy the whole hull into native memory and make Rust re-cull all of it.
        // sixteen times, in one tick, for one placed block. now it's one write and one flag.
        public final int[]        rustIds;
        public volatile boolean   rustDirty;
        // packed light per block index. -1 = never sampled. refreshed 1/8 per frame instead of
        // hammering the light engine twice for every block every frame — see KontraLightBook.
        public int[]              lightCache;
        // light the kontra makes for itself (torches/lamps riding on it), BFS'd over the local grid
        public byte[]             ownLight;
        KontraLightSpill.AirLight ownAirLight;
        public volatile boolean   ownLightDirty = true;
        // local integer pos → state — for fast getBlockState lookup by ClientLevelAccessMixin
        // key = the SERVER's local, shipped in the spawn payload. never re-derive it from offsets.
        public final Map<BlockPos, BlockState> localMap;
        public final Map<BlockPos, BlockEntity> blockEntities;
        public final Map<BlockPos, CompoundTag> localData;
        // goes up whenever localData changes, so a renderer can keep what it found in it until then
        public volatile int localVersion;
        // goes up when a block of a giant comes or goes in place (smaller bodies get a new object instead)
        public volatile int shapeVersion;
        int ambientOcclusionShapeVersion = -1;
        boolean hasInsideCorner;
        private BlockEntity[] blockEntityTickScratch = new BlockEntity[0];
        public final Map<BlockPos, float[]> offsetsByLocal;
        public final Map<BlockPos, Integer> indicesByLocal;
        private final Map<BlockPos, it.unimi.dsi.fastutil.ints.IntArrayList> offsetBuckets;
        private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ClientExternal> externalCache =
            new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        private final BlockPos.MutableBlockPos renderMaskPosScratch = new BlockPos.MutableBlockPos();
        public final BlockPos gridAnchor;

        // bounding OBB half-extents — mirrors Rust sync_obb() logic, cached at spawn
        public final float obbHalfX, obbHalfY, obbHalfZ;

        KontraRenderData(long id, float[] pos, float[] rot, float[] offsets, int[] stateIds, int[] locals,
                CompoundTag[] blockEntityTags) {
            this.id = id;
            long slot = Math.floorMod(id, 1_600_000_000L);
            this.gridAnchor = new BlockPos(-20_000_000 + (int)(slot % 40_000L) * 1000, 0,
                -20_000_000 + (int)(slot / 40_000L) * 1000);
            this.prevPos = pos.clone();
            this.prevRot = rot.clone();
            this.currPos = pos.clone();
            this.currRot = rot.clone();
            long nowNs = System.nanoTime();
            this.lastUpdateNanos = nowNs;
            this.renderStartNanos = nowNs;
            this.prevServerTick = 0L;
            this.currServerTick = 0L;
            this.offsets = offsets;
            this.locals  = locals != null && locals.length == offsets.length ? locals : roundedKeys(offsets);
            this.offsetBuckets = offsetBuckets(offsets, this.locals);
            this.states  = new BlockState[stateIds.length];
            this.renderMasks = new byte[stateIds.length];
            this.fluidMasks  = new byte[stateIds.length];
            this.rustIds = stateIds.clone();
            for (int i = 0; i < stateIds.length; i++) this.states[i] = Block.stateById(stateIds[i]);

            int n = offsets.length / 3;
            this.localMap = new HashMap<>(n * 2);
            this.blockEntities = new HashMap<>();
            this.localData = new HashMap<>();
            this.offsetsByLocal = new HashMap<>(n * 2);
            this.indicesByLocal = new HashMap<>(n * 2);
            float mx = 0, my = 0, mz = 0;
            for (int i = 0; i < n; i++) {
                // a spare slot of a giant, no block lives here yet
                if (this.states[i].isAir()) { freeSlots.add(i); continue; }
                // the server's own key, straight off the wire. round(offset) is what used to drift.
                BlockPos local = new BlockPos(this.locals[i*3], this.locals[i*3+1], this.locals[i*3+2]);
                this.localMap.put(local, this.states[i]);
                this.offsetsByLocal.put(local, new float[]{offsets[i*3], offsets[i*3+1], offsets[i*3+2]});
                this.indicesByLocal.put(local, i);
                if (i < blockEntityTags.length && blockEntityTags[i] != null) {
                    CompoundTag localPayload = com.koper.koper_lib.api.local.KoperLocalData.unpack(blockEntityTags[i]);
                    if (localPayload != null) this.localData.put(local, localPayload);
                    var level = Minecraft.getInstance().level;
                    if (level != null && blockEntityTags[i].contains("id")) {
                        BlockEntity be = BlockEntity.loadStatic(toGrid(local), this.states[i], blockEntityTags[i], level.registryAccess());
                        if (be != null) {
                            // two blocks rounding to the same local would silently eat one another's BE
                            BlockEntity clash = this.blockEntities.put(local, be);
                            if (clash != null && com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
                                com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[GridDbg-C] BE CLASH kontra={} local={} {} zjadl {}",
                                    id, local, be.getType(), clash.getType());
                            be.setLevel(level);
                        } else if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode) {
                            // create's steam engine NPEs when its shaft BE is missing here — this names why
                            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[GridDbg-C] BE DROP kontra={} local={} state={} (loadStatic null)",
                                id, local, this.states[i].getBlock());
                        }
                    } else if (level != null && this.states[i].hasBlockEntity()
                            && com.koper.koper_lib.config.KoperLibConfig.get().debugMode) {
                        com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[GridDbg-C] BE NO-ID kontra={} local={} state={} — serwer nie dal tagu",
                            id, local, this.states[i].getBlock());
                    }
                }
                mx = Math.max(mx, Math.abs(offsets[i*3])     + 0.5f);
                my = Math.max(my, Math.abs(offsets[i*3 + 1]) + 0.5f);
                mz = Math.max(mz, Math.abs(offsets[i*3 + 2]) + 0.5f);
            }
            this.obbHalfX = mx == 0 ? 0.5f : mx;
            this.obbHalfY = my == 0 ? 0.5f : my;
            this.obbHalfZ = mz == 0 ? 0.5f : mz;
            rebuildRenderMasks();
        }

        // must hash to the exact same long as KoperPhys.blockStamp on the server or we'd beg for a
        // resync every second forever. rounded offsets + state id, summed so order can't matter.
        // asked once a second per body, and a giant edits one cell at a time: keep the sum current instead
        // of adding up 200 000 cells each heartbeat. air slots are spare room, see applyDeltaInPlace
        private long stampSum;
        private int stampCells;
        private boolean stampKnown;
        // spare slots a giant takes new blocks into, so a placed block does not rebuild the whole body
        final it.unimi.dsi.fastutil.ints.IntArrayList freeSlots = new it.unimi.dsi.fastutil.ints.IntArrayList();
        // cells that can make particles at all (a block class with its own animateTick, or a fluid). -1 = not
        // counted yet. every in-place edit goes through stampCell, so it follows along there
        private int animatingCells = -1;

        boolean mayAnimate() {
            if (animatingCells < 0) {
                int n = 0;
                for (BlockState state : states) if (animates(state)) n++;
                animatingCells = n;
            }
            return animatingCells > 0;
        }

        void stampCell(int lx, int ly, int lz, BlockState before, BlockState now) {
            if (animatingCells >= 0) {
                if (animates(before)) animatingCells--;
                if (animates(now)) animatingCells++;
            }
            if (!stampKnown) return;
            if (before != null && !before.isAir()) {
                stampSum -= com.koper.koper_lib.physics.KoperPhys.mixCell(lx, ly, lz, Block.getId(before));
                stampCells--;
            }
            if (now != null && !now.isAir()) {
                stampSum += com.koper.koper_lib.physics.KoperPhys.mixCell(lx, ly, lz, Block.getId(now));
                stampCells++;
            }
        }
        long pieczatka() {
            if (stampKnown) return stampSum ^ ((long) stampCells << 1);
            long sum = 0L;
            int cells = 0;
            for (int i = 0; i < states.length; i++) {
                if (states[i] == null || states[i].isAir()) continue;
                cells++;
                sum += com.koper.koper_lib.physics.KoperPhys.mixCell(
                    locals[i*3], locals[i*3+1], locals[i*3+2], Block.getId(states[i]));
            }
            stampSum = sum;
            stampCells = cells;
            stampKnown = true;
            return sum ^ ((long) cells << 1);
        }

        public BlockPos toGrid(BlockPos local) { return gridAnchor.offset(local); }
        public BlockPos toLocal(BlockPos gridPos) { return gridPos.subtract(gridAnchor); }
        public void invalidateExternalCache() { externalCache.clear(); }
        void rebuildRenderMasks() {
            for (int i = 0; i < states.length; i++) rebuildRenderMask(i);
        }

        void rebuildRenderMasksAround(BlockPos local) {
            Integer own = indicesByLocal.get(local);
            if (own != null) rebuildRenderMask(own);
            for (net.minecraft.core.Direction direction : net.minecraft.core.Direction.values()) {
                renderMaskPosScratch.set(local.getX() + direction.getStepX(), local.getY() + direction.getStepY(),
                    local.getZ() + direction.getStepZ());
                Integer neighbour = indicesByLocal.get(renderMaskPosScratch);
                if (neighbour != null) rebuildRenderMask(neighbour);
            }
        }

        private static int[] roundedKeys(float[] offsets) {
            int[] out = new int[offsets.length];
            for (int i = 0; i < offsets.length; i++) out[i] = Math.round(offsets[i]);
            return out;
        }

        // vanilla's own early-out, precomputed: no visible face means tesselate would walk all six
        // neighbours and return without emitting anything. we skip the whole submit instead.
        // deliberately looser than FluidRenderer (no isFaceOccludedByNeighbor refinement) — this may
        // only ever say "visible" more often than the real thing, never less, so no water goes missing.
        private void rebuildFluidMask(int i) {
            BlockState state = states[i];
            var fluid = state == null ? null : state.getFluidState();
            if (fluid == null || fluid.isEmpty()) { fluidMasks[i] = 0; return; }
            int lx = locals[i * 3], ly = locals[i * 3 + 1], lz = locals[i * 3 + 2];
            int mask = 0;
            for (net.minecraft.core.Direction direction : net.minecraft.core.Direction.values()) {
                renderMaskPosScratch.set(lx + direction.getStepX(), ly + direction.getStepY(), lz + direction.getStepZ());
                BlockState neighbour = localMap.get(renderMaskPosScratch);
                if (neighbour == null) neighbour = Blocks.AIR.defaultBlockState();
                var neighbourFluid = neighbour.getFluidState();
                boolean visible = direction == net.minecraft.core.Direction.UP
                    ? !fluid.getType().isSame(neighbourFluid.getType())
                    : net.minecraft.client.renderer.block.FluidRenderer.shouldRenderFace(
                        fluid, state, direction, neighbourFluid);
                if (visible) mask |= 1 << faceBit(direction);
            }
            fluidMasks[i] = (byte) mask;
        }

        private void rebuildRenderMask(int i) {
            rebuildFluidMask(i);
            BlockState state = states[i];
            if (state == null || state.isAir()) { renderMasks[i] = 0; return; }
            // neighbours must be looked up under the SERVER key or the lookup misses, the neighbour reads
            // as air and we draw a face that should be culled. that's the boiler you can see inside of.
            int lx = locals[i * 3];
            int ly = locals[i * 3 + 1];
            int lz = locals[i * 3 + 2];
            int mask = 0;
            for (net.minecraft.core.Direction direction : net.minecraft.core.Direction.values()) {
                renderMaskPosScratch.set(lx + direction.getStepX(), ly + direction.getStepY(), lz + direction.getStepZ());
                BlockState neighbour = localMap.get(renderMaskPosScratch);
                if (neighbour == null) neighbour = Blocks.AIR.defaultBlockState();
                // a fluid cell hides nothing: the water block reports a full occlusion shape, and every face
                // under or beside a pool on a body was culled, so the floor and walls went see-through
                // (owner, KL-117). the world's mesher draws those faces too
                if (Block.shouldRenderFace(state, neighbour, direction) || seeThroughFluid(neighbour))
                    mask |= 1 << faceBit(direction);
            }
            renderMasks[i] = (byte)mask;
        }

        // water, a bubble column: a cell that is fluid and nothing else
        private static boolean seeThroughFluid(BlockState state) {
            return state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock
                || state.getBlock() instanceof net.minecraft.world.level.block.BubbleColumnBlock;
        }

        private static int faceBit(net.minecraft.core.Direction direction) {
            return switch (direction) {
                case EAST -> 0; case WEST -> 1; case UP -> 2;
                case DOWN -> 3; case SOUTH -> 4; case NORTH -> 5;
            };
        }
        private BlockEntity[] snapshotBlockEntities() {
            int size = blockEntities.size();
            if (blockEntityTickScratch.length < size)
                blockEntityTickScratch = new BlockEntity[Math.max(size, blockEntityTickScratch.length * 2 + 1)];
            int i = 0;
            for (BlockEntity be : blockEntities.values()) blockEntityTickScratch[i++] = be;
            java.util.Arrays.fill(blockEntityTickScratch, i, blockEntityTickScratch.length, null);
            return blockEntityTickScratch;
        }
    }

    private record ClientExternal(BlockPos pos, BlockState state) {}

    private static final Map<Long, KontraRenderData> KONTRAS = new ConcurrentHashMap<>();
    private static final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> LOGICAL_STATES = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private static final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockEntity> LOGICAL_BLOCK_ENTITIES = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private static final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockEntity> PHYSICAL_BLOCK_ENTITIES = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();

    // ghost hunt bookkeeping — how many stamp heartbeats in a row this kontra hashed wrong / went
    // unlisted, and when we last bothered the server about it
    private static final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap STAMP_MISS =
        new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    private static final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap GONE_MISS =
        new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    private static final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap RESYNC_ASKED =
        new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
    private static long stampBeat;

    // bounding sphere radius per kontraktion — coarse-reject before doing rotation math
    private static final Map<Long, Float> RADII = new ConcurrentHashMap<>();
    private static final Set<String> CLIENT_TICK_ERRORS = ConcurrentHashMap.newKeySet();

    public static void spawn(long id, float[] pos, float[] rot, int[] stateIds, float[] offsets, int[] locals,
            CompoundTag[] blockEntityTags) {
        spawn(id, pos, rot, stateIds, offsets, locals, blockEntityTags, java.util.Set.of());
    }

    /**
     * @param newerLiveData cells whose living block entity already took an update newer than these tags
     *                      (one that arrived while this geometry streamed in). their instance is kept
     *                      and the older tag is NOT poured into it
     */
    static void spawn(long id, float[] pos, float[] rot, int[] stateIds, float[] offsets, int[] locals,
            CompoundTag[] blockEntityTags, java.util.Set<BlockPos> newerLiveData) {
        KontraRenderData standing = KONTRAS.get(id);
        boolean keepPose = !Float.isFinite(pos[0]) || !Float.isFinite(rot[0]);
        // NaN pose = "block list changed, pose unknown server-side, keep yours". without this the
        // server had to DROP the whole packet whenever the Rust snapshot hadn't landed = ghost blocks
        if (keepPose) {
            if (standing == null) return; // nothing to keep a pose from — wait for a real spawn
            pos = standing.currPos.clone();
            rot = standing.currRot.clone();
        }
        KontraRenderData d = new KontraRenderData(id, pos, rot, offsets, stateIds, locals, blockEntityTags);
        if (keepPose) carryPose(standing, d);
        // a resync of a body we already draw: same body, same timeline. without its history it would
        // sit on its first new pose, a tick ahead of the rest of the machine
        else if (standing != null) d.history.copyFrom(standing.history);
        KontraRenderData previous = KONTRAS.put(id, d);
        KenderBodyBuckets.invalidate();
        STAMP_MISS.remove(id);
        if (previous != null) {
            // drop any baked hull built from the old block list (e.g. after a split or resync),
            // otherwise the split-off blocks stay rendered on the parent as collisionless ghosts
            KontraHull.drop(id);
            KontraTerrainLight.remove(id);
            // keep the LIVING BE instances — chest lid / press animation state lives in fields the save
            // tag never carries, so a rebuilt BE snaps frozen. pour the fresh tag into the old instance.
            var lvl = Minecraft.getInstance().level;
            if (lvl != null) {
                for (var e : d.blockEntities.entrySet()) {
                    BlockEntity fresh = e.getValue();
                    BlockEntity old = previous.blockEntities.get(e.getKey());
                    if (old == null || old.getType() != fresh.getType() || old.isRemoved()) continue;
                    Integer idx = d.indicesByLocal.get(e.getKey());
                    CompoundTag tag = idx != null && idx >= 0 && idx < blockEntityTags.length
                        ? blockEntityTags[idx] : null;
                    try {
                        if (tag != null && !newerLiveData.contains(e.getKey()))
                            old.loadWithComponents(net.minecraft.world.level.storage.TagValueInput.create(
                                net.minecraft.util.ProblemReporter.DISCARDING, lvl.registryAccess(), tag));
                        BlockState freshState = d.localMap.get(e.getKey());
                        if (freshState != null) old.setBlockState(freshState);
                        e.setValue(old);
                    } catch (Throwable ignored) {} // modded BE hated the reload — keep the fresh one
                }
            }
            for (BlockPos local : previous.localMap.keySet())
                LOGICAL_STATES.remove(previous.toGrid(local).asLong());
            for (BlockPos local : previous.blockEntities.keySet())
                LOGICAL_BLOCK_ENTITIES.remove(previous.toGrid(local).asLong());
        }
        for (var e : d.localMap.entrySet())
            LOGICAL_STATES.put(d.toGrid(e.getKey()).asLong(), e.getValue());
        for (var e : d.blockEntities.entrySet())
            LOGICAL_BLOCK_ENTITIES.put(d.toGrid(e.getKey()).asLong(), e.getValue());
        float maxR = 0f;
        for (int i = 0; i < offsets.length/3; i++) {
            float ox=offsets[i*3], oy=offsets[i*3+1], oz=offsets[i*3+2];
            float r = (float)Math.sqrt(ox*ox + oy*oy + oz*oz);
            if (r > maxR) maxR = r;
        }
        RADII.put(id, maxR + 1.5f);

        // feed block data to Rust geometry engine for face culling + AO
        // without this setBlocks call: getFaceMasks returns null → 100% overdraw
        KenderBridge.setBlocks(id, offsets, d.rustIds);
        KenderBridge.markDirty(id);

    }

    public static void updateTransform(long id, float[] newPos, float[] newRot) {
        updateTransform(id, 0L, newPos, newRot, false);
    }

    public static void spawnSnapshot(long serverTick, long id, float[] pos, float[] rot, int[] stateIds,
            float[] offsets, int[] locals, CompoundTag[] tags) {
        spawnSnapshot(serverTick, id, pos, rot, stateIds, offsets, locals, tags, java.util.Set.of());
    }

    static void spawnSnapshot(long serverTick, long id, float[] pos, float[] rot, int[] stateIds,
            float[] offsets, int[] locals, CompoundTag[] tags, java.util.Set<BlockPos> newerLiveData) {
        KontraRenderData previous = KONTRAS.get(id);
        boolean finitePose = Float.isFinite(pos[0]) && Float.isFinite(rot[0]);
        // Edits keep this body's reference frame; a split receives a different ID.
        spawn(id, previous == null ? pos : new float[]{Float.NaN, Float.NaN, Float.NaN},
            rot, stateIds, offsets, locals, tags, newerLiveData);
        KontraRenderData d = KONTRAS.get(id);
        if (d == null || !finitePose) return;
        if (previous == null) {
            d.prevServerTick = d.currServerTick = serverTick;
            if (serverTick > 0L) {
                d.history.reset(new KenderPlayback.Pose(serverTick, pos.clone(), rot.clone(), d.aligned));
                CLOCK.arrived(serverTick);
            }
        } else {
            // the history ignores a tick it already has or one older than it, stale snapshots included
            var newest = d.history.newest();
            updateTransform(id, serverTick, pos, rot, newest != null ? newest.aligned() : d.aligned);
        }
    }

    // every body is drawn at this one server tick. one tick behind the newest pose: enough slack for a
    // late or doubled packet, 50 ms the eye does not catch. see KenderPlayback for the long story
    private static final KenderPlayback.Clock CLOCK = new KenderPlayback.Clock(1.0);

    /**
     * A pose packet arrived for this server tick, maybe with no bodies in it: resting bodies are not
     * resent, and the clock must keep walking or the next body to move looks like a lag spike.
     */
    public static void noteServerTick(long serverTick) { CLOCK.arrived(serverTick); }

    /** The server tick every build is drawn at this client tick, fractional. NaN before any pose. */
    public static double playbackTick() { return CLOCK.tick(); }

    public static void updateTransform(long id, long serverTick, float[] newPos, float[] newRot, boolean aligned) {
        KontraRenderData d = KONTRAS.get(id);
        if (d == null) return;
        // no tick = no place on the timeline, so it is simply the newest truth: draw it from now on
        if (serverTick <= 0L) {
            long at = Math.max(1L, CLOCK.newest());
            d.history.reset(new KenderPlayback.Pose(at, newPos, newRot, aligned));
            return;
        }
        // only STASHED here; the pose goes live at a client tick START (latchTick), so the ride glue,
        // the collision clamp and the render lerp all see one pose per player tick
        if (d.history.add(new KenderPlayback.Pose(serverTick, newPos, newRot, aligned))) CLOCK.arrived(serverTick);
        else KontraStutterMeter.arrived(true);
    }

    public static void seedSnapshotMotion(long id,long previousTick,float[] previousPos,float[] previousRot,
                                         long currentTick,float[] currentPos,float[] currentRot,boolean aligned) {
        KontraRenderData d=KONTRAS.get(id);
        if (d == null || previousTick > currentTick) return;
        d.prevServerTick=previousTick;
        d.currServerTick=currentTick;
        d.prevPos=previousPos.clone(); d.prevRot=previousRot.clone();
        d.currPos=currentPos.clone(); d.currRot=currentRot.clone();
        if (aligned) d.alignedRotation = KhysShapeCache.gridRotation(currentRot);
        d.aligned=aligned;
        // the full sync supersedes anything heard before it
        if (previousTick < currentTick)
            d.history.reset(new KenderPlayback.Pose(previousTick, previousPos.clone(), previousRot.clone(), aligned),
                new KenderPlayback.Pose(currentTick, currentPos.clone(), currentRot.clone(), aligned));
        else d.history.reset(new KenderPlayback.Pose(currentTick, currentPos.clone(), currentRot.clone(), aligned));
        if (currentTick > 0L) CLOCK.arrived(currentTick);
        d.lastUpdateNanos=d.renderStartNanos=System.nanoTime();
    }

    // client tick START: move the shared clock one tick and put every build at it. same tick for all of
    // them, so a chassis and its wheels can never be drawn at different moments
    public static void latchTick() {
        if (KONTRAS.isEmpty()) return;
        long nowNs = System.nanoTime();
        double tick = CLOCK.advance();
        KontraStutterMeter.clock(CLOCK.starved(), CLOCK.snapped());
        long shown = Double.isNaN(tick) ? 0L : (long) Math.floor(tick);
        for (KontraRenderData d : KONTRAS.values()) {
            d.invalidateExternalCache();
            d.prevPos = d.currPos;
            d.prevRot = d.currRot;
            d.prevServerTick = d.currServerTick;
            KenderPlayback.Sample sample = d.history.sample(tick);
            if (sample == null) continue;
            d.currPos = sample.pos();
            d.currRot = sample.rot();
            if (sample.aligned()) d.alignedRotation = KhysShapeCache.gridRotation(d.currRot);
            d.aligned = sample.aligned();
            d.currServerTick = shown;
            d.lastUpdateNanos = nowNs;
            d.renderStartNanos = nowNs;
        }
        KenderBodyBuckets.invalidate();
        tickBlockAnimations();
        refreshPhysicalBlockEntities();
    }

    /**
     * Grid block entities tick AFTER the world's entities, the same order vanilla uses. They used
     * to tick at the start of the client tick: a Create bearing set its contraption's new angle,
     * then the entity tick copied that into its previous angle, so the drawn angle had nothing to
     * interpolate and the attached blocks jumped once per tick (owner report 2026-10-24).
     */
    public static void tickGridBlockEntities() {
        tickBlockEntities();
    }

    private static void refreshPhysicalBlockEntities() {
        PHYSICAL_BLOCK_ENTITIES.clear();
        java.util.List<BlockPos> stale = new java.util.ArrayList<>();
        for (KontraRenderData grid : KONTRAS.values()) {
            float[] pos = grid.currPos, rot = grid.currRot;
            if (pos == null || rot == null) continue;
            for (var e : grid.blockEntities.entrySet()) {
                float[] off = grid.offsetsByLocal.get(e.getKey());
                if (off == null) continue;
                float tx=2*(rot[1]*off[2]-rot[2]*off[1]);
                float ty=2*(rot[2]*off[0]-rot[0]*off[2]);
                float tz=2*(rot[0]*off[1]-rot[1]*off[0]);
                float x=pos[0]+off[0]+rot[3]*tx+rot[1]*tz-rot[2]*ty;
                float y=pos[1]+off[1]+rot[3]*ty+rot[2]*tx-rot[0]*tz;
                float z=pos[2]+off[2]+rot[3]*tz+rot[0]*ty-rot[1]*tx;
                BlockPos worldPos = BlockPos.containing(x,y,z);
                PHYSICAL_BLOCK_ENTITIES.put(worldPos.asLong(), e.getValue());
                stale.add(worldPos);
            }
        }
        // flywheel keeps drawing whatever it visualised before the block joined the kontra.
        // we draw it too, hence the static cog inside the spinning one. tell flywheel to let go.
        if (!stale.isEmpty()) com.koper.koper_lib.compat.create.KenderFlywheelEvict.evictAt(stale);
    }

    private static void tickBlockEntities() {
        var level = Minecraft.getInstance().level;
        if (level == null) return;
        for (KontraRenderData grid : KONTRAS.values()) {
            for (BlockEntity be : grid.snapshotBlockEntities()) {
                if (be == null) break;
                BlockPos local = grid.toLocal(be.getBlockPos());
                BlockState state = grid.localMap.get(local);
                if (state == null || grid.blockEntities.get(local) != be || be.isRemoved()) continue;
                @SuppressWarnings("unchecked")
                BlockEntityTicker<BlockEntity> ticker = (BlockEntityTicker<BlockEntity>)
                    state.getTicker(level, (BlockEntityType<BlockEntity>)be.getType());
                if (ticker == null) {
                    // no client ticker = no lid/press animation, full stop. name it once per type.
                    if (CLIENT_TICK_ERRORS.add("noticker:" + be.getType()))
                        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg-C] NO client ticker for {} ({})",
                            be.getType(), state.getBlock());
                }
                if (ticker != null) try {
                    inGrid(grid, () -> {
                        ticker.tick(level, grid.toGrid(local), state, be);
                        return null;
                    });
                } catch (Throwable ex) {
                    String key=be.getType()+":"+ex.getClass().getName();
                    if (CLIENT_TICK_ERRORS.add(key))
                        com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Kender] kontra client BE tick failed for {}", be.getType(), ex);
                }
            }
        }
    }

    // vanilla's density, in the body's frame: ClientLevel.animateTick takes 667 samples at radius 16
    // and 667 at radius 32 around the player, each axis the difference of two uniform draws, so a
    // block next to the player animates about 18% of ticks and one 20 blocks away almost never. the
    // old pass drew n/8 random cells capped at 64 per body, so a stalactite on a big ship dripped a
    // fraction of what the same farm drips on the ground. world samples under a body hit the empty
    // chunk where its blocks used to be, so nothing is counted twice.
    private static final int ANIMATE_SAMPLES = 667;
    private static final double ANIMATE_REACH = 32 * Math.sqrt(3);

    // Block.animateTick found by its parameters, not its name: the name is different in production mappings
    private static final java.lang.reflect.Method BASE_ANIMATE_TICK = findBaseAnimateTick();
    private static final Map<Class<?>, Boolean> ANIMATING_CLASSES = new java.util.concurrent.ConcurrentHashMap<>();

    private static java.lang.reflect.Method findBaseAnimateTick() {
        java.lang.reflect.Method found = null;
        for (var m : Block.class.getDeclaredMethods()) {
            var p = m.getParameterTypes();
            if (m.getReturnType() == void.class && p.length == 4 && p[0] == BlockState.class
                    && p[1] == net.minecraft.world.level.Level.class && p[2] == BlockPos.class
                    && p[3] == net.minecraft.util.RandomSource.class) {
                if (found != null) return null; // two candidates: can't tell, animate everything as before
                found = m;
            }
        }
        return found;
    }

    static boolean animates(BlockState state) {
        if (state == null || state.isAir()) return false;
        if (!state.getFluidState().isEmpty()) return true;
        if (BASE_ANIMATE_TICK == null) return true;
        return ANIMATING_CLASSES.computeIfAbsent(state.getBlock().getClass(), KenderClientState::overridesAnimateTick);
    }

    private static boolean overridesAnimateTick(Class<?> type) {
        for (Class<?> c = type; c != null && c != Block.class; c = c.getSuperclass()) {
            try {
                c.getDeclaredMethod(BASE_ANIMATE_TICK.getName(), BASE_ANIMATE_TICK.getParameterTypes());
                return true;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable unknown) {
                return true; // when in doubt it animates, like before
            }
        }
        return false;
    }

    private static void tickBlockAnimations() {
        var mc = Minecraft.getInstance();
        var level = mc.level;
        var player = mc.player;
        if (level == null || player == null) return;
        var random = level.getRandom();
        double eyeX = player.getX(), eyeY = player.getEyeY(), eyeZ = player.getZ();
        for (KontraRenderData grid : KONTRAS.values()) {
            float[] pos=grid.currPos, rot=grid.currRot;
            Float radius=RADII.get(grid.id);
            if (pos == null || rot == null || radius == null || grid.states.length == 0) continue;
            // 1334 random probes a tick per body in reach, and on a body of planks and iron none can ever hit
            // anything that animates. that was 8 % of a client frame in a profile with one car nearby
            if (!grid.mayAnimate()) continue;
            double dx=eyeX-pos[0], dy=eyeY-pos[1], dz=eyeZ-pos[2];
            double reach=radius+ANIMATE_REACH;
            if (dx*dx+dy*dy+dz*dz > reach*reach) continue;
            BlockPos centre = localCellNear(grid, eyeX, eyeY, eyeZ, pos, rot);
            if (centre == null) continue;
            BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
            try {
                inGrid(grid, () -> {
                    for (int i = 0; i < ANIMATE_SAMPLES; i++) {
                        animateSample(grid, level, centre, 16, random, probe);
                        animateSample(grid, level, centre, 32, random, probe);
                    }
                    return null;
                });
            } catch (Throwable ex) {
                String key="animate:"+ex.getClass().getName();
                if (CLIENT_TICK_ERRORS.add(key))
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Kender] kontra animate tick failed on body {}", grid.id, ex);
            }
        }
    }

    // one vanilla doAnimateTick sample, minus the marker and ambient particles (the world pass makes those)
    private static void animateSample(KontraRenderData grid, net.minecraft.client.multiplayer.ClientLevel level,
                                      BlockPos centre, int r, net.minecraft.util.RandomSource random,
                                      BlockPos.MutableBlockPos probe) {
        probe.set(centre.getX() + random.nextInt(r) - random.nextInt(r),
            centre.getY() + random.nextInt(r) - random.nextInt(r),
            centre.getZ() + random.nextInt(r) - random.nextInt(r));
        BlockState state = grid.localMap.get(probe);
        if (state == null || state.isAir()) return;
        BlockPos gridPos = grid.toGrid(probe.immutable());
        try {
            state.getBlock().animateTick(state, level, gridPos, random);
            var fluid = state.getFluidState();
            if (fluid.isEmpty()) return;
            fluid.animateTick(level, gridPos, random);
            var drip = fluid.getDripParticle();
            if (drip != null && random.nextInt(10) == 0) {
                boolean watertight = state.isFaceSturdy(level, gridPos, net.minecraft.core.Direction.DOWN);
                BlockPos below = gridPos.below();
                ((com.koper.koper_lib.mixin.ClientLevelDripAccess) level)
                    .koperlib$trySpawnDripParticles(below, level.getBlockState(below), drip, watertight);
            }
        } catch (Throwable ex) {
            String key=state.getBlock()+":"+ex.getClass().getName();
            if (CLIENT_TICK_ERRORS.add(key))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Kender] kontra animate tick failed for {}", state.getBlock(), ex);
        }
    }

    // the body cell nearest a world point, with no "inside the body" limit: the animate pass samples
    // around the player even when he stands beside the ship
    static BlockPos localCellNear(KontraRenderData k, double px, double py, double pz, float[] p, float[] r) {
        if (k.offsets.length < 3) return null;
        double dx = px - p[0], dy = py - p[1], dz = pz - p[2];
        double norm = Math.sqrt((double)r[0]*r[0] + (double)r[1]*r[1] + (double)r[2]*r[2] + (double)r[3]*r[3]);
        if (!Double.isFinite(norm) || norm < 1e-12) return null;
        double qx=-r[0]/norm, qy=-r[1]/norm, qz=-r[2]/norm, qw=r[3]/norm;
        double tx=2*(qy*dz-qz*dy), ty=2*(qz*dx-qx*dz), tz=2*(qx*dy-qy*dx);
        double lx=dx+qw*tx+qy*tz-qz*ty;
        double ly=dy+qw*ty+qz*tx-qx*tz;
        double lz=dz+qw*tz+qx*ty-qy*tx;
        if (!Double.isFinite(lx) || !Double.isFinite(ly) || !Double.isFinite(lz)) return null;
        // same key as localAtPoint: offsets are cell centres, so the nearest key is a round, not a floor
        return new BlockPos((int)Math.round(lx + k.locals[0] - (double)k.offsets[0]),
            (int)Math.round(ly + k.locals[1] - (double)k.offsets[1]), (int)Math.round(lz + k.locals[2] - (double)k.offsets[2]));
    }

    // server heartbeat landed: does our copy still hash the same? two bad beats in a row and we ask
    // for the real block list. one bad beat is normal — a spawn payload can be mid-flight when the
    // stamp was taken, and then we'd spam resyncs for nothing.
    public static void checkStamps(long[] ids, long[] stamps) {
        stampBeat++;
        java.util.HashSet<Long> listed = new java.util.HashSet<>(ids.length * 2);
        for (int i = 0; i < ids.length; i++) {
            long id = ids[i];
            listed.add(id);
            if (KenderSyncClient.pending(id)) { STAMP_MISS.remove(id); GONE_MISS.remove(id); continue; }
            // k == null counts as a miss too — the mirror bug: a spawn payload that never landed
            // leaves a kontra the server has and we don't. same two-strike cure.
            KontraRenderData k = KONTRAS.get(id);
            if (k != null && k.pieczatka() == stamps[i]) { STAMP_MISS.remove(id); continue; }
            if (STAMP_MISS.addTo(id, 1) + 1 < 2) continue;
            long asked = RESYNC_ASKED.get(id);
            if (asked != 0L && stampBeat - asked < 5) continue;
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Kender] kontra {} desynced (ghost bloki?) — proszę o resync", id);
            askResync(id);
        }
        // whole kontra the server never mentions = its KenderRemovePayload got eaten. two strikes.
        for (long id : KONTRAS.keySet().stream().mapToLong(Long::longValue).toArray()) {
            if (KenderSyncClient.pending(id) || listed.contains(id)) { GONE_MISS.remove(id); continue; }
            if (GONE_MISS.addTo(id, 1) + 1 < 2) continue;
            GONE_MISS.remove(id);
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Kender] kontra {} nie istnieje na serwerze — sprzątam", id);
            KontraRideClient.onKontraRemoved(id);
            remove(id);
        }
    }

    // one block in or out. rebuilds the flat arrays (an arraycopy) and CARRIES THE BLOCK ENTITIES
    // OVER — the old full-respawn path ran loadStatic on every chest on board for a single placement.
    public static void applyDelta(long id, BlockPos local, int stateId, float ox, float oy, float oz,
                                  boolean removed, CompoundTag tag) {
        KontraRenderData old = KONTRAS.get(id);
        if (old == null) return;                       // no body yet — the spawn payload will carry it
        Integer at = old.indicesByLocal.get(local);
        KoperRec.log("client-delta", () -> "body=" + id + " local=" + local.toShortString() + " hadCell=" + (at != null)
            + " remove=" + removed + " state=" + Block.stateById(stateId));
        if (removed && at == null) return;             // already gone, nothing to do
        if (!removed && at != null && applyDataOnly(old, id, local, at, stateId, ox, oy, oz, tag)) return;
        if (old.states.length >= GIANT_BLOCKS && applyDeltaInPlace(old, id, local, at, stateId, ox, oy, oz, removed, tag)) return;
        int n = old.states.length;
        int size = removed ? n - 1 : (at != null ? n : n + 1);
        if (size <= 0) { remove(id); return; }

        // a giant out of spare slots gets a fresh batch while it's being rebuilt anyway
        int spare = old.states.length >= GIANT_BLOCKS ? GIANT_SPARE_SLOTS : 0;
        float[] offsets = new float[(size + spare) * 3];
        int[] locals = new int[(size + spare) * 3];
        int[] stateIds = new int[size + spare];
        int w = 0;
        for (int i = 0; i < n; i++) {
            if (at != null && i == at) continue;       // dropped or about to be rewritten at the end
            if (old.states[i].isAir()) continue;
            System.arraycopy(old.offsets, i * 3, offsets, w * 3, 3);
            System.arraycopy(old.locals, i * 3, locals, w * 3, 3);
            stateIds[w] = Block.getId(old.states[i]);
            w++;
        }
        // spare cells sit on the body's own lattice so the fractional offset check stays uniform
        if (spare > 0) for (int i = (removed ? w : w + 1) * 3; i < offsets.length; i += 3) {
            offsets[i] = old.offsets[0] - old.locals[0];
            offsets[i + 1] = old.offsets[1] - old.locals[1];
            offsets[i + 2] = old.offsets[2] - old.locals[2];
        }
        if (!removed) {
            offsets[w*3] = ox; offsets[w*3+1] = oy; offsets[w*3+2] = oz;
            locals[w*3] = local.getX(); locals[w*3+1] = local.getY(); locals[w*3+2] = local.getZ();
            stateIds[w] = stateId;
        }

        // null tags everywhere = the constructor loads no block entities at all, we hand ours over
        KontraRenderData fresh = new KontraRenderData(id, old.currPos.clone(), old.currRot.clone(),
            offsets, stateIds, locals, new CompoundTag[size + spare]);
        fresh.blockEntities.putAll(old.blockEntities);
        fresh.localData.putAll(old.localData);
        fresh.blockEntities.remove(local);
        fresh.localData.remove(local);
        fresh.localVersion = old.localVersion + 1;
        carryPose(old, fresh);
        KONTRAS.put(id, fresh);
        KenderBodyBuckets.invalidate();
        KontraHull.blockChanged(id, local);

        LOGICAL_STATES.remove(old.toGrid(local).asLong());
        LOGICAL_BLOCK_ENTITIES.remove(old.toGrid(local).asLong());
        if (!removed) {
            BlockState state = Block.stateById(stateId);
            LOGICAL_STATES.put(fresh.toGrid(local).asLong(), state);
            if (tag != null) {
                CompoundTag payload = com.koper.koper_lib.api.local.KoperLocalData.unpack(tag);
                if (payload != null) fresh.localData.put(local, payload);
                var lvl = Minecraft.getInstance().level;
                if (lvl != null && tag.contains("id")) {
                    BlockEntity be = BlockEntity.loadStatic(fresh.toGrid(local), state, tag, lvl.registryAccess());
                    if (be != null) {
                        be.setLevel(lvl);
                        fresh.blockEntities.put(local, be);
                        LOGICAL_BLOCK_ENTITIES.put(fresh.toGrid(local).asLong(), be);
                    }
                }
            }
        }

        float maxR = 0f;
        for (int i = 0; i < size + spare; i++) {
            float x = offsets[i*3], y = offsets[i*3+1], z = offsets[i*3+2];
            float r = (float)Math.sqrt(x*x + y*y + z*z);
            if (r > maxR) maxR = r;
        }
        RADII.put(id, maxR + 1.5f);
        fresh.rustDirty = true;
        KontraLightSpill.markDirty(fresh);
        STAMP_MISS.remove(id);
    }

    // the same block at the same spot with only its data changed: a part's fuel or charge going down. that
    // rebuilt every book of the body, rebaked its chunk and resent it to the client physics, once a second
    // per burning part at best and every tick before (owner 2026-11-28, hitches on a parked ship). the data
    // and the block entity are swapped in place. a block whose look is baked from its data (micro grids)
    // or a cell that had no data yet takes the full path, those maps are read by the bakers
    private static boolean applyDataOnly(KontraRenderData grid, long id, BlockPos local, int at, int stateId,
                                         float ox, float oy, float oz, CompoundTag tag) {
        BlockState state = grid.states[at];
        if (Block.getId(state) != stateId) return false;
        float[] offset = grid.offsetsByLocal.get(local);
        if (offset == null || offset[0] != ox || offset[1] != oy || offset[2] != oz) return false;
        if (com.koper.koper_lib.api.render.KenderLocalBlockRenderer.baker(state.getBlock()) != null) return false;
        CompoundTag payload = tag == null ? null : com.koper.koper_lib.api.local.KoperLocalData.unpack(tag);
        boolean hadData = grid.localData.containsKey(local);
        if (payload != null && !hadData || payload == null && hadData) return false;
        boolean hasEntity = grid.blockEntities.containsKey(local);
        boolean tagEntity = tag != null && tag.contains("id");
        if (hasEntity != tagEntity) return false;
        if (payload != null) grid.localData.put(local, payload);
        if (tagEntity) {
            var lvl = Minecraft.getInstance().level;
            if (lvl == null) return false;
            BlockEntity be = BlockEntity.loadStatic(grid.toGrid(local), state, tag, lvl.registryAccess());
            if (be == null) return false;
            be.setLevel(lvl);
            BlockEntity before = grid.blockEntities.put(local, be);
            if (before != null) before.setRemoved();
            LOGICAL_BLOCK_ENTITIES.put(grid.toGrid(local).asLong(), be);
        }
        grid.localVersion++;
        return true;
    }

    // one block on a giant: every book takes one write. the path above rebuilds five hash maps of the whole
    // body per block, a hitch per mined block on a titan. false = no spare slot left, take that path once
    private static final int GIANT_BLOCKS = 2048;
    private static final int GIANT_SPARE_SLOTS = 1024;

    private static boolean applyDeltaInPlace(KontraRenderData grid, long id, BlockPos local, Integer at, int stateId,
                                             float ox, float oy, float oz, boolean removed, CompoundTag tag) {
        if (at == null && !removed && grid.freeSlots.isEmpty()) return false;
        int index = at != null ? at : grid.freeSlots.popInt();
        BlockPos key = local.immutable();
        BlockState before = at != null ? grid.states[index] : null;
        BlockState now = removed ? Blocks.AIR.defaultBlockState() : Block.stateById(stateId);

        BlockEntity oldEntity = grid.blockEntities.remove(key);
        if (oldEntity != null) oldEntity.setRemoved();
        grid.localData.remove(key);
        grid.localVersion++;
        grid.shapeVersion++;
        LOGICAL_BLOCK_ENTITIES.remove(grid.toGrid(key).asLong());
        grid.stampCell(key.getX(), key.getY(), key.getZ(), before, now);
        grid.states[index] = now;
        grid.rustIds[index] = removed ? 0 : stateId;
        if (removed) {
            grid.localMap.remove(key);
            grid.offsetsByLocal.remove(key);
            grid.indicesByLocal.remove(key);
            LOGICAL_STATES.remove(grid.toGrid(key).asLong());
            grid.freeSlots.add(index);
        } else {
            grid.offsets[index * 3] = ox; grid.offsets[index * 3 + 1] = oy; grid.offsets[index * 3 + 2] = oz;
            grid.locals[index * 3] = key.getX(); grid.locals[index * 3 + 1] = key.getY(); grid.locals[index * 3 + 2] = key.getZ();
            grid.localMap.put(key, now);
            grid.offsetsByLocal.put(key, new float[]{ox, oy, oz});
            grid.indicesByLocal.put(key, index);
            LOGICAL_STATES.put(grid.toGrid(key).asLong(), now);
            if (tag != null) {
                CompoundTag payload = com.koper.koper_lib.api.local.KoperLocalData.unpack(tag);
                if (payload != null) grid.localData.put(key, payload);
                var level = Minecraft.getInstance().level;
                if (level != null && tag.contains("id")) {
                    BlockEntity loaded = BlockEntity.loadStatic(grid.toGrid(key), now, tag, level.registryAccess());
                    if (loaded != null) {
                        loaded.setLevel(level);
                        grid.blockEntities.put(key, loaded);
                        LOGICAL_BLOCK_ENTITIES.put(grid.toGrid(key).asLong(), loaded);
                    }
                }
            }
            float reach = (float)Math.sqrt(ox*ox + oy*oy + oz*oz) + 1.5f;
            if (reach > RADII.getOrDefault(id, 0f)) { RADII.put(id, reach); KenderBodyBuckets.invalidate(); }
        }
        grid.renderMasks[index] = 0;
        grid.fluidMasks[index] = 0;
        grid.rebuildRenderMasksAround(key);
        KontraLightBook.invalidate(grid, index);
        if (KontraLightSpill.changesPropagation(before, now))
            KontraLightSpill.markDirty(grid);
        grid.invalidateExternalCache();
        KontraHull.cellChanged(id, key, index, before, now);
        STAMP_MISS.remove(id);
        return true;
    }

    private static void carryPose(KontraRenderData from, KontraRenderData to) {
        to.prevPos = from.prevPos; to.prevRot = from.prevRot;
        to.currPos = from.currPos; to.currRot = from.currRot;
        to.prevServerTick = from.prevServerTick;
        to.currServerTick = from.currServerTick;
        to.lastUpdateNanos = from.lastUpdateNanos;
        to.renderStartNanos = from.renderStartNanos;
        to.alignedRotation = from.alignedRotation;
        to.aligned = from.aligned;
        // Geometry changed, not the authority or the next client tick's queued pose.
        to.history.copyFrom(from.history);
    }

    // one ask per kontra per ~5 heartbeats, whoever noticed the drift
    private static void askResync(long id) {
        long asked = RESYNC_ASKED.get(id);
        if (asked != 0L && stampBeat - asked < 5) return;
        RESYNC_ASKED.put(id, stampBeat);
        STAMP_MISS.remove(id);
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(
            new com.koper.koper_lib.network.KenderResyncPayload(id));
    }

    public static KontraRenderData getById(long id) { return KONTRAS.get(id); }

    public static KontraRenderData getByLogical(BlockPos gridPos) {
        for (KontraRenderData grid : KONTRAS.values()) {
            BlockPos local = grid.toLocal(gridPos);
            if (grid.localMap.containsKey(local) || grid.blockEntities.containsKey(local))
                return grid;
        }
        return null;
    }

    public static void remove(long id) {
        KontraTerrainLight.remove(id);
        KontraRenderData removed = KONTRAS.remove(id);
        KenderBodyBuckets.invalidate();
        if (removed != null) {
            for (BlockPos local : removed.localMap.keySet())
                LOGICAL_STATES.remove(removed.toGrid(local).asLong());
            for (BlockPos local : removed.blockEntities.keySet())
                LOGICAL_BLOCK_ENTITIES.remove(removed.toGrid(local).asLong());
        }
        KontraHull.drop(id);
        RADII.remove(id);
        STAMP_MISS.remove(id);
        GONE_MISS.remove(id);
        RESYNC_ASKED.remove(id);
        com.koper.koper_lib.api.core.KenderGeoBridge.drop(id);
        KenderBridge.remove(id); // free Rust geometry data
    }
    public static void clear() {
        KontraTerrainLight.clear();
        KontraHull.clear();
        KhysDryHullClient.clear();
        KONTRAS.clear();
        KenderBodyBuckets.invalidate();
        CLOCK.reset();
        LOGICAL_STATES.clear();
        LOGICAL_BLOCK_ENTITIES.clear();
        PHYSICAL_BLOCK_ENTITIES.clear();
        com.koper.koper_lib.compat.create.KenderFlywheelEvict.forget();
        RADII.clear();
        STAMP_MISS.clear();
        GONE_MISS.clear();
        RESYNC_ASKED.clear();
        KenderBridge.clearAll();
        com.koper.koper_lib.api.core.KenderGeoBridge.clear();
    }
    public static boolean isEmpty()              { return KONTRAS.isEmpty(); }
    public static Collection<KontraRenderData> all() { return KONTRAS.values(); }

    static float radiusOf(long id) { Float r = RADII.get(id); return r == null ? 8f : r; }

    private static final ThreadLocal<KontraRenderData> ACTIVE_GRID = new ThreadLocal<>();

    public static KontraRenderData activeGrid() { return ACTIVE_GRID.get(); }

    // is this block entity one of ours, riding a kontra? identity check, not position: a grid BE
    // lives at coordinates that mean nothing in the world, so comparing positions finds nothing.
    // flywheel asks this before instancing so it does not draw a second copy on top of ours
    public static boolean ownsBlockEntity(BlockEntity be) {
        if (be == null || KONTRAS.isEmpty()) return false;
        for (KontraRenderData k : KONTRAS.values()) {
            if (k.blockEntities.containsValue(be)) return true;
        }
        return false;
    }

    public static BlockEntity logicalBlockEntityAt(BlockPos gridPos) {
        return matchingBlockEntity(logicalBlockStateAt(gridPos), LOGICAL_BLOCK_ENTITIES.get(gridPos.asLong()));
    }

    public static BlockEntity ownedBlockEntity(KontraRenderData grid, BlockPos local) {
        return matchingBlockEntity(grid.localMap.get(local), grid.blockEntities.get(local));
    }

    private static BlockEntity matchingBlockEntity(BlockState state, BlockEntity entity) {
        return state != null && entity != null && !entity.isRemoved() && entity.isValidBlockState(state)
            ? entity : null;
    }

    public static BlockEntity physicalBlockEntityAt(BlockPos worldPos) {
        return PHYSICAL_BLOCK_ENTITIES.get(worldPos.asLong());
    }

    public static BlockState logicalBlockStateAt(BlockPos gridPos) {
        return LOGICAL_STATES.get(gridPos.asLong());
    }

    public static void blockEvent(long id, BlockPos local, int eventId, int eventData) {
        KontraRenderData grid = KONTRAS.get(id);
        var level = Minecraft.getInstance().level;
        if (grid == null || level == null) return;
        BlockState state = grid.localMap.get(local);
        BlockEntity be = grid.blockEntities.get(local);
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg-C] blockEvent kontra={} local={} id={} state={} be={}",
                id, local, eventId, state != null ? state.getBlock() : "MISS", be != null ? be.getType() : "MISS");
        if (state != null) inGrid(grid, () -> {
            if (be == null || !be.triggerEvent(eventId, eventData))
                state.triggerEvent(level, grid.toGrid(local), eventId, eventData);
            return null;
        });
    }

    public static void updateBlockEntity(long id, BlockPos local, CompoundTag tag) {
        KontraRenderData grid = KONTRAS.get(id);
        var level = Minecraft.getInstance().level;
        if (grid == null || level == null || tag == null) return;
        BlockEntity be = grid.blockEntities.get(local);
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg-C] beUpd kontra={} local={} be={}",
                id, local, be != null ? be.getType() : "MISS");
        if (tag.getBooleanOr(com.koper.koper_lib.physics.KontraGrid.PLACED_MARK, false)) {
            // the full data right after a placement: a fresh instance, as vanilla's first load would make (KL-161)
            BlockState state = grid.localMap.get(local);
            if (state == null) return;
            CompoundTag clean = tag.copy();
            clean.remove(com.koper.koper_lib.physics.KontraGrid.PLACED_MARK);
            BlockEntity fresh = inGrid(grid, () -> BlockEntity.loadStatic(grid.toGrid(local), state, clean, level.registryAccess()));
            if (fresh == null) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Kender] block entity at {} on body {} would not load from its placed data", local, id);
                return;
            }
            fresh.setLevel(level);
            BlockEntity before = grid.blockEntities.put(local.immutable(), fresh);
            if (before != null) before.setRemoved();
            LOGICAL_BLOCK_ENTITIES.put(grid.toGrid(local).asLong(), fresh);
            grid.localVersion++;
            return;
        }
        inGrid(grid, () -> {
            BlockEntity updated = grid.blockEntities.get(local);
            if (updated == null) {
                BlockState state = grid.localMap.get(local);
                if (state == null) return null;
                updated = com.koper.koper_lib.api.khysics.blockentity.KhysBlockEntityUpdates.instantiate(
                    tag, grid.toGrid(local), state);
                if (updated == null) return null;
                updated.setLevel(level);
                grid.blockEntities.put(local.immutable(), updated);
                LOGICAL_BLOCK_ENTITIES.put(grid.toGrid(local).asLong(), updated);
            }
            BLOCK_ENTITY_UPDATES.apply(updated, net.minecraft.world.level.storage.TagValueInput.create(
                net.minecraft.util.ProblemReporter.DISCARDING, level.registryAccess(), tag));
            return null;
        });
    }

    // This instance already received the live packets and events while geometry was in flight.
    static boolean retainStreamBlockEntity(long id, BlockPos local, BlockEntity live) {
        KontraRenderData grid = KONTRAS.get(id);
        if (grid == null || live == null || live.isRemoved()) return false;
        BlockState state = grid.localMap.get(local);
        BlockEntity fresh = grid.blockEntities.get(local);
        if (state == null || !live.isValidBlockState(state)
                || fresh != null && fresh.getType() != live.getType()) return false;
        live.setBlockState(state);
        grid.blockEntities.put(local.immutable(), live);
        LOGICAL_BLOCK_ENTITIES.put(grid.toGrid(local).asLong(), live);
        return true;
    }

    // replayed placement must keep the instance that already received lid/press events
    static void reuseStreamBlockEntity(long id, BlockPos local, BlockEntity live, CompoundTag tag) {
        KontraRenderData grid = KONTRAS.get(id);
        if (grid == null || live == null || live.isRemoved()) return;
        BlockEntity fresh = grid.blockEntities.get(local);
        BlockState state = grid.localMap.get(local);
        var level = Minecraft.getInstance().level;
        if (fresh == null || fresh == live || fresh.getType() != live.getType()
                || state == null || !live.isValidBlockState(state) || level == null) return;
        try {
            if (tag != null) live.loadWithComponents(net.minecraft.world.level.storage.TagValueInput.create(
                net.minecraft.util.ProblemReporter.DISCARDING, level.registryAccess(), tag));
            live.setBlockState(state);
            grid.blockEntities.put(local, live);
            LOGICAL_BLOCK_ENTITIES.put(grid.toGrid(local).asLong(), live);
        } catch (RuntimeException failure) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.debug("[Kender] cannot retain streamed block entity at {}", local, failure);
        }
    }

    // state updates for a cell this client was never told about. each one is a server publishing out
    // of order and costs a full body resync; tests and diagnostics read it, nothing else should
    private static final java.util.concurrent.atomic.AtomicInteger UNKNOWN_KEY_UPDATES = new java.util.concurrent.atomic.AtomicInteger();

    public static int unknownKeyUpdates() { return UNKNOWN_KEY_UPDATES.get(); }

    public static void updateBlockState(long id, BlockPos local, int stateId) {
        KontraRenderData grid = KONTRAS.get(id);
        if (grid == null) return;
        Integer index = grid.indicesByLocal.get(local);
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg-C] stateUpd kontra={} local={} idx={} -> {}",
                id, local, index, Block.stateById(stateId).getBlock());
        if (index == null || index < 0 || index >= grid.states.length) {
            // THE boiler bug: create merges fluid tanks by swapping their blockstate, same block, so it
            // rides the cheap per-block payload. our local key missed and we just returned — that tank
            // kept the unmerged texture forever while its neighbours merged. never drop it silently.
            // bugopis chcial wiedziec CZY to klucz obok, czy komorka ktorej klient w ogole nie dostal.
            // sasiedzi odpowiadaja na to od razu: sa = zgubiony jeden delta, nie ma = zgubiony caly blok
            StringBuilder znani = new StringBuilder();
            for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values())
                if (grid.indicesByLocal.containsKey(local.relative(d))) znani.append(d).append(' ');
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info(
                "[Kender] kontra {} nie zna local={} ({}), sasiedzi ktorych zna: [{}], blokow={}, prosze o resync",
                id, local, Block.stateById(stateId).getBlock(),
                znani.isEmpty() ? "ZADNYCH" : znani.toString().trim(), grid.states.length);
            UNKNOWN_KEY_UPDATES.incrementAndGet();
            askResync(id);
            return;
        }
        BlockState state = Block.stateById(stateId);
        BlockState stateBefore = grid.states[index];
        grid.stampCell(local.getX(), local.getY(), local.getZ(), stateBefore, state);
        grid.states[index] = state;
        grid.localMap.put(local, state);
        grid.rebuildRenderMasksAround(local);
        if (stateBefore.canOcclude() != state.canOcclude()) grid.shapeVersion++;
        KontraHull.cellChanged(id, local.immutable(), index, stateBefore, state);
        if (KontraLightSpill.changesPropagation(stateBefore, state))
            KontraLightSpill.markDirty(grid);
        LOGICAL_STATES.put(grid.toGrid(local).asLong(), state);
        BlockEntity be = grid.blockEntities.get(local);
        if (be != null) {
            // same predicate the server grid uses — a finished piston move swaps moving_piston for the
            // real block, the stale moving BE would keep ghost-rendering the head forever
            if (be.isValidBlockState(state)) be.setBlockState(state);
            else {
                grid.blockEntities.remove(local);
                LOGICAL_BLOCK_ENTITIES.remove(grid.toGrid(local).asLong());
                be.setRemoved();
            }
        }
        grid.rustIds[index] = stateId;
        grid.rustDirty = true;
    }

    // one upload per frame instead of one per changed block. sixteen tanks merging in the same tick
    // is sixteen identical full-hull uploads otherwise, and Rust re-culls every face each time.
    static void flushRustBlocks() {
        for (KontraRenderData k : KONTRAS.values()) {
            if (!k.rustDirty) continue;
            k.rustDirty = false;
            if (k.states.length >= GIANT_BLOCKS) continue; // this mesh serves the instanced path, a giant bakes its own
            KenderBridge.setBlocks(k.id, k.offsets, k.rustIds);
            KenderBridge.markDirty(k.id);
        }
    }

    public static <T> T inGrid(KontraRenderData grid, Supplier<T> action) {
        KontraRenderData old = ACTIVE_GRID.get();
        ACTIVE_GRID.set(grid);
        try { return action.get(); }
        finally {
            if (old == null) ACTIVE_GRID.remove();
            else ACTIVE_GRID.set(old);
        }
    }

    public static <T> T outsideGrid(Supplier<T> action) {
        KontraRenderData old = ACTIVE_GRID.get();
        ACTIVE_GRID.remove();
        var lookupBypass = KhysScope.CLIENT_BLOCK_LOOKUP_BYPASS.enter();
        try { return action.get(); }
        finally {
            lookupBypass.close();
            if (old != null) ACTIVE_GRID.set(old);
        }
    }

    public static double[] gridPointToWorld(KontraRenderData grid, double x, double y, double z) {
        double lx=x-grid.gridAnchor.getX()-0.5, ly=y-grid.gridAnchor.getY()-0.5, lz=z-grid.gridAnchor.getZ()-0.5;
        double best=Double.POSITIVE_INFINITY;
        BlockPos nearest=null;
        float[] nearestOffset=null;
        for (var entry : grid.offsetsByLocal.entrySet()) {
            double dx=lx-entry.getKey().getX(), dy=ly-entry.getKey().getY(), dz=lz-entry.getKey().getZ();
            double distance=dx*dx+dy*dy+dz*dz;
            if (distance < best) { best=distance; nearest=entry.getKey(); nearestOffset=entry.getValue(); }
        }
        if (nearest == null || nearestOffset == null || best > 64.0 || grid.currPos == null || grid.currRot == null)
            return null;
        float ox=nearestOffset[0]+(float)(lx-nearest.getX());
        float oy=nearestOffset[1]+(float)(ly-nearest.getY());
        float oz=nearestOffset[2]+(float)(lz-nearest.getZ());
        float[] world=KoperPhys.localToWorld(ox, oy, oz, grid.currPos, grid.currRot);
        return new double[]{world[0],world[1],world[2]};
    }

    public static double[] boundGridPointToWorld(KontraRenderData grid, double x, double y, double z) {
        return boundGridPointAt(grid, x, y, z, grid.currPos, grid.currRot);
    }

    /** Same point, but in the pose the body is drawn at this frame. Anything drawn on the body uses this. */
    public static double[] boundGridPointToRender(KontraRenderData grid, double x, double y, double z, long nowNs) {
        float[] pos = renderPos(grid, nowNs);
        float[] rot = renderRot(grid, nowNs);
        return boundGridPointAt(grid, x, y, z, pos == null ? null : pos.clone(), rot == null ? null : rot.clone());
    }

    private static double[] boundGridPointAt(KontraRenderData grid, double x, double y, double z, float[] pos, float[] rot) {
        double lx=x-grid.gridAnchor.getX()-0.5, ly=y-grid.gridAnchor.getY()-0.5, lz=z-grid.gridAnchor.getZ()-0.5;
        double best=Double.POSITIVE_INFINITY;
        BlockPos nearest=null;
        float[] nearestOffset=null;
        for (var entry : grid.offsetsByLocal.entrySet()) {
            double dx=lx-entry.getKey().getX(), dy=ly-entry.getKey().getY(), dz=lz-entry.getKey().getZ();
            double distance=dx*dx+dy*dy+dz*dz;
            if (distance < best) { best=distance; nearest=entry.getKey(); nearestOffset=entry.getValue(); }
        }
        if (nearest == null || nearestOffset == null || pos == null || rot == null)
            return null;
        float ox=nearestOffset[0]+(float)(lx-nearest.getX());
        float oy=nearestOffset[1]+(float)(ly-nearest.getY());
        float oz=nearestOffset[2]+(float)(lz-nearest.getZ());
        float[] world=KoperPhys.localToWorld(ox, oy, oz, pos, rot);
        return new double[]{world[0],world[1],world[2]};
    }

    public static double[] worldPointToBoundGrid(KontraRenderData grid, double x, double y, double z) {
        if (grid.currPos == null || grid.currRot == null) return null;
        float dx=(float)x-grid.currPos[0], dy=(float)y-grid.currPos[1], dz=(float)z-grid.currPos[2];
        float[] q=grid.currRot;
        float iqx=-q[0], iqy=-q[1], iqz=-q[2];
        float tx=2*(iqy*dz-iqz*dy), ty=2*(iqz*dx-iqx*dz), tz=2*(iqx*dy-iqy*dx);
        float lx=dx+q[3]*tx+iqy*tz-iqz*ty;
        float ly=dy+q[3]*ty+iqz*tx-iqx*tz;
        float lz=dz+q[3]*tz+iqx*ty-iqy*tx;
        return new double[]{
            grid.gridAnchor.getX()+0.5+lx,
            grid.gridAnchor.getY()+0.5+ly,
            grid.gridAnchor.getZ()+0.5+lz
        };
    }

    public static double[] gridVectorToWorld(KontraRenderData grid, double x, double y, double z) {
        if (grid.currRot == null) return null;
        float[] world=KoperPhys.localToWorld((float)x,(float)y,(float)z,
            new float[]{0f,0f,0f},grid.currRot);
        return new double[]{world[0],world[1],world[2]};
    }

    public static BlockState gridBlockState(KontraRenderData grid, Level level, BlockPos gridPos) {
        BlockPos local = grid.toLocal(gridPos);
        BlockState own = grid.localMap.get(local);
        return own != null ? own : externalCell(grid, level, local).state();
    }

    public static BlockEntity gridBlockEntity(KontraRenderData grid, Level level, BlockPos gridPos) {
        BlockPos local = grid.toLocal(gridPos);
        if (grid.localMap.containsKey(local)) return ownedBlockEntity(grid, local);
        ClientExternal external = externalCell(grid, level, local);
        return external.state().isAir() ? null : outsideGrid(() -> level.getBlockEntity(external.pos()));
    }

    private static ClientExternal externalCell(KontraRenderData grid, Level level, BlockPos local) {
        ClientExternal cached = grid.externalCache.get(local.asLong());
        if (cached != null) return cached;
        float[] pos = grid.currPos, rot = grid.currRot;
        if (pos == null || rot == null) return new ClientExternal(BlockPos.ZERO, Blocks.AIR.defaultBlockState());
        float[] off = gridOffsetFor(grid, local);
        float[] center = KoperPhys.localToWorld(off[0], off[1], off[2], pos, rot);
        float[][] axes = KoperPhys.quaternionAxes(rot);
        float ex=.5f*(Math.abs(axes[0][0])+Math.abs(axes[1][0])+Math.abs(axes[2][0]));
        float ey=.5f*(Math.abs(axes[0][1])+Math.abs(axes[1][1])+Math.abs(axes[2][1]));
        float ez=.5f*(Math.abs(axes[0][2])+Math.abs(axes[1][2])+Math.abs(axes[2][2]));
        BlockPos bestPos = BlockPos.containing(center[0], center[1], center[2]);
        BlockState best = Blocks.AIR.defaultBlockState();
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int x=(int)Math.floor(center[0]-ex); x<=(int)Math.floor(center[0]+ex); x++)
            for (int y=(int)Math.floor(center[1]-ey); y<=(int)Math.floor(center[1]+ey); y++)
                for (int z=(int)Math.floor(center[2]-ez); z<=(int)Math.floor(center[2]+ez); z++) {
                    if (!KoperPhys.obbTouchesCell(center, axes, x, y, z)) continue;
                    BlockPos candidate = new BlockPos(x, y, z);
                    BlockState state = outsideGrid(() -> level.getBlockState(candidate));
                    if (state.isAir()) continue;
                    double dx=x+.5-center[0], dy=y+.5-center[1], dz=z+.5-center[2];
                    double distance=dx*dx+dy*dy+dz*dz;
                    if (distance < bestDistance) {
                        bestDistance=distance;
                        bestPos=candidate;
                        best=state;
                    }
                }
        ClientExternal result = new ClientExternal(bestPos, KoperPhys.stateToGrid(best, rot));
        grid.externalCache.put(local.asLong(), result);
        return result;
    }

    private static float[] gridOffsetFor(KontraRenderData grid, BlockPos local) {
        float[] exact = grid.offsetsByLocal.get(local);
        if (exact != null) return exact;
        for (var direction : net.minecraft.core.Direction.values()) {
            BlockPos neighbour = local.relative(direction);
            float[] off = grid.offsetsByLocal.get(neighbour);
            if (off != null) return new float[]{off[0]+local.getX()-neighbour.getX(),
                off[1]+local.getY()-neighbour.getY(), off[2]+local.getZ()-neighbour.getZ()};
        }
        float best = Float.POSITIVE_INFINITY;
        BlockPos nearest = null;
        float[] nearestOffset = null;
        for (var entry : grid.offsetsByLocal.entrySet()) {
            float dx=local.getX()-entry.getKey().getX(), dy=local.getY()-entry.getKey().getY();
            float dz=local.getZ()-entry.getKey().getZ(), distance=dx*dx+dy*dy+dz*dz;
            if (distance < best) { best=distance; nearest=entry.getKey(); nearestOffset=entry.getValue(); }
        }
        if (nearest == null) return new float[]{local.getX(), local.getY(), local.getZ()};
        return new float[]{nearestOffset[0]+local.getX()-nearest.getX(),
            nearestOffset[1]+local.getY()-nearest.getY(), nearestOffset[2]+local.getZ()-nearest.getZ()};
    }

    // fraction through the current tick. pose is latched at client-tick START, so partialTick IS this
    // exact tick window — the same clock the player + camera interpolate on. no nanoTime drift against
    // the tick grid means a falling kontra glides in lockstep with everything else instead of shimmering.
    public static float renderAlpha(KontraRenderData k, long nowNs) {
        if (k == null) return 1.0f;
        float pt = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
        return pt < 0f ? 0f : (pt > 1f ? 1f : pt);
    }

    public static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    public static float[] renderPos(KontraRenderData k, long nowNs) {
        if (k == null || k.currPos == null) return null;
        if (k.prevPos == null) return k.currPos;
        float a = renderAlpha(k, nowNs);
        float[] out = k.renderPosScratch;
        out[0] = lerp(k.prevPos[0], k.currPos[0], a);
        out[1] = lerp(k.prevPos[1], k.currPos[1], a);
        out[2] = lerp(k.prevPos[2], k.currPos[2], a);
        return out;
    }

    public static float[] renderRot(KontraRenderData k, long nowNs) {
        if (k == null || k.currRot == null) return null;
        if (k.prevRot == null) return k.currRot;
        float a = renderAlpha(k, nowNs);
        float px = k.prevRot[0], py = k.prevRot[1], pz = k.prevRot[2], pw = k.prevRot[3];
        float cx = k.currRot[0], cy = k.currRot[1], cz = k.currRot[2], cw = k.currRot[3];
        double dot = px * cx + py * cy + pz * cz + pw * cw;
        if (dot < 0.0) {
            dot = -dot;
            cx = -cx; cy = -cy; cz = -cz; cw = -cw;
        }
        double s0;
        double s1;
        if (dot > 0.9995) {
            s0 = 1.0 - a;
            s1 = a;
        } else {
            dot = Math.max(0.0, Math.min(1.0, dot));
            double theta0 = Math.acos(dot);
            double theta = theta0 * a;
            double sinTheta = Math.sin(theta);
            double sinTheta0 = Math.sin(theta0);
            s0 = Math.cos(theta) - dot * sinTheta / sinTheta0;
            s1 = sinTheta / sinTheta0;
        }
        float x = (float)(s0 * px + s1 * cx);
        float y = (float)(s0 * py + s1 * cy);
        float z = (float)(s0 * pz + s1 * cz);
        float w = (float)(s0 * pw + s1 * cw);
        float len = (float)Math.sqrt(x * x + y * y + z * z + w * w);
        float[] out = k.renderRotScratch;
        if (len > 1.0e-6f) {
            out[0] = x / len; out[1] = y / len; out[2] = z / len; out[3] = w / len;
        } else {
            out[0] = 0f; out[1] = 0f; out[2] = 0f; out[3] = 1f;
        }
        return out;
    }

    // used by ClientLevelAccessMixin — returns physics block state at worldPos or null
    // mirrors SuperStateManager.getBlockStateAt() but client-side
    public static BlockState getClientBlockStateAt(BlockPos worldPos) {
        return getClientBlockStateAt(worldPos, System.nanoTime());
    }

    private static BlockState getClientBlockStateAt(BlockPos worldPos, long nowNs) {
        if (KONTRAS.isEmpty()) return null;
        for (KontraRenderData k : KenderBodyBuckets.near(worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5)) {
            float[] p = renderPos(k, nowNs);
            float[] r = renderRot(k, nowNs);
            if (p == null || r == null) continue;

            BlockPos local = localAtWorldCell(k, worldPos, p, r);
            BlockState bs = local != null ? k.localMap.get(local) : null;
            if (bs != null) return bs;
        }
        return null;
    }

    // a body holding fluid near a world box, under this tick's pose
    public static boolean bodyFluidNear(double x0, double y0, double z0, double x1, double y1, double z1) {
        if (KONTRAS.isEmpty()) return false;
        double cx = (x0 + x1) * 0.5, cy = (y0 + y1) * 0.5, cz = (z0 + z1) * 0.5;
        double half = Math.sqrt((x1 - x0) * (x1 - x0) + (y1 - y0) * (y1 - y0) + (z1 - z0) * (z1 - z0)) * 0.5;
        for (KontraRenderData k : KenderBodyBuckets.withFluid()) {
            float[] p = phasePos(k);
            if (p == null || k.states == null) continue;
            if (!com.koper.koper_lib.physics.KhysBodyFluids.holdsFluid(k.states, java.util.Arrays.asList(k.states))) continue;
            Float radius = RADII.get(k.id);
            double r = (radius == null ? 8.0 : radius) + half + 1.0;
            double dx = cx - p[0], dy = cy - p[1], dz = cz - p[2];
            if (dx * dx + dy * dy + dz * dz <= r * r) return true;
        }
        return false;
    }

    // body poses step forward at the START of a client tick, entities move after that and this turns true at
    // the END. an entity's own reads during its tick (its fluid check, a click) must use the pose it stood
    // in: the previous one until entities moved, the current one after
    public static volatile boolean entitiesMoved = false;
    public static float[] phasePos(KontraRenderData k) { return !entitiesMoved && k.prevPos != null ? k.prevPos : k.currPos; }
    public static float[] phaseRot(KontraRenderData k) { return !entitiesMoved && k.prevRot != null ? k.prevRot : k.currRot; }

    // the body block at a world cell under the pose of the tick entities are in
    public static BlockState tickBlockStateAt(BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return null;
        for (KontraRenderData k : KenderBodyBuckets.near(worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5)) {
            float[] p = phasePos(k), r = phaseRot(k);
            if (p == null || r == null) continue;
            BlockPos local = localAtWorldCell(k, worldPos, p, r);
            BlockState bs = local != null ? k.localMap.get(local) : null;
            if (bs != null) return bs;
        }
        return null;
    }

    public static boolean anyBodies() { return !KONTRAS.isEmpty(); }

    // solid-block lookup for BlockCollisions (KontraSolidBook.CLIENT). uses the CURRENT server
    // transform, not the render lerp — collision has to agree with the server, not the eye candy
    public static BlockState alignedSolidAt(BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return null;
        for (KontraRenderData k : KenderBodyBuckets.near(worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5)) {
            if (!k.aligned) continue;
            float[] p = k.currPos;
            float[] r = k.currRot;
            if (p == null || r == null) continue;
            BlockPos local = localAtWorldCell(k, worldPos, p, r);
            BlockState bs = local != null ? k.localMap.get(local) : null;
            if (bs != null) return bs;
        }
        return null;
    }

    /** Id of the parked, grid-aligned body that fills this world cell, 0 when none does. */
    public static long alignedOwnerAt(BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return 0L;
        for (KontraRenderData k : KenderBodyBuckets.near(worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5)) {
            if (!k.aligned) continue;
            float[] p = k.currPos;
            float[] r = k.currRot;
            if (p == null || r == null) continue;
            BlockPos local = localAtWorldCell(k, worldPos, p, r);
            if (local != null && k.localMap.get(local) != null) return k.id;
        }
        return 0L;
    }

    // is any body's bounding sphere within reach of this vertical segment (x, z, from y0 up to y1)? the cheap
    // question a per-entity, per-frame caller asks first, so 100+ parked bodies cost one pass and no cell lookups
    public static boolean anyBodyNearColumn(double x, double y0, double y1, double z, double reach) {
        if (KONTRAS.isEmpty()) return false;
        for (KontraRenderData k : KONTRAS.values()) {
            float[] p = k.currPos;
            if (p == null) continue;
            Float radius = RADII.get(k.id);
            double r = (radius == null ? 8.0 : radius) + reach;
            double dx = x - p[0], dz = z - p[2];
            double dy = p[1] < y0 ? y0 - p[1] : p[1] > y1 ? p[1] - y1 : 0;
            if (dx * dx + dy * dy + dz * dz <= r * r) return true;
        }
        return false;
    }

    // the block a kontra holds in this world cell at its current transform, aligned or not. for gameplay
    // reads the client has to answer itself (climbing), never for drawing
    public static BlockState currentStateAt(BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return null;
        for (KontraRenderData k : KenderBodyBuckets.near(worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5)) {
            float[] p = k.currPos, r = k.currRot;
            if (p == null || r == null) continue;
            BlockPos local = localAtWorldCell(k, worldPos, p, r);
            BlockState bs = local != null ? k.localMap.get(local) : null;
            if (bs != null) return bs;
        }
        return null;
    }

    // the block holding this very point. a world cell on a turned or moving body can have its middle in the
    // neighbour of the block the point is in
    public static BlockState currentStateAt(net.minecraft.world.phys.Vec3 at) {
        if (KONTRAS.isEmpty()) return null;
        for (KontraRenderData k : KenderBodyBuckets.near(at.x, at.y, at.z)) {
            float[] p = k.currPos, r = k.currRot;
            if (p == null || r == null) continue;
            BlockPos local = localAtPoint(k, at.x, at.y, at.z, p, r);
            BlockState bs = local != null ? k.localMap.get(local) : null;
            if (bs != null) return bs;
        }
        return null;
    }

    // same walk as above but answering with the SHAPE. has to exist or the client keeps using the
    // state shape (empty for a micro block) while the server uses the real cells, and you get
    // rubber-banded off a parked lift
    public static java.util.List<net.minecraft.world.phys.AABB> alignedShapeAt(BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return null;
        for (KontraRenderData k : KenderBodyBuckets.near(worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5)) {
            if (!k.aligned) continue;
            float[] p = k.currPos;
            float[] r = k.currRot;
            if (p == null || r == null) continue;
            BlockPos local = localAtWorldCell(k, worldPos, p, r);
            BlockState bs = local != null ? k.localMap.get(local) : null;
            if (bs == null) continue;
            return KhysShapeCache.inWorldAxes(KhysShapeCache.get(bs, k.localData.get(local)), k.alignedRotation);
        }
        return null;
    }

    private static BlockPos localAtWorldCell(KontraRenderData k, BlockPos worldPos, float[] p, float[] r) {
        return localAtPoint(k, worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5, p, r);
    }

    // the kontra cell holding a world point under the given pose, null when the point is outside it
    public static BlockPos localAtPoint(KontraRenderData k, double px, double py, double pz, float[] p, float[] r) {
        if (k.offsets.length < 3) return null;
        double dx = px - p[0];
        double dy = py - p[1];
        double dz = pz - p[2];
        Float radius = RADII.get(k.id);
        if (radius != null && dx*dx + dy*dy + dz*dz > (radius+1.0)*(radius+1.0)) return null;
        double norm = Math.sqrt((double)r[0]*r[0] + (double)r[1]*r[1] + (double)r[2]*r[2] + (double)r[3]*r[3]);
        if (!Double.isFinite(norm) || norm < 1e-12) return null;
        double qx=-r[0]/norm, qy=-r[1]/norm, qz=-r[2]/norm, qw=r[3]/norm;
        double tx=2*(qy*dz-qz*dy), ty=2*(qz*dx-qx*dz), tz=2*(qx*dy-qy*dx);
        double lx=dx+qw*tx+qy*tz-qz*ty;
        double ly=dy+qw*ty+qz*tx-qx*tz;
        double lz=dz+qw*tz+qx*ty-qy*tx;
        if (!Double.isFinite(lx) || !Double.isFinite(ly) || !Double.isFinite(lz)) return null;
        if (k.offsetBuckets != null) return localAtIrregularOffset(k, lx, ly, lz);
        // logical keys survive recentering; a centroid offset is not that key
        long x=Math.round(lx + k.locals[0] - (double)k.offsets[0]);
        long y=Math.round(ly + k.locals[1] - (double)k.offsets[1]);
        long z=Math.round(lz + k.locals[2] - (double)k.offsets[2]);
        if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || y < Integer.MIN_VALUE || y > Integer.MAX_VALUE
            || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) return null;
        return new BlockPos((int)x, (int)y, (int)z);
    }

    private static Map<BlockPos, it.unimi.dsi.fastutil.ints.IntArrayList> offsetBuckets(float[] offsets, int[] locals) {
        if (offsets.length < 3) return null;
        double bx=locals[0]-(double)offsets[0], by=locals[1]-(double)offsets[1], bz=locals[2]-(double)offsets[2];
        boolean uniform = true;
        for (int i=0; i<offsets.length; i+=3) {
            if (Math.abs(locals[i]-(double)offsets[i]-bx) > 1e-4
                || Math.abs(locals[i+1]-(double)offsets[i+1]-by) > 1e-4
                || Math.abs(locals[i+2]-(double)offsets[i+2]-bz) > 1e-4) {
                uniform = false;
                break;
            }
        }
        if (uniform) return null;
        // addon bodies may have non-grid offsets; bucket those once, never scan the hull per query
        var buckets = new HashMap<BlockPos, it.unimi.dsi.fastutil.ints.IntArrayList>();
        for (int i=0; i<offsets.length; i+=3) {
            if (!Float.isFinite(offsets[i]) || !Float.isFinite(offsets[i+1]) || !Float.isFinite(offsets[i+2])) continue;
            BlockPos cell = BlockPos.containing(offsets[i], offsets[i+1], offsets[i+2]);
            buckets.computeIfAbsent(cell, ignored -> new it.unimi.dsi.fastutil.ints.IntArrayList()).add(i/3);
        }
        return buckets;
    }

    private static BlockPos localAtIrregularOffset(KontraRenderData k, double x, double y, double z) {
        double minX=Math.floor(x-0.5), maxX=Math.floor(x+0.5);
        double minY=Math.floor(y-0.5), maxY=Math.floor(y+0.5);
        double minZ=Math.floor(z-0.5), maxZ=Math.floor(z+0.5);
        if (minX < Integer.MIN_VALUE || maxX > Integer.MAX_VALUE || minY < Integer.MIN_VALUE || maxY > Integer.MAX_VALUE
            || minZ < Integer.MIN_VALUE || maxZ > Integer.MAX_VALUE) return null;
        int nearest = -1;
        double best = Double.POSITIVE_INFINITY;
        for (long bx=(long)minX; bx<=maxX; bx++) for (long by=(long)minY; by<=maxY; by++) for (long bz=(long)minZ; bz<=maxZ; bz++) {
            var candidates = k.offsetBuckets.get(new BlockPos((int)bx, (int)by, (int)bz));
            if (candidates == null) continue;
            for (int j=0; j<candidates.size(); j++) {
                int i=candidates.getInt(j)*3;
                double dx=x-k.offsets[i], dy=y-k.offsets[i+1], dz=z-k.offsets[i+2];
                if (Math.abs(dx)>0.5 || Math.abs(dy)>0.5 || Math.abs(dz)>0.5) continue;
                double distance=dx*dx+dy*dy+dz*dz;
                if (distance < best) { best=distance; nearest=i; }
            }
        }
        return nearest < 0 ? null : new BlockPos(k.locals[nearest], k.locals[nearest+1], k.locals[nearest+2]);
    }

    // client mirror of KoperPhys.eyeBoxHasPhysicsBlock — kills fake suffocation from ClientLevelAccessMixin.
    // vanilla isInWall samples a width*0.8 box, so we check that whole footprint not just the eye cell
    public static boolean eyeBoxHasPhysicsBlock(double eyeX, double eyeY, double eyeZ, double width) {
        if (KONTRAS.isEmpty()) return false;
        long nowNs = System.nanoTime();
        double f = width * 0.4;
        int minX = (int)Math.floor(eyeX - f), maxX = (int)Math.floor(eyeX + f);
        int minZ = (int)Math.floor(eyeZ - f), maxZ = (int)Math.floor(eyeZ + f);
        // 0.06 covers isInWall (1e-6 plane) AND the screen-overlay 8-corner sampling (eye ± 0.05*scale)
        int minY = (int)Math.floor(eyeY - 0.06), maxY = (int)Math.floor(eyeY + 0.06);
        for (int x = minX; x <= maxX; x++)
            for (int y = minY; y <= maxY; y++)
                for (int z = minZ; z <= maxZ; z++)
                    if (getClientBlockStateAt(new BlockPos(x, y, z), nowNs) != null) return true;
        return false;
    }
}
