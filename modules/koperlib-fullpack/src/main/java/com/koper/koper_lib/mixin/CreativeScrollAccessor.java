package com.koper.koper_lib.mixin;

import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

// a sub-tab swaps the grid's items; the scroll bar has to start at the top with them
@Mixin(CreativeModeInventoryScreen.class)
public interface CreativeScrollAccessor {
    @Accessor("scrollOffs")
    void koperlib$setScrollOffs(float value);
}
