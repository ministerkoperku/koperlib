package com.koper.koper_lib.compat.greenmarine;

import com.koper.greenmarine.api.external.ExternalRenderers;
import com.koper.greenmarine.api.render.BlockMaterials;
import com.koper.koper_lib.kender.KenderBridge;
import com.koper.koper_lib.kender.KenderFrame;
import com.koper.koper_lib.kender.KenderSurfaces;
import net.minecraft.core.registries.BuiltInRegistries;
import org.joml.Matrix4f;

/**
 * Kender side of the GreenMarine bridge (GreenMarine docs/EXTERNAL-RENDERERS.md). Loaded only when
 * GreenMarine is installed. Kender keeps drawing its own pixels; this adds them to GreenMarine's
 * material capture, so surface RT traces kontraptions and models like terrain, and classifies block
 * meshes with GreenMarine's own block materials.
 */
public final class KenderGreenMarine {
    private static final Matrix4f VP = new Matrix4f();
    private static final float[] VP_ARRAY = new float[16];
    private static boolean loggedFailure;

    private KenderGreenMarine() {}

    public static void install() {
        if (ExternalRenderers.API_VERSION != 1) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[Kender/GreenMarine] external renderer API {} is not 1, bridge off",
                ExternalRenderers.API_VERSION);
            return;
        }
        KenderSurfaces.provider(state -> {
            var s = BlockMaterials.forBlock(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
            return new float[]{s.surfaceClass(), s.roughness()};
        });
        try {KenderMaterialAddons.install();}
        catch(LinkageError|ClassNotFoundException olderGreenMarine) {com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Kender] GreenMarine has no material addon API; keeping mesh defaults");}
        try {
            ExternalRenderers.registerMaterials("koper_lib:kender", com.koper.koper_lib.kender.KenderMaterialMaps::prepare, KenderGreenMarine::drawMaterials);
        } catch(NoSuchMethodError olderGreenMarine) {
            com.koper.koper_lib.kender.KenderMaterialMaps.provider(null);
            ExternalRenderers.registerMaterials("koper_lib:kender", KenderGreenMarine::drawMaterials);
        }
        KenderFrame.worldPassHook(KenderGreenMarine::shadeWithRays);
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Kender/GreenMarine] material capture bridge installed");
    }

    // phase B: GreenMarine's traced lighting and reflections on kender's own pixels (metal bots)
    private static void shadeWithRays(long cmd, int width, int height, float[] viewProj) {
        var out = ExternalRenderers.surfaceOutputs();
        if (!out.ready() || out.lightingView() == 0 || out.reflectionView() == 0 || out.normalDepthView() == 0) return;
        var cam = net.minecraft.client.Minecraft.getInstance().gameRenderer.mainCamera().position();
        KenderBridge.geoDrawRtOverlay(cmd, viewProj,
            (float) (cam.x - KenderFrame.renderOriginX()), (float) (cam.y - KenderFrame.renderOriginY()),
            (float) (cam.z - KenderFrame.renderOriginZ()),
            out.lightingView(), out.reflectionView(), out.normalDepthView());
    }

    private static void drawMaterials(ExternalRenderers.MaterialTarget t) {
        long ox = KenderFrame.renderOriginX(), oy = KenderFrame.renderOriginY(), oz = KenderFrame.renderOriginZ();
        // the capture runs before the world pass, where Kender normally flushes; without this the
        // captured pose would be a frame behind what Kender draws
        com.koper.koper_lib.api.render.KenderRenderAPI.flush(ox, oy, oz);
        // Kender instances are relative to its floating origin; GM's clip = P * R * (world - camera)
        VP.set(t.projection()).mul(t.viewRotation())
            .translate((float) (ox - t.cameraX()), (float) (oy - t.cameraY()), (float) (oz - t.cameraZ()));
        VP.get(VP_ARRAY);
        int drawn = KenderBridge.geoDrawMaterial(t.vkCommandBuffer(), t.width(), t.height(), VP_ARRAY,
            ExternalRenderers.VK_FORMAT_R32G32B32A32_SFLOAT, ExternalRenderers.VK_FORMAT_R16G16B16A16_SFLOAT, t.depthFormat());
        if (drawn < -2 && !loggedFailure) {
            loggedFailure = true;
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[Kender/GreenMarine] material capture refused by native ({})", drawn);
        }
    }
}
