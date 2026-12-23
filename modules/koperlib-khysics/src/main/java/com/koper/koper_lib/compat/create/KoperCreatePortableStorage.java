package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.mixin.KontraCreateContraptionPsiAccessor;
import com.koper.koper_lib.mixin.KontraCreateContraptionPsiItemsAccessor;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KoperPhys;
import com.zurrtum.create.content.contraptions.actors.psi.PortableFluidInterfaceBlockEntity;
import com.zurrtum.create.content.contraptions.actors.psi.PortableItemInterfaceBlockEntity;
import com.zurrtum.create.content.contraptions.actors.psi.PortableStorageInterfaceBlock;
import com.zurrtum.create.content.contraptions.actors.psi.PortableStorageInterfaceBlockEntity;
import com.zurrtum.create.content.fluids.tank.FluidTankBlockEntity;
import com.zurrtum.create.content.logistics.vault.ItemVaultBlockEntity;
import com.zurrtum.create.infrastructure.fluids.CombinedTankWrapper;
import com.zurrtum.create.infrastructure.fluids.FluidInventory;
import com.zurrtum.create.infrastructure.items.CombinedInvWrapper;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// a portable storage interface riding a physics body docks with a stationary one in the world, like a
// contraption's does: the two must face each other on one line with a gap of up to two blocks, and the
// body must be nearly still. while docked, the world interface exposes the body's chests, barrels,
// shulker boxes and vaults (item interface) or its fluid tanks (fluid interface), so funnels, chutes,
// hoppers and pipes at the station load and unload the body.
//
// the hold is refreshed every server tick through keepAlive; once the body drives off or turns away,
// Create's own tick lets the connection lapse and empties the handler
public final class KoperCreatePortableStorage {

    // a body moving faster than this (blocks per tick, 1 block/s) does not dock
    static final double MAX_SPEED = 0.05;
    // the body's interface must point within ~18 degrees of a world axis
    static final double AXIS_DOT = 0.95;
    // gap between the two interfaces, as in Create: touching up to two blocks apart
    static final int MAX_REACH = 3;
    // ticks of keepAlive written each tick; Create stops the transfer when it counts down to zero
    static final int HOLD = 2;

    // one docking: which body cell holds the world interface, and the storage it was last given
    record Dock(long body, BlockPos local, List<Object> storage) {}

    // world interface position (per level key) → its current dock
    private static final Map<String, Map<BlockPos, Dock>> DOCKS = new ConcurrentHashMap<>();
    private static boolean initialized;

