package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptionAccess;
import com.zurrtum.create.client.content.contraptions.ContraptionColliderClient;
import com.zurrtum.create.content.contraptions.AbstractContraptionEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

// the local player's half of the same rule in KontraCreateContraptionCollideFrameMixin
@Mixin(value = ContraptionColliderClient.class, remap = false)
public abstract class KontraCreateContraptionCollideClientMixin {
    @Unique
    private static boolean koperlib$railRider(AbstractContraptionEntity entity) {
        return entity instanceof KoperCreateContraptionAccess access && !Float.isNaN(access.koperlib$railRiderYaw());
    }

    // the body carries whoever stands on this gear already, Create's own carry would be a second one. the
    // relative motion came out as the train's speed backwards and swept the player off, against the travel
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "collideEntities", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;getPrevPositionVec()Lnet/minecraft/world/phys/Vec3;"))
    private static Vec3 koperlib$stillForCollision(AbstractContraptionEntity entity, com.llamalad7.mixinextras.injector.wrapoperation.Operation<Vec3> original) {
        return koperlib$railRider(entity) ? entity.position() : original.call(entity);
    }

    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "collideEntities", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;getContactPointMotion(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;"))
    private static Vec3 koperlib$noSecondCarry(AbstractContraptionEntity entity, Vec3 point, com.llamalad7.mixinextras.injector.wrapoperation.Operation<Vec3> original) {
        return koperlib$railRider(entity) ? Vec3.ZERO : original.call(entity, point);
    }
}
