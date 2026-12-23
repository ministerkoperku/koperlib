package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.zurrtum.create.api.behaviour.BlockEntityBehaviour;
import com.zurrtum.create.catnip.math.BlockFace;
import com.zurrtum.create.content.fluids.FlowSource;
import com.zurrtum.create.content.fluids.FluidPropagator;
import com.zurrtum.create.content.fluids.FluidTransportBehaviour;
import com.zurrtum.create.content.fluids.OpenEndedPipe;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.util.Optional;

/** Adapts Create's pipe endpoint discovery to canonical body cells without loading anchor chunks. */
public final class KoperCreateFluidSources {
    private KoperCreateFluidSources() {}

    /**
     * Where an open pipe end on a body really drains from or pours into: the world cell its output
     * sits in physically. Null when the pipe is not on a body, or the output is the body's own cell
     * (water on the deck), which Create reads through the grid like any other block.
     */
    public static BlockPos physicalOpenEnd(Level level, BlockPos pipe, BlockPos output) {
        if (!(level instanceof ServerLevel server) || !com.koper.koper_lib.physics.KontraGrid.inGridRegion(output)) return null;
        var grid = KoperPhys.gridAtLogicalExact(server, pipe);
        return grid == null ? null : grid.physicalCellOf(server, output);
    }

    /** Empty delegates ordinary world/client discovery to Create. */
    public static Optional<FlowSource> resolve(Level level, BlockPos pipe, Direction side,
                                               Optional<FlowSource> previous) {
        if (!(level instanceof ServerLevel server)) return Optional.empty();
        var grid = KoperPhys.gridAtLogicalExact(server, pipe);
        if (grid == null) return Optional.empty();
        return KontraGridContext.call(grid, () -> {
            var face = new BlockFace(pipe, side);
            // Keep Create's source kinds and open-end lifetime; only readiness comes from the body.
            if (FluidPropagator.isOpenEnd(level, pipe, side))
                return previous.filter(OpenEndedPipe.class::isInstance)
                    .or(() -> Optional.of(new OpenEndedPipe(face)));
            if (FluidPropagator.hasFluidCapability(level, face.getConnectedPos(), side.getOpposite()))
                return Optional.of(new FlowSource.FluidHandler(face));
            var transport = BlockEntityBehaviour.get(level, face.getConnectedPos(), FluidTransportBehaviour.TYPE);
            return Optional.of(transport == null ? new FlowSource.Blocked(face) : new FlowSource.OtherPipe(face));
        });
    }
}
