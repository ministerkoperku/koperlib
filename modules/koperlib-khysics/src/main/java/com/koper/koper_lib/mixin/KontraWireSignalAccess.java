package com.koper.koper_lib.mixin;

import net.minecraft.world.level.block.RedstoneWireBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(RedstoneWireBlock.class)
public interface KontraWireSignalAccess {
    @Accessor("shouldSignal") void koperlib$setShouldSignal(boolean signal);
}
