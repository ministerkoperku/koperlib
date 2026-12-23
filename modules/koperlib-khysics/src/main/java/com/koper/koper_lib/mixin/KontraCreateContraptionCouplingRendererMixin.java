package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperTrainCouplingsClient;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.client.content.trains.entity.CarriageCouplingRenderer;
import com.zurrtum.create.content.trains.entity.Train;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

@Mixin(value = CarriageCouplingRenderer.class, remap = false)
public abstract class KontraCreateContraptionCouplingRendererMixin {
    @WrapOperation(method = "renderAll", at = @At(value = "INVOKE", target = "Ljava/util/Map;values()Ljava/util/Collection;"))
    private static Collection<Train> koperlib$skipPhysicalTrains(Map<UUID, Train> trains, Operation<Collection<Train>> original) {
        return original.call(trains).stream().filter(train -> !KoperTrainCouplingsClient.renders(train.id)).toList();
    }
}
