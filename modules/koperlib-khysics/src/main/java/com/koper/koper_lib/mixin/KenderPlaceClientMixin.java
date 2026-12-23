package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KenderClientState;
import com.koper.koper_lib.kender.KenderTargeting;
import com.koper.koper_lib.network.KenderUsePayload;
import com.koper.koper_lib.physics.scope.KhysScope;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// intercepts right-click-to-place when KenderTargeting found a physics block
// also prevents vanilla from placing real blocks when targeting a physics block via ClientLevelAccessMixin
@Mixin(Minecraft.class)
public class KenderPlaceClientMixin {

    // vanilla's own right-click cooldown. startUseItem normally sets this to 4, but we cancel before it
    // runs — so we set/read it ourselves and get the exact vanilla place cadence instead of clean spam.
    @Shadow private int rightClickDelay;

    @Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true, require = 0)
    private void koperlib$physicsPlace(CallbackInfo ci) {
        Minecraft mc = (Minecraft)(Object)this;
        if (mc.player == null || mc.level == null) return;

        KenderTargeting.PhysHit hit = KenderTargeting.refreshHit(mc);
        com.koper.koper_lib.kender.KhysRecClientProbes.click(mc, "use");

        if ((rightClickDelay == 0 || KenderTargeting.freshRightClick) && FabricLoader.getInstance().isModLoaded("create")
                && com.koper.koper_lib.compat.create.KoperPhysicalTrainsClient.useControls(
                    mc, hit == null ? Float.POSITIVE_INFINITY : hit.dist())) {
            KenderTargeting.freshRightClick = false;
            rightClickDelay = 4;
            ci.cancel();
            return;
        }

        if (hit != null) {
            // vanilla gates only the HOLD path with rightClickDelay — fresh clicks always fire
            // (consumeClick loop has no delay check). gating fresh ones ate clicks.
            boolean fresh = KenderTargeting.freshRightClick;
            if (fresh) KenderTargeting.freshRightClick = false;
            else if (rightClickDelay > 0) { ci.cancel(); return; }
            rightClickDelay = 4;

            if (com.koper.koper_lib.kender.KenderUseClientHooks.fire(mc, hit)) {
                ci.cancel();
                return;
            }
            if (FabricLoader.getInstance().isModLoaded("create")
                    && com.koper.koper_lib.compat.create.KenderCreateInteractionView.tryUse(mc)) {
                ci.cancel();
                return;
            }
            // Create opens most of its screens from the client half of the click, which this path skips
            if (FabricLoader.getInstance().isModLoaded("create"))
                com.koper.koper_lib.compat.create.KenderCreateInteractionView.openClientScreen(mc);
            if (KenderClientState.getById(hit.kontraId()) != null)
                ClientPlayNetworking.send(new KenderUsePayload(hit.networkRef()));
            ci.cancel();
            return;
        }

        // A missed physics hit can leave a stale projected cell in vanilla’s pick.
        // A real block at the clicked position still supports ordinary placement.
        if (mc.level != null && mc.hitResult instanceof BlockHitResult blockHit
                && blockHit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
                && KenderClientState.getClientBlockStateAt(blockHit.getBlockPos()) != null
                && KhysScope.CLIENT_BLOCK_LOOKUP_BYPASS.call(() -> mc.level.getBlockState(blockHit.getBlockPos())).isAir())
            ci.cancel();
    }
}
