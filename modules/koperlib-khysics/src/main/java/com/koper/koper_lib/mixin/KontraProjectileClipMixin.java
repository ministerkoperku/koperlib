package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.query.KontraRay;
import com.koper.koper_lib.physics.scope.KhysScope;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// every projectile finds its block through this one clip. against a body it only saw the world
// projection: one block per world cell, axis aligned. arrows stopped on a cell face in the air next to
// a turned hull and named whichever block owned that cell. the body's real blocks answer here instead
@Mixin(CollisionGetter.class)
public interface KontraProjectileClipMixin {
    @Inject(method = "clipIncludingBorder", at = @At("RETURN"), cancellable = true)
    private void koperlib$exactBodyClip(ClipContext context, CallbackInfoReturnable<BlockHitResult> cir) {
        if (!((Object)this instanceof ServerLevel level) || KoperPhys.all().isEmpty()
                || KontraGridContext.active() != null || KhysScope.REAL_WORLD_LOOKUP.active()) return;
        KontraRay.Hit body = KontraRay.clip(level, context.getFrom(), context.getTo());
        BlockHitResult world = cir.getReturnValue();
        // a hit on a cell with nothing real in it is the projection talking: ask the world alone
        if (world.getType() != HitResult.Type.MISS && !world.isWorldBorderHit()
                && KoperPhys.realBlockState(level, world.getBlockPos()).isAir())
            world = KhysScope.REAL_WORLD_LOOKUP.call(() -> level.clipIncludingBorder(context));
        if (body == null) {
            if (world != cir.getReturnValue()) cir.setReturnValue(world);
            return;
        }
        boolean worldFirst = world.getType() != HitResult.Type.MISS
            && context.getFrom().distanceToSqr(world.getLocation()) < context.getFrom().distanceToSqr(body.getLocation());
        cir.setReturnValue(worldFirst ? world : body);
    }
}
