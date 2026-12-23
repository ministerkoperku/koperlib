package com.koper.koper_lib.physics;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

// event bus for fullpacks + other mods — register listeners here, fired by KoperPhys
// CopyOnWriteArrayList: safe for concurrent iterate + rare add/remove
public final class KoperPhysicsEvents {
    // the bodies were just written, with the world or on the way out. whatever a mod keeps about bodies, or holds
    // instead of them, belongs in the same save: written at any other time a crash finds the two disagreeing
    @FunctionalInterface public interface SaveHook { void onSaved(net.minecraft.server.MinecraftServer server); }
    public static final java.util.List<SaveHook> ON_BODIES_SAVED = new java.util.concurrent.CopyOnWriteArrayList<>();

    static void fireBodiesSaved(net.minecraft.server.MinecraftServer server) {
        for (SaveHook hook : ON_BODIES_SAVED) {
            try { hook.onSaved(server); }
            catch (Throwable broken) { com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] a save hook threw", broken); }
        }
    }


    private KoperPhysicsEvents() {}

    @FunctionalInterface public interface KontraTick     { void tick(long id, float[] pos, float[] rot, float[] vel); }
    @FunctionalInterface public interface BlockBreakHook { void onBreak(long id, net.minecraft.core.BlockPos local, net.minecraft.world.level.block.state.BlockState state); }
    @FunctionalInterface public interface BlockPlaceHook { void onPlace(long id, net.minecraft.core.BlockPos local, net.minecraft.world.level.block.state.BlockState state); }
    // fired when connectivity carved a child kontra off a parent. remap = parent-local -> child-local
    // for every block that moved; addon connection graphs re-key their nodes off this
    @FunctionalInterface public interface SplitHook      { void onSplit(long parentId, long childId, java.util.Map<net.minecraft.core.BlockPos, net.minecraft.core.BlockPos> remap); }
    // fired when a whole kontra was poured into another (a weld). blocks = absorbed-local -> kept-local
    // for every block that moved, joints = old joint id -> the joint that replaced it on the kept body.
    // runs BEFORE the absorbed body is destroyed, so per-body state can move over first
    @FunctionalInterface public interface MergeHook      { void onMerge(long keptId, long absorbedId, java.util.Map<net.minecraft.core.BlockPos, net.minecraft.core.BlockPos> blocks, java.util.Map<Long, Long> joints); }
    // a weld puts a block of the absorbed body on a cell the kept body already holds. a cell that is only
    // partly filled (loose pieces, half a cell each, meeting between two plates) can take the other one in.
    // turn = the snapped quarter turn, column j is where the absorbed body's axis j points in the kept frame.
    // shift = absorbed cell centre minus kept cell centre, kept-local blocks. return the kept cell's local
    // data with the absorbed cell folded in, or null = not mine / does not fit. runs BEFORE anything
    // changes, so no side effects: the merge may still be refused after this
    // a block turned by a quarter turn (a weld, a carried machine). the engine turns every Direction and
    // Axis property; a block keeping an offset of its own in other properties (a part sitting off its cell
    // middle) turns that here. original = before, turned = with the directions already turned
    @FunctionalInterface public interface TurnStateHook {
        net.minecraft.world.level.block.state.BlockState turn(net.minecraft.world.level.block.state.BlockState original,
                                                             net.minecraft.world.level.block.state.BlockState turned, int[][] turn);
    }
    @FunctionalInterface public interface MergeFoldHook {
        net.minecraft.nbt.CompoundTag fold(KontraEntry kept, net.minecraft.core.BlockPos keptCell,
                                           KontraEntry absorbed, net.minecraft.core.BlockPos absorbedCell,
                                           int[][] turn, float[] shift);
    }
    // player right-clicked block `local` on a live kontra. return true = you ate the click,
    // vanilla use never runs (seats, connectors, gear switches live here)
    @FunctionalInterface public interface GridUseHook    { boolean onUse(net.minecraft.server.level.ServerPlayer player, long id, net.minecraft.core.BlockPos local, net.minecraft.world.level.block.state.BlockState state); }
    // player is about to punch out block `local`. return true = cancel the break entirely
    @FunctionalInterface public interface GridAttackHook { boolean onAttack(net.minecraft.server.level.ServerPlayer player, long id, net.minecraft.core.BlockPos local, net.minecraft.world.level.block.state.BlockState state); }
    public record GridHit(long kontraId, net.minecraft.core.BlockPos local,
                          net.minecraft.world.level.block.state.BlockState state,
                          net.minecraft.world.level.block.entity.BlockEntity blockEntity,
                          net.minecraft.core.Direction face,
                          float hitX, float hitY, float hitZ,
                          KontraGrid grid, KontraEntry entry,
                          net.minecraft.world.phys.Vec3 worldPoint,
                          net.minecraft.core.Direction worldFace,
                          net.minecraft.world.phys.Vec3 bodyPosition,
                          float bodyRotX, float bodyRotY, float bodyRotZ, float bodyRotW,
                          net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension) {
        public GridHit(long kontraId, net.minecraft.core.BlockPos local,
                       net.minecraft.world.level.block.state.BlockState state,
                       net.minecraft.world.level.block.entity.BlockEntity blockEntity,
                       net.minecraft.core.Direction face,
                       float hitX, float hitY, float hitZ,
                       KontraGrid grid, KontraEntry entry) {
            this(kontraId, local, state, blockEntity, face, hitX, hitY, hitZ, grid, entry,
                net.minecraft.world.phys.Vec3.ZERO, face, net.minecraft.world.phys.Vec3.ZERO,
                0f, 0f, 0f, 1f, null);
        }

        public net.minecraft.core.BlockPos logicalPos() {
            return grid.toGrid(local);
        }

        public net.minecraft.world.phys.Vec3 blockPoint() {
            return new net.minecraft.world.phys.Vec3(hitX + 0.5, hitY + 0.5, hitZ + 0.5);
        }
    }
    @FunctionalInterface public interface DetailedGridUseHook {
        boolean onUse(net.minecraft.server.level.ServerPlayer player, GridHit hit);
    }
    @FunctionalInterface public interface DetailedGridAttackHook {
        boolean onAttack(net.minecraft.server.level.ServerPlayer player, GridHit hit);
    }

