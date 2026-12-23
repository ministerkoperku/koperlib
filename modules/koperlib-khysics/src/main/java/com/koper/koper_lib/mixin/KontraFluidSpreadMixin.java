package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FlowingFluid.class)
public abstract class KontraFluidSpreadMixin {
    @Inject(method = "canHoldFluid", at = @At("RETURN"), cancellable = true)
    private static void koperlib$excludeProtectedDestination(BlockGetter level, BlockPos pos, BlockState state,
                                                                Fluid fluid, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValue() && koperlib$protectedDestination(level, pos, state)) cir.setReturnValue(false);
    }

    @Inject(method = "spreadTo", at = @At("HEAD"), cancellable = true)
    private void koperlib$dontDropProtectedDestination(LevelAccessor level, BlockPos pos, BlockState state,
                                                         Direction direction, FluidState fluid, CallbackInfo ci) {
        // Vanilla drops the displaced block before it attempts the replacement.
        if (koperlib$protectedDestination(level, pos, state)) ci.cancel();
    }

    @Unique
    private static boolean koperlib$protectedDestination(BlockGetter level, BlockPos pos, BlockState state) {
        if (!(level instanceof ServerLevel server) || state.isAir()
                || state.getBlock() instanceof LiquidBlockContainer) return false;
        var grid = KontraGridContext.active();
        if (grid != null && grid.ownsGridPos(pos)) {
            BlockState owned = grid.entry().blocks.get(grid.toLocal(pos));
            return owned != null && owned.getFluidState().isEmpty();
        }
        return KoperPhys.projectedBlockContact(server, pos, state) != null;
    }
}