    private KoperCreatePortableStorage() {}

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        ServerTickEvents.END_SERVER_TICK.register(KoperCreatePortableStorage::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> DOCKS.clear());
    }

    // for checks and probes: the body docked at this world interface, or -1
    public static long dockedAt(ServerLevel level, BlockPos worldInterface) {
        Map<BlockPos, Dock> docks = DOCKS.get(KoperPhys.levelKey(level));
        Dock dock = docks == null ? null : docks.get(worldInterface);
        return dock == null ? -1 : dock.body();
    }

    static void tick(MinecraftServer server) {
        Map<String, Map<BlockPos, Dock>> next = new HashMap<>();
        for (var e : KoperPhys.all().entrySet()) {
            KontraEntry entry = e.getValue();
            Map<BlockPos, BlockState> interfaces = entry.blocksOfType(PortableStorageInterfaceBlock.class);
            if (interfaces.isEmpty()) continue;
            ServerLevel level = KoperPhys.levelFor(entry);
            if (level == null) continue;
            long body = e.getKey();
            if (!still(body)) continue;
            float[] pos = KoperPhys.getCachedPos(body), rot = KoperPhys.getCachedRot(body);
            if (pos == null || rot == null) continue;
            String key = KoperPhys.levelKey(level);
            for (var cell : interfaces.entrySet())
                dock(level, key, body, entry, cell.getKey(), cell.getValue(), pos, rot, next);
        }
        DOCKS.clear();
        DOCKS.putAll(next);
    }

    private static boolean still(long body) {
        float[] v = KoperPhys.getKontraVelocity(body);
        // no motion on record yet (a body that has not stepped since it was made) counts as still
        return v == null || v[0] * v[0] + v[1] * v[1] + v[2] * v[2] < MAX_SPEED * MAX_SPEED;
    }

    private static void dock(ServerLevel level, String key, long body, KontraEntry entry, BlockPos local,
                             BlockState state, float[] pos, float[] rot, Map<String, Map<BlockPos, Dock>> next) {
        if (!state.hasProperty(BlockStateProperties.FACING)) return;
        float[] off = entry.blockOffsets.get(local);
        if (off == null) return;
        Direction facing = worldFacing(state.getValue(BlockStateProperties.FACING), rot);
        if (facing == null) return;
        float[] centre = KoperPhys.localToWorld(off[0], off[1], off[2], pos, rot);
        BlockPos from = BlockPos.containing(centre[0], centre[1], centre[2]);
        for (int reach = 1; reach <= MAX_REACH; reach++) {
            BlockPos at = from.relative(facing, reach);
            // the body's own blocks project into the world cells it covers: only a real world interface counts
            if (KoperPhys.cellAt(level, at) != null) return;
            BlockState there = level.getBlockState(at);
            if (there.getBlock() != state.getBlock()) {
                if (!there.isAir()) return;
                continue;
            }
            if (there.getValue(BlockStateProperties.FACING) != facing.getOpposite()) return;
            if (!(level.getBlockEntity(at) instanceof PortableStorageInterfaceBlockEntity stationary)) return;
            if (stationary.isPowered()) return;
            Map<BlockPos, Dock> docks = next.computeIfAbsent(key, k -> new HashMap<>());
            if (docks.containsKey(at)) return; // another body got there first this tick
            Dock previous = docks(key).get(at);
            List<Object> storage = stationary instanceof PortableFluidInterfaceBlockEntity ? tanks(entry) : containers(entry);
            boolean fresh = previous == null || previous.body() != body || !previous.local().equals(local);
            if (fresh || !sameStorage(previous.storage(), storage)) give(stationary, storage);
            hold(stationary, reach - 1, fresh);
            if (entry.blockEntities.get(local) instanceof PortableStorageInterfaceBlockEntity riding)
                hold(riding, reach - 1, fresh);
            docks.put(at.immutable(), new Dock(body, local.immutable(), storage));
            return;
        }
    }

    private static Map<BlockPos, Dock> docks(String key) {
        Map<BlockPos, Dock> docks = DOCKS.get(key);
        return docks == null ? Map.of() : docks;
    }

    // the body-frame facing turned into the world, if it lines up with a world axis
    private static Direction worldFacing(Direction local, float[] rot) {
        Vector3f dir = new Quaternionf(rot[0], rot[1], rot[2], rot[3])
            .transform(new Vector3f(local.getStepX(), local.getStepY(), local.getStepZ()));
        Direction best = Direction.getApproximateNearest(dir.x, dir.y, dir.z);
        double dot = dir.x * best.getStepX() + dir.y * best.getStepY() + dir.z * best.getStepZ();
        return dot >= AXIS_DOT ? best : null;
    }

    // what a contraption would mount: chests, barrels, shulker boxes, and each vault once through its controller
    private static List<Object> containers(KontraEntry entry) {
        List<Object> out = new ArrayList<>();
        for (BlockEntity be : entry.blockEntities.values()) {
            if (be == null || be.isRemoved()) continue;
            if (be instanceof ItemVaultBlockEntity vault) {
                if (vault.isController() && vault.getInventoryOfBlock() != null) out.add(vault.getInventoryOfBlock());
            } else if (be instanceof ChestBlockEntity || be instanceof BarrelBlockEntity || be instanceof ShulkerBoxBlockEntity) {
                out.add(be);
            }
        }
        return out;
    }

    // every fluid tank, once through its controller
    private static List<Object> tanks(KontraEntry entry) {
        List<Object> out = new ArrayList<>();
        for (BlockEntity be : entry.blockEntities.values())
            if (be instanceof FluidTankBlockEntity tank && !tank.isRemoved() && tank.isController() && tank.fluidCapability != null)
                out.add(tank.fluidCapability);
        return out;
    }

    private static boolean sameStorage(List<Object> a, List<Object> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (a.get(i) != b.get(i)) return false;
        return true;
    }

    private static void give(PortableStorageInterfaceBlockEntity stationary, List<Object> storage) {
        if (stationary instanceof PortableItemInterfaceBlockEntity items) {
            Container[] parts = storage.stream().map(Container.class::cast).toArray(Container[]::new);
            ((KontraCreateContraptionPsiItemsAccessor) items.capability).koperlib$setInventory(new CombinedInvWrapper(parts));
        } else if (stationary instanceof PortableFluidInterfaceBlockEntity fluids
                && fluids.capability instanceof PortableFluidInterfaceBlockEntity.InterfaceFluidHandler handler) {
            FluidInventory[] parts = storage.stream().map(FluidInventory.class::cast).toArray(FluidInventory[]::new);
            handler.setInventory(new CombinedTankWrapper(parts));
        }
    }

    // keeps the connection up for another tick; a fresh dock also plays Create's extend animation
    private static void hold(PortableStorageInterfaceBlockEntity psi, int gap, boolean fresh) {
        var access = (KontraCreateContraptionPsiAccessor) psi;
        psi.keepAlive = HOLD;
        if (fresh || access.koperlib$transferTimer() < 4) {
            access.koperlib$setDistance(Math.min(2, gap));
            psi.startConnecting();
            psi.sendData();
        }
    }
}
