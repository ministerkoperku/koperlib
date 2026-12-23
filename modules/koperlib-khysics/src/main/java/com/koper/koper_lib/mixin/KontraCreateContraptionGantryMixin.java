package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptionAccess;
import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.content.contraptions.gantry.GantryContraptionEntity;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(GantryContraptionEntity.class)
public abstract class KontraCreateContraptionGantryMixin {
    @WrapMethod(method = "tickContraption")
    private void koperlib$tickOnParentRails(Operation<Void> original) {
        KoperCreateContraptions.inParentGrid((Entity)(Object)this, () -> original.call());
    }

    @ModifyExpressionValue(method = {"checkPinionShaft", "getAxisCoord", "makeStructureTransform"},
            at = @At(value = "INVOKE", target = "Lcom/zurrtum/create/content/contraptions/gantry/GantryContraptionEntity;getAnchorVec()Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 koperlib$useLocalRailAnchor(Vec3 original) {
        Entity self = (Entity)(Object)this;
        var access = (KoperCreateContraptionAccess) self;
        return KoperCreateContraptions.follow(self) != null ? access.koperlib$logicalAnchor() : original;
    }

    @ModifyReturnValue(method = "applyRotation", at = @At("RETURN"))
    private Vec3 koperlib$rotateWithParent(Vec3 original) {
        return KoperCreateContraptions.rotateToWorld((Entity)(Object)this, original);
    }

    @ModifyVariable(method = "reverseRotation", at = @At("HEAD"), argsOnly = true)
    private Vec3 koperlib$removeParentRotation(Vec3 world) {
        return KoperCreateContraptions.rotateToLocal((Entity)(Object)this, world);
    }
}
