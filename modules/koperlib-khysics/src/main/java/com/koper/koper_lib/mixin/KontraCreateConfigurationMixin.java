package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.zurrtum.create.AllHandle;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Predicate;

// every Create screen ends up here. the guard asks "is the chunk loaded" and "are you near the cell",
// and for a cell on a body both are about an address 20M blocks away, so the packet died without a word
// and the screen looked like it did nothing. same guard, but measured where the block physically is.
@Mixin(value = AllHandle.class, remap = false)
public abstract class KontraCreateConfigurationMixin {
    @Inject(method = "onBlockEntityConfiguration", at = @At("HEAD"), cancellable = true)
    private static void koperlib$configureOnBody(ServerGamePacketListenerImpl listener, BlockPos pos, int distance,
                                                 Predicate<BlockEntity> predicate, CallbackInfo ci) {
        if (!KontraGrid.inGridRegion(pos)) return;
        ci.cancel();
        ServerPlayer player = listener.player;
        ServerLevel level = player.level();
        KontraGrid grid = KoperPhys.gridAtLogicalExact(level, pos);
        if (grid == null || player.isSpectator() || !player.mayBuild()) return;
        BlockPos world = grid.toWorldPos(pos);
        if (world == null || !world.closerThan(player.blockPosition(), distance)) return;
        BlockEntity blockEntity = grid.getBlockEntity(level, pos);
        if (!KontraGridContext.call(grid, () -> predicate.test(blockEntity)) || blockEntity == null) return;
        blockEntity.setChanged();
        grid.syncBlockEntity(level, pos);
    }
}
