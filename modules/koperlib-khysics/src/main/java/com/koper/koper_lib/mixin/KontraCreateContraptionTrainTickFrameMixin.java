package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateTrains;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.content.trains.entity.Train;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;

// wheel spacing and coupling stress measure between two points. across a seam that came out 20M blocks and
// the "correction" threw the whole train down the line
@Mixin(value = Train.class, remap = false)
public abstract class KontraCreateContraptionTrainTickFrameMixin {
    @WrapMethod(method = "tick")
    private void koperlib$tickInOneFrame(ServerLevel level, Operation<Void> original) {
        KoperCreateTrains.inCommonFrame((Train) (Object) this, () -> original.call(level));
    }
}
