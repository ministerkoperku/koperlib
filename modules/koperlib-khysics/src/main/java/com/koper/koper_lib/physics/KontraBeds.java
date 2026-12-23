package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

// a bed on a kontra lives at its grid address (anchor + local), which is what vanilla stores as the
// sleeping and respawn position. the address never moves, so it keeps pointing at the same bed while
// the body flies; every point vanilla derives from it (where to lie, where to stand up, where to
// respawn) is grid space and has to go through the body's current pose before an entity is put there.
public final class KontraBeds {
    // the client grid copy lives in client-only classes; KoperKhysicsClient installs the mapper
    public interface Mapper { double[] toWorld(BlockPos bed, double x, double y, double z); }
    public static volatile Mapper CLIENT = null;

    private KontraBeds() {}

    public static boolean onGrid(BlockPos bed) {
        return bed != null && KontraGrid.inGridRegion(bed);
    }

    public static Vec3 toWorld(Level level, BlockPos bed, double x, double y, double z) {
        if (!onGrid(bed)) return null;
        double[] world;
        if (level instanceof ServerLevel server) {
            KontraGrid grid = KoperPhys.gridAtLogicalExact(server, bed);
            float[] point = grid != null ? KoperPhys.boundGridPointToWorld(grid, x, y, z) : null;
            world = point != null ? new double[]{point[0], point[1], point[2]} : null;
        } else {
            Mapper mapper = CLIENT;
            world = mapper != null ? mapper.toWorld(bed, x, y, z) : null;
        }
        return world != null ? new Vec3(world[0], world[1], world[2]) : null;
    }

    public static Vec3 toWorld(Level level, BlockPos bed, Vec3 gridPoint) {
        return toWorld(level, bed, gridPoint.x, gridPoint.y, gridPoint.z);
    }

    public static Vec3 bottomCenter(Level level, BlockPos bed) {
        return toWorld(level, bed, bed.getX() + 0.5, bed.getY(), bed.getZ() + 0.5);
    }

    public static float yawLookingAt(Vec3 from, Vec3 target) {
        Vec3 look = target.subtract(from);
        return (float)net.minecraft.util.Mth.wrapDegrees(
            net.minecraft.util.Mth.atan2(look.z, look.x) * 180.0F / (float)Math.PI - 90.0);
    }
}
