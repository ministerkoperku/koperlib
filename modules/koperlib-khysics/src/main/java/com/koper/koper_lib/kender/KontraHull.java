package com.koper.koper_lib.kender;

import com.koper.koper_lib.api.core.KenderGeoBridge;
import com.koper.koper_lib.api.render.KenderLocalBlockRenderer;
import com.koper.koper_lib.physics.KhysicsConfig;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The render side of a giant body. Its blocks are baked per 16^3 chunk into body-local meshes on worker
 * threads and drawn natively; a frame costs one pose call per body and a slice of chunks for level of
 * detail and light. The per-block loop in {@link KenderRenderer} only sees what cannot be baked: fluids,
 * block models with their own renderer, data-driven local geometry.
 *
 * <p>Runs on the render thread. Workers read the body's arrays and only produce bytes. A worker racing an
 * edit bakes one stale chunk, and the edit has already queued the bake that replaces it.
 */
public final class KontraHull {
    public static final int LOD_LEVELS = 4;
    private static final int HIDDEN = LOD_LEVELS;
    private static final int LAYERS = 3;
    private static final int LAYER_CUTOUT = 0, LAYER_TRANSLUCENT = 1, LAYER_SOLID = 2;
    private static final int VERTEX_BYTES = 20;
    private static final int SLICES = 8;
    private static final int UPLOAD_BYTES_PER_FRAME = 24 << 20;
    private static final float LOD_HYSTERESIS = 8f;

