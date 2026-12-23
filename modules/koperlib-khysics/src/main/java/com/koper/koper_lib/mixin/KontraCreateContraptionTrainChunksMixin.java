package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptionAccess;
import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.koper.koper_lib.compat.create.KoperPhysicalTrains;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.trains.entity.Carriage;
import com.zurrtum.create.content.trains.entity.CarriageContraptionEntity;
import com.zurrtum.create.content.trains.entity.CarriageEntityHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.lang.ref.WeakReference;

@Mixin(Carriage.DimensionalCarriageEntity.class)
public abstract class KontraCreateContraptionTrainChunksMixin {
    @Shadow WeakReference<CarriageContraptionEntity> entity;

    @WrapOperation(method = "createEntity", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/level/ServerLevel;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z"))
    private boolean koperlib$bindBeforeTracking(ServerLevel level, Entity spawned, Operation<Boolean> original) {
        if (spawned instanceof CarriageContraptionEntity carriage) KoperPhysicalTrains.bindCarriageEntity(carriage);
        return original.call(level, spawned);
    }

    @Redirect(method = "alignEntity", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/trains/entity/CarriageEntityHandler;isActiveChunk(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)Z"))
    private boolean koperlib$checkPhysicalChunk(Level level, BlockPos logical,
            CarriageContraptionEntity carriageEntity) {
        Vec3 world = KoperCreateContraptions.logicalPointToWorld(
            carriageEntity, Vec3.atCenterOf(logical));
        return CarriageEntityHandler.isActiveChunk(level, BlockPos.containing(world));
    }

    // the body turns with the track and this entity sits on the body. turning it as well would turn it twice
    @Inject(method = "alignEntity", at = @At("RETURN"))
    private void koperlib$holdStillOnItsBody(CarriageContraptionEntity carriageEntity, CallbackInfo ci) {
        float yaw = ((KoperCreateContraptionAccess) carriageEntity).koperlib$railRiderYaw();
        if (Float.isNaN(yaw)) return;
        carriageEntity.yaw = carriageEntity.prevYaw = yaw;
        carriageEntity.pitch = carriageEntity.prevPitch = 0;
    }

    @Redirect(method = "lambda$updatePassengerLoadout$0", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;snapTo(Lnet/minecraft/world/phys/Vec3;)V"))
    private void koperlib$loadPassengerAtPhysicalAnchor(Entity passenger, Vec3 logical) {
        CarriageContraptionEntity carriageEntity = entity == null ? null : entity.get();
        passenger.snapTo(carriageEntity == null
            ? logical : KoperCreateContraptions.logicalPointToWorld(carriageEntity, logical));
    }
}
