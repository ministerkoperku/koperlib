package com.koper.koper_lib.physics;

import com.koper.koper_lib.kender.KenderClientState;
import com.koper.koper_lib.kender.KenderRenderer;
import com.koper.koper_lib.kender.KenderTargeting;
import com.koper.koper_lib.kender.KontraRideClient;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry;
import com.koper.koper_lib.api.core.KenderMovingGrids;

/** Client lifecycle for Khysics and its Kender adapter. */
public final class KoperKhysicsClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("create")) {
            com.koper.koper_lib.compat.create.CreateClientBlockEntityUpdates.install(KenderClientState.blockEntityUpdates());
            com.koper.koper_lib.compat.create.KenderCreateModelScene.install();
            com.koper.koper_lib.compat.create.KoperPhysicalTrainsClient.install();
            com.koper.koper_lib.compat.create.KoperTrainCouplingsClient.install();
        }
        // optional GreenMarine ray geometry for kontraptions; the bridge class needs GM on the classpath
        if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("greenmarine")) {
            try { Class.forName("com.koper.koper_lib.compat.greenmarine.KhysicsGreenMarine").getMethod("install").invoke(null); }
            catch (Throwable t) { com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[Khysics/GreenMarine] bridge failed to install", t); }
        }
        net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback.EVENT.register((stack, context, flag, lines) -> {
            if (flag.isAdvanced()) com.koper.koper_lib.physics.weight.KhysWeightTooltip.add(stack, lines);
        });
        KenderRenderer.init();
        com.koper.koper_lib.physics.body.KhysTethersClient.init();
        com.koper.koper_lib.physics.body.KhysRopeMoves.init();
        KenderTargeting.init();
        KontraRideClient.register();
        com.koper.koper_lib.kender.KhysGrabClient.register();
        KhysicsNetworking.initClient();
        com.koper.koper_lib.kender.KontraRagdollClient.init();
        com.koper.koper_lib.kender.VanillaEntityKender.AFTER_POSE = com.koper.koper_lib.kender.KontraRagdollClient::applyBones;
        KontraClimb.CLIENT = KenderClientState::currentStateAt;
        KontraClimb.CLIENT_POINT = KenderClientState::currentStateAt;
        KontraBeds.CLIENT = (bed, x, y, z) -> {
            var grid = KenderClientState.getByLogical(bed);
            return grid != null ? KenderClientState.boundGridPointToWorld(grid, x, y, z) : null;
        };
        // KFX anchors on a body: drawn where the body is drawn this frame
        com.koper.koper_lib.api.core.KoperBodyPoses.installClient(id -> {
            var kontra = KenderClientState.getById(id);
            long now = System.nanoTime();
            float[] p = KenderClientState.renderPos(kontra, now), r = KenderClientState.renderRot(kontra, now);
            return p == null || r == null ? null : new float[] {p[0], p[1], p[2], r[0], r[1], r[2], r[3]};
        });
        KenderMovingGrids.install(new KenderMovingGrids.Provider() {
            @Override public java.util.List<KenderMovingGrids.Grid> snapshot(long nowNanos) {
                java.util.List<KenderMovingGrids.Grid> grids = new java.util.ArrayList<>();
                for (var kontra : KenderClientState.all()) {
                    float[] position = KenderClientState.renderPos(kontra, nowNanos);
                    float[] rotation = KenderClientState.renderRot(kontra, nowNanos);
                    if (position != null && rotation != null)
                        grids.add(new KenderMovingGrids.Grid(position, rotation, kontra.offsets, kontra.states));
                }
                return grids;
            }

            @Override public <T> T outsideGrid(java.util.function.Supplier<T> action) {
                return KenderClientState.outsideGrid(action);
            }
        });
        EntityRendererRegistry.register(KontraSeat.TYPE,
            net.minecraft.client.renderer.entity.NoopRenderer::new);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            KontraRideClient.clear();
            com.koper.koper_lib.kender.KontraRagdollClient.clear();
            com.koper.koper_lib.kender.KenderSyncClient.clear();
            KenderClientState.clear();
        });
    }
}
