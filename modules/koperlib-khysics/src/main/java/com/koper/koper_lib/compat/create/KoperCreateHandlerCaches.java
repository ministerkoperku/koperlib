package com.koper.koper_lib.compat.create;

import com.zurrtum.create.foundation.fluid.FluidHelper;

/**
 * Create's pipes keep the handler of the block they face in a per position cache, and only LevelChunk
 * drops it, when a block entity comes or goes. A tank that turns into a boiler and back keeps its block
 * entity but swaps that handler, so the pipes went on feeding the old one (KontraCreateTankHandlerMixin
 * drops the cache). Also: tanks and vaults moved onto a body are made to notice the move.
 */
public final class KoperCreateHandlerCaches {
    private KoperCreateHandlerCaches() {}

    public static void init() {
        com.koper.koper_lib.physics.KoperPhys.RELOCATION_FIXERS.add(KoperCreateHandlerCaches::rememberWhereItWas);
    }

    // a tank or vault spots being moved when its saved LastKnownPos differs from where it ticks, then
    // splits and re-forms its multiblock around the new cells. one built and assembled in the same tick
    // never saved that position: on the body it took the grid cell as known and its upper parts kept
    // following a controller back in the world, so a tank swapped later never joined them again
    private static void rememberWhereItWas(net.minecraft.world.level.block.entity.BlockEntity oldBe, net.minecraft.nbt.CompoundTag tag) {
        if (oldBe instanceof com.zurrtum.create.foundation.blockEntity.IMultiBlockEntityContainer && !tag.contains("LastKnownPos"))
            tag.store("LastKnownPos", net.minecraft.core.BlockPos.CODEC, oldBe.getBlockPos());
    }

    public static void invalidate(net.minecraft.core.BlockPos pos) {
        FluidHelper.invalidateInventoryCache(pos);
    }
}
