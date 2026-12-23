package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// glue placed on a body, or recreated by a contraption disassembling into one, becomes body data
@Mixin(ServerLevel.class)
public abstract class KontraCreateContraptionGlueSpawnMixin {
    @Inject(method = "addFreshEntity", at = @At("HEAD"), cancellable = true)
    private void koperlib$absorbBodyGlue(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (entity instanceof com.zurrtum.create.content.contraptions.glue.SuperGlueEntity glue
                && KoperCreateContraptions.absorbGlue((ServerLevel) (Object) this, glue)) {
            cir.setReturnValue(true);
        }
    }
}
