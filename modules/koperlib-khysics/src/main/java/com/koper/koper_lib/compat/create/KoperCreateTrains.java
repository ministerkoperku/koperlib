package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.coremod.KoperCore;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.KoperPhysicsEvents;
import com.koper.koper_lib.physics.scope.KhysScope;
import com.zurrtum.create.Create;
import com.zurrtum.create.content.trains.graph.DimensionPalette;
import com.zurrtum.create.content.trains.entity.Carriage;
import com.zurrtum.create.content.trains.entity.Train;
import com.zurrtum.create.content.trains.entity.TravellingPoint;
import com.zurrtum.create.content.trains.graph.TrackEdge;
import com.zurrtum.create.content.trains.graph.TrackGraph;
import com.zurrtum.create.content.trains.graph.TrackNode;
import com.zurrtum.create.content.trains.graph.TrackNodeLocation;
import com.zurrtum.create.content.trains.signal.TrackEdgePoint;
import com.zurrtum.create.content.trains.track.ITrackBlock;
import com.zurrtum.create.content.trains.track.TrackMaterial;
import com.zurrtum.create.content.trains.track.TrackPropagator;
import com.zurrtum.create.content.trains.track.TrackTargetingBehaviour;
import com.zurrtum.create.foundation.blockEntity.SmartBlockEntity;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps Create's track graphs in the same space as the rails. Create only learns about a rail when one
 * is placed or broken, and a body takes rails over without either: the graph stayed on the world cells
 * the rails left, and the station on the body kept pointing at track that was no longer there.
 */
public final class KoperCreateTrains {
    private static final Set<Long> SPAWNED = ConcurrentHashMap.newKeySet();
    private static final Set<Long> GONE = ConcurrentHashMap.newKeySet();
    private static final Map<Long, Integer> FRESH = new ConcurrentHashMap<>();

    private KoperCreateTrains() {}

    public static void init() {
        KoperPhysicsEvents.ON_SPAWN.add((id, entry) -> SPAWNED.add(id));
        KoperPhysicsEvents.ON_DESTROY.add(GONE::add);
        // a body cut in two: what is left has to give up the rails that went with the other half
        KoperPhysicsEvents.ON_SPLIT.add((parent, child, remap) -> { GONE.add(parent); SPAWNED.add(parent); });
        KoperPhysicsEvents.ON_RESTORE.add((saved, fresh) -> {
            if (saved == fresh) return;
            KoperCore.LOGGER.error("[KoperCreateTrains] body {} came back as {}: its saved track graph is lost, trains on it detach", saved, fresh);
            GONE.add(saved);
        });
        KoperPhys.RELOCATION_FIXERS.add(KoperCreateTrains::carryEdgePoint);
        ServerTickEvents.END_SERVER_TICK.register(KoperCreateTrains::flush);
        // body ids and ticks start over in the next world: a leftover id would cut the rails off a new body
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(stopped -> {
            SPAWNED.clear();
            GONE.clear();
            FRESH.clear();
            server = null;
        });
    }

    public static boolean inGrid(TrackNodeLocation location) {
        // node coordinates are in half blocks
        return location.getZ() / 2 <= KontraGrid.REGION_MAX_Z;
    }

    // ── crossing between the world and a body ───────────────────────────────────────

    private static final ThreadLocal<java.util.function.BooleanSupplier> COMMON_FRAME = new ThreadLocal<>();
    private static final double SEAM_REACH = 0.75, SEAM_BREAK = 1.25, SEAM_MAX_SPEED = 1.0;
    private static volatile MinecraftServer server;

    public static boolean crossing(Train train) {
        return train != null && crossing(train.carriages);
    }

    private static boolean crossing(List<Carriage> carriages) {
        boolean grid = false, world = false;
        for (Carriage carriage : carriages) {
            for (var bogey : carriage.bogeys) {
                if (bogey == null) continue;
                for (TravellingPoint point : List.of(bogey.leading(), bogey.trailing())) {
                    if (point.node1 == null || point.node2 == null) continue;
                    for (TrackNode node : List.of(point.node1, point.node2)) {
                        if (inGrid(node.getLocation())) grid = true;
                        else world = true;
                    }
                }
            }
        }
        return grid && world;
    }

    public static void inCommonFrame(Train train, Runnable action) {
        inCommonFrame(() -> crossing(train), action);
    }

