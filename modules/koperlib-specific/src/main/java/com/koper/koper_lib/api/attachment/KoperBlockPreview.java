package com.koper.koper_lib.api.attachment;

import com.koper.koper_lib.api.core.KenderGeoBridge;
import com.koper.koper_lib.api.core.KenderModelScene;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Textured ghosts, using world models and alpha blending on either graphics backend. */
public final class KoperBlockPreview {
    public static final int VALID = 0x88fff1d6;
    public static final int BLOCKED = 0xa6ff6b65;
    public static final int SELECTED = 0x48ffd294;
    private static final Identifier SCENE = Identifier.fromNamespaceAndPath("koper_lib", "block_preview");
    private static final UUID ID = UUID.randomUUID();
    private record Material(Identifier atlas, int tintIndex, boolean seeThrough) {}
    /** A quad and the face a neighbour hides it behind, or null when nothing can hide it. */
    private record Face(BakedQuad quad, Direction cull) {}
    private static final Map<BlockState, Map<Material, List<Face>>> MODELS = new HashMap<>();
    private static final Map<BlockState, BlockModelRenderState> SPECIAL = new HashMap<>();
    private static BlockModelResolver resolver;
    private static BlockStateModelSet modelSet;

    private KoperBlockPreview() {}

    // A preview has no live body identity. Equal states share a clock, independent of the aimed cell.
    // KenderModelScene invalidates this owner on world changes and resource reloads.
    /** The supplied pose maps the block's lower corner to camera space. */
    public static void submit(PoseStack pose, SubmitNodeCollector collector, BlockState state,
                              BlockPos lightPos, int tint) {
        submit(pose, collector, state, lightPos, tint, null);
    }

    /** True when a ghost neighbour on {@code side} covers that face, the way world meshing culls it. */
    public static boolean hides(BlockState self, BlockState neighbour, Direction side) {
        if (neighbour == null || neighbour.isAir()) return false;
        return neighbour.isSolidRender() || self.skipRendering(neighbour, side);
    }

    /** A ghost neighbour at an offset in the block's own frame, or null when that cell is empty. */
    @FunctionalInterface
    public interface Near { BlockState at(int dx, int dy, int dz); }

    public static final int OUTLINE_VALID = 0xe0ffd294;
    public static final int OUTLINE_BLOCKED = 0xf0ff6b65;
    public static final int OUTLINE_SELECTED = 0xf0ffc84a;

