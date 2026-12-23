package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperRec;
import com.koper.koper_lib.physics.body.KhysBodyLedger;
import com.koper.koper_lib.physics.cell.KhysCellIndex;
import com.koper.koper_lib.physics.world.KhysWorlds;
import com.koper.koper_lib.physics.cell.KhysCellIndex.GridCell;
import com.koper.koper_lib.physics.scope.KhysScope;
import com.koper.koper_lib.physics.weight.KhysWeightBook;
import com.koper.koper_lib.network.KenderRemovePayload;
import com.koper.koper_lib.network.KenderSpawnPayload;
import com.koper.koper_lib.network.KenderUpdatePayload;
import com.koper.koper_lib.network.KoperNetworking;
import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.joint.KhysJoints;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

// Server side of Khysics: every live body (kontraktion), what it is made of, where it is and how the
// world sees it. The native engine owns the simulation; this class turns Minecraft blocks into bodies
// and back, and keeps the world consistent with what the engine says.
//
// State with invariants lives in its own class, this file owns the behaviour:
//   KONTRAS          block lists, block entities and grids of every body (KontraEntry)
//   BODIES           pose, previous pose, save transform, sleep, self-right   (body/KhysBodyLedger)
//   WORLDS           level keys, native world handles, bodies per level       (world/KhysWorlds)
//   CELLS            which body owns a logical or physical cell               (cell/KhysCellIndex)
//   JOINTS           one record per joint                                     (joint/KhysJoints)
//   KhysScope        per-thread lookup contexts (real world, grid placement…) (scope/KhysScope)
//
// Sections, in file order (search for "// ── name"):
//   worlds · pose, transform and save transform · projection: physics blocks seen from the world ·
//   riders and spawns on parked bodies · aligned bodies as plain blocks · spawn: world blocks become
//   a body · per-block physics data sent to the engine · assemblies · joints · seats, aero mode and
//   direct body controls · tick · break and remove blocks on a grid · logical grid · physical
//   projection · grid events · grid use · block entity data for clients · cell indexes · client sync ·
//   one grid cell changed · logic contacts · destroy, self-right and restore · session end · wand
//   selections · frames · levels with bodies · splits · piloting · pose ledger
public class KoperPhys {

    // set while vanilla Level.setBlock is running. it re-reads the cell straight after writing and
    // compares: newState == state, and only THEN notifies clients. hand it the kontra projection
    // there and the compare fails, markAndNotifyBlock never runs, and the client is never told the
    // block went away — a ghost with collision, which is exactly what koper kept getting
    private static final ThreadLocal<int[]> WORLD_WRITE_DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    public static void worldWriteIn()  { WORLD_WRITE_DEPTH.get()[0]++; }
    public static void worldWriteOut() { int[] d = WORLD_WRITE_DEPTH.get(); if (d[0] > 0) d[0]--; }
    public static boolean worldWriting() { return WORLD_WRITE_DEPTH.get()[0] > 0; }
    private static final ThreadLocal<Boolean> LOGIC_REFRESH_ACTIVE = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<java.util.ArrayDeque<Long>> DEFERRED_LOGIC_BOOTSTRAPS =
        ThreadLocal.withInitial(java.util.ArrayDeque::new);
    private static final ThreadLocal<Boolean> LOGIC_DRAIN_ACTIVE = ThreadLocal.withInitial(() -> false);
    // tracks previous chunk-load state per kontraktion — only send SetSleepAllowed when it changes
    // sending every 20 ticks resets Rapier activation struct → disrupts settling

