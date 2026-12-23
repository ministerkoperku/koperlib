package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.content.contraptions.behaviour.MovementContext;
import com.zurrtum.create.content.kinetics.saw.SawMovementBehaviour;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = SawMovementBehaviour.class, remap = false)
public abstract class KontraCreateContraptionSawDropsMixin {
    @WrapMethod(method = "dropItemFromCutTree")
    private void koperlib$dropAtPhysicalTree(MovementContext context, BlockPos pos, ItemStack stack, Operation<Void> original) {
        var grid = KontraGridContext.active();
        if (grid != null && KontraGrid.inGridRegion(pos)) {
            float[] point = KoperPhys.boundGridPointToWorld(grid, pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5);
            if (point != null) {
                BlockPos worldPos = BlockPos.containing(point[0], point[1], point[2]);
                KontraGridContext.outside(() -> { original.call(context, worldPos, stack); return null; });
                return;
            }
        }
        original.call(context, pos, stack);
    }
}
