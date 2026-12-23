package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGlue;
import com.koper.koper_lib.physics.KhysBodyFluids;
import com.koper.koper_lib.physics.KhysDryHull;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.scope.KhysScope;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// water held by a body, seen from a world cell, for an entity's own fluid check only. world fluid
// simulation never reads it: world water beside a pool on a body must not join it or copy its sources.
// World fluid takes precedence, except for water displaced by a dry hull.
@Mixin(Level.class)
public abstract class KontraFluidLookupMixin {
    @Inject(method = "getFluidState", at = @At("RETURN"), cancellable = true)
    private void koper$bodyFluidForEntities(BlockPos pos, CallbackInfoReturnable<FluidState> cir) {
        if (!KhysScope.ENTITY_FLUID.active() || KontraGrid.inGridRegion(pos)) return;
        FluidState world = cir.getReturnValue();
        if (!world.isEmpty() && !world.is(FluidTags.WATER)) return;
        Level self = (Level) (Object) this;
        var sample = KhysBodyFluids.sample();
        // Immersion spans several world cells. Keep the dry hull shell's conservative mask for
        // ambient water; the sprint-swim gate has a different question about one point at the feet.
        if (sample != null && (world.isEmpty() || sample.feetCheck())) {
            var point = sample.point();
            boolean inDryPocket = !world.isEmpty() && (self instanceof ServerLevel level
                ? KhysDryHull.dryAt(level, point.x, point.y, point.z)
                : KhysDryHull.CLIENT_DRY.dry(point.x, point.y, point.z));
            if (world.isEmpty() || inDryPocket) {
                FluidState carried = self instanceof ServerLevel level
                    ? KhysBodyFluids.carriedAt(level, point) : KhysBodyFluids.CLIENT_POINT.apply(point);
                cir.setReturnValue(carried);
            }
            return;
        }
        BlockState body = self instanceof ServerLevel level
            ? KoperPhys.getBlockStateAt(level, pos)
            : KontraGlue.CLIENT_BODY_BLOCK.apply(pos);
        FluidState carried = body == null ? Fluids.EMPTY.defaultFluidState() : body.getFluidState();
        if (world.isEmpty()) {
            if (!carried.isEmpty()) cir.setReturnValue(carried);
            return;
        }
        // Feet slightly inside a solid deck should also stay out of the world water.
        double x = pos.getX() + 0.5, y = pos.getY() + 0.5, z = pos.getZ() + 0.5;
        boolean dry = body != null && body.canOcclude() || (self instanceof ServerLevel level
            ? KhysDryHull.dryAt(level, x, y, z)
            : KhysDryHull.CLIENT_DRY.dry(x, y, z));
        if (dry) cir.setReturnValue(carried);
    }
}
