package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KoperPhys;
import com.zurrtum.create.content.trains.entity.CarriageEntityHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a carriage only gets its entity while its chunk ticks, and a grid address has no chunk at all, so a
// train on a body ran fine in the graph and simply never showed up. ask about the chunk under the body.
@Mixin(value = CarriageEntityHandler.class, remap = false)
public abstract class KontraCreateContraptionTrainActiveMixin {
    @Inject(method = "isActiveChunk", at = @At("HEAD"), cancellable = true)
    private static void koperlib$activeUnderTheBody(Level level, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (!(level instanceof ServerLevel server) || !KontraGrid.inGridRegion(pos)) return;
        KontraGrid grid = KoperPhys.gridAtLogical(server, pos);
        BlockPos world = grid == null ? null : grid.toWorldPos(pos);
        cir.setReturnValue(world != null && server.isPositionEntityTicking(world));
    }
}
