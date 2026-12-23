package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.coremod.KoperCore;
import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.network.KontraTrainCouplingsPayload.Link;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KhysicsConfig;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.KoperPhysicsEvents;
import com.koper.koper_lib.physics.body.KhysBody;
import com.zurrtum.create.AllBlocks;
import com.zurrtum.create.Create;
import com.zurrtum.create.content.contraptions.StructureTransform;
import com.zurrtum.create.content.trains.bogey.AbstractBogeyBlock;
import com.zurrtum.create.content.trains.entity.Carriage;
import com.zurrtum.create.content.trains.entity.CarriageBogey;
import com.zurrtum.create.content.trains.entity.CarriageContraption;
import com.zurrtum.create.content.trains.entity.CarriageContraptionEntity;
import com.zurrtum.create.content.trains.entity.Train;
import com.zurrtum.create.content.trains.station.StationBlockEntity;
import com.zurrtum.create.infrastructure.packet.s2c.RemoveTrainPacket;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A train whose carriages are real bodies. Create's Train keeps driving: graph, signals, schedules. The
 * carriage entity shrinks to the bogeys and controls, everything else lifts into a body that is steered
 * after the rail position every tick. Steering is velocity, so contacts stay real: a wall or another
 * train holds the body back, the gap to the rail grows, and past a limit the train comes off the track.
 * From then on the bodies are wrecks under full physics, while Create keeps the train derailed and off the
 * graph. A wrench puts a wreck back on a track nearby. A wreck that lost its running gear stops being a train.
 */
public final class KoperPhysicalTrains {
    private static final String STASH = "create_physical_train";
    // how far a body may be off its rail position before it counts as derailed, held for GRACE ticks.
    // one tick of snapshot lag at top speed is about a block, so anything tighter trips on straight track
    private static final double MAX_GAP = 2.0;
    private static final double MAX_ANGLE = Math.toRadians(30);
    private static final int GRACE = 4;
    // blocks two wagons come closer than their rails put them before they collide again
    private static final double CRASH_SQUEEZE = 0.3;
    private static final double GAIN = 10.0;
    // the track line handed to the engine: a point this often, this far past the wagon's blocks, and again
    // after this much movement
    private static final double BED_STEP = 0.5, BED_MARGIN = 3, BED_REFRESH = 1;
    // sideways acceleration on a curve in blocks/tick^2. about 11 blocks/s through a radius 5 corner
    private static final double MAX_CURVE_ACCEL = 0.06;
    // how far a wreck may be from the track it is put back on. further than this it has to be brought closer
    private static final double MAX_RERAIL_DISTANCE = 32;
    // ticks a body takes to fly to its place on the rail, through whatever is in the way
    private static final int FLIGHT_TICKS = 30;
    private static final int WRECK_CHECK_INTERVAL = 20;
    // a train that hits the dead end of its track faster than this, blocks/tick, runs off it instead of stopping
    // on the spot like Create's would. about 3 blocks/s: easing up to a buffer stays fine
    private static final double END_SPEED = 0.15;
    // a wreck lying still on track and in line with it goes back on by itself. still = slower than these for
    // SETTLE_TICKS, in line = within SETTLE_ANGLE of the rail, rolled less than SETTLE_TILT and nose up or down
    // less than SETTLE_PITCH. a try Create refuses
    // waits SETTLE_RETRY before the next one
    private static final int SETTLE_CHECK = 10, SETTLE_TICKS = 40, SETTLE_RETRY = 200;
    private static final double SETTLE_SPEED = 0.3, SETTLE_SPIN = 0.2;
    private static final double SETTLE_ANGLE = Math.toRadians(12), SETTLE_TILT = Math.toRadians(15), SETTLE_PITCH = Math.toRadians(35);

    private static final class Rider {
        final long body;
        final int carriage;
        final Vec3 anchor0;
        Vec3 center0;
        final double yaw0, pitch0;
        final BlockPos originLocal;
        Vec3 lastTarget;
        double lastYaw = Double.NaN;
        int over;
        // the running gear as blocks on the wreck, in the body's local cells. empty while on the rails
        List<BlockPos> gear = List.of();
        // the carriage's glue, in contraption coordinates. it is not needed on a body and comes back on disassembly
        List<net.minecraft.world.phys.AABB> glue = List.of();
        int flight;
        Vec3 flightFrom;
        Quaternionf flightFromRotation;
        double propulsion;
        // where its bogey stood when the engine got the track line last. null = it has none
        Vec3 bedAt;
        boolean bedRefused;
        // bodies of other wagons of this train it does not collide with right now
        final Set<Long> untouched = new HashSet<>();
        // the barrier cells standing in for its bogeys while on the rails. null = not placed yet
        List<BlockPos> hitbox;
        // ticks left to measure center0 again after the hitbox went in
        int recenter;

        Rider(long body, int carriage, Vec3 anchor0, Vec3 center0, double yaw0, double pitch0, BlockPos originLocal) {
            this.body = body;
            this.carriage = carriage;
            this.anchor0 = anchor0;
            this.center0 = center0;
            this.yaw0 = yaw0;
            this.pitch0 = pitch0;
            this.originLocal = originLocal;
        }
    }

    private static final Map<UUID, List<Rider>> TRAINS = new ConcurrentHashMap<>();
    private static final Map<UUID, List<Rider>> WRECKS = new ConcurrentHashMap<>();
    private static final Set<String> PHYSICAL_STATIONS = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, BlockPos> PENDING = new ConcurrentHashMap<>();
    // the train's speed last tick, to tell a dead end from a train easing to a stop
    private static final Map<UUID, Double> LAST_SPEED = new ConcurrentHashMap<>();
    // ticks a wreck has lain still on its track, and when it may try again after a refusal
    private static final Map<UUID, Integer> RESTING = new ConcurrentHashMap<>();
    private static final Map<UUID, Integer> SETTLE_AFTER = new ConcurrentHashMap<>();
    // wrecks that have been off their track since they came off it: lifted, pushed aside, rolled off the end.
    // one that never left lies where it crashed and stays a wreck until a wrench
    private static final Set<UUID> LEFT_TRACK = ConcurrentHashMap.newKeySet();

    private KoperPhysicalTrains() {}

