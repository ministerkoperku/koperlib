package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateTrains;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.zurrtum.create.content.trains.entity.TravellingPoint;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = TravellingPoint.class, remap = false)
public abstract class KontraCreateContraptionTrainPointMixin {
    @ModifyReturnValue(method = "getPositionWithOffset", at = @At("RETURN"))
    private Vec3 koperlib$inCommonFrame(Vec3 position) {
        return KoperCreateTrains.toCommonFrame(position);
    }
}
