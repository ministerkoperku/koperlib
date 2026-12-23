package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.physics.KhysBodyBuckets;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.body.KhysBody;
import com.koper.koper_lib.physics.body.KhysBodyState;
import com.koper.koper_lib.physics.body.KhysPush;
import com.koper.koper_lib.physics.dim.KhysDimensions;
import com.zurrtum.create.content.kinetics.fan.AirCurrent;
import com.zurrtum.create.content.kinetics.fan.IAirCurrentSource;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// the air of an encased fan pushes the first physics body it meets. a fan in the world is read from its
// own air current, a fan riding a body casts its air along its turned direction (and leaves its own body
// alone; that one gets thrust from KoperCreateFans). the push sits on the cell the air hits, so a body
// blown off-centre also turns, and it fades linearly to nothing at the end of the fan's range
public final class KoperCreateWind {

    // mass units a fan at full speed shoves on a body right in front of it at sea level, the same as its thrust
    static final double WIND_AT_FULL = KoperCreateFans.LIFT_AT_FULL;
    static final String PUSHER = "create_wind";

    // one gust this tick: where it hits (world) and its force per unit gravity (world, mass units)
    record Gust(double x, double y, double z, double fx, double fy, double fz) {}

    // gusts gathered during this tick, made live at its end
    private static final Map<Long, List<Gust>> PENDING = new HashMap<>();
    private static final Map<Long, List<Gust>> LIVE = new ConcurrentHashMap<>();
    private static boolean initialized;

