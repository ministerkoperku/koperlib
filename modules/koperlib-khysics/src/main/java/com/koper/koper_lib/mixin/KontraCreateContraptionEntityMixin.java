package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptionAccess;
import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.zurrtum.create.content.contraptions.AbstractContraptionEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractContraptionEntity.class)
public abstract class KontraCreateContraptionEntityMixin implements KoperCreateContraptionAccess {
    @Unique private static final EntityDataAccessor<java.util.Optional<BlockPos>> koperlib$frameController =
        SynchedEntityData.defineId(AbstractContraptionEntity.class, EntityDataSerializers.OPTIONAL_BLOCK_POS);
    @Unique private static final EntityDataAccessor<org.joml.Vector3fc> koperlib$frameOffset =
        SynchedEntityData.defineId(AbstractContraptionEntity.class, EntityDataSerializers.VECTOR3);
    @Unique private BlockPos koperlib$appliedController;
    @Unique private long koperlib$parentBody = -1L;
    @Unique private Vec3 koperlib$logicalAnchor;
    @Unique private long koperlib$remapRevision;

    @Unique private float koperlib$railRiderYaw = Float.NaN;
    @Unique private Vec3 koperlib$previousAnchor;
    @Override public Vec3 koperlib$previousAnchor() { return koperlib$previousAnchor; }

