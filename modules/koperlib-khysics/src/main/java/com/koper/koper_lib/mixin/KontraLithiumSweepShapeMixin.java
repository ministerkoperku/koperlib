package com.koper.koper_lib.mixin;

import com.google.common.collect.AbstractIterator;
import com.koper.koper_lib.physics.KontraSweep;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

// see KontraLithiumSweepMixin
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.lithium.common.entity.movement.ChunkAwareBlockCollisionSweeperVoxelShape")
public abstract class KontraLithiumSweepShapeMixin extends AbstractIterator<VoxelShape> {
    @WrapMethod(method = "computeNext()Lnet/minecraft/world/phys/shapes/VoxelShape;")
    private VoxelShape koperlib$sweepBodies(Operation<VoxelShape> original) {
        var sweep = ((KontraSweep) (Object) this).koperlib$bodySweep((pos, shape) -> shape);
        if (sweep == null) return original.call();
        return sweep.hasNext() ? sweep.next() : endOfData();
    }
}
