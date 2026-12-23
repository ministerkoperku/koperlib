package com.koper.koper_lib.mixin;

import com.zurrtum.create.content.contraptions.Contraption;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(value = Contraption.class, remap = false)
public interface KontraCreateContraptionTrainAccess {
    @Accessor("superglue") List<AABB> koperlib$superglue();
}
