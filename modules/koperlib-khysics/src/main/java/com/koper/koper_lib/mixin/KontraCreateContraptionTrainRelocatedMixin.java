package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperPhysicalTrains;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.trains.entity.Train;
import com.zurrtum.create.content.trains.entity.TrainRelocator;
import com.zurrtum.create.content.trains.entity.TravellingPoint;
import com.zurrtum.create.infrastructure.component.BezierTrackPointLocation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

// the rail position of a physical train just jumped. steered as usual its bodies would shoot across the world
@Mixin(value = TrainRelocator.class, remap = false)
public abstract class KontraCreateContraptionTrainRelocatedMixin {
    @WrapOperation(method = "relocate", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/trains/entity/Train;forEachTravellingPointBackwards(Ljava/util/function/BiConsumer;)V"))
    private static void koperlib$relocateEachWheel(Train train, BiConsumer<TravellingPoint, Double> move,
                                                   Operation<Void> original) {
        // Create Fly 6.0.9 visits the rear bogey's leading point twice on a two-bogey
        // carriage. Keep its distance calculation and pair it with the actual wheel order.
        var points = new ArrayList<TravellingPoint>();
        train.forEachTravellingPoint(points::add);
        original.call(train, (BiConsumer<TravellingPoint, Double>) (point, distance) ->
            move.accept(points.removeLast(), distance));
    }

    @Inject(method = "relocate", at = @At("RETURN"))
    private static void koperlib$bodiesFollow(Train train, Level level, BlockPos pos, BezierTrackPointLocation bezier, boolean bezierDirection,
                                              Vec3 lookAngle, List<Vec3> toVisualise, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && toVisualise == null && !level.isClientSide()) KoperPhysicalTrains.afterRelocate(train);
    }
}