    // wing blocks — high lift, low drag. wool/leaves/glass/scaffolding etc.
    static final TagKey<Block> LIGHT_BLOCKS = TagKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath("koperlib", "light"));
    // hold an item in this tag (or the physics wand) while standing on a ship → you steer it
    static final TagKey<net.minecraft.world.item.Item> HELM = TagKey.create(Registries.ITEM, Identifier.fromNamespaceAndPath("koperlib", "helm"));

    private static final KhysBodyLedger            BODIES          = new KhysBodyLedger();
    private static final KhysWorlds                WORLDS          = new KhysWorlds();
    private static final Map<Long, KontraEntry>     KONTRAS         = new ConcurrentHashMap<>();
    private static final Map<Object, ServerLevel>   LEVEL_TICKS     = Collections.synchronizedMap(new WeakHashMap<>());
    private static final KhysCellIndex CELLS = new KhysCellIndex();
    private static final int                        SELF_RIGHT_COOLDOWN = 60; // ticks (3s at 20Hz)
    // NOT a speed limit (koper: kontra moze zapierdalac ile chce) — only a teleport/NaN net
    private static final double                     KONTRA_EMERGENCY_DELTA_BT = 50.0;
    // world cells just removed via the kontra break path → ServerBreakMixin uses this so the vanilla
    // STOP_DESTROY completion can't double-break the same/neighbour cell or chew a real block there
    private static final Map<Long, Long>            RECENT_KONTRA_BREAKS = new ConcurrentHashMap<>();
    // debug only — one-shot settle log per kontra to tell physics-rest-Y apart from render offset (half-under-map)
    private static final Set<String>                BE_TICK_ERRORS = ConcurrentHashMap.newKeySet();

    private KoperPhys() {}

    // create kinetics: Network/Source are coords from whatever space the BE was serialized in — garbage
    // after any world<->grid move (and in old saves). stale net = machine frozen until something pokes it
    // with an update. strip and the BE re-initializes like freshly placed (the path that provably works).
    public static void stripKineticNbt(net.minecraft.nbt.CompoundTag tag) {
        if (!tag.getStringOr("id", "").startsWith("create:")) return;
        for (String k : new String[]{"Network", "Source", "Speed", "Stress", "Capacity",
                "AddedStress", "AddedCapacity", "NeedsSpeedUpdate", "Sequence"})
            tag.remove(k);
    }

    /**
     * Last word on a block entity's saved tag before it loads in its new cell. A mod whose block entity
     * notices being moved by comparing a saved position needs that position to be there; one saved
     * before its first tick has none, and then the move goes unnoticed.
     */
    @FunctionalInterface
    public interface RelocationFixer {
        void fix(BlockEntity oldBe, net.minecraft.nbt.CompoundTag tag);
    }

    public static final java.util.List<RelocationFixer> RELOCATION_FIXERS = new java.util.concurrent.CopyOnWriteArrayList<>();

    private static BlockEntity relocateBlockEntity(BlockEntity oldBe, BlockPos newPos, BlockState state, ServerLevel level) {
        if (oldBe == null) return null;
        // a be left behind by a block that since changed: loading it onto the new state only makes vanilla throw
        if (!oldBe.getType().isValid(state)) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] dropped a stale {} be, the cell now holds {}",
                net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(oldBe.getType()), state);
            return null;
        }
        try {
            var tag = oldBe.saveWithFullMetadata(level.registryAccess());
            stripKineticNbt(tag);
            for (var fixer : RELOCATION_FIXERS) fixer.fix(oldBe, tag);
            BlockEntity moved = BlockEntity.loadStatic(newPos, state, tag, level.registryAccess());
            if (moved != null) moved.setLevel(level);
            else com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] couldn't relocate BE {} to {}", oldBe.getType(), newPos);
            return moved;
        } catch (Throwable ex) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] BE relocate failed for {} to {}", oldBe.getType(), newPos, ex);
            return null;
        }
    }

    // set once at SERVER_STARTED — included in levelKey to isolate different world saves
    public static void setWorldSave(String name) { WORLDS.save(name); }

    public static void bindLevelTicks(Object ticks, ServerLevel level) {
        if (ticks != null) LEVEL_TICKS.put(ticks, level);
    }

    public static ServerLevel levelForTicks(Object ticks) {
        return LEVEL_TICKS.get(ticks);
    }

    // ── worlds ──────────────────────────────────────────────────────────────────────
    // one native physics world per level, owned by KhysWorlds (keys include the save name so
    // two saves never share a world). created on first use, destroyed in clearAll

    public static long getWorldHandle(ServerLevel level) {
        return WORLDS.handle(level, l -> {
            long wh = KoperPhysBridge.createWorld();
            if (wh > 0) {
                try {
                    com.koper.koper_lib.physics.dim.KhysDimensions.configure(wh, l);
                } catch (IllegalStateException failed) {
                    KoperPhysBridge.destroyWorld(wh);
                    throw failed;
                }
                KoperPhysBridge.setHullMinBlocks(wh, KhysicsConfig.get().kontraHullMinBlocks);
            }
            return wh;
        });
    }

    // includes world save name so World A's "overworld" ≠ World B's "overworld"
    public static String levelKey(ServerLevel level) {
        return WORLDS.key(level);
    }

    public static ServerLevel levelFor(KontraEntry entry) {
        return entry == null ? null : WORLDS.level(entry.levelKey());
    }

    // ── pose, transform and save transform ──────────────────────────────────────────
    // the server copy of each body's pose comes from the native snapshot (KhysBodyLedger). the save
    // transform is the pose written to disk: a resting body keeps its last saved pose so jitter never
    // accumulates across restarts. also the move-validation and fall-damage answers for riders

    public static Map<Long, KontraEntry> all() { return Collections.unmodifiableMap(KONTRAS); }
    static float[] bodyPos(long id) { return BODIES.pos.get(id); }

    public static String giantsStatsLine(ServerLevel level) {
        long handle = getWorldHandle(level);
        float[] p = handle > 0 ? KoperPhysBridge.profile(handle) : null;
        String physics = p == null ? "no profile" : String.format(java.util.Locale.ROOT,
            "step %.2f ms (sections %.2f, fluid+aero %.2f, solver %.2f, joints %.2f, post %.2f)", p[0], p[1], p[2], p[3], p[4], p[5]);
        return String.format(java.util.Locale.ROOT, "[giants] bodies=%d server tick %.1f ms, khysics tick %.2f ms, %s",
            KONTRAS.size(), level.getServer().getAverageTickTimeNanos() / 1.0e6, serverTickMs, physics);
    }

    public static float[] getCachedPos(long id) { return BODIES.pos.get(id); }
    public static float[] getCachedRot(long id) { return BODIES.rot.get(id); }
    static void installFrozenPose(long id,float[] raw) {
        BODIES.pos.put(id,new float[]{raw[0],raw[1],raw[2]});
        BODIES.rot.put(id,new float[]{raw[3],raw[4],raw[5],raw[6]});
    }


    public static void suppressTerrainCollision(ServerLevel level, BlockPos pos) {
        com.koper.koper_lib.physics.terrain.TerrainSlurper.suppressBlockCollision(level, pos);
    }

    public static void restoreTerrainCollision(ServerLevel level, BlockPos pos) {
        com.koper.koper_lib.physics.terrain.TerrainSlurper.restoreBlockCollision(level, pos);
    }

    public static boolean isTerrainCollisionSuppressed(ServerLevel level, BlockPos pos) {
        return com.koper.koper_lib.physics.terrain.TerrainSlurper
            .isBlockCollisionSuppressed(level, pos);
    }

    public static boolean translateKontraktion(long id, float dx, float dy, float dz) {
        KontraEntry data = KONTRAS.get(id);
        float[] pos = BODIES.pos.get(id);
        float[] rot = BODIES.rot.getOrDefault(id, new float[]{0f, 0f, 0f, 1f});
        if (data == null || pos == null) return false;
        float[] moved = new float[]{pos[0] + dx, pos[1] + dy, pos[2] + dz};
        KoperPhysBridge.setTransform(data.worldHandle(), id,
            moved[0], moved[1], moved[2], rot[0], rot[1], rot[2], rot[3]);
        BODIES.pos.put(id, moved);
        BODIES.pendingPose.put(id, new com.koper.koper_lib.physics.body.KhysPendingPose(moved, rot, tickCounter));
        clearSaveTransform(id);
        return true;
    }

    public static boolean setKontraktionTransform(long id,
                                                  float px, float py, float pz,
                                                  float qx, float qy, float qz, float qw) {
        if (!Float.isFinite(px) || !Float.isFinite(py) || !Float.isFinite(pz)
                || !Float.isFinite(qx) || !Float.isFinite(qy)
                || !Float.isFinite(qz) || !Float.isFinite(qw)) return false;
        KontraEntry data = KONTRAS.get(id);
        if (data == null) return false;
        org.joml.Quaternionf rotation = new org.joml.Quaternionf(qx, qy, qz, qw);
        if (rotation.lengthSquared() < 1.0e-8f) return false;
        rotation.normalize();
        KoperPhysBridge.setTransform(data.worldHandle(), id, px, py, pz,
            rotation.x, rotation.y, rotation.z, rotation.w);
        BODIES.pos.put(id, new float[]{px, py, pz});
        BODIES.rot.put(id, new float[]{rotation.x, rotation.y, rotation.z, rotation.w});
        BODIES.pendingPose.put(id, new com.koper.koper_lib.physics.body.KhysPendingPose(
            new float[]{px, py, pz}, new float[]{rotation.x, rotation.y, rotation.z, rotation.w}, tickCounter));
        clearSaveTransform(id);
        return true;
    }

    /**
     * Moves one connected joint island without letting the solver drag its children behind.
     * The ignored joint is normally the old world bearing currently being replaced.
     */
    public static int rebaseJointAssembly(long rootId, long ignoredJointId,
                                          float px, float py, float pz,
                                          float qx, float qy, float qz, float qw) {
        float[] rootPos = BODIES.pos.get(rootId);
        float[] rootRot = BODIES.rot.get(rootId);
        if (rootPos == null || rootRot == null || !KONTRAS.containsKey(rootId)) return 0;

        org.joml.Quaternionf target = new org.joml.Quaternionf(qx, qy, qz, qw);
        if (target.lengthSquared() < 1.0e-8f) return 0;
        target.normalize();
        org.joml.Quaternionf oldRoot = new org.joml.Quaternionf(
            rootRot[0], rootRot[1], rootRot[2], rootRot[3]).normalize();
        org.joml.Quaternionf delta = new org.joml.Quaternionf(target)
            .mul(new org.joml.Quaternionf(oldRoot).conjugate());

        java.util.Set<Long> island = new java.util.HashSet<>();
        java.util.ArrayDeque<Long> queue = new java.util.ArrayDeque<>();
        island.add(rootId);
        queue.add(rootId);
        while (!queue.isEmpty()) {
            long body = queue.removeFirst();
            for (var joint : JOINTS.all()) {
                if (joint.id() == ignoredJointId) continue;
                long[] ends = joint.ends();
                long other = ends[0] == body ? ends[1] : ends[1] == body ? ends[0] : 0L;
                if (other > 0L && KONTRAS.containsKey(other) && island.add(other)) queue.add(other);
            }
        }

        int moved = 0;
        for (long body : island) {
            float[] oldPos = BODIES.pos.get(body);
            float[] oldRot = BODIES.rot.get(body);
            if (oldPos == null || oldRot == null) continue;
            org.joml.Vector3f relative = new org.joml.Vector3f(
                oldPos[0] - rootPos[0], oldPos[1] - rootPos[1], oldPos[2] - rootPos[2]);
            delta.transform(relative);
            org.joml.Quaternionf rotation = new org.joml.Quaternionf(delta).mul(
                new org.joml.Quaternionf(oldRot[0], oldRot[1], oldRot[2], oldRot[3])).normalize();
            if (setKontraktionTransform(body,
                    px + relative.x, py + relative.y, pz + relative.z,
                    rotation.x, rotation.y, rotation.z, rotation.w)) moved++;
        }
        return moved;
    }

    // frozen save transform per kontra — persistence idempotency. each reload the body re-settles a hair
    // (Rapier doesn't land bit-identically), and re-saving that drift accumulates → after a few reloads the
    // kontra is visibly off / its world collision goes haywire. so while a kontra stays within ~1 block of
    // its last-saved spot (i.e. it's resting, only drifting), we persist the LAST-SAVED transform, not the
    // drifted live one → restore is deterministic → no accumulation. a kontra that actually moves updates it.
    public static float[] getSaveTransform(long id) {
        float[] pos = BODIES.pos.get(id);
        if (pos == null) return null;
        float[] rot = BODIES.rot.getOrDefault(id, new float[]{0f,0f,0f,1f});
        float[] stable = BODIES.saveTransform.get(id);
        if (stable != null) {
            double dx = pos[0]-stable[0], dy = pos[1]-stable[1], dz = pos[2]-stable[2];
            // resting jitter only. this used to keep anything that moved under a block, rotation not even
            // looked at: a spinning rotor or a sagging part got saved up to a block and a turn off and
            // came back with its joint stretched
            double dot = Math.abs(rot[0]*stable[3] + rot[1]*stable[4] + rot[2]*stable[5] + rot[3]*stable[6]);
            if (dx*dx + dy*dy + dz*dz < 0.0025 && dot > 0.99995) return stable;
        }
        float[] live = { pos[0],pos[1],pos[2], rot[0],rot[1],rot[2],rot[3] };
        BODIES.saveTransform.put(id, live);
        return live;
    }
    public static void clearSaveTransform(long id) { BODIES.saveTransform.remove(id); }
    public static void pinSaveTransform(long id, float[] pos, float[] rot) {
        if (pos == null || rot == null) return;
        BODIES.saveTransform.put(id, new float[]{ pos[0],pos[1],pos[2], rot[0],rot[1],rot[2],rot[3] });
    }

    // delta position from last poseLedger() call - 20Hz, used by steering/terrain lead
    public static float[] getKontraVelocity(long id) {
        float[] last = BODIES.lastDelta.get(id);
        if (last != null) return last.clone();
        float[] pos  = BODIES.pos.get(id);
        float[] prev = BODIES.prevPos.get(id);
        if (pos == null || prev == null) return null;
        return new float[]{ pos[0]-prev[0], pos[1]-prev[1], pos[2]-prev[2] };
    }

    // fresh ride state — the player is being carried, movement validation must chill out.
    // the mind on the entity IS the ride bookkeeping now, no side tables
    public static boolean isRiding(Entity entity) {
        return KontraGlue.tracked(entity);
    }

    // loose "moved wrongly" gate: riding, OR anywhere near ANY kontra. aligned ones used to stay
    // strict, but their detection eps lets the hull sit up to 0.06 off the cells — brushing that
    // wall while jumping read as "colliding with something new" and the server teleported the
    // player right back down. looked exactly like the jump doing nothing.
    public static boolean softMoveValidation(ServerPlayer player) {
        if (player == null) return false;
        if (isRiding(player)) return true;
        if (KONTRAS.isEmpty()) return false;
        String key = levelKey((ServerLevel) player.level());
        for (var e : KONTRAS.entrySet()) {
            KontraEntry d = e.getValue();
            if (!d.levelKey().equals(key)) continue;
            float[] p = BODIES.pos.get(e.getKey());
            if (p == null) continue;
            double dx = player.getX() - p[0], dy = player.getY() - p[1], dz = player.getZ() - p[2];
            double reach = d.cachedRadius + 4.0;
            if (dx*dx + dy*dy + dz*dz <= reach * reach) return true;
        }
        return false;
    }

    // no fall damage while riding, and none when landing on a deck that's moving vertically —
    // only a genuinely parked kontra hurts like normal ground
    public static boolean shouldEatFallDamage(net.minecraft.world.entity.LivingEntity entity) {
        if (isRiding(entity)) return true;
        if (KONTRAS.isEmpty() || !(entity.level() instanceof ServerLevel)) return false;
        KontraRide.Ride probe = KontraRide.serverClamp(entity, new Vec3(0, -0.3, 0));
        if (probe == null || !probe.onGround || probe.kontraId == 0) return false;
        float[] vel = getKontraVelocity(probe.kontraId);
        return vel != null && Math.abs(vel[1]) > 0.02f;
    }

    // ── projection: physics blocks seen from the world ──────────────────────────────
    // a moving body covers world cells it is not stored in. reads at those cells answer with its block
    // (collision, light, redstone, placement checks), writes there are routed into its grid. without
    // this a body would be invisible to everything vanilla does around it

    /**
     * False when no body has a logical or physical cell at exactly this world position, so a world
     * read there can go straight to vanilla. One index read and at most two primitive map lookups:
     * the block access mixins ask this before their scope checks, on every world getBlockState.
     */
    public static boolean mayProjectAt(ServerLevel level, BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return false;
        var index = CELLS.read(levelKey(level));
        if (index == null) return false;
        long packed = worldPos.asLong();
        // logical cells are keyed by grid position (anchor + local), all of them inside the grid region.
        // both callers come here only from outside it, where that lookup can never hit
        if (!KontraGrid.inGridRegion(worldPos)) return index.ownerCount(packed) > 0;
        return index.logical(packed) != null || index.ownerCount(packed) > 0;
    }

    /** {@link #mayProjectAt(ServerLevel, BlockPos)} for a cell outside the grid region, without a BlockPos. */
    public static boolean mayProjectAt(ServerLevel level, int x, int y, int z) {
        if (KONTRAS.isEmpty()) return false;
        var index = CELLS.read(levelKey(level));
        return index != null && index.ownerCount(BlockPos.asLong(x, y, z)) > 0;
    }

    // null = no physics block here
    public static BlockState getBlockStateAt(ServerLevel level, BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return null;
        var index = CELLS.read(levelKey(level));
        GridCell cell = index != null ? nearestPhysicalCell(index, worldPos.asLong(),
            worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5) : null;
        if (cell == null) return null;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        return data != null ? data.logicCells().get(worldPos.asLong()) : null;
    }

    public record GridContact(KontraGrid grid, BlockPos pos, BlockState state) {}

    public static GridContact projectedBlockContact(ServerLevel level, BlockPos worldPos, BlockState projected) {
        if (KontraGridContext.active() != null || KONTRAS.isEmpty()) return null;
        var index = CELLS.read(levelKey(level));
        GridCell cell = index != null ? nearestPhysicalCell(index, worldPos.asLong(),
            worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5) : null;
        if (cell == null || !realBlockState(level, worldPos).isAir()) return null;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        BlockState state = data != null ? data.blocks.get(cell.local()) : null;
        if (state == null || state.getBlock() != projected.getBlock()) return null;
        KontraGrid grid = data.grid(cell.kontraId());
        return new GridContact(grid, grid.toGrid(cell.local()), state);
    }

    // how much of a world cell a kontra actually fills, 0..1. a microblock can own a cell while
    // taking up one pixel of it, and refusing to let you place there is what makes patching a hole
    // under a machine impossible. koper: "do pixela dwoch huj niech wypchnie lekko"
    public static float kontraFillAt(ServerLevel level, BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return 0f;
        var index = CELLS.read(levelKey(level));
        if (index == null) return 0f;
        long packed = worldPos.asLong();
        GridCell cell = nearestPhysicalCell(index, packed,
            worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5);
        if (cell == null) return 0f;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        if (data == null || data.logicCells().get(packed) == null) return 0f;

        // a parked kontra can hand over its real boxes, micro geometry and all
        var boxes = alignedShapeAt(level, worldPos);
        if (boxes != null && !boxes.isEmpty()) {
            double filled = 0;
            for (var b : boxes) filled += overlapVolume(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ, worldPos);
            return (float) Math.min(1.0, filled);
        }

        // a moving one has no aligned shape — a wheel rolling along is never "aligned" — so work
        // it out from where the block actually is. this is the case that matters: a wheel dipping
        // a couple of pixels into the cell below used to read as a completely occupied cell
        float[] pos = BODIES.pos.get(cell.kontraId());
        float[] rot = BODIES.rot.get(cell.kontraId());
        float[] off = data.blockOffsets.get(cell.local());
        if (pos == null || rot == null || off == null) return 1f;
        float[] c = localToWorld(off[0], off[1], off[2], pos, rot);
        return (float) Math.min(1.0, overlapVolume(
            c[0] - 0.5, c[1] - 0.5, c[2] - 0.5, c[0] + 0.5, c[1] + 0.5, c[2] + 0.5, worldPos));
    }

    private static double overlapVolume(double minX, double minY, double minZ,
                                        double maxX, double maxY, double maxZ, BlockPos cell) {
        double x = Math.min(maxX, cell.getX() + 1) - Math.max(minX, cell.getX());
        double y = Math.min(maxY, cell.getY() + 1) - Math.max(minY, cell.getY());
        double z = Math.min(maxZ, cell.getZ() + 1) - Math.max(minZ, cell.getZ());
        return x > 0 && y > 0 && z > 0 ? x * y * z : 0;
    }

    // a couple of pixels of kontra in a cell is not "occupied". the placement goes through and
    // khysics' own terrain collision shoves the machine out of the new solid block, which IS the
    // little nudge up that was wanted — no special push code needed
    public static boolean kontraBarelyThere(ServerLevel level, BlockPos worldPos) {
        // a cell the machine OWNS is its own, however thin the block in it is. a lift plate is a
        // few pixels tall and this used to call it "barely there", which sent clicks meant for the
        // plate off to vanilla and made it impossible to build on a lowered lift
        if (kontraOwnsCell(level, worldPos)) return false;
        float fill = kontraFillAt(level, worldPos);
        return fill > 0f && fill <= 2f / 16f;
    }

    // true when a kontra block is properly IN this cell, not merely overlapping it
    /** A body cell: which kontraption owns a world cell right now and the block's local position there. */
    public record CellRef(long kontraId, BlockPos local) {}

    public static CellRef cellAt(ServerLevel level, BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return null;
        var index = CELLS.read(levelKey(level));
        GridCell cell = index != null ? nearestPhysicalCell(index, worldPos.asLong(),
            worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5) : null;
        return cell == null ? null : new CellRef(cell.kontraId(), cell.local());
    }

    public static boolean kontraOwnsCell(ServerLevel level, BlockPos worldPos) {
        if (KONTRAS.isEmpty()) return false;
        var index = CELLS.read(levelKey(level));
        if (index == null) return false;
        long packed = worldPos.asLong();
        GridCell cell = nearestPhysicalCell(index, packed,
            worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5);
        if (cell == null) return false;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        return data != null && data.logicOwner(packed) != null;
    }

    // a world-context neighborChanged that lands on a kontra's world projection would run the block's
    // survival logic in world space (deck's world-below is air on a rotated ship) → redstone/rails drop
    // an item even though the Level.setBlock guard (ServerLevelBlockChangeMixin) keeps the block. re-run it in grid space instead.
    private static final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap REROUTE_TICK_STAMP =
        new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();

    // world-space setBlock aimed at a kontra projection (plate press, arrow-lit target, wire pop):
    // vanilla would materialize a REAL block there = the static clones. reroute the write into the grid.
    public static Boolean routeProjectionWrite(ServerLevel level, BlockPos worldPos, BlockState state,
                                               int flags, int recursionLeft) {
        if (KONTRAS.isEmpty()) return null;
        var index = CELLS.read(levelKey(level));
        GridCell cell = index != null ? nearestPhysicalCell(index, worldPos.asLong(),
            worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5) : null;
        if (cell == null) return null;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        if (data == null) return null;
        BlockPos local = data.logicOwner(worldPos.asLong());
        if (local == null) return null;                          // not an exact projection cell
        if (!realBlockState(level, worldPos).isAir()) return null; // real world block owns this cell
        // only SAME-block state flips ride this reroute (plate POWERED, target lit). a foreign block
        // (flowing water!) or air landing here would replace/delete the kontra's own block — swallow it.
        // water on the seam did exactly that and then ground the server into 0 tps.
        BlockState owned = data.blocks.get(local);
        if (owned == null || state.getBlock() != owned.getBlock()) {
            KoperRec.log("projection-denied", () -> "body=" + cell.kontraId() + " local=" + local.toShortString()
                + " world=" + worldPos.toShortString() + " owns=" + owned + " attempted=" + state);
            // the client may have already predicted this placement — push the real (air) state back
            // or it lingers as a static ghost until reload
            BlockState real = realBlockState(level, worldPos);
            level.sendBlockUpdated(worldPos, real, real, Block.UPDATE_CLIENTS);
            return false;
        }
        float[] rot = BODIES.rot.get(cell.kontraId());
        BlockState gridState = rot != null ? stateToGrid(state, rot) : state;
        KontraGrid grid = data.grid(cell.kontraId());
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg] world-write rerouted worldPos={} -> local={} state={}",
                worldPos, local, state.getBlock());
        return grid.setBlock(level, grid.toGrid(local), gridState, flags, recursionLeft);
    }

    public static boolean redirectProjectionNeighbor(ServerLevel level, BlockPos worldPos, Block sourceBlock) {
        if (KONTRAS.isEmpty()) return false;
        // damp grid↔world ping-pong: one reroute per cell per tick, or a powered target/plate can
        // spin the collector forever (tps hits zero, server thread never exits)
        long stampKey = worldPos.asLong();
        if (REROUTE_TICK_STAMP.getOrDefault(stampKey, Long.MIN_VALUE) == tickCounter) return true;
        REROUTE_TICK_STAMP.put(stampKey, tickCounter);
        if (REROUTE_TICK_STAMP.size() > 4096) REROUTE_TICK_STAMP.clear();
        var index = CELLS.read(levelKey(level));
        if (index == null) return false;
        GridCell cell = nearestPhysicalCell(index, worldPos.asLong(),
            worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5);
        if (cell == null) return false;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        if (data == null) return false;
        BlockState state = data.blocks.get(cell.local());
        if (state == null) return false;
        KontraGrid grid = data.grid(cell.kontraId());
        KontraGridContext.run(grid, () ->
            state.handleNeighborChanged(level, grid.toGrid(cell.local()), sourceBlock, null, false));
        return true;
    }

    // vanilla isInWall samples a width*0.8 box around the eye, not one cell. our access mixin makes
    // physics blocks show up in those cells → fake suffocation next to a kontra. check the SAME box
    // footprint so the isInWall mixin can bail. old code only tested eye + eye.below → rounding missed
    // the real cell on rotated/offset kontras and suffocation leaked through.
    public static boolean eyeBoxHasPhysicsBlock(ServerLevel level, double eyeX, double eyeY, double eyeZ, double width) {
        if (KONTRAS.isEmpty()) return false;
        double f = width * 0.4; // half of vanilla's width*0.8
        int minX = (int)Math.floor(eyeX - f), maxX = (int)Math.floor(eyeX + f);
        int minZ = (int)Math.floor(eyeZ - f), maxZ = (int)Math.floor(eyeZ + f);
        // 0.06 covers both the isInWall plane (1e-6) and the screen-overlay sampling (eye ± 0.05*scale)
        int minY = (int)Math.floor(eyeY - 0.06), maxY = (int)Math.floor(eyeY + 0.06);
        var index = CELLS.read(levelKey(level));
        if (index == null) return false;
        for (int x = minX; x <= maxX; x++)
            for (int y = minY; y <= maxY; y++)
                for (int z = minZ; z <= maxZ; z++) {
                    if (index.hasPhysical(BlockPos.asLong(x, y, z))) return true;
                }
        return false;
    }

    // ── riders and spawns on parked bodies ──────────────────────────────────────────
    // a body that parks becomes plain solid blocks: riders are set down on it and mobs may spawn on it

    // a kontra just parked on the grid: collision went from SAT-slop to exact solid cells, and
    // anything standing on the deck can be a hair INSIDE the new floor — then the neighbouring
    // block sides eat every horizontal move (the "frozen on a parked ship" bug). one-shot pop-up.
    private static void settleRidersOnParked(ServerLevel lvl, long id, KontraEntry data, float[] pos, float[] rot) {
        Map<Long, BlockState> cells = data.solidCells(pos, rot);
        if (cells.isEmpty()) return;
        float r = data.cachedRadius + 2f;
        AABB box = new AABB(pos[0]-r, pos[1]-r, pos[2]-r, pos[0]+r, pos[1]+r, pos[2]+r);
        for (Entity ent : lvl.getEntitiesOfClass(Entity.class, box)) {
            if (ent.isSpectator()) continue;
            AABB bb = ent.getBoundingBox();
            int cy = (int)Math.floor(bb.minY + 1.0e-5);
            double lift = 0;
            int x0 = (int)Math.floor(bb.minX), x1 = (int)Math.floor(bb.maxX);
            int z0 = (int)Math.floor(bb.minZ), z1 = (int)Math.floor(bb.maxZ);
            for (int x = x0; x <= x1; x++)
                for (int z = z0; z <= z1; z++)
                    if (cells.containsKey(BlockPos.asLong(x, cy, z)))
                        lift = Math.max(lift, (cy + 1) - bb.minY);
            if (lift > 1.0e-4 && lift <= 0.35) {
                ent.setPos(ent.getX(), ent.getY() + lift + 1.0e-3, ent.getZ());
                ent.setOnGround(true);
                if (ent instanceof ServerPlayer sp) sp.syncVelocity = true; // one-shot fix, not the old spam
            }
        }
    }

    // spawn eggs & friends: vanilla getYOffset fits the mob through chunk collisions, where a
    // rotated kontra doesn't exist — Shapes.collide over ZERO shapes returns the full -2, so
    // yOff = -1 and the mob materializes INSIDE the clicked deck block. drop-probe onto the
    // deck plane instead; keep vanilla's spot only when there is genuinely no deck here.
    public static void fitSpawnOnKontra(ServerLevel level, Entity e, BlockPos spawnPos) {
        if (e == null || KONTRAS.isEmpty() || e.isPassenger()) return;
        if (KontraGrid.inGridRegion(spawnPos)) { fitSpawnInGrid(level, e, spawnPos); return; }
        String key = levelKey(level);
        double cx = spawnPos.getX() + 0.5, cy = spawnPos.getY() + 0.5, cz = spawnPos.getZ() + 0.5;
        boolean near = false;
        for (var en : KONTRAS.entrySet()) {
            KontraEntry d = en.getValue();
            if (d.aligned || !d.levelKey().equals(key)) continue;
            float[] p = BODIES.pos.get(en.getKey());
            if (p == null) continue;
            double dx = cx - p[0], dy = cy - p[1], dz = cz - p[2];
            double reach = d.cachedRadius + 3.0;
            if (dx * dx + dy * dy + dz * dz <= reach * reach) { near = true; break; }
        }
        if (!near) return;
        double ox = e.getX(), oy = e.getY(), oz = e.getZ();
        // generous window: rotated decks poke above/below the phantom cell the ray clicked,
        // and vanilla may have parked us a whole block deep already
        double startY = spawnPos.getY() + 2.1;
        e.setPos(cx, startY, cz);
        KontraRide.Ride drop = KontraRide.serverClamp(e, new Vec3(0.0, -4.5, 0.0));
        if (drop != null && drop.delta != null && drop.onGround && drop.kontraId != 0) {
            e.setPos(cx + drop.delta.x, startY + drop.delta.y, cz + drop.delta.z);
            e.setOnGround(true);
            e.setDeltaMovement(Vec3.ZERO);
            if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
                com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[RideDbg] (S) spawn-fit {} onto kontra {} feetY={}",
                        e.getType().toShortString(), drop.kontraId, String.format("%.2f", e.getY()));
        } else {
            e.setPos(ox, oy, oz); // no deck under the click after all — keep vanilla's spot
            if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
                com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[RideDbg] (S) spawn-fit MISS for {} at {} (drop={} ground={} kontra={}) kept vanilla y={}",
                        e.getType().toShortString(), spawnPos,
                        drop != null, drop != null && drop.onGround, drop != null ? drop.kontraId : 0,
                        String.format("%.2f", oy));
        }
    }

    // an egg used ON a body spawns in the body's grid. vanilla fits the mob with chunk collisions
    // there too, and a grid address has no chunk: it always found nothing under the mob and moved it
    // a block down, into the block that was clicked. the grid's own block under the spawn cell is the floor
    private static void fitSpawnInGrid(ServerLevel level, Entity e, BlockPos spawnPos) {
        KontraGrid grid = KontraGridContext.active();
        if (grid == null) grid = gridAtLogical(level, spawnPos);
        if (grid == null) return;
        KontraGrid owner = grid;
        BlockPos below = spawnPos.below();
        double floor = KontraGridContext.call(owner, () -> {
            var here = level.getBlockState(spawnPos).getCollisionShape(level, spawnPos);
            if (!here.isEmpty()) return spawnPos.getY() + here.max(net.minecraft.core.Direction.Axis.Y);
            var under = level.getBlockState(below).getCollisionShape(level, below);
            return under.isEmpty() ? Double.NaN : below.getY() + under.max(net.minecraft.core.Direction.Axis.Y);
        });
        if (Double.isNaN(floor)) return; // open air under the spawn cell: vanilla's spot stands
        float[] world = gridPointToWorld(owner, spawnPos.getX() + 0.5, floor, spawnPos.getZ() + 0.5);
        if (world == null) return;
        e.setPos(world[0], world[1] + 0.01, world[2]);
        e.setDeltaMovement(Vec3.ZERO);
    }

    // ── aligned bodies as plain blocks ──────────────────────────────────────────────
    // a parked, axis-aligned body answers vanilla collision with real block states and shapes. hot path:
    // one map hit per collision cell. plus small cell lookups used by break and endpoint code

    // solid-block oracle for BlockCollisions: which ALIGNED kontra owns this world cell.
    // per-kontra world-cell caches make this a hashmap hit — hot path, runs per collision query cell
    /** False when no body owns a cell in this level: alignedSolidAt answers null for every cell there. */
    public static boolean mayHaveAlignedIn(ServerLevel level) {
        if (KONTRAS.isEmpty()) return false;
        var index = CELLS.read(levelKey(level));
        return index != null && index.hasAnyPhysical();
    }

    public static BlockState alignedSolidAt(ServerLevel level, BlockPos pos) {
        if (KONTRAS.isEmpty()) return null;
        var index = CELLS.read(levelKey(level));
        long packed=pos.asLong();
        if (index == null) return null;
        for (int i = 0, n = index.ownerCount(packed); i < n; i++) {
            KontraEntry data = KONTRAS.get(index.owner(packed, i));
            if (data == null || !data.aligned) continue;
            BlockState state = data.logicCells().get(packed);
            if (state != null) return state;
        }
        return null;
    }

    /** Id of the parked, grid-aligned body that fills this world cell, 0 when none does. */
    public static long alignedOwnerAt(ServerLevel level, BlockPos pos) {
        if (KONTRAS.isEmpty()) return 0L;
        var index = CELLS.read(levelKey(level));
        if (index == null) return 0L;
        long packed = pos.asLong();
        for (int i = 0, n = index.ownerCount(packed); i < n; i++) {
            long id = index.owner(packed, i);
            KontraEntry data = KONTRAS.get(id);
            if (data != null && data.aligned && data.logicCells().get(packed) != null) return id;
        }
        return 0L;
    }

    // same scan as alignedSolidAt but hands back the SHAPE. parked kontras go through vanilla
    // collision, which asks the world for the shape, and a micro block has none out there -> empty
    // -> you fall through. lift at rest was ghost, lift a quarter block up was solid. yeah.
    public static java.util.List<net.minecraft.world.phys.AABB> alignedShapeAt(
            ServerLevel level, BlockPos pos) {
        if (KONTRAS.isEmpty()) return null;
        var index = CELLS.read(levelKey(level));
        if (index == null) return null;
        long packed = pos.asLong();
        for (int i = 0, n = index.ownerCount(packed); i < n; i++) {
            java.util.List<net.minecraft.world.phys.AABB> hit = alignedShapeIn(KONTRAS.get(index.owner(packed, i)), packed);
            if (hit != null) return hit;
        }
        return null;
    }

    private static java.util.List<net.minecraft.world.phys.AABB> alignedShapeIn(
            KontraEntry data, long packed) {
        if (data == null || !data.aligned) return null;
        if (data.logicCells().get(packed) == null) return null;
        BlockPos owner = data.logicOwner(packed);
        return owner == null ? null : data.alignedShapeAt(owner);
    }

    // true if this world cell was just removed via the kontra break path — lets ServerBreakMixin
    // cancel the vanilla STOP_DESTROY completion even after our removal already cleared the phantom
    public static boolean wasRecentlyKontraBroken(BlockPos worldPos) {
        Long t = RECENT_KONTRA_BREAKS.get(worldPos.asLong());
        return t != null && tickCounter - t <= 10;
    }

    // update block state in kontraktion (door open/close, lever toggle, etc.) — world pos → local pos lookup
    public static void updateKontraBlockState(ServerLevel level, BlockPos worldPos, BlockState newState) {
        String key = levelKey(level);
        for (var e : KONTRAS.entrySet()) {
            KontraEntry data = e.getValue();
            if (!data.levelKey().equals(key)) continue;
            float[] pos = BODIES.pos.get(e.getKey());
            float[] rot = BODIES.rot.get(e.getKey());
            if (pos == null || rot == null) continue;
            BlockPos local = data.localAt(worldPos, pos, rot);
            if (local == null) continue;
            // a state update, not a removal: breaking goes through breakBlock, which drops the collider too
            if (newState.isAir()) continue;
            data.blocks.put(local, newState);
            // same rule as the grid: a be that doesn't fit the new block goes, else the next split tried
            // to load a magic table's be onto planks and vanilla threw
            BlockEntity koperStaleBe = data.blockEntities.get(local);
            if (koperStaleBe != null) {
                if (koperStaleBe.isValidBlockState(newState)) koperStaleBe.setBlockState(newState);
                else {
                    data.blockEntities.remove(local);
                    koperStaleBe.setRemoved();
                }
            }
            // for two-part blocks (doors): sync partner half's OPEN/powered state
            if (newState.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
                DoubleBlockHalf half = newState.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF);
                BlockPos partner = half == DoubleBlockHalf.LOWER ? local.above() : local.below();
                BlockState partnerState = data.blocks.get(partner);
                if (partnerState != null && partnerState.getBlock() == newState.getBlock()
                        && newState.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN)) {
                    boolean open = newState.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN);
                    data.blocks.put(partner, partnerState.setValue(
                        net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN, open));
                }
            }
            data.invalidateSolidCells();
            data.invalidateLogicCells();
            return;
        }
    }

    // which kontraktion + local pos is at this world pos — null if none
    public static long[] findKontraAt(ServerLevel level, BlockPos worldPos) {
        String key = levelKey(level);
        for (var e : KONTRAS.entrySet()) {
            KontraEntry data = e.getValue();
            if (!data.levelKey().equals(key)) continue;
            float[] pos = BODIES.pos.get(e.getKey());
            float[] rot = BODIES.rot.get(e.getKey());
            if (pos == null || rot == null) continue;
            BlockPos local = data.localAt(worldPos, pos, rot);
            if (local != null) return new long[]{ e.getKey(), local.asLong() };
        }
        return null;
    }

    public record GridEndpoint(long kontraId, BlockPos local) {}

    // Resolves an old assembly position or a current world projection to a stable moving endpoint.
    // Addons persist (body id, local) after this instead of pinning wires to a world coordinate.
    public static GridEndpoint resolveMovingEndpoint(ServerLevel level, BlockPos worldPos) {
        String key = levelKey(level);
        for (var e : KONTRAS.entrySet()) {
            KontraEntry data = e.getValue();
            if (!data.levelKey().equals(key)) continue;
            BlockPos local = data.localForWorld(worldPos);
            if (local != null && data.blocks.containsKey(local))
                return new GridEndpoint(e.getKey(), local.immutable());
        }
        var index = CELLS.read(key);
        GridCell cell = index != null ? nearestPhysicalCell(index, worldPos.asLong(),
            worldPos.getX() + 0.5, worldPos.getY() + 0.5, worldPos.getZ() + 0.5) : null;
        if (cell != null)
            return new GridEndpoint(cell.kontraId(), cell.local().immutable());
        long[] fallback = findKontraAt(level, worldPos);
        return fallback == null ? null
            : new GridEndpoint(fallback[0], BlockPos.of(fallback[1]).immutable());
    }

    // ── spawn: world blocks become a body ───────────────────────────────────────────
    // makeKontraktion lifts blocks out of the world into a new grid and native body. spawnGridPart
    // builds a body from blocks that never were in the world (parts, tests)

    // yanks the given blocks from the world and spawns a Rapier body
    // returns kontraktion ID, or -1 on failure
    public static long makeKontraktion(ServerLevel level, List<BlockPos> positions) {
        return makeKontraktion(level, positions, BlockPos.ZERO);
    }

    /** The origin offset maps temporary placement cells back to the cells captured by the assembler. */
    public static long makeKontraktion(ServerLevel level, List<BlockPos> positions, BlockPos originOffset) {
        if (!KoperPhysBridge.isLoaded() || !com.koper.koper_lib.physics.KhysicsConfig.get().enablePhysics) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] makeKontraktion blocked — physics disabled (set enablePhysics=true in config)");
            return -1L;
        }
        // A world cell owns one native collider even if overlapping selections name it twice.
        positions = positions.stream().map(BlockPos::immutable).distinct().toList();
        if (positions.isEmpty()) return -1L;
        // an empty cell is not a block of the body. one that went air between being picked and being
        // made (an explosion, a piston, water) was stored as an "air" block with a collider of its own,
        // saved with the world and loaded back as a body nobody built
        java.util.List<BlockPos> solid = new ArrayList<>(positions.size());
        for (BlockPos p : positions) if (!realBlockState(level, p).isAir()) solid.add(p);
        if (solid.size() != positions.size())
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] makeKontraktion: {} of {} cells were air and were left out",
                positions.size() - solid.size(), positions.size());
        positions = solid;
        if (positions.isEmpty()) return -1L;
        int maxBlocks = com.koper.koper_lib.physics.KhysicsConfig.get().maxKontraktionBlocks;
        if (maxBlocks > 0 && positions.size() > maxBlocks) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] makeKontraktion: {} blocks exceeds maxKontraktionBlocks={} in config", positions.size(), maxBlocks);
            return -2L;
        }

        double exactCx = 0, exactCy = 0, exactCz = 0;
        for (BlockPos p : positions) {
            exactCx += p.getX() + 0.5;
            exactCy += p.getY() + 0.5;
            exactCz += p.getZ() + 0.5;
        }
        exactCx /= positions.size();
        exactCy /= positions.size();
        exactCz /= positions.size();
        float cx = (float) exactCx, cy = (float) exactCy, cz = (float) exactCz;
        // NOTE: no centroid snap here — snapping to floor+0.5 caused 0.5-block physics offset
        // because Rust recomputes its own centroid from the integer offsets we send it

        // snapshot block states + BEs before touching anything
        List<BlockState> states  = new ArrayList<>();
        List<BlockEntity> bes    = new ArrayList<>();
        List<net.minecraft.nbt.CompoundTag> localPayloads = new ArrayList<>();
        for (BlockPos p : positions) {
            BlockState state = level.getBlockState(p);
            states.add(state);
            bes.add(level.getBlockEntity(p)); // null if no BE
            localPayloads.add(com.koper.koper_lib.api.local.KoperLocalData.capture(level, p, state));
        }

        // detach BEs from chunk BEFORE setBlock — so onRemove finds null BE and skips container drops
        // (chests, barrels, flower pots etc. all check level.getBlockEntity() in their onRemove)
        for (int i = 0; i < positions.size(); i++) {
            BlockEntity be = bes.get(i);
            if (be == null) continue;
            try (var detaching = com.koper.koper_lib.compat.create.KoperCreateRelocation.enter(level, positions.get(i))) {
                level.removeBlockEntity(positions.get(i));
            }
        }

        // remove blocks from real world — NO neighbor updates (KNOWN_SHAPE, no UPDATE_NEIGHBORS)!
        // with them on, pulling the support out from under a torch/lever made vanilla pop the
        // attached block as a DROP while the same block also joined the kontra = duplication
        var assembly = KhysScope.ASSEMBLY.enter();
        try {
            for (BlockPos p : positions) {
                KhysSaveHold.moved(level, p);
                level.setBlock(p, Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_KNOWN_SHAPE);
            }
        } finally {
            assembly.close();
        }

        // build Rapier input: offsets as ints from centroid
        int n = positions.size();
        int[] blockCoords = new int[n * 3];
        float[] masses    = new float[n];
        float[] offsets   = new float[n * 3];
        int[] stateIds    = new int[n];

        int lightCount = 0;
        for (int i = 0; i < n; i++) {
            BlockPos p = positions.get(i);
            // subtract in double or adjacent blocks alias once world coordinates exceed float precision
            float ox = (float) (p.getX() + 0.5 - (double) cx);
            float oy = (float) (p.getY() + 0.5 - (double) cy);
            float oz = (float) (p.getZ() + 0.5 - (double) cz);
            blockCoords[i*3]   = Math.round(ox);
            blockCoords[i*3+1] = Math.round(oy);
            blockCoords[i*3+2] = Math.round(oz);
            offsets[i*3]   = ox; offsets[i*3+1] = oy; offsets[i*3+2] = oz;
            masses[i] = KhysWeightBook.get(states.get(i)).mass();
            if (bes.get(i) instanceof KhysicsShapeProvider shape) {
                masses[i] = shape.khysicsMass(masses[i]);
            }
            var localPhysics = com.koper.koper_lib.api.local.KoperLocalData.physics(
                states.get(i), localPayloads.get(i), masses[i]);
            if (localPhysics != null) masses[i] = localPhysics.mass();
            stateIds[i] = Block.getId(states.get(i));
            if (states.get(i).is(LIGHT_BLOCKS)) lightCount++;
        }

        long worldHandle = getWorldHandle(level);
        if (worldHandle <= 0) return -1L; // createWorld failed, already logged

        // prime the section cache around the build BEFORE the spawn cmd — same queue, sections land
        // first, so the body never steps without its floor (the old fall-through-for-2-ticks bounce)
        int mnX = Integer.MAX_VALUE, mnY = Integer.MAX_VALUE, mnZ = Integer.MAX_VALUE;
        int mxX = Integer.MIN_VALUE, mxY = Integer.MIN_VALUE, mxZ = Integer.MIN_VALUE;
        for (BlockPos p : positions) {
            mnX = Math.min(mnX, p.getX()); mxX = Math.max(mxX, p.getX());
            mnY = Math.min(mnY, p.getY()); mxY = Math.max(mxY, p.getY());
            mnZ = Math.min(mnZ, p.getZ()); mxZ = Math.max(mxZ, p.getZ());
        }
        com.koper.koper_lib.physics.terrain.TerrainSlurper.primeArea(level, worldHandle, mnX, mnY, mnZ, mxX, mxY, mxZ);

        // send the FLOAT offsets, not ints — the int path had Rust re-derive its own MASS-WEIGHTED
        // centroid while ours is unweighted → every mixed-mass kontra got its colliders shifted by
        // the delta (the "small kontra sits 5px in the floor" one). floats = render and collider
        // read the same numbers, nothing left to disagree
        long kontraId = KoperPhysBridge.spawnKontraktionOffsets(worldHandle, offsets, masses, lightCount, cx, cy, cz);
        if (kontraId <= 0) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] spawnKontraktion returned {} — Rapier spawn failed", kontraId);
            return -1L;
        }

        KontraEntry data = new KontraEntry(levelKey(level), worldHandle, states, offsets);

        // world→local guarantee for addons: local slot i came from positions[i]. published BEFORE
        // fireSpawn so connection graphs (mechanics_dream etc.) can re-key in the spawn event
        for (int i = 0; i < n; i++) {
            BlockPos local = new BlockPos(Math.round(offsets[i*3]), Math.round(offsets[i*3+1]), Math.round(offsets[i*3+2]));
            data.assembledFrom.put(local, positions.get(i).offset(originOffset));
        }

        // attach BEs into data
        for (int i = 0; i < n; i++) {
            BlockPos local = new BlockPos(Math.round(offsets[i*3]), Math.round(offsets[i*3+1]), Math.round(offsets[i*3+2]));
            if (bes.get(i) != null) {
                BlockEntity be = relocateBlockEntity(bes.get(i), data.grid(kontraId).toGrid(local), states.get(i), level);
                if (be != null) data.blockEntities.put(local, be);
            }
            net.minecraft.nbt.CompoundTag payload = localPayloads.get(i);
            if (payload != null && !payload.isEmpty()) data.localData.put(local, payload.copy());
        }
        pushMaterials(kontraId, data);

        KONTRAS.put(kontraId, data);
        indexLogicalEntry(kontraId, data);
        WORLDS.bodyAdded(data.levelKey(), kontraId);
        BODIES.pos.put(kontraId, new float[]{cx, cy, cz});
        BODIES.rot.put(kontraId, new float[]{0f, 0f, 0f, 1f});
        bootstrapGrid(level, kontraId, data);

        if (level.getServer() != null) {
            var render = data.renderArrays();
            KhysicsNetworking.broadcastSpawn(level, new KenderSpawnPayload(kontraId,
                new float[]{cx,cy,cz}, new float[]{0f,0f,0f,1f}, render.stateIds(), render.offsets(), render.locals(),
                blockEntityTags(data, level)));
        }

        pushAero(kontraId, data);
        KoperPhysicsEvents.fireSpawn(kontraId, data);
        KoperPhysicsEvents.fireLiftFromWorld(level, kontraId, data);
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KoperPhys] spawned kontra {} ({} blocks) at {},{},{}", kontraId, n, cx, cy, cz);
        return kontraId;
    }

    public static long spawnGridPart(ServerLevel level, long parentId, BlockPos parentLocal,
                                     net.minecraft.core.Direction direction, BlockState state) {
        return spawnGridPart(level, parentId, parentLocal,
            direction.getStepX(), direction.getStepY(), direction.getStepZ(), state, null);
    }

    public static long spawnGridPart(ServerLevel level, long parentId, BlockPos parentLocal,
                                     float localX, float localY, float localZ, BlockState state) {
        return spawnGridPart(level, parentId, parentLocal, localX, localY, localZ, state, null);
    }

    public static long spawnGridPart(ServerLevel level, long parentId, BlockPos parentLocal,
                                     float localX, float localY, float localZ, BlockState state,
                                     java.util.function.Consumer<BlockEntity> blockEntitySetup) {
		return spawnGridPart0(level, parentId, parentLocal, localX, localY, localZ, state,
			blockEntitySetup, null);
	}

	public static long spawnGridPartWithLocalData(ServerLevel level, long parentId, BlockPos parentLocal,
			float localX, float localY, float localZ, BlockState state,
			net.minecraft.nbt.CompoundTag localData) {
		return spawnGridPart0(level, parentId, parentLocal, localX, localY, localZ, state,
			null, localData);
	}

	private static long spawnGridPart0(ServerLevel level, long parentId, BlockPos parentLocal,
			float localX, float localY, float localZ, BlockState state,
			java.util.function.Consumer<BlockEntity> blockEntitySetup,
			net.minecraft.nbt.CompoundTag localData) {
        KontraEntry parent = KONTRAS.get(parentId);
        float[] parentPos = BODIES.pos.get(parentId);
        float[] parentRot = BODIES.rot.get(parentId);
        float[] parentOffset = parent != null ? parent.blockOffsets.get(parentLocal) : null;
        if (parent == null || parentPos == null || parentRot == null || parentOffset == null || state == null) return -1L;

        BlockEntity initialBe = null;
        if (state.hasBlockEntity() && state.getBlock() instanceof net.minecraft.world.level.block.EntityBlock entityBlock) {
            initialBe = entityBlock.newBlockEntity(BlockPos.ZERO, state);
            if (initialBe != null) {
                initialBe.setLevel(level);
                if (blockEntitySetup != null) blockEntitySetup.accept(initialBe);
            }
        }
        float lx = parentOffset[0] + localX;
        float ly = parentOffset[1] + localY;
        float lz = parentOffset[2] + localZ;
        float[] world = localToWorld(lx, ly, lz, parentPos, parentRot);
        float mass = KhysWeightBook.get(state).mass();
        if (initialBe instanceof KhysicsShapeProvider shape)
            mass = shape.khysicsMass(mass);
		var localPhysics = com.koper.koper_lib.api.local.KoperLocalData.physics(state, localData, mass);
		if (localPhysics != null) mass = localPhysics.mass();
        long id = KoperPhysBridge.spawnKontraktionOffsets(
            parent.worldHandle(), new float[]{0f, 0f, 0f}, new float[]{mass},
            state.is(LIGHT_BLOCKS) ? 1 : 0, world[0], world[1], world[2]);
        if (id <= 0) return id;

        KoperPhysBridge.setTransform(parent.worldHandle(), id,
            world[0], world[1], world[2], parentRot[0], parentRot[1], parentRot[2], parentRot[3]);
        KontraEntry entry = new KontraEntry(parent.levelKey(), parent.worldHandle(), List.of(state),
            new float[]{0f, 0f, 0f});
		if (localData != null && !localData.isEmpty()) entry.localData.put(BlockPos.ZERO, localData.copy());
        if (initialBe != null) {
            BlockEntity moved = relocateBlockEntity(initialBe, entry.grid(id).toGrid(BlockPos.ZERO), state, level);
            if (moved != null) entry.blockEntities.put(BlockPos.ZERO, moved);
        }
        KONTRAS.put(id, entry);
        indexLogicalEntry(id, entry);
        WORLDS.bodyAdded(entry.levelKey(), id);
        BODIES.pos.put(id, world);
        BODIES.rot.put(id, parentRot.clone());
        bootstrapGrid(level, id, entry);
        pushMaterials(id, entry);
        pushAero(id, entry);
        var render = entry.renderArrays();
        KhysicsNetworking.broadcastSpawn(level, new KenderSpawnPayload(id, world, parentRot.clone(),
            render.stateIds(), render.offsets(), render.locals(), blockEntityTags(entry, level)));
        KoperPhysicsEvents.fireSpawn(id, entry);
        return id;
    }

    // ── per-block physics data sent to the engine ───────────────────────────────────
    // materials (friction, restitution), aero pieces and buoyancy volumes per block. resent whenever the
    // block list changes, so the engine never works on stale data

    // build the aero surface list from ONLY the aero-tagged blocks and hand it to Rust. plain blocks
    // contribute nothing. each surface = local offset, lift normal (local up), 1 m² area, Cd, Cl (WING
    // lift from motion), buoy (BALLOON air-buoyancy). resend on every block change; empty clears the aero.
    public static void pushAero(long kontraId, KontraEntry data) {
        java.util.List<Float> values = new java.util.ArrayList<>();
        for (var e : data.blocks.entrySet()) {
            float[] off = data.blockOffsets.get(e.getKey());
            float ox = off != null ? off[0] : e.getKey().getX();
            float oy = off != null ? off[1] : e.getKey().getY();
            float oz = off != null ? off[2] : e.getKey().getZ();
            var pieces = com.koper.koper_lib.api.local.KoperLocalData.aeroPieces(
                    e.getValue(), data.localData.get(e.getKey()));
            if (pieces != null) {
                for (var piece : pieces) addAeroPiece(values, ox, oy, oz, piece);
            } else {
                var props = KhysWeightBook.get(e.getValue());
                if (!props.aero()) continue;
                var boxes = com.koper.koper_lib.physics.shape.KhysShapeCache.get(
                        e.getValue(), data.localData.get(e.getKey()));
                if (boxes == null || boxes.isEmpty()) {
                    addAeroPiece(values, ox, oy, oz, new com.koper.koper_lib.api.local.KoperLocalData.AeroPiece(
                            0, 0, 0, 1, 1, 1, e.getValue()));
                } else for (var box : boxes) {
                    addAeroPiece(values, ox, oy, oz, new com.koper.koper_lib.api.local.KoperLocalData.AeroPiece(
                            (float)box.minX, (float)box.minY, (float)box.minZ,
                            (float)(box.maxX-box.minX), (float)(box.maxY-box.minY),
                            (float)(box.maxZ-box.minZ), e.getValue()));
                }
            }
        }
        float[] surf = new float[values.size()];
        for (int i = 0; i < surf.length; i++) surf[i] = values.get(i);
        KoperPhysBridge.setAeroGeometry(data.worldHandle(), kontraId, surf);
        KoperPhysBridge.setAeroMode(data.worldHandle(), kontraId, data.aeroMode().id());
        pushBuoy(kontraId, data);
    }

    private static void addAeroPiece(java.util.List<Float> out, float ox, float oy, float oz,
            com.koper.koper_lib.api.local.KoperLocalData.AeroPiece piece) {
        var p = KhysWeightBook.get(piece.material());
        if (!p.aero()) return;
        float x = piece.sizeX(), y = piece.sizeY(), z = piece.sizeZ();
        float[] values = {ox + piece.x() + x/2 - 0.5f, oy + piece.y() + y/2 - 0.5f,
                oz + piece.z() + z/2 - 0.5f, 0, 0, 0, x*z,
                p.dragCoeff(), p.liftCoeff(), p.balloonLift(), p.propellerCoefficient(), x, y, z};
        for (float value : values) out.add(value);
    }

    // which way a block faces the air: a thin plate (a micro block layer, a slab, a pressure plate)
    // lifts across its thin axis with the area of its big face. anything chunky keeps local up and
    // one square, like every block did before. out = nx,ny,nz, area, then the plate centre's shift
    // from the cell centre, so a plate sitting on a cell edge pushes from where it really is
    static float[] koperPlateOf(BlockState state, net.minecraft.nbt.CompoundTag localData) {
        List<AABB> boxes = com.koper.koper_lib.physics.shape.KhysShapeCache.get(state, localData);
        // a zero normal = chunky, no face of its own: the engine lays it flat on a wing and across
        // the axle on a spinning prop. a full block blade used to count as local up, a paddle
        if (boxes == null || boxes.isEmpty()) return new float[] {0f, 0f, 0f, 1f, 0f, 0f, 0f};
        double x0 = 1, y0 = 1, z0 = 1, x1 = 0, y1 = 0, z1 = 0;
        for (AABB box : boxes) {
            x0 = Math.min(x0, box.minX); y0 = Math.min(y0, box.minY); z0 = Math.min(z0, box.minZ);
            x1 = Math.max(x1, box.maxX); y1 = Math.max(y1, box.maxY); z1 = Math.max(z1, box.maxZ);
        }
        float ex = (float) (x1 - x0), ey = (float) (y1 - y0), ez = (float) (z1 - z0);
        float cx = (float) ((x0 + x1) * 0.5 - 0.5), cy = (float) ((y0 + y1) * 0.5 - 0.5),
              cz = (float) ((z0 + z1) * 0.5 - 0.5);
        float thin = Math.min(ex, Math.min(ey, ez));
        float thick = Math.max(ex, Math.max(ey, ez));
        if (thin > thick * 0.5f) return new float[] {0f, 0f, 0f, Math.max(0.05f, ex * ez), cx, cy, cz};
        if (thin == ey) return new float[] {0f, 1f, 0f, ex * ez, cx, cy, cz};
        if (thin == ex) return new float[] {1f, 0f, 0f, ey * ez, cx, cy, cz};
        return new float[] {0f, 0f, 1f, ex * ey, cx, cy, cz};
    }

    // one block in, out or swapped on a giant. the whole-body sends below are what a small body does, and
    // on a titan they are tens of milliseconds per mined block. a wheel changes how the whole body grips,
    // aero and water go through their full send only when this block has any of either to say
    public static void pushCellChange(long kontraId, KontraEntry data, BlockPos local, BlockState before, BlockState now) {
        if (!data.isGiant()) {
            pushMaterials(kontraId, data);
            pushAero(kontraId, data);
            return;
        }
        boolean aero = before != null && KhysWeightBook.get(before).aero() || now != null && KhysWeightBook.get(now).aero()
            || now != null && com.koper.koper_lib.api.local.KoperLocalData.aeroPieces(now, data.localData.get(local)) != null;
        boolean wheel = before != null && KhysWeightBook.get(before).wheel() || now != null && KhysWeightBook.get(now).wheel();
        if (wheel) pushMaterials(kontraId, data);
        else if (now != null) pushCellMaterial(kontraId, data, local);
        if (aero) pushAero(kontraId, data);
        else if (now != null) {
            // always: the cell may have held a block with another volume, and the engine keeps what it was told
            float[] off = data.blockOffsets.get(local);
            if (off != null) KoperPhysBridge.setCellBuoyancy(data.worldHandle(), kontraId, off[0], off[1], off[2],
                cellBuoyancy(data, local, now));
        }
    }

    public static void pushCellMaterial(long kontraId, KontraEntry data, BlockPos local) {
        BlockState state = data.blocks.get(local);
        if (state == null) return;
        if (KhysWeightBook.get(state).wheel()) { pushMaterials(kontraId, data); return; }
        float[] material = new float[15];
        writeMaterial(material, 0, data, local, state);
        var shapes = KhysicsShapeAdapters.forState(state);
        float[] boxes = new float[shapes.size() * 11];
        for (int box = 0; box < shapes.size(); box++) writeShapeBox(boxes, box, 0, shapes.get(box));
        KoperPhysBridge.setCellMaterial(data.worldHandle(), kontraId, material, boxes);
    }

    private static void writeShapeBox(float[] shapes, int out, int blockIndex, com.koper.koper_lib.api.core.KoperShapeBox box) {
        int at = out * 11;
        shapes[at] = blockIndex;
        shapes[at + 1] = box.cx();
        shapes[at + 2] = box.cy();
        shapes[at + 3] = box.cz();
        shapes[at + 4] = box.hx();
        shapes[at + 5] = box.hy();
        shapes[at + 6] = box.hz();
        shapes[at + 7] = box.qx();
        shapes[at + 8] = box.qy();
        shapes[at + 9] = box.qz();
        shapes[at + 10] = box.qw();
    }

    public static void pushMaterials(long kontraId, KontraEntry data) {
        float[][] built = buildMaterials(data);
        KoperPhysBridge.setBlockMaterials(data.worldHandle(), kontraId, built[0]);
        if (built[1].length > 0) KoperPhysBridge.setBlockShapes(data.worldHandle(), kontraId, built[1]);
    }

    // what pushMaterials sends, without sending it: [0] = 15 floats per block (friction, restitution,
    // wheel flag, axle, micro resolution + cells, collider offset, block offset), [1] = 11 floats per
    // collision box (block index, centre, half size, rotation). a scene dump replays exactly these
    public static float[][] buildMaterials(KontraEntry data) {
        float[] materials = new float[data.blocks.size() * 15];
        java.util.List<java.util.List<com.koper.koper_lib.api.core.KoperShapeBox>> blockShapes =
                new java.util.ArrayList<>(data.blocks.size());
        int shapeCount = 0;
        int i = 0;
        for (var entry : data.blocks.entrySet()) {
            BlockState state = entry.getValue();
            var props = KhysWeightBook.get(state);
            writeMaterial(materials, i * 15, data, entry.getKey(), state);
            if (props.wheel()) {
                blockShapes.add(java.util.List.of());
            } else {
                java.util.List<com.koper.koper_lib.api.core.KoperShapeBox> shapes = KhysicsShapeAdapters.forState(state);
                blockShapes.add(shapes);
                shapeCount += shapes.size();
            }
            i++;
        }
        float[] shapes = new float[shapeCount * 11];
        int out = 0;
        for (int blockIndex = 0; blockIndex < blockShapes.size(); blockIndex++) {
            for (com.koper.koper_lib.api.core.KoperShapeBox box : blockShapes.get(blockIndex))
                writeShapeBox(shapes, out++, blockIndex, box);
        }
        return new float[][] { materials, shapes };
    }

    private static void writeMaterial(float[] materials, int at, KontraEntry data, BlockPos local, BlockState state) {
        var props = KhysWeightBook.get(state);
            materials[at] = props.friction();
            materials[at + 1] = props.restitution();
            // 1 is the standard wheel natively, any other positive value its radius in blocks
            materials[at + 2] = !props.wheel() ? 0f : props.wheelRadius() <= 0f ? 1f
                    : props.wheelRadius() == 1f ? 1.0001f : props.wheelRadius();
            net.minecraft.core.Direction axis = state.hasProperty(BlockStateProperties.FACING)
                ? state.getValue(BlockStateProperties.FACING) : net.minecraft.core.Direction.UP;
            materials[at + 3] = axis.getStepX();
            materials[at + 4] = axis.getStepY();
            materials[at + 5] = axis.getStepZ();
            BlockEntity blockEntity = data.blockEntities.get(local);
            if (state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock
                    || com.koper.koper_lib.api.local.KoperLocalData.passable(data.localData.get(local))) {
                materials[at + 6] = -1f;
            } else if (blockEntity instanceof KhysicsShapeProvider shape) {
                long cells = shape.khysicsCells();
                materials[at + 6] = shape.khysicsResolution();
                materials[at + 7] = Float.intBitsToFloat((int)cells);
                materials[at + 8] = Float.intBitsToFloat((int)(cells >>> 32));
            } else {
                var localPhysics = com.koper.koper_lib.api.local.KoperLocalData.physics(
                    state, data.localData.get(local), props.mass());
                if (localPhysics != null) {
                    materials[at + 6] = localPhysics.resolution();
                    materials[at + 7] = Float.intBitsToFloat((int)localPhysics.occupiedCells());
                    materials[at + 8] = Float.intBitsToFloat((int)(localPhysics.occupiedCells() >>> 32));
                }
            }
            float[] blockOffset = data.blockOffsets.get(local);
            float ox = blockOffset != null ? blockOffset[0] : local.getX();
            float oy = blockOffset != null ? blockOffset[1] : local.getY();
            float oz = blockOffset != null ? blockOffset[2] : local.getZ();
            // only a wheel's cylinder needs the model offset: it is built from a radius, not from boxes.
            // every box shape (authored, Kodel bones, sunk parts) already stands where the block draws,
            // and shifting it again put a steering bearing's turning disc a whole cell under the knuckle,
            // below the tyres, so the front of a car stood on that invisible disc and never steered
            net.minecraft.world.phys.Vec3 modelOffset = props.wheel()
                ? KhysicsShapeAdapters.colliderOffset(state) : net.minecraft.world.phys.Vec3.ZERO;
            materials[at + 9] = ox + (float)modelOffset.x;
            materials[at + 10] = oy + (float)modelOffset.y;
            materials[at + 11] = oz + (float)modelOffset.z;
            materials[at + 12] = ox;
            materials[at + 13] = oy;
            materials[at + 14] = oz;
    }

    // water displacement per block — rides the same resend points as aero, so it never goes stale.
    // Rust defaults missing keys to 1.0, we only ship blocks whose weight-book volume differs
    public static void pushBuoy(long kontraId, KontraEntry data) {
        float[] buf = new float[data.blocks.size() * 4];
        int i = 0;
        for (var e : data.blocks.entrySet()) {
            float volume = cellBuoyancy(data, e.getKey(), e.getValue());
            if (volume == 1.0f) continue;
            float[] off = data.blockOffsets.get(e.getKey());
            int b = i * 4;
            buf[b]   = off != null ? off[0] : e.getKey().getX();
            buf[b+1] = off != null ? off[1] : e.getKey().getY();
            buf[b+2] = off != null ? off[2] : e.getKey().getZ();
            buf[b+3] = volume;
            i++;
        }
        KoperPhysBridge.setBuoyancy(data.worldHandle(), kontraId, java.util.Arrays.copyOf(buf, i * 4));
        KhysHullAir.push(kontraId, data);
    }

    // water one cell displaces: the weight book's, unless the cell's own data knows better (a micro grid
    // holding two small pieces does not displace what a full container block would)
    private static float cellBuoyancy(KontraEntry data, BlockPos local, BlockState state) {
        var props = KhysWeightBook.get(state);
        var localData = data.localData.get(local);
        if (localData == null) return props.buoyancyVolume();
        var physics = com.koper.koper_lib.api.local.KoperLocalData.physics(state, localData, props.mass());
        return physics == null || Float.isNaN(physics.buoyancyVolume()) ? props.buoyancyVolume()
            : Math.max(0f, physics.buoyancyVolume());
    }

    // ── assemblies: a whole machine as one thing ────────────────────────────────────
    // a vehicle is a graph of bodies held by joints. capture/freeze/spawn/transfer move the whole
    // graph at once (lift pickup, dimension change, saves) so no joint is ever rebuilt against half of it
    // A vehicle is not one body — it is a graph of bodies held by joints. Anything that rebuilds it
    // from world blocks quantises every part onto integer cells and the wheels come back in the wrong
    // place. Capture and respawn it with the EXACT poses instead: nothing is rounded, nothing is lost.

    public record BodySnap(List<BlockState> states, float[] offsets, float[] pos, float[] rot,
                           net.minecraft.nbt.CompoundTag[] blockEntityTags, int[] locals) {
        public BodySnap(List<BlockState> states, float[] offsets, float[] pos, float[] rot,
                        net.minecraft.nbt.CompoundTag[] blockEntityTags) {
            this(states, offsets, pos, rot, blockEntityTags, null);
        }
        public BodySnap(List<BlockState> states, float[] offsets, float[] pos, float[] rot) {
            this(states, offsets, pos, rot, new net.minecraft.nbt.CompoundTag[states.size()]);
        }
    }

    public record JointSnap(int a, int b, float[] anchorA, float[] anchorB, float[] axis,
                            boolean prismatic, float limitMin, float limitMax,
                            float motorVelocity, float motorForce,
                            float motorTarget, float motorStiffness,
                            float motorDamping, float motorMaxForce,
                            boolean forceBasedPositionMotor, float bladeHand, float[] turn) {
        // turn: body b's frame against body a's (see setJointTurn), null = alike
        public JointSnap(int a, int b, float[] anchorA, float[] anchorB, float[] axis,
                         boolean prismatic, float limitMin, float limitMax,
                         float motorVelocity, float motorForce,
                         float motorTarget, float motorStiffness,
                         float motorDamping, float motorMaxForce,
                         boolean forceBasedPositionMotor, float bladeHand) {
            this(a, b, anchorA, anchorB, axis, prismatic, limitMin, limitMax,
                motorVelocity, motorForce, motorTarget, motorStiffness,
                motorDamping, motorMaxForce, forceBasedPositionMotor, bladeHand, null);
        }

        public JointSnap(int a, int b, float[] anchorA, float[] anchorB, float[] axis,
                         boolean prismatic, float limitMin, float limitMax,
                         float motorVelocity, float motorForce,
                         float motorTarget, float motorStiffness,
                         float motorDamping, float motorMaxForce,
                         boolean forceBasedPositionMotor) {
            this(a, b, anchorA, anchorB, axis, prismatic, limitMin, limitMax,
                motorVelocity, motorForce, motorTarget, motorStiffness,
                motorDamping, motorMaxForce, forceBasedPositionMotor, 1f);
        }

        public JointSnap(int a, int b, float[] anchorA, float[] anchorB, float[] axis,
                         boolean prismatic, float limitMin, float limitMax,
                         float motorVelocity, float motorForce,
                         float motorTarget, float motorStiffness,
                         float motorDamping, float motorMaxForce) {
            this(a, b, anchorA, anchorB, axis, prismatic, limitMin, limitMax,
                motorVelocity, motorForce, motorTarget, motorStiffness,
                motorDamping, motorMaxForce, false, 1f);
        }

        public JointSnap(int a, int b, float[] anchorA, float[] anchorB, float[] axis,
                         boolean prismatic, float limitMin, float limitMax) {
            this(a, b, anchorA, anchorB, axis, prismatic, limitMin, limitMax,
                0f, 0f, Float.NaN, 0f, 0f, 0f, false, 1f);
        }
    }

    // bodies[0] is the root — every pose is stored relative to it, so the group can be put down
    // anywhere and keep its shape exactly
    public record AssemblySnap(List<BodySnap> bodies, List<JointSnap> joints, float[] rootRot) {
        public AssemblySnap(List<BodySnap> bodies, List<JointSnap> joints) {
            this(bodies, joints, new float[]{0f, 0f, 0f, 1f});
        }
        public int blockCount() {
            int total = 0;
            for (BodySnap body : bodies) total += body.states().size();
            return total;
        }
    }

    /**
     * One root per free assembly in a level: the lowest body id of each joint island. Islands tied to
     * the world by a joint are left out, they cannot travel.
     */
    public static List<Long> freeAssemblyRoots(ServerLevel level) {
        String key = levelKey(level);
        Map<Long, Long> parent = new HashMap<>();
        for (var entry : KONTRAS.entrySet()) if (key.equals(entry.getValue().levelKey())) parent.put(entry.getKey(), entry.getKey());
        if (parent.isEmpty()) return List.of();
        Set<Long> anchored = new HashSet<>();
        for (JointSpec spec : JOINTS.specs().values()) {
            boolean a = parent.containsKey(spec.a()), b = parent.containsKey(spec.b());
            if (spec.b() == 0L) { if (a) anchored.add(spec.a()); continue; }
            if (a && b) {
                long ra = islandRoot(parent, spec.a()), rb = islandRoot(parent, spec.b());
                if (ra != rb) parent.put(Math.max(ra, rb), Math.min(ra, rb));
            }
        }
        Set<Long> blocked = new HashSet<>();
        for (long id : anchored) blocked.add(islandRoot(parent, id));
        Set<Long> roots = new TreeSet<>();
        for (long id : parent.keySet()) { long root = islandRoot(parent, id); if (!blocked.contains(root)) roots.add(root); }
        return List.copyOf(roots);
    }

    private static long islandRoot(Map<Long, Long> parent, long id) {
        long root = id;
        while (parent.get(root) != root) root = parent.get(root);
        while (parent.get(id) != root) { long next = parent.get(id); parent.put(id, root); id = next; }
        return root;
    }

    public static List<Long> assemblyOf(long rootId) {
        return assemblyOf(rootId, -1L);
    }

    public static List<Long> assemblyOf(long rootId, long ignoredJointId) {
        List<Long> out = new ArrayList<>();
        if (!KONTRAS.containsKey(rootId)) return out;
        out.add(rootId);
        // per-body joint index + a set: this walked every joint for every body and checked a list
        Set<Long> seen = new HashSet<>();
        seen.add(rootId);
        java.util.ArrayDeque<Long> queue = new java.util.ArrayDeque<>();
        queue.add(rootId);
        while (!queue.isEmpty()) {
            long current = queue.removeFirst();
            for (var joint : JOINTS.touching(current)) {
                if (joint.id() == ignoredJointId) continue;
                JointSpec spec = joint.spec();
                if (spec.b() == 0L) continue;           // world anchors are not part of the machine
                long other = spec.a() == current ? spec.b() : spec.b() == current ? spec.a() : -1L;
                if (other <= 0 || seen.contains(other) || !KONTRAS.containsKey(other)) continue;
                seen.add(other);
                out.add(other);
                queue.add(other);
            }
        }
        return out;
    }

    /**
     * Folds attachments that hold blocks outside the body's grid (Create contraptions on a bearing,
     * piston, pulley...) back into it. Call before capturing a body you are about to destroy, or
     * those blocks are left behind as floating, unbreakable leftovers.
     */
    public static void settleAttachments(MinecraftServer server, long kontraId) {
        if (server != null && KONTRAS.containsKey(kontraId)) KoperPhysicsEvents.fireSettle(server, kontraId);
    }

    public static AssemblySnap captureAssembly(long rootId) {
        return captureAssembly(rootId, -1L);
    }

    public static AssemblySnap captureAssembly(long rootId, long ignoredJointId) {
        return captureAssembly(assemblyOf(rootId, ignoredJointId), ignoredJointId);
    }

    /** Capture a group with addon-managed connections in the caller's body order. */
    public static AssemblySnap captureAssembly(List<Long> bodies, long ignoredJointId) {
        if (bodies.isEmpty()) return null;
        float[] rootPos = BODIES.pos.get(bodies.get(0));
        float[] rootRot = BODIES.rot.get(bodies.get(0));
        if (rootPos == null || rootRot == null) return null;
        org.joml.Quaternionf rootInverse =
            new org.joml.Quaternionf(rootRot[0], rootRot[1], rootRot[2], rootRot[3]).normalize().conjugate();

        List<BodySnap> snaps = new ArrayList<>();
        for (long body : bodies) {
            KontraEntry entry = KONTRAS.get(body);
            float[] pos = BODIES.pos.get(body);
            float[] rot = BODIES.rot.get(body);
            if (entry == null || pos == null || rot == null) return null;
            var render = entry.renderArrays();
            ServerLevel bodyLevel = levelFor(entry);
            net.minecraft.nbt.CompoundTag[] tags = bodyLevel != null
                ? blockEntityTags(entry, bodyLevel)
                : new net.minecraft.nbt.CompoundTag[render.states().size()];
            // pose relative to the root, in the root's own frame
            org.joml.Vector3f delta = rootInverse.transform(
                new org.joml.Vector3f(pos[0] - rootPos[0], pos[1] - rootPos[1], pos[2] - rootPos[2]));
            org.joml.Quaternionf relative = new org.joml.Quaternionf(rootInverse)
                .mul(new org.joml.Quaternionf(rot[0], rot[1], rot[2], rot[3]).normalize());
            snaps.add(new BodySnap(List.copyOf(render.states()), render.offsets().clone(),
                new float[]{delta.x, delta.y, delta.z},
                new float[]{relative.x, relative.y, relative.z, relative.w}, tags, render.locals().clone()));
        }

        List<JointSnap> joints = new ArrayList<>();
        for (var savedJoint : jointSpecs().entrySet()) {
            if (savedJoint.getKey() == ignoredJointId) continue;
            JointSpec spec = savedJoint.getValue();
            int a = bodies.indexOf(spec.a());
            int b = bodies.indexOf(spec.b());
            if (a < 0 || b < 0) continue;
            var savedRecord = JOINTS.get(savedJoint.getKey());
            KhysJoints.PositionMotor position = savedRecord != null ? savedRecord.position() : null;
            joints.add(new JointSnap(a, b, spec.anchorA().clone(), spec.anchorB().clone(),
                spec.axis().clone(), spec.prismatic(), spec.limitMin(), spec.limitMax(),
                spec.motorVel(), spec.motorForce(),
                position != null ? position.target() : Float.NaN,
                position != null ? position.stiffness() : 0f,
                position != null ? position.damping() : 0f,
                position != null ? position.maxForce() : 0f,
                position != null && position.forceBased(),
                jointBladeHand(savedJoint.getKey()), jointTurn(savedJoint.getKey())));
        }
        return new AssemblySnap(List.copyOf(snaps), List.copyOf(joints), rootRot.clone());
    }

    // A lift stores the mechanism at its neutral joint pose. Motor configuration stays in JointSnap;
    // only the live hinge/slider displacement and momentary redstone input are cleared.
    public static AssemblySnap freezeAssembly(AssemblySnap snap) {
        if (snap == null || snap.bodies().isEmpty()) return snap;

        List<BodySnap> bodies = new ArrayList<>(snap.bodies().size());
        for (BodySnap body : snap.bodies()) {
            List<BlockState> states = new ArrayList<>(body.states().size());
            for (BlockState state : body.states()) {
                Block block = state.getBlock();
                if ((block instanceof net.minecraft.world.level.block.LeverBlock
                        || block instanceof net.minecraft.world.level.block.ButtonBlock)
                        && state.hasProperty(BlockStateProperties.POWERED)) {
                    state = state.setValue(BlockStateProperties.POWERED, false);
                }
                states.add(state);
            }
            bodies.add(new BodySnap(List.copyOf(states), body.offsets().clone(),
                body.pos().clone(), body.rot().clone(), copyTags(body.blockEntityTags()),
                body.locals() == null ? null : body.locals().clone()));
        }

        org.joml.Vector3f[] positions = new org.joml.Vector3f[bodies.size()];
        org.joml.Quaternionf[] rotations = new org.joml.Quaternionf[bodies.size()];
        BodySnap root = bodies.getFirst();
        positions[0] = new org.joml.Vector3f(root.pos()[0], root.pos()[1], root.pos()[2]);
        rotations[0] = new org.joml.Quaternionf(
            root.rot()[0], root.rot()[1], root.rot()[2], root.rot()[3]).normalize();

        boolean changed;
        do {
            changed = false;
            for (JointSnap joint : snap.joints()) {
                if (joint.a() < 0 || joint.b() < 0
                        || joint.a() >= bodies.size() || joint.b() >= bodies.size()) continue;
                int parent;
                int child;
                float[] parentAnchor;
                float[] childAnchor;
                if (positions[joint.a()] != null && positions[joint.b()] == null) {
                    parent = joint.a();
                    child = joint.b();
                    parentAnchor = joint.anchorA();
                    childAnchor = joint.anchorB();
                } else if (positions[joint.b()] != null && positions[joint.a()] == null) {
                    parent = joint.b();
                    child = joint.a();
                    parentAnchor = joint.anchorB();
                    childAnchor = joint.anchorA();
                } else {
                    continue;
                }

                // a turned joint (setJointTurn, v_b = turn * v_a) holds its child turned, not like the parent.
                // laying it out like the parent put a welded machine's part back mirrored, and the joint
                // tore when the lift set it down (owner 2026-12-04)
                org.joml.Quaternionf childRotation =
                    new org.joml.Quaternionf(rotations[parent]);
                if (!identityTurn(joint.turn())) {
                    org.joml.Quaternionf turn = new org.joml.Quaternionf(
                        joint.turn()[0], joint.turn()[1], joint.turn()[2], joint.turn()[3]).normalize();
                    childRotation.mul(child == joint.b() ? turn.conjugate() : turn).normalize();
                }
                org.joml.Vector3f jointCenter = rotations[parent].transform(
                    new org.joml.Vector3f(parentAnchor[0], parentAnchor[1], parentAnchor[2]))
                    .add(positions[parent]);
                org.joml.Vector3f childOffset = childRotation.transform(
                    new org.joml.Vector3f(childAnchor[0], childAnchor[1], childAnchor[2]));
                positions[child] = jointCenter.sub(childOffset);
                rotations[child] = childRotation;
                changed = true;
            }
        } while (changed);

        for (int i = 1; i < bodies.size(); i++) {
            if (positions[i] == null || rotations[i] == null) continue;
            BodySnap body = bodies.get(i);
            org.joml.Vector3f pos = positions[i];
            org.joml.Quaternionf rot = rotations[i];
            bodies.set(i, new BodySnap(body.states(), body.offsets(),
                new float[]{pos.x, pos.y, pos.z},
                new float[]{rot.x, rot.y, rot.z, rot.w}, body.blockEntityTags(), body.locals()));
        }
        return new AssemblySnap(List.copyOf(bodies), snap.joints(),
            snap.rootRot() == null ? null : snap.rootRot().clone());
    }

    private static net.minecraft.nbt.CompoundTag[] copyTags(
            net.minecraft.nbt.CompoundTag[] tags) {
        if (tags == null) return null;
        net.minecraft.nbt.CompoundTag[] copy = new net.minecraft.nbt.CompoundTag[tags.length];
        for (int i = 0; i < tags.length; i++) copy[i] = tags[i] == null ? null : tags[i].copy();
        return copy;
    }

    // put the machine down at `where`, optionally turned by quarter turns about Y. returns the new
    // body ids in snapshot order (index 0 = root), or null if anything refused to spawn
    public static long[] spawnAssembly(ServerLevel level, AssemblySnap snap, float[] where, int yawQuarters) {
        return spawnAssembly(level, snap, where, yawQuarters, false);
    }

    // Park during the spawn command batch, before any restored joint can feed an impulse into the group.
    // The lift uses this path; normal schematic/world spawns stay dynamic.
    public static long[] spawnAssembly(ServerLevel level, AssemblySnap snap, float[] where,
                                       int yawQuarters, boolean parked) {
        if (snap == null || snap.bodies().isEmpty()) return null;
        org.joml.Quaternionf yaw = new org.joml.Quaternionf()
            .rotateY((float) (Math.floorMod(yawQuarters, 4) * Math.PI / 2));
        float[] savedRoot = snap.rootRot() != null && snap.rootRot().length == 4
            ? snap.rootRot()
            : new float[]{0f, 0f, 0f, 1f};
        org.joml.Quaternionf base = new org.joml.Quaternionf(yaw).mul(
            new org.joml.Quaternionf(savedRoot[0], savedRoot[1], savedRoot[2], savedRoot[3])).normalize();

        long[] ids = new long[snap.bodies().size()];
        for (int i = 0; i < snap.bodies().size(); i++) {
            BodySnap body = snap.bodies().get(i);
            org.joml.Vector3f at = base.transform(
                new org.joml.Vector3f(body.pos()[0], body.pos()[1], body.pos()[2]));
            org.joml.Quaternionf rot = new org.joml.Quaternionf(base).mul(
                new org.joml.Quaternionf(body.rot()[0], body.rot()[1], body.rot()[2], body.rot()[3]));
            ids[i] = spawnBody(level, body.states(), body.offsets(), body.blockEntityTags(), body.locals(),
                where[0] + at.x, where[1] + at.y, where[2] + at.z,
                new float[]{rot.x, rot.y, rot.z, rot.w});
            if (ids[i] <= 0) {
                for (int done = 0; done < i; done++) destroyKontraktion(level.getServer(), ids[done]);
                return null;
            }
            if (parked) setBodyParked(ids[i], true);
        }
        for (JointSnap joint : snap.joints()) {
            long id = joint.prismatic()
                ? createPrismaticJoint(ids[joint.a()], ids[joint.b()],
                    joint.anchorA()[0], joint.anchorA()[1], joint.anchorA()[2],
                    joint.anchorB()[0], joint.anchorB()[1], joint.anchorB()[2],
                    joint.axis()[0], joint.axis()[1], joint.axis()[2])
                : createRevoluteJoint(ids[joint.a()], ids[joint.b()],
                    joint.anchorA()[0], joint.anchorA()[1], joint.anchorA()[2],
                    joint.anchorB()[0], joint.anchorB()[1], joint.anchorB()[2],
                    joint.axis()[0], joint.axis()[1], joint.axis()[2]);
            if (id <= 0) {
                for (long bodyId : ids) destroyKontraktion(level.getServer(),bodyId);
                return null;
            }
            if (id > 0 && Float.isFinite(joint.limitMin()) && Float.isFinite(joint.limitMax()))
                setJointLimits(id, joint.limitMin(), joint.limitMax());
            if (id > 0 && joint.motorForce() > 0f)
                setJointMotor(id, joint.motorVelocity(), joint.motorForce());
            if (id > 0 && Float.isFinite(joint.motorTarget()) && joint.motorMaxForce() > 0f)
                setJointMotorPosition(id, joint.motorTarget(), joint.motorStiffness(),
                    joint.motorDamping(), joint.motorMaxForce(), joint.forceBasedPositionMotor());
            // the hand is part of the prop, not of whoever drives it. a parked or lifted mirrored rotor
            // must not run its first steps with normal blades
            if (id > 0 && joint.bladeHand() != 1f && !joint.prismatic())
                setJointBladeCode(id, joint.bladeHand());
            // bodies come back turned as one group, the turn between two of them stays what it was
            if (id > 0 && !setJointTurn(id, joint.turn())) {
                for (long bodyId : ids) destroyKontraktion(level.getServer(), bodyId);
                return null;
            }
        }
        return ids;
    }

    public record AssemblyTransfer(Map<Long, Long> bodies, long root) {}

    // Move the whole joint island between Rapier worlds as one transaction. New bodies and joints are
    // alive before addons see the remap; only then are the old ids removed.
    public static AssemblyTransfer transferAssembly(long rootId, ServerLevel target,
                                                    float[] where, int yawQuarters) {
        return KontraTransfer.move(rootId,target,where,yawQuarters);
    }

    // one body straight from states + offsets at an exact pose. no world blocks are touched, which is
    // the whole point: block cells would round the poses and break the machine
    private static boolean transferStaging;
    static void beginTransferStaging() { transferStaging=true; }
    static void endTransferStaging() { transferStaging=false; }
    static void publishTransferBody(long id) {
        var data=KONTRAS.get(id); var level=levelFor(data);
        if(data==null || level==null) return;
        var p=getCachedPos(id); var q=getCachedRot(id); var render=data.renderArrays();
        KhysicsNetworking.broadcastSpawn(level,new KenderSpawnPayload(id,p.clone(),q.clone(),render.stateIds(),render.offsets(),render.locals(),blockEntityTags(data,level)));
        KoperPhysicsEvents.fireSpawn(id,data);
    }

    public static long spawnBody(ServerLevel level, List<BlockState> states, float[] offsets,
                                 float cx, float cy, float cz, float[] rot) {
        return spawnBody(level, states, offsets, new net.minecraft.nbt.CompoundTag[states.size()],
            cx, cy, cz, rot);
    }

    public static long spawnBody(ServerLevel level, List<BlockState> states, float[] offsets,
                                 net.minecraft.nbt.CompoundTag[] blockEntityTags,
                                 float cx, float cy, float cz, float[] rot) {
        return spawnBody(level, states, offsets, blockEntityTags, null, cx, cy, cz, rot);
    }

    private static long spawnBody(ServerLevel level, List<BlockState> states, float[] offsets,
                                  net.minecraft.nbt.CompoundTag[] blockEntityTags, int[] locals,
                                  float cx, float cy, float cz, float[] rot) {
        if (states.isEmpty() || offsets.length != states.size() * 3 || locals != null && locals.length != offsets.length) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
                "[KoperPhys] spawnBody refused: {} states but {} offset floats", states.size(), offsets.length);
            return -1L;
        }
        // air is not a block of a body (the same rule makeKontraktion keeps): it got a collider, was
        // saved, and loaded back as a body with "minecraft:air" in it
        if (states.stream().anyMatch(BlockState::isAir)) {
            List<BlockState> kept = new ArrayList<>();
            List<net.minecraft.nbt.CompoundTag> tags = new ArrayList<>();
            float[] keptOffsets = new float[offsets.length];
            int[] keptLocals = locals == null ? null : new int[locals.length];
            for (int i = 0; i < states.size(); i++) {
                if (states.get(i).isAir()) continue;
                System.arraycopy(offsets, i * 3, keptOffsets, kept.size() * 3, 3);
                if (keptLocals != null) System.arraycopy(locals, i * 3, keptLocals, kept.size() * 3, 3);
                kept.add(states.get(i));
                tags.add(blockEntityTags != null && i < blockEntityTags.length ? blockEntityTags[i] : null);
            }
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] spawnBody: {} of {} states were air and were left out",
                states.size() - kept.size(), states.size());
            if (kept.isEmpty()) return -1L;
            states = kept;
            offsets = java.util.Arrays.copyOf(keptOffsets, kept.size() * 3);
            locals = keptLocals == null ? null : java.util.Arrays.copyOf(keptLocals, kept.size() * 3);
            blockEntityTags = tags.toArray(new net.minecraft.nbt.CompoundTag[0]);
        }
        long worldHandle = getWorldHandle(level);
        if (worldHandle <= 0) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] spawnBody refused: no world for {}", levelKey(level));
            return -1L;
        }

        float[] masses = new float[states.size()];
        int lightCount = 0;
        for (int i = 0; i < states.size(); i++) {
            masses[i] = KhysWeightBook.get(states.get(i)).mass();
            net.minecraft.nbt.CompoundTag carrier = blockEntityTags != null && i < blockEntityTags.length
                ? blockEntityTags[i] : null;
            var localPhysics = com.koper.koper_lib.api.local.KoperLocalData.physics(states.get(i),
                com.koper.koper_lib.api.local.KoperLocalData.unpack(carrier), masses[i]);
            if (localPhysics != null) masses[i] = localPhysics.mass();
            if (states.get(i).is(LIGHT_BLOCKS)) lightCount++;
        }
        com.koper.koper_lib.physics.terrain.TerrainSlurper.primeArea(level, worldHandle,
            Math.round(cx) - 8, Math.round(cy) - 8, Math.round(cz) - 8,
            Math.round(cx) + 8, Math.round(cy) + 8, Math.round(cz) + 8);

        KontraEntry data;
        try { data = new KontraEntry(levelKey(level), worldHandle, states, offsets, locals); }
        catch (IllegalArgumentException invalid) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] spawnBody refused: {}", invalid.getMessage());
            return -1L;
        }
        long id = KoperPhysBridge.spawnKontraktionOffsets(worldHandle, offsets, masses, lightCount, cx, cy, cz);
        if (id <= 0) {
            // whoever asked gets nothing and usually cannot say why. say it here instead of
            // leaving a caller (blocksgrab, for one) silently doing nothing
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
                "[KoperPhys] spawnBody refused by {}: id={} for {} block(s), first mass {}, at {} {} {}",
                KoperPhysBridge.of(worldHandle).name(), id, states.size(),
                masses.length > 0 ? masses[0] : Float.NaN, cx, cy, cz);
            return -1L;
        }
        KoperPhysBridge.setTransform(worldHandle, id, cx, cy, cz, rot[0], rot[1], rot[2], rot[3]);

        KONTRAS.put(id, data);
        indexLogicalEntry(id, data);
        WORLDS.bodyAdded(data.levelKey(), id);
        BODIES.pos.put(id, new float[]{cx, cy, cz});
        BODIES.rot.put(id, rot.clone());
        KontraGrid grid = data.grid(id);
        for (int i = 0; i < states.size(); i++) {
            BlockState state = states.get(i);
            var tag = blockEntityTags != null && i < blockEntityTags.length ? blockEntityTags[i] : null;
            if (tag == null && !state.hasBlockEntity()) continue;
            BlockPos local = new BlockPos(
                locals == null ? Math.round(offsets[i * 3]) : locals[i * 3],
                locals == null ? Math.round(offsets[i * 3 + 1]) : locals[i * 3 + 1],
                locals == null ? Math.round(offsets[i * 3 + 2]) : locals[i * 3 + 2]);
            try {
                var localPayload = com.koper.koper_lib.api.local.KoperLocalData.unpack(tag);
                if (localPayload != null) data.localData.put(local, localPayload);
                if (!(state.getBlock() instanceof net.minecraft.world.level.block.EntityBlock factory)) continue;
                BlockEntity moved;
                BlockPos gridPos = grid.toGrid(local);
                if (tag != null && tag.contains("id")) {
                    var movedTag = tag.copy();
                    stripKineticNbt(movedTag);
                    moved = BlockEntity.loadStatic(gridPos, state, movedTag, level.registryAccess());
                } else {
                    moved = factory.newBlockEntity(gridPos, state);
                }
                if (moved != null) {
                    moved.setLevel(level);
                    data.blockEntities.put(local, moved);
                }
            } catch (Throwable ex) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] couldn't restore BE snapshot at {}: {}",
                    local, ex.getMessage());
            }
        }
        bootstrapGrid(level, id, data);
        pushMaterials(id, data);
        pushAero(id, data);
        if (!transferStaging) publishTransferBody(id);
        return id;
    }

    // ── joints: bearing = revolute + motor, piston = prismatic + motor ──────────────
    // the public joint API. state lives in KhysJoints, one record per joint, so removing a joint
    // can never leave part of it behind. impulses at a point live here too
    // ids come back instantly, the joint itself materialises next physics step. anchors are
    // LOCAL block-offset coords of each kontra (same space as KontraEntry.blockOffsets values)

    // every live joint, one record each: world, ends, spec, servo, blade hand, stretch flag
    private static final KhysJoints JOINTS = new KhysJoints();

    // full creation params + last motor command — this is what survives a restart (kontras.bin v6)
    public record JointSpec(long a, long b, float[] anchorA, float[] anchorB, float[] axis,
                            boolean prismatic, float motorVel, float motorForce,
                            float limitMin, float limitMax) {
        public boolean limited() {
            return Float.isFinite(limitMin) && Float.isFinite(limitMax);
        }
    }
    // A joint whose two anchors have drifted this far apart is not holding anything any more. Normal
    // solver error on a settled bearing is under 0.005 blocks, so this only trips on real breakage.
    private static final float JOINT_STRETCH_WARN = 0.25f;

    public static Map<Long, JointSpec> jointSpecs() { return JOINTS.specs(); }
    /** Joints with this body on either end: indexed, so it costs what the body has, not every joint in the world. */
    public static List<com.koper.koper_lib.physics.joint.KhysJoints.Joint> jointsTouching(long body) { return JOINTS.touching(body); }

    public static float jointAnchorError(long jointId) {
        JointSpec spec = JOINTS.spec(jointId);
        if (spec == null) return Float.NaN;
        float[] posA = BODIES.pos.get(spec.a());
        float[] rotA = BODIES.rot.get(spec.a());
        if (posA == null || rotA == null) return Float.NaN;
        float[] a = localToWorld(
            spec.anchorA()[0], spec.anchorA()[1], spec.anchorA()[2], posA, rotA);
        float[] b;
        if (spec.b() == 0L) {
            b = spec.anchorB();
        } else {
            float[] posB = BODIES.pos.get(spec.b());
            float[] rotB = BODIES.rot.get(spec.b());
            if (posB == null || rotB == null) return Float.NaN;
            b = localToWorld(
                spec.anchorB()[0], spec.anchorB()[1], spec.anchorB()[2], posB, rotB);
        }
        float dx = b[0] - a[0];
        float dy = b[1] - a[1];
        float dz = b[2] - a[2];
        if (spec.prismatic()) {
            // a slider's anchors part along its axis by design. wrong is only what goes aside, or past an end
            float[] axis = spec.axis();
            org.joml.Vector3f along = new org.joml.Quaternionf(rotA[0], rotA[1], rotA[2], rotA[3])
                .transform(new org.joml.Vector3f(axis[0], axis[1], axis[2]));
            if (along.lengthSquared() > 1.0e-6f) {
                along.normalize();
                float slide = dx * along.x + dy * along.y + dz * along.z;
                float past = 0f;
                if (Float.isFinite(spec.limitMin()) && Float.isFinite(spec.limitMax())) {
                    // limits count from a to b or the other way round, depending on who made the joint
                    past = Math.min(pastEnds(slide, spec.limitMin(), spec.limitMax()), pastEnds(-slide, spec.limitMin(), spec.limitMax()));
                }
                dx -= slide * along.x;
                dy -= slide * along.y;
                dz -= slide * along.z;
                return (float)Math.sqrt(dx * dx + dy * dy + dz * dz + past * past);
            }
        }
        return (float)Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static float pastEnds(float slide, float min, float max) {
        return slide < min ? min - slide : slide > max ? slide - max : 0f;
    }

    public static long createRevoluteJoint(long kontraA, long kontraB,
                                           float ax, float ay, float az,
                                           float bx, float by, float bz,
                                           float axisX, float axisY, float axisZ) {
        return makeJoint(kontraA, kontraB, ax, ay, az, bx, by, bz, axisX, axisY, axisZ, false);
    }

    public static long createPrismaticJoint(long kontraA, long kontraB,
                                            float ax, float ay, float az,
                                            float bx, float by, float bz,
                                            float axisX, float axisY, float axisZ) {
        return makeJoint(kontraA, kontraB, ax, ay, az, bx, by, bz, axisX, axisY, axisZ, true);
    }

    public static long createWorldRevoluteJoint(long kontraId,
                                                float localX, float localY, float localZ,
                                                float worldX, float worldY, float worldZ,
                                                float axisX, float axisY, float axisZ) {
        return makeJoint(kontraId, 0L, localX, localY, localZ, worldX, worldY, worldZ,
            axisX, axisY, axisZ, false);
    }

    // HEADS UP on sign: the world end becomes rapier's body2, so the joint measures the ANCHOR moving
    // relative to your kontra. a positive motor target slides the kontra along -axis, and limits read
    // the same way. negate both if you want "positive = my body goes along +axis".
    public static long createWorldPrismaticJoint(long kontraId,
                                                 float localX, float localY, float localZ,
                                                 float worldX, float worldY, float worldZ,
                                                 float axisX, float axisY, float axisZ) {
        return makeJoint(kontraId, 0L, localX, localY, localZ, worldX, worldY, worldZ,
            axisX, axisY, axisZ, true);
    }

    // body b's frame against body a's at a joint, v_b = turn * v_a, for joints made between bodies that do
    // not stand the same way round (a welder turned a machine onto a body turned otherwise). a joint is
    // born with both frames alike; without the turn the solver tore such a joint across its axis on the
    // first step (owner 2026-12-04, a wishbone went 4000 blocks a tick). no entry = frames alike
    private static final Map<Long, float[]> JOINT_TURNS = new java.util.concurrent.ConcurrentHashMap<>();

    public static float[] jointTurn(long jointId) {
        float[] turn = JOINT_TURNS.get(jointId);
        return turn == null ? null : turn.clone();
    }

    static boolean identityTurn(float[] turn) {
        return turn == null || Math.abs(turn[3]) > 0.99999f;
    }

    // false: the backend cannot turn a joint, and the joint must not be left like that (it would tear)
    public static boolean setJointTurn(long jointId, float[] turn) {
        var joint = JOINTS.get(jointId);
        if (joint == null) return false;
        if (identityTurn(turn)) {
            if (JOINT_TURNS.remove(jointId) != null)
                KoperPhysBridge.jointSetTurn(joint.world(), jointId, 0f, 0f, 0f, 1f);
            return true;
        }
        org.joml.Quaternionf q = new org.joml.Quaternionf(turn[0], turn[1], turn[2], turn[3]).normalize();
        if (!KoperPhysBridge.jointSetTurn(joint.world(), jointId, q.x, q.y, q.z, q.w)) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                "[KoperPhys] joint {} needs a turned frame and this physics backend cannot make one: turned joints do not work", jointId);
            return false;
        }
        JOINT_TURNS.put(jointId, new float[]{q.x, q.y, q.z, q.w});
        return true;
    }

    private static long makeJoint(long kontraA, long kontraB,
                                  float ax, float ay, float az, float bx, float by, float bz,
                                  float axisX, float axisY, float axisZ, boolean prismatic) {
        KontraEntry a = KONTRAS.get(kontraA);
        KontraEntry b = kontraB == 0L ? null : KONTRAS.get(kontraB);
        if (a == null || (kontraB != 0L && b == null)) return -1L;
        if (b != null && a.worldHandle() != b.worldHandle()) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] joint across physics worlds ({} vs {}) — nope", kontraA, kontraB);
            return -1L;
        }
        long jid = prismatic
            ? KoperPhysBridge.createPrismaticJoint(a.worldHandle(), kontraA, kontraB, ax, ay, az, bx, by, bz, axisX, axisY, axisZ)
            : KoperPhysBridge.createRevoluteJoint(a.worldHandle(), kontraA, kontraB, ax, ay, az, bx, by, bz, axisX, axisY, axisZ);
        if (jid > 0) {
            JOINTS.add(jid, a.worldHandle(), new JointSpec(kontraA, kontraB,
                new float[]{ax, ay, az}, new float[]{bx, by, bz}, new float[]{axisX, axisY, axisZ},
                prismatic, 0f, 0f, Float.NaN, Float.NaN));
        }
        return jid;
    }

    /** Selects normal (+1) or mirrored (-1) blade pitch without changing motor direction. Keeps the blades' medium. */
    public static boolean setJointBladeHandedness(long jointId, float hand) {
        if (hand != 1f && hand != -1f) return false;
        return setJointBladeCode(jointId, hand * (jointBladesInWater(jointId) ? 2f : 1f));
    }

    /**
     * Air blades (false, the default) pull out of the water and fade as they go under; water blades
     * (true) pull only under water, a boat screw. Keeps the hand.
     */
    public static boolean setJointBladeMedium(long jointId, boolean water) {
        return setJointBladeCode(jointId, jointBladeHand(jointId) * (water ? 2f : 1f));
    }

    /**
     * The native blade code: the sign is the hand, 1 air blades, 2 water blades. This is what a joint
     * saves and restores; mods use the two setters above.
     */
    public static boolean setJointBladeCode(long jointId, float code) {
        if (code != 1f && code != -1f && code != 2f && code != -2f) return false;
        var joint = JOINTS.get(jointId);
        if (joint == null || joint.spec().prismatic()) return false;
        // same code again is a no-op. sending it every drive tick queued a command and woke the joint
        Float current = joint.bladeHand();
        if (current != null && current == code) return true;
        if (current == null && code == 1f) return true;
        if (!KoperPhysBridge.jointSetBladeHandedness(joint.world(), jointId, code)) return false;
        JOINTS.update(jointId, j -> j.withBladeHand(code));
        return true;
    }

    /** +1 normal, -1 mirrored. A joint nobody set reads +1, the native default. */
    public static float jointBladeHand(long jointId) {
        var joint = JOINTS.get(jointId);
        return joint == null || joint.bladeHand() == null ? 1f : Math.signum(joint.bladeHand());
    }

    /** Whether the joint's blades are water blades. */
    public static boolean jointBladesInWater(long jointId) {
        var joint = JOINTS.get(jointId);
        return joint != null && joint.bladeHand() != null && Math.abs(joint.bladeHand()) > 1.5f;
    }

    // revolute: rad/s + max torque. prismatic: blocks/s + max force. vel 0 + big torque = handbrake
    public static boolean setJointMotor(long jointId, float targetVel, float maxForce) {
        if (!Float.isFinite(targetVel) || !Float.isFinite(maxForce) || maxForce < 0f) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] rejected invalid motor command for joint {}: velocity={}, force={}",
                jointId, targetVel, maxForce);
            return false;
        }
        var joint = JOINTS.get(jointId);
        if (joint == null) return false;
        JointSpec current = joint.spec();
        if (joint.position() == null
                && Float.floatToIntBits(current.motorVel()) == Float.floatToIntBits(targetVel)
                && Float.floatToIntBits(current.motorForce()) == Float.floatToIntBits(maxForce))
            return true;
        KoperPhysBridge.jointSetMotor(joint.world(), jointId, targetVel, maxForce);
        JOINTS.update(jointId, j -> { JointSpec s = j.spec(); return j.withPosition(null).withSpec(new JointSpec(
            s.a(), s.b(), s.anchorA(), s.anchorB(), s.axis(), s.prismatic(), targetVel, maxForce,
            s.limitMin(), s.limitMax())); });
        return true;
    }

    // Rapier position servo. Revolute targets are radians, prismatic targets are blocks.
    public static boolean setJointMotorPosition(long jointId, float target, float stiffness,
                                                float damping, float maxForce) {
        return setJointMotorPosition(jointId, target, stiffness, damping, maxForce, false);
    }

    /** Force-based position servo: cargo mass changes its displacement, suitable for springs. */
    public static boolean setJointMotorPositionForceBased(long jointId, float target, float stiffness,
                                                          float damping, float maxForce) {
        return setJointMotorPosition(jointId, target, stiffness, damping, maxForce, true);
    }

    private static boolean setJointMotorPosition(long jointId, float target, float stiffness,
                                                 float damping, float maxForce, boolean forceBased) {
        if (!Float.isFinite(target) || !Float.isFinite(stiffness)
                || !Float.isFinite(damping) || !Float.isFinite(maxForce)
                || stiffness < 0f || damping < 0f || maxForce < 0f) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
                "[KoperPhys] rejected invalid position motor for joint {}: target={}, stiffness={}, damping={}, force={}",
                jointId, target, stiffness, damping, maxForce);
            return false;
        }
        var joint = JOINTS.get(jointId);
        if (joint == null) return false;
        long wh = joint.world();
        var wanted = new KhysJoints.PositionMotor(target, stiffness, damping, maxForce, forceBased);
        if (wanted.equals(joint.position())) return true;
        if (forceBased)
            KoperPhysBridge.jointSetMotorPositionForceBased(
                wh, jointId, target, stiffness, damping, maxForce);
        else
            KoperPhysBridge.jointSetMotorPosition(
                wh, jointId, target, stiffness, damping, maxForce);
        JOINTS.update(jointId, j -> j.withPosition(wanted));
        return true;
    }

    // Limits use radians for revolute joints and blocks for prismatic joints.
    public static boolean setJointLimits(long jointId, float min, float max) {
        if (!Float.isFinite(min) || !Float.isFinite(max) || min > max) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] rejected invalid limits for joint {}: min={}, max={}",
                jointId, min, max);
            return false;
        }
        var joint = JOINTS.get(jointId);
        if (joint == null) return false;
        JointSpec current = joint.spec();
        if (Float.floatToIntBits(current.limitMin()) == Float.floatToIntBits(min)
                && Float.floatToIntBits(current.limitMax()) == Float.floatToIntBits(max))
            return true;
        KoperPhysBridge.jointSetLimits(joint.world(), jointId, min, max);
        JOINTS.update(jointId, j -> { JointSpec s = j.spec(); return j.withSpec(new JointSpec(
            s.a(), s.b(), s.anchorA(), s.anchorB(), s.axis(), s.prismatic(),
            s.motorVel(), s.motorForce(), min, max)); });
        return true;
    }

    public static boolean clearJointLimits(long jointId) {
        var joint = JOINTS.get(jointId);
        if (joint == null) return false;
        KoperPhysBridge.jointClearLimits(joint.world(), jointId);
        JOINTS.update(jointId, j -> { JointSpec s = j.spec(); return j.withSpec(new JointSpec(
            s.a(), s.b(), s.anchorA(), s.anchorB(), s.axis(), s.prismatic(),
            s.motorVel(), s.motorForce(), Float.NaN, Float.NaN)); });
        return true;
    }

    // ── merge: pour one whole kontra into another (a weld) ─────────────────────────────────────
    // the reverse of a split. every block of the absorbed body moves into the kept one with its block
    // entity and local data, every joint of the absorbed body is made again on the kept one, ON_MERGE
    // tells addons what moved where, then the empty absorbed body goes. the absorbed body is snapped onto
    // the kept body's grid: absorbedPivot lands on keptTarget and the rest follows the nearest quarter turn
    // between the two (a rotor stopped 20 degrees off is turned those 20 degrees). a block landing on a cell
    // the kept body holds goes through ON_MERGE_FOLD: two half filled cells may become one

    // what a merge moved: absorbed-local -> kept-local, old joint id -> its replacement
    // a block lands where it physically stands only when every block is at most this far off the kept grid
    public static final float EXACT_LANDING = 0.15f;

    public record MergeResult(Map<BlockPos, BlockPos> blocks, Map<Long, Long> joints) {}

    // null = refused, the reason is logged as an ERROR and nothing changed
    public static MergeResult mergeKontraktion(MinecraftServer server, long keptId, long absorbedId,
                                               BlockPos absorbedPivot, BlockPos keptTarget) {
        return mergeKontraktion(server, keptId, absorbedId, absorbedPivot, keptTarget, false);
    }

    // keepRealPlace: every block stays where it physically is, however far off the kept grid
    public static MergeResult mergeKontraktion(MinecraftServer server, long keptId, long absorbedId,
                                               BlockPos absorbedPivot, BlockPos keptTarget, boolean keepRealPlace) {
        return mergeKontraktion(server, keptId, absorbedId, absorbedPivot, keptTarget, keepRealPlace, null);
    }

    // extraTurn: quarter turns in the kept frame on top of the snapped one (a welder turning the piece
    // it sticks on with R). null = none
    public static MergeResult mergeKontraktion(MinecraftServer server, long keptId, long absorbedId,
                                               BlockPos absorbedPivot, BlockPos keptTarget, boolean keepRealPlace,
                                               int[][] extraTurn) {
        KontraEntry kept = KONTRAS.get(keptId), absorbed = KONTRAS.get(absorbedId);
        if (kept == null || absorbed == null || keptId == absorbedId) return refuseMerge(keptId, absorbedId, "no such pair of bodies");
        if (kept.worldHandle() != absorbed.worldHandle()) return refuseMerge(keptId, absorbedId, "different physics worlds");
        ServerLevel level = findLevel(server, kept.levelKey());
        float[] keptPos = BODIES.pos.get(keptId), keptRot = BODIES.rot.get(keptId);
        float[] absorbedRot = BODIES.rot.get(absorbedId);
        float[] pivotOffset = absorbed.blockOffsets.get(absorbedPivot);
        if (level == null || keptPos == null || keptRot == null || absorbedRot == null || pivotOffset == null)
            return refuseMerge(keptId, absorbedId, "a body has no pose yet or the pivot is not one of its blocks");
        int[][] turn = snappedRelativeTurn(keptRot, absorbedRot);
        if (turn == null) return refuseMerge(keptId, absorbedId, "could not find a quarter turn between the bodies");
        if (extraTurn != null) turn = multiplyTurns(extraTurn, turn);
        for (var spec : jointSpecs().values())
            if ((spec.a() == keptId && spec.b() == absorbedId) || (spec.a() == absorbedId && spec.b() == keptId))
                return refuseMerge(keptId, absorbedId, "they are the two halves of one joint");

        KontraGrid keptGrid = kept.grid(keptId);
        float[] targetOffset = keptGrid.offsetFor(keptTarget);
        Map<BlockPos, BlockPos> remap = new LinkedHashMap<>();
        List<BlockPos> taken = new ArrayList<>();
        for (BlockPos local : absorbed.blocks.keySet()) {
            int[] d = turnVector(turn, local.getX() - absorbedPivot.getX(), local.getY() - absorbedPivot.getY(),
                local.getZ() - absorbedPivot.getZ());
            BlockPos into = keptTarget.offset(d[0], d[1], d[2]);
            if (kept.blocks.containsKey(into)) taken.add(local.immutable());
            remap.put(local.immutable(), into);
        }
        float[] absorbedPos = BODIES.pos.get(absorbedId);
        if (absorbedPos == null) return refuseMerge(keptId, absorbedId, "the absorbed body has no pose yet");

        // where each block lands. snapped onto the kept grid unless every block is within EXACT_LANDING of
        // where it physically is: two heads on facing bearings sit a plate apart off the grid (2 px), and
        // snapping jumped one of them those pixels away from its own bearing. then they keep their real
        // place. a quarter block let two springs sagged to different heights land off the grid too, and
        // everything built on them later sat that far off (owner 2026-11-18)
        Map<BlockPos, float[]> landing = new LinkedHashMap<>();
        boolean exact = true;
        for (var move : remap.entrySet()) {
            BlockPos into = move.getValue();
            float[] grid = {targetOffset[0] + into.getX() - keptTarget.getX(), targetOffset[1] + into.getY() - keptTarget.getY(),
                targetOffset[2] + into.getZ() - keptTarget.getZ()};
            float[] own = absorbed.blockOffsets.get(move.getKey());
            float[] real = grid;
            if (own != null) {
                float[] world = localToWorld(own[0], own[1], own[2], absorbedPos, absorbedRot);
                real = worldToLocalPoint(world[0], world[1], world[2], keptPos, keptRot);
            }
            if (!keepRealPlace && (Math.abs(real[0] - grid[0]) > EXACT_LANDING || Math.abs(real[1] - grid[1]) > EXACT_LANDING
                    || Math.abs(real[2] - grid[2]) > EXACT_LANDING))
                exact = false;
            landing.put(move.getKey(), exact ? real : grid);
            if (!exact) break;
        }
        if (!exact) for (var move : remap.entrySet()) {
            BlockPos into = move.getValue();
            landing.put(move.getKey(), new float[]{targetOffset[0] + into.getX() - keptTarget.getX(),
                targetOffset[1] + into.getY() - keptTarget.getY(), targetOffset[2] + into.getZ() - keptTarget.getZ()});
        }

        // a cell both bodies hold: only a cell an addon can fold the other one into (two half filled cells
        // meeting between two plates). anything else really would sit inside the other body
        Map<BlockPos, net.minecraft.nbt.CompoundTag> folded = new LinkedHashMap<>();
        for (BlockPos local : taken) {
            BlockPos into = remap.get(local);
            float[] here = kept.blockOffsets.get(into), there = landing.get(local);
            net.minecraft.nbt.CompoundTag data = null;
            // a cell with a block entity is offered too: a hook that folds it away takes over its contents
            // (the welder gives a block put on a bearing head back as an item)
            if (here != null && there != null)
                data = KoperPhysicsEvents.fireMergeFold(kept, into, absorbed, local, turn,
                    new float[]{there[0] - here[0], there[1] - here[1], there[2] - here[2]});
            if (data == null)
                return refuseMerge(keptId, absorbedId, "block " + local.toShortString() + " would land on "
                    + into.toShortString() + ", which is taken, and nothing could fold the two cells into one");
            folded.put(local, data);
        }

        // joints first, in the kept body's frame: adding blocks does not move that frame
        record Remade(KoperPhys.JointSpec spec, long oldId, boolean absorbedIsA) {}
        List<Remade> remake = new ArrayList<>();
        for (var entry : jointSpecs().entrySet())
            if (entry.getValue().a() == absorbedId || entry.getValue().b() == absorbedId)
                remake.add(new Remade(entry.getValue(), entry.getKey(), entry.getValue().a() == absorbedId));
        Map<Long, Long> jointRemap = new LinkedHashMap<>();
        for (Remade r : remake) {
            // anchors and axes go over where they physically are, NOT snapped with the blocks. two heads on
            // facing bearings sit a plate apart off the grid; a snapped anchor puts that bearing's hinge a
            // few pixels from where the other bearing holds the same body, and the two joints fight forever
            float[] old = r.absorbedIsA() ? r.spec().anchorA() : r.spec().anchorB();
            float[] world = localToWorld(old[0], old[1], old[2], absorbedPos, absorbedRot);
            float[] anchor = worldToLocalPoint(world[0], world[1], world[2], keptPos, keptRot);
            // the axis is written in end a's frame: it only changes frame when the absorbed body was end a
            float[] axis = r.spec().axis().clone();
            if (r.absorbedIsA()) {
                float[] worldAxis = localToWorld(axis[0], axis[1], axis[2], new float[]{0, 0, 0}, absorbedRot);
                axis = worldVectorToLocal(worldAxis[0], worldAxis[1], worldAxis[2], keptRot);
            }
            long made;
            if (r.absorbedIsA()) {
                float[] other = r.spec().anchorB();
                made = makeJoint(keptId, r.spec().b(), anchor[0], anchor[1], anchor[2], other[0], other[1], other[2],
                    axis[0], axis[1], axis[2], r.spec().prismatic());
            } else {
                float[] other = r.spec().anchorA();
                made = makeJoint(r.spec().a(), keptId, other[0], other[1], other[2], anchor[0], anchor[1], anchor[2],
                    axis[0], axis[1], axis[2], r.spec().prismatic());
            }
            if (made <= 0) {
                for (long undo : jointRemap.values()) destroyJoint(undo);
                return refuseMerge(keptId, absorbedId, "joint " + r.oldId() + " could not be made again on the kept body");
            }
            if (r.spec().limited()) setJointLimits(made, r.spec().limitMin(), r.spec().limitMax());
            if (r.spec().motorForce() > 0f) setJointMotor(made, r.spec().motorVel(), r.spec().motorForce());
            // kept-local = turn * absorbed-local. the far end did not turn, so the joint is born turned by
            // whatever the absorbed body was turned against the kept one
            org.joml.Quaternionf turnQ = turnQuaternion(turn);
            float[] oldTurn = jointTurn(r.oldId());
            org.joml.Quaternionf rel = oldTurn == null ? new org.joml.Quaternionf()
                : new org.joml.Quaternionf(oldTurn[0], oldTurn[1], oldTurn[2], oldTurn[3]);
            org.joml.Quaternionf born = r.absorbedIsA()
                ? new org.joml.Quaternionf(rel).mul(new org.joml.Quaternionf(turnQ).conjugate())
                : new org.joml.Quaternionf(turnQ).mul(rel);
            if (!setJointTurn(made, new float[]{born.x, born.y, born.z, born.w})) {
                for (long undo : jointRemap.values()) destroyJoint(undo);
                destroyJoint(made);
                return refuseMerge(keptId, absorbedId, "joint " + r.oldId() + " needs a turned frame the physics backend cannot make");
            }
            jointRemap.put(r.oldId(), made);
        }

        var cells = CELLS.write(kept.levelKey());
        for (var move : remap.entrySet()) {
            BlockPos from = move.getKey(), into = move.getValue();
            var fold = folded.get(from);
            if (fold != null) {
                kept.localData.put(into, fold);
                continue;
            }
            BlockState state = turnState(absorbed.blocks.get(from), turn);
            float[] off = landing.get(from);
            kept.addBlock(into, state, off[0], off[1], off[2]);
            KoperPhysBridge.addBlockAtOffset(kept.worldHandle(), keptId, off[0], off[1], off[2],
                KhysWeightBook.get(state).mass());
            BlockEntity be = relocateBlockEntity(absorbed.blockEntities.get(from), keptGrid.toGrid(into), state, level);
            if (be != null) kept.blockEntities.put(into, be);
            var data = absorbed.localData.get(from);
            // the pieces inside a cell turn with it: the block turned and its micro pieces stayed put, so a
            // welded half stood a micro block off where the welder showed it (owner 2026-12-04)
            if (data != null) kept.localData.put(into, turnLocalData(absorbed.blocks.get(from), data, turn));
            cells.putLogical(keptGrid.toGrid(into).asLong(), keptId, into);
        }
        kept.invalidateSolidCells();
        kept.invalidateLogicCells();
        keptGrid.invalidateBoundaryContacts();
        keptGrid.invalidateExternalCache();
        pushMaterials(keptId, kept);
        pushAero(keptId, kept);
        respawnWithNewBlocks(server, keptId, kept, keptPos, keptRot);
        if (!folded.isEmpty()) localDataChanged(level, keptId, folded.keySet().stream().map(remap::get).toList());

        Map<BlockPos, BlockPos> blocks = Collections.unmodifiableMap(remap);
        Map<Long, Long> joints = Collections.unmodifiableMap(jointRemap);
        KoperPhysicsEvents.fireMerge(keptId, absorbedId, blocks, joints);
        destroyKontraktion(server, absorbedId);
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KoperPhys] merged {} into {} ({} blocks, {} folded into kept cells, {} joints made again)",
            absorbedId, keptId, remap.size(), folded.size(), jointRemap.size());
        return new MergeResult(blocks, joints);
    }

    // ── slide blocks inside their body ────────────────────────────────────────────────────────────────
    // moves some blocks of one body by a vector in the body's own frame, their cells unchanged: an addon
    // centring a wheel between the two bearings that hold it. collider, mass and clients follow; the body
    // itself does not move. false when refused, the reason is logged as an ERROR and nothing changed

    public static boolean shiftBlocks(MinecraftServer server, long kontraId, Collection<BlockPos> which,
                                      float dx, float dy, float dz) {
        KontraEntry data = KONTRAS.get(kontraId);
        float[] pos = BODIES.pos.get(kontraId), rot = BODIES.rot.get(kontraId);
        if (data == null || pos == null || rot == null) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] shift of blocks in {} refused: no such body or no pose yet", kontraId);
            return false;
        }
        for (BlockPos local : which)
            if (data.blockOffsets.get(local) == null || data.blocks.get(local) == null) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] shift of blocks in {} refused: {} is not one of its blocks",
                    kontraId, local.toShortString());
                return false;
            }
        for (BlockPos local : which) {
            float[] old = data.blockOffsets.get(local);
            BlockState state = data.blocks.get(local);
            KoperPhysBridge.removeBlockAtExactOffset(data.worldHandle(), kontraId, old[0], old[1], old[2]);
            float[] moved = {old[0] + dx, old[1] + dy, old[2] + dz};
            data.blockOffsets.put(local, moved);
            KoperPhysBridge.addBlockAtOffset(data.worldHandle(), kontraId, moved[0], moved[1], moved[2],
                KhysWeightBook.get(state).mass());
        }
        data.invalidateSolidCells();
        data.invalidateLogicCells();
        KontraGrid grid = data.grid(kontraId);
        grid.invalidateBoundaryContacts();
        grid.invalidateExternalCache();
        pushMaterials(kontraId, data);
        pushAero(kontraId, data);
        respawnWithNewBlocks(server, kontraId, data, pos, rot);
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KoperPhys] shifted {} blocks of {} by {} {} {}", which.size(), kontraId,
            String.format(java.util.Locale.ROOT, "%.3f", dx), String.format(java.util.Locale.ROOT, "%.3f", dy),
            String.format(java.util.Locale.ROOT, "%.3f", dz));
        return true;
    }

    private static MergeResult refuseMerge(long keptId, long absorbedId, String why) {
        com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] merge of {} into {} refused: {}", absorbedId, keptId, why);
        return null;
    }

    // the absorbed body's frame seen from the kept one, rounded to the nearest of the 24 quarter turns.
    // column j is where the absorbed body's axis j points in the kept body's frame
    public static int[][] multiplyTurns(int[][] first, int[][] then) {
        int[][] out = new int[3][3];
        for (int i = 0; i < 3; i++)
            for (int j = 0; j < 3; j++)
                for (int k = 0; k < 3; k++) out[i][j] += first[i][k] * then[k][j];
        return out;
    }

    public static int[][] snappedRelativeTurn(float[] keptRot, float[] absorbedRot) {
        int[][] turn = new int[3][3];
        boolean[] used = new boolean[3];
        float[][] columns = new float[3][];
        for (int j = 0; j < 3; j++) {
            float[] unit = new float[3];
            unit[j] = 1f;
            float[] world = localToWorld(unit[0], unit[1], unit[2], new float[]{0, 0, 0}, absorbedRot);
            columns[j] = worldVectorToLocal(world[0], world[1], world[2], keptRot);
        }
        // strongest components first, so a 45 degree tie cannot hand two columns the same row
        for (int pick = 0; pick < 3; pick++) {
            int bestColumn = -1, bestRow = -1;
            float best = -1f;
            for (int j = 0; j < 3; j++) {
                boolean taken = false;
                for (int i = 0; i < 3; i++) if (turn[i][j] != 0) taken = true;
                if (taken) continue;
                for (int i = 0; i < 3; i++)
                    if (!used[i] && Math.abs(columns[j][i]) > best) { best = Math.abs(columns[j][i]); bestColumn = j; bestRow = i; }
            }
            if (bestColumn < 0) return null;
            used[bestRow] = true;
            turn[bestRow][bestColumn] = columns[bestColumn][bestRow] >= 0f ? 1 : -1;
        }
        int det = turn[0][0] * (turn[1][1] * turn[2][2] - turn[1][2] * turn[2][1])
            - turn[0][1] * (turn[1][0] * turn[2][2] - turn[1][2] * turn[2][0])
            + turn[0][2] * (turn[1][0] * turn[2][1] - turn[1][1] * turn[2][0]);
        return det == 1 ? turn : null;
    }

    public static int[] turnVector(int[][] turn, int x, int y, int z) {
        return new int[]{turn[0][0] * x + turn[0][1] * y + turn[0][2] * z,
            turn[1][0] * x + turn[1][1] * y + turn[1][2] * z,
            turn[2][0] * x + turn[2][1] * y + turn[2][2] * z};
    }

    static float[] turnVector(int[][] turn, float x, float y, float z) {
        return new float[]{turn[0][0] * x + turn[0][1] * y + turn[0][2] * z,
            turn[1][0] * x + turn[1][1] * y + turn[1][2] * z,
            turn[2][0] * x + turn[2][1] * y + turn[2][2] * z};
    }

    // facing and axis properties follow the turn; anything else stays as it was
    @SuppressWarnings({"unchecked", "rawtypes"})
    // a quarter turn matrix (v' = turn * v) as a quaternion
    public static org.joml.Quaternionf turnQuaternion(int[][] turn) {
        org.joml.Matrix3f matrix = new org.joml.Matrix3f();
        for (int row = 0; row < 3; row++) for (int col = 0; col < 3; col++) matrix.set(col, row, turn[row][col]);
        return new org.joml.Quaternionf().setFromNormalized(matrix);
    }

    public static net.minecraft.nbt.CompoundTag turnLocalData(BlockState state, net.minecraft.nbt.CompoundTag data, int[][] turn) {
        if (data == null || turn[0][0] == 1 && turn[1][1] == 1 && turn[2][2] == 1) return data == null ? null : data.copy();
        for (var hook : KoperPhysicsEvents.ON_TURN_DATA) {
            try {
                var turned = hook.turn(state, data, turn);
                if (turned != null) return turned;
            } catch (RuntimeException error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] turning the local data of {} failed, its pieces stay unturned: {}",
                    state, error.toString(), error);
            }
        }
        return data.copy();
    }

    public static BlockState turnState(BlockState state, int[][] turn) {
        if (turn[0][0] == 1 && turn[1][1] == 1 && turn[2][2] == 1) return state;
        BlockState out = state;
        for (var property : state.getProperties()) {
            Object value = state.getValue(property);
            if (value instanceof net.minecraft.core.Direction direction) {
                int[] v = turnVector(turn, direction.getStepX(), direction.getStepY(), direction.getStepZ());
                net.minecraft.core.Direction turned = net.minecraft.core.Direction.getNearest(v[0], v[1], v[2], null);
                if (turned != null && property.getPossibleValues().contains(turned))
                    out = out.setValue((net.minecraft.world.level.block.state.properties.Property) property, (Comparable) turned);
            } else if (value instanceof net.minecraft.core.Direction.Axis axis) {
                net.minecraft.core.Direction along = net.minecraft.core.Direction.fromAxisAndDirection(axis,
                    net.minecraft.core.Direction.AxisDirection.POSITIVE);
                int[] v = turnVector(turn, along.getStepX(), along.getStepY(), along.getStepZ());
                net.minecraft.core.Direction turned = net.minecraft.core.Direction.getNearest(v[0], v[1], v[2], null);
                if (turned != null && property.getPossibleValues().contains(turned.getAxis()))
                    out = out.setValue((net.minecraft.world.level.block.state.properties.Property) property, (Comparable) turned.getAxis());
            }
        }
        for (var hook : KoperPhysicsEvents.ON_TURN_STATE) {
            BlockState next = hook.turn(state, out, turn);
            if (next != null) out = next;
        }
        return out;
    }

    public static void destroyJoint(long jointId) {
        if (JOINTS.contains(jointId))
            for (var hook : KoperPhysicsEvents.ON_JOINT_DESTROY) {
                try { hook.accept(jointId); }
                catch (Throwable error) { com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] joint destroy hook failed", error); }
            }
        // a hook may have destroyed it already, only whoever removes the record frees the native joint
        var removed = JOINTS.remove(jointId);
        JOINT_TURNS.remove(jointId);
        if (removed != null) KoperPhysBridge.destroyJoint(removed.world(), jointId);
    }

    // [angle rad | slide blocks, velocity along axis, angle counted past +-pi] — wheels read their spin
    // speed off this. the third one is missing on backends that don't count turns (elpe)
    // null while the async create hasn't landed yet (poll next tick) or after the joint died
    public static float[] jointState(long jointId) {
        var joint = JOINTS.get(jointId);
        return joint == null ? null : KoperPhysBridge.jointState(joint.world(), jointId);
    }

    // both kontra ids of a live joint, [a, b] — addons rebuild their graphs from this after splits
    public static long[] jointEnds(long jointId) {
        var joint = JOINTS.get(jointId);
        return joint == null ? null : joint.ends();
    }

    // world-space point. off-centre hits get the spin Rapier calculates from the real mass properties.
    public static boolean applyImpulseAtPoint(long kontraId,
                                              float ix, float iy, float iz,
                                              float px, float py, float pz) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null) return false;
        KoperPhysBridge.applyImpulseAtPoint(data.worldHandle(), kontraId, ix, iy, iz, px, py, pz);
        return true;
    }

    // Body-local impulse and point, resolved together on the physics thread. False means unsupported.
    public static boolean applyLocalImpulseAtPoint(long kontraId,
                                                   float ix, float iy, float iz,
                                                   float px, float py, float pz) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null || !Float.isFinite(ix) || !Float.isFinite(iy) || !Float.isFinite(iz)
                || !Float.isFinite(px) || !Float.isFinite(py) || !Float.isFinite(pz)) return false;
        return KoperPhysBridge.applyLocalImpulseAtPoint(data.worldHandle(), kontraId, ix, iy, iz, px, py, pz);
    }

    public static boolean applyAttackImpulse(ServerPlayer player, long kontraId,
                                             int lx, int ly, int lz,
                                             float hitX, float hitY, float hitZ) {
        KontraEntry data = KONTRAS.get(kontraId);
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.get(kontraId);
        if (data == null || pos == null || rot == null || player == null) return false;
        // creative does NOT shove. you are building in there, and a machine that jumps every time
        // you tap it is unusable. punching things around is a survival thing
        if (player.isCreative()) return false;
        BlockPos local = new BlockPos(lx, ly, lz);
        float[] off = data.blockOffsets.get(local);
        float ox = off != null ? off[0] : lx;
        float oy = off != null ? off[1] : ly;
        float oz = off != null ? off[2] : lz;
        float[] point = localToWorld(ox + hitX, oy + hitY, oz + hitZ, pos, rot);
        Vec3 look = player.getLookAngle().normalize();
        float strength = 14f;
        return applyImpulseAtPoint(kontraId,
            (float)look.x * strength, (float)look.y * strength, (float)look.z * strength,
            point[0], point[1], point[2]);
    }

    // Rust drops the joints with the body; here we just forget the records + tell addons via ON_DESTROY
    private static void dropJointsOf(long kontraId) {
        for (var joint : JOINTS.touching(kontraId)) {
            for (var hook : KoperPhysicsEvents.ON_JOINT_DESTROY) {
                try { hook.accept(joint.id()); }
                catch (Throwable error) { com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] joint destroy hook failed", error); }
            }
            JOINTS.remove(joint.id());
        }
    }

    // one knob for how hard water pushes up (displaced mass per full block). 1.0 default
    public static void setWaterDensity(ServerLevel level, float density) {
        long wh = getWorldHandle(level);
        if (wh > 0) KoperPhysBridge.setWaterDensity(wh, density);
    }

    // ── seats, aero mode and direct body controls ───────────────────────────────────
    // small setters addons call on a body: seat entity, aerodynamics mode, damping, velocity, parking

    // spawn the official mount at LOCAL kontra coords (same space as KontraEntry.blockOffsets).
    // returns null if the kontra doesn't live here. addon then player.startRiding(seat, true)
    public static KontraSeat spawnSeat(ServerLevel level, long kontraId, float lx, float ly, float lz) {
        KontraSeat staged = KontraTransfer.reusableSeat(level,kontraId,lx,ly,lz);
        if (staged != null) return staged;
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null || !data.levelKey().equals(levelKey(level))) return null;
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.getOrDefault(kontraId, new float[]{0f, 0f, 0f, 1f});
        if (pos == null) return null;
        KontraSeat seat = new KontraSeat(KontraSeat.TYPE, level);
        seat.bindTo(kontraId, lx, ly, lz);
        float[] w = localToWorld(lx, ly, lz, pos, rot);
        seat.setPos(w[0], w[1], w[2]);
        if (!level.addFreshEntity(seat)) return null;
        com.koper.koper_lib.network.KontraMotionServer.track(seat);
        return seat;
    }

    // mode null = drop the override, the kontra follows the global default again
    public static boolean setAeroMode(long kontraId, AeroMode mode) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null) return false;
        data.setAeroMode(mode);
        KoperPhysBridge.setAeroMode(data.worldHandle(), kontraId, data.aeroMode().id());
        return true;
    }

    /** the default for bodies in this dimension: its JSON aero_mode, else the global config */
    public static AeroMode defaultAeroMode(String levelKey) {
        String dimension = levelKey == null ? null : levelKey.substring(levelKey.indexOf('/') + 1);
        AeroMode own = dimension == null ? null : com.koper.koper_lib.physics.dim.KhysDimensions.getFor(dimension).aeroMode();
        return own != null ? own : defaultAeroMode();
    }

    // after a pack reload: every body without its own override follows its dimension's default again
    public static void refreshDefaultAeroModes() {
        for (var entry : KONTRAS.entrySet()) {
            if (entry.getValue().aeroOverride() != null) continue;
            KoperPhysBridge.setAeroMode(entry.getValue().worldHandle(), entry.getKey(), entry.getValue().aeroMode().id());
        }
    }

    public static AeroMode defaultAeroMode() {
        AeroMode mode = AeroMode.parse(KhysicsConfig.get().defaultAeroMode);
        return mode != null ? mode : AeroMode.CORRECT;
    }

    // new global default, pushed at once to every kontra without its own override
    public static int setDefaultAeroMode(AeroMode mode) {
        KhysicsConfig.get().defaultAeroMode = mode.key();
        KhysicsConfig.save();
        int moved = 0;
        for (var entry : KONTRAS.entrySet()) {
            if (entry.getValue().aeroOverride() != null) continue;
            // a dimension with its own aero_mode keeps it
            KoperPhysBridge.setAeroMode(entry.getValue().worldHandle(), entry.getKey(), entry.getValue().aeroMode().id());
            moved++;
        }
        return moved;
    }

    public static boolean setBodyDamping(long kontraId, float linear, float angular) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null || !Float.isFinite(linear) || !Float.isFinite(angular)
                || linear < 0f || angular < 0f) return false;
        KoperPhysBridge.setDamping(data.worldHandle(), kontraId, linear, angular);
        return true;
    }

    public static boolean setBodyVelocity(long kontraId, float x, float y, float z) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z))
            return false;
        KoperPhysBridge.setVelocity(data.worldHandle(), kontraId, x, y, z);
        return true;
    }

    public static boolean setBodyParked(long kontraId, boolean parked) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null) return false;
        KoperPhysBridge.setParked(data.worldHandle(), kontraId, parked);
        return true;
    }

    // ── tick: one server tick of every body ─────────────────────────────────────────
    // pull native snapshots, stream terrain, keep sleep state, run grid block entities, pilot ships,
    // process splits and record the pose ledger. order matters: poses first, everything else reads them

    private static long tickCounter = 0L;
    private static final KhysPoseSchedule POSE_SCHEDULE = new KhysPoseSchedule();
    private static volatile boolean physicsPaused = false;
    // when paused + step requested, run exactly one tick then re-pause
    private static volatile boolean doOneStep = false;

    public static void setPaused(boolean paused) { physicsPaused = paused; }
    public static boolean isPaused()             { return physicsPaused; }
    public static void requestStep()             { doOneStep = true; }

    public static void tickPlayerKontraInteractions(MinecraftServer server) {
        if (KONTRAS.isEmpty()) return;
        if (physicsPaused && !doOneStep) return;
        pilotShips(server);
        flightStickLoop(server);
    }

    private static boolean bootBannerShown = false;

    private static String fmtMs(float value) {
        return String.format(java.util.Locale.ROOT, "%.2f", value);
    }

    // slow motion, said out loud. The physics thread steps 60 times a second on its own clock; when a
    // step costs more than the time it simulates, bodies move in slow motion while the game runs on.
    // The engine measures those stretches and names the part of the worst step that ate the time
    private static final Map<Long, Float> SLOW_MOTION_SEEN = new HashMap<>();

    private static void reportSlowMotion(long worldHandle) {
        float[] lag = KoperPhysBridge.lag(worldHandle);
        if (lag == null || lag[0] == 0f) return;
        Float seen = SLOW_MOTION_SEEN.put(worldHandle, lag[0]);
        if (seen != null && seen == lag[0]) return;
        com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
            "[Khysics] SLOW MOTION in physics world {}: bodies ran at {}% of real time for {} s. "
                + "Worst step {} ms = commands {} ({} of them) + terrain sections {} + water/aero/pushes {} + solver {} "
                + "+ joint projection {} + post passes {} + snapshot {}. {} bodies ({} awake), {} joints, {} pairs in contact. "
                + "Server-thread physics bookkeeping averages {} ms a tick",
            worldHandle, Math.round(lag[1]), fmtMs(lag[2]),
            fmtMs(lag[3]), fmtMs(lag[4]), (int) lag[11], fmtMs(lag[5]), fmtMs(lag[6]), fmtMs(lag[7]),
            fmtMs(lag[8]), fmtMs(lag[9]), fmtMs(lag[10]), (int) lag[12], (int) lag[13], (int) lag[14], (int) lag[15],
            fmtMs(serverTickMs));
    }

    public static void tickAll(MinecraftServer server) {
        // a new server (or a new world in singleplayer) is a new thread. two compares when it isn't
        com.koper.koper_lib.physics.scope.KhysScope.bindCurrentThread();
        KontraGridContext.bindCurrentThread();
        if (KONTRAS.isEmpty()) return;
        if (physicsPaused && !doOneStep) return;
        long tickStart = System.nanoTime();
        try {
            tickAll0(server);
            com.koper.koper_lib.physics.body.KhysPushers.serverTick();
        } finally {
            serverTickNanos += System.nanoTime() - tickStart;
            if (++serverTickSamples >= 100) {
                serverTickMs = (float)(serverTickNanos / 1.0e6 / serverTickSamples);
                serverTickNanos = 0L;
                serverTickSamples = 0;
            }
        }
    }

    private static long serverTickNanos;
    private static int serverTickSamples;
    private static volatile float serverTickMs;

    // what the kontraption bookkeeping costs the SERVER thread each tick (physics itself runs on its
    // own thread — if this number is small and the game still stutters, the cost is elsewhere)
    public static float serverTickCostMs() { return serverTickMs; }

    // bodies whose last block went away through the grid (an explosion, a piston, a script setBlock).
    // breakBlock destroys its body on the spot, the grid path is inside a block update and can't, so
    // it lands here and goes at the start of the next tick. left alone it was a body of nothing: no
    // collider, still jointed, and dropped from the save while everything wired to it stayed
    private static final Set<Long> EMPTIED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static void emptied(long kontraId) { EMPTIED.add(kontraId); }

    private static void tickAll0(MinecraftServer server) {
        doOneStep = false;
        tickCounter++;
        if (!EMPTIED.isEmpty()) {
            for (long id : List.copyOf(EMPTIED)) {
                EMPTIED.remove(id);
                KontraEntry emptied = KONTRAS.get(id);
                if (emptied != null && emptied.blocks.isEmpty()) destroyKontraktion(server, id);
            }
            if (KONTRAS.isEmpty()) return;
        }
        if (!bootBannerShown) {
            bootBannerShown = true;
            // build marker — if this line is missing from the log, the game is running a STALE build
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KoperPhys] build marker: r20-real-packets");
        }

        // only poll worlds that actually have kontraktions — empty worlds spam 0-transforms warning
        Set<Long> handles = new HashSet<>();
        Map<Long, ServerLevel> handleLevels = new HashMap<>();
        for (KontraEntry d : KONTRAS.values()) {
            if (handles.add(d.worldHandle())) {
                ServerLevel lvl = findLevel(server, d.levelKey());
                if (lvl != null) handleLevels.put(d.worldHandle(), lvl);
            }
        }

        // heartbeat the physics threads so they keep stepping. this only runs while the game is ticking,
        // so a pause (or manual physics-pause above) stops the pings → the threads freeze → nothing drifts
        for (long wh : handles) if (wh > 0) KoperPhysBridge.heartbeat(wh);

        if (tickCounter % 20 == 0) for (long wh : handles) if (wh > 0) reportSlowMotion(wh);
        if (PoseSlack.STATS && tickCounter % 1200 == 0)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[PoseSlack] logic reuses={} boundary scans={} wrong={}",
                KontraEntry.logicSlackReuses, KontraGrid.boundaryScans, PoseSlack.mismatches);

        // where the physics second actually goes. debugMode only — two array reads a second
        if (tickCounter % 100 == 0 && com.koper.koper_lib.config.KoperLibConfig.get().debugMode) {
            for (long wh : handles) {
                if (wh <= 0) continue;
                float[] p = KoperPhysBridge.profile(wh);
                if (p == null) continue;
                com.koper.koper_lib.coremod.KoperCore.LOGGER.info(
                    "[KhysProfile] world={} kontras={} step={}ms (sections {} | fluid+aero {} | solver {} | joints {} | post {}) serverTick={}ms contactScans={}/100t",
                    wh, KONTRAS.size(), fmtMs(p[0]), fmtMs(p[1]), fmtMs(p[2]), fmtMs(p[3]), fmtMs(p[4]), fmtMs(p[5]),
                    fmtMs(serverTickMs), KontraGrid.boundaryScans);
            }
            KontraGrid.boundaryScans = 0;
        }

        // feed whatever terrain sections the physics is missing — budgeted inside
        for (var he : handleLevels.entrySet()) {
            if (he.getKey() > 0) com.koper.koper_lib.physics.terrain.TerrainSlurper.pump(he.getValue(), he.getKey());
        }

        KhysSimulationDistance.tick(server, tickCounter);

        // group by level key so updates only go to players in the right dimension
        Map<String, List<Long>>    idsByLevel  = new HashMap<>();
        Map<String, List<float[]>> tfsByLevel  = new HashMap<>();
        List<Long> lost = null; // kontras that escaped to NaN/inf or way below the world → cull after
        // clients get each body where it was when this tick was due, not when it ran (KhysPoseSchedule)
        long poseNow = System.nanoTime();
        POSE_SCHEDULE.tick(poseNow);
        if (tickCounter % 100 == 3) POSE_SCHEDULE.retain(KONTRAS.keySet());

        for (long wh : handles) {
            if (wh <= 0) continue;
            int maxK = KONTRAS.size() + 4;
            float[] buf = new float[maxK * KoperPhysBridge.TRANSFORM_STRIDE];
            int count   = KoperPhysBridge.getAllTransforms(wh, buf, maxK);
            if (count == 0 && tickCounter % 100 == 1) com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] getAllTransforms handle={} returned 0 — physics thread dead or snapshot empty", wh);
            // one world, one flight policy: looked up once here, not per body per tick
            ServerLevel policyLevel = handleLevels.get(wh);
            var flight = policyLevel == null ? KontraFlightPolicy.DEFAULT
                : com.koper.koper_lib.physics.dim.KhysDimensions.getFor(
                    policyLevel.dimension().identifier().toString()).flight();

            for (int i = 0; i < count; i++) {
                int b = i * KoperPhysBridge.TRANSFORM_STRIDE;
                long id = ((long) Float.floatToRawIntBits(buf[b]) & 0xFFFFFFFFL)
                        | (((long) Float.floatToRawIntBits(buf[b+1]) & 0xFFFFFFFFL) << 32);
                float[] pos = { buf[b+2], buf[b+3], buf[b+4] };
                float[] rot = { buf[b+5], buf[b+6], buf[b+7], buf[b+8] };
                int transformFlags = (int)buf[b+9];
                boolean aligned = (transformFlags & KenderUpdatePayload.ALIGNED) != 0;

                // escaped to NaN/inf or fell miles out of the world → it's lost. don't cache it (a broken
                // pos feeds getEntities a NaN AABB and overflows MC's section longs → server crash); cull it.
                if (!Float.isFinite(pos[0]) || !Float.isFinite(pos[1]) || !Float.isFinite(pos[2])
                        || !Float.isFinite(rot[0]) || !Float.isFinite(rot[1]) || !Float.isFinite(rot[2]) || !Float.isFinite(rot[3])
                        || pos[1] < flight.minBodyY() || pos[1] > flight.maxBodyY()) {
                    if (lost == null) lost = new ArrayList<>();
                    lost.add(id);
                    continue;
                }

                // setTransform is only queued: a snapshot from before it is stale, not a jump back
                var pending = BODIES.pendingPose.get(id);
                boolean teleported = pending != null;
                if (pending != null) {
                    if (pending.isStale(pos, tickCounter)) {
                        pos = pending.pos();
                        rot = pending.rot();
                    } else {
                        BODIES.pendingPose.remove(id);
                    }
                }

                float[] oldPos = BODIES.pos.get(id);
                float[] oldRot = BODIES.rot.get(id);
                if (oldPos != null) {
                    double jx = pos[0] - oldPos[0], jy = pos[1] - oldPos[1], jz = pos[2] - oldPos[2];
                    double jump = Math.sqrt(jx * jx + jy * jy + jz * jz);
                    if (!flight.fastFlight() && jump > KONTRA_EMERGENCY_DELTA_BT) {
                        com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] kontra {} overspeed delta/tick={} - zeroing velocity", id, String.format("%.2f", jump));
                        KoperPhysBridge.setTransform(wh, id, pos[0], pos[1], pos[2], rot[0], rot[1], rot[2], rot[3]);
                        BODIES.lastDelta.put(id, new float[]{0f, 0f, 0f});
                        teleported = true;
                    }
                }

                BODIES.pos.put(id, pos);
                BODIES.rot.put(id, rot);

                KontraEntry kd = KONTRAS.get(id);
                if (kd != null) {
                    boolean wasAligned = kd.aligned;
                    kd.aligned = aligned;
                    if (aligned && !wasAligned) {
                        ServerLevel plvl = handleLevels.get(wh);
                        if (plvl != null) settleRidersOnParked(plvl, id, kd, pos, rot);
                    }
                    ServerLevel logicLevel = handleLevels.get(wh);
                    if (logicLevel != null) {
                        // moved this tick? then its cells just reprojected — not a redstone edit
                        boolean moving = oldPos == null || oldRot == null
                            || Math.abs(pos[0]-oldPos[0]) > 1e-3f || Math.abs(pos[1]-oldPos[1]) > 1e-3f
                            || Math.abs(pos[2]-oldPos[2]) > 1e-3f
                            || Math.abs(rot[0]-oldRot[0]) > 1e-4f || Math.abs(rot[1]-oldRot[1]) > 1e-4f
                            || Math.abs(rot[2]-oldRot[2]) > 1e-4f || Math.abs(rot[3]-oldRot[3]) > 1e-4f;
                        refreshLogicContacts(logicLevel, id, kd, pos, rot, moving);
                    }
                }
                String lk = kd != null ? kd.levelKey() : null;
                if (lk != null) {
                    idsByLevel .computeIfAbsent(lk, k -> new ArrayList<>()).add(id);
                    float[] sent = POSE_SCHEDULE.pulled(id, poseNow, pos, rot, teleported);
                    float networkFlags = aligned ? 1f : 0f;
                    if (!teleported && (transformFlags & KenderUpdatePayload.SLEEPING) != 0)
                        networkFlags += KenderUpdatePayload.SLEEP_MARK;
                    tfsByLevel .computeIfAbsent(lk, k -> new ArrayList<>())
                               .add(new float[]{ sent[0],sent[1],sent[2], sent[3],sent[4],sent[5],sent[6], networkFlags });
                }
                if (!KoperPhysicsEvents.ON_TICK.isEmpty())
                    KoperPhysicsEvents.fireTick(id, pos, rot, new float[]{0f, 0f, 0f});
            }
        }

        if (lost != null) for (long id : lost) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] kontra {} escaped (NaN/out of world) — culling it", id);
            destroyKontraktion(server, id);
        }

        poseLedger(server);

        // ── joint stretch watchdog ──────────────────────────────────────────────────────────────
        // A bearing that stops being enforced lets its two bodies sag apart under gravity, and the
        // next solve that DOES see the joint fires them across the map. That is why re-seating a
        // broken build on a lift repairs it: layoutAssembly rebuilds every child position from the
        // joint anchors instead of trusting the drifted pose. So say something the moment a joint
        // starts stretching — the tick it happens on is the tick that broke the machine.
        for (var stretchJoint : JOINTS.all()) {
            long jointId = stretchJoint.id();
            float error = jointAnchorError(jointId);
            if (!Float.isFinite(error)) continue;
            if (error > JOINT_STRETCH_WARN) {
                if (!stretchJoint.stretched()) {
                    JOINTS.update(jointId, j -> j.withStretched(true));
                    JointSpec spec = stretchJoint.spec();
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
                        "[KoperPhys] joint {} stretched to {} blocks (a={} b={} prismatic={}) — the bearing stopped holding",
                        jointId, String.format("%.3f", error), spec.a(), spec.b(), spec.prismatic());
                }
            } else if (error < JOINT_STRETCH_WARN * 0.5f && stretchJoint.stretched()) {
                JOINTS.update(jointId, j -> j.withStretched(false));
            }
        }

        // half-under-map diag: once per kontra, when it stops moving, log where the lowest block bottom
        // ends up. equal to ground top = physics rests correctly (so any visual sink is a render offset)
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode) {
            for (var e : KONTRAS.entrySet()) {
                long id = e.getKey();
                if (BODIES.settled.has(id)) continue;
                float[] pos = BODIES.pos.get(id);
                float[] vel = getKontraVelocity(id);
                if (pos == null || vel == null) continue;
                if (Math.sqrt(vel[0]*vel[0]+vel[1]*vel[1]+vel[2]*vel[2]) > 0.01) continue; // still moving
                float minOy = Float.MAX_VALUE;
                for (float[] o : e.getValue().blockOffsets.values()) if (o[1] < minOy) minOy = o[1];
                BODIES.settled.put(id, true);
                double bottom = pos[1] + minOy - 0.5;
                // probe the first real-terrain top directly under the lowest block — sink>0 means sunk in
                ServerLevel dlvl = findLevel(server, e.getValue().levelKey());
                int terrTop = Integer.MIN_VALUE;
                if (dlvl != null) {
                    var terrainScan = KhysScope.TERRAIN_SCAN.enter();
                    try {
                        int bx = Math.round(pos[0]), bz = Math.round(pos[2]);
                        for (int y = (int)Math.floor(bottom)+1; y >= (int)Math.floor(bottom)-5; y--) {
                            BlockPos bp = new BlockPos(bx, y, bz);
                            BlockState s = dlvl.getBlockState(bp);
                            if (!s.isAir() && !s.getCollisionShape(dlvl, bp).isEmpty()) { terrTop = y + 1; break; }
                        }
                    } finally { terrainScan.close(); }
                }
                com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KoperPhys][diag] kontra {} ({} blk) bodyY={} blockBottomY={} terrainTopBelow={} sink={}",
                    id, e.getValue().blockCount(), String.format("%.3f", pos[1]), String.format("%.3f", bottom),
                    terrTop == Integer.MIN_VALUE ? "?" : terrTop,
                    terrTop == Integer.MIN_VALUE ? "?" : String.format("%.3f", terrTop - bottom));
            }
        }

        // Loaded bodies use a tight settle threshold; unloaded ones get the relaxed four-second mode.
        // Only send on chunk-state changes because touching activation every tick resets its timer.
        if (tickCounter % 20 == 7) {
            for (var e : KONTRAS.entrySet()) {
                long kontraId = e.getKey();
                KontraEntry data = e.getValue();
                float[] pos = BODIES.pos.get(kontraId);
                if (pos == null) continue;
                ServerLevel lvl = findLevel(server, data.levelKey());
                if (lvl == null) continue;
                // the chunk under it, whatever the height: isLoaded says no above the build limit, and a ship
                // flown that high fell asleep in the air and hung there (owner 2026-11-20)
                boolean loaded = lvl.hasChunkAt(net.minecraft.util.Mth.floor(pos[0]), net.minecraft.util.Mth.floor(pos[2]));
                boolean sleepAllowed = !loaded;
                Boolean prev = BODIES.sleepAllowed.get(kontraId);
                if (prev == null || prev != sleepAllowed) {
                    BODIES.sleepAllowed.put(kontraId, sleepAllowed);
                    KoperPhysBridge.setKontraSleepAllowed(data.worldHandle(), kontraId, sleepAllowed);
                }
            }
        }

        // drain connectivity splits from Rust — spawn new kontraktions for disconnected chunks
        processSplits(server);
        // drain physical collision impacts for vanilla sounds, block reactions, splashes, and explosives
        KhysImpactEffects.processImpacts(server, WORLDS.handles());
        KhysImpactEffects.tickSplashes(server);

        for (var le : idsByLevel.entrySet()) {
            ServerLevel lvl = findLevel(server, le.getKey());
            if (lvl == null || lvl.players().isEmpty()) continue;
            List<Long>    levelIds = le.getValue();
            List<float[]> levelTfs = tfsByLevel.get(le.getKey());
            // per player now: only bodies in its view, and only when they moved (L26, owner 2026-12-07)
            KhysPoseSender.send(lvl, tickCounter, levelIds, levelTfs);
        }

        // ghost sweeper — once a second every client gets told what each kontra should hash to.
        // whatever swallowed a block update (dropped broadcast, split race, BE tick that threw
        // mid-setBlock) the client notices within ~2s and asks for the real list. self-healing beats
        // hunting the next path that forgets to broadcast, we already lost that game twice
        if (tickCounter % 20 == 13 && server != null) broadcastStamps(server);

        // tick block entities with world-pos swap so sounds/progress work at correct location
        for (var ke : KONTRAS.entrySet()) {
            KontraEntry data = ke.getValue();
            long kontraId = ke.getKey();
            float[] pos = BODIES.pos.get(kontraId);
            if (pos == null) continue;
            ServerLevel lvl = findLevel(server, data.levelKey());
            if (lvl == null) continue;

            if (!blocksTickAt(lvl, kontraId, data, pos)) continue;
            KontraGrid grid = data.grid(kontraId);
            KontraGridContext.run(grid, () -> grid.tick(lvl));

            int ticking = data.refreshTickingBlockEntities(grid, lvl);
            if (ticking == 0) continue;
            KontraGridContext.run(grid, () -> {
                for (int i = 0; i < ticking; i++) {
                    BlockEntity be = data.tickingBe(i);
                    BlockPos localPos = data.tickingLocal(i);
                    if (data.blockEntities.get(localPos) != be || be.isRemoved()) continue;
                    BlockState state = data.blocks.get(localPos);
                    if (state == null) continue;

                    @SuppressWarnings("unchecked")
                    BlockEntityTicker<BlockEntity> ticker = (BlockEntityTicker<BlockEntity>) (state == data.tickingState(i)
                        ? data.tickingTicker(i)
                        : state.getTicker(lvl, (BlockEntityType<BlockEntity>) be.getType()));
                    if (ticker == null) continue;

                    BlockPos gridPos = grid.toGrid(localPos);
                    try { ticker.tick(lvl, gridPos, state, be); }
                    catch (Throwable ex) {
                        String errorKey = be.getType() + ":" + ex.getClass().getName();
                        if (BE_TICK_ERRORS.add(errorKey))
                            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] kontra BE tick failed for {} at {}", be.getType(), gridPos, ex);
                    }
                }
            });
        }
    }

    // same rule as a chest in the world: block ticks and BE tickers run only where vanilla would tick
    // blocks. the BEs live at grid addresses far out at z -20M, so ask about where the body really is,
    // and let a big hull count as near when its edge reaches into anybody's simulation distance
    private static boolean blocksTickAt(ServerLevel lvl, long kontraId, KontraEntry data, float[] pos) {
        if (KhysSimulationDistance.frozen(kontraId)) return false;
        if (lvl.shouldTickBlocksAt(BlockPos.containing(pos[0], pos[1], pos[2]))) return true;
        var server = lvl.getServer();
        if (server == null) return true;
        double reach = server.getPlayerList().getSimulationDistance() * 16.0 + data.cachedRadius;
        double reachSq = reach * reach;
        for (var player : lvl.players()) {
            double dx = player.getX() - pos[0], dz = player.getZ() - pos[2];
            if (dx * dx + dz * dz <= reachSq) return true;
        }
        return false;
    }

    // ── break and remove blocks on a grid ───────────────────────────────────────────
    // mining or removing one block of a body. the removal is canonical before any mod callback runs,
    // so a callback that rebuilds blocks or pushes materials sees the body without that cell

    public static boolean breakBlockAt(ServerLevel level, ServerPlayer player, BlockPos worldPos) {
        String key = levelKey(level);
        for (var e : KONTRAS.entrySet()) {
            KontraEntry data = e.getValue();
            if (!data.levelKey().equals(key)) continue;
            float[] pos = BODIES.pos.get(e.getKey());
            float[] rot = BODIES.rot.get(e.getKey());
            if (pos == null || rot == null) continue;
            // worldPos is the clicked block — use it directly for drops/particles
            BlockPos local = data.localAt(worldPos, pos, rot);
            if (local != null && removeKontraBlock(level, player, e.getKey(), data, local, worldPos, pos, rot)) return true;
        }
        return false;
    }

    // client broke block locally. boom, it flies away into the void
    public static boolean breakBlockAtLocal(ServerLevel level, ServerPlayer player, long kontraId, int lx, int ly, int lz) {
        return breakBlockAtLocal(level, player, kontraId, lx, ly, lz,
            net.minecraft.core.Direction.UP.ordinal(), 0f, 0f, 0f);
    }

    public static boolean breakBlockAtLocal(ServerLevel level, ServerPlayer player, long kontraId,
                                            int lx, int ly, int lz, int directionOrdinal,
                                            float hitX, float hitY, float hitZ) {
        KoperPhysicsEvents.GridHit detailedHit = player != null
            ? resolveGridHit(player, new com.koper.koper_lib.network.KenderHitRef(
                kontraId, new BlockPos(lx, ly, lz), directionOrdinal, hitX, hitY, hitZ))
            : null;
        if (player != null && (detailedHit == null || mayNotBreak(level, player, detailedHit.entry(), kontraId, detailedHit.local()))) return false;
        KontraEntry data = detailedHit != null ? detailedHit.entry() : KONTRAS.get(kontraId);
        if (data == null) return false;
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.get(kontraId);
        if (pos == null || rot == null) return false;

        BlockPos local = new BlockPos(lx, ly, lz);
        // derive world pos from the float offset — integer local loses 0.5 precision
        float[] off = data.blockOffsets.get(local);
        float[] w = localToWorld(off != null ? off[0] : lx, off != null ? off[1] : ly, off != null ? off[2] : lz, pos, rot);
        BlockPos worldPos = new BlockPos((int)Math.floor(w[0]), (int)Math.floor(w[1]), (int)Math.floor(w[2]));
        if (detailedHit != null && KoperPhysicsEvents.fireDetailedGridAttack(player, detailedHit)) return true;
        return removeKontraBlock(level, player, kontraId, data, local, worldPos, pos, rot);
    }

    // spectators, and adventure mode without a tool that may break this block
    private static boolean mayNotBreak(ServerLevel level, ServerPlayer player, KontraEntry data, long kontraId, BlockPos local) {
        if (player == null) return false;
        if (player.isSpectator()) return true;
        KontraGrid grid = data.grid(kontraId);
        return KontraGridContext.call(grid,
            () -> player.blockActionRestricted(level, grid.toGrid(local), player.gameMode.getGameModeForPlayer()));
    }

    // shared removal: drop loot (unless creative), strip from maps, tell Rust, break fx, then destroy-or-respawn
    private static boolean removeKontraBlock(ServerLevel level, ServerPlayer player, long kontraId, KontraEntry data,
                                             BlockPos local, BlockPos worldPos, float[] pos, float[] rot) {
        BlockState state = data.blocks.get(local);
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg] break kontra={} local={} worldPos={} hit={}",
                kontraId, local, worldPos, state != null ? state.getBlock() : "MISS");
        if (state == null || mayNotBreak(level, player, data, kontraId, local)) return false;
        // an addon may protect its block (bearing under load etc). true = the hit "landed" but nothing breaks
        if (player != null && KoperPhysicsEvents.fireGridAttack(player, kontraId, local, state)) return true;
        KontraGrid dropGrid = data.grid(kontraId);
        BlockPos gridPos = dropGrid.toGrid(local);
        net.minecraft.world.item.ItemStack liveTool = player == null
            ? net.minecraft.world.item.ItemStack.EMPTY : player.getMainHandItem();
        if (player != null && !player.isCreative()
                && !KontraGridContext.call(dropGrid,
                    () -> liveTool.canDestroyBlock(state, level, gridPos, player)))
            return false;
        net.minecraft.world.item.ItemStack minedWith = liveTool.copy();
        boolean drops = player != null && !player.isCreative() && player.hasCorrectToolForDrops(state);
        BlockEntity minedBlockEntity = data.blockEntities.get(local);
        // mark this world cell so the vanilla STOP_DESTROY can't double-break it (see ServerBreakMixin)
        RECENT_KONTRA_BREAKS.entrySet().removeIf(en -> tickCounter - en.getValue() > 20);
        RECENT_KONTRA_BREAKS.put(worldPos.asLong(), tickCounter);
        data.blocks.remove(local);
        KoperRec.log("grid-break", () -> "body=" + kontraId + " local=" + local.toShortString()
            + " world=" + worldPos.toShortString() + " block=" + state + " drops=" + drops);
        data.assembledFrom.remove(local);
        data.localData.remove(local);
        removeLogicalCell(kontraId, data, local);
        // Match the canonical removal before mod callbacks can rebuild blocks or push materials.
        // Loot callbacks still need the removed cell's exact physical transform.
        float[] minedOff = data.blockOffsets.get(local);
        data.invalidateSolidCells();
        data.invalidateLogicCells();
        if (minedOff != null)
            KoperPhysBridge.removeBlockAtExactOffset(data.worldHandle(), kontraId,
                minedOff[0], minedOff[1], minedOff[2]);
        BlockEntity removedBe = data.blockEntities.remove(local);
        if (removedBe != null) {
            // chest contents spill lives in preRemoveSideEffects — we never called it, so mined chests
            // kept their loot. run it IN grid ctx so the spilled items remap onto the kontra, not the anchor.
            KontraGridContext.run(dropGrid, () ->
                removedBe.preRemoveSideEffects(dropGrid.toGrid(local), state));
            removedBe.setRemoved();
        }
        if (player != null && !player.isCreative()) {
            KontraGridContext.run(dropGrid, () ->
                liveTool.mineBlock(level, state, gridPos, player));
            if (drops) KontraGridContext.run(dropGrid, () ->
                state.getBlock().playerDestroy(level, player, gridPos, state,
                    minedBlockEntity, minedWith));
        }
        // A callback may have installed a replacement at the same logical cell.
        if (!data.blocks.containsKey(local)) { data.lastRemovedOffset = minedOff; data.blockOffsets.remove(local); }
        data.invalidateSolidCells();
        data.invalidateLogicCells();
        KoperPhysicsEvents.fireBlockBreak(kontraId, local, state);
        // levelEvent 2001 = break particles + sound on the client
        level.levelEvent(2001, worldPos, Block.getId(state));
        // doors / beds / tall plants are 2 blocks — break the partner half too (vanilla does), else it floats
        BlockPos partnerGone = null;
        BlockState partnerWas = null;
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
            DoubleBlockHalf half = state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF);
            BlockPos partner = half == DoubleBlockHalf.LOWER ? local.above() : local.below();
            BlockState ps = data.blocks.get(partner);
            if (ps != null && ps.getBlock() == state.getBlock()) {
                partnerGone = partner;
                partnerWas = ps;
                data.blocks.remove(partner);
                data.assembledFrom.remove(partner);
                data.localData.remove(partner);
                removeLogicalCell(kontraId, data, partner);
                BlockEntity partnerBe = data.blockEntities.remove(partner);
                if (partnerBe != null) partnerBe.setRemoved();
                float[] partnerOff = data.blockOffsets.remove(partner);
                data.invalidateSolidCells();
                data.invalidateLogicCells();
                if (partnerOff != null)
                    KoperPhysBridge.removeBlockAtExactOffset(data.worldHandle(), kontraId,
                        partnerOff[0], partnerOff[1], partnerOff[2]);
                KoperPhysicsEvents.fireBlockBreak(kontraId, partner, ps);
            }
        }
        if (data.blocks.isEmpty()) destroyKontraktion(level.getServer(), kontraId);
        else {
            data.grid(kontraId).finishBlockChange(level, local, state, Blocks.AIR.defaultBlockState(),
                Block.UPDATE_ALL, Block.UPDATE_LIMIT);
            gridBlockChanged(level, kontraId, data, local, state, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            // the partner half left the maps above without a word to anybody: clients kept drawing it
            // until the stamp check noticed and asked for the whole body again, a second or more later
            if (partnerGone != null)
                gridBlockChanged(level, kontraId, data, partnerGone, partnerWas, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            if (!data.isGiant() || KhysWeightBook.get(state).aero()) pushAero(kontraId, data);
        }
        return true;
    }

    // rebuild + broadcast KenderSpawnPayload (client clears old state + respawns)
    private static void respawnWithNewBlocks(MinecraftServer server, long kontraId, KontraEntry data, float[] pos, float[] rot) {
        var ra = data.renderArrays();
        data.rebuildRenderData(ra.offsets(), ra.states());
        ServerLevel lvl = findLevel(server, data.levelKey());
        var payload = new KenderSpawnPayload(kontraId, pos, rot, ra.stateIds(), ra.offsets(), ra.locals(),
            lvl != null ? blockEntityTags(data, lvl) : new net.minecraft.nbt.CompoundTag[ra.stateIds().length]);
        if (lvl != null) KhysicsNetworking.broadcastSpawn(lvl, payload);
        else KhysicsNetworking.broadcastSpawn(server, payload);
    }

    // ── logical grid: lookups inside the grid region ────────────────────────────────
    // blocks of every body live at fixed cells in a reserved region (the grid). vanilla code running for
    // a body block reads its neighbours there; these answer which body and block own a grid cell

    public static BlockState getLogicalBlockStateAt(ServerLevel level, BlockPos gridPos) {
        var index = CELLS.read(levelKey(level));
        GridCell cell = index != null ? index.logical(gridPos.asLong()) : null;
        if (cell == null) return null;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        return data != null ? data.blocks.get(cell.local()) : null;
    }

    public static BlockEntity getLogicalBlockEntityAt(ServerLevel level, BlockPos gridPos) {
        var index = CELLS.read(levelKey(level));
        GridCell cell = index != null ? index.logical(gridPos.asLong()) : null;
        if (cell == null) return null;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        return data != null ? data.blockEntities.get(cell.local()) : null;
    }

    // THIS cell and nothing else. gridAtLogical below also answers for the six neighbours, which
    // is what some Create probes want — but anything deciding "is this block part of a kontra"
    // must not use it, or a plain world block touching a kontraption gets routed into the grid:
    // the server quietly files the change in the kontra and the client never hears about it,
    // which is the ghost block you get from mining next to a machine
    private static final net.minecraft.core.Direction[] DIRECTIONS = net.minecraft.core.Direction.values();

    public static KontraGrid gridAtLogicalExact(ServerLevel level, BlockPos gridPos) {
        var index = CELLS.read(levelKey(level));
        GridCell cell = index != null ? index.logical(gridPos.asLong()) : null;
        if (cell == null) return null;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        return data != null ? data.grid(cell.kontraId()) : null;
    }

    public static KontraGrid gridAtLogical(ServerLevel level, BlockPos gridPos) {
        var index = CELLS.read(levelKey(level));
        // every world setBlock and shape update lands here: bail before seven map lookups
        if (index == null || !index.mayHaveLogicalNear(gridPos.getZ())) return null;
        long packed = gridPos.asLong();
        GridCell cell = index.logical(packed);
        if (cell == null) {
            for (var direction : DIRECTIONS) {
                cell = index.logical(BlockPos.offset(packed, direction));
                if (cell != null) break;
            }
        }
        if (cell == null) return null;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        return data != null ? data.grid(cell.kontraId()) : null;
    }

    public static BlockPos logicalToWorld(ServerLevel level, BlockPos gridPos) {
        var index = CELLS.read(levelKey(level));
        GridCell cell = index != null ? index.logical(gridPos.asLong()) : null;
        if (cell == null) return null;
        KontraEntry data = KONTRAS.get(cell.kontraId());
        return data != null ? gridToWorld(cell.kontraId(), data, cell.local()) : null;
    }

    // ── physical projection: block entities and redstone at world cells ─────────────
    // the world-side counterpart: which body block covers a world cell now, its block entity, and the
    // redstone signal it gives to real world blocks next to it

    public static BlockEntity getBlockEntityAt(ServerLevel level, BlockPos worldPos) {
        var index = CELLS.read(levelKey(level));
        long packed=worldPos.asLong();
        if (index == null) return null;
        BlockEntity best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int i = 0, n = index.ownerCount(packed); i < n; i++) {
            long id=index.owner(packed, i);
            GridCell cell=physicalCell(id,packed);
            KontraEntry data=cell != null ? KONTRAS.get(id) : null;
            BlockEntity be=data != null ? data.blockEntities.get(cell.local()) : null;
            if (be == null) continue;
            double distance=physicalDistanceSquared(cell,worldPos.getX()+0.5,worldPos.getY()+0.5,worldPos.getZ()+0.5);
            if (distance < bestDistance) { bestDistance=distance; best=be; }
        }
        return best;
    }

    public static Integer physicalSignal(ServerLevel level, BlockPos worldPos,
                                         net.minecraft.core.Direction worldDirection, boolean direct) {
        var index = CELLS.read(levelKey(level));
        long packed=worldPos.asLong();
        if (index == null || !index.hasPhysical(packed)) return null;
        int strongest = 0;
        boolean found = false;
        for (int i = 0, n = index.ownerCount(packed); i < n; i++) {
            GridCell cell=physicalCell(index.owner(packed, i),packed);
            if (cell == null) continue;
            KontraEntry data = KONTRAS.get(cell.kontraId());
            if (data == null) continue;
            BlockState state = data.blocks.get(cell.local());
            if (state == null) continue;
            found = true;
            KontraGrid grid = data.grid(cell.kontraId());
            BlockPos gridPos = grid.toGrid(cell.local());
            net.minecraft.core.Direction localDirection = worldDirectionToGrid(cell.kontraId(), worldDirection);
            int signal = KontraGridContext.call(grid, () -> direct
                ? state.getDirectSignal(level, gridPos, localDirection)
                : state.getSignal(level, gridPos, localDirection));
            strongest = Math.max(strongest, signal);
            if (strongest >= 15) break;
        }
        return found ? strongest : null;
    }

    /** True when a body has a cell at this world position or one step from it, diagonals too. */
    public static boolean anyPhysicalAround(ServerLevel level, BlockPos pos) {
        if (KONTRAS.isEmpty()) return false;
        var index = CELLS.read(levelKey(level));
        if (index == null || !index.hasAnyPhysical()) return false;
        long origin = pos.asLong();
        for (int dx = -1; dx <= 1; dx++)
            for (int dy = -1; dy <= 1; dy++)
                for (int dz = -1; dz <= 1; dz++)
                    if (index.ownerCount(BlockPos.offset(origin, dx, dy, dz)) > 0) return true;
        return false;
    }

    public static int physicalSignalAt(ServerLevel level, BlockPos worldPos, boolean direct) {
        int strongest = 0;
        for (var direction : net.minecraft.core.Direction.values()) {
            Integer signal = physicalSignal(level, worldPos, direction, direct);
            if (signal != null) strongest = Math.max(strongest, signal);
            if (strongest >= 15) return 15;
        }
        return strongest;
    }

    public static void staticBlockChanged(ServerLevel level, BlockPos worldPos, BlockState newState) {
        if (KontraGridContext.active() != null) return;
        var index = CELLS.read(levelKey(level));
        if (index == null || !index.hasAnyPhysical()) return;
        Set<GridCell> touched = null;
        long origin = worldPos.asLong();
        // A rotated local neighbour can land diagonally across world cells.
        // Block changes are rare enough that 27 primitive lookups beat missing the disconnect.
        // (packed longs, and no set until something is actually there: this runs on every world write)
        for (int dx = -1; dx <= 1; dx++)
            for (int dy = -1; dy <= 1; dy++)
                for (int dz = -1; dz <= 1; dz++) {
                    long packed = BlockPos.offset(origin, dx, dy, dz);
                    for (int i = 0, n = index.ownerCount(packed); i < n; i++) {
                        GridCell cell=physicalCell(index.owner(packed, i),packed);
                        if (cell == null) continue;
                        if (touched == null) touched = new HashSet<>();
                        touched.add(cell);
                    }
                }
        if (touched == null) return;
        for (GridCell cell : touched) {
            KontraEntry data = KONTRAS.get(cell.kontraId());
            if (data == null) continue;
            BlockState state = data.blocks.get(cell.local());
            if (state == null) continue;
            KontraGrid grid = data.grid(cell.kontraId());
            grid.invalidateExternalCache();
            KontraGridContext.run(grid, () -> state.handleNeighborChanged(level,
                grid.toGrid(cell.local()), newState.getBlock(), null, false));
        }
    }

    // ── grid events and grid/world points for mods ──────────────────────────────────
    // notifications when a grid block entity or entity spawn happens, and the conversions addons need
    // to place things at a grid point in the world

    public static void gridBlockEntityChanged(ServerLevel level, KontraGrid grid, BlockPos gridPos) {
        BlockPos local = grid.toLocal(gridPos);
        KontraEntry data = grid.entry();
        BlockState sourceState = data.blocks.get(local);
        if (sourceState == null) return;
        for (var owner : data.logicOwners().long2ObjectEntrySet()) {
            if (!local.equals(owner.getValue())) continue;
            notifyRealComparators(level, BlockPos.of(owner.getLongKey()), sourceState.getBlock());
        }
    }

    public static void gridEntitySpawn(KontraGrid grid, Entity entity) {
        // setPos on these snaps to a world block position; they are pinned to the body instead
        if (entity instanceof net.minecraft.world.entity.decoration.BlockAttachedEntity hung) {
            KontraHanging.attach(grid, hung);
            return;
        }
        float[] local = grid.offsetForGridPoint(entity.getX(), entity.getY(), entity.getZ());
        if (local == null) return;
        long id = grid.kontraId();
        float[] pos = BODIES.pos.get(id), rot = BODIES.rot.get(id);
        if (pos == null || rot == null) return;

        float[] world = localToWorld(local[0], local[1], local[2], pos, rot);
        Vec3 movement = entity.getDeltaMovement();
        float[] spunMovement = localToWorld((float)movement.x, (float)movement.y, (float)movement.z,
            new float[]{0f, 0f, 0f}, rot);
        float carryX=0f, carryY=0f, carryZ=0f;
        float[] linear = BODIES.lastDelta.get(id);
        if (linear != null) { carryX+=linear[0]; carryY+=linear[1]; carryZ+=linear[2]; }
        float[] previousRot = BODIES.lastPreviousRot.get(id);
        if (previousRot != null) {
            float[] nowOff = localToWorld(local[0], local[1], local[2], new float[]{0f,0f,0f}, rot);
            float[] oldOff = localToWorld(local[0], local[1], local[2], new float[]{0f,0f,0f}, previousRot);
            carryX += nowOff[0]-oldOff[0];
            carryY += nowOff[1]-oldOff[1];
            carryZ += nowOff[2]-oldOff[2];
        }

        Vec3 look = entity.getLookAngle();
        float[] worldLook = localToWorld((float)look.x, (float)look.y, (float)look.z,
            new float[]{0f,0f,0f}, rot);
        var view = new Vec3(worldLook[0], worldLook[1], worldLook[2]).rotation();
        entity.setPos(world[0], world[1], world[2]);
        entity.setDeltaMovement(spunMovement[0]+carryX, spunMovement[1]+carryY, spunMovement[2]+carryZ);
        entity.setXRot(view.x);
        entity.setYRot(view.y);
        if (entity instanceof net.minecraft.world.entity.LivingEntity living) {
            living.setYBodyRot(view.y);
            living.setYHeadRot(view.y);
        }
    }

    public static float[] gridPointToWorld(KontraGrid grid, double x, double y, double z) {
        float[] local = grid.offsetForGridPoint(x, y, z);
        float[] pos = BODIES.pos.get(grid.kontraId()), rot = BODIES.rot.get(grid.kontraId());
        return local != null && pos != null && rot != null
            ? localToWorld(local[0], local[1], local[2], pos, rot) : null;
    }

    public static float[] boundGridPointToWorld(KontraGrid grid, double x, double y, double z) {
        float[] local = grid.offsetForBoundGridPoint(x, y, z);
        float[] pos = BODIES.pos.get(grid.kontraId()), rot = BODIES.rot.get(grid.kontraId());
        return pos != null && rot != null
            ? localToWorld(local[0], local[1], local[2], pos, rot) : null;
    }

    public static float[] worldPointToBoundGrid(KontraGrid grid, double x, double y, double z) {
        Vec3 point = worldPointToBoundGridExact(grid, x, y, z);
        return point == null ? null : new float[]{(float)point.x, (float)point.y, (float)point.z};
    }

    public static Vec3 worldPointToBoundGridExact(KontraGrid grid, double x, double y, double z) {
        float[] pos = BODIES.pos.get(grid.kontraId()), rot = BODIES.rot.get(grid.kontraId());
        if (pos == null || rot == null) return null;
        var local = new org.joml.Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize()
            .transformInverse(new org.joml.Vector3d(x - pos[0], y - pos[1], z - pos[2]));
        // The reserved grid is around 20M: floats lose whole local cells when its anchor is added.
        return new Vec3(grid.anchor().getX() + 0.5 + local.x,
            grid.anchor().getY() + 0.5 + local.y, grid.anchor().getZ() + 0.5 + local.z);
    }

    public static float[] gridVectorToWorld(KontraGrid grid, double x, double y, double z) {
        float[] rot = BODIES.rot.get(grid.kontraId());
        return rot != null ? localToWorld((float)x, (float)y, (float)z,
            new float[]{0f,0f,0f}, rot) : null;
    }

    private static void notifyRealComparators(ServerLevel level, BlockPos sourcePos, Block sourceBlock) {
        for (var direction : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            BlockPos neighbourPos = sourcePos.relative(direction);
            BlockState neighbour = realBlockState(level, neighbourPos);
            if (neighbour.is(Blocks.COMPARATOR)) {
                withRealWorld(() -> level.neighborChanged(neighbour, neighbourPos, sourceBlock, null, false));
                continue;
            }
            if (!withRealWorld(() -> neighbour.isRedstoneConductor(level, neighbourPos))) continue;
            BlockPos behindPos = neighbourPos.relative(direction);
            BlockState behind = realBlockState(level, behindPos);
            if (behind.is(Blocks.COMPARATOR))
                withRealWorld(() -> level.neighborChanged(behind, behindPos, sourceBlock, null, false));
        }
    }

    // ── grid use: right click on a moving block ─────────────────────────────────────
    // a click lands on a body block in the world; it has to run as a click on the grid cell, with the
    // grid as context, exactly once even when client and server disagree about the hit

    public record GridUse(KontraGrid grid, net.minecraft.world.phys.BlockHitResult hit) {}

    // one physical right-click can reach the server twice: our precise KenderUsePayload AND a vanilla
    // use packet that slipped past the client suppression. both toggle the block → door opens then shuts.
    // whoever grabs the (player, tick, cell) slot first runs it, the other bails.
    private static final java.util.Map<java.util.UUID, long[]> GRID_USE_CLAIM = new java.util.concurrent.ConcurrentHashMap<>();

    public static boolean claimGridUse(ServerPlayer player, BlockPos gridPos) {
        long tick = player.level().getGameTime();
        long cell = gridPos.asLong();
        long[] slot = GRID_USE_CLAIM.get(player.getUUID());
        if (slot != null && slot[0] == tick && slot[1] == cell) return false;
        if (slot == null) GRID_USE_CLAIM.put(player.getUUID(), new long[]{tick, cell});
        else { slot[0] = tick; slot[1] = cell; }
        return true;
    }

    // the hit has to sit on what you can aim at. used to be a flat +-0.5 cell, which silently threw
    // away every click on a part drawn outside its own cell (a bearing's turning half)
    private static boolean koperHitOnShape(BlockState state, net.minecraft.nbt.CompoundTag localData,
                                           com.koper.koper_lib.network.KenderHitRef ref) {
        float x = ref.hitX(), y = ref.hitY(), z = ref.hitZ();
        if (Math.abs(x) <= 0.501f && Math.abs(y) <= 0.501f && Math.abs(z) <= 0.501f) return true;
        var shape = com.koper.koper_lib.physics.shape.KhysShapeCache.voxel(state, localData);
        if (shape == null || shape.isEmpty()) return false;
        // shape boxes are 0..1 cell space, the hit is centre-relative
        return shape.bounds().inflate(0.01).contains(x + 0.5, y + 0.5, z + 0.5);
    }

    public static KoperPhysicsEvents.GridHit resolveGridHit(
            ServerPlayer player, com.koper.koper_lib.network.KenderHitRef ref) {
        if (player == null || ref == null || !ref.hasFiniteBlockPoint()
                || !(player.level() instanceof ServerLevel level)) return null;
        KontraEntry data = KONTRAS.get(ref.kontraId());
        if (data == null || !data.levelKey().equals(levelKey(level))) return null;
        BlockState state = data.blocks.get(ref.localPos());
        float[] off = data.blockOffsets.get(ref.localPos());
        float[] bodyPos = BODIES.pos.get(ref.kontraId());
        float[] bodyRot = BODIES.rot.get(ref.kontraId());
        if (state == null || off == null || bodyPos == null || bodyRot == null) return null;
        if (!koperHitOnShape(state, data.localData.get(ref.localPos()), ref)) return null;

        float[] center = localToWorld(off[0], off[1], off[2], bodyPos, bodyRot);
        BlockPos projected = BlockPos.containing(center[0], center[1], center[2]);
        double reach=player.blockInteractionRange()+1.0;
        Vec3 eye=com.koper.koper_lib.network.KontraMotionServer.interactionEye(player);
        if (new net.minecraft.world.phys.AABB(projected).distanceToSqr(eye)>reach*reach
                || !level.mayInteract(player, projected)
                || level.getServer().isUnderSpawnProtection(level, projected, player)) return null;

        var directions = net.minecraft.core.Direction.values();
        var localFace = directions[Math.floorMod(ref.localDirection(), directions.length)];
        float[] worldNormal = localToWorld(localFace.getStepX(), localFace.getStepY(), localFace.getStepZ(),
            new float[]{0f, 0f, 0f}, bodyRot);
        var worldFace = net.minecraft.core.Direction.getApproximateNearest(
            worldNormal[0], worldNormal[1], worldNormal[2]);
        float[] worldPoint = localToWorld(
            off[0] + ref.hitX(), off[1] + ref.hitY(), off[2] + ref.hitZ(), bodyPos, bodyRot);
        KontraGrid grid = data.grid(ref.kontraId());
        return new KoperPhysicsEvents.GridHit(ref.kontraId(), ref.localPos(), state,
            data.blockEntities.get(ref.localPos()), localFace,
            ref.hitX(), ref.hitY(), ref.hitZ(), grid, data,
            new Vec3(worldPoint[0], worldPoint[1], worldPoint[2]), worldFace,
            new Vec3(bodyPos[0], bodyPos[1], bodyPos[2]),
            bodyRot[0], bodyRot[1], bodyRot[2], bodyRot[3], level.dimension());
    }

    public static void useGridBlock(ServerPlayer player, com.koper.koper_lib.network.KenderHitRef ref) {
        KoperPhysicsEvents.GridHit resolved = resolveGridHit(player, ref);
        KoperRec.log("grid-use", () -> player.getScoreboardName() + " hit=" + ref
            + " held=" + player.getMainHandItem() + " resolved=" + (resolved == null ? "no" : resolved.state()));
        if (resolved == null) return;
        useGridBlock(player, resolved);
    }

    public static void useGridBlock(ServerPlayer player, long kontraId, BlockPos local, int directionOrdinal,
                                    float hitX, float hitY, float hitZ) {
        useGridBlock(player, new com.koper.koper_lib.network.KenderHitRef(
            kontraId, local, directionOrdinal, hitX, hitY, hitZ));
    }

    private static void useGridBlock(ServerPlayer player, KoperPhysicsEvents.GridHit detailedHit) {
        KontraEntry data = detailedHit.entry();
        KontraGrid grid = detailedHit.grid();
        BlockPos local = detailedHit.local();
        ServerLevel level = (ServerLevel) player.level();
        player.resetLastActionTime();
        BlockPos gridPos = grid.toGrid(local);
        if (!claimGridUse(player, gridPos)) return;
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg] useGridBlock kontra={} local={} gridPos={} held={}",
                detailedHit.kontraId(), local, gridPos, player.getMainHandItem().getItem());
        var direction = detailedHit.face();
        float hitX = detailedHit.hitX(), hitY = detailedHit.hitY(), hitZ = detailedHit.hitZ();
        // addons get first dibs on the click — seats, connectors, gear GUIs eat it here
        // a spectator only gets what vanilla gives them below: a look into containers
        if (!player.isSpectator() && (KoperPhysicsEvents.fireDetailedGridUse(player, detailedHit)
                || KoperPhysicsEvents.fireGridUse(player, detailedHit.kontraId(), local, detailedHit.state()))) {
            player.swing(net.minecraft.world.InteractionHand.MAIN_HAND, player.getMainHandItem().getInteractAnimation(), true);
            return;
        }
        var hit = new net.minecraft.world.phys.BlockHitResult(new net.minecraft.world.phys.Vec3(
            gridPos.getX() + 0.5 + hitX, gridPos.getY() + 0.5 + hitY, gridPos.getZ() + 0.5 + hitZ),
            direction, gridPos, false);
        for (var hand : net.minecraft.world.InteractionHand.values()) {
            var stack = player.getItemInHand(hand);
            if (!stack.isItemEnabled(level.enabledFeatures())) return;
            var result = gridPlacementTransaction(player, grid, stack, () ->
                KontraGridContext.call(grid, () -> {
                    var placement = KhysScope.GRID_PLACEMENT.enter();
                    try { return player.gameMode.useItemOn(player, player.level(), stack, hand, hit); }
                    finally { placement.close(); }
                }));
            if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
                com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg] useItemOn result={} hand={} dir={} placeCell(local)={}",
                    result, hand, direction, grid.toLocal(gridPos.relative(direction)));
            if (result instanceof net.minecraft.world.InteractionResult.Success success) {
                if (success.swingSource() != net.minecraft.world.InteractionResult.SwingSource.NONE)
                    player.swing(hand, player.getItemInHand(hand).getInteractAnimation(), true);
                return;
            }
            if (result instanceof net.minecraft.world.InteractionResult.Fail) return;
            if (stack.isEmpty()) continue;
            result = wiadroNaPokladzie(player, grid, hand, stack, gridPos, direction);
            if (result instanceof net.minecraft.world.InteractionResult.Success) {
                player.swing(hand, player.getItemInHand(hand).getInteractAnimation(), true);
                return;
            }
            // everything else that reaches useItem is still aimed at the kontra, so it runs in the
            // kontra's world. outside the context a placement item writes into the real world.
            result = gridPlacementTransaction(player, grid, stack, () ->
                KontraGridContext.call(grid, () -> {
                    var placement = KhysScope.GRID_PLACEMENT.enter();
                    try { return player.gameMode.useItem(player, player.level(), stack, hand); }
                    finally { placement.close(); }
                }));
            if (result instanceof net.minecraft.world.InteractionResult.Success success) {
                if (success.swingSource() != net.minecraft.world.InteractionResult.SwingSource.NONE)
                    player.swing(hand, player.getItemInHand(hand).getInteractAnimation(), true);
                return;
            }
            if (result instanceof net.minecraft.world.InteractionResult.Fail) return;
        }
    }

    // BucketItem.use finds its cell by raycasting the WORLD. on a kontra that ray sees nothing —
    // the blocks are 20M away in grid space — so the water went wherever the crosshair happened to
    // land in the real world. that is the static puddle at the click that never moved with the ship.
    // we already know the exact cell from the physics hit, so pour it ourselves and skip the ray.
    private static net.minecraft.world.InteractionResult wiadroNaPokladzie(
            ServerPlayer player, KontraGrid grid, net.minecraft.world.InteractionHand hand,
            net.minecraft.world.item.ItemStack stack, BlockPos gridPos, net.minecraft.core.Direction face) {
        if (!(stack.getItem() instanceof net.minecraft.world.item.BucketItem bucket))
            return net.minecraft.world.InteractionResult.PASS;
        ServerLevel level = (ServerLevel) player.level();
        var hit = new net.minecraft.world.phys.BlockHitResult(
            net.minecraft.world.phys.Vec3.atCenterOf(gridPos), face, gridPos, false);

        if (bucket.getContent() == net.minecraft.world.level.material.Fluids.EMPTY) {
            BlockState state = grid.getBlockState(level, gridPos);
            if (!(state.getBlock() instanceof net.minecraft.world.level.block.BucketPickup pickup))
                return net.minecraft.world.InteractionResult.PASS;
            var filled = KontraGridContext.call(grid, () -> {
                var placement = KhysScope.GRID_PLACEMENT.enter();
                try { return pickup.pickupBlock(player, level, gridPos, state); }
                finally { placement.close(); }
            });
            if (filled.isEmpty()) return net.minecraft.world.InteractionResult.PASS;
            player.awardStat(net.minecraft.stats.Stats.ITEM_USED.get(stack.getItem()));
            pickup.getPickupSound().ifPresent(sound -> KontraGridContext.run(grid, () ->
                level.playSound(null, gridPos, sound, net.minecraft.sounds.SoundSource.BLOCKS, 1f, 1f)));
            player.setItemInHand(hand, net.minecraft.world.item.ItemUtils.createFilledResult(stack, player, filled));
            return net.minecraft.world.InteractionResult.SUCCESS;
        }

        // same choice vanilla makes: the clicked cell if that block holds fluid itself (waterloggable),
        // otherwise the one in front of the face we hit
        BlockState at = grid.getBlockState(level, gridPos);
        BlockPos target = at.getBlock() instanceof net.minecraft.world.level.block.LiquidBlockContainer
            ? gridPos : gridPos.relative(face);
        boolean poured = Boolean.TRUE.equals(KontraGridContext.call(grid, () -> {
            var placement = KhysScope.GRID_PLACEMENT.enter();
            try { return bucket.emptyContents(player, level, target, hit); }
            finally { placement.close(); }
        }));
        // grid said no — cell doesn't touch the hull, or the kontra owns that block. keep the bucket
        if (!poured) return net.minecraft.world.InteractionResult.PASS;
        // a fish bucket lets its fish out at this position: the grid cell is twenty million blocks off in
        // grid storage, where the fish was lost (owner: a fish bucket on a body gives no fish). the world
        // cell where the body holds that water now
        BlockPos released = grid.toWorldPos(target);
        bucket.checkExtraContent(player, level, stack, released != null ? released : target);
        player.awardStat(net.minecraft.stats.Stats.ITEM_USED.get(stack.getItem()));
        player.setItemInHand(hand, net.minecraft.world.item.BucketItem.getEmptySuccessItem(stack, player));
        return net.minecraft.world.InteractionResult.SUCCESS;
    }

    public static net.minecraft.world.InteractionResult gridPlacementTransaction(
            ServerPlayer player, KontraGrid grid, net.minecraft.world.item.ItemStack stack,
            java.util.function.Supplier<net.minecraft.world.InteractionResult> action) {
        int beforeCount = stack.getCount();
        boolean placingBlock = stack.getItem() instanceof net.minecraft.world.item.BlockItem;
        int beforeSize = grid.entry().blocks.size();
        long beforeStamp = grid.entry().blockStampSum();
        net.minecraft.world.InteractionResult result = action.get();
        if (placingBlock
                && stack.getCount() < beforeCount
                && beforeSize == grid.entry().blocks.size()
                && beforeStamp == grid.entry().blockStampSum()) {
            stack.grow(beforeCount - stack.getCount());
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] refunded a rejected grid placement for {}", player.getScoreboardName());
        }
        if (placingBlock) player.containerMenu.sendAllDataToRemote();
        return result;
    }

    public static GridUse gridUseAt(ServerLevel level, net.minecraft.world.phys.BlockHitResult physicalHit) {
        long cell = physicalHit.getBlockPos().asLong();
        var physicalIndex = CELLS.read(levelKey(level));
        var hitPoint = physicalHit.getLocation();
        GridCell indexed = physicalIndex != null ? nearestPhysicalCell(physicalIndex, cell,
            hitPoint.x, hitPoint.y, hitPoint.z) : null;
        if (indexed == null) return null;
        KontraEntry data = KONTRAS.get(indexed.kontraId());
        if (data != null) {
            BlockPos local = indexed.local();
            float[] bodyPos = BODIES.pos.get(indexed.kontraId()), rot = BODIES.rot.get(indexed.kontraId());
            float[] off = data.blockOffsets.get(local);
            if (bodyPos == null || rot == null || off == null) return null;
            var p = physicalHit.getLocation();
            float[] localPoint = worldToLocalPoint((float)p.x, (float)p.y, (float)p.z, bodyPos, rot);
            KontraGrid grid = data.grid(indexed.kontraId());
            var anchor = grid.anchor();
            net.minecraft.world.phys.Vec3 gridPoint = new net.minecraft.world.phys.Vec3(
                anchor.getX() + local.getX() + 0.5 + localPoint[0] - off[0],
                anchor.getY() + local.getY() + 0.5 + localPoint[1] - off[1],
                anchor.getZ() + local.getZ() + 0.5 + localPoint[2] - off[2]);
            var d = physicalHit.getDirection();
            float[] localNormal = worldVectorToLocal(d.getStepX(), d.getStepY(), d.getStepZ(), rot);
            var localDirection = net.minecraft.core.Direction.getApproximateNearest(
                localNormal[0], localNormal[1], localNormal[2]);
            return new GridUse(grid, new net.minecraft.world.phys.BlockHitResult(gridPoint, localDirection,
                grid.toGrid(local), physicalHit.isInside(), physicalHit.isWorldBorderHit()));
        }
        return null;
    }

    // ── block entity data for clients ───────────────────────────────────────────────
    // what of a grid block entity goes to clients, and local per-block data changes

    // tried merging getUpdateTag() in here on a hunch — create tanks came back rendering as one giant
    // stretched box, so it's the plain save again. the multiblock problem was never the tag.
    public static net.minecraft.nbt.CompoundTag beSyncTag(BlockEntity be, ServerLevel level) {
        return be.saveWithFullMetadata(level.registryAccess());
    }

    public static net.minecraft.nbt.CompoundTag[] blockEntityTags(KontraEntry data, ServerLevel level) {
        var tags = new net.minecraft.nbt.CompoundTag[data.blocks.size()];
        int i = 0;
        for (BlockPos local : data.blocks.keySet()) {
            BlockEntity be = data.blockEntities.get(local);
            if (be != null) {
                try { tags[i] = beSyncTag(be, level); }
                catch (Throwable ex) {
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] couldn't sync BE {} on kontra: {}", be.getType(), ex.getMessage());
                }
            }
            tags[i] = com.koper.koper_lib.api.local.KoperLocalData.pack(tags[i], data.localData.get(local));
            i++;
        }
        return tags;
    }

    private static final int LOCAL_DELTA_CELLS = 16;

    /**
     * Cells of a body that stay in it, drawn and weighed, but that nothing collides with: not the world, not
     * other bodies, not players. The flag lives in the cell's local data, so it is saved and sent to clients;
     * a mod that rewrites that local data has to set it again.
     */
    public static void setPassable(ServerLevel level, long kontraId, java.util.Collection<BlockPos> cells, boolean passable) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null) return;
        java.util.List<BlockPos> changed = new java.util.ArrayList<>();
        for (BlockPos local : cells) {
            if (!data.blocks.containsKey(local)) continue;
            net.minecraft.nbt.CompoundTag old = data.localData.get(local);
            if (com.koper.koper_lib.api.local.KoperLocalData.passable(old) == passable) continue;
            net.minecraft.nbt.CompoundTag next = old == null ? new net.minecraft.nbt.CompoundTag() : old.copy();
            if (passable) next.putBoolean(com.koper.koper_lib.api.local.KoperLocalData.PASSABLE_KEY, true);
            else next.remove(com.koper.koper_lib.api.local.KoperLocalData.PASSABLE_KEY);
            if (next.isEmpty()) data.localData.remove(local);
            else data.localData.put(local.immutable(), next);
            changed.add(local.immutable());
        }
        if (!changed.isEmpty()) localDataChanged(level, kontraId, changed);
    }

    public static void localDataChanged(ServerLevel level, long kontraId, BlockPos local) {
        localDataChanged(level, kontraId, java.util.List.of(local));
    }

    /**
     * Many cells at once: one material push and one resend of the body. Each of those covers the whole
     * body, so calling the single form for 200 cells of a micro stretch sent the growing body 200 times.
     */
    public static void localDataChanged(ServerLevel level, long kontraId, java.util.Collection<BlockPos> cells) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null) return;
        boolean aero = false, any = false, physicsChanged = false;
        for (BlockPos local : cells) {
            if (!data.blocks.containsKey(local)) continue;
            any = true;
            BlockState state = data.blocks.get(local);
            var physics = com.koper.koper_lib.api.local.KoperLocalData.physics(
                state, data.localData.get(local), KhysWeightBook.get(state).mass());
            var pieces = com.koper.koper_lib.api.local.KoperLocalData.aeroPieces(state, data.localData.get(local));
            // materials, buoyancy and aero read nothing of the local data but these
            Object signature = java.util.Arrays.asList(state, physics, pieces,
                com.koper.koper_lib.api.local.KoperLocalData.passable(data.localData.get(local)));
            if (signature.equals(data.physicsSignatures.put(local.immutable(), signature))) continue;
            physicsChanged = true;
            float[] offset = data.blockOffsets.get(local);
            if (physics != null && offset != null)
                KoperPhysBridge.setBlockMass(data.worldHandle(), kontraId,
                    offset[0], offset[1], offset[2], physics.mass());
            // a micro plate that grew or lost a piece faces the air differently now
            aero |= KhysWeightBook.get(state).aero() || pieces != null;
        }
        if (!any) return;
        // a burner's fuel ticking down every tick rebuilt the materials and buoyancy of the whole
        // ship, ~1400 micro cells parsed from nbt each time: seconds-long server stalls and, in
        // khysics, a pile of hull shapes that grew to tens of GB (owner 2026-11-21)
        if (physicsChanged) {
            pushMaterials(kontraId, data);
            // pushAero ends in pushBuoy; without it the cells still displace what their old pieces did
            if (aero) pushAero(kontraId, data);
            else pushBuoy(kontraId, data);
        }
        // a few cells go one by one. one micro block used to resend the whole body and every block entity on
        // it to everyone, a hitch per click that grew with the build. past this many, one resend is cheaper
        if (cells.size() <= LOCAL_DELTA_CELLS) {
            for (BlockPos local : cells) {
                BlockState state = data.blocks.get(local);
                float[] offset = data.blockOffsets.get(local);
                if (state == null || offset == null) continue;
                BlockEntity be = data.blockEntities.get(local);
                net.minecraft.nbt.CompoundTag tag = null;
                if (be != null) {
                    try { tag = beSyncTag(be, level); }
                    catch (Throwable ex) {
                        com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] couldn't sync BE {} on delta: {}", be, ex.toString());
                    }
                }
                KoperNetworking.broadcastToLevel(level, new com.koper.koper_lib.network.KenderBlockDeltaPayload(kontraId, local.immutable(),
                    Block.getId(state), offset[0], offset[1], offset[2], false,
                    com.koper.koper_lib.api.local.KoperLocalData.pack(tag, data.localData.get(local))));
            }
            return;
        }
        var render = data.renderArrays();
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.get(kontraId);
        KhysicsNetworking.broadcastSpawn(level, new KenderSpawnPayload(kontraId,
            pos != null ? pos.clone() : KEEP_POSE.clone(),
            rot != null ? rot.clone() : KEEP_ROT.clone(),
            render.stateIds(), render.offsets(), render.locals(), blockEntityTags(data, level)));
    }

    // ── cell indexes ────────────────────────────────────────────────────────────────
    // which body owns which cell, kept in KhysCellIndex (server thread only). logical cells change with
    // the block list, physical cells with every move; bootstrapGrid wires a fresh grid into both

    private static void indexLogicalEntry(long kontraId, KontraEntry data) {
        for (BlockPos local : data.blocks.keySet()) putLogicalCell(kontraId, data, local);
    }

    private static void putLogicalCell(long kontraId, KontraEntry data, BlockPos local) {
        CELLS.write(data.levelKey()).putLogical(data.grid(kontraId).toGrid(local).asLong(), kontraId, local);
    }

    private static void removeLogicalCell(long kontraId, KontraEntry data, BlockPos local) {
        CELLS.write(data.levelKey()).removeLogical(data.grid(kontraId).toGrid(local).asLong(), kontraId);
    }

    public static void bootstrapGrid(ServerLevel level, long kontraId, KontraEntry data) {
        bootstrapGrid(level, kontraId, data, true);
    }

    // reshape=false for a body coming back from the save: its states were already shaped when it was
    // written. reshaping them again recounted leaf distance on a body with no log and the leaves rotted
    public static void bootstrapGrid(ServerLevel level, long kontraId, KontraEntry data, boolean reshape) {
        KontraGrid grid = data.grid(kontraId);
        grid.invalidateBoundaryContacts();
        KontraGridContext.run(grid, () -> {
            if (reshape) for (var e : new ArrayList<>(data.blocks.entrySet())) {
                BlockPos local = e.getKey();
                BlockPos gridPos = grid.toGrid(local);
                BlockState shaped = Block.updateFromNeighbourShapes(e.getValue(), level, gridPos);
                // a block that can't stand on its own (a torch, a plant) shapes to air. written into the
                // body that was a cell of air with a collider under it, so it keeps its own state
                if (shaped != e.getValue() && !shaped.isAir()) {
                    data.blocks.put(local, shaped);
                    BlockEntity be = data.blockEntities.get(local);
                    if (be != null) be.setBlockState(shaped);
                }
            }
            for (var e : new ArrayList<>(data.blocks.entrySet()))
                level.updateNeighborsAt(grid.toGrid(e.getKey()), e.getValue().getBlock(), (net.minecraft.world.level.redstone.Orientation)null);
        });
        var render = data.renderArrays();
        data.rebuildRenderData(render.offsets(), render.states());
        data.invalidateSolidCells();
        data.invalidateLogicCells();
        float[] pos = BODIES.pos.get(kontraId), rot = BODIES.rot.get(kontraId);
        if (pos != null && rot != null) {
            if (LOGIC_REFRESH_ACTIVE.get()) {
                primePhysicalProjection(kontraId, data, pos, rot);
                DEFERRED_LOGIC_BOOTSTRAPS.get().addLast(kontraId);
            } else refreshLogicContacts(level, kontraId, data, pos, rot, false, true);
        }
    }

    private static void unindexEntry(long kontraId, KontraEntry data) {
        var logical = new it.unimi.dsi.fastutil.longs.LongArrayList(data.blocks.size());
        KontraGrid grid = data.grid(kontraId);
        for (BlockPos local : data.blocks.keySet()) logical.add(grid.toGrid(local).asLong());
        CELLS.forget(data.levelKey(), kontraId, logical, new it.unimi.dsi.fastutil.longs.LongArrayList(data.logicCells().keySet()));
    }

    private static GridCell physicalCell(long kontraId, long packed) {
        KontraEntry data=KONTRAS.get(kontraId);
        BlockPos local=data != null ? data.logicOwner(packed) : null;
        return local != null ? new GridCell(kontraId,local) : null;
    }

    private static GridCell nearestPhysicalCell(KhysCellIndex.Cells index, long packed, double x, double y, double z) {
        if (index == null) return null;
        GridCell best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int i = 0, n = index.ownerCount(packed); i < n; i++) {
            GridCell cell=physicalCell(index.owner(packed, i),packed);
            if (cell == null) continue;
            double distance = physicalDistanceSquared(cell, x, y, z);
            // the primary owner stands even when its pose is unknown (infinite distance)
            if (i == 0 || distance < bestDistance) {
                bestDistance = distance;
                best = cell;
            }
        }
        return best;
    }

    private static double physicalDistanceSquared(GridCell cell, double x, double y, double z) {
        KontraEntry data = KONTRAS.get(cell.kontraId());
        float[] pos = BODIES.pos.get(cell.kontraId());
        float[] rot = BODIES.rot.get(cell.kontraId());
        float[] off = data != null ? data.blockOffsets.get(cell.local()) : null;
        if (pos == null || rot == null || off == null) return Double.POSITIVE_INFINITY;
        float[] center = localToWorld(off[0], off[1], off[2], pos, rot);
        double dx = center[0] - x, dy = center[1] - y, dz = center[2] - z;
        return dx * dx + dy * dy + dz * dz;
    }

    // ── client sync: block keys, stamps and resync ──────────────────────────────────
    // clients store blocks by local key; a content stamp lets both sides find a body whose block list
    // drifted and resync just that body

    // used to re-derive the client's key as round(offset). blocks placed on a LIVE grid get their
    // offset from a neighbour, so it carries the neighbour's fraction and rounds somewhere else than
    // the assembly local — every per-block payload for those blocks landed nowhere. the client is fed
    // this exact key in the spawn payload now, so there is nothing left to translate.
    public static BlockPos clientLocal(KontraEntry data, BlockPos serverLocal) {
        return serverLocal;
    }

    // pose that means "client, keep whatever pose you already have". a block-list change must reach
    // the client even when the Rust snapshot hasn't landed yet — the old code just dropped the packet
    // on the floor when the server had no pose yet and that block stayed drawn forever.
    private static final float[] KEEP_POSE = { Float.NaN, Float.NaN, Float.NaN };
    private static final float[] KEEP_ROT  = { Float.NaN, Float.NaN, Float.NaN, Float.NaN };

    // order-independent content hash, keyed the way the CLIENT stores blocks (rounded offsets) so
    // both sides can compare without agreeing on map iteration order. plus is on purpose: commutative.
    public static long blockStamp(KontraEntry data) {
        return data.blockStampSum() ^ ((long) data.blocks.size() << 1);
    }

    // splitmix-ish, both sides MUST run the identical thing or every kontra resyncs forever
    public static long mixCell(int lx, int ly, int lz, int stateId) {
        long h = lx * 0x9E3779B97F4A7C15L ^ ly * 0xC2B2AE3D27D4EB4FL ^ lz * 0x165667B19E3779F9L;
        h ^= stateId * 0xD6E8FEB86659FD93L;
        h ^= h >>> 29; h *= 0xBF58476D1CE4E5B9L; h ^= h >>> 32;
        return h;
    }

    // uuid|kontraId -> tick we last honoured a resync ask. stops a broken client from asking us to
    // serialize a 400-block ship 20 times a second
    private static final Map<String, Long> RESYNC_COOLDOWN = new ConcurrentHashMap<>();
    // the cooldown above is per body, so a client cycling through every id got every body streamed every
    // 2 s. a budget per player per window: honest clients ask again on a later heartbeat if they still drift
    private static final int RESYNC_BUDGET = 32, RESYNC_WINDOW_TICKS = 40;
    private record ResyncWindow(long start, int used) {}
    private static final Map<java.util.UUID, ResyncWindow> RESYNC_WINDOWS = new ConcurrentHashMap<>();

    static boolean resyncBudget(java.util.UUID player, long now) {
        ResyncWindow w = RESYNC_WINDOWS.get(player);
        if (w == null || now - w.start() >= RESYNC_WINDOW_TICKS) w = new ResyncWindow(now, 0);
        if (w.used() >= RESYNC_BUDGET) return false;
        RESYNC_WINDOWS.put(player, new ResyncWindow(w.start(), w.used() + 1));
        return true;
    }

    public static void resyncToPlayer(ServerPlayer player, long kontraId) {
        String key = player.getUUID() + "|" + kontraId;
        Long last = RESYNC_COOLDOWN.get(key);
        if (last != null && tickCounter - last < 40) return;
        if (!resyncBudget(player.getUUID(), tickCounter)) return;
        RESYNC_COOLDOWN.put(key, tickCounter);
        KontraEntry data = KONTRAS.get(kontraId);
        ServerLevel level = (ServerLevel) player.level();
        if (data == null || !data.levelKey().equals(levelKey(level))) {
            KenderSyncServer.cancel(player,kontraId);
            KoperNetworking.sendToPlayer(player, new KenderRemovePayload(kontraId));
            return;
        }
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.getOrDefault(kontraId, new float[]{0f, 0f, 0f, 1f});
        var ra = data.renderArrays();
        KhysicsNetworking.sendSpawn(player, new KenderSpawnPayload(kontraId,
            pos != null ? pos.clone() : KEEP_POSE.clone(), rot.clone(),
            ra.stateIds(), ra.offsets(), ra.locals(), blockEntityTags(data, level)));
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg] resync kontra={} -> {} ({} bloki)",
                kontraId, player.getName().getString(), ra.stateIds().length);
    }

    private static void broadcastStamps(MinecraftServer server) {
        RESYNC_COOLDOWN.values().removeIf(t -> tickCounter - t > 400);
        RESYNC_WINDOWS.values().removeIf(w -> tickCounter - w.start() > 400);
        if (com.koper.koper_lib.config.KoperLibConfig.get().debugMode && tickCounter % 200 == 13)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[GridDbg] stamp hb kontras={}", KONTRAS.size());
        Map<String, List<Long>> idsByLevel = new HashMap<>();
        Map<String, List<Long>> stampsByLevel = new HashMap<>();
        for (var e : KONTRAS.entrySet()) {
            KontraEntry data = e.getValue();
            idsByLevel.computeIfAbsent(data.levelKey(), k -> new ArrayList<>()).add(e.getKey());
            stampsByLevel.computeIfAbsent(data.levelKey(), k -> new ArrayList<>()).add(blockStamp(data));
        }
        // empty levels get an empty payload too — that's how a client learns its last kontra is gone
        for (ServerLevel level : server.getAllLevels()) {
            if (level.players().isEmpty()) continue;
            List<Long> ids = idsByLevel.getOrDefault(levelKey(level), List.of());
            List<Long> stamps = stampsByLevel.getOrDefault(levelKey(level), List.of());
            long[] idArr = new long[ids.size()];
            long[] stampArr = new long[ids.size()];
            for (int i = 0; i < ids.size(); i++) { idArr[i] = ids.get(i); stampArr[i] = stamps.get(i); }
            KoperNetworking.broadcastToLevel(level,
                new com.koper.koper_lib.network.KenderStampPayload(idArr, stampArr));
        }
    }

    // ── one grid cell changed ───────────────────────────────────────────────────────
    // a block on a body changed: update indexes, render data, mass and buoyancy, tell clients exactly
    // that one cell (not the whole body), and fire addon events

    public static void gridBlockChanged(ServerLevel level, long kontraId, KontraEntry data, BlockPos pos,
                                        BlockState oldState, BlockState newState, int flags) {
        KoperRec.log("grid-change", () -> "body=" + kontraId + " local=" + pos.toShortString()
            + " before=" + oldState + " after=" + newState);
        boolean giant = data.isGiant();
        if (!giant) data.grid(kontraId).invalidateBoundaryContacts();
        var cells = CELLS.write(data.levelKey());
        long logicalKey = data.grid(kontraId).toGrid(pos).asLong();
        if (newState.isAir()) cells.removeLogical(logicalKey, kontraId);
        else cells.putLogical(logicalKey, kontraId, pos);
        if (giant) {
            data.markRenderStale();
            data.grid(kontraId).noteRandomTicking(pos, newState);
        }
        else {
            var ra = data.renderArrays();
            data.rebuildRenderData(ra.offsets(), ra.states());
        }
        float[] bodyPos = BODIES.pos.get(kontraId);
        float[] bodyRot = BODIES.rot.get(kontraId);
        // a cell whose own add is still inside its onPlace: the add goes out once that returns, carrying
        // the final state. anything sent before it would hit a cell the client does not have yet
        boolean held = data.unpublishedAdds.contains(pos);
        if (held) {
            // published by the add itself
        } else if (!oldState.isAir() && !newState.isAir() && oldState.getBlock() == newState.getBlock()) {
            KoperNetworking.broadcastToLevel(level,
                new com.koper.koper_lib.network.KenderGridBlockUpdatePayload(
                    kontraId, clientLocal(data, pos), Block.getId(newState)));
        } else {
            // ONE block changed — send one block. this used to ship the entire body plus every block
            // entity's NBT on every placement, which is what made putting down a create tank hitch.
            float[] off = data.blockOffsets.get(pos);
            BlockEntity be = data.blockEntities.get(pos);
            net.minecraft.nbt.CompoundTag tag = null;
            if (be != null) {
                try { tag = beSyncTag(be, level); }
                catch (Throwable ex) {
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] couldn't sync BE {} on delta: {}", be.getType(), ex.getMessage());
                }
                tag = com.koper.koper_lib.api.local.KoperLocalData.pack(tag, data.localData.get(pos));
            }
            KoperNetworking.broadcastToLevel(level,
                new com.koper.koper_lib.network.KenderBlockDeltaPayload(kontraId, pos.immutable(),
                    Block.getId(newState),
                    off != null ? off[0] : pos.getX(), off != null ? off[1] : pos.getY(),
                    off != null ? off[2] : pos.getZ(),
                    newState.isAir(), tag));
        }

        float[] contactPos = BODIES.pos.get(kontraId), contactRot = BODIES.rot.get(kontraId);
        if (contactPos != null && contactRot != null) {
            if (giant) {
                if (data.aligned && !data.logicParked)
                    data.editProjectedCell(kontraId, pos, newState, contactPos, contactRot, cells);
            } else refreshLogicContacts(level, kontraId, data, contactPos, contactRot, false);
        }

        // same block, new state, new weight (a weigher said so) — reweigh just that collider
        if (!oldState.isAir() && !newState.isAir() && oldState.getBlock() == newState.getBlock()) {
            float before = KhysWeightBook.get(oldState).mass(), after = KhysWeightBook.get(newState).mass();
            float[] off = data.blockOffsets.get(pos);
            if (before != after && off != null)
                KoperPhysBridge.setBlockMass(data.worldHandle(), kontraId, off[0], off[1], off[2], after);
        }
        KoperPhysicsEvents.fireBlockChange(kontraId, pos, oldState, newState);
    }

    // ── logic contacts: redstone and neighbours across the hull ─────────────────────
    // after a body moves, its blocks have new world neighbours. recompute which world cells it covers
    // and notify the ones whose answer changed. reentrant refreshes are deferred, not nested

    private static void refreshLogicContacts(ServerLevel level, long kontraId, KontraEntry data,
                                             float[] pos, float[] rot, boolean moving) {
        refreshLogicContacts(level, kontraId, data, pos, rot, moving, false);
    }

    // fresh: the body was made this instant and nobody polled its pose yet, so it reads as unaligned. a
    // plain-block one was parked right there: no cells and no word to the blocks next to it
    private static void refreshLogicContacts(ServerLevel level, long kontraId, KontraEntry data,
                                             float[] pos, float[] rot, boolean moving, boolean fresh) {
        if (LOGIC_REFRESH_ACTIVE.get()) return;
        // an inert body (KontraEntry.inert) parks the same way: no wiring of its own and nothing in the world
        // reads its cells while it tumbles, and it gets them back once it rests on the grid again
        if (data.blockCount() >= GIANT_LOGIC_BLOCKS || !fresh && data.inert()) {
            if (moving || !data.aligned) { parkLogic(kontraId, data); return; }
            if (data.logicParked) { resumeLogic(level, kontraId, data, pos, rot); return; }
        } else if (data.logicParked) {
            // an edit made a parked inert body live (a torch on a plank): cells back first
            resumeLogic(level, kontraId, data, pos, rot);
            return;
        }
        LOGIC_REFRESH_ACTIVE.set(true);
        try {
            if (moving) { refreshLogicContactsNow(level, kontraId, data, pos, rot, true); return; }
            for (int pass=0; pass<4; pass++) {
                refreshLogicContactsNow(level, kontraId, data, pos, rot, false);
                if (!data.logicCellsDirty()) break;
            }
        }
        finally {
            LOGIC_REFRESH_ACTIVE.set(false);
            drainLogicBootstraps();
        }
    }

    // World-cell projection of a body: which world cells it fills, for redstone against the world and for
    // the aligned-deck collision path. Redone every tick a body moves. That is a few hundred thousand map
    // writes for a titan, and nothing reads them while it moves: a moving hull only collides through the
    // engine, and its own wiring ticks in its grid. So a giant has no world cells until it rests on the
    // world grid again, and gets them back without firing a block update for each one.
    private static final int GIANT_LOGIC_BLOCKS = 2048;

    private static void parkLogic(long id, KontraEntry data) {
        if (data.logicParked) return;
        data.logicParked = true;
        var index = CELLS.write(data.levelKey());
        for (long packed : data.logicCells().keySet()) index.removePhysical(packed, id);
        data.logicChangedCells().clear();
        data.forgetLogicCells();
    }

    private static void resumeLogic(ServerLevel level, long id, KontraEntry data, float[] pos, float[] rot) {
        data.logicParked = false;
        primePhysicalProjection(id, data, pos, rot);
        data.logicChangedCells().clear();
        data.grid(id).refreshBoundaryContacts(level, pos, rot);
    }

    private static void primePhysicalProjection(long id, KontraEntry data, float[] pos, float[] rot) {
        var oldCells = data.logicCells();
        var cells = data.rebuildLogicCells(pos, rot);
        var index = CELLS.write(data.levelKey());
        for (long packed : oldCells.keySet()) if (!cells.containsKey(packed)) index.removePhysical(packed, id);
        for (long packed : cells.keySet()) index.addPhysical(packed, id);
        data.logicChangedCells().addAll(oldCells.keySet());
        data.logicChangedCells().addAll(cells.keySet());
    }

    /**
     * Gives parked bodies their world cells inside a sphere while {@code action} runs. A blast finds
     * blocks through those cells, so without this anything parked is blast proof.
     */
    public static void withParkedCells(ServerLevel level, Vec3 centre, double reach, Runnable action) {
        if (KONTRAS.isEmpty() || KontraGridContext.active() != null) { action.run(); return; }
        String key = levelKey(level);
        var lent = new ArrayList<Runnable>();
        KhysBodyBuckets.forEachNear(level, centre.x, centre.y, centre.z, reach, (id, data) -> {
            float[] pos = BODIES.pos.get(id), rot = BODIES.rot.get(id);
            if (!data.logicParked || pos == null || rot == null || !data.levelKey().equals(key)) return true;
            var cells = data.lendCells(pos, rot, centre, reach);
            if (cells.isEmpty()) return true;
            var index = CELLS.write(key);
            for (long cell : cells) index.addPhysical(cell, id);
            lent.add(() -> {
                // no longer parked: the books were rebuilt meanwhile and these cells are the body's own
                if (!data.logicParked) return;
                data.returnCells(cells);
                for (long cell : cells) index.removePhysical(cell, id);
            });
            return true;
        });
        try { action.run(); }
        finally { for (Runnable back : lent) back.run(); }
    }

    private static void drainLogicBootstraps() {
        var pending = DEFERRED_LOGIC_BOOTSTRAPS.get();
        if (LOGIC_DRAIN_ACTIVE.get() || pending.isEmpty()) return;
        LOGIC_DRAIN_ACTIVE.set(true);
        try {
            // callbacks may spawn again; leave the next generation for the next outer refresh
            int remaining = pending.size();
            while (remaining-- > 0) {
                long id = pending.removeFirst();
                KontraEntry data = KONTRAS.get(id);
                ServerLevel level = data != null ? levelFor(data) : null;
                float[] pos = BODIES.pos.get(id), rot = BODIES.rot.get(id);
                if (level != null && pos != null && rot != null)
                    refreshLogicContacts(level, id, data, pos, rot, false, true);
            }
        } finally { LOGIC_DRAIN_ACTIVE.set(false); }
    }

    private static void refreshLogicContactsNow(ServerLevel level, long kontraId, KontraEntry data,
                                                float[] pos, float[] rot, boolean moving) {
        var oldCells = data.logicCells();
        var oldOwners = data.logicOwners();
        var newCells = data.rebuildLogicCells(pos, rot);
        var newOwners = data.logicOwners();
        var changed = data.logicChangedCells();
        KontraGrid grid = data.grid(kontraId);
        // the scan reads the world around every outer face. for a body that is moving its result was thrown
        // away a few lines down, every tick, and that was most of the server tick in a pile of bobbing bodies
        Set<BlockPos> boundaryChanged = Set.of();
        if (moving) grid.deferBoundaryContacts();
        else boundaryChanged = grid.refreshBoundaryContacts(level, pos, rot);
        boolean cellsChanged = oldCells != newCells;
        if (cellsChanged) {
            var index=CELLS.write(data.levelKey());
            for (var oldEntry : oldCells.long2ObjectEntrySet()) {
                long packed=oldEntry.getLongKey();
                BlockState oldState=oldEntry.getValue(), now=newCells.get(packed);
                BlockPos oldOwner=oldOwners.get(packed), newOwner=newOwners.get(packed);
                boolean ownerMatters=!Objects.equals(oldOwner,newOwner) && ((oldOwner != null && data.blockEntities.containsKey(oldOwner))
                    || (newOwner != null && data.blockEntities.containsKey(newOwner))
                    || oldState.isSignalSource() || oldState.hasAnalogOutputSignal()
                    || now != null && (now.isSignalSource() || now.hasAnalogOutputSignal()));
                if (oldState != now || ownerMatters) changed.add(packed);
                if (now == null) index.removePhysical(packed,kontraId);
            }
            for (var newEntry : newCells.long2ObjectEntrySet()) {
                long packed=newEntry.getLongKey();
                if (oldCells.containsKey(packed)) continue;
                index.addPhysical(packed,kontraId);
                changed.add(packed);
            }
        }
        // index is fresh now — but a moving kontra didn't EDIT any redstone, its cells just slid to new
        // world cells. firing neighbour updates for that trail is what prints ghost blocks and vomits the
        // wiring out as items. internal wiring still ticks via KontraGrid.tick(); this is world-contact only.
        if (moving) { changed.clear(); return; }
        cellsChanged = !changed.isEmpty();
        if (!cellsChanged && boundaryChanged.isEmpty()) return;
        for (long packed : changed) {
            BlockState old = oldCells.get(packed), now = newCells.get(packed);
            BlockPos worldPos = BlockPos.of(packed);
            Block source = now != null ? now.getBlock() : old != null ? old.getBlock() : Blocks.AIR;
            // poke only REAL world neighbours. a neighbour that's just another kontra cell reads world-air
            // here, so realBlockState skips it — otherwise a rotated deck block gets a world-context update,
            // its world-below is air, canSurvive fails and redstone/rails/torches drop off in flight.
            // an unloaded neighbour has nothing to update, and reading it loads (or generates) the chunk on the
            // server thread: during a pregen that stalled the tick for seconds
            for (var dir : net.minecraft.core.Direction.values()) {
                BlockPos np = worldPos.relative(dir);
                if (!level.hasChunkAt(np)) continue;
                BlockState npReal = realBlockState(level, np);
                if (npReal.isAir()) continue;
                withRealWorld(() -> level.neighborChanged(npReal, np, source, null, false));
            }
            if (!level.hasChunkAt(worldPos)) continue;
            BlockState real = realBlockState(level, worldPos);
            if (!real.isAir())
                withRealWorld(() -> level.neighborChanged(real, worldPos, source, null, false));
        }

        Set<BlockPos> touchedLocal = new HashSet<>();
        for (long packed : changed) {
            BlockPos oldLocal = oldOwners.get(packed), newLocal = newOwners.get(packed);
            if (oldLocal != null) touchedLocal.add(oldLocal);
            if (newLocal != null) touchedLocal.add(newLocal);
        }
        touchedLocal.addAll(boundaryChanged);
        KontraGridContext.run(grid, () -> {
            for (BlockPos local : touchedLocal) {
                BlockState state = data.blocks.get(local);
                if (state != null)
                    state.handleNeighborChanged(level, grid.toGrid(local), Blocks.AIR, null, false);
            }
        });
        changed.clear();
    }

    // ── destroy, self-right and restore to the world ────────────────────────────────
    // destroyKontraktion drops a body everywhere at once (joints, cell indexes, ledger, clients). restore
    // puts its blocks back into the world, refusing (and rolling back) when that would overlap the world

    // nukes a kontraktion — optionally restores blocks to world
    public static void selfRight(ServerLevel level, long kontraId) {
        // body first: a cooldown stamped on a made-up id parks a ledger record nobody ever forgets
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null) return;
        long now = tickCounter;
        long last = BODIES.selfRightTick.getOrDefault(kontraId, -9999L);
        if (now - last < SELF_RIGHT_COOLDOWN) return;
        BODIES.selfRightTick.put(kontraId, now);
        KoperPhysBridge.selfRight(data.worldHandle(), kontraId);
    }

    // the packet path: only a body in the player's dimension that the player could actually have hit
    public static void selfRightBy(ServerPlayer player, long kontraId) {
        if (player == null || player.isSpectator() || !(player.level() instanceof ServerLevel level)) return;
        KontraEntry data = KONTRAS.get(kontraId);
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.get(kontraId);
        if (data == null || pos == null || rot == null || !data.levelKey().equals(levelKey(level))) return;
        if (!withinReach(player, data, pos, rot)) return;
        selfRight(level, kontraId);
    }

    // reach to the nearest cell of the body, from the same eye KenderHitRef checks use, so a long
    // ship still answers a punch at its stern
    static boolean withinReach(ServerPlayer player, KontraEntry data, float[] pos, float[] rot) {
        double reach = player.blockInteractionRange() + 2.0; // +1 like resolveGridHit, +1 centre to face
        Vec3 eye = com.koper.koper_lib.network.KontraMotionServer.interactionEye(player);
        double limit = reach * reach;
        for (float[] off : data.blockOffsets.values()) {
            float[] c = localToWorld(off[0], off[1], off[2], pos, rot);
            double dx = c[0] - eye.x, dy = c[1] - eye.y, dz = c[2] - eye.z;
            if (dx * dx + dy * dy + dz * dz <= limit) return true;
        }
        return false;
    }

    public static void destroyKontraktion(MinecraftServer server, long kontraId) {
        if(KontraTransfer.recoveringBody(kontraId)) return;
        KenderSyncServer.cancelBody(server,kontraId);
        dropJointsOf(kontraId);
        KontraEntry data = KONTRAS.remove(kontraId);
        if (data == null) { BODIES.forget(kontraId); return; }
        WORLDS.bodyRemoved(data.levelKey(), kontraId);
        try {
            var oldPhysicalCells = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState>(data.logicCells());
            unindexEntry(kontraId, data);
            if (server != null) {
                ServerLevel level = findLevel(server, data.levelKey());
                if (level != null) for (var cell : oldPhysicalCells.long2ObjectEntrySet())
                    level.updateNeighborsAt(BlockPos.of(cell.getLongKey()), cell.getValue().getBlock(), (net.minecraft.world.level.redstone.Orientation)null);
            }

            // F2 fix: eject entities that were riding — otherwise they freeze in mid-air forever.
            // players clear themselves off the KenderRemovePayload; minds of mobs get the ghost
            // momentum so the deck exploding under them doesn't just delete their speed
            float[] lastVel = getKontraVelocity(kontraId);
            if (server != null) {
                ServerLevel lvl = findLevel(server, data.levelKey());
                if (lvl != null) {
                    float[] kp = BODIES.pos.get(kontraId);
                    if (kp != null) {
                        float r = data.cachedRadius + 3;
                        AABB ejectBox = new AABB(kp[0]-r, kp[1]-r, kp[2]-r, kp[0]+r, kp[1]+r, kp[2]+r);
                        for (Entity ent : lvl.getEntitiesOfClass(Entity.class, ejectBox)) {
                            KontraGlue.Mind m = KontraGlue.mind(ent);
                            if (m.deckId != kontraId) continue;
                            KontraGlue.release(ent, m, "kontra-destroyed", true);
                            ent.setOnGround(false);
                            if (!(ent instanceof ServerPlayer)) {
                                // the engine's velocity at the rider, not last tick's pose delta: under
                                // server load one tick's delta swings by half (0.27..0.53 blocks at 8 b/s)
                                Vec3 at = deckVelocityAt(kontraId, data, ent.position());
                                if (at != null) { m.ghostX = at.x; m.ghostY = at.y; m.ghostZ = at.z; }
                                else if (lastVel != null) { m.ghostX = lastVel[0]; m.ghostY = lastVel[1]; m.ghostZ = lastVel[2]; }
                            }
                        }
                    }
                }
            }

            KoperPhysBridge.destroyKontraktion(data.worldHandle(), kontraId);
            if (server != null) {
                ServerLevel lvl = findLevel(server, data.levelKey());
                if (lvl != null) KoperNetworking.broadcastToLevel(lvl, new KenderRemovePayload(kontraId));
                else KoperNetworking.broadcastToAll(server, new KenderRemovePayload(kontraId));
            }
        } finally {
            BODIES.forget(kontraId);
        }
        KhysImpactEffects.forgetBody(kontraId);
        KoperPhysicsEvents.fireDestroy(kontraId);
    }

    // velocity of the body at a world point, blocks per tick, while its native body still exists
    private static Vec3 deckVelocityAt(long id, KontraEntry data, Vec3 at) {
        float[] raw = KoperPhysBridge.bodyState(data.worldHandle(), id);
        float[] pos = BODIES.pos.get(id), rot = BODIES.rot.get(id);
        if (raw == null || pos == null || rot == null) return null;
        var state = new com.koper.koper_lib.physics.body.KhysBodyState(id, raw);
        var com = state.localCenterOfMass();
        float[] c = localToWorld((float) com.x, (float) com.y, (float) com.z, pos, rot);
        var v = state.velocity();
        var w = state.omega();
        Vec3 arm = at.subtract(c[0], c[1], c[2]);
        Vec3 velocity = new Vec3(v.x, v.y, v.z).add(new Vec3(w.x, w.y, w.z).cross(arm)).scale(1.0 / 20);
        return KontraFrame.finite(velocity) ? velocity : null;
    }

    private record WorldRestoreCell(BlockPos local, BlockPos world, BlockState state, BlockEntity be) {}

    // Explicit disassembly must refuse collisions before placing or deleting anything.
    public static boolean tryRestoreToWorld(MinecraftServer server, long kontraId) {
        return tryRestoreToWorld(server, kontraId, BODIES.pos.get(kontraId), BODIES.rot.get(kontraId));
    }

    /**
     * The world cells a body would land in at this pose, or null when it could not go back there: not on
     * the block grid, turned off the level, out of the world, or onto anything but air. Nothing moves.
     * Several bodies going back together check the union of their cells, see KoperPhysicalTrains.
     */
    public static java.util.Set<BlockPos> restoreCells(MinecraftServer server, long kontraId, float[] pos, float[] rot) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (server == null || data == null || pos == null || rot == null || pos.length < 3 || rot.length < 4) return null;
        for (float value : pos) if (!Float.isFinite(value)) return null;
        for (float value : rot) if (!Float.isFinite(value)) return null;
        double norm = 0;
        for (float value : rot) norm += value * value;
        if (Math.abs(norm - 1) > 1e-3) return null;
        int[] basis = new int[9];
        for (int axis = 0; axis < 3; axis++) {
            float[] vector = localToWorld(axis == 0 ? 1 : 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0, new float[3], rot);
            int length = 0;
            for (int component = 0; component < 3; component++) {
                int snapped = Math.round(vector[component]);
                if (Math.abs(vector[component] - snapped) > 1e-3) return null;
                basis[axis * 3 + component] = snapped;
                length += Math.abs(snapped);
            }
            if (length != 1) return null;
        }
        if (basis[4] != 1) return null;
        ServerLevel level = findLevel(server, data.levelKey());
        if (level == null) return null;
        return withRealWorld(() -> {
            var destinations = new java.util.HashSet<BlockPos>();
            for (var entry : data.blocks.entrySet()) {
                BlockPos local = entry.getKey();
                float[] offset = data.blockOffsets.get(local);
                double ox = offset != null ? offset[0] : local.getX();
                double oy = offset != null ? offset[1] : local.getY();
                double oz = offset != null ? offset[2] : local.getZ();
                double x = pos[0] + ox * basis[0] + oy * basis[3] + oz * basis[6];
                double y = pos[1] + ox * basis[1] + oy * basis[4] + oz * basis[7];
                double z = pos[2] + ox * basis[2] + oy * basis[5] + oz * basis[8];
                if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) return null;
                BlockPos world = BlockPos.containing(x, y, z);
                if (level.isOutsideBuildHeight(world) || !level.getWorldBorder().isWithinBounds(world)
                        || !destinations.add(world) || !level.getBlockState(world).isAir()) return null;
            }
            if (restorationOverlapsHull(data.levelKey(), kontraId, destinations)) return null;
            return destinations;
        });
    }

    // A proposed aligned pose is validated without teleporting a refused hull.
    public static boolean tryRestoreToWorld(MinecraftServer server, long kontraId, float[] proposedPos, float[] proposedRot) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (server == null || data == null || proposedPos == null || proposedRot == null) return false;
        float[] pos = proposedPos.clone(), rot = proposedRot.clone();
        if (pos.length < 3 || rot.length < 4) return false;
        for (float value : pos) if (!Float.isFinite(value)) return false;
        for (float value : rot) if (!Float.isFinite(value)) return false;
        double norm = 0;
        for (float value : rot) norm += value * value;
        if (Math.abs(norm - 1) > 1e-3) return false;
        int[] basis = new int[9];
        for (int axis = 0; axis < 3; axis++) {
            float[] vector = localToWorld(axis == 0 ? 1 : 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0,
                new float[3], rot);
            int length = 0;
            for (int component = 0; component < 3; component++) {
                int snapped = Math.round(vector[component]);
                if (Math.abs(vector[component] - snapped) > 1e-3) return false;
                basis[axis * 3 + component] = snapped;
                length += Math.abs(snapped);
            }
            if (length != 1) return false;
        }
        // Arbitrary blocks cannot represent pitch/roll faithfully as static states.
        if (basis[4] != 1) return false;
        ServerLevel level = findLevel(server, data.levelKey());
        if (level == null) return false;
        return withRealWorld(() -> {
            int writeDepth = WORLD_WRITE_DEPTH.get()[0];
            var assembly = KhysScope.ASSEMBLY.enter();
            try {
                var cells = new ArrayList<WorldRestoreCell>(data.blocks.size());
                var destinations = new java.util.HashSet<BlockPos>();
                for (var entry : data.blocks.entrySet()) {
                    BlockPos local = entry.getKey();
                    float[] offset = data.blockOffsets.get(local);
                    double ox = offset != null ? offset[0] : local.getX();
                    double oy = offset != null ? offset[1] : local.getY();
                    double oz = offset != null ? offset[2] : local.getZ();
                    // Signed cardinal axes and double addition keep adjacent distant cells distinct.
                    double x = pos[0] + ox * basis[0] + oy * basis[3] + oz * basis[6];
                    double y = pos[1] + ox * basis[1] + oy * basis[4] + oz * basis[7];
                    double z = pos[2] + ox * basis[2] + oy * basis[5] + oz * basis[8];
                    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                            || x < -30_000_000 || x >= 30_000_000 || z < -30_000_000 || z >= 30_000_000)
                        return false;
                    BlockPos world = BlockPos.containing(x, y, z);
                    if (level.isOutsideBuildHeight(world) || !level.getWorldBorder().isWithinBounds(world)
                            || !destinations.add(world) || !level.getBlockState(world).isAir()) return false;
                    BlockState state = restoreState(entry.getValue(), basis);
                    BlockEntity oldBe = data.blockEntities.get(local);
                    BlockEntity moved = oldBe == null ? null : relocateBlockEntity(oldBe, world, state, level);
                    if (oldBe != null && moved == null) return false;
                    cells.add(new WorldRestoreCell(local, world, state, moved));
                }
                if (restorationOverlapsHull(data.levelKey(), kontraId, destinations)) return false;
                int flags = Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_KNOWN_SHAPE;
                var placed = new ArrayList<WorldRestoreCell>(cells.size());
                try {
                    for (WorldRestoreCell cell : cells) {
                        // setBlock can mutate the chunk and then throw from a mod's onPlace.
                        placed.add(cell);
                        KhysSaveHold.moved(level, cell.world());
                        if (!level.setBlock(cell.world(), cell.state(), flags)) {
                            rollbackRestore(level, placed, flags);
                            return false;
                        }
                        if (cell.be() != null) {
                            level.removeBlockEntity(cell.world());
                            level.setBlockEntity(cell.be());
                        }
                    }
                } catch (RuntimeException error) {
                    rollbackRestore(level, placed, flags);
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] disassembly placement failed for {}", kontraId, error);
                    return false;
                }
                for (WorldRestoreCell cell : cells)
                    com.koper.koper_lib.api.local.KoperLocalData.restore(level, cell.world(), cell.state(),
                        data.localData.get(cell.local()));
                var pending = new java.util.HashMap<BlockPos, List<KontraGrid.SavedGridTick>>();
                for (var tick : data.grid(kontraId).savedTicks())
                    pending.computeIfAbsent(tick.localPos(), ignored -> new ArrayList<>()).add(tick);
                destroyKontraktion(server, kontraId);
                var landed = new java.util.HashMap<BlockPos, BlockPos>();
                for (WorldRestoreCell cell : cells) landed.put(cell.local(), cell.world());
                KoperPhysicsEvents.fireReturnToWorld(level, kontraId, data, landed);
                // Neighbor callbacks see the whole restored structure and its inventories.
                for (WorldRestoreCell cell : cells) {
                    level.updateNeighborsAt(cell.world(), cell.state().getBlock());
                    cell.state().updateNeighbourShapes(level, cell.world(), Block.UPDATE_ALL);
                }
                for (WorldRestoreCell cell : cells) {
                    var ticks = pending.get(cell.local());
                    if (ticks == null) continue;
                    for (var tick : ticks) {
                        int delay = (int)Math.min(Integer.MAX_VALUE, Math.max(0, tick.delay()));
                        if (tick.fluid()) {
                            var fluid = net.minecraft.core.registries.BuiltInRegistries.FLUID.getOptional(tick.type()).orElse(null);
                            if (fluid != null) level.scheduleTick(cell.world(), fluid, delay, tick.priority());
                        } else {
                            var block = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(tick.type()).orElse(null);
                            if (block != null) level.scheduleTick(cell.world(), block, delay, tick.priority());
                        }
                    }
                }
                return true;
            } finally {
                WORLD_WRITE_DEPTH.get()[0] = writeDepth;
                assembly.close();
            }
        });
    }

    private static boolean restorationOverlapsHull(String levelKey, long restoringId, java.util.Set<BlockPos> cells) {
        net.minecraft.world.phys.AABB bounds = null;
        for (BlockPos cell : cells) {
            var box = new net.minecraft.world.phys.AABB(cell);
            bounds = bounds == null ? box : bounds.minmax(box);
        }
        if (bounds == null) return false;
        for (var hull : KONTRAS.entrySet()) {
            KontraEntry other = hull.getValue();
            if (hull.getKey() == restoringId || !other.levelKey().equals(levelKey)) continue;
            float[] pos = BODIES.pos.get(hull.getKey()), rot = BODIES.rot.get(hull.getKey());
            if (pos == null || rot == null) return true;
            for (float value : pos) if (!Float.isFinite(value)) return true;
            for (float value : rot) if (!Float.isFinite(value)) return true;
            double norm = 0;
            for (float value : rot) norm += value * value;
            if (norm < 1e-6) return true;
            float radius = other.cachedRadius;
            if (!new net.minecraft.world.phys.AABB((double)pos[0] - radius, (double)pos[1] - radius, (double)pos[2] - radius,
                    (double)pos[0] + radius, (double)pos[1] + radius, (double)pos[2] + radius).intersects(bounds)) continue;
            // Use actual poses, including hulls whose first contact index has not arrived yet.
            for (float[] off : other.blockOffsets.values()) {
                var query = new KontraEntityQuery(new net.minecraft.world.phys.AABB(
                    off[0] - .5, off[1] - .5, off[2] - .5, off[0] + .5, off[1] + .5, off[2] + .5), pos, rot);
                var projected = query.bounds();
                if (!projected.intersects(bounds)) continue;
                int minX = (int)Math.floor(Math.max(projected.minX, bounds.minX));
                int minY = (int)Math.floor(Math.max(projected.minY, bounds.minY));
                int minZ = (int)Math.floor(Math.max(projected.minZ, bounds.minZ));
                int maxX = (int)Math.floor(Math.min(projected.maxX, bounds.maxX));
                int maxY = (int)Math.floor(Math.min(projected.maxY, bounds.maxY));
                int maxZ = (int)Math.floor(Math.min(projected.maxZ, bounds.maxZ));
                for (int x = minX; x <= maxX; x++)
                    for (int y = minY; y <= maxY; y++)
                        for (int z = minZ; z <= maxZ; z++) {
                            BlockPos cell = new BlockPos(x, y, z);
                            if (cells.contains(cell) && query.intersects(new net.minecraft.world.phys.AABB(cell).deflate(1e-6)))
                                return true;
                        }
            }
        }
        return false;
    }

    private static BlockState restoreState(BlockState state, int[] basis) {
        // Block.rotate also handles signs, rails and mod-specific rotation properties.
        var facing = net.minecraft.core.Direction.getApproximateNearest(-basis[6], 0, -basis[8]);
        var rotation = switch (facing) {
            case EAST -> net.minecraft.world.level.block.Rotation.CLOCKWISE_90;
            case SOUTH -> net.minecraft.world.level.block.Rotation.CLOCKWISE_180;
            case WEST -> net.minecraft.world.level.block.Rotation.COUNTERCLOCKWISE_90;
            default -> net.minecraft.world.level.block.Rotation.NONE;
        };
        return state.rotate(rotation);
    }

    private static void rollbackRestore(ServerLevel level, List<WorldRestoreCell> cells, int flags) {
        for (WorldRestoreCell cell : cells) {
            level.removeBlockEntity(cell.world());
            level.setBlock(cell.world(), Blocks.AIR.defaultBlockState(), flags);
        }
    }

    // Legacy cleanup policy may move obstructed blocks upward or drop them. Explicit disassembly
    // uses tryRestoreToWorld so a blocked destination leaves the whole body intact.
    public static void restoreToWorld(MinecraftServer server, long kontraId) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null) return;
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.getOrDefault(kontraId, new float[]{0f,0f,0f,1f});

        ServerLevel level = findLevel(server, data.levelKey());
        if (level == null) { destroyKontraktion(server, kontraId); return; }

        var landed = new java.util.HashMap<BlockPos, BlockPos>();
        var assembly = KhysScope.ASSEMBLY.enter();
        try {
            for (var e : data.blocks.entrySet()) {
                BlockPos local = e.getKey();
                if (rot == null) continue;
                // use float blockOffsets — integer local pos loses 0.5 precision and restores to wrong block
                float[] off = data.blockOffsets.get(local);
                float ox = off != null ? off[0] : local.getX();
                float oy = off != null ? off[1] : local.getY();
                float oz = off != null ? off[2] : local.getZ();
                float[] w = localToWorld(ox, oy, oz, pos, rot);
                // w is the block center in world space — floor gives the BlockPos
                BlockPos worldPos = new BlockPos((int)Math.floor(w[0]), (int)Math.floor(w[1]), (int)Math.floor(w[2]));
                BlockPos placedAt = null;
                if (level.getBlockState(worldPos).isAir()) {
                    level.setBlock(worldPos, e.getValue(), Block.UPDATE_ALL);
                    placedAt = worldPos;
                } else {
                    // occupied — try 1 block above before giving up
                    BlockPos above = worldPos.above();
                    if (level.getBlockState(above).isAir()) {
                        level.setBlock(above, e.getValue(), Block.UPDATE_ALL);
                        placedAt = above;
                    } else
                        Block.dropResources(e.getValue(), level, worldPos, data.blockEntities.get(local));
                }
                BlockEntity oldBe = data.blockEntities.get(local);
                if (placedAt != null && oldBe != null) {
                    BlockEntity movedBe = relocateBlockEntity(oldBe, placedAt, e.getValue(), level);
                    if (movedBe != null) {
                        level.removeBlockEntity(placedAt);
                        level.setBlockEntity(movedBe);
                    }
                }
                if (placedAt != null) {
                    KhysSaveHold.moved(level, placedAt);
                    landed.put(local, placedAt);
                    com.koper.koper_lib.api.local.KoperLocalData.restore(
                        level, placedAt, e.getValue(), data.localData.get(local));
                }
            }
        } finally {
            assembly.close();
        }
        destroyKontraktion(server, kontraId);
        KoperPhysicsEvents.fireReturnToWorld(level, kontraId, data, landed);
    }

    // sends kontraktions in the player's current dimension — call on join / dimension change
    public static void sendAllToPlayer(net.minecraft.server.level.ServerPlayer player) {
        String playerLevel = levelKey((ServerLevel) player.level());
        for (var e : KONTRAS.entrySet()) {
            long id = e.getKey();
            KontraEntry d = e.getValue();
            if (!d.levelKey().equals(playerLevel)) continue;
            float[] pos = BODIES.pos.get(id);
            float[] rot = BODIES.rot.getOrDefault(id, new float[]{0f,0f,0f,1f});
            if (pos == null) continue;
            var ra = d.renderArrays();
            KhysicsNetworking.sendSpawn(player, new com.koper.koper_lib.network.KenderSpawnPayload(
                id, pos, rot, ra.stateIds(), ra.offsets(), ra.locals(), blockEntityTags(d, (ServerLevel)player.level())));
        }
    }

    // drop all blocks as item entities, destroy the physics body — used by /koperlib physics break
    public static int breakToDrops(MinecraftServer server, long kontraId) {
        KontraEntry data = KONTRAS.get(kontraId);
        if (data == null) return 0;
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.getOrDefault(kontraId, new float[]{0f,0f,0f,1f});

        ServerLevel level = findLevel(server, data.levelKey());
        int count = data.blocks.size();

        if (level != null && pos != null) {
            for (var e : data.blocks.entrySet()) {
                BlockState bs = e.getValue();
                if (bs.isAir()) continue;
                float[] off = data.blockOffsets.get(e.getKey());
                float ox = off != null ? off[0] : e.getKey().getX();
                float oy = off != null ? off[1] : e.getKey().getY();
                float oz = off != null ? off[2] : e.getKey().getZ();
                float[] w = localToWorld(ox, oy, oz, pos, rot);
                BlockPos dropPos = new BlockPos((int)Math.floor(w[0]), (int)Math.floor(w[1]), (int)Math.floor(w[2]));
                Block.dropResources(bs, level, dropPos, data.blockEntities.get(e.getKey()));
            }
        }
        destroyKontraktion(server, kontraId);
        return count;
    }

    // called from persistence layer to re-insert a loaded kontraktion
    public static void restoreEntry(long kontraId, KontraEntry data, float[] pos, float[] rot) {
        KONTRAS.put(kontraId, data);
        indexLogicalEntry(kontraId, data);
        WORLDS.bodyAdded(data.levelKey(), kontraId);
        BODIES.pos.put(kontraId, pos);
        BODIES.rot.put(kontraId, rot);
        pinSaveTransform(kontraId, pos, rot);
    }

    // ── session end ─────────────────────────────────────────────────────────────────
    // server stop or reload: every native world, index and ledger goes, nothing survives into the next save

    public static void clearAll() {
        KenderSyncServer.clear();
        KhysPoseSender.clear();
        // destroy Rapier worlds so the next world load starts with a clean physics state
        WORLDS.close(KoperPhysBridge::destroyWorld);
        com.koper.koper_lib.physics.body.KhysPushers.clear();
        KONTRAS.clear();
        CELLS.clear();
        DEFERRED_LOGIC_BOOTSTRAPS.get().clear();
        LOGIC_DRAIN_ACTIVE.set(false);
        LEVEL_TICKS.clear();
        RECENT_KONTRA_BREAKS.clear();
        BODIES.clear();
        BE_TICK_ERRORS.clear();
        JOINTS.clear();
        // its cooldowns are server ticks, and the next world counts from zero with the same body ids
        KhysImpactEffects.clear();
        KontraImpact.clear();
        com.koper.koper_lib.physics.grab.KhysGrab.clear();
    }

    // ── wand selections ───────────────────────────────────────────────────────

    // two point selection for worldedit-like wands. idk if players like it but kopers choice is law!
    private static final Map<UUID, BlockPos[]> TWO_POINT_SELECTIONS = new ConcurrentHashMap<>();

    public static BlockPos[] getTwoPointSelection(UUID playerUuid) {
        return TWO_POINT_SELECTIONS.computeIfAbsent(playerUuid, u -> new BlockPos[2]);
    }

    public static void clearTwoPointSelection(UUID playerUuid) {
        TWO_POINT_SELECTIONS.remove(playerUuid);
    }

    // every real world block in the cuboid spanned by a..b (inclusive) — selection wand + /koperlib physics make
    // a selection bigger than this is a typo (a corner at 0 0 0, a wand click a world away), not a
    // machine. walking it used to freeze the server for good: billions of cells, and every unloaded
    // chunk on the way got generated
    public static final long MAX_CUBOID_CELLS = 4_000_000L;

    // why a cuboid cannot be collected, in words for the player, or null when it can
    public static String cuboidProblem(ServerLevel level, BlockPos a, BlockPos b) {
        long cells = (long) (Math.abs(a.getX() - b.getX()) + 1) * (Math.abs(a.getY() - b.getY()) + 1) * (Math.abs(a.getZ() - b.getZ()) + 1);
        if (cells > MAX_CUBOID_CELLS)
            return "that selection is " + cells + " blocks, the limit is " + MAX_CUBOID_CELLS;
        int minCx = Math.min(a.getX(), b.getX()) >> 4, maxCx = Math.max(a.getX(), b.getX()) >> 4;
        int minCz = Math.min(a.getZ(), b.getZ()) >> 4, maxCz = Math.max(a.getZ(), b.getZ()) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++)
            for (int cz = minCz; cz <= maxCz; cz++)
                if (!level.hasChunk(cx, cz)) return "part of that selection is in chunks that are not loaded";
        return null;
    }

    // empty when cuboidProblem has an objection; callers that talk to a player ask it first for the reason
    public static List<BlockPos> collectCuboidBlocks(ServerLevel level, BlockPos a, BlockPos b) {
        List<BlockPos> list = new ArrayList<>();
        if (cuboidProblem(level, a, b) != null) return list;
        int minX = Math.min(a.getX(), b.getX()), maxX = Math.max(a.getX(), b.getX());
        int minY = Math.min(a.getY(), b.getY()), maxY = Math.max(a.getY(), b.getY());
        int minZ = Math.min(a.getZ(), b.getZ()), maxZ = Math.max(a.getZ(), b.getZ());
        for (int x = minX; x <= maxX; x++)
            for (int y = minY; y <= maxY; y++)
                for (int z = minZ; z <= maxZ; z++) {
                    BlockPos p = new BlockPos(x, y, z);
                    // A moving projection may overlap a tiny real part, such as a wheel over its bearing.
                    // Selection owns real blocks only, so the projection must not hide that bearing.
                    if (!realBlockState(level, p).isAir()) list.add(p);
                }
        return list;
    }

    // ── frames: world, local and grid coordinates, rotated block states ─────────────
    // one body has three coordinate systems: world, local (offsets from the body origin) and grid
    // (where its blocks live in the reserved grid region). everything converting between them is here,
    // including rotating directional block states when a body is placed back at another angle

    private static BlockState worldToLocal(long kontraId, BlockPos worldPos, KontraEntry data) {
        float[] pos = BODIES.pos.get(kontraId);
        float[] rot = BODIES.rot.get(kontraId);
        if (pos == null || rot == null) return null;
        BlockPos local = data.localAt(worldPos, pos, rot);
        return local == null ? null : data.blocks.get(local);
    }

    // world BlockPos of a kontra block from its local offset + the live transform — for light sampling
    // (KontraLight) and anything that needs the block's real host-dimension cell. null if no snapshot yet.
    public static BlockPos kontraBlockWorldPos(long id, float lx, float ly, float lz) {
        float[] pos = BODIES.pos.get(id);
        if (pos == null) return null;
        float[] rot = BODIES.rot.getOrDefault(id, new float[]{0f, 0f, 0f, 1f});
        float[] w = localToWorld(lx, ly, lz, pos, rot);
        return new BlockPos((int)Math.floor(w[0]), (int)Math.floor(w[1]), (int)Math.floor(w[2]));
    }

    public static BlockPos gridToWorld(long id, KontraEntry data, BlockPos gridPos) {
        float[] pos = BODIES.pos.get(id);
        float[] rot = BODIES.rot.get(id);
        if (pos == null || rot == null) return null;
        float[] off = data.grid(id).offsetFor(gridPos);
        float[] world = localToWorld(off[0], off[1], off[2], pos, rot);
        return BlockPos.containing(world[0], world[1], world[2]);
    }

    public static float[] cachedPos(long id) { return BODIES.pos.get(id); }
    public static float[] cachedRot(long id) { return BODIES.rot.get(id); }

    public static BlockState realBlockState(ServerLevel level, BlockPos pos) {
        var realWorld = KhysScope.REAL_WORLD_LOOKUP.enter();
        try { return level.getBlockState(pos); }
        finally { realWorld.close(); }
    }

    public static BlockEntity realBlockEntity(ServerLevel level, BlockPos pos) {
        var realWorld = KhysScope.REAL_WORLD_LOOKUP.enter();
        try { return level.getBlockEntity(pos); }
        finally { realWorld.close(); }
    }

    private static void withRealWorld(Runnable action) {
        withRealWorld(() -> { action.run(); return null; });
    }

    private static <T> T withRealWorld(java.util.function.Supplier<T> action) {
        var realWorld = KhysScope.REAL_WORLD_LOOKUP.enter();
        try { return KontraGridContext.outside(action); }
        finally { realWorld.close(); }
    }

    public static net.minecraft.core.Direction gridDirectionToWorld(long id, net.minecraft.core.Direction local) {
        float[] rot = BODIES.rot.getOrDefault(id, new float[]{0f,0f,0f,1f});
        float[] v = localToWorld(local.getStepX(), local.getStepY(), local.getStepZ(),
            new float[]{0f,0f,0f}, rot);
        return net.minecraft.core.Direction.getApproximateNearest(v[0], v[1], v[2]);
    }

    public static net.minecraft.core.Direction worldDirectionToGrid(long id, net.minecraft.core.Direction world) {
        float[] rot = BODIES.rot.getOrDefault(id, new float[]{0f,0f,0f,1f});
        float[] v = worldVectorToLocal(world.getStepX(), world.getStepY(), world.getStepZ(), rot);
        return net.minecraft.core.Direction.getApproximateNearest(v[0], v[1], v[2]);
    }

    public static BlockState stateToWorld(BlockState state, float[] rot) {
        return rotateDirectionalState(state, rot, false);
    }

    public static BlockState stateToGrid(BlockState state, float[] rot) {
        return rotateDirectionalState(state, rot, true);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static BlockState gridEditToWorld(BlockState projectedOld, BlockState actualOld,
                                             BlockState editedGrid, float[] rot) {
        BlockState world = stateToWorld(editedGrid, rot);
        if (projectedOld.getBlock() != editedGrid.getBlock() || actualOld.getBlock() != editedGrid.getBlock())
            return world;
        for (net.minecraft.world.level.block.state.properties.Property property : editedGrid.getProperties()) {
            Comparable edited = editedGrid.getValue(property);
            if (!(edited instanceof net.minecraft.core.Direction)
                    && !(edited instanceof net.minecraft.core.Direction.Axis)
                    && propertyDirection(property.getName()) == null) continue;
            if (!edited.equals(projectedOld.getValue(property))) continue;
            Comparable actual = actualOld.getValue(property);
            if (property.getPossibleValues().contains(actual)) world = world.setValue(property, actual);
        }
        return world;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState rotateDirectionalState(BlockState state, float[] rot, boolean inverse) {
        BlockState result = state;
        float[] mappedVector = STATE_ROTATION_VECTOR.get();
        for (net.minecraft.world.level.block.state.properties.Property property : state.getProperties()) {
            Comparable value = state.getValue(property);
            if (value instanceof net.minecraft.core.Direction direction) {
                net.minecraft.core.Direction mapped = nearestAllowedDirection(property, direction, rot, inverse);
                if (mapped != direction) result = result.setValue(property, mapped);
            } else if (value instanceof net.minecraft.core.Direction.Axis axis) {
                float x = axis == net.minecraft.core.Direction.Axis.X ? 1f : 0f;
                float y = axis == net.minecraft.core.Direction.Axis.Y ? 1f : 0f;
                float z = axis == net.minecraft.core.Direction.Axis.Z ? 1f : 0f;
                rotateStateVector(x, y, z, rot, inverse, mappedVector);
                net.minecraft.core.Direction.Axis mappedAxis = net.minecraft.core.Direction.getApproximateNearest(
                    mappedVector[0], mappedVector[1], mappedVector[2]).getAxis();
                if (mappedAxis != axis && property.getPossibleValues().contains(mappedAxis))
                    result = result.setValue(property, mappedAxis);
            }
        }
        java.util.EnumMap<net.minecraft.core.Direction,
            net.minecraft.world.level.block.state.properties.Property> directional =
            new java.util.EnumMap<>(net.minecraft.core.Direction.class);
        for (net.minecraft.world.level.block.state.properties.Property property : state.getProperties()) {
            net.minecraft.core.Direction named = propertyDirection(property.getName());
            if (named != null) directional.put(named, property);
        }
        if (directional.size() > 1) {
            for (var targetEntry : directional.entrySet()) {
                net.minecraft.core.Direction target = targetEntry.getKey();
                net.minecraft.world.level.block.state.properties.Property targetProperty = targetEntry.getValue();
                net.minecraft.world.level.block.state.properties.Property bestSource = null;
                float bestDot = -Float.MAX_VALUE;
                for (var sourceEntry : directional.entrySet()) {
                    net.minecraft.core.Direction source = sourceEntry.getKey();
                    float dot = rotatedStateDot(source, target, rot, inverse);
                    if (dot > bestDot) { bestDot = dot; bestSource = sourceEntry.getValue(); }
                }
                if (bestSource != null) {
                    Comparable mappedValue = state.getValue(bestSource);
                    if (targetProperty.getPossibleValues().contains(mappedValue))
                        result = result.setValue(targetProperty, mappedValue);
                }
            }
        }
        return result;
    }

    private static net.minecraft.core.Direction propertyDirection(String name) {
        return switch (name) {
            case "down" -> net.minecraft.core.Direction.DOWN;
            case "up" -> net.minecraft.core.Direction.UP;
            case "north" -> net.minecraft.core.Direction.NORTH;
            case "south" -> net.minecraft.core.Direction.SOUTH;
            case "west" -> net.minecraft.core.Direction.WEST;
            case "east" -> net.minecraft.core.Direction.EAST;
            default -> null;
        };
    }

    @SuppressWarnings("rawtypes")
    private static net.minecraft.core.Direction nearestAllowedDirection(
            net.minecraft.world.level.block.state.properties.Property property,
            net.minecraft.core.Direction direction, float[] rot, boolean inverse) {
        net.minecraft.core.Direction best = direction;
        float bestDot = -Float.MAX_VALUE;
        for (Object possible : property.getPossibleValues()) {
            if (!(possible instanceof net.minecraft.core.Direction candidate)) continue;
            float dot = rotatedStateDot(direction, candidate, rot, inverse);
            if (dot > bestDot) { bestDot = dot; best = candidate; }
        }
        return best;
    }

    private static final ThreadLocal<float[]> STATE_ROTATION_VECTOR =
        ThreadLocal.withInitial(() -> new float[3]);

    private static float rotatedStateDot(net.minecraft.core.Direction source,
                                         net.minecraft.core.Direction target,
                                         float[] rot, boolean inverse) {
        float[] mapped = STATE_ROTATION_VECTOR.get();
        rotateStateVector(source.getStepX(), source.getStepY(), source.getStepZ(), rot, inverse, mapped);
        return mapped[0] * target.getStepX() + mapped[1] * target.getStepY()
            + mapped[2] * target.getStepZ();
    }

    /**
     * Every comparison stateToWorld (or stateToGrid, inverse) and Direction.getApproximateNearest can
     * make for this rotation: for each cardinal source, how its six target dots order against each other
     * and against 0 and Float.MIN_VALUE. Two rotations with equal bits rotate every block state the same.
     * Same float expressions as rotatedStateDot, so equal bits really mean equal answers.
     */
    static long[] orientationBits(float[] rot, boolean inverse) {
        net.minecraft.core.Direction[] dirs = net.minecraft.core.Direction.values();
        long[] bits = new long[dirs.length];
        float[] m = new float[3];
        float[] dot = new float[dirs.length];
        for (int s = 0; s < dirs.length; s++) {
            var source = dirs[s];
            rotateStateVector(source.getStepX(), source.getStepY(), source.getStepZ(), rot, inverse, m);
            for (int t = 0; t < dirs.length; t++)
                dot[t] = m[0] * dirs[t].getStepX() + m[1] * dirs[t].getStepY() + m[2] * dirs[t].getStepZ();
            long b = 0;
            int k = 0;
            for (int i = 0; i < dot.length; i++) {
                for (int j = i + 1; j < dot.length; j++) {
                    if (dot[i] > dot[j]) b |= 1L << k;
                    if (dot[i] < dot[j]) b |= 1L << (k + 1);
                    k += 2;
                }
                if (dot[i] > Float.MIN_VALUE) b |= 1L << k;
                if (dot[i] > 0f) b |= 1L << (k + 1);
                if (dot[i] < 0f) b |= 1L << (k + 2);
                k += 3;
            }
            bits[s] = b;
        }
        return bits;
    }

    private static void rotateStateVector(float x, float y, float z, float[] rot,
                                          boolean inverse, float[] out) {
        float qx = inverse ? -rot[0] : rot[0];
        float qy = inverse ? -rot[1] : rot[1];
        float qz = inverse ? -rot[2] : rot[2];
        float tx = 2 * (qy * z - qz * y);
        float ty = 2 * (qz * x - qx * z);
        float tz = 2 * (qx * y - qy * x);
        out[0] = x + rot[3] * tx + qy * tz - qz * ty;
        out[1] = y + rot[3] * ty + qz * tx - qx * tz;
        out[2] = z + rot[3] * tz + qx * ty - qy * tx;
    }

    // local offset → world center
    public static float[] localToWorld(float lx, float ly, float lz, float[] pos, float[] rot) {
        float[] out = new float[3];
        localToWorld(lx, ly, lz, pos, rot, out);
        return out;
    }

    public static void localToWorld(float lx, float ly, float lz, float[] pos, float[] rot, float[] out) {
        float tx = 2*(rot[1]*lz-rot[2]*ly), ty = 2*(rot[2]*lx-rot[0]*lz), tz = 2*(rot[0]*ly-rot[1]*lx);
        float wx = lx+rot[3]*tx+rot[1]*tz-rot[2]*ty;
        float wy = ly+rot[3]*ty+rot[2]*tx-rot[0]*tz;
        float wz = lz+rot[3]*tz+rot[0]*ty-rot[1]*tx;
        out[0] = pos[0] + wx;
        out[1] = pos[1] + wy;
        out[2] = pos[2] + wz;
    }

    // world point -> body-local offset (the space blockOffsets and joint anchors live in)
    public static float[] worldToLocalPoint(float wx, float wy, float wz, float[] pos, float[] rot) {
        return worldVectorToLocal(wx-pos[0], wy-pos[1], wz-pos[2], rot);
    }

    public static float[] worldVectorToLocal(float x, float y, float z, float[] rot) {
        float iqx=-rot[0], iqy=-rot[1], iqz=-rot[2];
        float tx=2*(iqy*z-iqz*y), ty=2*(iqz*x-iqx*z), tz=2*(iqx*y-iqy*x);
        return new float[]{x+rot[3]*tx+iqy*tz-iqz*ty,
            y+rot[3]*ty+iqz*tx-iqx*tz, z+rot[3]*tz+iqx*ty-iqy*tx};
    }

    public static float[][] quaternionAxes(float[] q) {
        float x=q[0], y=q[1], z=q[2], w=q[3];
        return new float[][]{
            {1-2*(y*y+z*z), 2*(x*y+w*z), 2*(x*z-w*y)},
            {2*(x*y-w*z), 1-2*(x*x+z*z), 2*(y*z+w*x)},
            {2*(x*z+w*y), 2*(y*z-w*x), 1-2*(x*x+y*y)}
        };
    }

    public static boolean obbTouchesCell(float[] center, float[][] u, int x, int y, int z) {
        return new ObbCellTest(u).touches(center, x, y, z);
    }

    public static ObbCellTest obbCellTest(float[][] axes) { return new ObbCellTest(axes); }

    public static boolean axisAligned(float[][] axes) {
        for (int row=0; row<3; row++) {
            int cardinal=0;
            for (int column=0; column<3; column++) {
                float value=Math.abs(axes[row][column]);
                if (value > 0.999999f) cardinal++;
                else if (value > 0.000001f) return false;
            }
            if (cardinal != 1) return false;
        }
        return true;
    }

    public static final class ObbCellTest {
        private final float[] x = new float[15];
        private final float[] y = new float[15];
        private final float[] z = new float[15];
        private final float[] limit = new float[15];
        private int count;
        // which of the 15 candidate axes made it in. a near-parallel cross axis drops out below 1e-10,
        // and a pose where a different set made it in decides differently, whatever the margins say
        private int mask, tried;

        private ObbCellTest(float[][] u) {
            add(u,1,0,0); add(u,0,1,0); add(u,0,0,1);
            for (int j=0;j<3;j++) {
                float ux=u[j][0], uy=u[j][1], uz=u[j][2];
                add(u,ux,uy,uz);
                add(u,0,-uz,uy);
                add(u,uz,0,-ux);
                add(u,-uy,ux,0);
            }
        }

        public int axisMask() { return mask; }

        private void add(float[][] u, float ax, float ay, float az) {
            int bit = tried++;
            if (ax*ax+ay*ay+az*az < 1e-10f) return;
            mask |= 1 << bit;
            x[count]=ax; y[count]=ay; z[count]=az;
            float ra=.5f*(Math.abs(ax)+Math.abs(ay)+Math.abs(az));
            float rb=.5f*(Math.abs(u[0][0]*ax+u[0][1]*ay+u[0][2]*az)
                         +Math.abs(u[1][0]*ax+u[1][1]*ay+u[1][2]*az)
                         +Math.abs(u[2][0]*ax+u[2][1]*ay+u[2][2]*az));
            // Cross-product axes shrink near parallel edges; tolerance must shrink with them.
            limit[count++]=ra+rb-1e-4f*(float)Math.sqrt(ax*ax+ay*ay+az*az);
        }

        public boolean touches(float[] center, int bx, int by, int bz) {
            float dx=center[0]-(bx+.5f), dy=center[1]-(by+.5f), dz=center[2]-(bz+.5f);
            for (int i=0;i<count;i++)
                if (Math.abs(dx*x[i]+dy*y[i]+dz*z[i]) >= limit[i]) return false;
            return true;
        }

        /**
         * How far from flipping the touches() answer for this cell is: for a touching cell the smallest
         * room left under any limit, for a separated one the widest gap over one. Same floats as touches.
         */
        /**
         * slack(), or MAX_VALUE as soon as it is clear the answer is at least {@code below}: one world
         * axis already separates by that much, and a separated cell's slack is its widest gap.
         */
        public double slackBelow(float[] center, int bx, int by, int bz, double below) {
            float dx=center[0]-(bx+.5f), dy=center[1]-(by+.5f), dz=center[2]-(bz+.5f);
            // the first three axes are the world's, always in (their length is 1)
            if ((double)Math.abs(dx) - limit[0] >= below || (double)Math.abs(dy) - limit[1] >= below
                    || (double)Math.abs(dz) - limit[2] >= below) return Double.MAX_VALUE;
            return slack(center, bx, by, bz);
        }

        public double slack(float[] center, int bx, int by, int bz) {
            float dx=center[0]-(bx+.5f), dy=center[1]-(by+.5f), dz=center[2]-(bz+.5f);
            double room=Double.MAX_VALUE, gap=-1;
            for (int i=0;i<count;i++) {
                double over=(double)Math.abs(dx*x[i]+dy*y[i]+dz*z[i]) - limit[i];
                if (over >= 0) gap=Math.max(gap, over);
                else room=Math.min(room, -over);
            }
            return gap >= 0 ? gap : room;
        }
    }

    // ── levels with bodies ──────────────────────────────────────────────────────────
    // cheap guards for world code: does this level have bodies at all, which ServerLevel is a key

    // world handle for this level, but only if a kontra actually lives there — block-change relay guard
    public static long worldHandleIfKontras(ServerLevel level) {
        if (KONTRAS.isEmpty()) return -1L;
        return WORLDS.handleIfBodies(level);
    }

    public static ServerLevel findLevel(MinecraftServer server, String key) {
        if (server == null) return null;
        for (var level : server.getAllLevels()) {
            if (levelKey(level).equals(key)) return level;
        }
        return null;
    }

    /**
     * The key a saved level has now. Keys start with the world's name, and renaming the world in the
     * menu changes it: everything saved under the old name used to be dropped as "level gone". The
     * dimension part never changes, so it decides. A dimension that is gone keeps its saved key.
     */
    public static String savedLevelKey(MinecraftServer server, String saved) {
        if (server == null) return saved;
        String moved = null;
        for (var level : server.getAllLevels()) {
            String key = levelKey(level);
            if (key.equals(saved)) return saved;
            if (sameDimension(saved, level.dimension().identifier().toString())) moved = key;
        }
        return moved == null ? saved : moved;
    }

    // the world's name may hold slashes and a dimension id may too, so only the end is compared
    static boolean sameDimension(String savedKey, String dimension) {
        return savedKey.endsWith("/" + dimension);
    }

    // ── splits: one body breaking into pieces ───────────────────────────────────────
    // the engine reports a body whose blocks no longer connect; each piece becomes its own body with
    // its blocks, block entities and joints moved over

    // buf layout per event: [parent_id_lo, parent_id_hi, comp_count, (block_count, lx,ly,lz...)...]
    private static void processSplits(MinecraftServer server) {
        for (var whEntry : WORLDS.handles().entrySet()) {
            String lk = whEntry.getKey();
            long wh   = whEntry.getValue();
            if (wh <= 0) continue;

            int[] buf = KoperPhysBridge.drainSplits(wh, 16384);
            if (buf == null) continue;

            ServerLevel level = findLevel(server, lk);

            int i = 0;
            while (i + 3 <= buf.length) {
                long parentId = ((long)buf[i] & 0xFFFFFFFFL) | (((long)buf[i+1] & 0xFFFFFFFFL) << 32);
                int  compCount = buf[i+2];
                i += 3;

                // parse all block lists upfront so i always advances correctly regardless of data validity
                List<List<BlockPos>> allComps = new ArrayList<>(compCount);
                for (int c = 0; c < compCount; c++) {
                    if (i >= buf.length) break;
                    int bc = buf[i++];
                    List<BlockPos> comp = new ArrayList<>(bc);
                    for (int b = 0; b < bc && i + 2 < buf.length; b++, i += 3)
                        comp.add(new BlockPos(buf[i], buf[i+1], buf[i+2]));
                    allComps.add(comp);
                }

                KontraEntry parentData = KONTRAS.get(parentId);
                float[] parentPos = BODIES.pos.get(parentId);
                float[] parentRot = BODIES.rot.getOrDefault(parentId, new float[]{0f,0f,0f,1f});
                if (parentData == null || parentPos == null || level == null) continue;

                for (List<BlockPos> comp : allComps) {
                    int bc = comp.size();
                    if (bc == 0) continue;
                    if (splitReconnected(parentData, comp)) {
                        for (BlockPos local : comp) {
                            if (!parentData.blocks.containsKey(local)) continue;
                            float[] off = parentData.blockOffsets.get(local);
                            if (off != null) KoperPhysBridge.addBlockAtOffset(wh, parentId, off[0], off[1], off[2]);
                        }
                        parentData.invalidateSolidCells();
                        parentData.invalidateLogicCells();
                        parentData.grid(parentId).invalidateBoundaryContacts();
                        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KoperPhys] stale split {} cancelled; the grid reconnected in time", parentId);
                        continue;
                    }

                    // joints whose parent end sits on this piece go with it: the anchor belongs to whichever
                    // block lies nearest to it. left on the parent, a bearing that broke off with its piece
                    // stayed hinged to the rest of the build in thin air (owner 2026-11-20: "the two halves of
                    // the bearing just came apart" after a whole balloon came off and split the body)
                    Set<BlockPos> compSet = new HashSet<>(comp);
                    List<Long> moveJoints = new ArrayList<>();
                    for (var js : jointSpecs().entrySet()) {
                        var spec = js.getValue();
                        if (spec.a() != parentId && spec.b() != parentId || spec.a() == spec.b()) continue;
                        float[] anc = spec.a() == parentId ? spec.anchorA() : spec.anchorB();
                        BlockPos nearest = null;
                        float best = Float.MAX_VALUE;
                        for (var bo : parentData.blockOffsets.entrySet()) {
                            float[] o = bo.getValue();
                            float d = (o[0] - anc[0]) * (o[0] - anc[0]) + (o[1] - anc[1]) * (o[1] - anc[1]) + (o[2] - anc[2]) * (o[2] - anc[2]);
                            if (d < best) { best = d; nearest = bo.getKey(); }
                        }
                        if (nearest != null && compSet.contains(nearest)) moveJoints.add(js.getKey());
                    }

                    // centroid in PARENT LOCAL SPACE — avoids double rotation
                    // (if we'd convert to world first, then setTransform(parentRot) would rotate AGAIN)
                    float lcx = 0, lcy = 0, lcz = 0;
                    for (BlockPos lp : comp) {
                        float[] fOff = parentData.blockOffsets.get(lp);
                        lcx += fOff != null ? fOff[0] : lp.getX();
                        lcy += fOff != null ? fOff[1] : lp.getY();
                        lcz += fOff != null ? fOff[2] : lp.getZ();
                    }
                    lcx /= bc; lcy /= bc; lcz /= bc;
                    // new body world position = rotate local centroid by parentRot, translate by parentPos
                    float[] wc = localToWorld(lcx, lcy, lcz, parentPos, parentRot);
                    float cx = wc[0], cy = wc[1], cz = wc[2];

                    float[]       splitOffsets = new float[bc * 3];
                    int[]         blockCoords  = new int[bc * 3];
                    float[]       masses       = new float[bc];
                    int[]         stateIds     = new int[bc];
                    List<BlockState>  stateList = new ArrayList<>(bc);
                    List<BlockEntity> beList    = new ArrayList<>(bc);
                    Map<BlockPos, BlockPos> tickRemap = new LinkedHashMap<>(bc);
                    Map<BlockPos, BlockState> movedStates = new LinkedHashMap<>(bc);
                    Map<BlockPos, BlockPos> movedOrigins = new LinkedHashMap<>(bc);
                    Map<BlockPos, net.minecraft.nbt.CompoundTag> movedLocalData = new LinkedHashMap<>(bc);

                    int idx = 0;
                    for (int b = 0; b < bc; b++) {
                        BlockPos lp = comp.get(b);
                        BlockState st = parentData.blocks.get(lp);
                        if (st == null) {
                            removeLogicalCell(parentId, parentData, lp);
                            // block already gone from parent (double-break race or sync drift) — clean up, skip
                            parentData.blockEntities.remove(lp);
                            parentData.blockOffsets.remove(lp);
                            continue;
                        }
                        float[] fOff = parentData.blockOffsets.get(lp);
                        float lx = fOff != null ? fOff[0] : lp.getX();
                        float ly = fOff != null ? fOff[1] : lp.getY();
                        float lz = fOff != null ? fOff[2] : lp.getZ();
                        // offset stays in LOCAL space relative to local centroid
                        // when setTransform applies parentRot to the body, these rotate with it correctly
                        float ox = lx - lcx, oy = ly - lcy, oz = lz - lcz;
                        splitOffsets[idx*3]   = ox; splitOffsets[idx*3+1] = oy; splitOffsets[idx*3+2] = oz;
                        blockCoords[idx*3]    = Math.round(ox);
                        blockCoords[idx*3+1]  = Math.round(oy);
                        blockCoords[idx*3+2]  = Math.round(oz);
                        BlockPos newLocal = new BlockPos(blockCoords[idx*3], blockCoords[idx*3+1], blockCoords[idx*3+2]);
                        tickRemap.put(lp.immutable(), newLocal);
                        movedStates.put(lp.immutable(), st);
                        BlockPos origin = parentData.assembledFrom.remove(lp);
                        if (origin != null) movedOrigins.put(newLocal, origin);
                        net.minecraft.nbt.CompoundTag localPayload = parentData.localData.remove(lp);
                        if (localPayload != null) movedLocalData.put(newLocal, localPayload);
                        masses[idx] = KhysWeightBook.get(st).mass();
                        stateList.add(st);
                        stateIds[idx] = Block.getId(st);
                        beList.add(parentData.blockEntities.get(lp));

                        parentData.blocks.remove(lp);
                        removeLogicalCell(parentId, parentData, lp);
                        parentData.blockEntities.remove(lp);
                        parentData.blockOffsets.remove(lp);
                        idx++;
                    }
                    parentData.invalidateSolidCells();
                    parentData.invalidateLogicCells();
                    if (idx == 0) continue; // all blocks were missing, nothing to spawn
                    if (idx < bc) {
                        splitOffsets = Arrays.copyOf(splitOffsets, idx * 3);
                        blockCoords  = Arrays.copyOf(blockCoords,  idx * 3);
                        masses       = Arrays.copyOf(masses,       idx);
                        stateIds     = Arrays.copyOf(stateIds,     idx);
                        bc = idx;
                    }

                    int lightCount = 0;
                    for (BlockState st : stateList) if (st.is(LIGHT_BLOCKS)) lightCount++;

                    // splits happen inside the parent's OBB — the section cache already covers them
                    // float offsets for the same reason as assembly — no Rust-side centroid re-derivation
                    long newId = KoperPhysBridge.spawnKontraktionOffsets(wh, splitOffsets, masses, lightCount, cx, cy, cz);
                    if (newId <= 0) continue;
                    // apply parentRot — splits inherit the parent's rotation
                    KoperPhysBridge.setTransform(wh, newId, cx, cy, cz,
                        parentRot[0], parentRot[1], parentRot[2], parentRot[3]);

                    KontraEntry nd = new KontraEntry(lk, wh, stateList, splitOffsets);
                    nd.assembledFrom.putAll(movedOrigins);
                    nd.localData.putAll(movedLocalData);
                    pushMaterials(newId, nd);
                    nd.setAeroMode(parentData.aeroOverride());
                    parentData.grid(parentId).moveScheduledTicks(tickRemap, nd.grid(newId));
                    for (int b = 0; b < bc; b++) {
                        if (beList.get(b) != null) {
                            BlockPos nl = new BlockPos(blockCoords[b*3], blockCoords[b*3+1], blockCoords[b*3+2]);
                            BlockEntity be = relocateBlockEntity(beList.get(b), nd.grid(newId).toGrid(nl), stateList.get(b), level);
                            if (be != null) nd.blockEntities.put(nl, be);
                        }
                    }

                    KONTRAS.put(newId, nd);
                    indexLogicalEntry(newId, nd);
                    WORLDS.bodyAdded(nd.levelKey(), newId);
                    BODIES.pos.put(newId, new float[]{cx, cy, cz});
                    BODIES.rot.put(newId, parentRot.clone());
                    if (level != null) bootstrapGrid(level, newId, nd);
                    pushAero(newId, nd);

                    if (server != null && level != null) {
                        var render = nd.renderArrays();
                        KhysicsNetworking.broadcastSpawn(level, new KenderSpawnPayload(newId,
                            new float[]{cx,cy,cz}, parentRot.clone(), render.stateIds(), render.offsets(), render.locals(),
                            blockEntityTags(nd, level)));
                    }
                    KoperPhysicsEvents.fireSpawn(newId, nd);
                    for (long oldJoint : moveJoints) {
                        var spec = jointSpecs().get(oldJoint);
                        if (spec == null) continue;
                        boolean parentIsA = spec.a() == parentId;
                        float[] old = parentIsA ? spec.anchorA() : spec.anchorB();
                        float[] world = localToWorld(old[0], old[1], old[2], parentPos, parentRot);
                        float[] anchor = worldToLocalPoint(world[0], world[1], world[2], new float[]{cx, cy, cz}, parentRot);
                        // the child keeps the parent's rotation, so an axis written in end a's frame stays as it is
                        float[] axis = spec.axis().clone();
                        long made = parentIsA
                            ? makeJoint(newId, spec.b(), anchor[0], anchor[1], anchor[2], spec.anchorB()[0], spec.anchorB()[1], spec.anchorB()[2],
                                axis[0], axis[1], axis[2], spec.prismatic())
                            : makeJoint(spec.a(), newId, spec.anchorA()[0], spec.anchorA()[1], spec.anchorA()[2], anchor[0], anchor[1], anchor[2],
                                axis[0], axis[1], axis[2], spec.prismatic());
                        if (made <= 0) {
                            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] split {} -> {}: joint {} could not be made again on the piece that broke off, it stays on the rest", parentId, newId, oldJoint);
                            continue;
                        }
                        if (spec.limited()) setJointLimits(made, spec.limitMin(), spec.limitMax());
                        if (spec.motorForce() > 0f) setJointMotor(made, spec.motorVel(), spec.motorForce());
                        setJointTurn(made, jointTurn(oldJoint));
                        destroyJoint(oldJoint);
                        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KoperPhys] split {} -> {}: joint {} went with the piece as {}", parentId, newId, oldJoint, made);
                    }
                    KoperRec.log("body-split", () -> "parent=" + parentId + " new=" + newId + " moved=" + tickRemap.size());
                    KoperPhysicsEvents.fireSplit(parentId, newId, java.util.Collections.unmodifiableMap(tickRemap));
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[KoperPhys] split {} → {} ({} bloki)", parentId, newId, bc);

                    KontraGrid parentGrid = parentData.grid(parentId);
                    parentGrid.invalidateBoundaryContacts();
                    parentGrid.invalidateExternalCache();
                    KontraGridContext.run(parentGrid, () -> {
                        for (var moved : movedStates.entrySet())
                            level.updateNeighborsAt(parentGrid.toGrid(moved.getKey()), moved.getValue().getBlock(), (net.minecraft.world.level.redstone.Orientation)null);
                    });
                }

                // re-broadcast parent so client drops the removed blocks
                float[] pp = BODIES.pos.get(parentId);
                float[] pr = BODIES.rot.getOrDefault(parentId, new float[]{0f,0f,0f,1f});
                if (parentData.blocks.isEmpty())
                    destroyKontraktion(server, parentId);
                else if (server != null) {
                    // pp==null used to skip this entirely — the split-off blocks then stayed drawn on
                    // the parent as ghosts. send it anyway, the client just keeps its pose.
                    respawnWithNewBlocks(server, parentId, parentData, pp != null ? pp : KEEP_POSE.clone(), pr);
                    pushAero(parentId, parentData);
                    if (pp != null) refreshLogicContacts(level, parentId, parentData, pp, pr, false);
                }
            }
        }
    }

    static boolean splitReconnected(KontraEntry parent, List<BlockPos> reportedComponent) {
        Set<BlockPos> reported = new HashSet<>(reportedComponent);
        Set<BlockPos> visited = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        for (BlockPos pos : reportedComponent)
            if (parent.blocks.containsKey(pos) && visited.add(pos)) queue.add(pos);
        while (!queue.isEmpty()) {
            BlockPos pos = queue.removeFirst();
            for (int dx = -1; dx <= 1; dx++)
                for (int dy = -1; dy <= 1; dy++)
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        BlockPos neighbor = pos.offset(dx, dy, dz);
                        if (!parent.blocks.containsKey(neighbor) || !visited.add(neighbor)) continue;
                        if (!reported.contains(neighbor)) return true;
                        queue.addLast(neighbor);
                    }
        }
        return false;
    }

    // pose ledger — per-tick kontra deltas for steering/terrain lead/destroy release.
    // riding itself lives on the entities now (KontraGlue.Mind), not in here

    private static final double PILOT_CRUISE_BT = 0.80;
    private static final double PILOT_SPRINT_BT = 1.15;
    private static final double PILOT_VERTICAL_BT = 0.42;
    private static final double PILOT_HARD_BT = 1.55;
    // 2.35 was killing legit flight-stick runs mid-air ("pilot emergency stop speed/tick=2.51" =
    // the random freezes). koper decreed no speed limits — this only guards actual physics explosions,
    // clamp_runaway in rust catches the truly cursed stuff anyway
    private static final double PILOT_EMERGENCY_BT = 30.0;
    private static final double PILOT_YAW_TORQUE = 85.0;

    static long tickCount() { return tickCounter; }

    // ── piloting ────────────────────────────────────────────────────────────────────
    // helm items and the flight stick turn player input into forces on the ship they stand on

    private static boolean holdsPilotItem(Player p) {
        var held = p.getMainHandItem();
        return held.getItem() instanceof KhysicsWand || held.is(HELM);
    }

    private static float massForPilot(KontraEntry data) {
        return Math.max(1.0f, KhysWeightBook.totalMass(data.states()));
    }

    private static Vec3 bodyForward(float[] rot) {
        double qx = rot[0], qy = rot[1], qz = rot[2], qw = rot[3];
        double x = 2.0 * (qw * qy + qx * qz);
        double z = 1.0 - 2.0 * (qx * qx + qy * qy);
        Vec3 f = new Vec3(x, 0.0, z);
        return f.lengthSqr() < 1.0e-5 ? new Vec3(0, 0, 1) : f.normalize();
    }

    private static double signedYawError(Vec3 from, Vec3 to) {
        double dot = from.x * to.x + from.z * to.z;
        double crossY = from.z * to.x - from.x * to.z;
        return Math.atan2(crossY, dot);
    }

    private static final double STICK_CRUISE_BPS = 30.0;   // blocks/s
    private static final double STICK_SPRINT_BPS = 100.0;  // afterburner. no engine speed cap anymore
    private static final double STICK_LERP = 0.35;         // accel smoothing per tick

    // debug flight stick: hold it on deck and the kontra flies where you LOOK — full 3D
    // (look up + W = climb), space/shift = straight up/down, sprint = boost, no input =
    // hover brake. writes the body velocity DIRECTLY: forces got reset every physics step
    // and fought drag/aero/gravity, the result was "nic prawie sie nie dzieje". this is a
    // debug toy, it is ALLOWED to cheat.
    private static void flightStickLoop(MinecraftServer server) {
        var players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) return;
        for (ServerPlayer p : players) {
            if (!(p.getMainHandItem().getItem() instanceof KhysFlightStick)) continue;
            long kontraId = KontraGlue.mind(p).deckId;
            if (kontraId == 0L) continue;
            KontraEntry data = KONTRAS.get(kontraId);
            if (data == null) continue;
            net.minecraft.world.entity.player.Input in = p.getLastClientInput();
            if (in == null) continue;

            Vec3 look = p.getLookAngle(); // full 3D — pitch IS the climb control
            Vec3 fwd = look.lengthSqr() < 1.0e-6 ? new Vec3(0, 0, 1) : look.normalize();
            Vec3 rgt = new Vec3(-fwd.z, 0, fwd.x);
            rgt = rgt.lengthSqr() < 1.0e-4 ? new Vec3(1, 0, 0) : rgt.normalize();

            double dx = 0, dy = 0, dz = 0;
            if (in.forward())  { dx += fwd.x; dy += fwd.y; dz += fwd.z; }
            if (in.backward()) { dx -= fwd.x; dy -= fwd.y; dz -= fwd.z; }
            if (in.right())    { dx += rgt.x; dz += rgt.z; }
            if (in.left())     { dx -= rgt.x; dz -= rgt.z; }
            if (in.jump())     dy += 1.0;
            if (in.shift())    dy -= 1.0;

            // current velocity: per-tick pose delta → blocks/s
            float[] sv = getKontraVelocity(kontraId);
            double vx = (sv != null ? sv[0] : 0.0) * 20.0;
            double vy = (sv != null ? sv[1] : 0.0) * 20.0;
            double vz = (sv != null ? sv[2] : 0.0) * 20.0;

            double dl = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double target = in.sprint() ? STICK_SPRINT_BPS : STICK_CRUISE_BPS;
            double wx = 0, wy = 0, wz = 0;
            if (dl > 1.0e-4) {
                wx = dx / dl * target;
                wy = dy / dl * target;
                wz = dz / dl * target;
            } // else hover: desired zero = brake in place, gravity included

            KoperPhysBridge.setVelocity(data.worldHandle(), kontraId,
                (float)(vx + (wx - vx) * STICK_LERP),
                (float)(vy + (wy - vy) * STICK_LERP),
                (float)(vz + (wz - vz) * STICK_LERP));

            // nose follows the look yaw — torque, but beefed up: forces reset per step so
            // the old helm gain barely nudged anything
            float mass = massForPilot(data);
            float[] rot = BODIES.rot.getOrDefault(kontraId, new float[]{0f, 0f, 0f, 1f});
            Vec3 flatLook = new Vec3(fwd.x, 0, fwd.z);
            if (flatLook.lengthSqr() > 1.0e-4) {
                double yawErr = signedYawError(bodyForward(rot), flatLook.normalize());
                if (Math.abs(yawErr) > 0.025) {
                    double ty = Math.max(-1.0, Math.min(1.0, yawErr)) * mass * PILOT_YAW_TORQUE * 3.0;
                    KoperPhysBridge.applyTorque(data.worldHandle(), kontraId, 0f, (float)ty, 0f);
                }
            }
        }
    }

    // hold the physics wand (or any #koperlib:helm item) while standing on a kontraktion and your WASD
    // steers it: forward/back along where you look, A/D strafe, jump = up, sneak = down, sprint = boost.
    // reads the real client input server-side via getLastClientInput() — no client mixin, no key hacks.
    // thrust scales with ship mass so a big galleon and a dinghy accelerate about the same.
    private static void pilotShips(MinecraftServer server) {
        var players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) return;
        for (ServerPlayer p : players) {
            if (!holdsPilotItem(p)) continue;
            long kontraId = KontraGlue.mind(p).deckId;
            if (kontraId == 0L) continue;
            KontraEntry data = KONTRAS.get(kontraId);
            if (data == null) continue;

            net.minecraft.world.entity.player.Input in = p.getLastClientInput();
            // CROUCH to take the helm — while sneaking you pilot the ship and can't walk off it
            if (in == null || !in.shift()) continue;

            // lock the pilot to the ship so they can't wander — their own walking is overridden with the
            // ship's velocity (the client pins itself via pilot lock, this just kills drift)
            float[] sv = getKontraVelocity(kontraId);
            double vx = sv != null ? sv[0] : 0.0;
            double vyNow = sv != null ? sv[1] : 0.0;
            double vz = sv != null ? sv[2] : 0.0;
            double hSpeed = Math.sqrt(vx * vx + vz * vz);
            double speed = Math.sqrt(vx * vx + vyNow * vyNow + vz * vz);
            if (speed > PILOT_EMERGENCY_BT) {
                float[] pos = BODIES.pos.get(kontraId);
                float[] rot = BODIES.rot.getOrDefault(kontraId, new float[]{0f, 0f, 0f, 1f});
                if (pos != null) {
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KoperPhys] pilot emergency stop kontra {} speed/tick={}", kontraId, String.format("%.2f", speed));
                    KoperPhysBridge.setTransform(data.worldHandle(), kontraId, pos[0], pos[1], pos[2], rot[0], rot[1], rot[2], rot[3]);
                    BODIES.lastDelta.put(kontraId, new float[]{0f, 0f, 0f});
                }
                continue;
            }
            if (sv != null) p.setDeltaMovement(Vec3.ZERO); // rider is carried by anchor, not vanilla velocity

            // thrust in the player's horizontal look frame: WASD = move, jump = climb
            Vec3 look = p.getLookAngle();
            Vec3 fwd = new Vec3(look.x, 0, look.z);
            fwd = fwd.lengthSqr() < 1.0e-4 ? new Vec3(0, 0, 1) : fwd.normalize();
            Vec3 rgt = new Vec3(-fwd.z, 0, fwd.x);
            float[] rot = BODIES.rot.getOrDefault(kontraId, new float[]{0f, 0f, 0f, 1f});
            Vec3 bodyFwd = bodyForward(rot);
            double yawErr = signedYawError(bodyFwd, fwd);
            if (Math.abs(yawErr) > 0.025) {
                double ty = Math.max(-1.0, Math.min(1.0, yawErr)) * massForPilot(data) * PILOT_YAW_TORQUE;
                KoperPhysBridge.applyTorque(data.worldHandle(), kontraId, 0f, (float)ty, 0f);
            }

            double hx = 0, hz = 0, vy = 0;
            if (in.forward())  { hx += fwd.x; hz += fwd.z; }
            if (in.backward()) { hx -= fwd.x; hz -= fwd.z; }
            if (in.right())    { hx += rgt.x; hz += rgt.z; }
            if (in.left())     { hx -= rgt.x; hz -= rgt.z; }
            double hl = Math.sqrt(hx*hx + hz*hz);
            if (hl > 1.0e-4) { hx /= hl; hz /= hl; }      // no faster on the diagonal
            if (in.jump()) vy += 1;                        // sneak already = pilot, so jump-only for up

            if (hx == 0 && hz == 0 && vy == 0) continue;
            float mass  = massForPilot(data);
            double targetH = in.sprint() ? PILOT_SPRINT_BT : PILOT_CRUISE_BT;
            double desiredAlong = hx * vx + hz * vz;
            double hThrottle = hx == 0 && hz == 0 ? 0.0 : Math.max(0.0, Math.min(1.0, (targetH - desiredAlong) / Math.max(0.18, targetH)));
            if (hSpeed > PILOT_HARD_BT && desiredAlong > 0.0) hThrottle = 0.0;
            double vThrottle = vy == 0 ? 0.0 : Math.max(0.0, Math.min(1.0, (PILOT_VERTICAL_BT - vy * vyNow) / PILOT_VERTICAL_BT));
            double brake = hSpeed > PILOT_HARD_BT ? Math.min(1.0, (hSpeed - PILOT_HARD_BT) / 0.45) : 0.0;

            float th = mass * 34f;
            float tv = mass * 52f;
            float brakeForce = mass * 110f;
            KoperPhysBridge.applyForce(data.worldHandle(), kontraId,
                (float)(hx * th * hThrottle - vx * brakeForce * brake),
                (float)(vy * tv * vThrottle),
                (float)(hz * th * hThrottle - vz * brakeForce * brake));
        }
    }

    // ── pose ledger ─────────────────────────────────────────────────────────────────
    // previous poses per tick so carry and velocity have something to diff

    // per-tick pose ledger. the old velocityMatch carried every rider from HERE at 20Hz —
    // that whole circus moved into Entity.move (KontraGlue inherited motion), this just
    // remembers prev poses so getKontraVelocity has something to diff
    private static void poseLedger(MinecraftServer server) {
        for (var e : KONTRAS.entrySet()) {
            long id = e.getKey();
            float[] pos = BODIES.pos.get(id);
            if (pos == null || !Float.isFinite(pos[0]) || !Float.isFinite(pos[1]) || !Float.isFinite(pos[2])) continue;
            float[] rot = BODIES.rot.getOrDefault(id, new float[]{0f,0f,0f,1f});
            float[] prev = BODIES.prevPos.get(id);
            if (prev != null) {
                BODIES.lastDelta.put(id, new float[]{pos[0]-prev[0], pos[1]-prev[1], pos[2]-prev[2]});
            }
            float[] prevRot = BODIES.prevRot.get(id);
            if (prevRot != null) BODIES.lastPreviousRot.put(id, prevRot.clone());
            BODIES.prevPos.put(id, pos.clone());
            BODIES.prevRot.put(id, rot.clone());
        }
    }

}
