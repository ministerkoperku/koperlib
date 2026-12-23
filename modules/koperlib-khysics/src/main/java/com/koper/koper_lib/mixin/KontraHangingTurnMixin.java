package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraHanging;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.decoration.HangingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

// lets a body turn the painting or frame hung on it when the body itself turns a quarter
@Mixin(HangingEntity.class)
public abstract class KontraHangingTurnMixin implements KontraHanging.Turnable {
    @Shadow protected abstract void setDirection(Direction direction);

    @Override public void koperlib$turn(Direction direction) { setDirection(direction); }
}
