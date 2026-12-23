package com.koper.koper_lib.mixin;

import com.zurrtum.create.content.contraptions.actors.psi.PortableStorageInterfaceBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

// a physics body docks a portable storage interface the way a contraption does, so it needs the
// connection timer and the extension distance that Create keeps protected
@Mixin(value = PortableStorageInterfaceBlockEntity.class, remap = false)
public interface KontraCreateContraptionPsiAccessor {
    @Accessor("transferTimer") int koperlib$transferTimer();
    @Accessor("transferTimer") void koperlib$setTransferTimer(int timer);
    @Accessor("distance") void koperlib$setDistance(float distance);
}
