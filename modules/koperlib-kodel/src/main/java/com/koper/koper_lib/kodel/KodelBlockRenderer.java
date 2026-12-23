package com.koper.koper_lib.kodel;

import com.koper.koper_lib.kender.KenderBridge;
import com.koper.koper_lib.kender.KenderFrame;
import com.koper.koper_lib.kender.KenderVk;
import com.koper.koper_lib.api.core.KenderModelScene;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

// a block drawn from a .kodel, with no block entity: vanilla draws nothing (empty model) and this does.
// static blocks are instanced on the Kender Vulkan path, animated ones skinned on the GPU, and anything
// the GPU cannot take goes through COLLECT_SUBMITS. the position index is built on chunk load, so
// rendering never scans the world per frame
public final class KodelBlockRenderer {

    private KodelBlockRenderer() {}

    // per-placed-block render state. curClip/clipStart give each block its own animation timeline,
    // so a play_once / hold_on_last_frame clip (door, lever) restarts from frame 0 when the trigger flips
    private static final class Placed {
        final BlockPos pos;
        final KodelBlockBook.Binding bind;
        final BlockState state;    // for rotate_by facing + state triggers ("lit" etc)
        final net.minecraft.world.phys.AABB cullBox; // precomputed once (blocks don't move) — no per-frame alloc
        final boolean animated;    // cached — the per-frame loop must not re-derive this per block
        final boolean gpuEligible; // not translucent -> can ride the raw Vulkan path (tint rides an instance attr now)
        final float tintEnc;       // tint as VALUE r + g*256 + b*65536 — raw rgba8 bits in a float are NaN food
        final MState mst;          // shared per-variant GPU state: 2 field reads instead of map lookups per block per frame
        final String gpuKey;       // static: the variant's GPU mesh key (model + visible bones + skin). animated: the model
        int lightCache = -1;       // packed light, refreshed staggered / by the light watchdog
        long trigAt = -1;          // trigger cache — redstone is 6 world reads, NOT per-frame material
        java.util.Set<String> trigSet = java.util.Set.of();
        String trigKey = "";       // stable joined form of trigSet, goes into pose-share keys
        String curClip;     // clip currently playing (null = none)
        double clipStart;   // time (s) the current clip began
        Placed(BlockPos pos, KodelBlockBook.Binding bind, BlockState state) {
            this.pos = pos; this.bind = bind; this.state = state;
            this.animated = !bind.anim().isEmpty() || bind.animation() != null || !bind.clips().isEmpty();
            // a static block with a bone filter or a state skin gets its own GPU mesh (see Variant), so only
            // the skinned path still needs one whole mesh per model
            // skinned: one whole mesh per model, a bone filter rides it as zeroed bones, a state skin cannot
            this.gpuEligible = bind.renderKind() != 3 && (!animated || bind.textureWhen().isEmpty());
            this.tintEnc = KenderFrame.tintEnc(bind.tint());
            this.gpuKey = animated ? bind.model() : variant(bind, state).key();
            this.mst = state(gpuKey);
            if (!this.gpuEligible) this.mst.cpuOnly = true;
            // a stretch/shift op can send a bone far above its own cell (a lift mast climbs 5 blocks),
            // and a model culled by its cell just pops out of view. give those room
            double reach = bind.anim().stream().anyMatch(op ->
                op.kind() == KodelBlockBook.SHIFT || op.kind() == KodelBlockBook.STRETCH) ? 8.0 : 3.0;
            this.cullBox = new net.minecraft.world.phys.AABB(
                pos.getX() - 1, pos.getY() - 0.5, pos.getZ() - 1,
                pos.getX() + 2, pos.getY() + reach, pos.getZ() + 2); // margin for tall/wide models
        }
    }

    // per-model GPU-path status, shared by every Placed of that model
    static final class MState {
        volatile boolean texReady;
        volatile boolean gpuAnim;
        volatile boolean cpuOnly;
        final Map<String, Integer> groupIdx = new HashMap<>();
        final List<String> groupOrder = new ArrayList<>();
        final List<AnimArgs> groupArgs = new ArrayList<>();
        final it.unimi.dsi.fastutil.floats.FloatArrayList bones = new it.unimi.dsi.fastutil.floats.FloatArrayList();
        float[] animInstances = new float[0];
    }
    private record AnimArgs(KodelBlockBook.Binding bind, String target, double clipTime,
                            java.util.Set<String> active, BlockState state, Fade fade) {}

    // a clip change blends from the old clip, still running, into the new one. Placed is rebuilt when
    // the blockstate changes (that is what switches the clip), so what played last is kept by position
    static final double FADE_SECONDS = 0.35;
    record Fade(String from, double fromTime, double start) {}
    private record Last(String clip, double time) {}
    private static final Map<Long, Last> LAST_CLIP = new ConcurrentHashMap<>();
    private static final Map<Long, Fade> FADES = new ConcurrentHashMap<>();

    private record KontraClip(String clip, double start) {}
    private static final Map<String, KontraClip> KONTRA_CLIPS = new ConcurrentHashMap<>();

    private static double kontraClipTime(long kontraId, BlockPos local, String clip, KodelBlockBook.Binding bind, double now) {
        if (java.util.Objects.equals(clip, bind.animation())) return now;
        String key = kontraId + "@" + local.asLong();
        KontraClip last = KONTRA_CLIPS.get(key);
        if (last == null || !java.util.Objects.equals(last.clip(), clip)) {
            last = new KontraClip(clip, now);
            KONTRA_CLIPS.put(key, last);
        }
        return now - last.start();
    }

    static Fade fadeOf(BlockPos pos, String target, double clipTime, double now) {
        long key = pos.asLong();
        Last last = LAST_CLIP.put(key, new Last(target, clipTime));
        Fade fade = FADES.get(key);
        if (last != null && !java.util.Objects.equals(last.clip(), target)) {
            fade = new Fade(last.clip(), last.time(), now);
            FADES.put(key, fade);
        }
        if (fade != null && now - fade.start() >= FADE_SECONDS) {
            FADES.remove(key);
            return null;
        }
        return fade;
    }

    // bone world matrices for this frame, mixed with the previous clip while a fade runs
    private static float[] blended(KodelBook.Entry entry, KodelBlockBook.Binding bind, String clip, double clipTime,
                                   double now, java.util.Set<String> active, BlockState state, Fade fade) {
        float[] current = worldOf(entry, buildPoseScratch(bind, clip, clipTime, now, active, state));
        if (fade == null) return current;
        current = current.clone();
        float[] before = worldOf(entry, buildPoseScratch(bind, fade.from(), fade.fromTime() + (now - fade.start()),
                now, active, state));
        double x = Math.clamp((now - fade.start()) / FADE_SECONDS, 0.0, 1.0);
        float f = (float) (x * x * (3 - 2 * x));
        float[] out = new float[current.length];
        for (int i = 0; i < out.length; i++) out[i] = before[i] + (current[i] - before[i]) * f;
        return out;
    }
    // one GPU mesh per variant, not per .kodel file. A binding that cuts bones out of its file (bearing
    // base and rotor share bearing.kodel) or swaps skins by state (lit lamp, powered gate, engine level)
    // used to fall back to a CPU bake every frame, because the GPU held the whole file once. Now each
    // (model, visible bones, skin) is its own uploaded mesh and stays instanced in the world and on bodies.
    record Variant(KodelBlockBook.Binding bind, String key, String model, java.util.Set<String> visible,
                   net.minecraft.resources.Identifier texture) {}
    private static final Map<BlockState, Variant> VARIANTS = new ConcurrentHashMap<>();

    static boolean variesMesh(KodelBlockBook.Binding b) {
        // two blocks may also share a file and only name another skin (drill and drill l2, the scrap crates)
        return !b.bones().isEmpty() || !b.boneWhen().isEmpty() || !b.textureWhen().isEmpty()
            || !KodelTextures.ownSkin(b.model(), b.texture());
    }

    static Variant variant(KodelBlockBook.Binding b, BlockState state) {
        Variant v = VARIANTS.get(state);
        if (v != null && v.bind() == b) return v; // a reload hands out new bindings, so identity guards the cache
        java.util.Set<String> visible = visibleOf(b, state);
        net.minecraft.resources.Identifier tex = textureAt(b, state);
        String key = variesMesh(b)
            ? b.model() + '#' + (visible == null ? "*" : String.join(",", new java.util.TreeSet<>(visible))) + '#' + tex
            : b.model();
        v = new Variant(b, key, b.model(), visible == null ? null : java.util.Set.copyOf(visible), tex);
        VARIANTS.put(state, v);
        return v;
    }

    private static final Map<String, MState> MODEL_STATE = new ConcurrentHashMap<>();
    static MState state(String model) { return MODEL_STATE.computeIfAbsent(model, k -> new MState()); }
    private static final ThreadLocal<Map<String, float[]>> POSE_SCRATCH =
        ThreadLocal.withInitial(HashMap::new);
    private static final ThreadLocal<Map<String, float[]>> CPU_BAKE_SCRATCH =
        ThreadLocal.withInitial(HashMap::new);
    private static final ThreadLocal<List<List<Placed>>> CPU_LIST_SCRATCH =
        ThreadLocal.withInitial(ArrayList::new);

    // chunkPos.pack() -> list of koperblocks in that chunk
    private static final Map<Long, List<Placed>> INDEX = new ConcurrentHashMap<>();
    // dirty rebuilds work from this index. Scanning every loaded chunk again was the real 100k-block tax.
    private static final Map<String, List<Placed>> STATIC_BY_MODEL = new HashMap<>();
    private static final List<Placed> STATIC_WATCH = new ArrayList<>();
    private static int staticWatchCursor;
    // model -> animated placed blocks (flat, for the GPU skinning feeder — no full-INDEX walk per frame)
    private static final Map<String, List<Placed>> ANIM_BY_MODEL = new ConcurrentHashMap<>();

