package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Create's "I changed a block, tell everyone" helper wants the real LevelChunk of the cell. For a cell
 * on a body that cell sits in the reserved grid region, so asking for its chunk GENERATES a real chunk
 * twenty million blocks out, once per placed tank, and it gets saved. Both Create call sites (the
 * contraption block move and the fluid tank's onPlace) route through here instead: no chunk, and the
 * notification goes to the grid that owns the cell.
 */
public final class KoperCreateGridNotify {
    private KoperCreateGridNotify() {}

    /** The grid owning this server cell, or null for an ordinary world cell. */
    public static KontraGrid gridAt(Level level, BlockPos pos) {
        if (!(level instanceof ServerLevel server) || !KontraGrid.inGridRegion(pos)) return null;
        KontraGrid active = KontraGridContext.active();
        if (active != null && active.entry().levelKey().equals(KoperPhys.levelKey(server))) return active;
        return KoperPhys.gridAtLogical(server, pos);
    }

    /** Neighbour/observer side of markAndNotifyBlock on a grid. setBlock already changed and published the cell. */
    public static void notifyGrid(KontraGrid grid, Level level, BlockPos pos, BlockState oldState, BlockState newState, int flags) {
        grid.finishBlockChange((ServerLevel) level, grid.toLocal(pos), oldState, newState,
            flags | Block.UPDATE_SKIP_ON_PLACE, 512);
    }
}
