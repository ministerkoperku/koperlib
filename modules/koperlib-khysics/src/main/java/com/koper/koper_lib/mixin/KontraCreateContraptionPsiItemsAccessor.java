package com.koper.koper_lib.mixin;

import com.zurrtum.create.infrastructure.items.CombinedInvWrapper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

// the item interface's handler class is package-private, so the docked body's storage goes in through this
@Mixin(targets = "com.zurrtum.create.content.contraptions.actors.psi.PortableItemInterfaceBlockEntity$InterfaceItemHandler", remap = false)
public interface KontraCreateContraptionPsiItemsAccessor {
    @Invoker("setInventory") void koperlib$setInventory(CombinedInvWrapper inventory);
}
