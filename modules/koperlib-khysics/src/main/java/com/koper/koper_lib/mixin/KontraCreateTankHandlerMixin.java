package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateHandlerCaches;
import com.zurrtum.create.content.fluids.tank.FluidTankBlockEntity;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a tank swaps the handler pipes fill through when it turns into a boiler and back, but stays the same
// block entity, so the pipes' cached handler never dropped: an engine put on a filling tank sat on a
// boiler that counted no water while the old handler topped up a full tank. same in the world as on a body
@Mixin(FluidTankBlockEntity.class)
public abstract class KontraCreateTankHandlerMixin {
    @Inject(method = "refreshCapability", at = @At("TAIL"))
    private void koperlib$dropCachedHandler(CallbackInfo ci) {
        var tank = (FluidTankBlockEntity) (Object) this;
        if (tank.getLevel() instanceof ServerLevel) KoperCreateHandlerCaches.invalidate(tank.getBlockPos());
    }
}
