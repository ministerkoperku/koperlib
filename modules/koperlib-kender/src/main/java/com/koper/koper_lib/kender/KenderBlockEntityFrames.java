package com.koper.koper_lib.kender;

import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Owns frame-local extraction; persistent geometry belongs to the renderer's geometry cache. */
public final class KenderBlockEntityFrames {
    public interface Registration extends AutoCloseable {
        @Override void close();
    }

    /** Render-thread observation only. Do not retain the mutable entity/state beyond the callback. */
    public record Extraction(long sequence, long body, BlockPos local, BlockEntity blockEntity,
                             BlockEntityRenderState state) {}

    private final CopyOnWriteArrayList<Consumer<Extraction>> observers = new CopyOnWriteArrayList<>();
    private long sequence;

    public Registration observe(Consumer<Extraction> observer) {
        Objects.requireNonNull(observer, "observer");
        Consumer<Extraction> owned = observation -> observer.accept(observation);
        observers.add(owned);
        return () -> observers.remove(owned);
    }

    public <T extends BlockEntity, S extends BlockEntityRenderState> S extract(BlockEntityRenderer<T, S> renderer,
            T entity, float partialTick, Vec3 camera, ModelFeatureRenderer.CrumblingOverlay overlay,
            long body, BlockPos local) {
        S state = Objects.requireNonNull(renderer.createRenderState(), "Renderer returned no frame state");
        renderer.extractRenderState(entity, state, partialTick, camera, overlay);
        extracted(body, local, entity, state);
        return state;
    }

    void extracted(long body, BlockPos local, BlockEntity entity, BlockEntityRenderState state) {
        if (observers.isEmpty()) return;
        var event = new Extraction(++sequence, body, local.immutable(), entity, state);
        for (var observer : observers) observer.accept(event);
    }
}
