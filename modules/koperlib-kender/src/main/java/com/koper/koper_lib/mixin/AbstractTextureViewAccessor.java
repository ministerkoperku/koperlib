package com.koper.koper_lib.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

// getTextureView() throws while a texture has none, and kender asks about textures that may just have lost theirs
@Mixin(AbstractTexture.class)
public interface AbstractTextureViewAccessor {
    @Accessor("textureView")
    GpuTextureView koperlib$textureView();
}
