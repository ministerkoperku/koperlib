package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateEntityFrames;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.kinetics.fan.AirCurrent;
import com.zurrtum.create.content.kinetics.fan.IAirCurrentSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = AirCurrent.class, remap = false)
public abstract class KontraCreateContraptionFanFrameMixin {
    @Shadow @Final public IAirCurrentSource source;

    @WrapOperation(method = "tickAffectedEntities", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/phys/AABB;intersects(Lnet/minecraft/world/phys/AABB;)Z"))
    private boolean koperlib$physicalAirflowBounds(AABB entityBounds, AABB airflow, Operation<Boolean> original) {
        if (airflow.minX >= airflow.maxX || airflow.minY >= airflow.maxY || airflow.minZ >= airflow.maxZ) return false;
        return KoperCreateEntityFrames.intersects(source.getAirCurrentWorld(), source.getAirCurrentPos(),
            entityBounds, airflow);
    }

    @WrapOperation(method = "tickAffectedEntities", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;position()Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 koperlib$localAirflowPosition(Entity entity, Operation<Vec3> original) {
        return KoperCreateEntityFrames.position(source.getAirCurrentWorld(), source.getAirCurrentPos(), entity);
    }

    @WrapOperation(method = "tickAffectedEntities", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;getDeltaMovement()Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 koperlib$localAirflowMotion(Entity entity, Operation<Vec3> original) {
        return KoperCreateEntityFrames.localVector(source.getAirCurrentWorld(), source.getAirCurrentPos(),
            original.call(entity));
    }

    @WrapOperation(method = "tickAffectedEntities", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;setDeltaMovement(Lnet/minecraft/world/phys/Vec3;)V"))
    private void koperlib$physicalAirflowMotion(Entity entity, Vec3 motion, Operation<Void> original) {
        original.call(entity, KoperCreateEntityFrames.vector(source.getAirCurrentWorld(), source.getAirCurrentPos(), motion));
    }
}
