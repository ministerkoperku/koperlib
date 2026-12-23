package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.body.KhysBody;
import com.koper.koper_lib.physics.body.KhysBodyState;
import com.koper.koper_lib.physics.body.KhysPush;
import com.koper.koper_lib.physics.dim.KhysDimensions;
import com.zurrtum.create.content.kinetics.fan.EncasedFanBlock;
import com.zurrtum.create.content.kinetics.fan.EncasedFanBlockEntity;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// an encased fan riding a physics body pushes the body the other way from its air, like a ducted fan.
// strength follows the fan's real speed and the dimension's air (thin up high, nothing in a vacuum).
// the push sits at the fan, so a fan off the centre of mass turns the body too. a full block of the
// same body right in front of the fan chokes it. the server tick reads the fans, a pusher applies them
// every physics step
public final class KoperCreateFans {

    // mass a fan at full speed holds up at sea level. a block weighs about 1, so four fans lift ~30 blocks
    static final double LIFT_AT_FULL = 8.0;
    // Create's default rotation limit; a faster fan (a raised config) just pushes harder
    static final double FULL_RPM = 256.0;
    // below this the fan counts as stopped
    static final double MIN_RPM = 0.5;
    static final String PUSHER = "create_fan";

    // one fan this tick: where it sits on the body, where its air goes (body frame), and its lift in mass units
    record Fan(double x, double y, double z, double ax, double ay, double az, double lift, float rpm, double range) {}

    record Thrusters(List<Fan> fans, KhysDimensions.Air air) {}

    private static final Map<Long, Thrusters> THRUSTERS = new ConcurrentHashMap<>();
    private static boolean initialized;

    private KoperCreateFans() {}

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        ServerTickEvents.END_SERVER_TICK.register(KoperCreateFans::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            for (long body : THRUSTERS.keySet()) unpush(body);
            THRUSTERS.clear();
        });
    }

    // for checks and probes: the summed lift of every working fan on the body
    public static double liftOn(long body) {
        Thrusters t = THRUSTERS.get(body);
        if (t == null) return 0;
        double sum = 0;
        for (Fan fan : t.fans()) sum += fan.lift();
        return sum;
    }

    // world closing: KhysBody.of is null by then and the pusher went with the body
    private static void unpush(long body) {
        KhysBody handle = KhysBody.of(body);
        if (handle != null) handle.clearPusher(PUSHER);
    }

    static void tick(MinecraftServer server) {
        Map<Long, Thrusters> next = new HashMap<>();
        for (var e : KoperPhys.all().entrySet()) {
            KontraEntry entry = e.getValue();
            Map<BlockPos, BlockState> fans = entry.blocksOfType(EncasedFanBlock.class);
            if (fans.isEmpty()) continue;
            ServerLevel level = KoperPhys.levelFor(entry);
            if (level == null) continue;
            List<Fan> working = new ArrayList<>();
            for (BlockPos local : fans.keySet()) {
                Fan fan = fanAt(entry, local);
                if (fan == null) continue;
                working.add(fan);
                // its air also reaches out and shoves the next body over
                KoperCreateWind.fromBodyFan(level, e.getKey(), entry, fan, fan.rpm(), fan.range());
            }
            if (working.isEmpty()) continue;
            var air = KhysDimensions.getFor(level.dimension().identifier().toString()).air();
            next.put(e.getKey(), new Thrusters(List.copyOf(working), air));
        }
        for (long body : THRUSTERS.keySet())
            if (!next.containsKey(body)) {
                THRUSTERS.remove(body);
                unpush(body);
            }
        for (var e : next.entrySet()) {
            long body = e.getKey();
            if (THRUSTERS.put(body, e.getValue()) != null) continue;
            KhysBody handle = KhysBody.of(body);
            if (handle == null) { THRUSTERS.remove(body); continue; }
            handle.pusher(PUSHER, (state, push) -> push(body, state, push));
        }
    }

    private static Fan fanAt(KontraEntry entry, BlockPos local) {
        if (!(entry.blockEntities.get(local) instanceof EncasedFanBlockEntity fan) || fan.isRemoved()) return null;
        double rpm = Math.abs(fan.getSpeed());
        if (rpm < MIN_RPM || fan.isOverStressed()) return null;
        // the BE carries the body-frame state, so this is already a body-frame direction
        Direction flow = fan.getAirFlowDirection();
        if (flow == null || choked(entry, local.relative(flow))) return null;
        float[] at = entry.blockOffsets.get(local);
        if (at == null) return null;
        return new Fan(at[0], at[1], at[2], flow.getStepX(), flow.getStepY(), flow.getStepZ(),
                LIFT_AT_FULL * rpm / FULL_RPM, (float) rpm, fan.getMaxDistance());
    }

    private static boolean choked(KontraEntry entry, BlockPos front) {
        BlockState state = entry.blocks.get(front);
        return state != null && Block.isShapeFullBlock(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
    }

    static void push(long body, KhysBodyState state, KhysPush push) {
        Thrusters t = THRUSTERS.get(body);
        if (t == null) return;
        double g = state.gravity().length();
        if (!(g > 0)) g = 9.81; // zero-g dimension: a fan still shoves, gravity just stops being the yardstick
        KhysDimensions.Air air = t.air();
        for (Fan fan : t.fans()) {
            Vector3d at = new Vector3d(fan.x(), fan.y(), fan.z());
            double y = state.toWorld(at).y;
            double thin = air.density() * Math.clamp(Math.exp(-(y - air.seaLevel()) / air.scaleHeight()), air.minDensity(), 1.25);
            double force = g * fan.lift() * thin;
            if (!(force > 0)) continue;
            // the air goes one way, the body the other
            push.localForceAt(new Vector3d(-fan.ax(), -fan.ay(), -fan.az()).mul(force), at);
        }
    }
}
