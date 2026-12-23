package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.CreateGlueInventory;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.content.contraptions.glue.SuperGlueSelectionHelper;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = SuperGlueSelectionHelper.class, remap = false)
public abstract class KontraCreateContraptionGlueBudgetMixin {
    @WrapMethod(method = "collectGlueFromInventory")
    private static boolean koperlib$allocateGlue(Player player, int cost, boolean simulate, Operation<Boolean> original) {
        return CreateGlueInventory.collect(player, cost, simulate);
    }
}