    public static void init() {
        KoperTrainCouplings.init();
        ServerTickEvents.END_SERVER_TICK.register(KoperPhysicalTrains::tick);
        KoperPhysicsEvents.ON_RESTORE.add((saved, fresh) -> reattach(fresh));
        KoperPhysicsEvents.ON_GRID_USE.add((player, body, local, state) -> wrenched(player, body));
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            TRAINS.clear();
            WRECKS.clear();
            PENDING.clear();
            LAST_SPEED.clear();
            RESTING.clear();
            SETTLE_AFTER.clear();
            LEFT_TRACK.clear();
            PHYSICAL_STATIONS.clear();
            KoperTrainCouplings.clear();
        });
    }

    private static String key(ServerLevel level, BlockPos station) {
        return level.dimension().identifier() + "@" + station.asLong();
    }

    public static void setStationPhysical(ServerPlayer player, BlockPos station, boolean physical) {
        // the client sends this from the station's assembly screen: a real station within reach, nothing else.
        // unchecked, any client could flip every station on the server and grow this set without end
        if (player == null || station == null || !player.level().isLoaded(station)
                || !player.isWithinBlockInteractionRange(station, 4.0)
                || !(player.level().getBlockEntity(station) instanceof StationBlockEntity)) return;
        String key = key(player.level(), station);
        if (physical) PHYSICAL_STATIONS.add(key);
        else PHYSICAL_STATIONS.remove(key);
    }

    public static boolean isPhysical(UUID train) {
        return TRAINS.containsKey(train);
    }

    public static boolean isWreck(UUID train) {
        return WRECKS.containsKey(train);
    }

    /** Takes the rail-parallel part of a world-space propulsion impulse and returns the rest. Server thread only. */
    public static Vec3 routePropulsion(long body, Vec3 impulse) {
        if (!Double.isFinite(impulse.lengthSqr()) || impulse.lengthSqr() == 0) return impulse;
        UUID id = trainId(body);
        List<Rider> riders = id == null ? null : TRAINS.get(id);
        Train train = riders == null ? null : Create.RAILWAYS.trains.get(id);
        if (!canUsePropulsion(train, riders)) return impulse;
        for (Rider rider : riders) {
            if (rider.body != body || rider.flight > 0) continue;
            var entry = KoperPhys.all().get(body);
            var level = entry == null ? null : KoperPhys.levelFor(entry);
            RailPose pose = level == null ? null : railPose(train, rider, level);
            if (pose == null) return impulse;
            double along = impulse.dot(pose.forward());
            rider.propulsion += along;
            return impulse.subtract(pose.forward().scale(along));
        }
        return impulse;
    }

    /** The carriage bodies of a physical train or a wreck, for tests and tools. */
    public static List<Long> bodiesOf(UUID train) {
        List<Rider> riders = TRAINS.get(train);
        if (riders == null) riders = WRECKS.get(train);
        return riders == null ? List.of() : riders.stream()
            .sorted(Comparator.comparingInt(rider -> rider.carriage)).map(rider -> rider.body).toList();
    }

    // how far each carriage body is off its rail pose, {blocks, degrees} per carriage, for tests and tools
    public static List<double[]> railErrors(UUID train) {
        Train logic = Create.RAILWAYS.trains.get(train);
        List<Rider> riders = TRAINS.get(train);
        if (logic == null || riders == null) return List.of();
        var out = new ArrayList<double[]>();
        for (Rider rider : riders) {
            KontraEntry entry = KoperPhys.all().get(rider.body);
            ServerLevel level = entry == null ? null : KoperPhys.levelFor(entry);
            RailPose pose = level == null ? null : railPose(logic, rider, level);
            float[] p = KoperPhys.getCachedPos(rider.body), r = KoperPhys.getCachedRot(rider.body);
            if (pose == null || p == null || r == null) continue;
            double dot = Math.abs(pose.rotation().dot(new Quaternionf(r[0], r[1], r[2], r[3])));
            out.add(new double[]{pose.target().subtract(p[0], p[1], p[2]).length(), Math.toDegrees(2 * Math.acos(Math.min(1, dot)))});
        }
        return out;
    }

    public static void sendCouplings(ServerPlayer player) {
        KoperTrainCouplings.send(player);
    }

    /** Other carriages in the same lift cargo, in carriage order. */
    public static List<Long> connectedCarriages(long body) {
        UUID id = trainId(body);
        return id == null ? List.of() : bodiesOf(id);
    }

    private static UUID trainId(long body) {
        KontraEntry entry = KoperPhys.all().get(body);
        if (entry == null || !(entry.stash.get(STASH) instanceof CompoundTag tag)) return null;
        return tag.read("Train", net.minecraft.core.UUIDUtil.CODEC).orElse(null);
    }

    /** Put running gear into the grid before the lift captures a live carriage. */
    public static boolean prepareLiftPickup(MinecraftServer server, long body) {
        UUID id = trainId(body);
        if (id == null) return true;
        Train train = Create.RAILWAYS.trains.get(id);
        List<Rider> active = TRAINS.get(id);
        if (active == null) return WRECKS.containsKey(id);
        if (train == null || train.carriages.size() != active.size()
                || train.carriages.stream().anyMatch(carriage -> carriage.anyAvailableEntity() == null)) return false;
        derail(server, train, active, "picked up by a lift", false);
        return WRECKS.get(id).stream().allMatch(rider -> !rider.gear.isEmpty() && gearIntact(rider));
    }

    /** Save the current train identity by snapshot index, whether the train is in hand or on a lift. */
    public static CompoundTag liftData(List<Long> bodies) {
        var data = new CompoundTag();
        var parts = new ListTag();
        for (int i = 0; i < bodies.size(); i++) {
            KontraEntry entry = KoperPhys.all().get(bodies.get(i));
            if (entry == null || !(entry.stash.get(STASH) instanceof CompoundTag tag)
                    || !tag.getBooleanOr("Wreck", false)) continue;
            var part = new CompoundTag();
            part.putInt("Body", i);
            part.put("Rider", tag.copy());
            parts.add(part);
        }
        if (!parts.isEmpty()) data.put("Cars", parts);
        return data;
    }

    /** The lift has committed its carried snapshot. Keep the detached train alive in Create's save. */
    public static void suspendForLift(List<Long> bodies) {
        var ids = new HashSet<UUID>();
        for (long body : bodies) {
            UUID id = trainId(body);
            if (id != null) ids.add(id);
        }
        for (UUID id : ids) {
            Train train = Create.RAILWAYS.trains.get(id);
            List<Rider> riders = WRECKS.get(id);
            if (train == null || riders == null || riders.stream().anyMatch(rider -> !bodies.contains(rider.body))) continue;
            ((KoperCreateTrainLiftState) train).koperlib$heldByLift(true);
            Create.RAILWAYS.markTracksDirty();
            WRECKS.remove(id);
            KoperTrainCouplings.remove(id);
        }
    }

    /** Rebind only the actual train held by a lift. Schematic copies remain ordinary bodies. */
    public static void resumeFromLift(ServerLevel level, CompoundTag data, long[] bodies) {
        var byTrain = new HashMap<UUID, Map<Integer, CompoundTag>>();
        for (var value : data.getListOrEmpty("Cars")) {
            if (!(value instanceof CompoundTag part) || !(part.get("Rider") instanceof CompoundTag tag)) continue;
            int slot = part.getIntOr("Body", -1);
            UUID id = tag.read("Train", net.minecraft.core.UUIDUtil.CODEC).orElse(null);
            if (slot < 0 || slot >= bodies.length || id == null || !tag.getBooleanOr("Wreck", false)) continue;
            byTrain.computeIfAbsent(id, ignored -> new HashMap<>()).put(slot, tag);
        }
        byTrain.forEach((id, slots) -> {
            Train train = Create.RAILWAYS.trains.get(id);
            if (train == null || !((KoperCreateTrainLiftState) train).koperlib$heldByLift()
                    || slots.size() != train.carriages.size()
                    || slots.values().stream().map(tag -> tag.getIntOr("Carriage", -1)).distinct().count() != slots.size()
                    || slots.values().stream().anyMatch(tag -> tag.getIntOr("Carriage", -1) < 0
                        || tag.getIntOr("Carriage", -1) >= slots.size())
                    || slots.keySet().stream().anyMatch(slot -> {
                        var entry = KoperPhys.all().get(bodies[slot]);
                        return entry == null || KoperPhys.levelFor(entry) != level;
                    })) return;
            slots.forEach((slot, tag) -> {
                KoperPhys.all().get(bodies[slot]).stash.put(STASH, tag.copy());
                reattach(bodies[slot]);
            });
            ((KoperCreateTrainLiftState) train).koperlib$heldByLift(false);
            Create.RAILWAYS.markTracksDirty();
            refreshCouplings(level.getServer(), train, WRECKS.get(id), true);
        });
    }

    /** A successful static placement consumes the detached train identity. */
    public static void placeStaticFromLift(MinecraftServer server, CompoundTag data) {
        for (var value : data.getListOrEmpty("Cars")) {
            if (!(value instanceof CompoundTag part) || !(part.get("Rider") instanceof CompoundTag tag)) continue;
            UUID id = tag.read("Train", net.minecraft.core.UUIDUtil.CODEC).orElse(null);
            Train train = id == null ? null : Create.RAILWAYS.trains.get(id);
            if (train != null && ((KoperCreateTrainLiftState) train).koperlib$heldByLift())
                abandon(server, train, List.of(), "placed as world blocks");
        }
    }

    /** The saved carriage can still name its old body after the lift respawned the wagon. */
    public static void bindCarriageEntity(CarriageContraptionEntity entity) {
        Carriage carriage = entity.getCarriage();
        Train train = carriage == null ? null : carriage.train;
        List<Rider> riders = train == null ? null : TRAINS.get(train.id);
        if (riders == null) return;
        int index = train.carriages.indexOf(carriage);
        for (Rider rider : riders) {
            if (rider.carriage != index) continue;
            KontraEntry entry = KoperPhys.all().get(rider.body);
            if (entry != null && KoperPhys.levelFor(entry) == entity.level())
                KoperCreateContraptions.bindRailBody(entity, rider.body, entry.grid(rider.body).toGrid(rider.originLocal));
            return;
        }
    }

    private static void refreshCouplings(MinecraftServer server, Train train, List<Rider> riders, boolean wreck) {
        if (riders == null || riders.size() < 2) return;
        if (KoperTrainCouplings.current(train.id, riders.size() - 1, wreck)) return;
        var ordered = riders.stream().sorted(Comparator.comparingInt(rider -> rider.carriage)).toList();
        var first = KoperPhys.all().get(ordered.getFirst().body);
        ServerLevel level = first == null ? null : KoperPhys.levelFor(first);
        if (level == null || level.getServer() != server) return;
        var links = new ArrayList<Link>();
        for (int i = 1; i < ordered.size(); i++) {
            Rider a = ordered.get(i - 1), b = ordered.get(i);
            if (a.carriage + 1 != b.carriage || KoperPhys.all().get(a.body) == null
                    || KoperPhys.all().get(b.body) == null) continue;
            var carA = train.carriages.get(a.carriage);
            var rear = carA.trailingBogey();
            var front = train.carriages.get(b.carriage).leadingBogey();
            Vec3 anchorA = connector(a, rear, carA.bogeySpacing, false);
            Vec3 anchorB = connector(b, front, 0, true);
            double spacing = train.carriageSpacing.get(a.carriage);
            double offsets = rear.type.getConnectorAnchorOffset(rear.isUpsideDown()).z
                + front.type.getConnectorAnchorOffset(front.isUpsideDown()).z;
            links.add(new Link(a.body, anchorA, b.body, anchorB, (float) Math.max(.5, spacing - offsets + .4)));
        }
        if (!links.isEmpty()) KoperTrainCouplings.replace(train.id, level, List.copyOf(links), wreck);
    }

    private static Vec3 connector(Rider rider, CarriageBogey bogey, int bogeySpacing, boolean leading) {
        Vec3 anchor = bogey.type.getConnectorAnchorOffset(bogey.isUpsideDown());
        double along = leading ? anchor.z : -bogeySpacing - anchor.z;
        // The body starts in the station's world axes, with rider.yaw0 pointing along its nose.
        return Vec3.atBottomCenterOf(rider.originLocal).add(
            Math.sin(rider.yaw0) * along, anchor.y, Math.cos(rider.yaw0) * along);
    }

    /** Runs right after a station put a train together. */
    public static void afterAssemble(StationBlockEntity station) {
        if (!(station.getLevel() instanceof ServerLevel level)) return;
        if (!PHYSICAL_STATIONS.remove(key(level, station.getBlockPos()))) return;
        var point = station.getStation();
        Train train = point == null ? null : point.getPresentTrain();
        if (train == null) return;
        PENDING.put(train.id, station.getBlockPos());
    }

    // Create only makes the carriage entity on the train's next tick, and it is the entity that holds the blocks
    private static void liftPending(MinecraftServer server) {
        for (var waiting : new ArrayList<>(PENDING.entrySet())) {
            Train train = Create.RAILWAYS.trains.get(waiting.getKey());
            if (train == null) { PENDING.remove(waiting.getKey()); continue; }
            if (train.carriages.stream().anyMatch(c -> c.anyAvailableEntity() == null)) continue;
            PENDING.remove(waiting.getKey());
            ServerLevel level = (ServerLevel) train.carriages.getFirst().anyAvailableEntity().level();
            warnOfTouching(level, train, waiting.getValue());
            var riders = new java.util.concurrent.CopyOnWriteArrayList<Rider>();
            for (int i = 0; i < train.carriages.size(); i++) {
                Rider rider = liftCarriage(level, train, i);
                if (rider != null) riders.add(rider);
            }
            if (riders.isEmpty()) {
                tell(level, waiting.getValue(), "A physical train needs blocks besides its bogeys and controls. This one stays a normal train.");
                continue;
            }
            TRAINS.put(train.id, riders);
            wagonContacts(riders, false);
            for (Rider rider : riders) write(train.id, rider, false);
            refreshCouplings(server, train, riders, false);
        }
    }

    // blocks side by side that Create put in two carriages look like one wagon and bend apart on every curve
    private static void warnOfTouching(ServerLevel level, Train train, BlockPos station) {
        Set<BlockPos> before = Set.of();
        for (int i = 0; i < train.carriages.size(); i++) {
            var cells = new HashSet<BlockPos>();
            if (train.carriages.get(i).anyAvailableEntity().getContraption() instanceof CarriageContraption contraption)
                for (var block : contraption.getBlocks().entrySet())
                    if (!(block.getValue().state().getBlock() instanceof AbstractBogeyBlock)) cells.add(contraption.anchor.offset(block.getKey()).immutable());
            for (BlockPos cell : cells) {
                boolean touches = false;
                for (var side : net.minecraft.core.Direction.values()) touches |= before.contains(cell.relative(side));
                if (!touches) continue;
                KoperCore.LOGGER.warn("[KoperPhysicalTrains] carriages {} and {} of train {} touch at {} but are two wagons", i, i + 1, train.id, cell);
                var player = level.getNearestPlayer(station.getX(), station.getY(), station.getZ(), 64, false);
                if (player instanceof ServerPlayer builder) builder.sendSystemMessage(Component.literal("Carriages " + i + " and " + (i + 1)
                    + " touch, but they are two wagons and will bend apart on curves. Glue the blocks of both together to make them one wagon.").withStyle(ChatFormatting.GOLD));
                break;
            }
            before = cells;
        }
    }

    private static void tell(ServerLevel level, BlockPos near, String message) {
        var player = level.getNearestPlayer(near.getX(), near.getY(), near.getZ(), 64, false);
        if (player != null) player.sendOverlayMessage(Component.literal(message).withStyle(ChatFormatting.GOLD));
    }

    // everything but the running gear goes back into the world for one call, and from there onto a body
    private static Rider liftCarriage(ServerLevel level, Train train, int index) {
        Carriage carriage = train.carriages.get(index);
        CarriageContraptionEntity entity = carriage.anyAvailableEntity();
        if (entity == null || !(entity.getContraption() instanceof CarriageContraption contraption)) {
            KoperCore.LOGGER.error("[KoperPhysicalTrains] train {} carriage {} has no entity at assembly, it stays a normal carriage", train.id, index);
            return null;
        }
        var blocks = contraption.getBlocks();
        var kept = new LinkedHashMap<BlockPos, StructureBlockInfo>();
        var lifted = new LinkedHashMap<BlockPos, StructureBlockInfo>();
        for (var block : blocks.entrySet()) {
            var state = block.getValue().state();
            boolean runningGear = state.getBlock() instanceof AbstractBogeyBlock || state.is(AllBlocks.TRAIN_CONTROLS)
                || contraption.conductorSeats.containsKey(block.getKey());
            (runningGear ? kept : lifted).put(block.getKey(), block.getValue());
        }
        if (lifted.isEmpty()) return null;

        var dimensional = carriage.getDimensional(level);
        Vec3 anchor = dimensional.positionAnchor;
        var config = KhysicsConfig.get();
        if (!config.enablePhysics || !KoperPhysBridge.isLoaded()) return null;
        if (config.maxKontraktionBlocks > 0 && lifted.size() > config.maxKontraktionBlocks) {
            tell(level, BlockPos.containing(anchor), "This carriage exceeds the Khysics block limit. It stays on Create.");
            return null;
        }
        // the carriage's own origin, in the space its track lives in: the world or a deck's grid
        BlockPos origin = BlockPos.containing(anchor.add(0, .5, 0));
        KontraGrid deck = KontraGrid.inGridRegion(origin) ? KoperPhys.gridAtLogical(level, origin) : null;
        if (KontraGrid.inGridRegion(origin) && deck == null) {
            KoperCore.LOGGER.error("[KoperPhysicalTrains] carriage {} of train {} stands on rails of a body that is gone", index, train.id);
            return null;
        }
        // Create disassembly writes to real cells. Stage away from occupied trackside cells and decks.
        BlockPos builtAt = deck == null && canStageAt(level, origin, lifted.keySet())
            ? origin : scratchOrigin(level, deck, origin, lifted.keySet());
        if (builtAt == null) {
            tell(level, BlockPos.containing(anchor), "No free staging space to build a physical carriage. This carriage stays on Create.");
            return null;
        }
        var transform = new StructureTransform(builtAt, 0, 0, 0);
        contraption.returnStorageForDisassembly(carriage.storage);
        var captured = new LinkedHashMap<>(blocks);
        blocks.clear();
        blocks.putAll(lifted);
        // addBlocksToWorld spawns an entity for every saved glue box. the blocks leave right away as a body,
        // so that glue would stay behind in the air and stick whatever is placed there next
        var superglue = ((com.koper.koper_lib.mixin.KontraCreateContraptionTrainAccess) contraption).koperlib$superglue();
        var glue = new ArrayList<>(superglue);
        superglue.clear();
        contraption.addBlocksToWorld(level, transform);
        contraption.disassembled = false;
        contraption.swapStorageAfterAssembly(entity);

        var cells = new ArrayList<BlockPos>();
        for (BlockPos local : lifted.keySet()) {
            BlockPos cell = transform.apply(local);
            if (!KoperPhys.realBlockState(level, cell).isAir()) cells.add(cell);
        }
        BlockPos source = deck == null ? contraption.anchor : builtAt;
        long body = cells.size() == lifted.size() ? KoperPhys.makeKontraktion(level, cells, source.subtract(builtAt)) : -1;
        blocks.clear();
        if (body <= 0) {
            for (BlockPos cell : cells) {
                level.removeBlockEntity(cell);
                level.setBlock(cell, Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_KNOWN_SHAPE);
            }
            blocks.putAll(captured);
            superglue.addAll(glue);
            KoperCore.LOGGER.error("[KoperPhysicalTrains] carriage {} of train {} could not convert to physics ({}), keeping the Create carriage", index, train.id, body);
            return null;
        }
        blocks.putAll(kept);
        contraption.getActors().removeIf(actor -> lifted.containsKey(actor.getLeft().pos()));
        contraption.getSeats().removeIf(lifted::containsKey);
        contraption.getInteractors().keySet().removeAll(lifted.keySet());
        KontraEntry entry = KoperPhys.all().get(body);
        KoperPhysBridge.setGravityScale(entry.worldHandle(), body, 0f);

        // bogeys and controls are drawn with the body from here on. side by side with their own interpolation
        // they slid against the wagon as soon as it moved, the body plays back later than an entity does
        BlockPos cell0 = cells.getFirst();
        BlockPos local0 = cell0.subtract(builtAt);
        BlockPos anchorLocal = entry.localForWorld(source.offset(local0)).subtract(local0);
        var access = (KoperCreateContraptionAccess) entity;
        access.koperlib$railRiderYaw(entity.yaw);
        access.koperlib$parentBody(body);
        access.koperlib$logicalAnchor(Vec3.atBottomCenterOf(entry.grid(body).toGrid(anchorLocal)));

        // the entity went out to clients with every block on it. the next one carries the running gear only
        ((com.koper.koper_lib.mixin.KontraCreateContraptionCarriageAccess) dimensional).koperlib$removeAndSave(entity, false);

        Vec3 forward = forward(dimensional.rotationAnchors.getFirst(), dimensional.rotationAnchors.getSecond());
        float[] p = KoperPhys.getCachedPos(body);
        Vec3 center = new Vec3(p[0], p[1], p[2]).subtract(Vec3.atBottomCenterOf(builtAt)).add(Vec3.atBottomCenterOf(origin).subtract(anchor));
        Rider rider = new Rider(body, index, anchor, center, yaw(forward), pitch(forward), anchorLocal);
        rider.glue = glue;
        if (deck != null) {
            float[] q = KoperPhys.getCachedRot(deck.kontraId());
            float[] at = KoperPhys.boundGridPointToWorld(deck, anchor.x, anchor.y, anchor.z);
            if (q != null && at != null) {
                Vector3f turned = new Quaternionf(q[0], q[1], q[2], q[3]).transform(new Vector3f((float) center.x, (float) center.y, (float) center.z));
                KoperPhys.setKontraktionTransform(body, at[0] + turned.x, at[1] + turned.y, at[2] + turned.z, q[0], q[1], q[2], q[3]);
            }
            // the first poses still say it is up where it was built
            rider.over = -40;
        } else if (!builtAt.equals(origin)) {
            Vec3 at = anchor.add(center);
            KoperPhys.setKontraktionTransform(body, (float) at.x, (float) at.y, (float) at.z, 0, 0, 0, 1);
            rider.over = -40;
        }
        return rider;
    }

    private static BlockPos scratchOrigin(ServerLevel level, KontraGrid deck, BlockPos origin, Set<BlockPos> locals) {
        BlockPos column = origin;
        if (deck != null) {
            float[] world = KoperPhys.boundGridPointToWorld(deck, origin.getX() + .5, origin.getY(), origin.getZ() + .5);
            if (world == null) return null;
            column = BlockPos.containing(world[0], world[1], world[2]);
        }
        int top = 0;
        for (BlockPos local : locals) top = Math.max(top, local.getY());
        BlockPos at = column.atY(level.getMaxY() - 2 - top);
        return canStageAt(level, at, locals) ? at : null;
    }

    private static boolean canStageAt(ServerLevel level, BlockPos at, Set<BlockPos> locals) {
        for (BlockPos local : locals) {
            BlockPos cell = at.offset(local);
            if (level.isOutsideBuildHeight(cell) || !level.hasChunkAt(cell) || !KoperPhys.realBlockState(level, cell).isAir()) return false;
        }
        return true;
    }

    private static Vec3 forward(Vec3 leading, Vec3 trailing) {
        Vec3 line = leading.subtract(trailing);
        return line.lengthSqr() < 1e-6 ? new Vec3(0, 0, 1) : line.normalize();
    }

    private static double yaw(Vec3 forward) { return Math.atan2(forward.x, forward.z); }
    private static double pitch(Vec3 forward) { return Math.asin(Math.clamp(forward.y, -1, 1)); }

    private static void tick(MinecraftServer server) {
        if (!PENDING.isEmpty()) liftPending(server);
        if (!WRECKS.isEmpty()) tickWrecks(server);
        if (TRAINS.isEmpty()) return;
        for (var train : new ArrayList<>(TRAINS.entrySet())) {
            Train logic = Create.RAILWAYS.trains.get(train.getKey());
            if (logic == null) {
                release(train.getKey(), train.getValue());
                continue;
            }
            refreshCouplings(server, logic, train.getValue(), false);
            String end = ranOffEnd(logic, LAST_SPEED.getOrDefault(train.getKey(), 0d));
            LAST_SPEED.put(train.getKey(), logic.speed);
            if (end != null) {
                // before steering: that would pull the bodies back to where Create stopped the train
                derail(server, logic, train.getValue(), end, false);
                continue;
            }
            String derail = logic.derailed ? "Create says derailed" : null;
            double thrust = 0;
            for (Rider rider : train.getValue()) {
                thrust += rider.propulsion;
                rider.propulsion = 0;
                if (rider.flight > 0) {
                    fly(logic, train.getKey(), rider);
                    continue;
                }
                String why = steer(logic, rider);
                if (why != null) derail = why;
            }
            if (derail != null) derail(server, logic, train.getValue(), derail, true);
            else crashContacts(train.getValue());
            if (derail == null && Math.abs(thrust) > 1e-6) applyRailPropulsion(logic, train.getValue(), thrust);
        }
        LAST_SPEED.keySet().retainAll(TRAINS.keySet());
    }

    // Create stops a train dead at the end of its track. a body cannot just stop, so a fast one runs off the end
    // and keeps its speed as a wreck. null = it did not
    private static String ranOffEnd(Train train, double before) {
        var config = KhysicsConfig.get();
        if (!config.trainDerailing || train.derailed) return null;
        double easy = Math.max(0.05, config.trainDerailSensitivity);
        if (Math.abs(before) < END_SPEED / easy || Math.abs(train.speed) > Math.abs(before) * 0.5) return null;
        boolean[] end = {false};
        train.forEachTravellingPoint(point -> end[0] |= point.blocked);
        return end[0] ? String.format(java.util.Locale.ROOT, "ran off the end of its track at %.1f blocks/s", Math.abs(before) * 20) : null;
    }

    private static boolean canUsePropulsion(Train train, List<Rider> riders) {
        return train != null && !train.derailed && train.graph != null && train.navigation.destination == null
            && train.speedBeforeStall == null && train.carriageWaitingForChunks == -1
            && riders.size() == train.carriages.size();
    }

    private static void applyRailPropulsion(Train train, List<Rider> riders, double impulse) {
        if (!canUsePropulsion(train, riders)) return;
        double mass = 0;
        for (Rider rider : riders) {
            var body = KhysBody.of(rider.body);
            if (body == null || rider.flight > 0) return;
            var state = body.state();
            if (state.parked()) return;
            mass += state.mass();
        }
        if (!(mass > 0) || !Double.isFinite(mass)) return;
        double limit = Math.max(train.maxSpeed(), Math.abs(train.speed));
        double speed = Math.clamp(train.speed + impulse / (mass * 20), -limit, limit);
        if (Math.abs(speed) > 1e-6) train.leaveStation();
        train.speed = speed;
        train.manualTick = true;
    }

    private record RailPose(Vec3 target, Quaternionf rotation, double yaw, Vec3 forward) {}

    // where the rail wants this carriage's body right now. null = it cannot say this tick
    private static RailPose railPose(Train train, Rider rider, ServerLevel level) {
        if (rider.carriage >= train.carriages.size()) return null;
        var dimensional = train.carriages.get(rider.carriage).getDimensionalIfPresent(level.dimension());
        if (dimensional == null || dimensional.positionAnchor == null
                || dimensional.rotationAnchors.either(a -> a == null)) return null;
        Vec3 leading = dimensional.rotationAnchors.getFirst(), trailing = dimensional.rotationAnchors.getSecond();
        Vec3 positionAnchor = dimensional.positionAnchor;
        Vec3 forward = forward(leading, trailing);
        double yaw = yaw(forward), pitch = pitch(forward);
        // yaw about Y, pitch about the carriage's own side axis. no shortest arc: a train that turned all
        // the way round has to arrive at 180 degrees, not at a flip
        Quaternionf rotation = new Quaternionf().rotationY((float) yaw).rotateX((float) -pitch)
            .rotateX((float) rider.pitch0).rotateY((float) -rider.yaw0);
        // on a deck all of that is in the deck's axes, and the deck carries it into the world
        if (KontraGrid.inGridRegion(BlockPos.containing(positionAnchor))) {
            KontraGrid deck = KoperPhys.gridAtLogical(level, BlockPos.containing(positionAnchor));
            if (deck == null) return null;
            positionAnchor = onDeck(deck, positionAnchor);
            float[] q = KoperPhys.getCachedRot(deck.kontraId());
            if (positionAnchor == null || q == null) return null;
            Quaternionf deckRotation = new Quaternionf(q[0], q[1], q[2], q[3]);
            rotation.premul(deckRotation);
            Vector3f direction = deckRotation.transform(new Vector3f((float) forward.x, (float) forward.y, (float) forward.z));
            forward = new Vec3(direction.x, direction.y, direction.z);
        }
        Vector3f center = rotation.transform(new Vector3f((float) rider.center0.x, (float) rider.center0.y, (float) rider.center0.z));
        return new RailPose(positionAnchor.add(center.x, center.y, center.z), rotation, yaw, forward);
    }

    // velocity towards where the rail says this carriage is. null = still on the rails
    private static String steer(Train train, Rider rider) {
        KontraEntry entry = KoperPhys.all().get(rider.body);
        if (entry == null) return "carriage body " + rider.body + " is gone";
        ServerLevel level = KoperPhys.levelFor(entry);
        if (level == null) return null;
        RailPose pose = railPose(train, rider, level);
        if (pose == null) return null;
        placeHitbox(train, rider, entry, level);
        if (rider.recenter > 0 && --rider.recenter >= 0) recenter(rider, entry);
        layBed(train, rider, entry, level);
        Vec3 target = pose.target();
        Quaternionf rotation = pose.rotation();
        double yaw = pose.yaw();

        float[] p = KoperPhys.getCachedPos(rider.body), r = KoperPhys.getCachedRot(rider.body);
        if (p == null || r == null) return null;
        Vec3 gap = target.subtract(p[0], p[1], p[2]);
        Quaternionf held = new Quaternionf(r[0], r[1], r[2], r[3]);
        Quaternionf error = new Quaternionf(rotation).mul(new Quaternionf(held).conjugate());
        if (error.w < 0) error.set(-error.x, -error.y, -error.z, -error.w);
        double angle = 2 * Math.acos(Math.min(1, error.w));
        double sin = Math.sqrt(Math.max(0, 1 - error.w * error.w));
        Vec3 feedForward = rider.lastTarget == null ? Vec3.ZERO : target.subtract(rider.lastTarget).scale(20);
        Vec3 velocity = feedForward.add(gap.scale(GAIN));
        KoperPhysBridge.setVelocity(entry.worldHandle(), rider.body, (float) velocity.x, (float) velocity.y, (float) velocity.z);
        if (sin > 1e-4) {
            double rate = angle * GAIN / sin;
            KoperPhysBridge.setAngularVelocity(entry.worldHandle(), rider.body,
                (float) (error.x * rate), (float) (error.y * rate), (float) (error.z * rate));
        } else {
            KoperPhysBridge.setAngularVelocity(entry.worldHandle(), rider.body, 0, 0, 0);
        }

        double curve = 0;
        if (!Double.isNaN(rider.lastYaw)) {
            double turn = Math.abs(Math.atan2(Math.sin(yaw - rider.lastYaw), Math.cos(yaw - rider.lastYaw)));
            curve = turn * Math.abs(train.speed);
        }
        rider.lastYaw = yaw;
        rider.lastTarget = target;
        var config = KhysicsConfig.get();
        if (!config.trainDerailing) {
            rider.over = 0;
            return null;
        }
        // sensitivity 2 comes off at half the curve speed, half the gap and half the angle
        double easy = Math.max(0.05, config.trainDerailSensitivity);
        if (curve > MAX_CURVE_ACCEL / easy) return String.format("took a curve too fast, %.3f b/t^2", curve);
        if (gap.length() > MAX_GAP / easy || angle > MAX_ANGLE / easy) {
            if (++rider.over >= GRACE)
                return String.format("pushed off its rail, %.2f blocks and %.0f degrees off", gap.length(), Math.toDegrees(angle));
        } else {
            rider.over = 0;
        }
        return null;
    }

    // the engine has to know the track under the wagon, or its floor runs into the bank of a ramp
    private static void layBed(Train train, Rider rider, KontraEntry entry, ServerLevel level) {
        Carriage carriage = train.carriages.get(rider.carriage);
        var dimensional = carriage.getDimensionalIfPresent(level.dimension());
        var leading = carriage.leadingBogey().leading();
        if (train.graph == null || dimensional == null || dimensional.positionAnchor == null || leading.edge == null) return;
        BlockPos at = BlockPos.containing(dimensional.positionAnchor);
        KontraGrid deck = KontraGrid.inGridRegion(at) ? KoperPhys.gridAtLogical(level, at) : null;
        // the deck moves the line about, so there it goes out every tick
        if (deck == null && rider.bedAt != null && rider.bedAt.closerThan(dimensional.positionAnchor, BED_REFRESH)) return;
        double reach = BED_MARGIN + BED_REFRESH;
        for (BlockPos cell : entry.blocks.keySet())
            reach = Math.max(reach, Math.sqrt(cell.distSqr(rider.originLocal)) + BED_MARGIN + BED_REFRESH);
        var line = new ArrayList<Vec3>();
        walk(train, leading, reach, line);
        java.util.Collections.reverse(line);
        if (!line.isEmpty()) line.removeLast();
        // a curve packs a longer rail under the same wagon
        walk(train, leading, -reach * 1.2 - carriage.bogeySpacing, line);
        var points = new float[line.size() * 3];
        int n = 0;
        for (Vec3 point : line) {
            boolean onDeck = KontraGrid.inGridRegion(BlockPos.containing(point));
            // past the end of a deck the track lies on something else
            if (onDeck != (deck != null)) continue;
            Vec3 world = deck == null ? point : onDeck(deck, point);
            if (world == null) continue;
            points[n++] = (float) world.x;
            points[n++] = (float) world.y;
            points[n++] = (float) world.z;
        }
        rider.bedAt = dimensional.positionAnchor;
        boolean hanging = carriage.leadingBogey().isUpsideDown();
        if (!KoperPhysBridge.setRailBed(entry.worldHandle(), rider.body, deck == null ? 0 : deck.kontraId(), hanging ? -1f : 1f,
                java.util.Arrays.copyOf(points, n)) && !rider.bedRefused) {
            rider.bedRefused = true;
            KoperCore.LOGGER.error("[KoperPhysicalTrains] wagon {} still collides with the bank of its own track: this physics backend knows no rail bed", rider.body);
        }
    }

    private static void walk(Train train, com.zurrtum.create.content.trains.entity.TravellingPoint from, double distance, List<Vec3> line) {
        var point = new com.zurrtum.create.content.trains.entity.TravellingPoint(from.node1, from.node2, from.edge, from.position, from.upsideDown);
        var level = point.node1.getLocation().getDimension();
        double step = distance < 0 ? -BED_STEP : BED_STEP;
        for (double gone = 0; gone <= Math.abs(distance); gone += BED_STEP) {
            double length = point.edge.getLength();
            line.add(point.edge.getPosition(train.graph, length == 0 ? 0 : point.position / length));
            point.travel(train.graph, step, point.steer(com.zurrtum.create.content.trains.entity.TravellingPoint.SteerDirection.NONE, new Vec3(0, 1, 0)),
                point.ignoreEdgePoints(), point.ignoreTurns(), portal -> true);
            if (point.blocked || !point.node1.getLocation().getDimension().equals(level)) return;
        }
    }

    private static void liftBed(Rider rider) {
        rider.bedAt = null;
        KontraEntry entry = KoperPhys.all().get(rider.body);
        if (entry != null) KoperPhysBridge.setRailBed(entry.worldHandle(), rider.body, 0, 1f, new float[0]);
    }

    private static Vec3 onDeck(KontraGrid deck, Vec3 point) {
        float[] world = KoperPhys.boundGridPointToWorld(deck, point.x, point.y, point.z);
        return world == null ? null : new Vec3(world[0], world[1], world[2]);
    }

    // the bodies keep whatever speed they had and the running gear shows on them as blocks. Create keeps the
    // train, derailed and off the graph, so a wrench can bring it back
    private static void derail(MinecraftServer server, Train train, List<Rider> riders, String why, boolean collision) {
        KoperCore.LOGGER.info("[KoperPhysicalTrains] train {} derailed: {}", train.id, why);
        TRAINS.remove(train.id);
        WRECKS.put(train.id, riders);
        // wrecks pile into each other like any bodies
        wagonContacts(riders, true);
        // a wreck is not at any station, whatever the train was doing when it hit something
        train.leaveStation();
        if (collision) train.crash();
        else train.navigation.cancelNavigation();
        train.derailed = true;
        train.graph = null;
        train.speed = 0;
        // its blocks left the track, so nothing there should keep a signal red for it
        train.occupiedSignalBlocks.clear();
        train.reservedSignalBlocks.clear();
        var byCarriage = new HashMap<Integer, Rider>();
        for (Rider rider : riders) byCarriage.put(rider.carriage, rider);
        for (int i = 0; i < train.carriages.size(); i++) {
            Carriage carriage = train.carriages.get(i);
            CarriageContraptionEntity entity = carriage.anyAvailableEntity();
            Rider rider = byCarriage.get(i);
            if (rider != null) {
                KontraEntry entry = KoperPhys.all().get(rider.body);
                if (entry != null) {
                    liftBed(rider);
                    KoperPhysBridge.setGravityScale(entry.worldHandle(), rider.body, 1f);
                    // how much of its speed the wreck keeps (trainDerailForce)
                    float keep = Math.max(0f, KhysicsConfig.get().trainDerailForce);
                    float[] v = KoperPhys.getKontraVelocity(rider.body);
                    if (v != null && keep != 1f)
                        KoperPhysBridge.setVelocity(entry.worldHandle(), rider.body, v[0] * 20 * keep, v[1] * 20 * keep, v[2] * 20 * keep);
                }
            }
            if (entity != null) {
                entity.ejectPassengers();
                var contraption = entity.getContraption();
                ((com.koper.koper_lib.mixin.KontraCreateContraptionCarriageAccess) carriage.getDimensional(entity.level())).koperlib$removeAndSave(entity, false);
                if (rider != null && contraption instanceof CarriageContraption carriageContraption) {
                    // the real bogeys go into the same cells as their barriers
                    rider.hitbox = null;
                    rider.gear = placeGear(rider, carriageContraption);
                }
            }
            if (rider != null) write(train.id, rider, true);
        }
        refreshCouplings(server, train, riders, true);
    }

    // the entity is saved with the real gear and comes back with it. these blocks are what the wreck looks like
    private static List<BlockPos> placeGear(Rider rider, CarriageContraption contraption) {
        KontraEntry entry = KoperPhys.all().get(rider.body);
        ServerLevel level = entry == null ? null : KoperPhys.levelFor(entry);
        if (level == null) return List.of();
        KontraGrid grid = entry.grid(rider.body);
        var cells = new ArrayList<BlockPos>();
        // a placement, not a stray write: the cell of the bogey is right over the rail it just left
        var placement = com.koper.koper_lib.physics.scope.KhysScope.GRID_PLACEMENT.enter();
        try {
            KontraGridContext.call(grid, () -> {
                for (var block : contraption.getBlocks().entrySet()) {
                    BlockPos local = rider.originLocal.offset(block.getKey());
                    level.setBlock(grid.toGrid(local), block.getValue().state(), net.minecraft.world.level.block.Block.UPDATE_ALL);
                    cells.add(local);
                }
                return null;
            });
        } finally {
            placement.close();
        }
        return cells;
    }

    private static void removeGear(Rider rider) {
        KontraEntry entry = KoperPhys.all().get(rider.body);
        ServerLevel level = entry == null ? null : KoperPhys.levelFor(entry);
        if (level == null) return;
        KontraGrid grid = entry.grid(rider.body);
        var placement = com.koper.koper_lib.physics.scope.KhysScope.GRID_PLACEMENT.enter();
        try {
            KontraGridContext.call(grid, () -> {
                for (BlockPos local : rider.gear)
                    level.setBlock(grid.toGrid(local), net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),
                        net.minecraft.world.level.block.Block.UPDATE_ALL);
                return null;
            });
        } finally {
            placement.close();
        }
        rider.gear = List.of();
    }

    // owner 2026-12-17: the bogeys ride on Create's entity and touched nothing, a block on the rails at wheel height
    // slid right through them. a barrier in each bogey cell of the body is their hitbox while on the rails
    private static void placeHitbox(Train train, Rider rider, KontraEntry entry, ServerLevel level) {
        if (rider.hitbox != null) return;
        CarriageContraptionEntity entity = train.carriages.get(rider.carriage).anyAvailableEntity();
        if (entity == null || !(entity.getContraption() instanceof CarriageContraption contraption)) return;
        var cells = new ArrayList<BlockPos>();
        for (var block : contraption.getBlocks().entrySet())
            if (block.getValue().state().getBlock() instanceof AbstractBogeyBlock) cells.add(rider.originLocal.offset(block.getKey()));
        KontraGrid grid = entry.grid(rider.body);
        var placed = new ArrayList<BlockPos>();
        boolean added = false;
        var placement = com.koper.koper_lib.physics.scope.KhysScope.GRID_PLACEMENT.enter();
        try {
            for (BlockPos cell : cells) {
                var there = entry.blocks.get(cell);
                // a barrier already there came back with the saved body
                if (there != null && there.is(Blocks.BARRIER)) placed.add(cell);
                if (there != null) continue;
                KontraGridContext.call(grid, () -> level.setBlock(grid.toGrid(cell), Blocks.BARRIER.defaultBlockState(), Block.UPDATE_ALL));
                if (entry.blocks.containsKey(cell)) {
                    placed.add(cell);
                    added = true;
                }
            }
        } finally {
            placement.close();
        }
        rider.hitbox = placed;
        // more blocks can move the body's origin against its cells, and the pose only says so a step later
        if (added) rider.recenter = 3;
    }

    private static void removeHitbox(Rider rider) {
        List<BlockPos> cells = rider.hitbox;
        rider.hitbox = null;
        KontraEntry entry = KoperPhys.all().get(rider.body);
        ServerLevel level = entry == null ? null : KoperPhys.levelFor(entry);
        if (cells == null || cells.isEmpty() || level == null) return;
        KontraGrid grid = entry.grid(rider.body);
        var placement = com.koper.koper_lib.physics.scope.KhysScope.GRID_PLACEMENT.enter();
        try {
            KontraGridContext.call(grid, () -> {
                for (BlockPos cell : cells) {
                    var there = entry.blocks.get(cell);
                    if (there != null && there.is(Blocks.BARRIER))
                        level.setBlock(grid.toGrid(cell), Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                }
                return null;
            });
        } finally {
            placement.close();
        }
    }

    private static boolean gearIntact(Rider rider) {
        KontraEntry entry = KoperPhys.all().get(rider.body);
        return entry != null && entry.blocks.keySet().containsAll(rider.gear);
    }

    private static void tickWrecks(MinecraftServer server) {
        for (var wreck : new ArrayList<>(WRECKS.entrySet())) {
            Train train = Create.RAILWAYS.trains.get(wreck.getKey());
            if (train == null) {
                WRECKS.remove(wreck.getKey());
                release(wreck.getKey(), wreck.getValue());
                continue;
            }
            // a save can bring the carriage entity back before its body restores
            for (Carriage carriage : train.carriages) {
                CarriageContraptionEntity entity = carriage.anyAvailableEntity();
                if (entity != null)
                    ((com.koper.koper_lib.mixin.KontraCreateContraptionCarriageAccess) carriage.getDimensional(entity.level())).koperlib$removeAndSave(entity, false);
            }
            if (server.getTickCount() % WRECK_CHECK_INTERVAL == 0 && !wreck.getValue().stream().allMatch(KoperPhysicalTrains::gearIntact)) {
                abandon(server, train, wreck.getValue(), "its running gear is destroyed");
                continue;
            }
            refreshCouplings(server, train, wreck.getValue(), true);
            KoperTrainCouplings.tick(train.id);
            if (server.getTickCount() % SETTLE_CHECK == 0) settle(server, train, wreck.getValue());
        }
        RESTING.keySet().retainAll(WRECKS.keySet());
        SETTLE_AFTER.keySet().retainAll(WRECKS.keySet());
        LEFT_TRACK.retainAll(WRECKS.keySet());
    }

    // owner 2026-12-17: a train dropped onto track goes on it without a wrench. every wagon has to lie still,
    // upright and in line with track under its running gear, after the wreck was off its track at some point;
    // then it is the wrench's relocation, by itself
    private static void settle(MinecraftServer server, Train train, List<Rider> riders) {
        if (!KhysicsConfig.get().trainAutoRerail) return;
        Integer after = SETTLE_AFTER.get(train.id);
        if (after != null && server.getTickCount() < after) return;
        ServerLevel level = null;
        BlockPos front = null;
        Vec3 facing = null;
        double frontmost = -Double.MAX_VALUE;
        for (Rider rider : riders) {
            KontraEntry entry = KoperPhys.all().get(rider.body);
            KhysBody handle = KhysBody.of(rider.body);
            var state = handle == null ? null : handle.state();
            ServerLevel at = entry == null ? null : KoperPhys.levelFor(entry);
            if (state != null && state.parked()) LEFT_TRACK.add(train.id);
            if (state == null || at == null || (level != null && at != level) || rider.gear.isEmpty() || state.parked()
                    || state.velocity().length() > SETTLE_SPEED || state.omega().length() > SETTLE_SPIN
                    // rolled onto its side it is no train. nose down is fine: a wagon on one bogey rests on its end
                    || Math.abs(state.directionToWorld(new org.joml.Vector3d(Math.cos(rider.yaw0), 0, -Math.sin(rider.yaw0))).y) > Math.sin(SETTLE_TILT)
                    || Math.abs(state.directionToWorld(new org.joml.Vector3d(Math.sin(rider.yaw0), 0, Math.cos(rider.yaw0))).y) > Math.sin(SETTLE_PITCH)) {
                RESTING.remove(train.id);
                return;
            }
            level = at;
            var forward = state.directionToWorld(new org.joml.Vector3d(Math.sin(rider.yaw0), 0, Math.cos(rider.yaw0)));
            Vec3 flat = new Vec3(forward.x, 0, forward.z);
            if (flat.lengthSqr() < 1e-6) { RESTING.remove(train.id); return; }
            flat = flat.normalize();
            boolean onTrack = false;
            for (BlockPos local : rider.gear) {
                float[] off = entry.blockOffsets.get(local);
                if (off == null) continue;
                var world = state.toWorld(new org.joml.Vector3d(off[0], off[1], off[2]));
                BlockPos track = trackUnder(level, world, flat);
                if (track == null) continue;
                onTrack = true;
                double along = new Vec3(world.x, world.y, world.z).dot(flat);
                if (rider.carriage == 0 && along > frontmost) {
                    frontmost = along;
                    front = track;
                    facing = flat;
                }
            }
            if (!onTrack) {
                LEFT_TRACK.add(train.id);
                RESTING.remove(train.id);
                return;
            }
        }
        if (front == null || !LEFT_TRACK.contains(train.id)) { RESTING.remove(train.id); return; }
        int still = RESTING.merge(train.id, SETTLE_CHECK, Integer::sum);
        if (still < SETTLE_TICKS) return;
        RESTING.remove(train.id);
        boolean put = com.zurrtum.create.content.trains.entity.TrainRelocator.relocate(train, level, front, null, false, facing, null);
        KoperCore.LOGGER.info("[KoperPhysicalTrains] wreck of train {} settled on track at {}: {}", train.id, front.toShortString(),
            put ? "back on the rails" : "Create refused it");
        if (!put) SETTLE_AFTER.put(train.id, server.getTickCount() + SETTLE_RETRY);
    }

    // a rail right under a piece of running gear and in line with the wagon, or null
    private static BlockPos trackUnder(ServerLevel level, org.joml.Vector3d gear, Vec3 flat) {
        for (int down = 0; down <= 2; down++) {
            BlockPos pos = BlockPos.containing(gear.x, gear.y - down, gear.z);
            var state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof com.zurrtum.create.content.trains.track.ITrackBlock track)) continue;
            for (Vec3 axis : track.getTrackAxes(level, pos, state)) {
                Vec3 along = new Vec3(axis.x, 0, axis.z);
                if (along.lengthSqr() > 1e-6 && Math.abs(along.normalize().dot(flat)) >= Math.cos(SETTLE_ANGLE)) return pos;
            }
        }
        return null;
    }

    // nothing left to put back on the rails. what remains stays as plain bodies
    private static void abandon(MinecraftServer server, Train train, List<Rider> riders, String why) {
        KoperCore.LOGGER.info("[KoperPhysicalTrains] wreck of train {} stops being a train: {}", train.id, why);
        WRECKS.remove(train.id);
        KoperTrainCouplings.remove(train.id);
        riders.forEach(KoperPhysicalTrains::free);
        // a station keeps the train it expects until told otherwise, and a new train there would count as not present
        for (var graph : Create.RAILWAYS.trackNetworks.values())
            for (var station : graph.getPoints(com.zurrtum.create.content.trains.graph.EdgePointType.STATION))
                station.cancelReservation(train);
        Create.RAILWAYS.removeTrain(train.id);
        server.getPlayerList().broadcastAll(new RemoveTrainPacket(train));
    }

    private static boolean wrenched(ServerPlayer player, long body) {
        if (!player.getMainHandItem().is(com.zurrtum.create.AllItems.WRENCH) || player.isShiftKeyDown()) return false;
        for (var wreck : WRECKS.entrySet()) {
            if (wreck.getValue().stream().noneMatch(rider -> rider.body == body)) continue;
            net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(player, new com.koper.koper_lib.network.KontraWreckWrenchPayload(wreck.getKey()));
            return true;
        }
        return false;
    }

    /** Create's relocation packet names a carriage entity, and a wreck has none. True = this was a wreck. */
    public static boolean relocateWreck(ServerPlayer player, com.zurrtum.create.infrastructure.packet.c2s.TrainRelocationPacket packet) {
        List<Rider> riders = WRECKS.get(packet.trainId());
        if (riders == null) return false;
        Train train = Create.RAILWAYS.trains.get(packet.trainId());
        if (train == null) return true;
        ServerLevel level = player.level();
        BlockPos pos = packet.pos();
        if (!player.position().closerThan(Vec3.atCenterOf(pos), MAX_RERAIL_DISTANCE * 2)) {
            KoperCore.LOGGER.warn("[KoperPhysicalTrains] {} is too far from {} to put a wreck on it", player.getName().getString(), pos);
            return true;
        }
        if (KontraGrid.inGridRegion(pos)) {
            refuse(player, "A wreck can only go back on track in the world.");
            return true;
        }
        boolean nearTrack = false;
        for (Rider rider : riders) {
            var entry = KoperPhys.all().get(rider.body);
            if (entry != null && KoperPhys.levelFor(entry) != level) {
                refuse(player, "The wreck is in another dimension.");
                return true;
            }
            float[] at = KoperPhys.getCachedPos(rider.body);
            if (at == null || !gearIntact(rider)) {
                refuse(player, "This wreck lost its running gear.");
                abandon(level.getServer(), train, riders, "its running gear is destroyed");
                return true;
            }
            float[] state = KoperPhysBridge.bodyState(entry.worldHandle(), rider.body);
            if (state != null && new com.koper.koper_lib.physics.body.KhysBodyState(rider.body, state).parked()) {
                refuse(player, "Release the train from the lift before rerailing it.");
                return true;
            }
            nearTrack |= new Vec3(at[0], at[1], at[2]).closerThan(Vec3.atCenterOf(pos), MAX_RERAIL_DISTANCE);
        }
        if (!nearTrack) {
            refuse(player, "This wreck is too far from that track, at most " + (int) MAX_RERAIL_DISTANCE + " blocks.");
            return true;
        }
        if (!com.zurrtum.create.content.trains.entity.TrainRelocator.relocate(train, level, pos, packet.hoveredBezier(),
                packet.direction(), packet.lookAngle(), null))
            refuse(player, "The wreck does not fit on that track.");
        else
            player.sendOverlayMessage(Component.translatable("create.train.relocate.success").withStyle(ChatFormatting.GREEN));
        return true;
    }

    private static void refuse(ServerPlayer player, String message) {
        player.sendOverlayMessage(Component.literal(message).withStyle(ChatFormatting.RED));
    }

    /** Create moved a train to other track. Its bodies are far from their new place, a wreck or not. */
    public static void afterRelocate(Train train) {
        List<Rider> wreck = WRECKS.remove(train.id);
        if (wreck != null) {
            KoperTrainCouplings.remove(train.id);
            wreck.forEach(KoperPhysicalTrains::removeGear);
            TRAINS.put(train.id, wreck);
            wagonContacts(wreck, false);
        }
        List<Rider> riders = TRAINS.get(train.id);
        if (riders == null) return;
        for (Rider rider : riders) {
            KontraEntry entry = KoperPhys.all().get(rider.body);
            float[] p = KoperPhys.getCachedPos(rider.body), r = KoperPhys.getCachedRot(rider.body);
            if (entry == null || p == null || r == null) continue;
            KoperPhysBridge.setGravityScale(entry.worldHandle(), rider.body, 0f);
            rider.flight = FLIGHT_TICKS;
            liftBed(rider);
            rider.flightFrom = new Vec3(p[0], p[1], p[2]);
            rider.flightFromRotation = new Quaternionf(r[0], r[1], r[2], r[3]);
            write(train.id, rider, false);
        }
    }

    // a straight flight to the rail by pose and not by velocity: nothing on the way may stop it
    private static void fly(Train train, UUID id, Rider rider) {
        KontraEntry entry = KoperPhys.all().get(rider.body);
        ServerLevel level = entry == null ? null : KoperPhys.levelFor(entry);
        if (level == null) return;
        recenter(rider, entry);
        RailPose pose = railPose(train, rider, level);
        if (pose == null) return;
        rider.flight--;
        float t = 1f - rider.flight / (float) FLIGHT_TICKS, eased = t * t * (3 - 2 * t);
        Vec3 at = rider.flightFrom.lerp(pose.target(), eased);
        Quaternionf turned = new Quaternionf(rider.flightFromRotation).slerp(pose.rotation(), eased);
        KoperPhys.setKontraktionTransform(rider.body, (float) at.x, (float) at.y, (float) at.z, turned.x, turned.y, turned.z, turned.w);
        KoperPhysBridge.setVelocity(entry.worldHandle(), rider.body, 0, 0, 0);
        KoperPhysBridge.setAngularVelocity(entry.worldHandle(), rider.body, 0, 0, 0);
        if (rider.flight > 0) return;
        rider.lastTarget = null;
        rider.lastYaw = Double.NaN;
        // the first poses still say it is on its way
        rider.over = -40;
        write(id, rider, false);
    }

    // blocks gone from the wreck can move a body's center against its cells, and center0 is measured from there
    private static void recenter(Rider rider, KontraEntry entry) {
        float[] p = KoperPhys.getCachedPos(rider.body), r = KoperPhys.getCachedRot(rider.body);
        Vec3 cell = Vec3.atBottomCenterOf(entry.grid(rider.body).toGrid(rider.originLocal));
        float[] world = KoperPhys.boundGridPointToWorld(entry.grid(rider.body), cell.x, cell.y, cell.z);
        if (p == null || r == null || world == null) return;
        Vector3f local = new Quaternionf(r[0], r[1], r[2], r[3]).conjugate()
            .transform(new Vector3f(p[0] - world[0], p[1] - world[1], p[2] - world[2]));
        Vec3 anchorInCell = Vec3.atBottomCenterOf(BlockPos.containing(rider.anchor0.add(0, .5, 0))).subtract(rider.anchor0);
        rider.center0 = new Vec3(local.x, local.y, local.z).add(anchorInCell);
    }

    // the train went away by other means, a wrench or a command: its bodies stop being held
    private static void release(UUID id, List<Rider> riders) {
        TRAINS.remove(id);
        wagonContacts(riders, true);
        KoperTrainCouplings.remove(id);
        KoperCore.LOGGER.warn("[KoperPhysicalTrains] train {} is gone, its {} carriage bodies are free now", id, riders.size());
        riders.forEach(KoperPhysicalTrains::free);
    }

    // owner's recording 2026-11-24: on a curve the corners of neighbouring wagons ran into each other and
    // pushed a wagon off its rail. a real train has a gangway there, not a wall: while on the rails the
    // wagons of one train do not touch each other. touching = true gives the contacts back (a wreck)
    private static void wagonContacts(List<Rider> riders, boolean touching) {
        for (int i = 0; i < riders.size(); i++)
            for (int j = i + 1; j < riders.size(); j++) contact(riders.get(i), riders.get(j), touching);
    }

    private static void contact(Rider a, Rider b, boolean touching) {
        if (touching != a.untouched.contains(b.body)) return;
        KontraEntry entry = KoperPhys.all().get(a.body);
        if (entry == null || !KoperPhys.all().containsKey(b.body)) return;
        // remembered also when refused, the error below is enough once
        if (touching) { a.untouched.remove(b.body); b.untouched.remove(a.body); }
        else { a.untouched.add(b.body); b.untouched.add(a.body); }
        if (!KoperPhysBridge.setNoContact(entry.worldHandle(), a.body, b.body, !touching) && !touching)
            KoperCore.LOGGER.error("[KoperPhysicalTrains] wagons {} and {} still collide with each other: this physics backend cannot switch their contacts off",
                    a.body, b.body);
    }

    // a wagon held up by something comes closer to the next one than the rails put them, and then they are
    // solid again: the rear one drove right into the front one before the train counted as derailed (owner
    // 2026-11-25). measured between the two, so the tick every body trails its rail by cancels out
    private static void crashContacts(List<Rider> riders) {
        for (int i = 0; i < riders.size(); i++)
            for (int j = i + 1; j < riders.size(); j++) {
                Rider a = riders.get(i), b = riders.get(j);
                float[] pa = KoperPhys.getCachedPos(a.body), pb = KoperPhys.getCachedPos(b.body);
                if (a.flight > 0 || b.flight > 0 || a.over < 0 || b.over < 0 || pa == null || pb == null
                        || a.lastTarget == null || b.lastTarget == null) continue;
                Vec3 want = b.lastTarget.subtract(a.lastTarget), have = new Vec3(pb[0] - pa[0], pb[1] - pa[1], pb[2] - pa[2]);
                double squeezed = want.length() - have.length();
                if (squeezed > CRASH_SQUEEZE) contact(a, b, true);
                else if (squeezed < CRASH_SQUEEZE / 2) contact(a, b, false);
            }
    }

    private static void free(Rider rider) {
        KontraEntry entry = KoperPhys.all().get(rider.body);
        if (entry == null) return;
        removeHitbox(rider);
        liftBed(rider);
        KoperPhysBridge.setGravityScale(entry.worldHandle(), rider.body, 1f);
        entry.stash.remove(STASH);
    }

    /** Called before Create takes a physical train apart at a station. False refuses the disassembly. */
    public static boolean beforeDisassemble(Train train) {
        List<Rider> riders = TRAINS.get(train.id);
        if (riders == null) return true;
        // the bogeys go back as Create's, their barriers must not land in the world. refused, the next tick puts them back
        riders.forEach(KoperPhysicalTrains::removeHitbox);
        // every carriage is checked before any goes back. one that could not used to come after the first had
        // already landed: the first wagon was blocks again, the rest stayed bodies without their train and the
        // bogeys never came back (owner 2026-11-26)
        record Landing(Rider rider, ServerLevel level, float[] pos, float[] rot, Vec3 anchor, double quarter, int cellY) {}
        List<Landing> landings = new ArrayList<>();
        java.util.Set<BlockPos> taken = new java.util.HashSet<>();
        for (Rider rider : riders) {
            KontraEntry entry = KoperPhys.all().get(rider.body);
            if (entry == null) continue;
            ServerLevel level = KoperPhys.levelFor(entry);
            var dimensional = train.carriages.get(rider.carriage).getDimensionalIfPresent(level.dimension());
            if (dimensional == null || dimensional.positionAnchor == null || dimensional.rotationAnchors == null
                    || dimensional.rotationAnchors.either(a -> a == null)) {
                KoperCore.LOGGER.error("[KoperPhysicalTrains] train {} cannot disassemble: carriage {} has no place on the track", train.id, rider.carriage);
                return false;
            }
            if (KontraGrid.inGridRegion(BlockPos.containing(dimensional.positionAnchor))) {
                float[] at = KoperPhys.getCachedPos(rider.body);
                tell(level, at == null ? BlockPos.ZERO : BlockPos.containing(at[0], at[1], at[2]), "A physical carriage can only disassemble on track in the world.");
                return false;
            }
            Vec3 forward = forward(dimensional.rotationAnchors.getFirst(), dimensional.rotationAnchors.getSecond());
            // stations stand on straight level track, and blocks only come in quarter turns
            double quarter = Math.round((yaw(forward) - rider.yaw0) / (Math.PI / 2)) * (Math.PI / 2);
            if (!Double.isFinite(quarter)) quarter = 0;
            Quaternionf rotation = new Quaternionf().rotationY((float) quarter);
            Vector3f center = rotation.transform(new Vector3f((float) rider.center0.x, (float) rider.center0.y, (float) rider.center0.z));
            Vec3 anchor = Vec3.atBottomCenterOf(BlockPos.containing(dimensional.positionAnchor));
            // the station's own height, not the one the train was built at: they differ after a slope
            int cellY = BlockPos.containing(dimensional.positionAnchor.add(0, .5, 0)).getY();
            double climbed = cellY - BlockPos.containing(rider.anchor0.add(0, .5, 0)).getY();
            Vec3 target = new Vec3(anchor.x + center.x, rider.anchor0.y + climbed + center.y, anchor.z + center.z);
            float[] pos = {(float) target.x, (float) target.y, (float) target.z};
            float[] rot = {rotation.x, rotation.y, rotation.z, rotation.w};
            var cells = KoperPhys.restoreCells(level.getServer(), rider.body, pos, rot);
            if (cells == null || cells.stream().anyMatch(taken::contains)) {
                tell(level, BlockPos.containing(target), "Something is in the way of physical carriage " + (rider.carriage + 1)
                    + ", the train cannot disassemble here.");
                return false;
            }
            taken.addAll(cells);
            landings.add(new Landing(rider, level, pos, rot, anchor, quarter, cellY));
        }
        for (Landing landing : landings) {
            Rider rider = landing.rider();
            ServerLevel level = landing.level();
            if (!KoperPhys.tryRestoreToWorld(level.getServer(), rider.body, landing.pos(), landing.rot())) {
                KoperCore.LOGGER.error("[KoperPhysicalTrains] carriage {} of train {} was checked free and still did not go back to the world", rider.carriage, train.id);
                tell(level, BlockPos.containing(landing.pos()[0], landing.pos()[1], landing.pos()[2]), "A physical carriage could not disassemble, see the log.");
                continue;
            }
            Vec3 anchor = landing.anchor();
            double quarter = landing.quarter();
            // the same frame the blocks came down in: the anchor's cell at the station's height, turned about its middle
            var worldTransform = new StructureTransform(
                new BlockPos(BlockPos.containing(anchor).getX(), landing.cellY(), BlockPos.containing(anchor).getZ()),
                0, (float) Math.toDegrees(quarter), 0);
            for (var box : rider.glue) {
                level.addFreshEntity(new com.zurrtum.create.content.contraptions.glue.SuperGlueEntity(level, new net.minecraft.world.phys.AABB(
                    worldTransform.apply(new Vec3(box.minX, box.minY, box.minZ)), worldTransform.apply(new Vec3(box.maxX, box.maxY, box.maxZ)))));
            }
            CarriageContraptionEntity entity = train.carriages.get(rider.carriage).anyAvailableEntity();
            if (entity instanceof KoperCreateContraptionAccess access) {
                access.koperlib$railRiderYaw(Float.NaN);
                access.koperlib$parentBody(-1);
                access.koperlib$logicalAnchor(null);
            }
        }
        TRAINS.remove(train.id);
        KoperTrainCouplings.remove(train.id);
        return true;
    }

    private static void write(UUID train, Rider rider, boolean wreck) {
        KontraEntry entry = KoperPhys.all().get(rider.body);
        if (entry == null) return;
        var tag = new CompoundTag();
        tag.store("Train", net.minecraft.core.UUIDUtil.CODEC, train);
        tag.putInt("Carriage", rider.carriage);
        tag.store("Anchor", Vec3.CODEC, rider.anchor0);
        tag.store("Center", Vec3.CODEC, rider.center0);
        tag.putDouble("Yaw", rider.yaw0);
        tag.putDouble("Pitch", rider.pitch0);
        tag.store("Origin", BlockPos.CODEC, rider.originLocal);
        tag.store("Glue", com.zurrtum.create.foundation.codec.CreateCodecs.BOX_CODEC.listOf(), rider.glue);
        if (wreck) {
            tag.putBoolean("Wreck", true);
            tag.putLongArray("Gear", rider.gear.stream().mapToLong(BlockPos::asLong).toArray());
        }
        entry.stash.put(STASH, tag);
    }

    private static void reattach(long body) {
        KontraEntry entry = KoperPhys.all().get(body);
        if (entry == null || !(entry.stash.get(STASH) instanceof CompoundTag tag)) return;
        UUID train = tag.read("Train", net.minecraft.core.UUIDUtil.CODEC).orElse(null);
        Vec3 anchor = tag.read("Anchor", Vec3.CODEC).orElse(null), center = tag.read("Center", Vec3.CODEC).orElse(null);
        BlockPos origin = tag.read("Origin", BlockPos.CODEC).orElse(null);
        if (train == null || anchor == null || center == null || origin == null) {
            KoperCore.LOGGER.error("[KoperPhysicalTrains] body {} has broken physical train data, it is a plain body now", body);
            entry.stash.remove(STASH);
            return;
        }
        Rider rider = new Rider(body, tag.getIntOr("Carriage", 0), anchor, center, tag.getDoubleOr("Yaw", 0), tag.getDoubleOr("Pitch", 0), origin);
        rider.glue = tag.read("Glue", com.zurrtum.create.foundation.codec.CreateCodecs.BOX_CODEC.listOf()).orElse(List.of());
        if (tag.getBooleanOr("Wreck", false)) {
            var gear = new ArrayList<BlockPos>();
            for (long cell : tag.getLongArray("Gear").orElse(new long[0])) gear.add(BlockPos.of(cell));
            rider.gear = gear;
            WRECKS.computeIfAbsent(train, ignored -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(rider);
            return;
        }
        KoperPhysBridge.setGravityScale(entry.worldHandle(), body, 0f);
        // the engine forgets which bodies do not touch: wagons overlapping on a curve shoved each other off
        // the rails as soon as a world opened (owner 2026-11-25)
        List<Rider> riders = TRAINS.computeIfAbsent(train, ignored -> new java.util.concurrent.CopyOnWriteArrayList<>());
        riders.add(rider);
        wagonContacts(riders, false);
    }
}
