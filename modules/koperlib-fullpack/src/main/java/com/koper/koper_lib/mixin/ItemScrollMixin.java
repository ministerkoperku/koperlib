package com.koper.koper_lib.mixin;

import com.koper.koper_lib.loader.ContentRegistry;
import com.koper.koper_lib.network.ItemScrollPayload;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.core.registries.BuiltInRegistries;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a pack item with "scroll": true takes the wheel while Ctrl or Alt is held: the hotbar stays put
// and the turn goes to the item's Lua. a plain wheel still changes slot
@Environment(EnvType.CLIENT)
@Mixin(MouseHandler.class)
public abstract class ItemScrollMixin {

    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void koperlib$itemScroll(long window, double xOffset, double yOffset, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.gui.screen() != null || yOffset == 0) return;
        boolean ctrl = mc.hasControlDown(), alt = mc.hasAltDown();
        if (!ctrl && !alt) return;
        var data = ContentRegistry.getItemData(BuiltInRegistries.ITEM.getKey(mc.player.getMainHandItem().getItem()));
        if (data == null || !data.scroll || !ClientPlayNetworking.canSend(ItemScrollPayload.TYPE)) return;
        ClientPlayNetworking.send(new ItemScrollPayload(yOffset > 0 ? 1 : -1, ctrl, mc.hasShiftDown(), alt));
        ci.cancel();
    }
}