    // a carriage read from a save has no train yet, its own points have to do
    public static void inCommonFrame(Carriage carriage, Runnable action) {
        inCommonFrame(() -> carriage.train != null ? crossing(carriage.train) : crossing(List.of(carriage)), action);
    }

    private static void inCommonFrame(java.util.function.BooleanSupplier crossing, Runnable action) {
        var previous = COMMON_FRAME.get();
        COMMON_FRAME.set(crossing);
        try {
            action.run();
        } finally {
            if (previous == null) COMMON_FRAME.remove();
            else COMMON_FRAME.set(previous);
        }
    }

    // asked per point because a train starts crossing in the middle of its own tick
    public static Vec3 toCommonFrame(Vec3 position) {
        var crossing = COMMON_FRAME.get();
        if (crossing == null || !KontraGrid.inGridRegion(BlockPos.containing(position)) || !crossing.getAsBoolean()) return position;
        MinecraftServer running = server;
        if (running != null && running.isSameThread()) {
            for (ServerLevel level : running.getAllLevels()) {
                KontraGrid grid = KoperPhys.gridAtLogical(level, BlockPos.containing(position));
                if (grid == null) continue;
                float[] world = KoperPhys.boundGridPointToWorld(grid, position.x, position.y, position.z);
                if (world != null) return new Vec3(world[0], world[1], world[2]);
            }
            return position;
        }
        if (net.fabricmc.loader.api.FabricLoader.getInstance().getEnvironmentType() == net.fabricmc.api.EnvType.CLIENT)
            return KoperCreateContraptionsClient.gridPointToWorld(position);
        return position;
    }

    // rail ends that meet up get an edge between them for as long as they stay together
    private static void seams(MinecraftServer running) {
        var manager = Create.RAILWAYS;
        for (TrackGraph graph : new ArrayList<>(manager.trackNetworks.values())) {
            for (TrackNodeLocation location : new ArrayList<>(graph.getNodes())) {
                if (!inGrid(location)) continue;
                ServerLevel level = running.getLevel(location.getDimension());
                TrackNode node = graph.locateNode(location);
                if (level == null || node == null) continue;
                KontraGrid grid = KoperPhys.gridAtLogical(level, BlockPos.containing(location.getLocation()));
                if (grid == null) continue;
                var connections = graph.getConnectionsFrom(node);
                TrackNode across = null, inner = null;
                for (TrackNode other : connections.keySet()) {
                    if (inGrid(other.getLocation())) inner = other;
                    else across = other;
                }
                if (inner == null) continue;
                Vec3 end = worldEnd(grid, location);
                if (end == null) continue;
                float[] velocity = KoperPhys.getKontraVelocity(grid.kontraId());
                double speed = velocity == null ? 0 : Math.sqrt(velocity[0] * velocity[0] + velocity[1] * velocity[1] + velocity[2] * velocity[2]);
                if (across != null) {
                    if (end.distanceTo(across.getLocation().getLocation()) > SEAM_BREAK) breakSeam(running, level, grid, graph, node, across);
                    continue;
                }
                if (connections.size() != 1 || speed > SEAM_MAX_SPEED || FRESH.containsKey(grid.kontraId())) continue;
                Vec3 outward = location.getLocation().subtract(inner.getLocation().getLocation()).normalize();
                float[] turned = KoperPhys.gridVectorToWorld(grid, outward.x, outward.y, outward.z);
                if (turned != null) findSeam(running, level, graph, node, end, new Vec3(turned[0], turned[1], turned[2]));
            }
        }
    }

    private static Vec3 worldEnd(KontraGrid grid, TrackNodeLocation location) {
        Vec3 at = location.getLocation();
        float[] world = KoperPhys.boundGridPointToWorld(grid, at.x, at.y, at.z);
        return world == null ? null : new Vec3(world[0], world[1], world[2]);
    }

