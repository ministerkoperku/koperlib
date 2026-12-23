package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.kender.KenderClientState;
import com.koper.koper_lib.network.KontraTrainCouplingsPayload;
import com.mojang.blaze3d.vertex.PoseStack;
import com.zurrtum.create.client.AllPartialModels;
import com.zurrtum.create.client.catnip.render.CachedBuffers;
import com.zurrtum.create.client.catnip.render.SuperByteBufferRenderState;
import com.zurrtum.create.client.flywheel.lib.model.baked.PartialModel;
import com.zurrtum.create.client.foundation.blockEntity.renderer.SmartBlockEntityRenderer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.block.Blocks;
import org.joml.Quaternionf;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class KoperTrainCouplingsClient {
    private static final Map<UUID, KontraTrainCouplingsPayload> TRAINS = new HashMap<>();

    private KoperTrainCouplingsClient() {}

    public static void install() {
        ClientPlayNetworking.registerGlobalReceiver(KontraTrainCouplingsPayload.TYPE, (payload, context) -> {
            if (payload.links().isEmpty()) TRAINS.remove(payload.train());
            else TRAINS.put(payload.train(), payload);
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> TRAINS.clear());
        LevelRenderEvents.COLLECT_SUBMITS.register(KoperTrainCouplingsClient::render);
    }

    public static boolean renders(UUID train) {
        var state = TRAINS.get(train);
        var level = Minecraft.getInstance().level;
        return state != null && level != null && state.level().equals(level.dimension().identifier().toString());
    }

    private static void render(LevelRenderContext context) {
        if (TRAINS.isEmpty()) return;
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return;
        Vec3 camera = context.levelState().cameraRenderState.pos;
        long now = System.nanoTime();
        for (var state : TRAINS.values()) {
            if (!renders(state.train())) continue;
            for (var link : state.links()) {
                Vec3 from = anchor(link.first(), link.anchorFirst(), now);
                Vec3 to = anchor(link.second(), link.anchorSecond(), now);
                if (from == null || to == null || Math.min(from.distanceToSqr(camera), to.distanceToSqr(camera)) > 64 * 64)
                    continue;
                renderLink(context, level, camera, from, to, link.length());
            }
        }
    }

    private static void renderLink(LevelRenderContext context, ClientLevel level, Vec3 camera,
                                   Vec3 from, Vec3 to, double ropeLength) {
        Vec3 delta = to.subtract(from);
        double distance = delta.length();
        if (distance < 1e-4) return;

        submitPart(context, model(level, AllPartialModels.TRAIN_COUPLING_HEAD, from), from.subtract(camera), delta.scale(-1), 1);
        submitPart(context, model(level, AllPartialModels.TRAIN_COUPLING_HEAD, to), to.subtract(camera), delta, 1);

        // A Create cable partial spans four pixels. The gap between its heads can change every frame.
        double headDepth = 3 / 16.0;
        double span = distance - 2 * headDepth;
        if (span <= 0) return;
        Vec3 direction = delta.scale(1 / distance);
        Vec3 start = from.add(direction.scale(headDepth));
        Vec3 end = to.subtract(direction.scale(headDepth));
        double sag = Math.clamp((ropeLength - distance) * .35, 0, .45);
        int pieces = Math.clamp((int)Math.ceil(span * 4), 1, 64);
        var cable = model(level, AllPartialModels.TRAIN_COUPLING_CABLE, from.lerp(to, .5));
        Vec3 previous = start;
        for (int i = 1; i <= pieces; i++) {
            double t = (double)i / pieces;
            Vec3 next = start.lerp(end, t).add(0, -4 * t * (1 - t) * sag, 0);
            Vec3 segment = next.subtract(previous);
            submitPart(context, cable, previous.lerp(next, .5).subtract(camera), segment, (float)(4 * segment.length()));
            previous = next;
        }
    }

    private static SuperByteBufferRenderState model(ClientLevel level, PartialModel model, Vec3 at) {
        return CachedBuffers.partial(model, Blocks.AIR.defaultBlockState())
            .cardinalLighting(SmartBlockEntityRenderer.getCardinalLighting(level))
            .light(LightCoordsUtil.getLightCoords(level, BlockPos.containing(at)))
            .extractRenderState();
    }

    private static void submitPart(LevelRenderContext context, SuperByteBufferRenderState model,
                                   Vec3 at, Vec3 direction, float scale) {
        PoseStack pose = context.poseStack();
        float yaw = (float)Math.atan2(direction.x, direction.z);
        float pitch = (float)Math.atan2(direction.y, direction.horizontalDistance());
        pose.pushPose();
        pose.translate(at.x, at.y, at.z);
        pose.rotate(new Quaternionf().rotationY(yaw).rotateX(-pitch));
        pose.scale(1, 1, scale);
        model.submit(pose, context.submitNodeCollector());
        pose.popPose();
    }

    private static Vec3 anchor(long body, Vec3 local, long now) {
        var grid = KenderClientState.getById(body);
        if (grid == null) return null;
        BlockPos base = grid.toGrid(BlockPos.ZERO);
        var world = KenderClientState.boundGridPointToRender(grid, base.getX() + local.x,
            base.getY() + local.y, base.getZ() + local.z, now);
        return world == null ? null : new Vec3(world[0], world[1], world[2]);
    }
}
