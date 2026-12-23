package com.koper.koper_lib.kfx;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/**
 * The texture {@link KfxPaint#sprite} draws from: a strip of 8x8 pixel sprites. The first eight are
 * vanilla's dust frames (textures/particle/generic_0..7), built from their pixel masks so a KFX cloud
 * can look exactly like vanilla dust and still be one quad per mote.
 */
final class KfxSprites {
    static final Identifier TEXTURE = Identifier.fromNamespaceAndPath("koper_lib", "kfx/sprites");
    // bit y*8+x set = opaque pixel, read off the vanilla 26.3 generic_N.png alpha
    private static final long[] MASKS = {
        0x0000001000000000L, 0x0000001008000000L, 0x0010003008000000L, 0x0010383008200000L,
        0x0010783018280000L, 0x0014783458280000L, 0x08547836D82C1000L, 0x2CD47A36D92C7208L,
    };
    static final int COUNT = MASKS.length;
    private static boolean uploaded;

    private KfxSprites() {}

    static float u0(int sprite) {
        return Math.clamp(sprite, 0, COUNT - 1) / (float) COUNT;
    }

    static float u1(int sprite) {
        return (Math.clamp(sprite, 0, COUNT - 1) + 1) / (float) COUNT;
    }

    static boolean upload() {
        if (uploaded) return true;
        try {
            NativeImage img = new NativeImage(8 * COUNT, 8, true);
            for (int i = 0; i < COUNT; i++)
                for (int y = 0; y < 8; y++)
                    for (int x = 0; x < 8; x++)
                        img.setPixel(i * 8 + x, y, (MASKS[i] >>> (y * 8 + x) & 1) != 0 ? 0xFFFFFFFF : 0);
            Minecraft.getInstance().getTextureManager().register(TEXTURE, new DynamicTexture(() -> "kfx/sprites", img));
            uploaded = true;
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }
}
