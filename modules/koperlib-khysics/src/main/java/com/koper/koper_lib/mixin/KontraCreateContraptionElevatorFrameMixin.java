package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.contraptions.AbstractContraptionEntity;
import com.zurrtum.create.content.contraptions.elevator.ElevatorPulleyBlockEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// an elevator on a body measures its car against floors at grid addresses; give it the car's grid position
@Mixin(ElevatorPulleyBlockEntity.class)
public abstract class KontraCreateContraptionElevatorFrameMixin {
    @WrapOperation(method = {"tick", "lazyTick"}, at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;getY()D"))
    private double koperlib$gridY(AbstractContraptionEntity entity, Operation<Double> original) {
        return KoperCreateContraptions.frameY(entity, original.call(entity));
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;position()Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 koperlib$gridPosition(AbstractContraptionEntity entity, Operation<Vec3> original) {
        return KoperCreateContraptions.framePosition(entity, original.call(entity));
    }
}
