package com.koper.koper_lib.mixin;

import net.minecraft.client.renderer.rendertype.RenderSetup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(targets = "com.zurrtum.create.client.catnip.render.PonderRenderTypes")
public class KontraCreateOutlinerMixin {
    @ModifyArg(method = {"<clinit>", "lambda$static$1"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/rendertype/RenderSetup$RenderSetupBuilder;setOutline(Lnet/minecraft/client/renderer/rendertype/RenderSetup$OutlineProperty;)Lnet/minecraft/client/renderer/rendertype/RenderSetup$RenderSetupBuilder;"), index = 0)
    private static RenderSetup.OutlineProperty koperlib$worldSelection(RenderSetup.OutlineProperty outline) {
        // These are colored world meshes, not the depthless entity glow mask. Vulkan cannot bind
        // their depth-tested pipelines in the entity outline pass (its pipeline handle is zero).
        return outline == RenderSetup.OutlineProperty.IS_OUTLINE ? RenderSetup.OutlineProperty.NONE : outline;
    }
}
