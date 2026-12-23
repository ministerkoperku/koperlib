package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptionAccess;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.content.contraptions.behaviour.MovementContext;
import com.zurrtum.create.content.kinetics.base.BlockBreakingMovementBehaviour;
import com.zurrtum.create.content.kinetics.saw.SawMovementBehaviour;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = BlockBreakingMovementBehaviour.class, remap = false)
public abstract class KontraCreateContraptionActorBreakerMixin {
    @WrapMethod(method = "visitNewPosition")
    private void koperlib$visitParentCell(MovementContext context, BlockPos worldPos, Operation<Void> original) {
        if (!((Object) this instanceof SawMovementBehaviour)) {
            original.call(context, worldPos);
            return;
        }
        context.data.remove("KoperSawTarget");
        if (context.world instanceof ServerLevel level && context.position != null
                && context.contraption.entity instanceof KoperCreateContraptionAccess access
                && access.koperlib$parentBody() > 0 && access.koperlib$controllerPos() != null
                && KoperPhys.realBlockState(level, worldPos).isAir()) {
            var entry = KoperPhys.all().get(access.koperlib$parentBody());
            if (entry != null) {
                var grid = entry.grid(access.koperlib$parentBody());
                var point = KoperPhys.worldPointToBoundGridExact(grid,
                        context.position.x, context.position.y, context.position.z);
                BlockPos target = point == null ? null : BlockPos.containing(point);
                if (target != null && grid.ownsGridPos(target)) {
                    KontraGridContext.run(grid, () -> original.call(context, target));
                    if (context.data.contains("BreakingPos"))
                        context.data.store("KoperSawTarget", BlockPos.CODEC, target.subtract(access.koperlib$controllerPos()));
                    return;
                }
            }
        }
        original.call(context, worldPos);
    }

    @WrapMethod(method = "tick")
    private void koperlib$breakInTargetGrid(MovementContext context, Operation<Void> original) {
        if ((Object) this instanceof SawMovementBehaviour && context.data.contains("BreakingPos")) {
            BlockPos offset = context.data.read("KoperSawTarget", BlockPos.CODEC).orElse(null);
            if (offset != null && context.world instanceof ServerLevel
                    && context.contraption.entity instanceof KoperCreateContraptionAccess access
                    && access.koperlib$controllerPos() != null) {
                var entry = KoperPhys.all().get(access.koperlib$parentBody());
                if (entry != null) {
                    var grid = entry.grid(access.koperlib$parentBody());
                    // The controller moves with slot remaps; an absolute saved BreakingPos does not.
                    context.data.store("BreakingPos", BlockPos.CODEC, access.koperlib$controllerPos().offset(offset));
                    KontraGridContext.run(grid, () -> original.call(context));
                    return;
                }
            }
        } else {
            context.data.remove("KoperSawTarget");
        }
        original.call(context);
    }
}
