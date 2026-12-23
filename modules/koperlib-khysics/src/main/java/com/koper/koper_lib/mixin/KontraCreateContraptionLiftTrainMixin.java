package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateTrainLiftState;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.zurrtum.create.content.trains.entity.Train;
import com.zurrtum.create.content.trains.graph.DimensionPalette;
import com.zurrtum.create.content.trains.graph.TrackGraph;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.UUID;

@Mixin(value = Train.class, remap = false)
public abstract class KontraCreateContraptionLiftTrainMixin implements KoperCreateTrainLiftState {
    @Unique private static final String koperlib$heldKey = "KoperHeldByLift";
    @Unique private boolean koperlib$held;

    @Override public boolean koperlib$heldByLift() { return koperlib$held; }
    @Override public void koperlib$heldByLift(boolean held) { koperlib$held = held; }

    @Inject(method = "encode", at = @At("RETURN"), cancellable = true)
    private static <T> void koperlib$saveLiftState(Train train, DynamicOps<T> ops, T prefix, DimensionPalette palette,
            CallbackInfoReturnable<DataResult<T>> cir) {
        if (((KoperCreateTrainLiftState) train).koperlib$heldByLift())
            cir.setReturnValue(cir.getReturnValue().flatMap(value ->
                ops.mergeToMap(value, ops.createString(koperlib$heldKey), ops.createBoolean(true))));
    }

    @Inject(method = "decode", at = @At("RETURN"))
    private static <T> void koperlib$loadLiftState(DynamicOps<T> ops, T value, Map<UUID, TrackGraph> graphs,
            DimensionPalette palette, CallbackInfoReturnable<Train> cir) {
        boolean held = ops.getMap(value).result().map(map -> map.get(koperlib$heldKey))
            .flatMap(flag -> ops.getBooleanValue(flag).result()).orElse(false);
        ((KoperCreateTrainLiftState) cir.getReturnValue()).koperlib$heldByLift(held);
    }
}
