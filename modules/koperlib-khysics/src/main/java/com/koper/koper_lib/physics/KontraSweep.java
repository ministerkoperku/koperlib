package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Iterator;
import java.util.function.BiFunction;

/** Put on Lithium's block collision sweepers, which read chunk sections and never see a parked body. */
public interface KontraSweep {
    /** Vanilla's own sweep of the same box when a parked body stands in it, null when Lithium may go on. */
    <T> Iterator<T> koperlib$bodySweep(BiFunction<BlockPos.MutableBlockPos, VoxelShape, T> result);
}
