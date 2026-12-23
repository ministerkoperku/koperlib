package com.koper.koper_lib.physics.query;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Objects;

/** Minecraft adapter for collision reads in one body's logical frame, including real terrain. */
public final class KhysGridCollisionView {
    private final ServerLevel level;
    private final KontraGrid grid;

    public KhysGridCollisionView(ServerLevel level, KontraGrid grid) {
        this.level = Objects.requireNonNull(level);
        this.grid = Objects.requireNonNull(grid);
        if (!grid.entry().levelKey().equals(KoperPhys.levelKey(level)))
            throw new IllegalArgumentException("Collision view belongs to another dimension");
    }

    /** Own blocks take precedence; unowned cells read current terrain without the neighbor cache. */
    public BlockState stateAt(BlockPos logicalCell) {
        if (!KontraGrid.inGridRegion(logicalCell))
            throw new IllegalArgumentException("Collision query requires a logical grid cell");
        return grid.environmentState(level, logicalCell);
    }
}
