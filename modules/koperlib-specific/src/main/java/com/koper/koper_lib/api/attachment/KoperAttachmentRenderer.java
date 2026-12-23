package com.koper.koper_lib.api.attachment;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

@Environment(EnvType.CLIENT)
public final class KoperAttachmentRenderer {
    private static final int PREVIEW_OK = 0xa6ffd294;
    private static final int PREVIEW_BLOCKED = 0xe6ff6b65;
    // Khysics is optional here, and so is every class of its that this one names
    private static final boolean KHYSICS =
        net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("koperlib_khysics");
    private KoperAttachmentRenderer() {}

    public static void register() {
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null) return;

            var held = mc.player.getMainHandItem();
            if (KoperAttachments.hasPlacementPreview(held.getItem())
                    && !KoperAttachments.placementPreviewVetoed(held)
                    && held.getItem() instanceof BlockItem blockItem
                    && mc.hitResult instanceof BlockHitResult hit) {
                var moving = KHYSICS ? com.koper.koper_lib.kender.KenderTargeting.getHit() : null;
                BlockHitResult placementHit = moving == null ? hit : movingPlacementHit(moving);
                BlockPlaceContext placement = new BlockPlaceContext(
                    mc.player, InteractionHand.MAIN_HAND, held, placementHit);
                var state = blockItem.getBlock().getStateForPlacement(placement);
                if (state != null && KoperAttachments.rotatesPlacement(held.getItem()))
                    state = KoperPlacementClient.apply(state);
                if (state != null) {
                    if (moving != null) drawMovingPreview(context, mc, moving, placement, state);
                    else {
                        // the aimed cell is taken: the placement goes where KoperPlaceRedirect sends it
                        BlockPos target = placement.getClickedPos();
                        if (!placement.canPlace()) {
                            var to = KoperPlaceRedirect.find(placement, state);
                            if (to != null) {
                                target = to.pos();
                                state = to.state();
                            }
                        }
                        drawWorldPreview(context, mc, target, state);
                    }
                }
            }
        });

        // Gizmos must be collected before finalization to enable the pass after Kender's draws.
        LevelRenderEvents.BEFORE_GIZMOS.register(context -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null) return;
            var held = mc.player.getMainHandItem();
            if (!KoperAttachments.isTool(held.getItem())) return;

            try (var ignored = context.levelRenderer().collectPerFrameRenderThreadGizmos()) {
                for (var spot : KoperAttachmentScan.world(mc, 10, 7)) {
                    KoperAttachmentPoint point = spot.point();
                    point(context, spot.pos().getX() + point.position().x,
                        spot.pos().getY() + point.position().y,
                        spot.pos().getZ() + point.position().z,
                        new Vector3f(point.normal().getStepX(), point.normal().getStepY(),
                            point.normal().getStepZ()), point.color());
                }

                long now = System.nanoTime();
                for (var kontra : com.koper.koper_lib.api.core.KenderMovingGrids.snapshot(now)) {
                    float[] bodyPos = kontra.position();
                    float[] bodyRot = kontra.rotation();
                    if (bodyPos == null || bodyRot == null) continue;
                    var rotation = new org.joml.Quaternionf(bodyRot[0], bodyRot[1], bodyRot[2], bodyRot[3]);
                    int count = Math.min(kontra.states().length, kontra.offsets().length / 3);
                    for (int i = 0; i < count; i++) {
                        var points = KoperAttachments.points(kontra.states()[i]);
                        if (points.isEmpty()) continue;
                        for (KoperAttachmentPoint attachment : points) {
                            var local = new org.joml.Vector3f(
                                kontra.offsets()[i * 3] + (float)attachment.position().x - 0.5f,
                                kontra.offsets()[i * 3 + 1] + (float)attachment.position().y - 0.5f,
                                kontra.offsets()[i * 3 + 2] + (float)attachment.position().z - 0.5f);
                            rotation.transform(local);
                            var normal = new Vector3f(
                                attachment.normal().getStepX(), attachment.normal().getStepY(),
                                attachment.normal().getStepZ());
                            rotation.transform(normal);
                            point(context, bodyPos[0] + local.x, bodyPos[1] + local.y,
                                bodyPos[2] + local.z, normal, attachment.color());
                        }
                    }
                }

                for (var points : KoperAttachmentOverlayClient.allPoints()) {
                    for (var free : points) {
                        point(context, free.position().x, free.position().y, free.position().z,
                            new Vector3f((float) free.normal().x, (float) free.normal().y, (float) free.normal().z),
                            free.color(), free.radius());
                    }
                }

                for (var links : KoperAttachmentOverlayClient.all()) {
                    for (var link : links) {
                        segment(context, link.from(), link.to(), link.color(), link.width());
                        if (link.direction() != 0) arrow(context, link);
                    }
                }
            }
        });
    }

    // The projected mc.hitResult is deliberately in world axes so vanilla can draw cracks and an
    // outline. Placement on a moving grid does not use those axes: the server reconstructs a hit at
    // the grid's hidden logical position with the exact local face/contact point. Preview must feed
    // getStateForPlacement the same hit or FACING and micro mount U/V are mirrored after rotation.
    private static BlockHitResult movingPlacementHit(
            com.koper.koper_lib.kender.KenderTargeting.PhysHit hit) {
        BlockPos logical = hit.logicalPos();
        Vec3 point = hit.blockPoint();
        return new BlockHitResult(new Vec3(
            logical.getX() + point.x,
            logical.getY() + point.y,
            logical.getZ() + point.z),
            placementFace(hit), logical, false);
    }

    private static net.minecraft.core.Direction placementFace(
            com.koper.koper_lib.kender.KenderTargeting.PhysHit hit) {
        BlockState aimed = com.koper.koper_lib.kender.KenderTargeting.targetedState();
        return aimed != null && aimed.getBlock() instanceof com.koper.koper_lib.api.core.KoperStateShape shape
            ? shape.koperPlacementFace(aimed, hit.localFace()) : hit.localFace();
    }

    private static void drawWorldPreview(
            net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext context,
            Minecraft mc, BlockPos target, BlockState state) {
        boolean valid = mc.level.getBlockState(target).canBeReplaced()
            && state.canSurvive(mc.level, target);
        var parts = KoperAttachments.previewParts(state);
        for (var part : parts)
            if (!mc.level.getBlockState(target.offset(part.offset())).canBeReplaced()) valid = false;
        Vec3 camera = context.levelState().cameraRenderState.pos;
        var pose = context.poseStack();
        pose.pushPose();
        pose.translate(target.getX() - camera.x, target.getY() - camera.y,
            target.getZ() - camera.z);
        KoperBlockPreview.submit(pose, context.submitNodeCollector(), state, target,
            valid ? KoperBlockPreview.VALID : KoperBlockPreview.BLOCKED);
        submitPreviewEdges(context, mc, pose, state, target, valid);
        for (var part : parts) {
            BlockPos at = target.offset(part.offset());
            pose.pushPose();
            pose.translate(part.offset().getX() + part.shift().x, part.offset().getY() + part.shift().y,
                part.offset().getZ() + part.shift().z);
            KoperBlockPreview.submit(pose, context.submitNodeCollector(), part.state(), at,
                valid ? KoperBlockPreview.VALID : KoperBlockPreview.BLOCKED);
            submitPreviewEdges(context, mc, pose, part.state(), at, valid);
            pose.popPose();
        }
        pose.popPose();
    }

    private static void drawMovingPreview(
            net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext context,
            Minecraft mc, com.koper.koper_lib.kender.KenderTargeting.PhysHit hit,
            BlockPlaceContext placement, BlockState state) {
        var data = com.koper.koper_lib.kender.KenderClientState.getById(hit.kontraId());
        if (data == null) return;
        long now = System.nanoTime();
        float[] body = com.koper.koper_lib.kender.KenderClientState.renderPos(data, now);
        float[] rotation = com.koper.koper_lib.kender.KenderClientState.renderRot(data, now);
        if (body == null || rotation == null) return;
        net.minecraft.core.Direction face = placementFace(hit);
        BlockPos local = hit.localPos().relative(face);
        BlockPos logical = data.toGrid(local);
        // the aimed cell is taken: the first free cell KoperPlaceRedirect offers, as the server does
        BlockPos shift = BlockPos.ZERO;
        if (data.localMap.containsKey(local)) {
            for (var to : KoperPlaceRedirect.candidates(placement, state)) {
                BlockPos by = to.pos().subtract(placement.getClickedPos());
                if (data.localMap.containsKey(local.offset(by))) continue;
                shift = by;
                state = to.state();
                local = local.offset(by);
                logical = data.toGrid(local);
                break;
            }
        }
        boolean valid = !data.localMap.containsKey(local)
            && state.canSurvive(mc.level, logical);
        Vec3 camera = context.levelState().cameraRenderState.pos;
        var pose = context.poseStack();
        pose.pushPose();
        pose.translate(body[0] - camera.x, body[1] - camera.y, body[2] - camera.z);
        pose.rotate(new Quaternionf(rotation[0], rotation[1], rotation[2], rotation[3]));
        // newOff is the exact body-local centre used by the placement packet. Keeping the raw
        // half-cell offsets is what makes this stay glued to even-sized and rotated physics grids.
        // the hit is from the last tick, the body may have lost blocks since. one frame without a preview
        if (hit.blockIndex() * 3 + 2 >= data.offsets.length) {
            pose.popPose();
            return;
        }
        float[] from = {data.offsets[hit.blockIndex() * 3], data.offsets[hit.blockIndex() * 3 + 1], data.offsets[hit.blockIndex() * 3 + 2]};
        BlockState aimed = com.koper.koper_lib.kender.KenderTargeting.targetedState();
        Vec3 onIt = aimed != null && aimed.getBlock() instanceof com.koper.koper_lib.api.core.KoperStateShape shape
            ? shape.koperPlacementOffset(aimed, state) : null;
        if (onIt == null) onIt = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
        pose.translate(from[0] + onIt.x + shift.getX() - 0.5f, from[1] + onIt.y + shift.getY() - 0.5f,
            from[2] + onIt.z + shift.getZ() - 0.5f);
        BlockPos lightPos = BlockPos.containing(body[0], body[1], body[2]);
        KoperBlockPreview.submit(pose, context.submitNodeCollector(), state, lightPos,
            valid ? KoperBlockPreview.VALID : KoperBlockPreview.BLOCKED);
        submitPreviewEdges(context, mc, pose, state, lightPos, valid);
        pose.popPose();
    }

    private static void submitPreviewEdges(
            net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext context,
            Minecraft mc, com.mojang.blaze3d.vertex.PoseStack pose, BlockState state,
            BlockPos target, boolean valid) {
        var shape = com.koper.koper_lib.api.core.KoperBlockShapes.shape(state);
        if (shape == null || shape.isEmpty()) shape = Shapes.block();
        context.submitNodeCollector().submitShapeOutline(
            pose, shape, RenderTypes.linesTranslucent(),
            valid ? PREVIEW_OK : PREVIEW_BLOCKED, valid ? 0.8f : 1.4f, false);
        var facing = previewFacing(state);
        if (facing != null) {
            context.submitNodeCollector().submitShapeOutline(
                pose, facingMarker(facing), RenderTypes.linesTranslucent(),
                0xc4ffd294, 1.1f, false);
        }
    }

    private static net.minecraft.core.Direction previewFacing(
            net.minecraft.world.level.block.state.BlockState state) {
        if (state.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.FACING))
            return state.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.FACING);
        if (state.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING))
            return state.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING);
        return null;
    }

    private static net.minecraft.world.phys.shapes.VoxelShape facingMarker(
            net.minecraft.core.Direction facing) {
        double x = 0.5 + facing.getStepX() * 0.32;
        double y = 0.5 + facing.getStepY() * 0.32;
        double z = 0.5 + facing.getStepZ() * 0.32;
        return Shapes.or(
            Shapes.box(Math.min(0.46, x - 0.055), Math.min(0.46, y - 0.055),
                Math.min(0.46, z - 0.055), Math.max(0.54, x + 0.055),
                Math.max(0.54, y + 0.055), Math.max(0.54, z + 0.055)),
            Shapes.box(x - 0.11, y - 0.11, z - 0.11,
                x + 0.11, y + 0.11, z + 0.11));
    }

    private static final int DISC_SEGMENTS = 20;
    private static final float DISC_RADIUS = 0.105f;

    private static void point(net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext context,
                              double x, double y, double z, Vector3f normal, int color) {
        point(context, x, y, z, normal, color, DISC_RADIUS);
    }

    private static void point(net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext context,
                              double x, double y, double z, Vector3f normal, int color, float radius) {
        var pose = context.poseStack();
        Vec3 camera = context.levelState().cameraRenderState.pos;
        pose.pushPose();
        pose.translate(x - camera.x, y - camera.y, z - camera.z);
        pose.rotate(new Quaternionf().rotationTo(new Vector3f(0f, 0f, 1f), normal.normalize()));
        pose.translate(0f, 0f, 0.006f); // a hair off the face or it z-fights with it

        var collector = context.submitNodeCollector().order(1000);
        Vec3 center = new Vec3(x + normal.x * 0.006, y + normal.y * 0.006, z + normal.z * 0.006);
        Quaternionf rotation = new Quaternionf().rotationTo(new Vector3f(0, 0, 1), normal);
        Gizmos.addGizmo((primitives, alpha) -> {
            overlayFan(primitives, center, rotation, 0f, radius, dim(color, 0.4f * alpha));
            overlayFan(primitives, center, rotation, radius * 0.82f, radius, dim(color, 0.6f * alpha));
        }).setAlwaysOnTop();
        var solid = RenderTypes.debugFilledBox(); // POSITION_COLOR quads, depth-tested
        fan(collector, pose, solid, 0f, radius, color);
        fan(collector, pose, solid, radius * 0.82f, radius, brighten(color));
        pose.popPose();
    }

    private static void overlayFan(GizmoPrimitives primitives, Vec3 center, Quaternionf rotation,
                                   float inner, float outer, int color) {
        for (int i = 0; i < DISC_SEGMENTS; i++) {
            double a0 = Math.PI * 2 * i / DISC_SEGMENTS;
            double a1 = Math.PI * 2 * (i + 1) / DISC_SEGMENTS;
            primitives.addQuad(discVertex(center, rotation, inner, a0), discVertex(center, rotation, inner, a1),
                discVertex(center, rotation, outer, a1), discVertex(center, rotation, outer, a0), color);
        }
    }

    private static Vec3 discVertex(Vec3 center, Quaternionf rotation, float radius, double angle) {
        var local = new Vector3f(radius * (float) Math.cos(angle), radius * (float) Math.sin(angle), 0);
        rotation.transform(local);
        return center.add(local.x, local.y, local.z);
    }

    // circle (inner 0) or ring, as quads: one slice = inner0, inner1, outer1, outer0
    private static void fan(net.minecraft.client.renderer.OrderedSubmitNodeCollector collector,
                            com.mojang.blaze3d.vertex.PoseStack pose,
                            net.minecraft.client.renderer.rendertype.RenderType type,
                            float inner, float outer, int color) {
        collector.submitCustomGeometry(pose, type, (snap, consumer) -> {
            for (int i = 0; i < DISC_SEGMENTS; i++) {
                double a0 = Math.PI * 2 * i / DISC_SEGMENTS;
                double a1 = Math.PI * 2 * (i + 1) / DISC_SEGMENTS;
                float c0 = (float) Math.cos(a0), s0 = (float) Math.sin(a0);
                float c1 = (float) Math.cos(a1), s1 = (float) Math.sin(a1);
                consumer.addVertex(snap, inner * c0, inner * s0, 0f).setColor(color);
                consumer.addVertex(snap, inner * c1, inner * s1, 0f).setColor(color);
                consumer.addVertex(snap, outer * c1, outer * s1, 0f).setColor(color);
                consumer.addVertex(snap, outer * c0, outer * s0, 0f).setColor(color);
            }
        });
    }

    private static int dim(int argb, float factor) {
        int a = (int) (((argb >>> 24) & 0xFF) * factor);
        return (a << 24) | (argb & 0x00FFFFFF);
    }

    private static int brighten(int argb) {
        int r = Math.min(255, (int) (((argb >> 16) & 0xFF) * 1.3f + 45));
        int g = Math.min(255, (int) (((argb >> 8) & 0xFF) * 1.3f + 45));
        int b = Math.min(255, (int) ((argb & 0xFF) * 1.3f + 45));
        return (argb & 0xFF000000) | (r << 16) | (g << 8) | b;
    }

    private static void segment(net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext context,
                                Vec3 from, Vec3 to, int color, double width) {
        Vec3 delta = to.subtract(from);
        double length = delta.length();
        if (length < 1.0e-4) return;
        Vec3 mid = from.add(to).scale(0.5);
        Vector3f direction = new Vector3f((float)delta.x, (float)delta.y, (float)delta.z).normalize();
        Quaternionf rotation = new Quaternionf().rotationTo(new Vector3f(1f, 0f, 0f), direction);
        var pose = context.poseStack();
        Vec3 camera = context.levelState().cameraRenderState.pos;
        pose.pushPose();
        pose.translate(mid.x - camera.x, mid.y - camera.y, mid.z - camera.z);
        pose.rotate(rotation);
        // a thinner wire (pieces on a block's surface) draws thinner lines too, never under 1 px
        float line = (float) Math.clamp(width / 0.025 * 3.0, 1.0, 3.0);
        Gizmos.line(from, to, dim(color, 0.4f), line).setAlwaysOnTop();
        context.submitNodeCollector().order(900).submitShapeOutline(
            pose, Shapes.box(-length * 0.5, -width, -width, length * 0.5, width, width),
            RenderTypes.linesTranslucent(), color, line, false);
        pose.popPose();
    }

    private static void arrow(net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext context,
                              KoperAttachmentOverlayClient.Link link) {
        Vec3 delta = link.to().subtract(link.from());
        double length = delta.length();
        if (length < 0.3) return;
        Vec3 forward = delta.scale(link.direction() / length);
        Vec3 tip = link.from().add(delta.scale(link.direction() > 0 ? 0.62 : 0.38));
        Vec3 side = Math.abs(forward.y) < 0.85
            ? forward.cross(new Vec3(0, 1, 0)).normalize()
            : forward.cross(new Vec3(1, 0, 0)).normalize();
        Vec3 back = tip.subtract(forward.scale(0.18));
        segment(context, tip, back.add(side.scale(0.11)), link.color(), 0.035);
        segment(context, tip, back.subtract(side.scale(0.11)), link.color(), 0.035);
    }
}
