package com.koper.koper_lib.api.simu;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;

import java.util.function.Function;

/**
 * Block place/break glue: turns a block into a node and links it to the neighbours that face it.
 * The block lookup is a function so the same code serves the world and a body's grid.
 *
 * <pre>{@code
 * SimuBlocks.Rules rules = state -> state.is(MY_PIPE) ? new SimuBlocks.Spec(1000, 250, faces(state)) : null;
 * // onPlace:
 * SimuBlocks.place(pipes.keyed(), SimuKey.world(pos), state, level::getBlockState, rules, 0.05);
 * // onRemove:
 * double spilled = SimuBlocks.remove(pipes.keyed(), SimuKey.world(pos));
 * }</pre>
 */
public final class SimuBlocks {
    /** What a block is in the network. {@code faces} is a bit per {@link Direction#get3DDataValue()}. */
    public record Spec(double capacity, double conductance, int faces) {
        public static final int ALL_FACES = 0b111111;
        public boolean opens(Direction d) { return (faces & (1 << d.get3DDataValue())) != 0; }
    }

    /** Null when the state is not part of this network. */
    @FunctionalInterface
    public interface Rules { Spec spec(BlockState state); }

    private static final Direction[] DIRECTIONS = Direction.values();

    private SimuBlocks() {}

    public static int faces(Direction... open) {
        int mask = 0;
        for (Direction d : open) mask |= 1 << d.get3DDataValue();
        return mask;
    }

    /**
     * Adds or refreshes the node at {@code key} and (re)links it to its six neighbours. Two blocks
     * link when both open the shared face; the edge takes the smaller conductance. Returns false
     * when the state is not a node; an old node there is then removed and its amount dropped, so
     * call {@link #remove} first when the contents should spill.
     */
    public static boolean place(SimuKeyedNetwork<SimuKey> net, SimuKey key, BlockState state,
                                Function<BlockPos, BlockState> lookup, Rules rules, double headPerBlock) {
        Spec spec = rules.spec(state);
        if (spec == null) {
            net.remove(key);
            return false;
        }
        net.put(key, spec.capacity(), key.y() * headPerBlock);
        BlockPos at = key.blockPos();
        for (Direction d : DIRECTIONS) {
            SimuKey other = key.relative(d);
            if (!net.contains(other)) continue;
            Spec there = spec.opens(d) ? rules.spec(lookup.apply(at.relative(d))) : null;
            if (there != null && there.opens(d.getOpposite()))
                net.connect(key, other, Math.min(spec.conductance(), there.conductance()));
            else
                net.disconnect(key, other); // a rotated pipe stops facing its old neighbour
        }
        return true;
    }

    /** A broken block: returns its contents, for the caller to spill or burst. */
    public static double remove(SimuKeyedNetwork<SimuKey> net, SimuKey key) {
        return net.remove(key);
    }
}
