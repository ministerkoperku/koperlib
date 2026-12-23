package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateFluidSources;
import com.zurrtum.create.content.fluids.FlowSource;
import com.zurrtum.create.content.fluids.PipeConnection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

@Mixin(value = PipeConnection.class, remap = false)
public abstract class KontraCreateContraptionFluidSourceMixin {
    @Shadow public Direction side;
    @Shadow Optional<FlowSource> source;
    @Shadow Optional<FlowSource> previousSource;

    @Inject(method = "determineSource", at = @At("HEAD"), cancellable = true)
    private void koperlib$resolveBodyEndpoint(Level level, BlockPos pipe, CallbackInfoReturnable<Boolean> cir) {
        var resolved = KoperCreateFluidSources.resolve(level, pipe, side, previousSource);
        if (resolved.isPresent()) {
            source = resolved;
            cir.setReturnValue(true);
        }
    }
}