    private static void animAdd(Placed p) {
        ANIM_BY_MODEL.computeIfAbsent(p.bind.model(), k -> new CopyOnWriteArrayList<>()).add(p);
    }
    private static void animRemove(Placed p) {
        List<Placed> l = ANIM_BY_MODEL.get(p.bind.model());
        // keep the empty entry — prepAnimated must see it once more to clear the GPU instances (no ghosts)
        if (l != null) l.remove(p);
    }

    private static void staticAdd(Placed p) {
        STATIC_BY_MODEL.computeIfAbsent(p.gpuKey, k -> new ArrayList<>()).add(p);
        STATIC_WATCH.add(p);
    }

    private static void staticRemove(Placed p) {
        List<Placed> l = STATIC_BY_MODEL.get(p.gpuKey);
        if (l != null) {
            l.remove(p);
            if (l.isEmpty()) STATIC_BY_MODEL.remove(p.gpuKey);
        }
        int at = STATIC_WATCH.indexOf(p);
        if (at >= 0) {
            STATIC_WATCH.remove(at);
            if (at < staticWatchCursor) staticWatchCursor--;
        }
    }

    private static void placedAdd(Placed p) {
        if (p.animated) animAdd(p); else staticAdd(p);
    }

    private static void placedRemove(Placed p) {
        if (p.animated) animRemove(p); else staticRemove(p);
    }

