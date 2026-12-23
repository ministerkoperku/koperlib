package com.koper.koper_lib.kender;

import com.koper.koper_lib.api.render.KenderRenderAPI;
import net.minecraft.world.level.block.state.BlockState;

import java.util.function.Function;

/**
 * Surface material of block meshes for shader mods with a material pass. Kender itself has no
 * opinion: a shader mod bridge (GreenMarine) installs a provider that answers {class, roughness}
 * for a block state, so a block on a kontraption is classified exactly like the same block in terrain.
 */
public final class KenderSurfaces {
    private static volatile Function<BlockState, float[]> provider;

    private KenderSurfaces() {}

    public static void provider(Function<BlockState, float[]> p) { provider = p; }

    public static boolean active() { return provider != null; }

    static void apply(KenderRenderAPI.Mesh mesh, BlockState state) {
        Function<BlockState, float[]> p = provider;
        if (p == null || mesh == null || state == null) return;
        try {
            float[] s = p.apply(state);
            if (s != null && s.length >= 2) mesh.surface((int) s[0], s[1]);
        } catch (Throwable ignored) {}
    }
}
