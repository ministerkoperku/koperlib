package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.zurrtum.create.content.contraptions.glue.SuperGlueEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// glue on a body lives in the body's local data; grid positions are answered from there
@Mixin(SuperGlueEntity.class)
public abstract class KontraCreateContraptionGlueMixin {
    @Inject(method = "isGlued", at = @At("HEAD"), cancellable = true)
    private static void koperlib$bodyGlue(LevelAccessor level, BlockPos pos, Direction dir,
                                          java.util.Set<SuperGlueEntity> found, CallbackInfoReturnable<Boolean> cir) {
        Boolean glued = KoperCreateContraptions.bodyGlued(level, pos, dir, found);
        if (glued != null) cir.setReturnValue(glued);
    }
}
