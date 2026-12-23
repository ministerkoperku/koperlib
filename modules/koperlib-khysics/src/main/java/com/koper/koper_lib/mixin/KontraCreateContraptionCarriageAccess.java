package com.koper.koper_lib.mixin;

import com.zurrtum.create.content.trains.entity.Carriage;
import com.zurrtum.create.content.trains.entity.CarriageContraptionEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = Carriage.DimensionalCarriageEntity.class, remap = false)
public interface KontraCreateContraptionCarriageAccess {
    @Invoker("removeAndSaveEntity") void koperlib$removeAndSave(CarriageContraptionEntity entity, boolean portal);
}