    @WrapMethod(method = {"tickActors", "refreshPSIs"})
    private void koperlib$actorsUsePhysicalWorld(Operation<Void> original) {
        if (koperlib$parentBody < 0) {
            original.call();
            return;
        }
        // Actor positions already include the parent pose; level lookups must not transform them twice.
        com.koper.koper_lib.physics.KontraGridContext.outside(() -> original.call());
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void koperlib$rememberAnchor(CallbackInfo ci) {
        Entity self = (Entity)(Object)this;
        if (self.level().isClientSide()) {
            var controller = self.getEntityData().get(koperlib$frameController);
            if (controller.isPresent() && (!controller.get().equals(koperlib$appliedController)
                    || koperlib$parentBody < 0 || koperlib$logicalAnchor == null)) {
                BlockPos destination = controller.get();
                var offset = self.getEntityData().get(koperlib$frameOffset);
                Vec3 anchor = new Vec3(destination.getX() + (double) offset.x(),
                    destination.getY() + (double) offset.y(), destination.getZ() + (double) offset.z());
                if (KoperCreateContraptions.applyControllerFrame(self, destination, anchor))
                    koperlib$appliedController = destination;
            }
        }
        koperlib$previousAnchor = koperlib$logicalAnchor;
    }

    @Inject(method = "defineSynchedData", at = @At("TAIL"))
    private void koperlib$defineControllerFrame(SynchedEntityData.Builder builder, CallbackInfo ci) {
        builder.define(koperlib$frameController, java.util.Optional.empty());
        builder.define(koperlib$frameOffset, new org.joml.Vector3f());
    }

    @Override
    public void koperlib$syncControllerFrame(BlockPos controller, Vec3 anchor) {
        Entity self = (Entity)(Object)this;
        if (self.level().isClientSide()) return;
        self.getEntityData().set(koperlib$frameOffset, new org.joml.Vector3f(
            (float) (anchor.x - controller.getX()), (float) (anchor.y - controller.getY()),
            (float) (anchor.z - controller.getZ())));
        self.getEntityData().set(koperlib$frameController, java.util.Optional.of(controller.immutable()));
    }

    @Override public float koperlib$railRiderYaw() { return koperlib$railRiderYaw; }
    @Override public void koperlib$railRiderYaw(float yaw) { koperlib$railRiderYaw = yaw; }
    @Override public long koperlib$parentBody() { return koperlib$parentBody; }
    @Override public void koperlib$parentBody(long body) { koperlib$parentBody = body; }
    @Override public long koperlib$remapRevision() { return koperlib$remapRevision; }
    @Override public void koperlib$remapRevision(long revision) { koperlib$remapRevision = revision; }
    @Override public Vec3 koperlib$logicalAnchor() { return koperlib$logicalAnchor; }
    @Override public void koperlib$logicalAnchor(Vec3 anchor) {
        koperlib$logicalAnchor = anchor;
        Entity self = (Entity)(Object)this;
        if (!self.level().isClientSide() && anchor != null)
            self.getEntityData().get(koperlib$frameController).ifPresent(controller -> koperlib$syncControllerFrame(controller, anchor));
    }

    @WrapOperation(method = "setPos(DDD)V", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;setPos(DDD)V"))
    private void koperlib$keepPositionInParentFrame(AbstractContraptionEntity self,
            double x, double y, double z,
            Operation<Void> original) {
        Vec3 mapped = KoperCreateContraptions.mapSetPos(self, x, y, z);
        original.call(self, mapped.x, mapped.y, mapped.z);
    }

    @Inject(method = "move(DDD)V", at = @At("HEAD"), cancellable = true)
    private void koperlib$moveInsideParentFrame(double x, double y, double z, CallbackInfo ci) {
        Entity self = (Entity)(Object)this;
        if (koperlib$logicalAnchor == null || KoperCreateContraptions.follow(self) == null) return;
        // Actuators supply local motion; adding it to yesterday's world position loses parent travel.
        Vec3 next = koperlib$logicalAnchor.add(x, y, z);
        self.setPos(next.x, next.y, next.z);
        ci.cancel();
    }

    // RETURN, not TAIL: Create's tick returns early on the client, and a TAIL follow never ran there,
    // so client children sat wherever the controller last put them (3+ blocks behind a moving body)
    @Inject(method = "tick", at = @At("RETURN"))
    private void koperlib$followParentFrame(CallbackInfo ci) {
        Entity self = (Entity)(Object)this;
        Vec3 world = KoperCreateContraptions.follow(self);
        if (world != null && self.position().distanceToSqr(world) > 1.0e-12)
            self.setPos(world.x, world.y, world.z);
    }

    @WrapMethod(method = "disassemble")
    private void koperlib$disassembleInsideParentGrid(Operation<Void> original) {
        KoperCreateContraptions.inParentGrid((Entity)(Object)this, () -> original.call());
    }

    @Inject(method = "writeAdditional", at = @At("TAIL"))
    private void koperlib$saveParentFrame(ValueOutput output, boolean spawnPacket, CallbackInfo ci) {
        KoperCreateContraptions.follow((Entity)(Object)this);
        if (koperlib$parentBody < 0 || koperlib$logicalAnchor == null) return;
        output.putLong("KoperParentBody", koperlib$parentBody);
        if (!Float.isNaN(koperlib$railRiderYaw)) output.putFloat("KoperRailRiderYaw", koperlib$railRiderYaw);
        output.store("KoperRemapSession", net.minecraft.core.UUIDUtil.CODEC, KoperCreateContraptions.remapSession());
        output.putLong("KoperRemapRevision", koperlib$remapRevision);
        output.putDouble("KoperLocalX", koperlib$logicalAnchor.x);
        output.putDouble("KoperLocalY", koperlib$logicalAnchor.y);
        output.putDouble("KoperLocalZ", koperlib$logicalAnchor.z);
    }

    @Inject(method = "readAdditional", at = @At("TAIL"))
    private void koperlib$loadParentFrame(ValueInput input, boolean spawnPacket, CallbackInfo ci) {
        long body = input.getLongOr("KoperParentBody", -1L);
        if (body < 0) return;
        koperlib$parentBody = body;
        koperlib$railRiderYaw = input.getFloatOr("KoperRailRiderYaw", Float.NaN);
        koperlib$remapRevision = KoperCreateContraptions.restoredRemapRevision(
                input.read("KoperRemapSession", net.minecraft.core.UUIDUtil.CODEC).orElse(null),
                input.getLongOr("KoperRemapRevision", 0));
        koperlib$logicalAnchor = new Vec3(
            input.getDoubleOr("KoperLocalX", 0),
            input.getDoubleOr("KoperLocalY", 0),
            input.getDoubleOr("KoperLocalZ", 0));
    }
}
