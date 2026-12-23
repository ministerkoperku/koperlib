package com.koper.koper_lib.kender;

import com.koper.koper_lib.physics.KhysDryHull;
import com.koper.koper_lib.physics.scope.KhysScope;
import com.mojang.blaze3d.vertex.VertexConsumer;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.Map;

/** Clips world water faces to the dry interior of a hull. */
final class KhysHullWaterMask {
    private static final float DEPTH_BIAS = 0.008f;
    private static final Direction[] DIRECTIONS = Direction.values();
    private static FluidStateModelSet models;
    private static FluidRenderer renderer;

    private final FloatArrayList surfaces = new FloatArrayList();
    private final FloatArrayList mesh = new FloatArrayList();
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos neighbour = new BlockPos.MutableBlockPos();
    private final Vector3f a = new Vector3f(), b = new Vector3f(), c = new Vector3f();
    private final Vector3f camera = new Vector3f();
    private final Vector3f vertex = new Vector3f();
    private final Quaternionf inverse = new Quaternionf();
    private final float[] polygon = new float[30], scratch = new float[30];
    private int originX, originY, originZ;

    void collect(ClientLevel level, KhysDryHull.Book book, float x, float y, float z, Quaternionf rotation) {
        surfaces.clear();
        originX = (int) Math.floor(x);
        originY = (int) Math.floor(y);
        originZ = (int) Math.floor(z);
        var seen = new LongOpenHashSet();
        var expanded = new LongOpenHashSet();
        for (int pocket = 0; pocket < book.pocketCount(); pocket++) {
            for (long key : book.pocketCells(pocket)) {
                if (!book.dry(key)) continue;
                vertex.set(BlockPos.getX(key) + book.shiftX, BlockPos.getY(key) + book.shiftY, BlockPos.getZ(key) + book.shiftZ);
                rotation.transform(vertex);
                int bx = (int) Math.floor(vertex.x + x);
                int by = (int) Math.floor(vertex.y + y);
                int bz = (int) Math.floor(vertex.z + z);
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = by + dy;
                    long sample = BlockPos.asLong(bx, yy, bz);
                    if (!expanded.add(sample)) continue;
                    for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                        pos.set(bx + dx, yy, bz + dz);
                        if (!seen.add(pos.asLong()) || !exposedWater(level, pos)) continue;
                        collectFaces(level, pos);
                    }
                }
            }
        }
    }

    private boolean exposedWater(ClientLevel level, BlockPos at) {
        if (!level.isLoaded(at) || !level.getFluidState(at).is(FluidTags.WATER)) return false;
        for (Direction direction : DIRECTIONS) {
            if (!level.getFluidState(neighbour.setWithOffset(at, direction)).is(FluidTags.WATER)) return true;
        }
        return false;
    }

    private void collectFaces(ClientLevel level, BlockPos at) {
        var set = Minecraft.getInstance().getModelManager().getFluidStateModelSet();
        if (set != models) {
            models = set;
            renderer = new FluidRenderer(set);
        }
        var collector = new SurfaceVertices(at.getX() - originX, at.getY() - originY, at.getZ() - originZ,
            at.getX() & 15, at.getY() & 15, at.getZ() & 15);
        try (var ignored = KhysScope.CLIENT_BLOCK_LOOKUP_BYPASS.enter()) {
            var state = level.getBlockState(at);
            renderer.tesselate(level, at, layer -> collector, state, state.getFluidState());
        }
    }

    float[] clipped(KhysDryHull.Book book, Map<BlockPos, BlockState> blocks,
                    float x, float y, float z, Quaternionf rotation, double rx, double ry, double rz) {
        if (surfaces.isEmpty()) return new float[0];
        mesh.clear();
        rotation.conjugate(inverse);
        inverse.transform(camera.set((float) -rx, (float) -ry, (float) -rz));
        float ox = originX - x, oy = originY - y, oz = originZ - z;
        for (int i = 0; i < surfaces.size(); i += 12) {
            bodyVertex(a, i, ox, oy, oz);
            bodyVertex(b, i + 3, ox, oy, oz);
            bodyVertex(c, i + 6, ox, oy, oz);
            clipTriangle(book, blocks, a, b, c);
            bodyVertex(b, i + 9, ox, oy, oz);
            clipTriangle(book, blocks, a, c, b);
        }
        return mesh.toFloatArray();
    }

    private void bodyVertex(Vector3f out, int i, float x, float y, float z) {
        inverse.transform(out.set(surfaces.getFloat(i) + x, surfaces.getFloat(i + 1) + y, surfaces.getFloat(i + 2) + z));
    }

    private void clipTriangle(KhysDryHull.Book book, Map<BlockPos, BlockState> blocks, Vector3f first, Vector3f second, Vector3f third) {
        int x0 = cell(Math.min(first.x, Math.min(second.x, third.x)), book.shiftX);
        int x1 = cell(Math.max(first.x, Math.max(second.x, third.x)), book.shiftX);
        int y0 = cell(Math.min(first.y, Math.min(second.y, third.y)), book.shiftY);
        int y1 = cell(Math.max(first.y, Math.max(second.y, third.y)), book.shiftY);
        int z0 = cell(Math.min(first.z, Math.min(second.z, third.z)), book.shiftZ);
        int z1 = cell(Math.max(first.z, Math.max(second.z, third.z)), book.shiftZ);
        for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) {
            if (!maskCell(book, blocks, x, y, z)) continue;
            put(polygon, 0, first);
            put(polygon, 1, second);
            put(polygon, 2, third);
            float cx = x + book.shiftX, cy = y + book.shiftY, cz = z + book.shiftZ;
            int n = clip(polygon, scratch, 3, 0, cx - 0.5f, 1);
            n = clip(scratch, polygon, n, 0, cx + 0.5f, -1);
            n = clip(polygon, scratch, n, 1, cy - 0.5f, 1);
            n = clip(scratch, polygon, n, 1, cy + 0.5f, -1);
            n = clip(polygon, scratch, n, 2, cz - 0.5f, 1);
            n = clip(scratch, polygon, n, 2, cz + 0.5f, -1);
            for (int v = 1; v + 1 < n; v++) {
                emit(0);
                emit(v);
                emit(v + 1);
                emit(v + 1);
            }
        }
    }

    private boolean maskCell(KhysDryHull.Book book, Map<BlockPos, BlockState> blocks, int x, int y, int z) {
        if (dryCell(book, BlockPos.asLong(x, y, z))) return true;
        BlockState shell = blocks.get(pos.set(x, y, z));
        if (shell == null || shell.isAir()) return false;
        // Hull blocks occupy the cell between the dry cabin and the outside water. Not only opaque ones:
        // a stair or slab there left the world water in its empty half drawn inside the cabin (owner
        // 2026-11-28: a wall of water under a stair below the waterline). A gap in the hull is no
        // matter here, the cabin would not be dry
        for (Direction dir : DIRECTIONS) {
            if (dryCell(book, BlockPos.asLong(x + dir.getStepX(), y + dir.getStepY(), z + dir.getStepZ()))) return true;
        }
        return false;
    }

    private static boolean dryCell(KhysDryHull.Book book, long key) {
        int pocket = book.pocketAt(key);
        return pocket >= 0 && book.dry(key);
    }

    private static int cell(float value, float shift) {
        return (int) Math.floor(value - shift + 0.5f);
    }

    private static void put(float[] vertices, int index, Vector3f value) {
        vertices[index * 3] = value.x;
        vertices[index * 3 + 1] = value.y;
        vertices[index * 3 + 2] = value.z;
    }

    private void emit(int i) {
        int at = 3 * i;
        vertex.set(polygon[at], polygon[at + 1], polygon[at + 2]);
        float distance = vertex.distance(camera);
        if (distance > DEPTH_BIAS) vertex.lerp(camera, DEPTH_BIAS / distance);
        mesh.add(vertex.x);
        mesh.add(vertex.y);
        mesh.add(vertex.z);
    }

    static int clip(float[] src, float[] dst, int count, int axis, float bound, int sign) {
        if (count == 0) return 0;
        int written = 0;
        int prev = (count - 1) * 3;
        float before = (src[prev + axis] - bound) * sign;
        for (int i = 0; i < count; i++) {
            int next = i * 3;
            float after = (src[next + axis] - bound) * sign;
            if ((before >= 0f) != (after >= 0f)) {
                float t = before / (before - after);
                for (int d = 0; d < 3; d++) dst[written++] = src[prev + d] + (src[next + d] - src[prev + d]) * t;
            }
            if (after >= 0f) for (int d = 0; d < 3; d++) dst[written++] = src[next + d];
            prev = next;
            before = after;
        }
        return written / 3;
    }

    private final class SurfaceVertices implements VertexConsumer {
        private final int x, y, z, sx, sy, sz;

        SurfaceVertices(int x, int y, int z, int sx, int sy, int sz) {
            this.x = x; this.y = y; this.z = z;
            this.sx = sx; this.sy = sy; this.sz = sz;
        }

        @Override public VertexConsumer addVertex(float vx, float vy, float vz) {
            surfaces.add(vx - sx + x);
            surfaces.add(vy - sy + y);
            surfaces.add(vz - sz + z);
            return this;
        }

        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setColor(int argb) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }
}
