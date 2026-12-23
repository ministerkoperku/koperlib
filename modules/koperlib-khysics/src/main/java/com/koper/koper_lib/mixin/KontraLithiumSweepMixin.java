package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraSolidBook;
import com.koper.koper_lib.physics.KontraSweep;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Iterator;
import java.util.function.BiFunction;

// Lithium moves entities with its own sweep over chunk sections instead of BlockCollisions, so with it
// installed everything fell through parked bodies. a box with a body in it goes back to vanilla's sweep,
// where KontraSolidBlocksMixin sits, and every other box keeps Lithium's speed
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.lithium.common.entity.movement.ChunkAwareBlockCollisionSweeper")
public abstract class KontraLithiumSweepMixin implements KontraSweep {
    @Shadow @Final protected Level world;
    @Shadow @Final protected AABB box;
    @Shadow @Final protected CollisionContext context;

    @Unique private boolean koperlib$body;
    @Unique private Iterator<?> koperlib$sweep;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void koperlib$findBody(CallbackInfo ci) {
        koperlib$body = KontraSolidBook.anyIn(world, box);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Iterator<T> koperlib$bodySweep(BiFunction<BlockPos.MutableBlockPos, VoxelShape, T> result) {
        if (!koperlib$body) return null;
        if (koperlib$sweep == null) koperlib$sweep = new BlockCollisions<>(world, context, box, false, result);
        return (Iterator<T>) koperlib$sweep;
    }
}
