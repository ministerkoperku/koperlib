package com.koper.koper_lib.kodel;

import com.koper.koper_lib.api.core.KenderModelScene;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;

/** Uses Minecraft's geometry submission graph on both Vulkan and fallback backends. */
final class KodelModelSceneProvider implements KenderModelScene.Provider {
    private final KodelSceneClocks clocks = new KodelSceneClocks();

    @Override
    public KenderModelScene.Result submit(OrderedSubmitNodeCollector collector, KenderModelScene.Context context) {
        return KodelBlockRenderer.submitForeignModel(collector, context, clocks);
    }

    @Override public void dispose(KenderModelScene.Owner owner) { clocks.dispose(owner); }
    @Override public void clear() { clocks.clear(); }
}