    private static boolean fullCube(BlockState state) {
        return state != null && !state.isAir() && state.getRenderShape() != RenderShape.INVISIBLE
            && state.isCollisionShapeFullBlock(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    }

    /**
     * Outline of the whole build's outer silhouette, one block at a time: an edge is drawn only where
     * the surface actually bends, so a flat wall of blocks gets one border instead of a grid.
     * Lines only, no faces, so it never hides the real blocks under it (translucent ice included).
     */
    public static void submitOutline(PoseStack pose, SubmitNodeCollector collector, BlockState state,
                                     Near near, int color, float width) {
        if (state == null || state.isAir()) return;
        if (!fullCube(state)) {
            if (state.getRenderShape() == RenderShape.INVISIBLE && !state.hasBlockEntity()) return;
            var shape = state.getShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (shape.isEmpty()) shape = net.minecraft.world.phys.shapes.Shapes.block();
            collector.submitShapeOutline(pose, shape, RenderTypes.linesTranslucent(), color, width, false);
            return;
        }
        List<float[]> edges = new ArrayList<>();
        for (Direction f : Direction.values()) {
            if (fullCube(near.at(f.getStepX(), f.getStepY(), f.getStepZ()))) continue;
            for (Direction e : Direction.values()) {
                if (e.getAxis() == f.getAxis()) continue;
                // flat continuation: the side neighbour is there and its same face is open too
                if (fullCube(near.at(e.getStepX(), e.getStepY(), e.getStepZ()))
                    && !fullCube(near.at(e.getStepX() + f.getStepX(), e.getStepY() + f.getStepY(),
                        e.getStepZ() + f.getStepZ()))) continue;
                float[] a = new float[3], b = new float[3];
                for (int axis = 0; axis < 3; axis++) {
                    int fs = step(f, axis), es = step(e, axis);
                    // 2mm off the face so the line never z-fights the block it rings
                    float v = fs != 0 ? (fs > 0 ? 1.002f : -0.002f) : es != 0 ? (es > 0 ? 1.002f : -0.002f) : -1;
                    if (v == -1) { a[axis] = -0.002f; b[axis] = 1.002f; } else { a[axis] = v; b[axis] = v; }
                }
                edges.add(a);
                edges.add(b);
            }
        }
        if (edges.isEmpty()) return;
        collector.submitCustomGeometry(pose, RenderTypes.linesTranslucent(), (snap, vertices) -> {
            for (int i = 0; i + 1 < edges.size(); i += 2) {
                float[] a = edges.get(i), b = edges.get(i + 1);
                float nx = b[0] - a[0], ny = b[1] - a[1], nz = b[2] - a[2];
                float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                nx /= len; ny /= len; nz /= len;
                vertices.addVertex(snap, a[0], a[1], a[2]).setColor(color).setNormal(snap, nx, ny, nz).setLineWidth(width);
                vertices.addVertex(snap, b[0], b[1], b[2]).setColor(color).setNormal(snap, nx, ny, nz).setLineWidth(width);
            }
        });
    }

    /**
     * The edges {@link #submitOutline} would draw for one block, appended to {@code out} as segments of
     * six floats (start xyz, end xyz) moved by (ox, oy, oz). A big build collects its whole outline once,
     * keeps it while the build does not change, and draws it with one {@link #submitLines} call instead
     * of one submit per block every frame.
     */
    public static void outlineEdges(BlockState state, Near near, float ox, float oy, float oz,
                                    it.unimi.dsi.fastutil.floats.FloatArrayList out) {
        if (state == null || state.isAir()) return;
        if (!fullCube(state)) {
            if (state.getRenderShape() == RenderShape.INVISIBLE && !state.hasBlockEntity()) return;
            var shape = state.getShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (shape.isEmpty()) shape = net.minecraft.world.phys.shapes.Shapes.block();
            shape.forAllEdges((x1, y1, z1, x2, y2, z2) -> {
                out.add(ox + (float) x1); out.add(oy + (float) y1); out.add(oz + (float) z1);
                out.add(ox + (float) x2); out.add(oy + (float) y2); out.add(oz + (float) z2);
            });
            return;
        }
        for (Direction f : Direction.values()) {
            if (fullCube(near.at(f.getStepX(), f.getStepY(), f.getStepZ()))) continue;
            for (Direction e : Direction.values()) {
                if (e.getAxis() == f.getAxis()) continue;
                if (fullCube(near.at(e.getStepX(), e.getStepY(), e.getStepZ()))
                    && !fullCube(near.at(e.getStepX() + f.getStepX(), e.getStepY() + f.getStepY(),
                        e.getStepZ() + f.getStepZ()))) continue;
                float[] a = new float[3], b = new float[3];
                for (int axis = 0; axis < 3; axis++) {
                    int fs = step(f, axis), es = step(e, axis);
                    float v = fs != 0 ? (fs > 0 ? 1.002f : -0.002f) : es != 0 ? (es > 0 ? 1.002f : -0.002f) : -1;
                    if (v == -1) { a[axis] = -0.002f; b[axis] = 1.002f; } else { a[axis] = v; b[axis] = v; }
                }
                out.add(ox + a[0]); out.add(oy + a[1]); out.add(oz + a[2]);
                out.add(ox + b[0]); out.add(oy + b[1]); out.add(oz + b[2]);
            }
        }
    }

    /** Draws segments collected by {@link #outlineEdges} in one submit, in the pose's frame. */
    public static void submitLines(PoseStack pose, SubmitNodeCollector collector, float[] lines, int color, float width) {
        if (lines == null || lines.length < 6) return;
        collector.submitCustomGeometry(pose, RenderTypes.linesTranslucent(), (snap, vertices) -> {
            for (int i = 0; i + 5 < lines.length; i += 6) {
                float nx = lines[i + 3] - lines[i], ny = lines[i + 4] - lines[i + 1], nz = lines[i + 5] - lines[i + 2];
                float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (len < 1e-6f) continue;
                nx /= len; ny /= len; nz /= len;
                vertices.addVertex(snap, lines[i], lines[i + 1], lines[i + 2]).setColor(color).setNormal(snap, nx, ny, nz).setLineWidth(width);
                vertices.addVertex(snap, lines[i + 3], lines[i + 4], lines[i + 5]).setColor(color).setNormal(snap, nx, ny, nz).setLineWidth(width);
            }
        });
    }

    private static int step(Direction d, int axis) {
        return axis == 0 ? d.getStepX() : axis == 1 ? d.getStepY() : d.getStepZ();
    }

    /**
     * Multi-block ghosts pass {@code culled}: given a face in the block's own frame, true when
     * another ghost block sits there. Without it every inner wall shows through every other one.
     * Submit far blocks first so the alpha layers blend in order.
     */
    public static void submit(PoseStack pose, SubmitNodeCollector collector, BlockState state,
                              BlockPos lightPos, int tint, java.util.function.Predicate<Direction> culled) {
        submit(pose, collector, state, lightPos, tint, culled, null);
    }

    // source: which part of the block's faces to show (a KenderUvBox source box), for a ghost drawn as a tile
    // of something bigger; null shows the whole texture
    public static void submit(PoseStack pose, SubmitNodeCollector collector, BlockState state,
                              BlockPos lightPos, int tint, java.util.function.Predicate<Direction> culled, float[] uvSource) {
        if (state == null || state.isAir()) return;
        Minecraft mc = Minecraft.getInstance();
        int light = mc.level == null ? LightCoordsUtil.FULL_BRIGHT
            : LightCoordsUtil.getLightCoords(mc.level, lightPos);
        if (KenderGeoBridge.binding(state) != null) {
            KenderModelScene.submit(collector, new KenderModelScene.Context(
                KenderModelScene.owner(SCENE, ID), new BlockPos(Block.getId(state), 0, 0), state, pose.last(), light, tint));
            return;
        }
        // Joint helpers have no visible model; resolving them would draw the missing-texture cube.
        if (state.getRenderShape() == RenderShape.INVISIBLE && !state.hasBlockEntity()) return;
        var current = mc.getModelManager().getBlockStateModelSet();
        if (current != modelSet) {
            MODELS.clear();
            SPECIAL.clear();
            resolver = new BlockModelResolver(mc.getModelManager());
            modelSet = current;
        }
        var batches = MODELS.computeIfAbsent(state, key -> {
            List<BlockStateModelPart> parts = new ArrayList<>();
            if (key.getRenderShape() != RenderShape.INVISIBLE)
                current.get(key).collectParts(RandomSource.create(42), parts);
            List<Face> result = new ArrayList<>();
            for (var part : parts) {
                for (var quad : part.getQuads(null)) result.add(new Face(quad, null));
                for (Direction face : Direction.values())
                    for (var quad : part.getQuads(face)) result.add(new Face(quad, face));
            }
            Map<Material, List<Face>> grouped = new java.util.LinkedHashMap<>();
            for (var face : result) {
                var info = face.quad().materialInfo();
                var material = new Material(info.sprite().atlasLocation(), info.tintIndex(),
                    info.layer() == net.minecraft.client.renderer.chunk.ChunkSectionLayer.TRANSLUCENT);
                grouped.computeIfAbsent(material, ignored -> new ArrayList<>()).add(face);
            }
            return grouped;
        });
        if (batches.isEmpty()) {
            // Chest, bed and other special display models have no world quads. Keep their renderer.
            var special = SPECIAL.computeIfAbsent(state, key -> {
                var made = new BlockModelRenderState();
                resolver.update(made, key, BlockDisplayContext.create());
                return made;
            });
            special.submit(pose, collector, light, OverlayTexture.NO_OVERLAY, 0);
            return;
        }
        boolean[] hidden = new boolean[6];
        if (culled != null) for (Direction d : Direction.values()) hidden[d.ordinal()] = culled.test(d);
        for (var batch : batches.entrySet()) {
            // ice, stained glass, slime: the texture is see-through already. stacking the ghost's own
            // alpha on top made a carried ice tower basically vanish, so keep only the tint colour
            int color = batch.getKey().seeThrough() ? tint | 0xff000000 : tint;
            int tintIndex = batch.getKey().tintIndex();
            if (tintIndex >= 0 && mc.level != null) {
                var source = mc.getBlockColors().getTintSource(state, tintIndex);
                if (source != null) color = ARGB.multiply(color,
                    0xff000000 | source.colorInWorld(state, mc.level, lightPos));
            }
            final int vertexColor = color;
            collector.submitCustomGeometry(pose,
                // Cull variant: back faces of a translucent ghost are what made it look like soup.
                RenderTypes.entityTranslucentCull(batch.getKey().atlas()), (snap, vertices) -> {
                    var normal = new Vector3f();
                    var point = new Vector3f();
                    float[] xyz = new float[12], uvs = new float[8];
                    boolean cut = !com.koper.koper_lib.api.render.KenderUvBox.whole(uvSource);
                    for (var face : batch.getValue()) {
                        if (face.cull() != null && hidden[face.cull().ordinal()]) continue;
                        var quad = face.quad();
                        snap.transformNormal(quad.direction().getUnitVec3f(), normal);
                        for (int i = 0; i < 4; i++) {
                            var at = quad.position(i);
                            xyz[i * 3] = at.x(); xyz[i * 3 + 1] = at.y(); xyz[i * 3 + 2] = at.z();
                            long uv = quad.packedUV(i);
                            uvs[i * 2] = UVPair.unpackU(uv); uvs[i * 2 + 1] = UVPair.unpackV(uv);
                        }
                        if (cut) com.koper.koper_lib.api.render.KenderUvBox.remap(xyz, uvs, uvSource);
                        for (int i = 0; i < 4; i++) {
                            snap.pose().transformPosition(quad.position(i), point);
                            vertices.addVertex(point.x, point.y, point.z, vertexColor,
                                uvs[i * 2], uvs[i * 2 + 1], OverlayTexture.NO_OVERLAY, light,
                                normal.x, normal.y, normal.z);
                        }
                    }
                });
        }
    }
}