    /**
     * One physical collision above the engine's impact speed threshold.
     * {@code bodyA} and {@code bodyB} are positive kontra ids, negative ragdoll ids, or 0 for terrain.
     */
    public record BodyImpact(
            net.minecraft.server.level.ServerLevel level,
            long bodyA,
            long bodyB,
            net.minecraft.world.phys.Vec3 worldPoint,
            net.minecraft.world.phys.Vec3 normal,
            float impulse,
            float speed,
            net.minecraft.core.BlockPos localA,
            net.minecraft.world.level.block.state.BlockState stateA,
            net.minecraft.core.BlockPos posB,
            net.minecraft.world.level.block.state.BlockState stateB,
            net.minecraft.world.entity.LivingEntity ragdollA,
            net.minecraft.world.entity.LivingEntity ragdollB) {
        public boolean isTerrainImpact() { return bodyB == 0L; }
    }

    @FunctionalInterface public interface BodyImpactHook {
        void onImpact(BodyImpact impact);
    }
    public static final List<BodyImpactHook> ON_BODY_IMPACT = new CopyOnWriteArrayList<>();

    // ANY block on a live kontra changed: placed (old is air), broken (new is air), swapped, or just a
    // state flip — a lever, a powered anchor, a filled tank. the one hook to keep per-block counts
    // honest without re-sweeping the hull on a timer
    @FunctionalInterface public interface BlockChangeHook {
        void onChange(long id, net.minecraft.core.BlockPos local,
                      net.minecraft.world.level.block.state.BlockState oldState,
                      net.minecraft.world.level.block.state.BlockState newState);
    }
    public static final List<BlockChangeHook>                   ON_BLOCK_CHANGE = new CopyOnWriteArrayList<>();
    public static final List<TurnStateHook>                     ON_TURN_STATE = new CopyOnWriteArrayList<>();
    // a cell's local data keeps places inside the cell (micro pieces) in the block's own frame: a cell moved
    // into a body turned against its own gets them turned too. null = not mine
    @FunctionalInterface public interface TurnDataHook {
        net.minecraft.nbt.CompoundTag turn(net.minecraft.world.level.block.state.BlockState original,
                                           net.minecraft.nbt.CompoundTag localData, int[][] turn);
    }
    public static final List<TurnDataHook>                      ON_TURN_DATA = new CopyOnWriteArrayList<>();

