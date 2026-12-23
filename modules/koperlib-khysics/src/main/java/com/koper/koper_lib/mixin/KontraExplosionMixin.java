package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraBlast;
import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.BiConsumer;

// explosions break body blocks and shove bodies, see KontraBlast
@Mixin(ServerExplosion.class)
public abstract class KontraExplosionMixin {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private Vec3 center;
    @Shadow @Final private float radius;

    @WrapOperation(method = "interactWithBlocks", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/block/state/BlockState;onExplosionHit(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/Explosion;Ljava/util/function/BiConsumer;)V"))
    private void koperlib$blastBodyBlock(BlockState state, ServerLevel level, BlockPos pos, Explosion explosion,
                                         BiConsumer<ItemStack, BlockPos> drops, Operation<Void> original) {
        if (!KontraBlast.hitBlock(level, pos, explosion, drops)) original.call(state, level, pos, explosion, drops);
    }

    // a ray gives out after about 1.75 times the power
    @WrapMethod(method = "explode")
    private int koperlib$findParkedBodies(Operation<Integer> original) {
        int[] blocks = {0};
        KoperPhys.withParkedCells(level, center, radius * 1.8 + 1, () -> blocks[0] = original.call());
        return blocks[0];
    }

    @Inject(method = "explode", at = @At("RETURN"))
    private void koperlib$shoveBodies(CallbackInfoReturnable<Integer> cir) {
        KontraBlast.push(level, center, radius);
    }
}
