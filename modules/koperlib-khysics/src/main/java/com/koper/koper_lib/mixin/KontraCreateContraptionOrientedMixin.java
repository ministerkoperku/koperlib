package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.koper.koper_lib.compat.create.KoperCreateContraptionAccess;
import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.zurrtum.create.content.contraptions.OrientedContraptionEntity;
import com.zurrtum.create.content.contraptions.mounted.MountedContraption;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(OrientedContraptionEntity.class)
public abstract class KontraCreateContraptionOrientedMixin {
    @Inject(method = "tickContraption", at = @At("HEAD"))
    private void koperlib$followMountedMinecart(CallbackInfo ci) {
        var self = (OrientedContraptionEntity)(Object)this;
        if (!(self.level() instanceof net.minecraft.server.level.ServerLevel server)
                || !(self.getContraption() instanceof MountedContraption)
                || !(self.getVehicle() instanceof AbstractMinecart cart)) return;
        var access = (KoperCreateContraptionAccess) self;
        var entry = KoperPhys.all().get(access.koperlib$parentBody());
        if (entry == null || !entry.levelKey().equals(KoperPhys.levelKey(server))) return;
        // A cart supplies a physical rider position; controlled children instead retain a fixed logical anchor.
        Vec3 riding = cart.getPassengerRidingPosition(self).subtract(self.getVehicleAttachmentPoint(cart));
        Vec3 anchor = access.koperlib$logicalAnchor();
        Vec3 worldAnchor = KoperCreateContraptions.follow(self);
        // Keep the grid's fractional cell offset; the native centroid alone is not its logical origin.
        Vec3 logical = anchor == null || worldAnchor == null ? null
                : anchor.add(KoperCreateContraptions.rotateToLocal(self, riding.subtract(worldAnchor)));
        if (logical == null) {
            var failure = new IllegalStateException("Create mounted contraption has no parent pose for " + self.getUUID());
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KhysicsCreate] Cannot follow mounted minecart", failure);
            throw failure;
        }
        self.setPos(logical.x, logical.y, logical.z);
    }

    @ModifyReturnValue(method = "applyRotation", at = @At("RETURN"))
    private Vec3 koperlib$rotateWithParent(Vec3 original) {
        return KoperCreateContraptions.rotateToWorld((Entity)(Object)this, original);
    }

    // a carriage disassembling on a body: the blocks go to its grid cells, not to wherever it is in the world
    @ModifyReturnValue(method = "makeStructureTransform", at = @At("RETURN"))
    private com.zurrtum.create.content.contraptions.StructureTransform koperlib$disassembleIntoParentGrid(
            com.zurrtum.create.content.contraptions.StructureTransform original) {
        var self = (OrientedContraptionEntity)(Object)this;
        var localized = KoperCreateContraptions.localizeTransform(self, original);
        if (self.getContraption() instanceof MountedContraption && KoperCreateContraptions.hasLiveParent(self)) {
            Vec3 anchor = ((KoperCreateContraptionAccess) self).koperlib$logicalAnchor();
            // Oriented.getAnchorVec removes the entity's half-block X/Z center before rounding.
            if (anchor != null) localized.offset = BlockPos.containing(anchor.add(0, .5, 0));
        }
        return localized;
    }

    @org.spongepowered.asm.mixin.injection.ModifyVariable(
        method = "reverseRotation", at = @At("HEAD"), argsOnly = true)
    private Vec3 koperlib$removeParentRotation(Vec3 world) {
        return KoperCreateContraptions.rotateToLocal((Entity)(Object)this, world);
    }
}