    public static final List<BiConsumer<Long, KontraEntry>> ON_SPAWN       = new CopyOnWriteArrayList<>();
    public static final List<Consumer<Long>>                    ON_DESTROY     = new CopyOnWriteArrayList<>();
    // a joint going away, by its id. fired before it is forgotten, so jointSpecs() still has it
    public static final List<Consumer<Long>>                    ON_JOINT_DESTROY = new CopyOnWriteArrayList<>();
    public static final List<KontraTick>                        ON_TICK        = new CopyOnWriteArrayList<>();
    public static final List<BlockBreakHook>                    ON_BLOCK_BREAK = new CopyOnWriteArrayList<>();
    public static final List<BlockPlaceHook>                    ON_BLOCK_PLACE = new CopyOnWriteArrayList<>();
    public static final List<SplitHook>                         ON_SPLIT       = new CopyOnWriteArrayList<>();
    public static final List<MergeHook>                         ON_MERGE       = new CopyOnWriteArrayList<>();
    public static final List<MergeFoldHook>                     ON_MERGE_FOLD  = new CopyOnWriteArrayList<>();
    public static final List<GridUseHook>                       ON_GRID_USE    = new CopyOnWriteArrayList<>();
    public static final List<GridAttackHook>                    ON_GRID_ATTACK = new CopyOnWriteArrayList<>();
    public static final List<DetailedGridUseHook>               ON_DETAILED_GRID_USE = new CopyOnWriteArrayList<>();
    public static final List<DetailedGridAttackHook>            ON_DETAILED_GRID_ATTACK = new CopyOnWriteArrayList<>();
    // pick block (middle click) on a body cell. the block's own getCloneItemStack only knows the cell; a
    // cell holding several things (a micro grid) needs the exact point. null = not mine, ask the next one
    @FunctionalInterface public interface GridPickHook {
        net.minecraft.world.item.ItemStack onPick(net.minecraft.server.level.ServerPlayer player, GridHit hit);
    }
    public static final List<GridPickHook>                      ON_GRID_PICK = new CopyOnWriteArrayList<>();