    private static void findSeam(MinecraftServer running, ServerLevel level, TrackGraph graph, TrackNode node, Vec3 end, Vec3 outward) {
        var manager = Create.RAILWAYS;
        double half = 0.5;
        for (double dx = -half; dx <= half; dx += half)
            for (double dy = -half; dy <= half; dy += half)
                for (double dz = -half; dz <= half; dz += half) {
                    var candidate = new TrackNodeLocation(end.add(dx, dy, dz)).in(level);
                    if (inGrid(candidate)) continue;
                    TrackGraph other = manager.getGraph(candidate);
                    TrackNode found = other == null ? null : other.locateNode(candidate);
                    if (found == null || found.getLocation().getLocation().distanceTo(end) > SEAM_REACH) continue;
                    var connections = other.getConnectionsFrom(found);
                    if (connections.size() != 1) continue;
                    TrackNode behind = connections.keySet().iterator().next();
                    Vec3 away = found.getLocation().getLocation().subtract(behind.getLocation().getLocation()).normalize();
                    if (away.dot(outward) > -0.95) continue;
                    joinSeam(running, graph, node, other, found, connections.get(behind).getTrackMaterial());
                    return;
                }
    }

    private static void joinSeam(MinecraftServer running, TrackGraph graph, TrackNode body, TrackGraph other, TrackNode world, TrackMaterial material) {
        var manager = Create.RAILWAYS;
        TrackGraph keep = other;
        if (graph != other) {
            graph.transferAll(other);
            manager.removeGraphAndGroup(running, graph);
            manager.sync.graphRemoved(graph);
        }
        for (var pair : List.of(new TrackNode[]{body, world}, new TrackNode[]{world, body})) {
            TrackEdge edge = new TrackEdge(pair[0], pair[1], null, material);
            if (keep.putConnection(pair[0], pair[1], edge)) manager.sync.edgeAdded(keep, pair[0], pair[1], edge);
        }
        keep.invalidateBounds();
        // the checksum is cached until something marks it dirty; a merge alone leaves clients failing the roll call
        keep.markDirty();
        manager.markTracksDirty();
        KoperCore.LOGGER.info("[KoperCreateTrains] rails joined between {} and {}", body.getLocation(), world.getLocation());
    }

    // the body moved away. rebuilt from the rail itself rather than patched: every client hears about it as
    // a removed node, and Create's own propagation puts the dead end back
    private static void breakSeam(MinecraftServer running, ServerLevel level, KontraGrid grid, TrackGraph graph, TrackNode body, TrackNode world) {
        var manager = Create.RAILWAYS;
        KoperCore.LOGGER.info("[KoperCreateTrains] rails parted between {} and {}", body.getLocation(), world.getLocation());
        Vec3 inward = Vec3.ZERO;
        for (TrackNode other : graph.getConnectionsFrom(body).keySet())
            if (inGrid(other.getLocation())) inward = other.getLocation().getLocation().subtract(body.getLocation().getLocation()).normalize();
        BlockPos rail = BlockPos.containing(body.getLocation().getLocation().add(inward.scale(0.5)));
        var state = grid.getBlockState(level, rail);
        graph.removeNode(level, body.getLocation());
        manager.sync.nodeRemoved(graph, body);
        manager.updateSplitGraph(level, graph);
        if (state.getBlock() instanceof ITrackBlock)
            KontraGridContext.call(grid, () -> TrackPropagator.onRailAdded(level, rail, state));
        graph.markDirty();
        manager.markTracksDirty();
    }

    // anchors worked out while the save was read had no bodies to map through yet
    private static void settleLoadedCrossings() {
        for (Train train : Create.RAILWAYS.trains.values())
            if (crossing(train)) inCommonFrame(train, () -> train.carriages.forEach(Carriage::updateContraptionAnchors));
    }

    private static void flush(MinecraftServer server) {
        if (KoperCreateTrains.server != server) {
            KoperCreateTrains.server = server;
            settleLoadedCrossings();
        }
        // a graph that only just appeared still has its first sync packets in the queue, and Create drops
        // those if the graph merges away before they go out. clients would then start the merge a node short
        FRESH.entrySet().removeIf(entry -> server.getTickCount() - entry.getValue() > 40);
        if (server.getTickCount() % 10 == 0) seams(server);
        if (!GONE.isEmpty()) {
            for (Long body : Set.copyOf(GONE)) {
                GONE.remove(body);
                dropRailsOf(server, body);
            }
        }
        if (!SPAWNED.isEmpty()) {
            for (Long body : Set.copyOf(SPAWNED)) {
                SPAWNED.remove(body);
                FRESH.put(body, server.getTickCount());
                adoptRails(server, body);
            }
        }
    }

