package com.koper.koper_lib.api.simu.gas;

import com.koper.koper_lib.api.simu.KoperSimu;
import com.koper.koper_lib.api.simu.core.SimuField;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Gas, smoke or oxygen in the air: a {@link SimuField} that knows the level. Air and any dry block
 * that isn't a full cube hold it, it leaks out under open sky, and it goes away with its chunk.
 *
 * <pre>{@code
 * KoperGas smoke = KoperSimu.gas(level, id("smoke"));
 * smoke.emit(bombPos, 500);
 * if (smoke.at(player.blockPosition()) > 2) cough(player);
 * // a block placed or broken next to a cloud: smoke.blockChanged(pos);
 * }</pre>
 *
 * Nothing here loads a chunk: a cell in an unloaded chunk counts as a wall, and the open-sky test
 * skips it.
 */
public final class KoperGas implements KoperSimu.ChunkAware {
    /** Fraction lost per tick by a cell under open sky, unless set otherwise. */
    public static final double DEFAULT_SKY_LOSS = 0.02;

    private final SimuField field;
    // chunks unloaded since the last tick, dropped in one pass
    private final LongOpenHashSet unloaded = new LongOpenHashSet();

    public KoperGas(SimuField.Open open, SimuField.Sink sink) {
        field = new SimuField(open).sink(sink);
    }

    /** Gas in the level's air. Server thread only, like the level. */
    public static KoperGas inLevel(ServerLevel level, double skyLoss) {
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        SimuField.Open open = p -> {
            int x = SimuField.x(p), y = SimuField.y(p), z = SimuField.z(p);
            if (level.isOutsideBuildHeight(y) || !level.hasChunk(x >> 4, z >> 4)) return false;
            at.set(x, y, z);
            var state = level.getBlockState(at);
            // water and lava push gas out, they have no collision shape to say so
            return state.getFluidState().isEmpty() && !state.isCollisionShapeFullBlock(level, at);
        };
        SimuField.Sink sink = skyLoss <= 0 ? p -> 0 : p -> {
            int x = SimuField.x(p), z = SimuField.z(p);
            if (!level.hasChunk(x >> 4, z >> 4)) return 0;
            return SimuField.y(p) >= level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) ? skyLoss : 0;
        };
        return new KoperGas(open, sink);
    }

    /** The field underneath, for rate, decay, epsilon and cell cap. */
    public SimuField field() { return field; }

    /** Adds gas at a block. False when the block can't hold it or the field is full. */
    public boolean emit(BlockPos pos, double amount) { return field.add(pos.asLong(), amount); }

    public double at(BlockPos pos) { return field.get(pos.asLong()); }

    /** A block changed: asks it again whether it holds gas. A cell that closes loses what it had (returned). */
    public double blockChanged(BlockPos pos) { return field.invalidate(pos.asLong()); }

    @Override
    public void chunkUnloaded(int chunkX, int chunkZ) {
        if (field.cellCount() > 0) unloaded.add(SimuField.chunkKey(chunkX, chunkZ));
    }

    /** Steps the gas one tick. Returns the number of cells holding any. */
    public int tick() {
        if (!unloaded.isEmpty()) {
            field.dropChunks(unloaded);
            unloaded.clear();
        }
        field.tick();
        return field.cellCount();
    }
}
