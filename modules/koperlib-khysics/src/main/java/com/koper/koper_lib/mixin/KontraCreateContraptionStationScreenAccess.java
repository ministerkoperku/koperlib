package com.koper.koper_lib.mixin;

import com.zurrtum.create.client.content.trains.station.AbstractStationScreen;
import com.zurrtum.create.content.trains.station.StationBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = AbstractStationScreen.class, remap = false)
public interface KontraCreateContraptionStationScreenAccess {
    @Accessor("blockEntity") StationBlockEntity koperlib$station();
}
