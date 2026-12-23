package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.coremod.KoperCore;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.zurrtum.create.content.redstone.link.IRedstoneLinkable;
import com.zurrtum.create.content.redstone.link.ServerLinkBehaviour;
import com.zurrtum.create.infrastructure.config.AllConfigs;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.phys.Vec3;

import java.util.function.Supplier;

public final class KoperCreateRedstoneLinks {
    private KoperCreateRedstoneLinks() {}

    public static boolean belongsTo(LevelAccessor level, IRedstoneLinkable link) {
        return !(link instanceof ServerLinkBehaviour behaviour) || behaviour.getLevel() == level;
    }

    private static KontraGrid grid(LevelAccessor level, IRedstoneLinkable link) {
        return level instanceof ServerLevel server && link instanceof ServerLinkBehaviour
            && belongsTo(level, link) ? KoperPhys.gridAtLogicalExact(server, link.getLocation()) : null;
    }

    public static <T> T inFrame(LevelAccessor level, IRedstoneLinkable link, Supplier<T> action) {
        KontraGrid grid = grid(level, link);
        return KontraGridContext.active() == grid ? action.get() : KontraGridContext.call(grid, action);
    }

    public static Boolean withinRange(LevelAccessor level, IRedstoneLinkable from, IRedstoneLinkable to) {
        if (!belongsTo(level, from) || !belongsTo(level, to)) return false;
        if (from == to) return null;
        KontraGrid fromGrid = grid(level, from);
        KontraGrid toGrid = grid(level, to);
        if (fromGrid == null && toGrid == null) return null;
        double range = AllConfigs.server().logistics.linkRange.get();
        return point(from, fromGrid).distanceToSqr(point(to, toGrid)) < range * range;
    }

    private static Vec3 point(IRedstoneLinkable link, KontraGrid grid) {
        var pos = link.getLocation();
        if (grid == null) return Vec3.atCenterOf(pos);
        float[] point = KoperPhys.boundGridPointToWorld(grid, pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5);
        if (point == null || !Float.isFinite(point[0]) || !Float.isFinite(point[1]) || !Float.isFinite(point[2])) {
            var failure = new IllegalStateException("Create redstone link has no finite pose for body " + grid.kontraId());
            KoperCore.LOGGER.error("[KhysicsCreate] Cannot resolve redstone link range at {}", pos, failure);
            throw failure;
        }
        return new Vec3(point[0], point[1], point[2]);
    }
}
