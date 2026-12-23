package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRideClient;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

// a carried mob animates its walk from what it walked on the body, not from the body's travel
@Environment(EnvType.CLIENT)
@Mixin(LivingEntity.class)
public abstract class KontraFramedWalkMixin {
    @ModifyVariable(method = "calculateEntityAnimation(Z)V", at = @At("STORE"), ordinal = 0)
    private float koper$walkOnBody(float distance) {
        Entity self = (Entity) (Object) this;
        if (!self.level().isClientSide()) return distance;
        double step = KontraRideClient.framedStep(self);
        return step < 0.0 ? distance : (float) step;
    }
}
