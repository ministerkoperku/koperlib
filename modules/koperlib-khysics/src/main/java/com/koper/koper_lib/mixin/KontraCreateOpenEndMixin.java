package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateFluidSources;
import com.koper.koper_lib.physics.KontraGridContext;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.content.fluids.OpenEndedPipe;
import com.zurrtum.create.infrastructure.fluids.FluidStack;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;

// a pump on a body with its pipe end in a lake pumped nothing: the end cell is grid storage, and an
// unowned grid cell reads as air. drain and pour run against the world cell the end physically sits
// in, outside grid context. the end is pointed there only for that one call
@Mixin(value = OpenEndedPipe.class, remap = false)
public abstract class KontraCreateOpenEndMixin {
    @Shadow private Level world;
    @Shadow @Final private BlockPos pos;
    @Shadow @Final @Mutable private BlockPos outputPos;

    @WrapMethod(method = "removeFluidFromSpace")
    private FluidStack koperlib$drainTheRealWorld(boolean simulate, Operation<FluidStack> original) {
        BlockPos physical = KoperCreateFluidSources.physicalOpenEnd(world, pos, outputPos);
        if (physical == null) return original.call(simulate);
        BlockPos grid = outputPos;
        outputPos = physical;
        try { return KontraGridContext.outside(() -> original.call(simulate)); }
        finally { outputPos = grid; }
    }

    @WrapMethod(method = "provideFluidToSpace")
    private boolean koperlib$pourIntoTheRealWorld(FluidStack fluid, boolean simulate, Operation<Boolean> original) {
        BlockPos physical = KoperCreateFluidSources.physicalOpenEnd(world, pos, outputPos);
        if (physical == null) return original.call(fluid, simulate);
        BlockPos grid = outputPos;
        outputPos = physical;
        try { return KontraGridContext.outside(() -> original.call(fluid, simulate)); }
        finally { outputPos = grid; }
    }
}
