package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperPhysicalTrains;
import com.koper.koper_lib.compat.create.KoperCreateTrainLiftState;
import com.zurrtum.create.content.trains.entity.Carriage;
import com.zurrtum.create.content.trains.entity.Train;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Create would bring the carriage entity back at the spot on the rail the wreck left
@Mixin(value = Carriage.class, remap = false)
public abstract class KontraCreateContraptionWreckCarriageMixin {
    @Shadow public Train train;

    @Inject(method = "manageEntities", at = @At("HEAD"), cancellable = true)
    private void koperlib$noEntityForAWreck(Level level, CallbackInfo ci) {
        if (train != null && (KoperPhysicalTrains.isWreck(train.id)
                || ((KoperCreateTrainLiftState) train).koperlib$heldByLift())) ci.cancel();
    }
}
