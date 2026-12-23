package com.koper.koper_lib.kender;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

class KenderBlockEntityFramesTest {
    @BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test void optionalGeometryCannotLeakFromAnActiveExtractionIntoAStoppedOne() {
        var frames = new KenderBlockEntityFrames();
        var renderer = new Renderer();
        var entity = new Entity();
        entity.active = true;
        var active = frames.extract(renderer, entity, .5f, Vec3.ZERO, null, 41, BlockPos.ZERO);
        entity.active = false;
        var stopped = frames.extract(renderer, entity, .5f, Vec3.ZERO, null, 41, BlockPos.ZERO);
        assertNotNull(active.optionalGeometry);
        assertNull(stopped.optionalGeometry);
        assertNotSame(active, stopped);
        assertEquals(2, renderer.created);
    }

    @Test void observersSeeTheActualExtractionAndReleaseTheirLifetime() {
        var frames = new KenderBlockEntityFrames();
        var events = new ArrayList<KenderBlockEntityFrames.Extraction>();
        var subscription = frames.observe(events::add);
        var renderer = new Renderer();
        var entity = new Entity();
        var local = new BlockPos.MutableBlockPos(2, 3, 4);
        var state = frames.extract(renderer, entity, .5f, Vec3.ZERO, null, 41, local);
        local.set(9, 9, 9);
        assertEquals(1, events.size());
        assertSame(state, events.getFirst().state());
        assertSame(entity, events.getFirst().blockEntity());
        assertEquals(new BlockPos(2, 3, 4), events.getFirst().local());
        assertEquals(41, events.getFirst().body());
        subscription.close();
        subscription.close();
        frames.extract(renderer, entity, .5f, Vec3.ZERO, null, 41, BlockPos.ZERO);
        assertEquals(1, events.size());
    }

    private static final class Entity extends BlockEntity {
        boolean active;
        Entity() { super(null, BlockPos.ZERO, null); }
        @Override public boolean isValidBlockState(BlockState state) { return true; }
    }

    private static final class State extends BlockEntityRenderState { Object optionalGeometry; }

    private static final class Renderer implements BlockEntityRenderer<Entity, State> {
        int created;
        @Override public State createRenderState() { created++; return new State(); }
        @Override public void extractRenderState(Entity entity, State state, float partial,
                Vec3 camera, ModelFeatureRenderer.CrumblingOverlay overlay) {
            if (entity.active) state.optionalGeometry = new Object();
        }
        @Override public void submit(State state, PoseStack pose, SubmitNodeCollector collector, CameraRenderState camera) {}
    }
}
