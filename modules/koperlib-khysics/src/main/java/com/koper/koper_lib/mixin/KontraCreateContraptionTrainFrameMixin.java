package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateTrains;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.content.trains.entity.Carriage;
import org.spongepowered.asm.mixin.Mixin;

// while a train is partly on a body and partly off it, its anchors have no common address space except the world
@Mixin(value = Carriage.class, remap = false)
public abstract class KontraCreateContraptionTrainFrameMixin {
    @WrapMethod(method = "updateContraptionAnchors")
    private void koperlib$anchorsInOneFrame(Operation<Void> original) {
        KoperCreateTrains.inCommonFrame((Carriage) (Object) this, () -> original.call());
    }
}
