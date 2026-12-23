package com.koper.koper_lib.physics;

import com.koper.koper_lib.physics.query.KontraRay;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gameevent.GameEventListener;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Game events for the listeners on bodies: sculk sensors, shriekers, catalysts and whatever a mod adds.
 * Vanilla keeps listeners in chunk sections. A block entity on a body is in no chunk, so nothing in
 * the world ever reached it. Every world event is offered to them here, in their body's grid.
 */
public final class KontraVibes {
    private KontraVibes() {}

    // the widest vanilla listener is the calibrated sensor at 16
    private static final double MAX_LISTENER_RADIUS = 16.0;

    public static void hear(ServerLevel level, Holder<GameEvent> event, Vec3 worldPos, GameEvent.Context context) {
        var bodies = KoperPhys.all();
        if (bodies.isEmpty()) return;
        String levelKey = KoperPhys.levelKey(level);
        for (var e : bodies.entrySet()) {
            KontraEntry data = e.getValue();
            if (data.blockEntities.isEmpty() || !data.levelKey().equals(levelKey)) continue;
            long id = e.getKey();
            float[] pos = KoperPhys.getCachedPos(id);
            if (pos == null) continue;
            double reach = data.cachedRadius + MAX_LISTENER_RADIUS + 1.0;
            if (worldPos.distanceToSqr(pos[0], pos[1], pos[2]) > reach * reach) continue;
            List<GameEventListener> listeners = null;
            for (BlockEntity blockEntity : data.blockEntities.values())
                if (blockEntity instanceof GameEventListener.Provider<?> provider) {
                    if (listeners == null) listeners = new ArrayList<>();
                    listeners.add(provider.getListener());
                }
            if (listeners == null) continue;
            Vec3 gridPoint = KontraRay.worldPointToGrid(id, data, worldPos);
            if (gridPoint == null) continue;
            List<GameEventListener> heard = listeners;
            KontraGridContext.run(data.grid(id), () -> {
                for (GameEventListener listener : heard) {
                    var at = listener.getListenerSource().getPosition(level);
                    if (at.isEmpty()) continue;
                    int radius = listener.getListenerRadius();
                    if (BlockPos.containing(at.get()).distSqr(BlockPos.containing(gridPoint)) > radius * radius) continue;
                    listener.handleGameEvent(level, event, context, gridPoint);
                }
            });
        }
    }
}
