package com.koper.koper_lib.mixin;

import com.zurrtum.create.client.content.trains.entity.TrainRelocatorClient;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.UUID;

@Mixin(value = TrainRelocatorClient.class, remap = false)
public interface KontraCreateTrainRelocatorClientAccess {
    @Accessor("relocatingTrain") static void koperlib$train(UUID train) { throw new AssertionError(); }
    @Accessor("relocatingTrain") static UUID koperlib$train() { throw new AssertionError(); }
    @Accessor("relocatingOrigin") static void koperlib$origin(Vec3 origin) { throw new AssertionError(); }
    @Accessor("relocatingEntityId") static void koperlib$entityId(int entity) { throw new AssertionError(); }
}
