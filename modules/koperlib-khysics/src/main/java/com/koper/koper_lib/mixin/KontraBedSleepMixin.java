package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraBeds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.block.AbstractBedBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;

// sleeping in a bed on a kontra. vanilla puts the sleeper AT the bed position, which for a grid bed
// is its grid address twenty million blocks away; here the sleeper lies on the bed's current world
// pose instead, follows it every tick while the body moves, and stands up next to it.
@Mixin(LivingEntity.class)
public abstract class KontraBedSleepMixin {
    @Shadow public abstract Optional<BlockPos> getSleepingPos();
    @Shadow public abstract void clearSleepingPos();
    @Shadow private boolean setPosToBed(BlockPos bedPosition) { throw new AssertionError(); }

    @Inject(method = "setPosToBed(DLnet/minecraft/core/BlockPos;)V", at = @At("HEAD"), cancellable = true)
    private void koperlib$lieOnGridBed(double sleepHeight, BlockPos bed, CallbackInfo ci) {
        if (!KontraBeds.onGrid(bed)) return;
        LivingEntity self = (LivingEntity)(Object)this;
        Vec3 world = KontraBeds.toWorld(self.level(), bed,
            bed.getX() + 0.5, bed.getY() + sleepHeight + 0.125, bed.getZ() + 0.5);
        // without the body's pose there is no right place; the grid address is the one wrong one
        if (world != null) self.setPos(world.x, world.y, world.z);
        ci.cancel();
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void koperlib$followGridBed(CallbackInfo ci) {
        Optional<BlockPos> bed = getSleepingPos();
        if (bed.isEmpty() || !KontraBeds.onGrid(bed.get())) return;
        LivingEntity self = (LivingEntity)(Object)this;
        if (setPosToBed(bed.get())) self.setDeltaMovement(Vec3.ZERO);
    }

    @Inject(method = "stopSleeping", at = @At("HEAD"), cancellable = true)
    private void koperlib$wakeOnGridBed(CallbackInfo ci) {
        Optional<BlockPos> sleeping = getSleepingPos();
        if (sleeping.isEmpty() || !KontraBeds.onGrid(sleeping.get())) return;
        LivingEntity self = (LivingEntity)(Object)this;
        var level = self.level();
        BlockPos bed = sleeping.get();
        BlockState state = level.getBlockState(bed);
        Vec3 standUp = null;
        if (state.getBlock() instanceof AbstractBedBlock bedBlock) {
            Direction facing = state.getValue(BedBlock.FACING);
            if (!level.isClientSide()) {
                level.setBlockAndUpdate(bed, state.setValue(BedBlock.OCCUPIED, false));
                bedBlock.onStopSleeping(level, bed);
            }
            Vec3 gridStandUp = AbstractBedBlock.findStandUpPosition(self.getType(), level, bed, facing, self.getYRot())
                .orElseGet(() -> new Vec3(bed.getX() + 0.5, bed.getY() + 1.1, bed.getZ() + 0.5));
            standUp = KontraBeds.toWorld(level, bed, gridStandUp);
        }
        if (standUp != null) {
            Vec3 bedCenter = KontraBeds.bottomCenter(level, bed);
            self.setPos(standUp.x, standUp.y, standUp.z);
            if (bedCenter != null) self.setYRot(KontraBeds.yawLookingAt(standUp, bedCenter));
            self.setXRot(0.0F);
        }
        Vec3 pos = self.position();
        self.setPose(Pose.STANDING);
        self.setPos(pos.x, pos.y, pos.z);
        clearSleepingPos();
        ci.cancel();
    }
}
