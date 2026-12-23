package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/**
 * Whether bodies hold water near a box, for an entity's fluid check. Vanilla skips that check when the
 * world sections around the entity hold no fluid, and a pool on a body never puts fluid in them.
 */
public final class KhysBodyFluids {

    // keyed by a body's offsets array (server) or state array (client): an edit replaces the array
    private static final Map<Object, Boolean> HAS_FLUID = Collections.synchronizedMap(new WeakHashMap<>());

    // client: whether a body drawn near the box holds fluid
    public static volatile BoxQuery CLIENT = (x0, y0, z0, x1, y1, z1) -> false;
    public static volatile java.util.function.Function<Vec3, FluidState> CLIENT_POINT = point -> Fluids.EMPTY.defaultFluidState();

    public record Sample(Vec3 point, boolean feetCheck) {}

    private static final ThreadLocal<Sample> POINT = new ThreadLocal<>();

    public static Sample sample() { return POINT.get(); }

    public static FluidState sampleAt(Vec3 point, boolean feetCheck, Supplier<FluidState> read) {
        Sample previous = POINT.get();
        POINT.set(new Sample(point, feetCheck));
        try {
            return read.get();
        } finally {
            if (previous == null) POINT.remove();
            else POINT.set(previous);
        }
    }

    // server bodies that hold any fluid, refreshed once a server tick. every mob asks for water around it
    // every tick, and walking all the bodies for that was mobs x bodies: 10k dry jenga pieces and a farm
    // of animals spent most of the tick here. a bucket poured on a body is seen from the next tick
    private static java.util.List<Map.Entry<Long, KontraEntry>> holders = java.util.List.of();
    private static long holdersTick = Long.MIN_VALUE;
    private static int holdersSize = -1;

    private static java.util.List<Map.Entry<Long, KontraEntry>> holders(ServerLevel level) {
        long tick = level.getServer().getTickCount();
        var all = KoperPhys.all();
        if (tick == holdersTick && all.size() == holdersSize) return holders;
        var next = new java.util.ArrayList<Map.Entry<Long, KontraEntry>>();
        for (var body : all.entrySet())
            if (body.getValue().holdsFluid()) next.add(Map.entry(body.getKey(), body.getValue()));
        holders = next;
        holdersTick = tick;
        holdersSize = all.size();
        return next;
    }

    public static FluidState carriedAt(ServerLevel level, Vec3 point) {
        String key = KoperPhys.levelKey(level);
        for (var body : holders(level)) {
            KontraEntry entry = body.getValue();
            if (!key.equals(entry.levelKey()) || entry.blockOffsets.isEmpty()) continue;
            float[] pos = KoperPhys.getCachedPos(body.getKey());
            float[] rot = KoperPhys.getCachedRot(body.getKey());
            if (pos == null || rot == null || point.distanceToSqr(pos[0], pos[1], pos[2]) > entry.cachedRadius * entry.cachedRadius
                    || !holdsFluid(entry.offsets(), entry.blocks.values())) continue;
            var local = new Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize()
                .transformInverse(new Vector3d(point.x - pos[0], point.y - pos[1], point.z - pos[2]));
            var first = entry.blockOffsets.entrySet().iterator().next();
            float[] shift = first.getValue();
            int x = (int) Math.round(local.x + first.getKey().getX() - shift[0]);
            int y = (int) Math.round(local.y + first.getKey().getY() - shift[1]);
            int z = (int) Math.round(local.z + first.getKey().getZ() - shift[2]);
            BlockPos cell = new BlockPos(x, y, z);
            BlockState state = entry.blocks.get(cell);
            float[] offset = entry.blockOffsets.get(cell);
            if (state != null && offset != null && !state.getFluidState().isEmpty()
                    && Math.abs(local.x - offset[0]) <= .5 && Math.abs(local.y - offset[1]) <= .5
                    && Math.abs(local.z - offset[2]) <= .5)
                return state.getFluidState();
        }
        return Fluids.EMPTY.defaultFluidState();
    }

    public interface BoxQuery { boolean near(double x0, double y0, double z0, double x1, double y1, double z1); }

    private KhysBodyFluids() {}

    public static boolean holdsFluid(Object stamp, Iterable<BlockState> states) {
        if (stamp == null) return false;
        synchronized (HAS_FLUID) {
            return HAS_FLUID.computeIfAbsent(stamp, k -> {
                for (BlockState s : states) if (!s.getFluidState().isEmpty()) return true;
                return false;
            });
        }
    }

    public static boolean nearServer(ServerLevel level, double x0, double y0, double z0, double x1, double y1, double z1) {
        if (KoperPhys.all().isEmpty()) return false;
        String key = KoperPhys.levelKey(level);
        double cx = (x0 + x1) * 0.5, cy = (y0 + y1) * 0.5, cz = (z0 + z1) * 0.5;
        double half = Math.sqrt((x1 - x0) * (x1 - x0) + (y1 - y0) * (y1 - y0) + (z1 - z0) * (z1 - z0)) * 0.5;
        for (var e : holders(level)) {
            KontraEntry d = e.getValue();
            if (!d.levelKey().equals(key) || !holdsFluid(d.offsets(), d.blocks.values())) continue;
            float[] p = KoperPhys.getCachedPos(e.getKey());
            if (p == null) continue;
            double dx = cx - p[0], dy = cy - p[1], dz = cz - p[2], r = d.cachedRadius + half + 1.0;
            if (dx * dx + dy * dy + dz * dz <= r * r) return true;
        }
        return false;
    }
}