    private static final Map<Long, KontraHull> HULLS = new HashMap<>();
    private static final ExecutorService BAKERS = Executors.newFixedThreadPool(
        Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 6), runnable -> {
            Thread thread = new Thread(runnable, "koperlib-hull-bake");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
    private static final int MAX_BAKES_IN_FLIGHT = 32;
    private static int bakesInFlight;
    private static boolean contributorRegistered;

    // ---- what a block state bakes into, shared by every hull

    private record Quad(float[] xyz, float[] uv, Direction direction, byte nx, byte ny, byte nz, int layer, int rgb) {}
    private record StateInfo(boolean plain, int[] tints) {}

    private static final Map<BlockState, StateInfo> STATES = new ConcurrentHashMap<>();
    private static final Map<BlockState, AtomicReferenceArray<Quad[]>> QUADS = new ConcurrentHashMap<>();
    private static final Map<BlockState, Quad[]> FACES = new ConcurrentHashMap<>();
    private static final Set<String> COMPLAINED = ConcurrentHashMap.newKeySet();
    private static volatile Identifier atlasId;
    private static final Quad[] NO_QUADS = new Quad[0];

    private static void complainOnce(String key, String message, Object... args) {
        if (COMPLAINED.add(key)) com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(message, args);
    }

    private static List<BlockStateModelPart> partsOf(BlockState state) {
        var model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
        List<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(RandomSource.create(42), parts);
        return parts;
    }

    // render thread only: tint sources and context-aware models may touch the level
    private static StateInfo classify(BlockState state, KontraMovingBlockState context, BlockPos pos) {
        StateInfo known = STATES.get(state);
        if (known != null) return known;
        StateInfo info = new StateInfo(false, new int[0]);
        try {
            info = inspect(state, context, pos);
        } catch (Throwable broken) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KontraHull] cannot bake {}, it stays on the per-block path", state, broken);
        }
        STATES.put(state, info);
        return info;
    }

    private static StateInfo inspect(BlockState state, KontraMovingBlockState context, BlockPos pos) {
        StateInfo special = new StateInfo(false, new int[0]);
        if (state.getRenderShape() != RenderShape.MODEL) return special;
        if (KenderLocalBlockRenderer.handles(state.getBlock())) return special;
        if (KenderGeoBridge.rendersOnMovingGrid(KenderGeoBridge.binding(state))) return special;
        var model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
        // a model that asks its neighbours for its shape cannot share a bake with its own state
        if (com.koper.koper_lib.compat.create.KenderModelContext.collectWithContext(
                model, context, pos, state, RandomSource.create(42), new ArrayList<BlockStateModelPart>())) return special;
        int maxTint = -1;
        for (BlockStateModelPart part : partsOf(state)) {
            for (Direction direction : Direction.values())
                for (BakedQuad quad : part.getQuads(direction)) {
                    if (!sameAtlas(quad, state)) return special;
                    maxTint = Math.max(maxTint, quad.materialInfo().tintIndex());
                }
            for (BakedQuad quad : part.getQuads(null)) {
                if (!sameAtlas(quad, state)) return special;
                maxTint = Math.max(maxTint, quad.materialInfo().tintIndex());
            }
        }
        int[] tints = new int[maxTint + 1];
        for (int index = 0; index <= maxTint; index++) {
            int rgb = 0xFFFFFF;
            var source = Minecraft.getInstance().getBlockColors().getTintSource(state, index);
            if (source != null) rgb = source.colorInWorld(state, context, pos) & 0xFFFFFF;
            tints[index] = rgb;
        }
        return new StateInfo(true, tints);
    }

    private static boolean sameAtlas(BakedQuad quad, BlockState state) {
        Identifier atlas = quad.materialInfo().sprite().atlasLocation();
        if (atlasId == null) atlasId = atlas;
        if (atlas.equals(atlasId)) return true;
        complainOnce("atlas:" + state.getBlock(), "[KontraHull] {} uses atlas {}, baked hulls read {}; it stays on the per-block path",
            state.getBlock(), atlas, atlasId);
        return false;
    }

    private static Quad toQuad(BakedQuad quad, int[] tints) {
        float[] xyz = new float[12], uv = new float[8];
        for (int corner = 0; corner < 4; corner++) {
            var position = quad.position(corner);
            xyz[corner * 3] = position.x(); xyz[corner * 3 + 1] = position.y(); xyz[corner * 3 + 2] = position.z();
            long packed = quad.packedUV(corner);
            uv[corner * 2] = UVPair.unpackU(packed); uv[corner * 2 + 1] = UVPair.unpackV(packed);
        }
        var normal = quad.direction().getUnitVec3f();
        var info = quad.materialInfo();
        int layer = info.layer().translucent() ? LAYER_TRANSLUCENT
            : info.layer() == ChunkSectionLayer.SOLID ? LAYER_SOLID : LAYER_CUTOUT;
        int rgb = info.tintIndex() >= 0 && info.tintIndex() < tints.length ? tints[info.tintIndex()] : 0xFFFFFF;
        return new Quad(xyz, uv, quad.direction(), (byte)Math.round(normal.x() * 127), (byte)Math.round(normal.y() * 127),
            (byte)Math.round(normal.z() * 127), layer, rgb);
    }

    private static boolean visible(int mask, Direction direction) {
        int bit = switch (direction) {
            case EAST -> 0; case WEST -> 1; case UP -> 2; case DOWN -> 3; case SOUTH -> 4; case NORTH -> 5;
        };
        return (mask & 1 << bit) != 0;
    }

    private static Quad[] quadsOf(BlockState state, int mask, StateInfo info) {
        var byMask = QUADS.computeIfAbsent(state, ignored -> new AtomicReferenceArray<>(64));
        Quad[] cached = byMask.get(mask & 63);
        if (cached != null) return cached;
        List<Quad> out = new ArrayList<>();
        for (BlockStateModelPart part : partsOf(state)) {
            for (BakedQuad quad : part.getQuads(null)) out.add(toQuad(quad, info.tints()));
            for (Direction direction : Direction.values())
                if (visible(mask, direction))
                    for (BakedQuad quad : part.getQuads(direction)) out.add(toQuad(quad, info.tints()));
        }
        Quad[] quads = out.isEmpty() ? NO_QUADS : out.toArray(NO_QUADS);
        byMask.set(mask & 63, quads);
        return quads;
    }

    // one unit-cube face per direction, the texture a coarse cell of this block shows. stairs and slabs
    // get pushed out to the whole cell: nobody counts corners on a stair from 200 blocks away
    private static Quad[] facesOf(BlockState state, StateInfo info) {
        Quad[] known = FACES.get(state);
        if (known != null) return known;
        Quad[] faces = new Quad[6];
        List<BlockStateModelPart> parts = partsOf(state);
        Quad any = null;
        for (BlockStateModelPart part : parts) {
            for (Direction direction : Direction.values()) {
                for (BakedQuad quad : part.getQuads(direction)) {
                    Quad converted = toQuad(quad, info.tints());
                    if (any == null) any = converted;
                    if (faces[direction.ordinal()] == null) faces[direction.ordinal()] = snapped(converted, direction);
                }
            }
            for (BakedQuad quad : part.getQuads(null)) {
                Quad converted = toQuad(quad, info.tints());
                if (any == null) any = converted;
                int at = quad.direction().ordinal();
                if (faces[at] == null) faces[at] = snapped(converted, quad.direction());
            }
        }
        // cross models have no real sides. borrow the texture they do have
        for (Direction direction : Direction.values())
            if (faces[direction.ordinal()] == null && any != null)
                faces[direction.ordinal()] = unitFace(direction, any);
        FACES.put(state, faces);
        return faces;
    }

    private static Quad snapped(Quad quad, Direction direction) {
        float[] xyz = quad.xyz().clone();
        int axis = direction.getAxis().ordinal();
        float plane = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1f : 0f;
        for (int corner = 0; corner < 4; corner++) {
            for (int component = 0; component < 3; component++) {
                float value = xyz[corner * 3 + component];
                xyz[corner * 3 + component] = component == axis ? plane : value >= centre(quad, component) ? 1f : 0f;
            }
        }
        return new Quad(xyz, quad.uv(), direction, quad.nx(), quad.ny(), quad.nz(), quad.layer(), quad.rgb());
    }

    private static float centre(Quad quad, int component) {
        float sum = 0f;
        for (int corner = 0; corner < 4; corner++) sum += quad.xyz()[corner * 3 + component];
        return sum / 4f;
    }

    private static Quad unitFace(Direction direction, Quad texture) {
        int axis = direction.getAxis().ordinal();
        int a = (axis + 1) % 3, b = (axis + 2) % 3;
        float plane = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1f : 0f;
        float[][] corners = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE
            ? new float[][] {{0, 0}, {0, 1}, {1, 1}, {1, 0}} : new float[][] {{0, 0}, {1, 0}, {1, 1}, {0, 1}};
        float[] xyz = new float[12];
        for (int corner = 0; corner < 4; corner++) {
            xyz[corner * 3 + axis] = plane;
            xyz[corner * 3 + a] = corners[corner][0];
            xyz[corner * 3 + b] = corners[corner][1];
        }
        var normal = direction.getUnitVec3f();
        return new Quad(xyz, texture.uv(), direction, (byte)Math.round(normal.x() * 127), (byte)Math.round(normal.y() * 127),
            (byte)Math.round(normal.z() * 127), texture.layer() == LAYER_TRANSLUCENT ? LAYER_TRANSLUCENT : LAYER_CUTOUT, texture.rgb());
    }

    // ---- one body

    private static final class Chunk {
        final int slot;
        final int cx, cy, cz;
        int[] blocks;
        float[] centre = new float[3];
        float radius;
        int generation;
        final int[] bakedGeneration = {-1, -1, -1, -1};
        final boolean[] meshPresent = new boolean[LOD_LEVELS];
        final boolean[] inFlight = new boolean[LOD_LEVELS];
        int active = -1;
        int target = -1;
        float distance;
        // the no-vulkan path keeps its bakes here and writes them out each frame
        final byte[][][] cpuMesh = new byte[LOD_LEVELS][][];
        HostLight hostLight = new HostLight(0, 0, 0);
        Chunk(int slot, int cx, int cy, int cz) { this.slot = slot; this.cx = cx; this.cy = cy; this.cz = cz; }
    }

    record HostLight(int center, int blockCorners, int skyCorners) {
        int packedAt(float x, float y, float z) {
            float tx = Math.clamp((x + 0.5f) / 16f, 0f, 1f);
            float ty = Math.clamp((y + 0.5f) / 16f, 0f, 1f);
            float tz = Math.clamp((z + 0.5f) / 16f, 0f, 1f);
            float weight = (1f - 2f * Math.abs(tx - 0.5f)) * (1f - 2f * Math.abs(ty - 0.5f))
                * (1f - 2f * Math.abs(tz - 0.5f));
            int block = interpolate(blockCorners, center & 15, tx, ty, tz, weight);
            int sky = interpolate(skyCorners, center >> 4, tx, ty, tz, weight);
            return block << 4 | sky << 20;
        }

        private static int interpolate(int corners, int center, float x, float y, float z, float weight) {
            float bottom = Mth.lerp(z, Mth.lerp(x, corners & 15, corners >>> 4 & 15),
                Mth.lerp(x, corners >>> 16 & 15, corners >>> 20 & 15));
            float top = Mth.lerp(z, Mth.lerp(x, corners >>> 8 & 15, corners >>> 12 & 15),
                Mth.lerp(x, corners >>> 24 & 15, corners >>> 28));
            return Math.round(Mth.lerp(weight, Mth.lerp(y, bottom, top), center));
        }
    }

    private record Baked(Chunk chunk, int lod, int generation, byte[][] layers) {}

    private final long id;
    private KenderClientState.KontraRenderData data;
    private final Map<Long, Chunk> chunks = new HashMap<>();
    private final ArrayList<Chunk> order = new ArrayList<>();
    private final ConcurrentLinkedQueue<Baked> done = new ConcurrentLinkedQueue<>();
    private int nextSlot;
    private int frameCounter;
    private int[] specials = new int[0];
    private java.util.BitSet baked = new java.util.BitSet();
    private java.util.BitSet bakedLocal = new java.util.BitSet();
    private Map<BlockPos, net.minecraft.nbt.CompoundTag> seenLocal;
    private float baseX, baseY, baseZ;
    private final float[] lightMin = new float[3], lightMax = new float[3];
    private final float[] boundCentre = new float[3];
    private float boundRadius;
    private final float[] parent = new float[16];
    private final float[] pose = new float[8];
    private final Matrix4f matrix = new Matrix4f();
    private final Vector3f scratch = new Vector3f();
    private KontraLightSpill.AirLight bakedLight;
    private final BlockPos.MutableBlockPos lightPos = new BlockPos.MutableBlockPos();
    private static final KontraMovingBlockState CONTEXT = new KontraMovingBlockState();

    // false: no native draw (OpenGL, a shader pack holding the frame, rendering set to vanilla). same bakes,
    // same level of detail, written through MC's own moving-block render types so shaders see them
    private final boolean gpu;

    private final boolean ambientOcclusion;

    private KontraHull(long id, boolean gpu, boolean ambientOcclusion) {
        this.id = id;
        this.gpu = gpu;
        this.ambientOcclusion = ambientOcclusion;
    }

    public boolean gpu() { return gpu; }

    private static long key(int x, int y, int z) {
        return (x & 0x1FFFFFL) | (y & 0x1FFFFFL) << 21 | (z & 0x1FFFFFL) << 42;
    }

    // the new record after an edit shares no arrays with the old one, and an edit that came through
    // applyDelta also renumbered every block after the removed one
    private void rebind(KenderClientState.KontraRenderData k) {
        data = k;
        int n = k.states.length;
        if (n > 0) {
            baseX = k.offsets[0] - k.locals[0];
            baseY = k.offsets[1] - k.locals[1];
            baseZ = k.offsets[2] - k.locals[2];
        }
        Map<Long, int[]> counts = new HashMap<>();
        for (int i = 0; i < n; i++) {
            long chunkKey = key(k.locals[i * 3] >> 4, k.locals[i * 3 + 1] >> 4, k.locals[i * 3 + 2] >> 4);
            counts.computeIfAbsent(chunkKey, ignored -> new int[1])[0]++;
        }
        Map<Long, int[]> filled = new HashMap<>();
        for (var entry : counts.entrySet()) {
            Chunk chunk = chunks.get(entry.getKey());
            if (chunk == null) {
                long packed = entry.getKey();
                chunk = new Chunk(nextSlot++, (int)(packed << 43 >> 43), (int)(packed << 22 >> 43), (int)(packed << 1 >> 43));
                chunks.put(packed, chunk);
                order.add(chunk);
            }
            chunk.blocks = new int[entry.getValue()[0]];
            filled.put(entry.getKey(), new int[1]);
        }
        java.util.BitSet plainCells = new java.util.BitSet(n);
        java.util.BitSet localCells = new java.util.BitSet(n);
        int[] specialList = new int[Math.min(n, 1024)];
        int specialCount = 0;
        for (int i = 0; i < n; i++) {
            int lx = k.locals[i * 3], ly = k.locals[i * 3 + 1], lz = k.locals[i * 3 + 2];
            long chunkKey = key(lx >> 4, ly >> 4, lz >> 4);
            Chunk chunk = chunks.get(chunkKey);
            chunk.blocks[filled.get(chunkKey)[0]++] = i;
            BlockState state = k.states[i];
            if (state == null || state.isAir()) continue;
            lightPos.set(lx, ly, lz);
            StateInfo info = STATES.get(state);
            if (info == null) {
                BlockPos here = lightPos.immutable();
                info = classify(state, CONTEXT.reset(here, here, state, k.localMap, k.blockEntities).kontra(id), here);
            }
            boolean ownData = !k.localData.isEmpty() && k.localData.containsKey(lightPos);
            boolean localBaked = ownData && localBakes(k, state, lightPos.immutable());
            if (localBaked) localCells.set(i);
            boolean plain = (info.plain() && !ownData || localBaked) && !KontraCellShift.moves(state);
            if (plain) plainCells.set(i);
            // any fluid, not only a visible one: a neighbour going away can uncover it without a relist
            if (!plain || !state.getFluidState().isEmpty()) {
                if (specialCount == specialList.length) specialList = Arrays.copyOf(specialList, specialCount * 2);
                specialList[specialCount++] = i;
            }
        }
        baked = plainCells;
        bakedLocal = localCells;
        specials = Arrays.copyOf(specialList, specialCount);
        // local data arrives as a whole new record of the body with the same blocks, so nothing above saw a
        // change: compare, or an edit to a baked micro grid never reaches its mesh
        if (seenLocal != null) {
            for (var cell : k.localData.entrySet())
                if (!cell.getValue().equals(seenLocal.get(cell.getKey()))) markChanged(cell.getKey());
            for (BlockPos gone : seenLocal.keySet())
                if (!k.localData.containsKey(gone)) markChanged(gone);
        }
        seenLocal = k.localData.isEmpty() ? null : new HashMap<>(k.localData);

        // chunks that lost their last block, bounds, native slots
        order.removeIf(chunk -> {
            if (counts.containsKey(key(chunk.cx, chunk.cy, chunk.cz))) return false;
            chunks.remove(key(chunk.cx, chunk.cy, chunk.cz));
            if (gpu) KenderBridge.hullRemoveChunk(id, chunk.slot);
            return true;
        });
        float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        for (Chunk chunk : order) {
            float[] lo = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
            float[] hi = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
            for (int index : chunk.blocks) {
                for (int axis = 0; axis < 3; axis++) {
                    float value = k.offsets[index * 3 + axis];
                    if (value < lo[axis]) lo[axis] = value;
                    if (value > hi[axis]) hi[axis] = value;
                }
            }
            float r = 0f;
            for (int axis = 0; axis < 3; axis++) {
                chunk.centre[axis] = (lo[axis] + hi[axis]) * 0.5f;
                float half = (hi[axis] - lo[axis]) * 0.5f + 1f;
                r += half * half;
                min[axis] = Math.min(min[axis], lo[axis] - 1f);
                max[axis] = Math.max(max[axis], hi[axis] + 1f);
            }
            chunk.radius = (float)Math.sqrt(r);
            float[] origin = {chunk.cx * 16 + baseX, chunk.cy * 16 + baseY, chunk.cz * 16 + baseZ};
            if (gpu) {
                int rc = KenderBridge.hullSetChunk(id, chunk.slot, origin, chunk.centre, chunk.radius);
                if (rc != 0) complainOnce("chunk:" + rc, "[KontraHull] native refused a chunk of body {} (code {}), it is missing", id, rc);
            }
        }
        float r = 0f;
        for (int axis = 0; axis < 3; axis++) {
            boundCentre[axis] = (min[axis] + max[axis]) * 0.5f;
            float half = (max[axis] - min[axis]) * 0.5f;
            r += half * half;
            // At the outer face, sub-block settling can move a probe into the solid terrain underneath.
            // Clamp to the outer block centers so touching a block boundary does not extinguish the light.
            lightMin[axis] = min[axis] + 1f;
            lightMax[axis] = max[axis] - 1f;
        }
        boundRadius = (float)Math.sqrt(r);
    }

    // render thread: every material of this cell's local geometry has to be bakeable, tints come from here too.
    // one that is not keeps the whole cell on the per-block path
    private boolean localBakes(KenderClientState.KontraRenderData k, BlockState state, BlockPos local) {
        var baker = KenderLocalBlockRenderer.baker(state.getBlock());
        if (baker == null) return false;
        for (var piece : baker.pieces(state, k.localData.get(local), new long[6])) {
            BlockState material = piece.material();
            if (!classify(material, CONTEXT.reset(local, local, material, k.localMap, k.blockEntities).kontra(id), local).plain())
                return false;
        }
        return true;
    }

    private void markChanged(BlockPos local) {
        int x = local.getX(), y = local.getY(), z = local.getZ();
        // An edited cell can change a vertex tint across multiple section boundaries.
        for (int cx = (x - 1) >> 4; cx <= (x + 1) >> 4; cx++)
            for (int cy = (y - 1) >> 4; cy <= (y + 1) >> 4; cy++)
                for (int cz = (z - 1) >> 4; cz <= (z + 1) >> 4; cz++)
                    touch(cx, cy, cz);
    }

    private void touch(int cx, int cy, int cz) {
        Chunk chunk = chunks.get(key(cx, cy, cz));
        if (chunk != null) chunk.generation++;
    }

    private void refreshLight(KenderClientState.KontraRenderData k) {
        var next = KontraLightSpill.airLight(k);
        if (next == bakedLight) return;
        var previous = bakedLight;
        bakedLight = next;
        var dirty = new LongOpenHashSet();
        if (previous != null) collectLightChanges(previous.levels(), next == null ? null : next.levels(), dirty);
        if (next != null) collectLightChanges(next.levels(), previous == null ? null : previous.levels(), dirty);
        for (var keys = dirty.iterator(); keys.hasNext();) {
            Chunk chunk = chunks.get(keys.nextLong());
            if (chunk != null) chunk.generation++;
        }
    }

    private static void collectLightChanges(Long2ByteOpenHashMap from, Long2ByteOpenHashMap to, LongOpenHashSet dirty) {
        var entries = from.long2ByteEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            long key = entry.getLongKey();
            if (to != null && entry.getByteValue() == to.get(key)) continue;
            int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
            // A corner can read a light sample across two or three section boundaries.
            for (int cx = (x - 1) >> 4; cx <= (x + 1) >> 4; cx++)
                for (int cy = (y - 1) >> 4; cy <= (y + 1) >> 4; cy++)
                    for (int cz = (z - 1) >> 4; cz <= (z + 1) >> 4; cz++)
                        dirty.add(key(cx, cy, cz));
        }
    }

    private void schedule(Chunk chunk, int lod) {
        if (chunk.inFlight[lod] || bakesInFlight >= MAX_BAKES_IN_FLIGHT) return;
        chunk.inFlight[lod] = true;
        bakesInFlight++;
        final int generation = chunk.generation;
        final var snapshot = data;
        final int[] blocks = chunk.blocks;
        final java.util.BitSet cells = baked;
        final java.util.BitSet locals = bakedLocal;
        final var light = bakedLight;
        final byte[] own = light == null ? null : snapshot.ownLight;
        BAKERS.execute(() -> {
            byte[][] layers = null;
            try {
                layers = lod == 0 ? bakeFull(snapshot, chunk, blocks, cells, locals, light, own)
                    : bakeCoarse(snapshot, chunk, blocks, cells, locals, 1 << lod, light);
            } catch (Throwable broken) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KontraHull] baking chunk {} {} {} of body {} failed, it stays as it was",
                    chunk.cx, chunk.cy, chunk.cz, id, broken);
            }
            done.add(new Baked(chunk, lod, generation, layers));
        });
    }

    private void uploadFinished() {
        long view = atlasId == null ? 0L : KenderVk.textureImageView(atlasId);
        int budget = UPLOAD_BYTES_PER_FRAME;
        Baked result;
        while (budget > 0 && (result = done.poll()) != null) {
            bakesInFlight--;
            Chunk chunk = result.chunk();
            chunk.inFlight[result.lod()] = false;
            if (result.layers() == null || chunks.get(key(chunk.cx, chunk.cy, chunk.cz)) != chunk
                    || chunk.generation != result.generation()) continue;
            if (!gpu) {
                chunk.cpuMesh[result.lod()] = result.layers();
                chunk.bakedGeneration[result.lod()] = result.generation();
                chunk.meshPresent[result.lod()] = true;
                continue;
            }
            for (int layer = 0; layer < LAYERS; layer++) {
                byte[] bytes = result.layers()[layer];
                int rc = KenderBridge.hullSetMesh(id, chunk.slot, result.lod(), layer, view, bytes, bytes.length);
                if (rc != 0) complainOnce("mesh:" + rc, "[KontraHull] native refused a mesh of body {} (code {}), that chunk is missing", id, rc);
                budget -= bytes.length;
            }
            chunk.bakedGeneration[result.lod()] = result.generation();
            chunk.meshPresent[result.lod()] = true;
        }
    }

    private static int lodFor(float distance, int current, float start, float renderDistance) {
        if (renderDistance > 0f && distance > renderDistance) return HIDDEN;
        float margin = current >= 0 ? LOD_HYSTERESIS : 0f;
        for (int lod = 0; lod < LOD_LEVELS - 1; lod++) {
            float limit = start * (1 << lod) + (current > lod ? -margin : margin);
            if (distance < limit) return lod;
        }
        return LOD_LEVELS - 1;
    }

    private void updateChunk(Chunk chunk, float px, float py, float pz, Quaternionf rotation, net.minecraft.world.phys.Vec3 cam,
                             LevelLightEngine light, float lodStart, float renderDistance) {
        scratch.set(chunk.centre[0], chunk.centre[1], chunk.centre[2]);
        rotation.transform(scratch);
        float wx = px + scratch.x, wy = py + scratch.y, wz = pz + scratch.z;
        float dx = (float)(wx - cam.x), dy = (float)(wy - cam.y), dz = (float)(wz - cam.z);
        chunk.distance = Math.max(0f, (float)Math.sqrt(dx * dx + dy * dy + dz * dz) - chunk.radius);
        chunk.target = lodFor(chunk.distance, chunk.target, lodStart, renderDistance);

        if (chunk.target == HIDDEN) {
            if (chunk.active != HIDDEN) {
                chunk.active = HIDDEN;
                if (gpu) KenderBridge.hullSetLod(id, chunk.slot, HIDDEN);
            }
            return;
        }
        updateHostLight(chunk, px, py, pz, rotation, light);
        // something coarse on screen first, then the wanted level. a far chunk never waits on its full bake
        int wanted = chunk.target;
        boolean wantedFresh = chunk.bakedGeneration[wanted] == chunk.generation;
        if (!wantedFresh) schedule(chunk, wanted);
        if (!chunk.meshPresent[wanted] && !chunk.meshPresent[LOD_LEVELS - 1]) schedule(chunk, LOD_LEVELS - 1);
        int show = wanted;
        if (!chunk.meshPresent[show]) {
            show = -1;
            for (int lod = wanted + 1; lod < LOD_LEVELS && show < 0; lod++) if (chunk.meshPresent[lod]) show = lod;
            for (int lod = wanted - 1; lod >= 0 && show < 0; lod--) if (chunk.meshPresent[lod]) show = lod;
        }
        if (show >= 0 && show != chunk.active) {
            chunk.active = show;
            if (gpu) KenderBridge.hullSetLod(id, chunk.slot, show);
        }
        // detail nobody can see costs vram. walking back re-bakes it in the background
        for (int lod = 0; lod < wanted - 1; lod++) {
            if (chunk.meshPresent[lod] && lod != chunk.active && !chunk.inFlight[lod]) {
                if (gpu) for (int layer = 0; layer < LAYERS; layer++) KenderBridge.hullSetMesh(id, chunk.slot, lod, layer, 0L, new byte[0], 0);
                else chunk.cpuMesh[lod] = null;
                chunk.meshPresent[lod] = false;
                chunk.bakedGeneration[lod] = -1;
            }
        }
    }

    private void updateHostLight(Chunk chunk, float px, float py, float pz, Quaternionf rotation, LevelLightEngine light) {
        var blockLayer = light.getLayerListener(LightLayer.BLOCK);
        var skyLayer = light.getLayerListener(LightLayer.SKY);
        // Both sides of a section boundary sample the same points in body space.
        int[] samples = PROBES.get();
        for (int corner = 0; corner < 8; corner++) {
            float x = (chunk.cx + (corner & 1)) * 16 + baseX - 0.5f;
            float y = (chunk.cy + (corner >> 1 & 1)) * 16 + baseY - 0.5f;
            float z = (chunk.cz + (corner >> 2)) * 16 + baseZ - 0.5f;
            samples[corner] = sampleHost(px, py, pz, rotation, blockLayer, skyLayer, x, y, z);
        }
        samples[8] = sampleHost(px, py, pz, rotation, blockLayer, skyLayer,
            chunk.cx * 16 + baseX + 7.5f, chunk.cy * 16 + baseY + 7.5f, chunk.cz * 16 + baseZ + 7.5f);
        // a probe buried past its neighbours takes the brightest probe of its section that sees out
        int seeing = 0;
        for (int sample : samples) if (sample != BURIED) seeing = Math.max(seeing & 15, sample & 15) | Math.max(seeing >> 4, sample >> 4) << 4;
        int blockCorners = 0, skyCorners = 0;
        for (int corner = 0; corner < 8; corner++) {
            int sample = samples[corner] == BURIED ? seeing : samples[corner];
            blockCorners |= (sample & 15) << (corner * 4);
            skyCorners |= (sample >> 4) << (corner * 4);
        }
        int center = samples[8] == BURIED ? seeing : samples[8];
        HostLight previous = chunk.hostLight;
        if (center == previous.center() && blockCorners == previous.blockCorners() && skyCorners == previous.skyCorners()) return;
        chunk.hostLight = new HostLight(center, blockCorners, skyCorners);
        if (gpu) KenderBridge.hullSetLightProbes(id, chunk.slot, (center & 15) / 15f, (center >> 4) / 15f,
            blockCorners, skyCorners);
    }

    private static final ThreadLocal<int[]> PROBES = ThreadLocal.withInitial(() -> new int[9]);
    private static final int BURIED = -1;
    private static final net.minecraft.core.Direction[] DIRECTIONS = net.minecraft.core.Direction.values();
    private final BlockPos.MutableBlockPos neighbour = new BlockPos.MutableBlockPos();

    private static boolean solidAt(BlockPos pos) {
        var level = net.minecraft.client.Minecraft.getInstance().level;
        if (level == null) return false;
        var state = level.getBlockState(pos);
        return state.canOcclude() && state.isSolidRender();
    }

    // block | sky << 4, or BURIED. owner 2026-12-03: a plane crashed into an ice cliff went dark at midday.
    // the light engine keeps no light inside solid blocks, and one corner probe in the ice (or under the
    // wheels in the ground) read 0 and darkened its whole section. the per-block path (KontraLightBook)
    // already lit such a cell from its brightest open neighbour; so do the probes
    private int sampleHost(float px, float py, float pz, Quaternionf rotation, LayerLightEventListener block,
                           LayerLightEventListener sky, float x, float y, float z) {
        int raw = sampleRaw(px, py, pz, rotation, block, sky, x, y, z);
        if (!solidAt(lightPos)) return raw;
        int best = BURIED;
        for (var direction : DIRECTIONS) {
            neighbour.setWithOffset(lightPos, direction);
            if (solidAt(neighbour)) continue;
            int b = block.getLightValue(neighbour), s = sky.getLightValue(neighbour);
            best = best == BURIED ? b | s << 4 : Math.max(best & 15, b) | Math.max(best >> 4, s) << 4;
        }
        return best;
    }

    // the last pose frame() drew with, for probes()
    private float lastPx, lastPy, lastPz;
    private final Quaternionf lastRotation = new Quaternionf();

    /**
     * Checks and debugging: every section's host light probes of a body's hull, as world block
     * positions and what each read (block, sky): 8 corners then the centre per section. null = no hull.
     */
    public static java.util.List<int[]> probes(long id) {
        KontraHull hull = HULLS.get(id);
        if (hull == null || hull.data == null) return null;
        var light = net.minecraft.client.Minecraft.getInstance().level.getLightEngine();
        var block = light.getLayerListener(LightLayer.BLOCK);
        var sky = light.getLayerListener(LightLayer.SKY);
        var out = new java.util.ArrayList<int[]>();
        for (Chunk chunk : hull.order) {
            for (int corner = 0; corner <= 8; corner++) {
                float x, y, z;
                if (corner < 8) {
                    x = (chunk.cx + (corner & 1)) * 16 + hull.baseX - 0.5f;
                    y = (chunk.cy + (corner >> 1 & 1)) * 16 + hull.baseY - 0.5f;
                    z = (chunk.cz + (corner >> 2)) * 16 + hull.baseZ - 0.5f;
                } else {
                    x = chunk.cx * 16 + hull.baseX + 7.5f;
                    y = chunk.cy * 16 + hull.baseY + 7.5f;
                    z = chunk.cz * 16 + hull.baseZ + 7.5f;
                }
                int sample = hull.sampleHost(hull.lastPx, hull.lastPy, hull.lastPz, hull.lastRotation, block, sky, x, y, z);
                // where the probe stands (sampleHost may have moved lightPos on to a neighbour)
                hull.sampleRaw(hull.lastPx, hull.lastPy, hull.lastPz, hull.lastRotation, block, sky, x, y, z);
                out.add(new int[] {hull.lightPos.getX(), hull.lightPos.getY(), hull.lightPos.getZ(),
                    sample == BURIED ? -1 : sample & 15, sample == BURIED ? -1 : sample >> 4});
            }
        }
        return out;
    }

    private int sampleRaw(float px, float py, float pz, Quaternionf rotation, LayerLightEventListener block,
                          LayerLightEventListener sky, float x, float y, float z) {
        // Crop empty space at the outside of a body using bounds shared by all its sections.
        rotation.transform(scratch.set(Math.clamp(x, lightMin[0], lightMax[0]),
            Math.clamp(y, lightMin[1], lightMax[1]), Math.clamp(z, lightMin[2], lightMax[2])));
        lightPos.set((int)Math.floor(px + scratch.x), (int)Math.floor(py + scratch.y), (int)Math.floor(pz + scratch.z));
        return block.getLightValue(lightPos) | sky.getLightValue(lightPos) << 4;
    }

    private void frame(KenderClientState.KontraRenderData k, float px, float py, float pz, Quaternionf rotation,
                       net.minecraft.world.phys.Vec3 cam, LevelLightEngine light) {
        boolean first = data == null;
        if (data != k) rebind(k);
        refreshLight(k);
        lastPx = px; lastPy = py; lastPz = pz; lastRotation.set(rotation);
        matrix.translation(px - KenderFrame.renderOriginX(), py - KenderFrame.renderOriginY(), pz - KenderFrame.renderOriginZ())
            .rotate(rotation).get(parent);
        scratch.set(boundCentre[0], boundCentre[1], boundCentre[2]);
        rotation.transform(scratch);
        pose[0] = rotation.x; pose[1] = rotation.y; pose[2] = rotation.z; pose[3] = rotation.w;
        pose[4] = px - KenderFrame.renderOriginX() + scratch.x;
        pose[5] = py - KenderFrame.renderOriginY() + scratch.y;
        pose[6] = pz - KenderFrame.renderOriginZ() + scratch.z;
        pose[7] = boundRadius;
        if (gpu) KenderBridge.hullSetPose(id, parent, pose);
        uploadFinished();

        var cfg = KhysicsConfig.get();
        float lodStart = Math.max(8f, cfg.kontraLodStart);
        int slice = frameCounter++ % SLICES;
        for (int index = 0, n = order.size(); index < n; index++) {
            if (!first && index % SLICES != slice) continue;
            updateChunk(order.get(index), px, py, pz, rotation, cam, light, lodStart, cfg.kontraRenderDistance);
        }
    }

    // ---- the no-vulkan path

    private static net.minecraft.client.renderer.rendertype.RenderType renderTypeOf(int layer) {
        return switch (layer) {
            case LAYER_SOLID -> net.minecraft.client.renderer.rendertype.RenderTypes.solidMovingBlock();
            case LAYER_TRANSLUCENT -> net.minecraft.client.renderer.rendertype.RenderTypes.translucentMovingBlock();
            default -> net.minecraft.client.renderer.rendertype.RenderTypes.cutoutMovingBlock();
        };
    }

    // MC stages all of a frame's vertices in buffers it maps at once. past a point the driver refuses and
    // the game crashes, so a frame stops short: the chunks left out are the ones this one did not reach
    private static final long CPU_BYTES_PER_FRAME = 96L << 20;
    private static long cpuFrameBytes;
    private static long cpuFrameMark = -1;

    /** Hands each visible chunk's active bake to MC. Pose stack: world relative to the camera. */
    public void submitCpu(net.minecraft.client.renderer.SubmitNodeCollector collector, com.mojang.blaze3d.vertex.PoseStack poseStack,
                          double rx, double ry, double rz, Quaternionf rotation, net.minecraft.world.phys.Vec3 cam) {
        if (gpu) return;
        if (cpuFrameMark != KontraLagSniffer.frameMark()) {
            cpuFrameMark = KontraLagSniffer.frameMark();
            cpuFrameBytes = 0L;
        }
        var frustum = com.koper.koper_lib.api.core.KenderGeoBridge.frustum();
        poseStack.pushPose();
        poseStack.translate(rx, ry, rz);
        poseStack.rotate(rotation);
        for (Chunk chunk : order) {
            if (chunk.active < 0 || chunk.active >= LOD_LEVELS) continue;
            byte[][] layers = chunk.cpuMesh[chunk.active];
            if (layers == null) continue;
            if (frustum != null) {
                scratch.set(chunk.centre[0], chunk.centre[1], chunk.centre[2]);
                rotation.transform(scratch);
                double wx = cam.x + rx + scratch.x, wy = cam.y + ry + scratch.y, wz = cam.z + rz + scratch.z;
                float r = chunk.radius;
                if (!frustum.isVisible(new net.minecraft.world.phys.AABB(wx - r, wy - r, wz - r, wx + r, wy + r, wz + r))) continue;
            }
            float ox = chunk.cx * 16 + baseX, oy = chunk.cy * 16 + baseY, oz = chunk.cz * 16 + baseZ;
            HostLight host = chunk.hostLight;
            for (int layer = 0; layer < LAYERS; layer++) {
                byte[] bytes = layers[layer];
                if (bytes == null || bytes.length == 0) continue;
                cpuFrameBytes += bytes.length;
                if (cpuFrameBytes > CPU_BYTES_PER_FRAME) {
                    complainOnce("cpu-budget", "[KontraHull] over {} MB of giant body vertices in one frame on the no-Vulkan path, the rest is left out. Lower the Khysics detail", CPU_BYTES_PER_FRAME >> 20);
                    poseStack.popPose();
                    return;
                }
                collector.submitCustomGeometry(poseStack, renderTypeOf(layer),
                    (pose, consumer) -> writeOut(pose, consumer, bytes, ox, oy, oz, host));
            }
        }
        poseStack.popPose();
    }

    private static int u16(byte[] b, int at) { return (b[at] & 255) | (b[at + 1] & 255) << 8; }

    private static void writeOut(com.mojang.blaze3d.vertex.PoseStack.Pose pose, com.mojang.blaze3d.vertex.VertexConsumer consumer,
                                 byte[] b, float ox, float oy, float oz, HostLight hostLight) {
        for (int at = 0; at + VERTEX_BYTES <= b.length; at += VERTEX_BYTES) {
            float x = u16(b, at) / 2048f - 8f, y = u16(b, at + 2) / 2048f - 8f, z = u16(b, at + 4) / 2048f - 8f;
            int host = hostLight.packedAt(x, y, z);
            int light = Math.max(host >> 4 & 15, u16(b, at + 6)) << 4 | (host & 0xF00000);
            int argb = 0xFF000000 | (b[at + 16] & 255) << 16 | (b[at + 17] & 255) << 8 | (b[at + 18] & 255);
            consumer.addVertex(pose, x + ox, y + oy, z + oz)
                .setColor(argb)
                .setUv(u16(b, at + 8) / 65535f, u16(b, at + 10) / 65535f)
                .setLight(light)
                .setNormal(pose, b[at + 12] / 127f, b[at + 13] / 127f, b[at + 14] / 127f);
        }
    }

    // ---- baking, on worker threads

    private static final ThreadLocal<ByteBuffer[]> OUT = ThreadLocal.withInitial(() -> {
        ByteBuffer[] out = new ByteBuffer[LAYERS];
        for (int i = 0; i < LAYERS; i++) out[i] = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);
        return out;
    });

    private static ByteBuffer room(ByteBuffer[] out, int layer) {
        ByteBuffer buffer = out[layer];
        if (buffer.remaining() >= VERTEX_BYTES * 4) return buffer;
        ByteBuffer bigger = ByteBuffer.allocate(buffer.capacity() * 2).order(ByteOrder.LITTLE_ENDIAN);
        buffer.flip();
        bigger.put(buffer);
        out[layer] = bigger;
        return bigger;
    }

    private static byte[][] finish(ByteBuffer[] out) {
        byte[][] layers = new byte[LAYERS][];
        for (int i = 0; i < LAYERS; i++) layers[i] = Arrays.copyOf(out[i].array(), out[i].position());
        return layers;
    }

    private static short fixed(float value) { return (short)Math.clamp(Math.round((value + 8f) * 2048f), 0, 65535); }
    private static short unit(float value) { return (short)Math.clamp(Math.round(value * 65535f), 0, 65535); }

    // each corner: x y z, own light, u v, normal, tint. relative to the chunk origin
    private static void emit(ByteBuffer buffer, Quad quad, float ox, float oy, float oz, float scale, int ownLight) {
        emit(buffer, quad, ox, oy, oz, scale, scale, scale, ownLight * 0x1111);
    }

    private static void emit(ByteBuffer buffer, Quad quad, float ox, float oy, float oz, float sx, float sy, float sz, int cornerLights) {
        emit(buffer, quad, ox, oy, oz, sx, sy, sz, cornerLights, 0);
    }

    private static void emit(ByteBuffer buffer, Quad quad, float ox, float oy, float oz, float sx, float sy, float sz,
                             int cornerLights, int cornerOcclusion) {
        float[] xyz = quad.xyz(), uv = quad.uv();
        int red = quad.rgb() >> 16 & 255, green = quad.rgb() >> 8 & 255, blue = quad.rgb() & 255;
        for (int corner = 0; corner < 4; corner++) {
            buffer.putShort(fixed(ox + xyz[corner * 3] * sx));
            buffer.putShort(fixed(oy + xyz[corner * 3 + 1] * sy));
            buffer.putShort(fixed(oz + xyz[corner * 3 + 2] * sz));
            buffer.putShort((short)((cornerLights >>> (corner * 4)) & 15));
            buffer.putShort(unit(uv[corner * 2]));
            buffer.putShort(unit(uv[corner * 2 + 1]));
            buffer.put(quad.nx()); buffer.put(quad.ny()); buffer.put(quad.nz()); buffer.put((byte)0);
            int shade = cornerOcclusion >> (corner * 2) & 3;
            buffer.put((byte)KontraAmbientOcclusion.tint(red, shade));
            buffer.put((byte)KontraAmbientOcclusion.tint(green, shade));
            buffer.put((byte)KontraAmbientOcclusion.tint(blue, shade));
            buffer.put((byte)255);
        }
    }

    // a piece with its own affine map (a turned, stretched box): corners through the map, the normal through
    // its cofactor, which is right for any scale, then back to unit length
    private static void emitTransformed(ByteBuffer buffer, Quad quad, float ox, float oy, float oz, float[] m, int ownLight) {
        float[] xyz = quad.xyz(), uv = quad.uv();
        float nx = quad.nx() / 127f, ny = quad.ny() / 127f, nz = quad.nz() / 127f;
        // cofactor columns: (b x c), (c x a), (a x b) for the map's columns a, b, c
        float ax = m[0], ay = m[1], az = m[2], bx = m[3], by = m[4], bz = m[5], cx = m[6], cy = m[7], cz = m[8];
        float tx = (by * cz - bz * cy) * nx + (cy * az - cz * ay) * ny + (ay * bz - az * by) * nz;
        float ty = (bz * cx - bx * cz) * nx + (cz * ax - cx * az) * ny + (az * bx - ax * bz) * nz;
        float tz = (bx * cy - by * cx) * nx + (cx * ay - cy * ax) * ny + (ax * by - ay * bx) * nz;
        float len = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (len > 1e-6f) { tx /= len; ty /= len; tz /= len; }
        for (int corner = 0; corner < 4; corner++) {
            float qx = xyz[corner * 3], qy = xyz[corner * 3 + 1], qz = xyz[corner * 3 + 2];
            buffer.putShort(fixed(ox + m[9] + ax * qx + bx * qy + cx * qz));
            buffer.putShort(fixed(oy + m[10] + ay * qx + by * qy + cy * qz));
            buffer.putShort(fixed(oz + m[11] + az * qx + bz * qy + cz * qz));
            buffer.putShort((short)ownLight);
            buffer.putShort(unit(uv[corner * 2]));
            buffer.putShort(unit(uv[corner * 2 + 1]));
            buffer.put((byte) Math.round(tx * 127)); buffer.put((byte) Math.round(ty * 127)); buffer.put((byte) Math.round(tz * 127)); buffer.put((byte)0);
            buffer.put((byte)(quad.rgb() >> 16)); buffer.put((byte)(quad.rgb() >> 8)); buffer.put((byte)quad.rgb()); buffer.put((byte)255);
        }
    }

    private static void bakeLocal(KenderClientState.KontraRenderData k, int index, BlockState state, ByteBuffer[] out,
            float x, float y, float z, int light) {
        var baker = KenderLocalBlockRenderer.baker(state.getBlock());
        var data = k.localData.get(new BlockPos(k.locals[index * 3], k.locals[index * 3 + 1], k.locals[index * 3 + 2]));
        if (baker == null || data == null) return;
        long[] around = new long[6];
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (Direction direction : Direction.values()) {
            at.set(k.locals[index * 3] + direction.getStepX(), k.locals[index * 3 + 1] + direction.getStepY(),
                k.locals[index * 3 + 2] + direction.getStepZ());
            BlockState next = k.localMap.get(at);
            if (next == null) continue;
            var nextBaker = KenderLocalBlockRenderer.baker(next.getBlock());
            var nextData = nextBaker == null ? null : k.localData.get(at);
            if (nextData != null) around[direction.ordinal()] = nextBaker.opaqueCells(next, nextData);
            else if (next.isSolidRender()) around[direction.ordinal()] = -1L;
        }
        for (var piece : baker.pieces(state, data, around)) {
            if (piece.faceMask() == 0) continue;
            StateInfo info = STATES.get(piece.material());
            if (info == null || !info.plain()) continue;
            for (Quad quad : quadsOf(piece.material(), piece.faceMask() & 63, info)) {
                if (piece.source() != null) {
                    float[] uv = quad.uv().clone();
                    if (com.koper.koper_lib.api.render.KenderUvBox.remap(quad.xyz(), uv, piece.source()))
                        quad = new Quad(quad.xyz(), uv, quad.direction(), quad.nx(), quad.ny(), quad.nz(), quad.layer(), quad.rgb());
                }
                if (piece.tint() != 0xFFFFFFFF)
                    quad = new Quad(quad.xyz(), quad.uv(), quad.direction(), quad.nx(), quad.ny(), quad.nz(), quad.layer(),
                        multiplyRgb(quad.rgb(), piece.tint()));
                if (piece.transform() != null) emitTransformed(room(out, quad.layer()), quad, x, y, z, piece.transform(), light);
                else emit(room(out, quad.layer()), quad, x + piece.x(), y + piece.y(), z + piece.z(), piece.scale(), light);
            }
        }
    }

    private static int multiplyRgb(int a, int b) {
        int out = 0;
        for (int shift = 0; shift < 24; shift += 8)
            out |= ((a >>> shift & 0xFF) * (b >>> shift & 0xFF) + 127) / 255 << shift;
        return out;
    }

    // what a block looks like from far away: a cell of local geometry shows its biggest piece
    private static BlockState shownState(KenderClientState.KontraRenderData k, int index, java.util.BitSet locals) {
        BlockState state = k.states[index];
        if (state == null || !locals.get(index)) return state;
        var baker = KenderLocalBlockRenderer.baker(state.getBlock());
        var data = k.localData.get(new BlockPos(k.locals[index * 3], k.locals[index * 3 + 1], k.locals[index * 3 + 2]));
        if (baker == null || data == null) return state;
        BlockState best = state;
        float biggest = 0f;
        for (var piece : baker.pieces(state, data, new long[6]))
            if (piece.scale() > biggest) { biggest = piece.scale(); best = piece.material(); }
        return best;
    }

    private byte[][] bakeFull(KenderClientState.KontraRenderData k, Chunk chunk, int[] blocks, java.util.BitSet cells,
                              java.util.BitSet locals, KontraLightSpill.AirLight air, byte[] own) {
        ByteBuffer[] out = OUT.get();
        for (ByteBuffer buffer : out) buffer.clear();
        float originX = chunk.cx * 16 + baseX, originY = chunk.cy * 16 + baseY, originZ = chunk.cz * 16 + baseZ;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int index : blocks) {
            if (!cells.get(index)) continue;
            BlockState state = k.states[index];
            if (state == null || index >= k.renderMasks.length) continue;
            if (locals.get(index)) {
                bakeLocal(k, index, state, out, k.offsets[index * 3] - originX - 0.5f, k.offsets[index * 3 + 1] - originY - 0.5f,
                    k.offsets[index * 3 + 2] - originZ - 0.5f, own != null && index < own.length ? own[index] : 0);
                continue;
            }
            int mask = k.renderMasks[index] & 63;
            if (mask == 0 && state.isSolidRender()) continue;
            StateInfo info = STATES.get(state);
            if (info == null || !info.plain()) continue;
            float x = k.offsets[index * 3] - originX - 0.5f;
            float y = k.offsets[index * 3 + 1] - originY - 0.5f;
            float z = k.offsets[index * 3 + 2] - originZ - 0.5f;
            if (state.hasOffsetFunction()) {
                var shift = state.getOffset(at.set(k.locals[index * 3], k.locals[index * 3 + 1], k.locals[index * 3 + 2]));
                x += (float)shift.x; y += (float)shift.y; z += (float)shift.z;
            }
            int light = own != null && index < own.length ? own[index] : 0;
            boolean opaque = KontraLightSpill.blocksLocalLight(state);
            boolean smooth = opaque && state.isSolidRender();
            int emission = state.getLightEmission();
            boolean shade = ambientOcclusion && smooth && emission == 0;
            int lx = k.locals[index * 3], ly = k.locals[index * 3 + 1], lz = k.locals[index * 3 + 2];
            for (Quad quad : quadsOf(state, mask, info)) {
                int cornerLights = 0;
                if (air != null && !air.levels().isEmpty()) {
                    if (smooth) {
                        float[] vertices = quad.xyz();
                        for (int corner = 0; corner < 4; corner++) {
                            int vertex = corner * 3;
                            int value = KontraLightSpill.bakedCornerLight(air.levels(), lx, ly, lz, quad.direction(),
                                vertices[vertex], vertices[vertex + 1], vertices[vertex + 2], emission);
                            cornerLights |= value << (corner * 4);
                        }
                    } else {
                        cornerLights = KontraLightSpill.bakedFaceLight(air.levels(), lx, ly, lz,
                            quad.direction(), emission, light, opaque) * 0x1111;
                    }
                }
                int cornerOcclusion = 0;
                if (shade) {
                    float[] vertices = quad.xyz();
                    for (int corner = 0; corner < 4; corner++) {
                        int vertex = corner * 3;
                        int value = KontraAmbientOcclusion.corner(k.localMap, at, lx, ly, lz, quad.direction(),
                            vertices[vertex], vertices[vertex + 1], vertices[vertex + 2]);
                        cornerOcclusion |= value << (corner * 2);
                    }
                }
                emit(room(out, quad.layer()), quad, x, y, z, 1f, 1f, 1f, cornerLights, cornerOcclusion);
            }
        }
        return finish(out);
    }

    // a cell of 2, 4 or 8 blocks shows the block most of it is made of, as one box around the blocks really
    // in it. a level loses detail, it never grows the outline: a full box per cell made a domino of 3 blocks
    // 8 thick, and six of them one wall. a face goes only when the neighbour's box covers it completely.
    // faces on the chunk border always stay: the neighbour may be at another level, and a hidden quad is
    // cheaper than a crack you can see the sky through
    private byte[][] bakeCoarse(KenderClientState.KontraRenderData k, Chunk chunk, int[] blocks, java.util.BitSet cells,
                                java.util.BitSet locals, int size, KontraLightSpill.AirLight air) {
        ByteBuffer[] out = OUT.get();
        for (ByteBuffer buffer : out) buffer.clear();
        int span = 16 / size;
        BlockState[] candidate = new BlockState[span * span * span];
        int[] votes = new int[span * span * span];
        boolean[] filled = new boolean[span * span * span];
        // per cell: lowest x y z, then one past the highest, in blocks from the cell's corner
        byte[] box = new byte[span * span * span * 6];
        for (int cell = 0; cell < span * span * span; cell++) {
            box[cell * 6] = box[cell * 6 + 1] = box[cell * 6 + 2] = (byte)size;
        }
        for (int index : blocks) {
            BlockState state = k.states[index];
            if (state == null || state.isAir() || k.fluidMasks[index] != 0 && !cells.get(index)) continue;
            state = shownState(k, index, locals);
            int x = (k.locals[index * 3] & 15) / size, y = (k.locals[index * 3 + 1] & 15) / size, z = (k.locals[index * 3 + 2] & 15) / size;
            int cell = (y * span + z) * span + x;
            filled[cell] = true;
            if (!cells.get(index)) continue;
            widen(box, cell * 6, k.locals[index * 3] & 15, x * size, 0);
            widen(box, cell * 6, k.locals[index * 3 + 1] & 15, y * size, 1);
            widen(box, cell * 6, k.locals[index * 3 + 2] & 15, z * size, 2);
            if (candidate[cell] == state) votes[cell]++;
            else if (votes[cell] == 0) { candidate[cell] = state; votes[cell] = 1; }
            else votes[cell]--;
        }
        for (int index : blocks) {
            if (!cells.get(index)) continue;
            int x = (k.locals[index * 3] & 15) / size, y = (k.locals[index * 3 + 1] & 15) / size, z = (k.locals[index * 3 + 2] & 15) / size;
            int cell = (y * span + z) * span + x;
            if (votes[cell] == 0 && candidate[cell] == null) candidate[cell] = shownState(k, index, locals);
        }
        // each side shows what is on that side. a floor meeting a wall ties the wall on a count over the whole
        // cell, and the wood came out through the quartz
        BlockState[] sideState = new BlockState[span * span * span * 6];
        int[] sideVotes = new int[span * span * span * 6];
        for (int index : blocks) {
            if (!cells.get(index)) continue;
            int lx = k.locals[index * 3] & 15, ly = k.locals[index * 3 + 1] & 15, lz = k.locals[index * 3 + 2] & 15;
            int cell = (ly / size * span + lz / size) * span + lx / size, at = cell * 6;
            int fx = lx % size, fy = ly % size, fz = lz % size;
            BlockState state = shownState(k, index, locals);
            for (Direction direction : Direction.values()) {
                int axis = direction.getAxis().ordinal();
                int from = axis == 0 ? fx : axis == 1 ? fy : fz;
                boolean positive = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE;
                if (positive ? from + 1 != box[at + 3 + axis] : from != box[at + axis]) continue;
                int side = at + direction.ordinal();
                if (sideState[side] == state) sideVotes[side]++;
                else if (sideVotes[side] == 0) { sideState[side] = state; sideVotes[side] = 1; }
                else sideVotes[side]--;
            }
        }
        for (int y = 0; y < span; y++) for (int z = 0; z < span; z++) for (int x = 0; x < span; x++) {
            int cell = (y * span + z) * span + x;
            BlockState state = candidate[cell];
            if (!filled[cell] || state == null) continue;
            int at = cell * 6;
            int bx = x * size + box[at], by = y * size + box[at + 1], bz = z * size + box[at + 2];
            int sx = box[at + 3] - box[at], sy = box[at + 4] - box[at + 1], sz = box[at + 5] - box[at + 2];
            for (Direction direction : Direction.values()) {
                int nx = x + direction.getStepX(), ny = y + direction.getStepY(), nz = z + direction.getStepZ();
                boolean inside = nx >= 0 && ny >= 0 && nz >= 0 && nx < span && ny < span && nz < span;
                if (inside) {
                    int neighbour = (ny * span + nz) * span + nx;
                    BlockState other = candidate[neighbour];
                    if (filled[neighbour] && other != null && other.canOcclude() && covered(box, at, neighbour * 6, direction, size)) continue;
                }
                BlockState shown = sideState[at + direction.ordinal()];
                if (shown == null) shown = state;
                StateInfo info = STATES.get(shown);
                if (info == null || !info.plain()) continue;
                Quad face = facesOf(shown, info)[direction.ordinal()];
                if (face == null) continue;
                int cornerLights = 0;
                if (air != null && !air.levels().isEmpty()) {
                    cornerLights = KontraLightSpill.coarseFaceLight(air.levels(), chunk.cx * 16 + bx, chunk.cy * 16 + by,
                        chunk.cz * 16 + bz, sx, sy, sz, direction, face.xyz(), shown.getLightEmission());
                }
                emit(room(out, face.layer()), face, bx - 0.5f, by - 0.5f, bz - 0.5f, sx, sy, sz, cornerLights);
            }
        }
        return finish(out);
    }

    private static void widen(byte[] box, int at, int local, int cellStart, int axis) {
        int from = local - cellStart;
        if (from < box[at + axis]) box[at + axis] = (byte)from;
        if (from + 1 > box[at + 3 + axis]) box[at + 3 + axis] = (byte)(from + 1);
    }

    // does the next cell's box touch this box's face and reach over all of it
    private static boolean covered(byte[] box, int mine, int other, Direction direction, int size) {
        int axis = direction.getAxis().ordinal();
        boolean positive = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE;
        if (positive ? box[mine + 3 + axis] != size || box[other + axis] != 0
            : box[mine + axis] != 0 || box[other + 3 + axis] != size) return false;
        for (int side = 1; side <= 2; side++) {
            int a = (axis + side) % 3;
            if (box[other + a] > box[mine + a] || box[other + 3 + a] < box[mine + 3 + a]) return false;
        }
        return true;
    }

    // ---- what the rest of the client calls

    /** The hull to draw this body with this frame, or null when the per-block path keeps it. */
    public static KontraHull forBody(KenderClientState.KontraRenderData k) {
        KontraHull existing = HULLS.get(k.id);
        boolean gpu = KenderFrame.vulkanActive() && KenderBridge.isOk();
        boolean ambientOcclusion = KhysicsConfig.get().kontraAmbientOcclusion;
        int threshold = renderThreshold(gpu);
        if (threshold <= 0) {
            if (existing != null) drop(k.id);
            return null;
        }
        if (existing != null && (existing.gpu != gpu || existing.ambientOcclusion != ambientOcclusion)) {
            drop(k.id);
            existing = null;
        }
        // The per-block instance only has one light value for the whole block.
        if (existing == null && drawCost(k) < threshold) {
            var air = KontraLightSpill.airLight(k);
            boolean lit = k.states.length >= 2 && air != null && !air.levels().isEmpty();
            if (!lit && !(ambientOcclusion && hasInsideCorner(k))) return null;
        }
        if (!contributorRegistered) {
            contributorRegistered = true;
            KenderFrame.register(new KenderFrame.Contributor() {
                @Override public void prepareFrame() {}
                @Override public void shaderFallback(boolean on) { clear(); }
                @Override public void reset() { clear(); }
            });
        }
        if (existing != null) return existing;
        KontraHull made = new KontraHull(k.id, gpu, ambientOcclusion);
        HULLS.put(k.id, made);
        if (!gpu) complainOnce("cpu-path", "[KontraHull] no native Vulkan draw here: bodies from {} blocks are baked once into MC's own render types (kenderCpuBakeMinBlocks), their quads still cost CPU each frame", renderThreshold(false));
        return made;
    }

    private static boolean hasInsideCorner(KenderClientState.KontraRenderData body) {
        if (body.ambientOcclusionShapeVersion != body.shapeVersion) {
            body.hasInsideCorner = KontraAmbientOcclusion.hasInsideCorner(body.localMap);
            body.ambientOcclusionShapeVersion = body.shapeVersion;
        }
        return body.hasInsideCorner;
    }

    // a block of local geometry is a pile of pieces, each drawn on its own on the per-block path. a plate of
    // 3000 micro blocks is only 188 blocks and took the frame rate apart long before the block count noticed
    static int renderThreshold(boolean gpu) {
        var cfg = KhysicsConfig.get();
        int giants = cfg.kontraHullMinBlocks;
        if (gpu || cfg.kenderCpuBakeMinBlocks <= 0) return giants;
        return giants <= 0 ? cfg.kenderCpuBakeMinBlocks : Math.min(giants, cfg.kenderCpuBakeMinBlocks);
    }

    private static int drawCost(KenderClientState.KontraRenderData k) {
        int cost = k.states.length;
        if (k.localData.isEmpty()) return cost;
        for (var cell : k.localData.keySet()) {
            BlockState state = k.localMap.get(cell);
            var baker = state == null ? null : KenderLocalBlockRenderer.baker(state.getBlock());
            if (baker != null) cost += baker.weight();
        }
        return cost;
    }

    public void draw(KenderClientState.KontraRenderData k, float px, float py, float pz, Quaternionf rotation,
                     net.minecraft.world.phys.Vec3 cam, LevelLightEngine light) {
        frame(k, px, py, pz, rotation, cam, light);
    }

    /** Block indices the per-block path still has to look at. */
    public int[] specials() { return specials; }

    /** True when this block's solid part already lives in a baked chunk. */
    public boolean bakedCell(int index) { return baked.get(index); }

    public static void blockChanged(long id, BlockPos local) {
        KontraHull hull = HULLS.get(id);
        if (hull != null) {
            hull.markChanged(local);
            hull.data = null; // classify the new state, re-list the chunk
        }
    }

    /** One cell of the current record changed in place; no renumbering, so one chunk's lists take it. */
    public static void cellChanged(long id, BlockPos local, int index, BlockState before, BlockState now) {
        KontraHull hull = HULLS.get(id);
        if (hull == null) return;
        var k = hull.data;
        if (k == null) {
            hull.markChanged(local);
            return;
        }
        Chunk chunk = hull.chunks.get(key(local.getX() >> 4, local.getY() >> 4, local.getZ() >> 4));
        boolean lightChanged = (before == null ? 0 : before.getLightEmission()) != now.getLightEmission();
        // a new chunk needs a slot and bounds, a lamp reaches into chunks around it: relist the body
        if (chunk == null || lightChanged) {
            hull.markChanged(local);
            hull.data = null;
            return;
        }
        boolean listed = false;
        for (int block : chunk.blocks) if (block == index) { listed = true; break; }
        if (now.isAir()) {
            if (listed) {
                int[] kept = new int[chunk.blocks.length - 1];
                int at = 0;
                for (int block : chunk.blocks) if (block != index) kept[at++] = block;
                chunk.blocks = kept;
            }
            hull.baked.clear(index);
        } else {
            if (!listed) {
                chunk.blocks = Arrays.copyOf(chunk.blocks, chunk.blocks.length + 1);
                chunk.blocks[chunk.blocks.length - 1] = index;
            }
            StateInfo info = STATES.get(now);
            if (info == null) info = classify(now, CONTEXT.reset(local, local, now, k.localMap, k.blockEntities).kontra(id), local);
            boolean own = k.localData.containsKey(local);
            boolean bakedCellNow = own && hull.localBakes(k, now, local);
            hull.bakedLocal.set(index, bakedCellNow);
            boolean plain = info.plain() && !own || bakedCellNow;
            hull.baked.set(index, plain);
            if (!plain || !now.getFluidState().isEmpty()) {
                boolean known = false;
                for (int special : hull.specials) if (special == index) { known = true; break; }
                if (!known) {
                    hull.specials = Arrays.copyOf(hull.specials, hull.specials.length + 1);
                    hull.specials[hull.specials.length - 1] = index;
                }
            }
        }
        hull.markChanged(local);
    }

    public static void drop(long id) {
        KontraHull hull = HULLS.remove(id);
        if (hull == null) return;
        bakesInFlight -= hull.inFlightCount();
        if (hull.gpu) KenderBridge.hullRemove(id);
    }

    private int inFlightCount() {
        int count = 0;
        for (Chunk chunk : order) for (boolean flying : chunk.inFlight) if (flying) count++;
        return count;
    }

    public static void clear() {
        for (long id : List.copyOf(HULLS.keySet())) drop(id);
        if (KenderBridge.isOk()) KenderBridge.hullRemoveAll();
    }

    /** Fresh tint and model lookups after a resource reload. */
    public static void forgetModels() {
        clear();
        STATES.clear();
        QUADS.clear();
        FACES.clear();
        atlasId = null;
    }

    public static String statsLine() {
        long[] stats = KenderBridge.hullStats();
        return "bodies=" + stats[0] + " chunks=" + stats[1] + "/" + stats[2] + " quads=" + stats[3]
            + " vram=" + stats[4] + "MB bakes=" + bakesInFlight;
    }
}
