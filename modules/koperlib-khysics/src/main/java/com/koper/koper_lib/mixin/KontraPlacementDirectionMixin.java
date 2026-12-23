package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.scope.KhysScope;
import net.minecraft.core.Direction;
import net.minecraft.world.item.context.UseOnContext;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(UseOnContext.class)
public abstract class KontraPlacementDirectionMixin {
    @Inject(method = "getHorizontalDirection", at = @At("RETURN"), cancellable = true)
    private void koperlib$localHorizontalDirection(CallbackInfoReturnable<Direction> cir) {
        if (!KhysScope.GRID_PLACEMENT.active()) return;
        var grid = KontraGridContext.active();
        if (grid == null) return;
        var rotation = KoperPhys.getCachedRot(grid.kontraId());
        var player = ((UseOnContext) (Object) this).getPlayer();
        if (rotation == null || player == null) return;
        var look = player.getLookAngle();
        var local = new Vector3f((float) look.x, (float) look.y, (float) look.z);
        new Quaternionf(rotation[0], rotation[1], rotation[2], rotation[3]).transformInverse(local);
        if (local.x * local.x + local.z * local.z < 1.0e-8f) return;
        cir.setReturnValue(Direction.getApproximateNearest(local.x, 0, local.z));
    }
}