    private KoperCreateWind() {}

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        ServerTickEvents.END_SERVER_TICK.register(KoperCreateWind::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            for (long body : LIVE.keySet()) unpush(body);
            LIVE.clear();
            synchronized (PENDING) { PENDING.clear(); }
        });
    }

    // for checks and probes: the summed wind force on the body last tick, per unit gravity
    public static double windOn(long body) {
        List<Gust> gusts = LIVE.get(body);
        if (gusts == null) return 0;
        double sum = 0;
        for (Gust g : gusts) sum += Math.sqrt(g.fx() * g.fx() + g.fy() * g.fy() + g.fz() * g.fz());
        return sum;
    }

    // from the air current mixin: a fan standing in the world
    public static void fromWorldCurrent(AirCurrent current) {
        IAirCurrentSource source = current.source;
        if (source == null || source.isSourceRemoved()) return;
        if (!(source.getAirCurrentWorld() instanceof ServerLevel level)) return;
        BlockPos fan = source.getAirCurrentPos();
        // a fan on a body has its air current in the grid; KoperCreateFans casts that one in the world
        if (fan == null || KontraGrid.inGridRegion(fan)) return;
        Direction flow = source.getAirFlowDirection();
        float rpm = Math.abs(source.getSpeed());
        if (flow == null || rpm < KoperCreateFans.MIN_RPM) return;
        double range = Math.max(current.maxDistance, 0) + 1;
        blow(level, fan.getX() + .5, fan.getY() + .5, fan.getZ() + .5,
             flow.getStepX(), flow.getStepY(), flow.getStepZ(), range, rpm, -1);
    }

    // walks the air from the fan's centre one block at a time and pushes the first body it meets
    static void blow(ServerLevel level, double ox, double oy, double oz, double dx, double dy, double dz,
                     double range, float rpm, long self) {
        if (KoperPhys.all().isEmpty() || !(range > 0)) return;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        String levelKey = KoperPhys.levelKey(level);
        int steps = (int) Math.ceil(range);
        for (int d = 1; d <= steps; d++) {
            double x = ox + dx * d, y = oy + dy * d, z = oz + dz * d;
            at.set(Math.floor(x), Math.floor(y), Math.floor(z));
            KoperPhys.CellRef cell = KoperPhys.cellAt(level, at);
            long hitBody = cell != null ? cell.kontraId() : findParkedBodyAt(level, levelKey, x, y, z, self);
            if (hitBody > 0 && hitBody != self) {
                double strength = WIND_AT_FULL * rpm / KoperCreateFans.FULL_RPM * Math.max(0, 1 - (d - 1) / range);
                if (!(strength > 0)) return;
                var air = KhysDimensions.getFor(level.dimension().identifier().toString()).air();
                strength *= air.density() * Math.clamp(Math.exp(-(y - air.seaLevel()) / air.scaleHeight()), air.minDensity(), 1.25);
                Gust gust = new Gust(x, y, z, dx * strength, dy * strength, dz * strength);
                synchronized (PENDING) { PENDING.computeIfAbsent(hitBody, k -> new ArrayList<>()).add(gust); }
                return;
            }
            if (hitBody <= 0) {
                // a real wall in the world stops the air
                BlockState state = level.getBlockState(at);
                if (!state.isAir() && Block.isShapeFullBlock(state.getCollisionShape(level, at))) return;
            }
        }
    }

    // moving/tilted inert bodies and giants park their world cells, so cellAt misses them: check their blocks directly
    private static long findParkedBodyAt(ServerLevel level, String levelKey, double x, double y, double z, long self) {
        long[] found = {0L};
        KhysBodyBuckets.forEachNear(level, x, y, z, 1.0, (id, entry) -> {
            if (id == self || !entry.logicParked || !levelKey.equals(entry.levelKey())) return true;
            float[] pos = KoperPhys.getCachedPos(id), rot = KoperPhys.getCachedRot(id);
            if (pos == null || rot == null) return true;
            float[] local = KoperPhys.worldToLocalPoint((float) x, (float) y, (float) z, pos, rot);
            boolean[] hit = {false};
            entry.forEachBlockNear(local[0], local[1], local[2], 0.6, (bpos, off) -> {
                if (hit[0]) return;
                if (Math.abs(local[0] - off[0]) <= 0.55f
                        && Math.abs(local[1] - off[1]) <= 0.55f
                        && Math.abs(local[2] - off[2]) <= 0.55f) {
                    hit[0] = true;
                }
            });
            if (hit[0]) { found[0] = id; return false; }
            return true;
        });
        return found[0];
    }

    // a fan riding a body: its centre and air turned into the world
    static void fromBodyFan(ServerLevel level, long body, KontraEntry entry, KoperCreateFans.Fan fan, float rpm, double range) {
        float[] pos = KoperPhys.getCachedPos(body), rot = KoperPhys.getCachedRot(body);
        if (pos == null || rot == null) return;
        float[] centre = KoperPhys.localToWorld((float) fan.x(), (float) fan.y(), (float) fan.z(), pos, rot);
        Vector3d dir = new org.joml.Quaterniond(rot[0], rot[1], rot[2], rot[3]).transform(new Vector3d(fan.ax(), fan.ay(), fan.az()));
        blow(level, centre[0], centre[1], centre[2], dir.x, dir.y, dir.z, range, rpm, body);
    }

    static void tick(MinecraftServer server) {
        Map<Long, List<Gust>> next;
        synchronized (PENDING) {
            next = new HashMap<>(PENDING);
            PENDING.clear();
        }
        for (long body : LIVE.keySet())
            if (!next.containsKey(body)) {
                LIVE.remove(body);
                unpush(body);
            }
        for (var e : next.entrySet()) {
            long body = e.getKey();
            if (LIVE.put(body, List.copyOf(e.getValue())) != null) continue;
            KhysBody handle = KhysBody.of(body);
            if (handle == null) { LIVE.remove(body); continue; }
            handle.pusher(PUSHER, (state, push) -> push(body, state, push));
        }
    }

    private static void unpush(long body) {
        KhysBody handle = KhysBody.of(body);
        if (handle != null) handle.clearPusher(PUSHER);
    }

    static void push(long body, KhysBodyState state, KhysPush push) {
        List<Gust> gusts = LIVE.get(body);
        if (gusts == null) return;
        double g = state.gravity().length();
        if (!(g > 0)) g = 9.81;
        for (Gust gust : gusts)
            push.forceAt(new Vector3d(gust.fx(), gust.fy(), gust.fz()).mul(g), new Vector3d(gust.x(), gust.y(), gust.z()));
    }
}
