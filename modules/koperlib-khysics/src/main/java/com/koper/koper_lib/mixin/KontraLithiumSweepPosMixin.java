package com.koper.koper_lib.mixin;

import com.google.common.collect.AbstractIterator;
import com.koper.koper_lib.physics.KontraSweep;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

// see KontraLithiumSweepMixin
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.lithium.common.entity.movement.ChunkAwareBlockCollisionSweeperBlockPos")
public abstract class KontraLithiumSweepPosMixin extends AbstractIterator<BlockPos.MutableBlockPos> {
    @WrapMethod(method = "computeNext()Lnet/minecraft/core/BlockPos$MutableBlockPos;")
    private BlockPos.MutableBlockPos koperlib$sweepBodies(Operation<BlockPos.MutableBlockPos> original) {
        var sweep = ((KontraSweep) (Object) this).koperlib$bodySweep((pos, shape) -> pos);
        if (sweep == null) return original.call();
        return sweep.hasNext() ? sweep.next() : endOfData();
    }
}
