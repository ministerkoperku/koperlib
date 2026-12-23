package com.koper.koper_lib.api.bigblock;

import com.koper.koper_lib.KoperLib;
import com.koper.koper_lib.data.KoperBlockData;
import com.koper.koper_lib.loader.ContentRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Blocks whose model is larger than one cell.
 *
 * A big block is still one block with one item. Its shape is the model's own hitbox, from
 * kender {@code "hitbox": "model"} or hitbox bones, and every other cell that shape reaches
 * is filled with an invisible {@link KoperBigBlockPart}. The parts collide with their slice
 * of the shape, outline and pick with the whole of it, forward use, mining speed, pick block
 * and breaking to the main block, and disappear with it.
 *
 * A pack block opts in with {@code "big_block": true}; a block registered in Java calls
 * {@link #register(Block)}. Blocks registered in Java get shapes from
 * {@code KoperBlockShapes.forState} and {@code collisionForState}, which already handle big
 * blocks. Code that reacts to a clicked position, such as a use callback, resolves a part to
 * its main block with {@link #resolve(LevelReader, BlockPos)}.
 */
public final class KoperBigBlocks {
    public static final String PART_ID = "koper_lib:big_block_part";
    /** Furthest a part may sit from its main block on each axis, in cells. */
    public static final int REACH = 7;
    /** The lattice a big block's shape is snapped to: 4 px. */
    public static final double GRID = 0.25;

    /** The model's shape relative to the main cell, and every other cell it reaches with its slice. */
    public record Layout(VoxelShape shape, VoxelShape own, Map<BlockPos, VoxelShape> parts,
                         Map<BlockPos, VoxelShape> outlines) {}

    private static final Set<Block> REGISTERED = ConcurrentHashMap.newKeySet();
    // "big_block" of pack json for blocks a mod registered in java, whose json is not stored as block data
    private static final Map<Identifier, Boolean> DECLARED = new ConcurrentHashMap<>();
    private static final Map<Block, Boolean> BIG = new ConcurrentHashMap<>();
    private static final Map<BlockState, Layout> LAYOUTS = new ConcurrentHashMap<>();
    private static final Set<Block> WARNED = ConcurrentHashMap.newKeySet();
    private static Block part;

    private KoperBigBlocks() {}

    public static synchronized void init() {
        if (part != null) return;
        part = new KoperBigBlockPart(ContentRegistry.createBlockSettings(PART_ID));
        Registry.register(BuiltInRegistries.BLOCK, Identifier.parse(PART_ID), part);
    }

    public static Block part() {
        return part;
    }

    public static void register(Block block) {
        REGISTERED.add(block);
        BIG.remove(block);
    }

    public static boolean isBig(BlockState state) {
        if (state == null) return false;
        Block block = state.getBlock();
        Boolean known = BIG.get(block);
        if (known != null) return known;
        if (REGISTERED.contains(block)) {
            BIG.put(block, true);
            return true;
        }
        // a block is asked about long before its pack json is read; only an answer from the json
        // is kept, or a big block registered in java would stay small for the whole session
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        Boolean declared = DECLARED.get(id);
        KoperBlockData data = declared == null ? ContentRegistry.getBlockData(id) : null;
        if (declared == null && data == null) return false;
        boolean big = declared != null ? declared : Boolean.TRUE.equals(data.bigBlock);
        BIG.put(block, big);
        return big;
    }

    /** Pack json of a block registered in Java said {@code "big_block"}, or nothing ({@code null}). */
    public static void packDeclared(Identifier id, Boolean big) {
        if (big == null) DECLARED.remove(id);
        else DECLARED.put(id, big);
        dataChanged();
    }

    /** Block json was (re)read: answers and layouts made from the old one are dropped. */
    public static void dataChanged() {
        BIG.clear();
        LAYOUTS.clear();
    }

    public static boolean isPart(BlockState state) {
        return state != null && part != null && state.is(part);
    }

    /** Forgets computed layouts, for when models were reloaded. */
    public static void clearCache() {
        LAYOUTS.clear();
    }

    public static Layout layout(BlockState state) {
        Layout known = LAYOUTS.get(state);
        if (known != null) return known;
        Layout made = compute(state);
        // asked before the models are read (the game builds shape caches at startup): answer one
        // cell, but keep asking until the model is there
        if (made != FALLBACK) LAYOUTS.put(state, made);
        return made;
    }

    private static final Layout FALLBACK = new Layout(Shapes.block(), Shapes.block(), Map.of(), Map.of());

    private static Layout compute(BlockState state) {
        // the model's raw boxes: joining them into a shape first is the expensive part, done for
        // nothing when they are put on the lattice right after
        List<AABB> source = com.koper.koper_lib.api.core.KoperBlockShapes.boxes(state);
        VoxelShape shape = source != null ? null : com.koper.koper_lib.api.core.KoperBlockShapes.shape(state);
        if (source == null && (shape.isEmpty() || shape == Shapes.block())) {
            return FALLBACK;
        }
        // the model's own shape is every cube of it: a craftbot's 152 boxes make a voxel grid of 77 by
        // 65 by 67 coordinates, and outlining, picking or colliding with that each frame took the game
        // to 20 fps. the block gets the model on a coarse grid instead, merged into few boxes
        // a block drawn off its cell keeps the same part cells. the parts are laid out as if it stood in
        // its cell and every shape moves after: slicing the moved model would claim the cell under it,
        // which holds whatever it was offset to rest on
        Vec3 off = state.getBlock() instanceof com.koper.koper_lib.api.core.KoperStateOffset moved
                ? moved.koperStateOffset(state) : Vec3.ZERO;
        List<AABB> raw = source != null ? source : shape.toAabbs();
        if (off != Vec3.ZERO) raw = raw.stream().map(box -> box.move(-off.x, -off.y, -off.z)).toList();
        List<AABB> boxes = com.koper.koper_lib.api.core.KoperShapeLattice.coarse(raw, GRID);
        Map<BlockPos, List<AABB>> cells = new HashMap<>();
        boolean clipped = false;
        for (AABB box : boxes) {
            for (int x = (int) Math.floor(box.minX); x < Math.ceil(box.maxX); x++)
                for (int y = (int) Math.floor(box.minY); y < Math.ceil(box.maxY); y++)
                    for (int z = (int) Math.floor(box.minZ); z < Math.ceil(box.maxZ); z++) {
                        AABB slice = box.intersect(new AABB(x, y, z, x + 1, y + 1, z + 1));
                        if (slice.getXsize() < 1e-4 || slice.getYsize() < 1e-4 || slice.getZsize() < 1e-4) continue;
                        if (Math.abs(x) > REACH || Math.abs(y) > REACH || Math.abs(z) > REACH) {
                            clipped = true;
                            continue;
                        }
                        cells.computeIfAbsent(new BlockPos(x, y, z), k -> new ArrayList<>()).add(slice.move(-x, -y, -z));
                    }
        }
        if (clipped && WARNED.add(state.getBlock()))
            KoperLib.LOGGER.error("[BigBlocks] {} reaches more than {} cells from its main block, the cells past that get no part",
                    BuiltInRegistries.BLOCK.getKey(state.getBlock()), REACH);
        VoxelShape whole = union(boxes).move(off.x, off.y, off.z);
        VoxelShape own = union(cells.getOrDefault(BlockPos.ZERO, List.of())).move(off.x, off.y, off.z);
        Map<BlockPos, VoxelShape> parts = new HashMap<>();
        Map<BlockPos, VoxelShape> outlines = new HashMap<>();
        cells.forEach((offset, slices) -> {
            if (offset.equals(BlockPos.ZERO)) return;
            parts.put(offset, union(slices).move(off.x, off.y, off.z));
            // the outline a part draws is the whole block seen from that part's cell, made once here
            outlines.put(offset, whole.move(-offset.getX(), -offset.getY(), -offset.getZ()));
        });
        return new Layout(whole, own, Map.copyOf(parts), Map.copyOf(outlines));
    }

    private static VoxelShape union(List<AABB> boxes) {
        return com.koper.koper_lib.api.core.KoperShapeLattice.union(boxes);
    }

    /**
     * The main block's collision where it stands. In a world its parts collide with the rest of the
     * model, so it keeps to its own cell; where its parts are missing, as on a physics body that took
     * the block alone, it collides with the whole model.
     */
    public static VoxelShape collision(BlockState state, net.minecraft.world.level.BlockGetter level, BlockPos pos) {
        Layout layout = layout(state);
        if (layout.parts().isEmpty()) return layout.own();
        BlockPos offset = layout.parts().keySet().iterator().next();
        BlockState there = level.getBlockState(pos.offset(offset));
        boolean parts = isPart(there) && KoperBigBlockPart.main(pos.offset(offset), there).equals(pos);
        return parts ? layout.own() : layout.shape();
    }

    /** The main block's position for a part, or {@code pos} itself for anything else. */
    public static BlockPos resolve(LevelReader level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (!isPart(state)) return pos;
        BlockPos main = KoperBigBlockPart.main(pos, state);
        return isBig(level.getBlockState(main)) ? main : pos;
    }

    /** Whether every cell the block would reach is free, before it is placed. */
    public static boolean canPlace(LevelReader level, BlockPos pos, BlockState state) {
        if (!isBig(state)) return true;
        for (BlockPos offset : layout(state).parts().keySet()) {
            BlockState there = level.getBlockState(pos.offset(offset));
            if (!there.canBeReplaced()) return false;
        }
        return level.isUnobstructed(null, layout(state).shape().move(pos));
    }

    // the main block landed: put a part in every other cell it reaches. a state change that keeps
    // the same layout (a lit flag) leaves the parts alone, a turn moves them
    public static void placed(Level level, BlockPos pos, BlockState state, BlockState old) {
        if (level.isClientSide() || !isBig(state)) return;
        Layout layout = layout(state);
        // by the time a world places blocks the models are read, so no model shape now is a real fault
        if (layout == FALLBACK && WARNED.add(state.getBlock()))
            KoperLib.LOGGER.error("[BigBlocks] {} is a big block but has no model shape, so it stays one cell. "
                    + "Big blocks need kender \"hitbox\": \"model\" or hitbox bones, and the Kodel module",
                    BuiltInRegistries.BLOCK.getKey(state.getBlock()));
        if (old.is(state.getBlock())) {
            Layout before = layout(old);
            if (before.parts().keySet().equals(layout.parts().keySet())) return;
            clear(level, pos, old);
        }
        List<BlockPos> blocked = new ArrayList<>();
        for (BlockPos offset : layout.parts().keySet()) {
            BlockPos at = pos.offset(offset);
            BlockState there = level.getBlockState(at);
            if (isPart(there) && KoperBigBlockPart.main(at, there).equals(pos)) continue;
            if (!there.canBeReplaced()) {
                blocked.add(at);
                continue;
            }
            level.setBlock(at, KoperBigBlockPart.pointingAt(offset), Block.UPDATE_ALL);
        }
        if (!blocked.isEmpty())
            KoperLib.LOGGER.warn("[BigBlocks] {} at {} was set where {} of its cells are taken ({}...), those cells have no part",
                    BuiltInRegistries.BLOCK.getKey(state.getBlock()), pos, blocked.size(), blocked.getFirst());
    }

    // the main block left: its parts go with it
    public static void removed(Level level, BlockPos pos, BlockState state) {
        if (level.isClientSide() || !isBig(state)) return;
        clear(level, pos, state);
    }

    private static void clear(Level level, BlockPos pos, BlockState state) {
        for (BlockPos offset : layout(state).parts().keySet()) {
            BlockPos at = pos.offset(offset);
            BlockState there = level.getBlockState(at);
            if (isPart(there) && KoperBigBlockPart.main(at, there).equals(pos))
                level.setBlock(at, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
    }
}
