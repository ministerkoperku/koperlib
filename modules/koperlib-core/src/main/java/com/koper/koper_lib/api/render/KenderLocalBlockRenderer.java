package com.koper.koper_lib.api.render;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Quaternionf;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

@Environment(EnvType.CLIENT)
public final class KenderLocalBlockRenderer {
    @FunctionalInterface
    public interface Renderer {
        boolean submit(Context context);
    }

    public record Context(BlockState state, CompoundTag data, BlockPos localPos, BlockPos worldPos,
                          float bodyX, float bodyY, float bodyZ, Quaternionf bodyRotation,
                          float offsetX, float offsetY, float offsetZ, int packedLight) {}

    /**
     * One box of a block's local geometry: a scaled copy of a block model, in blocks from the cell's corner.
     * {@code transform}, when not null, replaces the position and scale with any affine map of the unit
     * cube into the cell's space (12 floats: the images of the x, y and z unit vectors, then the origin), so
     * a piece can be stretched and turned; it may reach past its own cell.
     */
    // source: which part of the full block's faces the piece shows, a KenderUvBox source box; null is the
    // whole texture shrunk onto the piece
    // tint: RGB every vertex colour is multiplied by, 0xFFFFFFFF for none (a painted micro piece)
    public record BakedPiece(BlockState material, float x, float y, float z, float scale, byte faceMask, float[] transform,
                             float[] source, int tint) {
        public BakedPiece(BlockState material, float x, float y, float z, float scale, byte faceMask) {
            this(material, x, y, z, scale, faceMask, null, null, 0xFFFFFFFF);
        }

        public BakedPiece(BlockState material, float x, float y, float z, float scale, byte faceMask, float[] transform) {
            this(material, x, y, z, scale, faceMask, transform, null, 0xFFFFFFFF);
        }

        public BakedPiece(BlockState material, float x, float y, float z, float scale, byte faceMask, float[] transform,
                          float[] source) {
            this(material, x, y, z, scale, faceMask, transform, source, 0xFFFFFFFF);
        }

        public static BakedPiece transformed(BlockState material, float[] transform) {
            return new BakedPiece(material, 0f, 0f, 0f, 1f, (byte) 63, transform, null);
        }

        public static BakedPiece transformed(BlockState material, float[] transform, float[] source) {
            return new BakedPiece(material, 0f, 0f, 0f, 1f, (byte) 63, transform, source);
        }

        public BakedPiece withSource(float[] source) {
            return new BakedPiece(material, x, y, z, scale, faceMask, transform, source, tint);
        }

        public BakedPiece withTint(int tint) {
            return new BakedPiece(material, x, y, z, scale, faceMask, transform, source, tint);
        }
    }

    /**
     * Local geometry that does not change between frames can be baked into a big body's chunk meshes, so a
     * frame costs nothing per piece. Called from worker threads and must not touch the level.
     */
    public interface Baker {
        /** neighbours: per Direction ordinal, the bits {@link #opaqueCells} gave for that side, or -1 for a solid block. */
        List<BakedPiece> pieces(BlockState state, CompoundTag data, long[] neighbours);

        /** Which cells of this block's 4x4x4 hide what is behind them. */
        long opaqueCells(BlockState state, CompoundTag data);

        /** How much drawing one such block costs in the terms of the hull threshold: how many plain blocks it is worth. */
        default int weight() {
            return 16;
        }
    }

    // the selection outline of a targeted block with local data, when its shape is not what should be
    // outlined (a piece of something bigger, turned): affine maps of the unit cube into the cell's own
    // space (12 floats each, as BakedPiece.transform), whose box edges are drawn instead. x y z: the hit
    // in the cell, 0..1; dataAt: local data of other cells of the same body. empty or null keeps the default
    @FunctionalInterface
    public interface Outline {
        List<float[]> boxes(BlockState state, CompoundTag data, BlockPos localPos, float x, float y, float z,
                            java.util.function.Function<BlockPos, CompoundTag> dataAt);
    }

    private static final Map<Block, Outline> OUTLINES = new IdentityHashMap<>();

    public static synchronized void registerOutline(Block block, Outline outline) {
        if (block == null || outline == null) return;
        OUTLINES.put(block, outline);
    }

    public static synchronized Outline outline(Block block) {
        return OUTLINES.get(block);
    }

    private static final Map<Block, Renderer> RENDERERS = new IdentityHashMap<>();
    private static final Map<Block, Baker> BAKERS = new IdentityHashMap<>();

    private KenderLocalBlockRenderer() {}

    public static synchronized void register(Block block, Renderer renderer) {
        if (block == null || renderer == null) return;
        RENDERERS.put(block, renderer);
    }

    public static synchronized void registerBaker(Block block, Baker baker) {
        if (block == null || baker == null) return;
        BAKERS.put(block, baker);
    }

    public static synchronized Baker baker(Block block) {
        return BAKERS.get(block);
    }

    public static synchronized boolean handles(Block block) {
        return RENDERERS.containsKey(block);
    }

    public static boolean submit(Context context) {
        Renderer renderer;
        synchronized (KenderLocalBlockRenderer.class) {
            renderer = RENDERERS.get(context.state().getBlock());
        }
        return renderer != null && renderer.submit(context);
    }
}
