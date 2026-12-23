package com.koper.koper_lib.api.core;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.function.Function;

/** Main-Kender block outline hook. Kodel installs model-aware shapes when present. */
public final class KoperBlockShapes {
    private static volatile Function<BlockState, VoxelShape> provider;
    private static volatile Function<BlockState, java.util.List<net.minecraft.world.phys.AABB>> boxProvider;

    private KoperBlockShapes() {}

    public static void install(Function<BlockState, VoxelShape> value) { provider = value; }

    public static void installBoxes(Function<BlockState, java.util.List<net.minecraft.world.phys.AABB>> value) { boxProvider = value; }

    /**
     * The model's own boxes for this state, block-local, not joined into a shape; null when no model
     * supplies them. Joining a large model's boxes is what costs, so callers that only need the
     * boxes take them from here.
     */
    public static java.util.List<net.minecraft.world.phys.AABB> boxes(BlockState state) {
        var current = boxProvider;
        return current == null ? null : current.apply(state);
    }

    public static VoxelShape shape(BlockState state) {
        Function<BlockState, VoxelShape> current = provider;
        if (current == null) return Shapes.block();
        VoxelShape shape = current.apply(state);
        return shape == null ? Shapes.block() : shape;
    }
}