    public static net.minecraft.world.item.ItemStack fireGridPick(net.minecraft.server.level.ServerPlayer player, GridHit hit) {
        for (var l : ON_GRID_PICK) {
            try {
                var stack = l.onPick(player, hit);
                if (stack != null) return stack;
            } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] grid pick hook failed at kontra {} local {}, pick falls back to the block's own item",
                    hit.kontraId(), hit.local(), error);
            }
        }
        return null;
    }
    // a kontra came back from kontras.bin under a NEW id — addons re-key their vehicle data off this
    // A joint anchored to the WORLD (b == 0) is a gameplay attachment: a bearing plate, a lift rail.
    // Physics has no idea whether the block that justified it still stands, and reviving one blind
    // nails its body to a point in mid air forever — the "it spawned and now it levitates" bug.
    // So on load we ask whoever created them. No listeners = old behaviour, revive everything.
    @FunctionalInterface public interface WorldJointClaim {
        boolean claims(net.minecraft.server.level.ServerLevel level,
                       float[] anchor, float[] axis, boolean prismatic);
    }
    public static final List<WorldJointClaim> WORLD_JOINT_CLAIM = new CopyOnWriteArrayList<>();

    public static boolean worldJointClaimed(net.minecraft.server.level.ServerLevel level,
                                            float[] anchor, float[] axis, boolean prismatic) {
        if (WORLD_JOINT_CLAIM.isEmpty() || level == null) return true;
        for (WorldJointClaim claim : WORLD_JOINT_CLAIM) {
            try {
                if (claim.claims(level, anchor, axis, prismatic)) return true;
            } catch (Throwable error) { failed("WORLD_JOINT_CLAIM", claim, error); }
        }
        return false;
    }

    @FunctionalInterface public interface RestoreHook { void onRestore(long savedId, long newId); }
    public static final List<RestoreHook>                       ON_RESTORE     = new CopyOnWriteArrayList<>();
    @FunctionalInterface public interface TransferHook {
        void onTransfer(java.util.Map<Long, Long> bodies,
                        net.minecraft.server.level.ServerLevel from,
                        net.minecraft.server.level.ServerLevel to);
    }
    public static final List<TransferHook>                      ON_TRANSFER    = new CopyOnWriteArrayList<>();

    public static void fireBlockChange(long id, net.minecraft.core.BlockPos local,
                                       net.minecraft.world.level.block.state.BlockState oldState,
                                       net.minecraft.world.level.block.state.BlockState newState) {
        for (var l : ON_BLOCK_CHANGE) { try { l.onChange(id, local, oldState, newState); } catch (Throwable error) { failed("ON_BLOCK_CHANGE", l, error); } }
    }
    public static void fireSpawn(long id, KontraEntry data) {
        for (var l : ON_SPAWN) { try { l.accept(id, data); } catch (Throwable error) { failed("ON_SPAWN", l, error); } }
    }
    // "fold everything that hangs off this body back into its grid": attachments that keep blocks
    // outside the grid (Create contraptions) disassemble into it, so a capture sees every block
    public static final List<java.util.function.BiConsumer<net.minecraft.server.MinecraftServer, Long>> ON_SETTLE = new CopyOnWriteArrayList<>();

    public static void fireSettle(net.minecraft.server.MinecraftServer server, long id) {
        for (var l : ON_SETTLE) { try { l.accept(server, id); } catch (Throwable error) { failed("ON_SETTLE", l, error); } }
    }

    // world blocks were just lifted into a new body (makeKontraktion only: not a restore from a save,
    // not a split). entry.assembledFrom maps body-local -> the world cell each block came from
    @FunctionalInterface public interface LiftFromWorldHook {
        void onLift(net.minecraft.server.level.ServerLevel level, long id, KontraEntry entry);
    }
    public static final List<LiftFromWorldHook> ON_LIFT_FROM_WORLD = new CopyOnWriteArrayList<>();

    public static void fireLiftFromWorld(net.minecraft.server.level.ServerLevel level, long id, KontraEntry entry) {
        for (var l : ON_LIFT_FROM_WORLD) {
            try { l.onLift(level, id, entry); } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] lift-from-world hook failed for kontra {}, what it should have taken along (glue etc.) stayed in the world", id, error);
            }
        }
    }

    // a body was written back into the world as plain blocks. placed = body-local -> world cell for
    // every block that landed. fired AFTER the body is gone, so anything the listener puts in the
    // world (glue, markers) is not caught by the dying body again
    @FunctionalInterface public interface ReturnToWorldHook {
        void onReturn(net.minecraft.server.level.ServerLevel level, long id, KontraEntry entry,
                      java.util.Map<net.minecraft.core.BlockPos, net.minecraft.core.BlockPos> placed);
    }
    public static final List<ReturnToWorldHook> ON_RETURN_TO_WORLD = new CopyOnWriteArrayList<>();

    public static void fireReturnToWorld(net.minecraft.server.level.ServerLevel level, long id, KontraEntry entry,
                                         java.util.Map<net.minecraft.core.BlockPos, net.minecraft.core.BlockPos> placed) {
        for (var l : ON_RETURN_TO_WORLD) {
            try { l.onReturn(level, id, entry, placed); } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] return-to-world hook failed for kontra {}, what it carried over (glue etc.) is lost", id, error);
            }
        }
    }

    public static void fireDestroy(long id) {
        for (var l : ON_DESTROY) { try { l.accept(id); } catch (Throwable error) { failed("ON_DESTROY", l, error); } }
    }
    public static void fireTick(long id, float[] pos, float[] rot, float[] vel) {
        for (var l : ON_TICK) { try { l.tick(id, pos, rot, vel); } catch (Throwable error) { failed("ON_TICK", l, error); } }
    }
    public static void fireBlockBreak(long id, net.minecraft.core.BlockPos local, net.minecraft.world.level.block.state.BlockState state) {
        for (var l : ON_BLOCK_BREAK) { try { l.onBreak(id, local, state); } catch (Throwable error) { failed("ON_BLOCK_BREAK", l, error); } }
    }
    public static void fireBlockPlace(long id, net.minecraft.core.BlockPos local, net.minecraft.world.level.block.state.BlockState state) {
        for (var l : ON_BLOCK_PLACE) { try { l.onPlace(id, local, state); } catch (Throwable error) { failed("ON_BLOCK_PLACE", l, error); } }
    }
    public static void fireSplit(long parentId, long childId, java.util.Map<net.minecraft.core.BlockPos, net.minecraft.core.BlockPos> remap) {
        for (var l : ON_SPLIT) { try { l.onSplit(parentId, childId, remap); } catch (Throwable error) { failed("ON_SPLIT", l, error); } }
    }
    // first hook that folds wins. a hook that throws is logged and counts as "does not fit", so the weld
    // is refused loudly instead of half done
    public static net.minecraft.nbt.CompoundTag fireMergeFold(KontraEntry kept, net.minecraft.core.BlockPos keptCell,
                                                              KontraEntry absorbed, net.minecraft.core.BlockPos absorbedCell,
                                                              int[][] turn, float[] shift) {
        for (var l : ON_MERGE_FOLD) {
            try {
                var folded = l.fold(kept, keptCell, absorbed, absorbedCell, turn, shift);
                if (folded != null) return folded;
            } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] merge fold hook failed for cell {} onto {}, the weld is refused", absorbedCell, keptCell, error);
            }
        }
        return null;
    }
    public static void fireMerge(long keptId, long absorbedId, java.util.Map<net.minecraft.core.BlockPos, net.minecraft.core.BlockPos> blocks, java.util.Map<Long, Long> joints) {
        for (var l : ON_MERGE) {
            try { l.onMerge(keptId, absorbedId, blocks, joints); }
            catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] merge hook failed for {} -> {}: state of the welded body may be stale", absorbedId, keptId, error);
            }
        }
    }
    // true = somebody consumed the click, skip vanilla use
    public static boolean fireGridUse(net.minecraft.server.level.ServerPlayer player, long id, net.minecraft.core.BlockPos local, net.minecraft.world.level.block.state.BlockState state) {
        for (var l : ON_GRID_USE) {
            try {
                if (l.onUse(player, id, local, state)) return true;
            } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] grid use hook failed at kontra {} local {}", id, local, error);
            }
        }
        return false;
    }
    // true = somebody cancelled the break
    public static boolean fireGridAttack(net.minecraft.server.level.ServerPlayer player, long id, net.minecraft.core.BlockPos local, net.minecraft.world.level.block.state.BlockState state) {
        for (var l : ON_GRID_ATTACK) {
            try {
                if (l.onAttack(player, id, local, state)) return true;
            } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] grid attack hook failed at kontra {} local {}", id, local, error);
            }
        }
        return false;
    }
    public static boolean fireDetailedGridUse(net.minecraft.server.level.ServerPlayer player, GridHit hit) {
        for (var l : ON_DETAILED_GRID_USE) {
            try {
                if (l.onUse(player, hit)) return true;
            } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] detailed grid use hook failed at kontra {} local {}",
                    hit.kontraId(), hit.local(), error);
            }
        }
        return false;
    }
    public static boolean fireDetailedGridAttack(net.minecraft.server.level.ServerPlayer player, GridHit hit) {
        for (var l : ON_DETAILED_GRID_ATTACK) {
            try {
                if (l.onAttack(player, hit)) return true;
            } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[KoperPhys] detailed grid attack hook failed at kontra {} local {}",
                    hit.kontraId(), hit.local(), error);
            }
        }
        return false;
    }
    // one broken hook must not stop the others, and it says so once instead of every tick
    private static final java.util.Set<String> FAILED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void failed(String event, Object hook, Throwable error) {
        if (FAILED.add(event + hook.getClass().getName()))
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPhys] {} of {} does not work, it threw:", event, hook.getClass().getName(), error);
    }

    public static void fireBodyImpact(BodyImpact impact) {
        for (var l : ON_BODY_IMPACT) {
            try { l.onImpact(impact); } catch (Throwable error) { failed("ON_BODY_IMPACT", l, error); }
        }
    }

    public static void fireRestore(long savedId, long newId) {
        for (var l : ON_RESTORE) { try { l.onRestore(savedId, newId); } catch (Throwable error) { failed("ON_RESTORE", l, error); } }
    }
    public static void fireTransfer(java.util.Map<Long, Long> bodies,
                                    net.minecraft.server.level.ServerLevel from,
                                    net.minecraft.server.level.ServerLevel to) {
        for (var l : ON_TRANSFER) {
            try { l.onTransfer(bodies, from, to); } catch (Throwable error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Khysics] assembly transferred but an addon remap failed: {}", bodies, error);
            }
        }
    }
}