    // the world half and the grid half in one go: nothing may see the same rail in both places
    private static void adoptRails(MinecraftServer server, long body) {
        KontraEntry entry = KoperPhys.all().get(body);
        if (entry == null) return;
        ServerLevel level = KoperPhys.levelFor(entry);
        if (level == null) return;
        var rails = new ArrayList<Map.Entry<BlockPos, BlockState>>();
        for (var cell : entry.blocks.entrySet())
            if (cell.getValue().getBlock() instanceof ITrackBlock) rails.add(cell);
        if (rails.isEmpty() || alreadyInGraph(body)) return;
        // real-world reads: the cell the rail left answers with the body's projected rail otherwise, and
        // Create's own clean-up then re-adds what it just removed
        var realWorld = KhysScope.REAL_WORLD_LOOKUP.enter();
        try {
            for (var rail : rails) {
                BlockPos origin = entry.originWorldPos(rail.getKey());
                if (origin != null && !(level.getBlockState(origin).getBlock() instanceof ITrackBlock))
                    TrackPropagator.onRailRemoved(level, origin, rail.getValue());
            }
        } finally {
            realWorld.close();
        }
        KontraGrid grid = entry.grid(body);
        KontraGridContext.call(grid, () -> {
            for (var rail : rails) TrackPropagator.onRailAdded(level, grid.toGrid(rail.getKey()), rail.getValue());
            return null;
        });
    }

    // a body loaded from a save still has its graph: touching it would detach every train riding it
    private static boolean alreadyInGraph(long body) {
        BlockPos anchor = KontraGrid.anchorOf(body);
        for (TrackGraph graph : Create.RAILWAYS.trackNetworks.values())
            for (TrackNodeLocation location : graph.getNodes())
                if (inSlot(location, anchor)) return true;
        return false;
    }

    private static boolean inSlot(TrackNodeLocation location, BlockPos anchor) {
        // node coordinates are in half blocks
        return Math.abs(location.getX() / 2 - anchor.getX()) <= KontraGrid.MAX_LOCAL_EXTENT / 2
            && Math.abs(location.getZ() / 2 - anchor.getZ()) <= KontraGrid.MAX_LOCAL_EXTENT / 2;
    }

    // the blocks are already gone or back in the world, and with them anything that could tell which
    // rails these were. the grid address still says whose nodes they are
    private static void dropRailsOf(MinecraftServer server, long body) {
        BlockPos anchor = KontraGrid.anchorOf(body);
        var manager = Create.RAILWAYS;
        for (TrackGraph graph : new ArrayList<>(manager.trackNetworks.values())) {
            var mine = new ArrayList<TrackNodeLocation>();
            for (TrackNodeLocation location : graph.getNodes())
                if (inSlot(location, anchor)) mine.add(location);
            if (mine.isEmpty()) continue;
            for (TrackNodeLocation location : mine) {
                var node = graph.locateNode(location);
                ServerLevel level = server.getLevel(location.getDimension());
                graph.removeNode(level, location);
                manager.sync.nodeRemoved(graph, node);
            }
            if (graph.isEmpty()) {
                manager.removeGraphAndGroup(server, graph);
                manager.sync.graphRemoved(graph);
            } else {
                KoperCore.LOGGER.error("[KoperCreateTrains] track graph {} still has {} nodes after body {} left; a rail network crossed bodies",
                    graph.id, graph.getNodes().size(), body);
            }
        }
        manager.markTracksDirty();
    }

    // a moved station keeps its name, and a moved signal its settings, the way Create carries them
    // over when the track under one changes: as migration data read when the point is next created
    private static void carryEdgePoint(BlockEntity oldBe, CompoundTag tag) {
        if (!(oldBe instanceof SmartBlockEntity smart) || oldBe.getLevel() == null) return;
        TrackTargetingBehaviour<?> behaviour = smart.getBehaviour(TrackTargetingBehaviour.TYPE);
        TrackEdgePoint point = behaviour == null ? null : behaviour.getEdgePoint();
        if (point == null) return;
        try (var logging = new ProblemReporter.ScopedCollector(() -> "KoperCreateTrains", KoperCore.LOGGER)) {
            TagValueOutput view = TagValueOutput.createWithContext(logging, oldBe.getLevel().registryAccess());
            DimensionPalette dimensions = new DimensionPalette();
            point.write(view, dimensions);
            view.store("DimensionPalette", DimensionPalette.CODEC, dimensions);
            tag.put("Migrate", view.buildResult());
        }
    }
}
