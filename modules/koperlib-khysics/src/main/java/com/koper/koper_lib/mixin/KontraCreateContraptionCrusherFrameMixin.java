package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateEntityFrames;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.kinetics.crusher.CrushingWheelControllerBlockEntity;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(CrushingWheelControllerBlockEntity.class)
public abstract class KontraCreateContraptionCrusherFrameMixin {
    @ModifyVariable(method = "tick", at = @At("STORE"), ordinal = 0)
    private double koperlib$centerXWithoutAnchorRounding(double original) {
        var controller = (CrushingWheelControllerBlockEntity) (Object) this;
        if (!com.koper.koper_lib.physics.KontraGrid.inGridRegion(controller.getBlockPos())) return original;
        // Create adds .5f to an integer anchor; at grid addresses the float loses the half block.
        return (controller.getBlockPos().getX() + .5
            - KoperCreateEntityFrames.position(controller.getLevel(), controller.getBlockPos(), controller.processingEntity).x) / 2;
    }

    @ModifyVariable(method = "tick", at = @At("STORE"), ordinal = 1)
    private double koperlib$centerZWithoutAnchorRounding(double original) {
        var controller = (CrushingWheelControllerBlockEntity) (Object) this;
        if (!com.koper.koper_lib.physics.KontraGrid.inGridRegion(controller.getBlockPos())) return original;
        return (controller.getBlockPos().getZ() + .5
            - KoperCreateEntityFrames.position(controller.getLevel(), controller.getBlockPos(), controller.processingEntity).z) / 2;
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/phys/AABB;intersects(Lnet/minecraft/world/phys/AABB;)Z"))
    private boolean koperlib$testPhysicalIntake(AABB entityBounds, AABB intake, Operation<Boolean> original) {
        var controller = (CrushingWheelControllerBlockEntity) (Object) this;
        return KoperCreateEntityFrames.intersects(controller.getLevel(), controller.getBlockPos(), entityBounds, intake);
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getX()D"))
    private double koperlib$localX(Entity entity, Operation<Double> original) {
        var controller = (CrushingWheelControllerBlockEntity) (Object) this;
        return KoperCreateEntityFrames.position(controller.getLevel(), controller.getBlockPos(), entity).x;
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getY()D"))
    private double koperlib$localY(Entity entity, Operation<Double> original) {
        var controller = (CrushingWheelControllerBlockEntity) (Object) this;
        return KoperCreateEntityFrames.position(controller.getLevel(), controller.getBlockPos(), entity).y;
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getZ()D"))
    private double koperlib$localZ(Entity entity, Operation<Double> original) {
        var controller = (CrushingWheelControllerBlockEntity) (Object) this;
        return KoperCreateEntityFrames.position(controller.getLevel(), controller.getBlockPos(), entity).z;
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;setDeltaMovement(Lnet/minecraft/world/phys/Vec3;)V"))
    private void koperlib$physicalIntakeMotion(Entity entity, Vec3 motion, Operation<Void> original) {
        var controller = (CrushingWheelControllerBlockEntity) (Object) this;
        original.call(entity, KoperCreateEntityFrames.vector(controller.getLevel(), controller.getBlockPos(), motion));
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;setPosRaw(DDD)V"))
    private void koperlib$physicalDamageOutput(Entity entity, double x, double y, double z, Operation<Void> original) {
        var controller = (CrushingWheelControllerBlockEntity) (Object) this;
        Vec3 world = KoperCreateEntityFrames.point(controller.getLevel(), controller.getBlockPos(), x, y, z);
        original.call(entity, world.x, world.y, world.z);
    }
}