    public static void init() {
        ClientChunkEvents.CHUNK_LOAD.register((world, chunk) -> indexChunk(world, chunk));
        ClientChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> unindexChunk(chunk.getPos().pack()));
        LevelRenderEvents.COLLECT_SUBMITS.register(KodelBlockRenderer::onCollect);
        net.fabricmc.fabric.api.resource.ResourceManagerHelper.get(net.minecraft.server.packs.PackType.CLIENT_RESOURCES)
            .registerReloadListener(new net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener() {
                @Override public net.minecraft.resources.Identifier getFabricId() {
                    return net.minecraft.resources.Identifier.fromNamespaceAndPath("koper_lib", "kender_block_reload");
                }

                // models and textures are forgotten first, or every block is indexed with the skin it had before
                @Override public java.util.Collection<net.minecraft.resources.Identifier> getFabricDependencies() {
                    return List.of(net.minecraft.resources.Identifier.fromNamespaceAndPath(KoperKodelMod.MOD_ID, "kodel_book"));
                }

                @Override
                public void onResourceManagerReload(net.minecraft.server.packs.resources.ResourceManager manager) {
                    Minecraft.getInstance().execute(KodelBlockRenderer::reindexLoadedChunks);
                }
            });
        KenderFrame.register(new KenderFrame.Contributor() {
            @Override public void prepareFrame() {
                prepInstances();
                prepAnimated();
            }

            @Override public void originChanged() { ALL_DIRTY = true; }

            @Override public void shaderFallback(boolean on) { if (on) clearIndex(); }

            @Override public void reset() { clearIndex(); }
        });
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Kodel] model block renderer up");
    }

    static void unindexChunk(long key) {
        List<Placed> old = INDEX.remove(key);
        if (old == null) return;
        for (Placed p : old) {
            placedRemove(p);
            DIRTY.add(p.gpuKey);
        }
    }

    public static void clearIndex() {
        // these ids belong only to model blocks and kontra. Create and public API use their own negative id space.
        for (long id : MODEL_IDS.values()) KenderBridge.geoRemove(id);
        MODEL_IDS.clear();
        INDEX.clear();
        ANIM_BY_MODEL.clear();
        STATIC_BY_MODEL.clear();
        STATIC_WATCH.clear();
        MODEL_STATE.clear();
        LAST_CLIP.clear();
        FADES.clear();
        KONTRA_CLIPS.clear();
        VARIANTS.clear();
        staticWatchCursor = 0;
        DIRTY.clear();
        ALL_DIRTY = true;
        TEX_WAIT.clear();
        UPLOADED.clear();
        SKIN_UPLOADED.clear();
        SKIN_FALLBACK.clear();
        LAST_TEX.clear();
        BONE_ORDER.clear();
        LOG_NOTEX.clear();
        LOG_TEX.clear();
        LOG_SKIN.clear();
        KodelTriggerBox.clear();
        STATIC_MESH.clear();
        MOVING_MESH.clear();
        SKIN_MESH.clear();
        KONTRA_MATERIAL.clear();
        KONTRA_VARIANT.clear();
        KONTRA_BATCH.clear();
        KONTRA_LIVE.clear();
        KONTRA_TEX_OK.clear();
        KONTRA_SKIN_BIND.clear();
        KONTRA_SKIN_BATCH.clear();
        KONTRA_SKIN_BONES.clear();
        KONTRA_SKIN_LIVE.clear();
        KONTRA_SKIN_OK.clear();
    }

    private static void reindexLoadedChunks() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel world = mc.level;
        clearIndex();
        if (world == null || mc.player == null || KodelBlockBook.isEmpty()) return;

        BlockPos playerPos = mc.player.blockPosition();
        ChunkPos center = new ChunkPos(playerPos.getX() >> 4, playerPos.getZ() >> 4);
        int radius = mc.options.getEffectiveRenderDistance() + 2;
        int indexed = 0;
        for (int x = center.x() - radius; x <= center.x() + radius; x++) {
            for (int z = center.z() - radius; z <= center.z() + radius; z++) {
                LevelChunk chunk = world.getChunkSource().getChunk(
                    x, z, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
                if (chunk == null) continue;
                indexChunk(world, chunk);
                indexed++;
            }
        }
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Kodel] resource reload reindexed {} loaded chunks", indexed);
    }

    // ── culling + pause-aware clock (real perf, not Vulkan) ──────────────────────
    // MC's OWN camera cull-frustum (CameraRenderState.cullFrustum), captured each frame from the render mixin.
    // already camera-prepared -> isVisible(worldAABB) is the EXACT test MC uses for chunks/entities. zero guessing.

    // a clock that FREEZES while the game is paused (singleplayer) so animations stop with the world
    private static double clock(Minecraft mc) {
        return KodelClock.seconds();
    }

    // palette check rejects almost every section without touching all its positions; only a section
    // that can actually contain a bound block pays the 4096-state walk.
    static void indexChunk(ClientLevel world, LevelChunk chunk) {
        if (KodelBlockBook.isEmpty()) return;

        ChunkPos cp = chunk.getPos();
        int baseX = cp.getMinBlockX(), baseZ = cp.getMinBlockZ();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        List<Placed> found = new ArrayList<>();

        var sections = chunk.getSections();
        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            var section = sections[sectionIndex];
            if (section == null || section.hasOnlyAir()
                    || !section.maybeHas(s -> KodelBlockBook.binding(s.getBlock()) != null)) continue;
            int baseY = world.getSectionYFromSectionIndex(sectionIndex) << 4;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState s = section.getBlockState(x, y, z);
                        KodelBlockBook.Binding b = KodelBlockBook.binding(s.getBlock());
                        if (b == null) continue;
                        m.set(baseX + x, baseY + y, baseZ + z);
                        found.add(new Placed(m.immutable(), b, s));
                    }
                }
            }
        }

        List<Placed> old = found.isEmpty() ? INDEX.remove(cp.pack())
                                           : INDEX.put(cp.pack(), new CopyOnWriteArrayList<>(found));
        if (old != null) for (Placed p : old) { placedRemove(p); DIRTY.add(p.gpuKey); }
        for (Placed p : found) { placedAdd(p); DIRTY.add(p.gpuKey); }
    }

    // called from KodelBlockUpdateMixin on EVERY client block change — keeps the index live
    public static void onBlockChanged(BlockPos pos, BlockState state) {
        if (KodelBlockBook.isEmpty()) return;
        long key = ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4);
        BlockPos ip = pos.immutable();
        KodelBlockBook.Binding b = KodelBlockBook.binding(state.getBlock());
        List<Placed> list = INDEX.get(key);
        if (list != null) {
            for (Placed p : list) {
                if (p.pos.equals(ip)) {
                    list.remove(p);
                    placedRemove(p);
                    DIRTY.add(p.gpuKey); // only THIS model rebuilds, not the whole world
                    break;
                }
            }
            if (list.isEmpty() && b == null) INDEX.remove(key);
        }
        if (b != null) {
            if (list == null) { list = new CopyOnWriteArrayList<>(); INDEX.put(key, list); }
            Placed np = new Placed(ip, b, state);
            list.add(np);
            placedAdd(np);
            DIRTY.add(np.gpuKey);
        }
    }

    private static void onCollect(LevelRenderContext ctx) {
        renderGeo(ctx.submitNodeCollector(), ctx.poseStack());
    }

    // second entry point: runs the geo pass without going through COLLECT_SUBMITS. Left over from a 26.2
    // snapshot where a renderer swallowed the event; nothing calls it today (Sodium fires it normally).
    // Kept public on purpose — it is the hook to reach for if some renderer ever eats the event again.
    public static void renderGeo(OrderedSubmitNodeCollector collector, PoseStack poseStack) {
        KenderVk.tryInit(); // share MC's Vulkan device once, on the render thread
        if (INDEX.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;

        var cam = mc.gameRenderer.mainCamera().position();

        var cfg = com.koper.koper_lib.kender.KenderConfig.get();
        // render up to the world render distance (frustum culls off-screen) — never the old tiny 128 cap.
        // an explicit config value larger than the render distance still wins
        float renderDist = (mc.options.getEffectiveRenderDistance() + 2) * 16f;
        float cullDist = cfg.kenderBlockCullDistance > 0 ? Math.max(cfg.kenderBlockCullDistance, renderDist) : renderDist;
        float cullSq = cullDist * cullDist;

        // shared clock for spins (seconds) — freezes on pause
        double timeSec = clock(mc);
        boolean vkGeo = KenderFrame.vulkanActive(); // static blocks go to the Vulkan instanced path -> skip them in the MC loop

        // MC's real cull-frustum (captured from the render mixin): skip ONLY what the camera can't see
        var frustum = KenderFrame.frustum();

        // per-frame cache: identical (model+clip+frame+powered) animated blocks share ONE baked posed mesh,
        // so 40 synced kapokas = 1 bone-tree walk + 40 cheap static draws instead of 40 walks.
        Map<String, float[]> bakeCache = CPU_BAKE_SCRATCH.get();
        bakeCache.clear();

        Iterable<List<Placed>> renderLists = INDEX.values();
        if (vkGeo) {
            List<List<Placed>> cpuLists = CPU_LIST_SCRATCH.get();
            cpuLists.clear();
            for (List<Placed> list : STATIC_BY_MODEL.values()) {
                if (!list.isEmpty() && (list.get(0).mst.cpuOnly || !list.get(0).mst.texReady)) cpuLists.add(list);
            }
            for (List<Placed> list : ANIM_BY_MODEL.values()) {
                if (!list.isEmpty() && (list.get(0).mst.cpuOnly || !list.get(0).mst.gpuAnim)) cpuLists.add(list);
            }
            renderLists = cpuLists;
        }

        for (List<Placed> list : renderLists) {
            for (Placed p : list) {
                // GPU-owned blocks bail on two field reads — this loop must stay ~free at 100k blocks.
                // static: skip once the texture is on the Vulkan path (MC's draw is what loads it first).
                // animated: skip once the skinning feeder went live for the model.
                if (vkGeo && p.gpuEligible && (p.animated ? p.mst.gpuAnim : p.mst.texReady)) continue;

                KodelBlockBook.Binding bind = p.bind;
                double dx = p.pos.getX() + 0.5 - cam.x;
                double dy = p.pos.getY() - cam.y;
                double dz = p.pos.getZ() + 0.5 - cam.z;
                if (dx * dx + dy * dy + dz * dz > cullSq) continue;
                // off-screen cull with MC's real frustum + the block's precomputed box (no per-frame alloc)
                if (frustum != null && !frustum.isVisible(p.cullBox)) continue;

                boolean animated = p.animated;

                // resolve a FLAT mesh for this frame. animated -> bake the pose once per shared key. static -> cached mesh.
                float[] mesh;
                if (animated) {
                    var act = triggers(p, mc.level);
                    String target = selectClip(bind, act);
                    double ct = clipTime(p, target, timeSec);
                    Fade fade = fadeOf(p.pos, target, ct, timeSec);
                    long frame = Math.round(ct * 60.0); // 60fps anim resolution; synced blocks share the key
                    // shift/stretch read a NUMBER off the blockstate, so two blocks on the same clip and
                    // frame can still be posed differently. without this in the key they all share
                    // whichever mesh got baked first and nothing ever appears to move
                    java.util.Set<String> visible = visibleOf(bind, p.state);
                    String key = bind.model() + '|' + target + '|' + frame + '|' + p.trigKey
                            + stateKey(bind, p.state)
                            + (visible == null ? "" : "|" + new java.util.TreeSet<>(visible));
                    mesh = fade == null ? bakeCache.get(key) : null;
                    if (mesh == null) {
                        KodelBook.Entry entry = KodelBook.get(bind.model());
                        if (entry == null) continue;
                        // a fading block is posed on its own: two clips mixed, shared by nobody
                        float[] world = blended(entry, bind, target, ct, timeSec, act, p.state, fade);
                        mesh = KodelModelRender.bake(entry.model(), world, null, visible);
                        if (fade == null) bakeCache.put(key, mesh);
                    }
                } else {
                    java.util.Set<String> visible = visibleOf(bind, p.state);
                    mesh = staticMesh(bind.model(), visible);
                }
                if (mesh == null) continue;

                RenderType rt = renderType(bind, p.state);
                int light = KenderFrame.packedLight(mc.level, p.pos); // real world light, not full-bright
                int tint = bind.tint();                   // procedural color (white = untinted)
                final float[] fm = mesh;

                poseStack.pushPose();
                poseStack.translate(dx, dy, dz);
                applyFacing(poseStack, bind, p.state);
                applyBaseTransform(poseStack, bind);
                collector.submitCustomGeometry(poseStack, rt, (snap, consumer) -> {
                    try { // a malformed model must never crash the game
                        renderStatic(fm, snap, consumer, light, OverlayTexture.NO_OVERLAY, tint);
                    } catch (Throwable ignored) {}
                });
                poseStack.popPose();
            }
        }
    }

    // render a geo model ON a kontraktion — called from KenderRenderer for each contraption block
    // poseStack is already at the block corner (after translate ox-0.5..). returns true = this is a geo block, skip vanilla submit
    public static boolean submitGeoOnKontra(OrderedSubmitNodeCollector collector, PoseStack poseStack, BlockState state) {
        return submitGeoOnKontra(collector, poseStack, state, 0L, null);
    }

    public static boolean submitGeoOnKontra(OrderedSubmitNodeCollector collector, PoseStack poseStack,
                                            BlockState state, long kontraId, BlockPos local) {
        KodelBlockBook.Binding bind = KodelBlockBook.binding(state.getBlock());
        if (bind == null || !bind.onKontra()) return false;

        KodelBook.Entry entry = KodelBook.get(bind.model());
        if (entry == null) return true; // a model block: suppress vanilla even if the model is missing
        // no fixed world position on a moving kontra, so no redstone. state triggers ("lit") and
        // code triggers keyed by (kontraId, local) still fire: the engine glows while driving
        double now = KodelClock.seconds();
        var active = stateTriggers(bind, state, kontraId, local);
        float[] mesh;
        LIVE.set(local == null ? null : liveValues(bind, kontraId, local, state));
        try {
            mesh = movingMesh(entry, bind, state, active, now,
                clip -> kontraClipTime(kontraId, local, clip, bind, now));
        } finally { LIVE.remove(); }
        if (mesh == null) return true;
        submitMovingGeometry(collector, poseStack, state, bind, mesh, 0x00F000F0, 0xFFFFFFFF);
        return true;
    }

    static KenderModelScene.Result submitForeignModel(OrderedSubmitNodeCollector collector,
            KenderModelScene.Context context, KodelSceneClocks clocks) {
        BlockState state = context.state();
        if (state == null) return KenderModelScene.Result.UNHANDLED;
        KodelBlockBook.Binding bind = KodelBlockBook.binding(state.getBlock());
        if (bind == null || !bind.onKontra()) return KenderModelScene.Result.UNHANDLED;
        KodelBook.Entry entry = KodelBook.get(bind.model());
        if (entry == null || collector == null) return KenderModelScene.Result.UNAVAILABLE;
        double now = KodelClock.seconds();
        var active = stateTriggers(bind, state, ignored -> false);
        float[] mesh = movingMesh(entry, bind, state, active, now,
            clip -> clocks.time(context.owner(), context.localPos(), clip, bind.animation(), now));
        if (mesh == null || mesh.length == 0) return KenderModelScene.Result.UNAVAILABLE;
        var pose = new PoseStack();
        PoseStack.Pose corner = context.cornerToCamera();
        pose.last().set(corner);
        submitMovingGeometry(collector, pose, state, bind, mesh, context.packedLight(),
            net.minecraft.util.ARGB.multiply(bind.tint(), context.tint()));
        return KenderModelScene.Result.SUBMITTED_CPU;
    }

    private static float[] movingMesh(KodelBook.Entry entry, KodelBlockBook.Binding bind,
            BlockState state, java.util.Set<String> active, double now,
            java.util.function.ToDoubleFunction<String> clipClock) {
        var visible = visibleOf(bind, state);
        boolean animated = !bind.anim().isEmpty() || bind.animation() != null || !bind.clips().isEmpty();
        if (!animated) return staticMesh(bind.model(), visible);
        String clip = selectClip(bind, active);
        double clipTime = clipClock.applyAsDouble(clip);
        // Capture the mesh now: the shared pose scratch is overwritten by the next block.
        float[] world = worldOf(entry, buildPoseScratch(bind, clip, clipTime, now, active, state));
        // most animated parts stand still most of the time (a burner out, an engine idle): the same
        // bone pose bakes the same mesh, and baking every one of them every frame took a fifth of the
        // render thread near a ship (owner 2026-11-20)
        MovingKey key = new MovingKey(bind.model(), visible, world);
        float[] cached = MOVING_MESH.get(key);
        if (cached != null) return cached;
        float[] mesh = KodelModelRender.bake(entry.model(), world, null, visible);
        if (MOVING_MESH.size() > MOVING_MESH_MAX) MOVING_MESH.clear();
        MOVING_MESH.put(new MovingKey(bind.model(), visible == null ? null : java.util.Set.copyOf(visible), world.clone()), mesh);
        return mesh;
    }

    private record MovingKey(String model, java.util.Set<String> visible, float[] world) {
        @Override public boolean equals(Object o) {
            return o instanceof MovingKey k && model.equals(k.model) && java.util.Objects.equals(visible, k.visible)
                && java.util.Arrays.equals(world, k.world);
        }
        @Override public int hashCode() {
            return (model.hashCode() * 31 + java.util.Objects.hashCode(visible)) * 31 + java.util.Arrays.hashCode(world);
        }
    }

    // a running animation makes a new pose every frame; past this many meshes the cache starts over
    private static final int MOVING_MESH_MAX = 2048;
    private static final Map<MovingKey, float[]> MOVING_MESH = new ConcurrentHashMap<>();

    private static void submitMovingGeometry(OrderedSubmitNodeCollector collector, PoseStack poseStack,
            BlockState state, KodelBlockBook.Binding bind, float[] mesh, int light, int tint) {
        poseStack.pushPose();
        try {
            poseStack.translate(0.5, 0, 0.5);
            applyFacing(poseStack, bind, state);
            applyBaseTransform(poseStack, bind);
            RenderType type = (tint >>> 24) < 255
                ? RenderTypes.entityTranslucent(textureAt(bind, state)) : renderType(bind, state);
            collector.submitCustomGeometry(poseStack, type, (snap, consumer) ->
                renderStatic(mesh, snap, consumer, light, OverlayTexture.NO_OVERLAY, tint));
        } finally { poseStack.popPose(); }
    }

    // ── 2b: direct Vulkan instancing (static + GPU-skinned animated) ──────────
    private static final Map<String, Long> MODEL_IDS = new ConcurrentHashMap<>();
    private static final java.util.Set<Long> UPLOADED = ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> LOG_NOTEX = ConcurrentHashMap.newKeySet(); // log "no texture" once per model
    private static final java.util.Set<String> LOG_TEX = ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.atomic.AtomicLong NEXT_MODEL_ID = new java.util.concurrent.atomic.AtomicLong(1);

    // per-model dirty tracking — a placed block rebuilds ONE model's instances, not the whole world.
    // ALL_DIRTY only on origin shift / reload. models waiting for a texture retry on a slow heartbeat
    // instead of rebuilding every frame (that every-frame rebuild was a silent fps eater).
    private static final java.util.Set<String> DIRTY = ConcurrentHashMap.newKeySet();
    private static volatile boolean ALL_DIRTY = true;
    private static final java.util.Set<String> TEX_WAIT = ConcurrentHashMap.newKeySet();

    // GPU skinning bookkeeping: models that refused the GPU path stay on CPU forever (no retry spam)
    private static final java.util.Set<String> SKIN_FALLBACK = ConcurrentHashMap.newKeySet();
    private static final java.util.Set<Long> SKIN_UPLOADED = ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> LOG_SKIN = ConcurrentHashMap.newKeySet();
    // per-frame upload dedup: texture push only on change; bone SSBO only when the anim-state set moved
    // (a 60fps-bucketed clip at 300fps repeats the same bones ~5 frames in a row — don't re-walk/re-upload)
    private static final Map<Long, Long> LAST_TEX = new ConcurrentHashMap<>();
    private static final Map<String, List<String>> BONE_ORDER = new ConcurrentHashMap<>();

    // safety net: if NO world pass consumed the armed frame for 60 frames straight, our label match is
    // dead (renamed pass / unknown renderer) — latch to the CPU path so blocks stay VISIBLE, not gone

    // only when the user opted in AND MC shared its Vulkan device with us; else stay on COLLECT_SUBMITS
    // resolved once per frame in armFrame — KenderFrame.vulkanActive() runs per block, and asking a shader mod
    // over reflection that often would cost more than it saves



    // per-frame handoff between the LevelRenderer HEAD mixin (arms + hands us the viewProj) and the
    // submitRenderPass mixin (consumes it exactly once, on the first world pass). keeps the draw single.





    // trigger + clip-timeline helpers shared by the GPU feeder and the CPU fallback (MUST stay in sync).
    // a trigger is: "powered" = redstone at the block, anything else = a true boolean blockstate
    // property of that name ("lit", "open"...) OR a KodelTriggerBox flip from code/Lua. cached 4 frames.
    private static java.util.Set<String> triggers(Placed p, Level level) {
        if (p.trigAt >= 0 && KenderFrame.frameNo() - p.trigAt < 4) return p.trigSet;
        p.trigAt = KenderFrame.frameNo();
        var wanted = p.bind.triggers();
        if (wanted.isEmpty()) return p.trigSet;
        java.util.Set<String> act = null;
        for (String t : wanted) {
            boolean on = "powered".equals(t) ? level.hasNeighborSignal(p.pos)
                : stateTrigger(p.state, t) || KodelTriggerBox.has(p.pos, t);
            if (on) { if (act == null) act = new java.util.HashSet<>(4); act.add(t); }
        }
        p.trigSet = act == null ? java.util.Set.of() : act;
        if (p.trigSet.isEmpty()) { p.trigKey = ""; return p.trigSet; }
        StringBuilder sb = new StringBuilder();
        for (String t : wanted) if (p.trigSet.contains(t)) sb.append(t).append('|'); // stable order
        p.trigKey = sb.toString();
        return p.trigSet;
    }

    // a boolean blockstate property matching the trigger's name, true = on
    static boolean stateTrigger(BlockState state, String name) {
        if (state == null) return false;
        var prop = state.getBlock().getStateDefinition().getProperty(name);
        return prop instanceof net.minecraft.world.level.block.state.properties.BooleanProperty bp
            && state.getValue(bp);
    }

    // state-only trigger scan for kontra blocks (no world pos → no redstone). code triggers keyed
    // by (kontraId, local) still count when the caller knows them
    private static java.util.Set<String> stateTriggers(KodelBlockBook.Binding b, BlockState state, long kontraId, BlockPos local) {
        return stateTriggers(b, state, trigger -> local != null && KodelTriggerBox.hasKontra(kontraId, local, trigger));
    }

    private static java.util.Set<String> stateTriggers(KodelBlockBook.Binding b, BlockState state,
            java.util.function.Predicate<String> manualTrigger) {
        if (b.triggers().isEmpty()) return java.util.Set.of();
        java.util.Set<String> act = null;
        for (String t : b.triggers()) {
            boolean on = stateTrigger(state, t)
                || manualTrigger.test(t);
            if (on) { if (act == null) act = new java.util.HashSet<>(4); act.add(t); }
        }
        return act == null ? java.util.Set.of() : act;
    }

    // the default looping clip rides the SHARED clock, so every block of a model is phase-synced ->
    // ONE bone walk per model per frame instead of one per block (that per-block walk was the anim lag).
    // trigger clips (powered) keep their own timeline so doors restart from frame 0.
    private static double clipTime(Placed p, String target, double timeSec) {
        if (!java.util.Objects.equals(p.curClip, target)) { p.curClip = target; p.clipStart = timeSec; }
        return java.util.Objects.equals(target, p.bind.animation()) ? timeSec : timeSec - p.clipStart;
    }

    // floating origin: instances are stored RELATIVE to this point near the camera, and the viewProj bakes
    // only the (origin - camPos) fraction. QUANTIZED to a 256 grid: numbers stay small enough for float
    // (offsets < ~768 -> sub-0.0001 precision) and a full instance re-upload happens once per 256 blocks
    // walked instead of EVERY block crossed (that per-block rebuild was the walk-around fps eater).






    // instance model matrix: block position (origin-relative) + the binding's base offset/scale/rotate —
    // same order as the CPU path's applyBaseTransform, so both paths agree on where the model sits
    private static void instMatrix(org.joml.Matrix4f m, Placed p, KodelBlockBook.Binding b) {
        m.translation((float) (p.pos.getX() + 0.5 - KenderFrame.renderOriginX()),
                      (float) (p.pos.getY() - KenderFrame.renderOriginY()),
                      (float) (p.pos.getZ() + 0.5 - KenderFrame.renderOriginZ()));
        applyFacing(m, b, p.state);
        applyBase(m, b);
    }

    private static void applyBase(org.joml.Matrix4f m, KodelBlockBook.Binding b) {
        float[] off = b.offset(); float sc = b.scale(); float[] rot = b.rotate();
        if (off[0] != 0 || off[1] != 0 || off[2] != 0) m.translate(off[0] / 16f, off[1] / 16f, off[2] / 16f);
        if (sc != 1f) m.scale(sc);
        if (rot[2] != 0) m.rotateZ((float) Math.toRadians(rot[2]));
        if (rot[1] != 0) m.rotateY((float) Math.toRadians(rot[1]));
        if (rot[0] != 0) m.rotateX((float) Math.toRadians(rot[0]));
    }

    // ── kontra feeder: geo blocks on MOVING kontraktions ride the same instanced pipeline ──────────
    // per frame: KenderRenderer begins a batch, each geo block appends ONE 19-float instance (kontra
    // transform x local offset), flush uploads per model. separate "|kontra" ids so the dirty-based
    // world-static path stays untouched; Rust marks them dynamic so the GPU cull never eats them.
    // render thread only — plain collections + reused temps are fine here.
    private static final Map<String, it.unimi.dsi.fastutil.floats.FloatArrayList> KONTRA_BATCH = new HashMap<>();
    private static final Map<String, Variant> KONTRA_VARIANT = new HashMap<>();
    private static final Map<String, Integer> KONTRA_MATERIAL = new HashMap<>();

    // render kind plus the pack's "surface" for shader mods with a material pass (GreenMarine)
    private static void setMaterial(long id, String model, int renderKind) {
        KenderBridge.geoSetMaterial(id, renderKind);
        float[] surface = KodelBlockBook.surface(model);
        if (surface != null) KenderBridge.geoSetSurface(id, surface[0], surface[1]);
    }
    private static final java.util.Set<String> KONTRA_TEX_OK = new java.util.HashSet<>();
    private static final java.util.Set<String> KONTRA_LIVE = new java.util.HashSet<>();
    private static final Map<String, KodelBlockBook.Binding> KONTRA_SKIN_BIND = new HashMap<>();
    private static final Map<String, it.unimi.dsi.fastutil.floats.FloatArrayList> KONTRA_SKIN_BATCH = new HashMap<>();
    private static final Map<String, it.unimi.dsi.fastutil.floats.FloatArrayList> KONTRA_SKIN_BONES = new HashMap<>();
    private static final java.util.Set<String> KONTRA_SKIN_LIVE = new java.util.HashSet<>();
    private static final java.util.Set<String> KONTRA_SKIN_OK = new java.util.HashSet<>();
    private static final org.joml.Matrix4f KONTRA_MAT = new org.joml.Matrix4f();
    private static final float[] KONTRA_TMP = new float[19];

    public static void kontraBegin() {
        for (var l : KONTRA_BATCH.values()) l.clear(); // keep the lists, drop the data — no per-frame alloc churn
        for (var l : KONTRA_SKIN_BATCH.values()) l.clear();
        for (var g : KONTRA_SKIN_GROUPS.values()) g.clear();
        for (var k : KONTRA_SKIN_KEYS.values()) k.clear();
        Minecraft mc = Minecraft.getInstance();
        kontraNow = mc.level == null ? 0.0 : clock(mc);
    }

    // one bone set per distinct pose of a skinned model on the moving grids this frame. a bone filter
    // rides it as zeroed matrices for the hidden bones, triggers and live values as their own pose
    private record SkinGroup(KodelBlockBook.Binding bind, String clip, double clipTime, java.util.Set<String> active,
                             BlockState state, float[] live, java.util.Set<String> visible) {}
    private static final Map<String, List<SkinGroup>> KONTRA_SKIN_GROUPS = new HashMap<>();
    private static final Map<String, Map<String, Integer>> KONTRA_SKIN_KEYS = new HashMap<>();
    private static double kontraNow;

    // bone base of this block's pose in the model's bone buffer, -1 = the model is not loaded
    private static int kontraSkinGroup(KodelBlockBook.Binding b, BlockState bs, long gridId, BlockPos local) {
        KodelBook.Entry entry = KodelBook.get(b.model());
        if (entry == null) return -1;
        int boneCount = KodelModelRender.boneCount(entry.model());
        double now = kontraNow;
        java.util.Set<String> active = local == null ? java.util.Set.of() : stateTriggers(b, bs, gridId, local);
        String clip = selectClip(b, active);
        double clipTime = local == null ? now : kontraClipTime(gridId, local, clip, b, now);
        float[] live = local == null ? null : liveValues(b, gridId, local, bs);
        java.util.Set<String> visible = visibleOf(b, bs);
        StringBuilder key = new StringBuilder(64).append(clip).append('|').append(Math.round(clipTime * 60.0))
            .append(stateKey(b, bs)).append('|').append(variant(b, bs).key());
        if (!active.isEmpty()) key.append('|').append(new java.util.TreeSet<>(active));
        if (live != null) for (float v : live) key.append('|').append(Float.isNaN(v) ? "-" : Integer.toString(Math.round(v * 256f)));
        var keys = KONTRA_SKIN_KEYS.computeIfAbsent(b.model(), k -> new HashMap<>());
        var groups = KONTRA_SKIN_GROUPS.computeIfAbsent(b.model(), k -> new ArrayList<>());
        Integer at = keys.get(key.toString());
        if (at == null) {
            at = groups.size();
            keys.put(key.toString(), at);
            groups.add(new SkinGroup(b, clip, clipTime, active, bs, live, visible));
        }
        return at * boneCount;
    }

    // the live numbers for each "by" op of this binding, NaN where the blockstate stays in charge
    private static float[] liveValues(KodelBlockBook.Binding b, long gridId, BlockPos local, BlockState state) {
        if (!KodelLiveValues.any() || b.anim().isEmpty()) return null;
        float[] out = null;
        int i = 0;
        for (KodelBlockBook.AnimOp op : b.anim()) {
            if (op.by() != null && !op.by().isEmpty()) {
                float v = KodelLiveValues.get(op.by(), gridId, local, state);
                if (!Float.isNaN(v)) {
                    if (out == null) { out = new float[b.anim().size()]; java.util.Arrays.fill(out, Float.NaN); }
                    out[i] = v;
                }
            }
            i++;
        }
        return out;
    }

    // live numbers for the pose being built on this thread, indexed like the binding's anim ops
    private static final ThreadLocal<float[]> LIVE = new ThreadLocal<>();

    // true = the GPU path owns this block (skip the CPU submit). false = let the CPU draw it
    // (not geo / animated / translucent / texture not on the Vulkan path yet).
    public static boolean kontraSubmit(Level level, BlockState bs, float kx, float ky, float kz,
                                       org.joml.Quaternionf rot, float ox, float oy, float oz, BlockPos worldBlockPos) {
        return kontraSubmit(level, KodelBlockBook.binding(bs.getBlock()), bs, kx, ky, kz, rot, ox, oy, oz,
            worldBlockPos, KenderFrame.packedLight(level, worldBlockPos));
    }

    // binding + light resolved by the caller — the render loop already needs both, and resolving
    // them again per block per frame was pure waste
    public static boolean kontraSubmit(Level level, KodelBlockBook.Binding b, BlockState bs, float kx, float ky, float kz,
                                       org.joml.Quaternionf rot, float ox, float oy, float oz,
                                       BlockPos worldBlockPos, int light) {
        return kontraSubmit(level, b, bs, kx, ky, kz, rot, ox, oy, oz, worldBlockPos, light, 0L, null);
    }

    // with the grid and local cell: per block poses (triggers, live values) can ride the GPU too
    public static boolean kontraSubmit(Level level, KodelBlockBook.Binding b, BlockState bs, float kx, float ky, float kz,
                                       org.joml.Quaternionf rot, float ox, float oy, float oz,
                                       BlockPos worldBlockPos, int light, long gridId, BlockPos local) {
        if (b == null || !b.onKontra() || !KenderFrame.vulkanActive()) return false;
        if (b.renderKind() == 3) return false;
        boolean animated = !b.anim().isEmpty() || b.animation() != null || !b.clips().isEmpty();
        // the skinned feeder holds ONE whole mesh per model, so a state skin cannot ride it. a bone
        // filter rides it as zeroed bones, triggers need the local cell to pick each block's pose.
        // static blocks get a mesh per variant (bearing base and rotor, lit lamp, engine level)
        if (animated && (!b.textureWhen().isEmpty() || (!b.triggers().isEmpty() && local == null))) return false;

        String model;
        int boneBase = 0;
        if (animated) {
            model = b.model();
            boneBase = kontraSkinGroup(b, bs, gridId, local);
            if (boneBase < 0) return false;
        } else {
            Variant v = variant(b, bs);
            model = v.key();
            KONTRA_VARIANT.putIfAbsent(model, v);
        }
        KONTRA_MATERIAL.putIfAbsent(model, b.renderKind());
        var l = (animated ? KONTRA_SKIN_BATCH : KONTRA_BATCH)
            .computeIfAbsent(model, k -> new it.unimi.dsi.fastutil.floats.FloatArrayList());
        if (animated) KONTRA_SKIN_BIND.putIfAbsent(model, b);
        // world = kontra origin (origin-relative) x rotation x block local. the CPU chain is
        // T(local-0.5) then T(0.5,0,0.5) inside submitGeoOnKontra -> combined T(ox, oy-0.5, oz)
        org.joml.Matrix4f m = KONTRA_MAT;
        m.translation((float) (kx - KenderFrame.renderOriginX()), (float) (ky - KenderFrame.renderOriginY()), (float) (kz - KenderFrame.renderOriginZ()))
         .rotate(rot)
         .translate(ox, oy - 0.5f, oz);
        applyFacing(m, b, bs);
        applyBase(m, b);
        float[] t = KONTRA_TMP;
        m.get(t, 0);
        t[16] = ((light >> 4)  & 0xF) / 15f;
        t[17] = ((light >> 20) & 0xF) / 15f;
        if (animated) {
            l.addElements(l.size(), t, 0, 18);
            l.add((float) boneBase); // this block's pose in the model's bone buffer
            l.add(KenderFrame.tintEnc(b.tint()));
            l.add(0.0f); // u offset: the skinned stride is 22 floats, a short record shifts every instance after it
            l.add(0.0f); // v offset
        } else {
            t[18] = KenderFrame.tintEnc(b.tint());
            l.addElements(l.size(), t, 0, 19);
        }
        // until the texture is on the Vulkan path the CPU keeps drawing (and thereby loads it);
        // the GPU draw skips texture-less models, so no double-draw either way
        return animated ? KONTRA_SKIN_OK.contains(model) : KONTRA_TEX_OK.contains(model);
    }

    public static boolean isGeoOnKontra(BlockState state) {
        KodelBlockBook.Binding bind = KodelBlockBook.binding(state.getBlock());
        return bind != null && bind.onKontra();
    }

    public static void kontraFlush() {
        for (Map.Entry<String, it.unimi.dsi.fastutil.floats.FloatArrayList> e : KONTRA_BATCH.entrySet()) {
            String model = e.getKey();
            var data = e.getValue();
            if (data.isEmpty()) continue;
            Variant variant = KONTRA_VARIANT.get(model); // `model` is the variant key here
            if (variant == null) continue;
            long id = MODEL_IDS.computeIfAbsent(model + "|kontra", k -> NEXT_MODEL_ID.getAndIncrement());
            if (UPLOADED.add(id)) {
                float[] mesh = staticMesh(variant.model(), variant.visible());
                if (mesh == null) { UPLOADED.remove(id); continue; }
                if (KenderBridge.geoUploadModel(id, mesh) != 0) {
                    UPLOADED.remove(id);
                    continue;
                }
                KenderBridge.geoSetDynamic(id); // moves every frame -> never GPU-culled
                setMaterial(id, variant.model(), KONTRA_MATERIAL.getOrDefault(model, 0));
            }
            if (!KONTRA_TEX_OK.contains(model)) {
                long texView = KenderVk.textureImageView(variant.texture());
                if (texView != 0L) {
                    KenderBridge.geoSetTexture(id, texView);
                    KONTRA_TEX_OK.add(model);
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[kodel-blocks] {} -> Vulkan (kontra feeder)", model);
                }
            }
            KenderBridge.geoSetInstances(id, data.elements(), data.size());
            KodelRayFeed.put(model + "|kontra", variant.model(), data.elements(), data.size(), 19);
            com.koper.koper_lib.kender.KontraLagSniffer.uploaded(data.size());
            KONTRA_LIVE.add(model);
        }
        flushKontraSkinned();
        // models fed last frame but empty now (kontra gone / left range) -> clear or the ghost keeps drawing
        KONTRA_LIVE.removeIf(m -> {
            var data = KONTRA_BATCH.get(m);
            if (data != null && !data.isEmpty()) return false;
            Long id = MODEL_IDS.get(m + "|kontra");
            if (id != null) KenderBridge.geoSetInstances(id, null);
            KodelRayFeed.clear(m + "|kontra");
            return true;
        });
    }

    private static void flushKontraSkinned() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        double now = kontraNow;
        for (var e : KONTRA_SKIN_BATCH.entrySet()) {
            String model = e.getKey();
            var data = e.getValue();
            if (data.isEmpty()) continue;
            KodelBlockBook.Binding bind = KONTRA_SKIN_BIND.get(model);
            KodelBook.Entry entry = KodelBook.get(model);
            if (bind == null || entry == null) { KONTRA_SKIN_OK.remove(model); continue; }

            long id = MODEL_IDS.computeIfAbsent(model + "|kontra|skin", k -> NEXT_MODEL_ID.getAndIncrement());
            if (!SKIN_UPLOADED.contains(id)) {
                float[] mesh = skinnedMesh(model);
                if (mesh == null || mesh.length == 0
                        || KenderBridge.geoUploadSkinned(id, mesh) != 0) {
                    KONTRA_SKIN_OK.remove(model);
                    continue;
                }
                SKIN_UPLOADED.add(id);
                KenderBridge.geoSetDynamic(id);
                setMaterial(id, model, bind.renderKind());
            }

            long texView = KenderVk.textureImageView(texture(bind));
            if (texView == 0L) { KONTRA_SKIN_OK.remove(model); continue; }
            KenderBridge.geoSetTexture(id, texView);

            var bones = KONTRA_SKIN_BONES.computeIfAbsent(model,
                k -> new it.unimi.dsi.fastutil.floats.FloatArrayList());
            bones.clear();
            List<SkinGroup> groups = KONTRA_SKIN_GROUPS.get(model);
            if (groups == null || groups.isEmpty()) { KONTRA_SKIN_OK.remove(model); continue; }
            var modelBones = entry.model().bones;
            for (SkinGroup g : groups) {
                LIVE.set(g.live());
                float[] matrices;
                try {
                    matrices = KodelModelRender.boneMatricesForKender(worldOf(entry,
                        buildPoseScratch(g.bind(), g.clip(), g.clipTime(), now, g.active(), g.state())), null);
                } finally { LIVE.remove(); }
                if (g.visible() != null) // a hidden bone's own cubes collapse to a point, its children keep theirs
                    for (int bi = 0; bi < modelBones.size(); bi++)
                        if (!g.visible().contains(modelBones.get(bi).name))
                            java.util.Arrays.fill(matrices, bi * 16, bi * 16 + 16, 0f);
                bones.addElements(bones.size(), matrices);
            }
            if (bones.isEmpty()
                    || KenderBridge.geoSetBones(id, bones.elements(), bones.size()) != 0
                    || KenderBridge.geoSetInstancesSkinned(id, data.elements(), data.size()) != 0) {
                KONTRA_SKIN_OK.remove(model);
                continue;
            }
            KodelRayFeed.put(model + "|kontra|skin", model, data.elements(), data.size(), 22);
            if (KONTRA_SKIN_OK.add(model))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[kodel-blocks] {} -> Vulkan (animated kontra feeder)", model);
            KONTRA_SKIN_LIVE.add(model);
        }
        KONTRA_SKIN_LIVE.removeIf(model -> {
            var data = KONTRA_SKIN_BATCH.get(model);
            if (data != null && !data.isEmpty()) return false;
            Long id = MODEL_IDS.get(model + "|kontra|skin");
            if (id != null) KenderBridge.geoSetInstancesSkinned(id, null);
            KodelRayFeed.clear(model + "|kontra|skin");
            return true;
        });
    }

    // upload models + set instances/textures for STATIC blocks. host-mapped writes only — safe anywhere.
    private static void prepInstances() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;

        // texture-retry heartbeat (every 30 frames, not every frame)
        if (!TEX_WAIT.isEmpty() && KenderFrame.frameNo() % 30 == 0) DIRTY.addAll(TEX_WAIT);

        // light watchdog: a torch placed/broken NEXT TO a koperblock never dirties its model, so the baked
        // per-instance light went stale. every block re-checks its light once per 32 frames (staggered);
        // an actual change re-feeds just that model. the walk itself is field reads — light queries are 1/32.
        int watchSize = STATIC_WATCH.size();
        int watchChecks = (watchSize + 31) >>> 5;
        for (int i = 0; i < watchChecks && watchSize > 0; i++) {
            if (staticWatchCursor >= watchSize) staticWatchCursor = 0;
            Placed p = STATIC_WATCH.get(staticWatchCursor++);
            if (!p.gpuEligible || !p.mst.texReady) continue;
            int l = KenderFrame.packedLight(mc.level, p.pos);
            if (l != p.lightCache) { p.lightCache = l; DIRTY.add(p.gpuKey); }
        }

        boolean all = ALL_DIRTY;
        java.util.Set<String> dirty = null;
        if (all) { ALL_DIRTY = false; DIRTY.clear(); }
        else {
            if (DIRTY.isEmpty()) return;
            dirty = new java.util.HashSet<>(DIRTY);
            DIRTY.removeAll(dirty);
        }

        Map<String, List<Placed>> byModel = new HashMap<>();
        if (all) {
            byModel.putAll(STATIC_BY_MODEL);
        } else {
            for (String model : dirty) {
                List<Placed> blocks = STATIC_BY_MODEL.get(model);
                if (blocks != null) byModel.put(model, blocks);
            }
        }
        byModel.entrySet().removeIf(e -> e.getValue().isEmpty() || e.getValue().get(0).mst.cpuOnly);
        // a dirty model with zero remaining blocks must clear its GPU instances or ghosts keep drawing.
        // on a full rebuild (reload/origin) also zero the skinned sets — prepAnimated re-feeds the live ones.
        for (String m : (all ? MODEL_IDS.keySet() : dirty)) {
            if (byModel.containsKey(m)) continue;
            Long id = MODEL_IDS.get(m);
            if (id == null) continue;
            if (m.endsWith("|skin")) { if (all) { KenderBridge.geoSetInstancesSkinned(id, null); KodelRayFeed.clear(m.substring(0, m.length() - 5) + "|world|skin"); } }
            else if (UPLOADED.contains(id)) { KenderBridge.geoSetInstances(id, null); KodelRayFeed.clear(m + "|world"); }
        }

        org.joml.Matrix4f im = new org.joml.Matrix4f();
        for (Map.Entry<String, List<Placed>> e : byModel.entrySet()) {
            String model = e.getKey();
            long id = MODEL_IDS.computeIfAbsent(model, k -> NEXT_MODEL_ID.getAndIncrement());
            List<Placed> blocks = e.getValue();
            Placed first = blocks.get(0);
            Variant variant = variant(first.bind, first.state); // `model` is the variant key here
            if (UPLOADED.add(id)) {
                float[] mesh = staticMesh(variant.model(), variant.visible());
                if (mesh != null) {
                    KenderBridge.geoUploadModel(id, mesh);
                    setMaterial(id, variant.model(), first.bind.renderKind());
                } else UPLOADED.remove(id);
            }
            // bind the variant's texture (may not be loaded yet -> heartbeat retries until it is)
            MState st = state(model);
            long texView = KenderVk.textureImageView(variant.texture());
            if (texView != 0L) {
                KenderBridge.geoSetTexture(id, texView);
                TEX_WAIT.remove(model);
                if (LOG_TEX.add(model))
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[kodel-blocks] {} -> Vulkan ({} instances, tex=0x{})",
                        model, blocks.size(), Long.toHexString(texView));
            } else {
                TEX_WAIT.add(model);
                st.texReady = false;
                if (LOG_NOTEX.add(model))
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[kodel-blocks] {} texture '{}' NOT loaded -> staying on MC", model, blocks.get(0).bind.texture());
            }
            float[] inst = new float[blocks.size() * 19];
            int o = 0;
            for (Placed p : blocks) {
                instMatrix(im, p, p.bind);
                im.get(inst, o);
                int light = KenderFrame.packedLight(mc.level, p.pos);
                p.lightCache = light; // watchdog compares against what's actually baked
                inst[o+16] = ((light >> 4)  & 0xF) / 15f;
                inst[o+17] = ((light >> 20) & 0xF) / 15f;
                inst[o+18] = p.tintEnc;
                o += 19;
            }
            KenderBridge.geoSetInstances(id, inst);
            KodelRayFeed.put(model + "|world", variant.model(), inst, inst.length, 19);
            if (texView != 0L) st.texReady = true; // flip AFTER instances exist so MC never drops a block early
        }
    }

    // GPU skinning feeder — runs every frame for animated blocks. per UNIQUE anim state: one bone-tree
    // walk -> bone matrices into the SSBO. per block: 20 floats. no mesh bake, no per-block submit.
    // the same-state sharing means 100 synced kapokas = 1 walk + 100 cheap instances.
    // floats per skinned instance, matching KenderBridge.geoSetInstancesSkinned and SKIN_INST_STRIDE in
    // geo.rs: mat4, block and sky light, bone base, tint, u and v offset
    private static final int SKIN_STRIDE = 22;

    private static void prepAnimated() {
        if (ANIM_BY_MODEL.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        double timeSec = clock(mc);
        var frustum = KenderFrame.frustum();
        var camPos = mc.gameRenderer.mainCamera().position();
        float renderDist = (mc.options.getEffectiveRenderDistance() + 2) * 16f;
        double cullSq = (double) renderDist * renderDist;
        org.joml.Matrix4f im = new org.joml.Matrix4f();

        for (Map.Entry<String, List<Placed>> e : ANIM_BY_MODEL.entrySet()) {
            String model = e.getKey();
            MState st = state(model);
            if (SKIN_FALLBACK.contains(model)) { st.gpuAnim = false; continue; }
            List<Placed> list = e.getValue();
            if (list.isEmpty()) {
                // last block of this model got removed — clear the GPU instances or the ghost keeps drawing
                Long gone = MODEL_IDS.get(model + "|skin");
                if (gone != null) KenderBridge.geoSetInstancesSkinned(gone, null);
                st.gpuAnim = false;
                continue;
            }

            long id = MODEL_IDS.computeIfAbsent(model + "|skin", k -> NEXT_MODEL_ID.getAndIncrement());
            if (!SKIN_UPLOADED.contains(id)) {
                float[] mesh = skinnedMesh(model);
                if (mesh == null || mesh.length == 0
                        || KenderBridge.geoUploadSkinned(id, mesh) != 0) {
                    SKIN_FALLBACK.add(model); st.gpuAnim = false;
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[kodel-blocks] {} skinned upload refused -> CPU anim", model);
                    continue;
                }
                SKIN_UPLOADED.add(id);
                setMaterial(id, model, list.get(0).bind.renderKind());
            }
            KodelBlockBook.Binding bind0 = list.get(0).bind;
            long texView = KenderVk.textureImageView(texture(bind0));
            if (texView == 0L) { st.gpuAnim = false; continue; } // MC keeps drawing — that's what loads the texture
            Long lastTex = LAST_TEX.get(id);
            if (lastTex == null || lastTex != texView) {
                KenderBridge.geoSetTexture(id, texView);
                LAST_TEX.put(id, texView);
            }

            KodelBook.Entry entry = KodelBook.get(model);
            if (entry == null) { SKIN_FALLBACK.add(model); st.gpuAnim = false; continue; }
            int boneCount = KodelModelRender.boneCount(entry.model());

            // pass 1: group blocks by anim state, fill instances. base = groupIdx * boneCount, so the
            // expensive bone walks can be skipped entirely when the state set matches last frame's upload
            Map<String, Integer> groupIdx = st.groupIdx;
            List<String> order = st.groupOrder;
            List<AnimArgs> groupArgs = st.groupArgs;
            groupIdx.clear(); order.clear(); groupArgs.clear();
            int needed = list.size() * SKIN_STRIDE;
            if (st.animInstances.length < needed)
                st.animInstances = new float[Math.max(needed, Math.max(64, st.animInstances.length * 2))];
            float[] inst = st.animInstances;
            int n = 0;
            for (Placed p : list) {
                if (!p.gpuEligible) continue;
                double ddx = p.pos.getX() + 0.5 - camPos.x, ddy = p.pos.getY() - camPos.y, ddz = p.pos.getZ() + 0.5 - camPos.z;
                if (ddx * ddx + ddy * ddy + ddz * ddz > cullSq) continue;
                if (frustum != null && !frustum.isVisible(p.cullBox)) continue; // CPU frustum for animated (counts are small)
                var act = triggers(p, mc.level);
                String target = selectClip(p.bind, act);
                double ct = clipTime(p, target, timeSec); // default clips share the clock -> whole model = ONE walk
                Fade fade = fadeOf(p.pos, target, ct, timeSec);
                long frame = Math.round(ct * 60.0);
                // + the state numbers, same as the cpu bake cache. without them every suspension on
                // screen shared the first one's compression. a fading block gets a group of its own
                // the variant too: two bindings of one file (lift foot and top) show different bones
                String key = target + '|' + frame + '|' + p.trigKey + stateKey(p.bind, p.state)
                        + '|' + variant(p.bind, p.state).key()
                        + (fade == null ? "" : "|fade@" + p.pos.asLong());
                Integer gi = groupIdx.get(key);
                if (gi == null) {
                    gi = order.size();
                    groupIdx.put(key, gi);
                    order.add(key);
                    groupArgs.add(new AnimArgs(p.bind, target, ct, act, p.state, fade));
                }
                // light: cached + staggered refresh, NOT a light-engine query per block per frame
                if (p.lightCache < 0 || ((KenderFrame.frameNo() + (p.pos.hashCode() & 15)) & 15) == 0)
                    p.lightCache = KenderFrame.packedLight(mc.level, p.pos);
                int o = n * SKIN_STRIDE;
                instMatrix(im, p, p.bind);
                im.get(inst, o);
                inst[o+16] = ((p.lightCache >> 4)  & 0xF) / 15f;
                inst[o+17] = ((p.lightCache >> 20) & 0xF) / 15f;
                inst[o+18] = gi * boneCount;
                inst[o+19] = p.tintEnc;
                inst[o+20] = 0f; // u offset
                inst[o+21] = 0f; // v offset
                n++;
            }
            if (n == 0) { KenderBridge.geoSetInstancesSkinned(id, null); KodelRayFeed.clear(model + "|world|skin"); st.gpuAnim = true; continue; }

            // pass 2: bone walks + SSBO upload — ONLY when the state set actually moved. a 60fps-bucketed
            // clip at 300fps = ~80% skips. procedural ops (spin/sway) use continuous time -> never skip.
            boolean procedural = !bind0.anim().isEmpty() || groupArgs.stream().anyMatch(a -> a.fade() != null);
            if (procedural || !order.equals(BONE_ORDER.get(model))) {
                var bones = st.bones;
                bones.clear();
                var modelBones = entry.model().bones;
                for (AnimArgs ga : groupArgs) {
                    float[] world = blended(entry, ga.bind, ga.target, ga.clipTime, timeSec, ga.active, ga.state(), ga.fade());
                    float[] matrices = KodelModelRender.boneMatricesForKender(world, null);
                    java.util.Set<String> visible = visibleOf(ga.bind, ga.state());
                    if (visible != null) // a hidden bone's own cubes collapse to a point, its children keep theirs
                        for (int bi = 0; bi < modelBones.size(); bi++)
                            if (!visible.contains(modelBones.get(bi).name))
                                java.util.Arrays.fill(matrices, bi * 16, bi * 16 + 16, 0f);
                    bones.addElements(bones.size(), matrices);
                }
                if (KenderBridge.geoSetBones(id, bones.elements(), bones.size()) != 0) {
                    SKIN_FALLBACK.add(model); st.gpuAnim = false;
                    BONE_ORDER.remove(model);
                    continue;
                }
                BONE_ORDER.put(model, List.copyOf(order));
            }
            KodelRayFeed.put(model + "|world|skin", model, inst, n * SKIN_STRIDE, SKIN_STRIDE);
            if (KenderBridge.geoSetInstancesSkinned(id, inst, n * SKIN_STRIDE) != 0) {
                SKIN_FALLBACK.add(model); st.gpuAnim = false;
                continue;
            }
            if (LOG_SKIN.add(model))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[kodel-blocks] {} -> GPU skinning ({} inst, {} anim states, {} bones)", model, n, order.size(), boneCount);
            st.gpuAnim = true;
        }
    }



    private static RenderType renderType(KodelBlockBook.Binding b) {
        return renderType(b, null);
    }

    private static RenderType renderType(KodelBlockBook.Binding b, BlockState state) {
        net.minecraft.resources.Identifier texture = textureAt(b, state);
        return switch (b.renderKind()) {
            case 1 -> RenderTypes.entityTranslucent(texture);
            case 2 -> RenderTypes.entitySolid(texture);
            case 3 -> RenderTypes.entityCutoutCull(texture);
            default -> RenderTypes.entityCutout(texture);
        };
    }

    /** The skin a binding draws with in this state: the first texture_when that holds, else its texture. */
    public static net.minecraft.resources.Identifier textureAt(KodelBlockBook.Binding b, BlockState state) {
        if (state != null)
            for (KodelBlockBook.Skin skin : b.textureWhen()) {
                if (!holds(state, skin.condition())) continue;
                net.minecraft.resources.Identifier id = KodelTextures.variant(b.model(), skin.name(), skin.texture());
                if (id != null) return id;
                break;
            }
        return texture(b);
    }

    // rotate_by: spin the model to the blockstate's facing (models are authored facing NORTH).
    // pivot = block center so wall/ceiling bearings sit right; yaw-only cases don't care about the lift
    private static void applyFacing(PoseStack ps, KodelBlockBook.Binding b, BlockState state) {
        // KoperStateOffset is already expressed in the final block-local axes. Apply it before the
        // authored-model facing transform, exactly like KodelPhysicsShapes does. Applying it after the
        // rotation rotates the mount offset a second time: UP looked fine by accident, while wall and
        // ceiling bearings rendered on the opposite side of their real hitbox.
        if (state.getBlock() instanceof com.koper.koper_lib.api.core.KoperStateOffset provider) {
            var offset = provider.koperStateOffset(state);
            ps.translate(offset.x, offset.y, offset.z);
        }
        org.joml.Quaternionf q = facingQuat(b, state);
        if (q != null) {
            ps.translate(0, 0.5f, 0);
            ps.rotate(q);
            ps.translate(0, -0.5f, 0);
        }
    }

    private static void applyFacing(org.joml.Matrix4f m, KodelBlockBook.Binding b, BlockState state) {
        if (state.getBlock() instanceof com.koper.koper_lib.api.core.KoperStateOffset provider) {
            var offset = provider.koperStateOffset(state);
            m.translate((float)offset.x, (float)offset.y, (float)offset.z);
        }
        org.joml.Quaternionf q = facingQuat(b, state);
        if (q != null) m.translate(0, 0.5f, 0).rotate(q).translate(0, -0.5f, 0);
    }

    private static org.joml.Quaternionf facingQuat(KodelBlockBook.Binding b, BlockState state) {
        return KodelBlockBook.facingQuat(b, state); // shared with the rotated-hitbox path — one source of truth
    }

    // data-driven base correction: scale + offset(px) + rotate(deg). lets you tune the model without touching the .geo
    private static void applyBaseTransform(PoseStack ps, KodelBlockBook.Binding b) {
        float[] off = b.offset(), rot = b.rotate();
        if (off[0] != 0 || off[1] != 0 || off[2] != 0) ps.translate(off[0] / 16f, off[1] / 16f, off[2] / 16f);
        float sc = b.scale();
        if (sc != 1f) ps.scale(sc, sc, sc);
        if (rot[2] != 0) ps.rotate(new org.joml.Quaternionf().rotationXYZ(0, 0, (float) Math.toRadians(rot[2])));
        if (rot[1] != 0) ps.rotate(new org.joml.Quaternionf().rotationXYZ(0, (float) Math.toRadians(rot[1]), 0));
        if (rot[0] != 0) ps.rotate(new org.joml.Quaternionf().rotationXYZ((float) Math.toRadians(rot[0]), 0, 0));
    }

    // builds the pose: bone name -> {rx,ry,rz, tx,ty,tz} (rot rad, trans blocks). null = static model
    // animation clip + procedural ops merged. a trigger gates an op / swaps the clip — "powered" reads
    // redstone, any other name reads a boolean blockstate property or a KodelTriggerBox code flip.
    // first ACTIVE trigger in the clips' JSON order wins; nothing active = the default animation
    // TODO more client-checkable triggers (day/night/weather) once the 26.2 time API is pinned down
    private static String selectClip(KodelBlockBook.Binding b, java.util.Set<String> active) {
        if (!active.isEmpty()) {
            for (var e : b.clips().entrySet())
                if (active.contains(e.getKey())) return e.getValue();
        }
        return b.animation();
    }

    /** A clip on its own timeline, plus the procedural ops (bone -> delta) on the shared clock. */
    private record Pose(String clip, double clipTime, Function<String, float[]> ops) {}

    // the ops map is a per-thread scratch: turn the pose into matrices or a mesh before the next block
    private static Pose buildPoseScratch(KodelBlockBook.Binding b, String clip, double clipTime,
                                         double t, java.util.Set<String> active, BlockState state) {
        if (b.anim().isEmpty() && clip == null) return null;
        Map<String, float[]> map = POSE_SCRATCH.get();
        zeroPose(map);
        fillPose(map, b, t, active, state);
        return new Pose(clip, clipTime, map.isEmpty() ? null : map::get);
    }

    private static float[] worldOf(KodelBook.Entry entry, Pose pose) {
        return pose == null ? entry.restPose() : KodelBlockPose.world(entry, pose.clip(), pose.clipTime(), pose.ops());
    }

    private static void appendBones(KodelBook.Entry entry, Pose pose, it.unimi.dsi.fastutil.floats.FloatArrayList out) {
        float[] matrices = KodelModelRender.boneMatricesForKender(worldOf(entry, pose), null);
        out.addElements(out.size(), matrices);
    }

    private static final Map<String, float[]> STATIC_MESH = new ConcurrentHashMap<>();
    private static final Map<String, float[]> SKIN_MESH = new ConcurrentHashMap<>();

    // rest-pose mesh in model space, stride 8, baked once per model (and bone selection)
    private static float[] staticMesh(String model, java.util.Set<String> visible) {
        String key = visible == null ? model : model + '|' + new java.util.TreeSet<>(visible);
        float[] cached = STATIC_MESH.get(key);
        if (cached != null) return cached;
        KodelBook.Entry entry = KodelBook.get(model);
        if (entry == null) return null;
        float[] mesh = KodelModelRender.bake(entry.model(), entry.restPose(), null, visible);
        STATIC_MESH.put(key, mesh);
        return mesh;
    }

    static float[] restMesh(String model) { return staticMesh(model, null); }

    // stride 9 with a bone id per vertex, for GPU skinning
    private static float[] skinnedMesh(String model) {
        float[] cached = SKIN_MESH.get(model);
        if (cached != null) return cached;
        KodelBook.Entry entry = KodelBook.get(model);
        if (entry == null) return null;
        float[] mesh = KodelModelRender.bakeSkinned(entry.model());
        SKIN_MESH.put(model, mesh);
        return mesh;
    }

    private static net.minecraft.resources.Identifier texture(KodelBlockBook.Binding b) {
        return KodelTextures.of(b.model(), b.texture());
    }

    // a model-space mesh (stride 8: x y z u v nx ny nz) drawn through the pose it was submitted with
    static void renderStatic(float[] mesh, PoseStack.Pose pose, com.mojang.blaze3d.vertex.VertexConsumer vc,
                                     int light, int overlay, int tint) {
        org.joml.Matrix4f m = pose.pose();
        org.joml.Vector3f p = new org.joml.Vector3f();
        org.joml.Vector3f n = new org.joml.Vector3f();
        for (int i = 0; i + KodelModelRender.STRIDE <= mesh.length; i += KodelModelRender.STRIDE) {
            m.transformPosition(mesh[i], mesh[i + 1], mesh[i + 2], p);
            pose.transformNormal(mesh[i + 5], mesh[i + 6], mesh[i + 7], n);
            vc.addVertex(p.x, p.y, p.z, tint, mesh[i + 3], mesh[i + 4], overlay, light, n.x, n.y, n.z);
        }
    }

    private static void zeroPose(Map<String, float[]> map) {
        for (float[] v : map.values()) {
            if (v == null) continue;
            java.util.Arrays.fill(v, 0f); // scale slots too, or last frame's stretch sticks forever
        }
    }

    private static void fillPose(Map<String, float[]> map, KodelBlockBook.Binding b, double t,
                                 java.util.Set<String> active, BlockState state) {
        // procedural ops, additive on top of whatever the clip does to the bone
        float[] live = LIVE.get();
        int opAt = -1;
        for (KodelBlockBook.AnimOp op : b.anim()) {
            opAt++;
            float by = live != null && opAt < live.length && !Float.isNaN(live[opAt]) ? live[opAt] : stateNumber(state, op.by());
            if (!op.when().isEmpty() && (op.when().startsWith("!")
                    ? active.contains(op.when().substring(1)) : !active.contains(op.when()))) continue;
            float[] v = map.computeIfAbsent(op.bone(), k -> new float[9]);
            if (v.length < 9) { // a clip got here first and sized it for rot+translation only
                v = java.util.Arrays.copyOf(v, 9);
                map.put(op.bone(), v);
            }
            float ph = (float) Math.toRadians(op.phase());
            switch (op.kind()) {
                case KodelBlockBook.SHIFT -> v[3 + op.axis()] += (op.amp() / 16f) * by;
                case KodelBlockBook.STRETCH -> v[6 + op.axis()] = 1f + op.amp() * by;
                // "by" makes the speed a blockstate number: a bearing plate turns as fast as its engine
                case KodelBlockBook.SPIN -> v[op.axis()] += (float) Math.toRadians((op.speed()
                        * (op.by() == null || op.by().isEmpty() ? 1f : by) * t) % 360.0);
                // with "by" the angle is per unit of a blockstate number: a helm's wheel turned as far as its steer
                case KodelBlockBook.HOLD -> v[op.axis()] += (float) Math.toRadians(op.amp())
                        * (op.by() == null || op.by().isEmpty() ? 1f : by);
                case KodelBlockBook.SWAY -> v[op.axis()] += (float) Math.toRadians(op.amp())
                        * (float) Math.sin(2 * Math.PI * op.speed() * t + ph);
                case KodelBlockBook.BOB  -> v[3 + op.axis()] += (op.amp() / 16f)
                        * (float) Math.sin(2 * Math.PI * op.speed() * t + ph);
            }
        }
    }

    /** The bones a binding shows for a state; null = every bone. Item icons ask with the default state. */
    public static java.util.Set<String> visibleAt(KodelBlockBook.Binding bind, BlockState state) {
        return visibleOf(bind, state);
    }

    private static java.util.Set<String> visibleOf(KodelBlockBook.Binding bind, BlockState state) {
        if (bind.bones().isEmpty()) return null;
        if (bind.boneWhen().isEmpty()) return bind.bones();
        java.util.Set<String> visible = new java.util.HashSet<>(bind.bones());
        for (var condition : bind.boneWhen().entrySet())
            if (!holds(state, condition.getValue())) visible.remove(condition.getKey());
        return visible;
    }

    // a bone_when condition: a boolean property's name, or a number property compared,
    // "level>=3", "level<=2", "level=4"
    static boolean holds(BlockState state, String condition) {
        condition = condition.trim();
        if (condition.startsWith("!")) return !holds(state, condition.substring(1));
        // "powered=true" / "powered=false" on a boolean property
        int eq = condition.indexOf('=');
        if (eq > 0 && condition.indexOf('<') < 0 && condition.indexOf('>') < 0) {
            String value = condition.substring(eq + 1).trim();
            if (value.equals("true") || value.equals("false"))
                return stateTrigger(state, condition.substring(0, eq).trim()) == value.equals("true");
        }
        for (String op : new String[] {">=", "<=", "="}) {
            int at = condition.indexOf(op);
            if (at <= 0) continue;
            String name = condition.substring(0, at).trim();
            int want;
            try { want = Integer.parseInt(condition.substring(at + op.length()).trim()); }
            catch (NumberFormatException bad) { return false; }
            int have = (int) stateNumber(state, name);
            return switch (op) { case ">=" -> have >= want; case "<=" -> have <= want; default -> have == want; };
        }
        return stateTrigger(state, condition);
    }

    // every state-driven number this binding poses with, so bake caches can tell two heights apart
    private static String stateKey(KodelBlockBook.Binding bind, BlockState state) {
        if (state == null) return "";
        StringBuilder out = null;
        for (KodelBlockBook.AnimOp op : bind.anim()) {
            if (op.by() == null || op.by().isEmpty()) continue;
            if (out == null) out = new StringBuilder();
            out.append('|').append(stateNumber(state, op.by()));
        }
        for (String property : new java.util.TreeSet<>(bind.boneWhen().values())) {
            if (out == null) out = new StringBuilder();
            out.append('|').append(property).append('=').append(holds(state, property));
        }
        return out == null ? "" : out.toString();
    }

    // the number behind "by": an int property as itself, a boolean as 0/1. missing = 0, so a block
    // that lost the property just renders its rest pose instead of exploding
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static float stateNumber(BlockState state, String property) {
        if (state == null || property == null || property.isEmpty()) return 0f;
        var prop = state.getBlock().getStateDefinition().getProperty(property);
        if (prop == null) return 0f;
        Object value = state.getValue((net.minecraft.world.level.block.state.properties.Property) prop);
        if (value instanceof Integer i) return i;
        if (value instanceof Boolean bool) return bool ? 1f : 0f;
        return 0f;
    }
}
