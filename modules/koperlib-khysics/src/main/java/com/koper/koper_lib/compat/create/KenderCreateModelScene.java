package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.api.core.KenderGeoBridge;
import com.koper.koper_lib.api.core.KenderModelScene;
import com.mojang.blaze3d.vertex.PoseStack;
import com.zurrtum.create.client.content.contraptions.render.ClientContraption;
import com.zurrtum.create.content.contraptions.AbstractContraptionEntity;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Adapts any Create child scene to the shared extension-model renderer. */
public final class KenderCreateModelScene {
    public interface Registration extends AutoCloseable { @Override void close(); }
    public record Submission(KenderModelScene.Context context, KenderModelScene.Result result) {}
    public record BlockModel(BlockPos local, BlockState state, PoseStack.Pose localToEntity, int light) {
        public BlockModel { local = local.immutable(); localToEntity = localToEntity.copy(); }
        @Override public PoseStack.Pose localToEntity() { return localToEntity.copy(); }
    }
    public record Snapshot(KenderModelScene.Owner owner, List<BlockModel> blocks) {
        public Snapshot { blocks = List.copyOf(blocks); }
    }
    public static final Snapshot EMPTY = new Snapshot(null, List.of());

    private record Membership(KenderModelScene.Owner owner, ClientContraption scene, int version,
                              List<BlockPos> candidates) {}
    private static final Identifier SOURCE = Identifier.parse("create:contraption");
    private static final Map<Integer, Membership> MEMBERS = new HashMap<>();
    private static final CopyOnWriteArrayList<Consumer<Submission>> OBSERVERS = new CopyOnWriteArrayList<>();

    private KenderCreateModelScene() {}

    public static void install() {
        ClientEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            Membership removed = MEMBERS.remove(entity.getId());
            if (removed != null) KenderModelScene.dispose(removed.owner());
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            for (Membership membership : MEMBERS.values()) KenderModelScene.dispose(membership.owner());
            MEMBERS.clear();
        });
    }

    public static Registration observe(Consumer<Submission> observer) {
        Consumer<Submission> owned = event -> observer.accept(event);
        OBSERVERS.add(owned);
        return () -> OBSERVERS.remove(owned);
    }

    public static boolean hasTrackedOwner(java.util.UUID identity) {
        return MEMBERS.values().stream().anyMatch(member -> member.owner().identity().equals(identity));
    }

    public static Snapshot capture(AbstractContraptionEntity entity, ClientContraption scene,
            PoseStack.Pose transform, float partialTick) {
        var owner = KenderModelScene.owner(SOURCE, entity.getUUID());
        var rendered = scene.getRenderedBlocks();
        Membership membership = MEMBERS.get(entity.getId());
        if (membership == null || !membership.owner().equals(owner) || membership.scene() != scene
                || membership.version() != scene.structureVersion()) {
            if (membership != null && !membership.owner().equals(owner)) KenderModelScene.dispose(membership.owner());
            var candidates = new ArrayList<BlockPos>();
            for (BlockPos pos : rendered.positions()) {
                BlockState state = rendered.lookup().apply(pos);
                Object binding = KenderGeoBridge.binding(state);
                if (KenderGeoBridge.rendersOnMovingGrid(binding)) candidates.add(pos.immutable());
            }
            membership = new Membership(owner, scene, scene.structureVersion(), List.copyOf(candidates));
            MEMBERS.put(entity.getId(), membership);
        }
        if (membership.candidates().isEmpty()) return EMPTY;
        var blocks = new ArrayList<BlockModel>(membership.candidates().size());
        var pose = new PoseStack();
        for (BlockPos pos : membership.candidates()) {
            BlockState state = rendered.lookup().apply(pos);
            if (state.isAir()) continue;
            pose.last().set(transform);
            pose.translate(pos.getX(), pos.getY(), pos.getZ());
            Vec3 world = entity.toGlobalVector(Vec3.atCenterOf(pos), partialTick);
            int light = LightCoordsUtil.getLightCoords(entity.level(), BlockPos.containing(world));
            blocks.add(new BlockModel(pos, state, pose.last(), light));
        }
        return new Snapshot(owner, blocks);
    }

    public static void submit(Snapshot snapshot, PoseStack outer, SubmitNodeCollector collector) {
        if (snapshot == null || snapshot.blocks().isEmpty()) return;
        var pose = new PoseStack();
        for (BlockModel block : snapshot.blocks()) {
            pose.last().set(outer.last());
            pose.mulPose(block.localToEntity().pose());
            var context = new KenderModelScene.Context(snapshot.owner(), block.local(), block.state(),
                pose.last(), block.light(), 0xFFFFFFFF);
            var result = KenderModelScene.submit(collector, context);
            if (!OBSERVERS.isEmpty()) {
                var event = new Submission(context, result);
                for (var observer : OBSERVERS) observer.accept(event);
            }
        }
    }
}
