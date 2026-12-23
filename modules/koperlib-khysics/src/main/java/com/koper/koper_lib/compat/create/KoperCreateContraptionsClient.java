package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.kender.KenderClientState;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

@Environment(EnvType.CLIENT)
final class KoperCreateContraptionsClient {
    private KoperCreateContraptionsClient() {}

    static Vec3 mapSetPos(Entity entity, KoperCreateContraptionAccess access,
            double x, double y, double z) {
        Vec3 out = mapSetPosImpl(entity, access, x, y, z);
        if (DEBUG_JUMPS && entity.position().distanceTo(out) > 5 && JUMPS.incrementAndGet() <= 6)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KhysicsCreate] client child {} jumps {} -> {} (input {},{},{} anchor {} parent {})",
                entity.getId(), entity.position(), out, x, y, z, access.koperlib$logicalAnchor(), access.koperlib$parentBody(),
                new Throwable("jump"));
        return out;
    }

    static final boolean DEBUG_JUMPS = Boolean.getBoolean("koperlib.khysics.trace");
    private static final java.util.concurrent.atomic.AtomicInteger JUMPS = new java.util.concurrent.atomic.AtomicInteger();

    private static Vec3 mapSetPosImpl(Entity entity, KoperCreateContraptionAccess access,
            double x, double y, double z) {
        KenderClientState.KontraRenderData grid = access.koperlib$parentBody() >= 0
            ? KenderClientState.getById(access.koperlib$parentBody()) : null;
        if (grid == null)
            grid = KenderClientState.getByLogical(BlockPos.containing(x, y, z));
        if (grid == null) return new Vec3(x, y, z);
        if (!looksLogical(grid, x, y, z)) {
            // Create re-sets a controlled child to its own world position every client tick. That
            // position came from last tick's pose, so re-deriving the anchor from it against this
            // tick's pose dragged the child backwards by the body's travel, tick after tick (22 blocks
            // behind in the create-motion scene). A bound child keeps its anchor; only grid-space
            // positions from its controller move it.
            if (access.koperlib$parentBody() == grid.id && access.koperlib$logicalAnchor() != null) {
                double[] world = KenderClientState.boundGridPointToWorld(grid,
                    access.koperlib$logicalAnchor().x, access.koperlib$logicalAnchor().y, access.koperlib$logicalAnchor().z);
                return world != null ? new Vec3(world[0], world[1], world[2]) : new Vec3(x, y, z);
            }
            if (access.koperlib$parentBody() == grid.id) {
                double[] logical = KenderClientState.worldPointToBoundGrid(grid, x, y, z);
                if (logical != null)
                    access.koperlib$logicalAnchor(new Vec3(logical[0], logical[1], logical[2]));
            }
            return new Vec3(x, y, z);
        }
        access.koperlib$parentBody(grid.id);
        access.koperlib$logicalAnchor(new Vec3(x, y, z));
        double[] world = KenderClientState.boundGridPointToWorld(grid, x, y, z);
        return world != null ? new Vec3(world[0], world[1], world[2]) : new Vec3(x, y, z);
    }

    static boolean applyControllerFrame(KoperCreateContraptionAccess access, BlockPos controller, Vec3 anchor) {
        KenderClientState.KontraRenderData grid = findGrid(controller);
        if (grid == null) return false;
        BlockPos previous = access.koperlib$controllerPos();
        if (previous != null) access.koperlib$remapController(previous, controller);
        access.koperlib$parentBody(grid.id);
        access.koperlib$logicalAnchor(anchor);
        return true;
    }

    static void bindController(Entity entity, KoperCreateContraptionAccess access, BlockPos controller) {
        KenderClientState.KontraRenderData grid = findGrid(controller);
        if (grid == null || access.koperlib$parentBody() == grid.id
                && access.koperlib$logicalAnchor() != null) return;
        double[] logical = KenderClientState.worldPointToBoundGrid(grid,
            entity.getX(), entity.getY(), entity.getZ());
        access.koperlib$parentBody(grid.id);
        if (logical != null)
            access.koperlib$logicalAnchor(new Vec3(logical[0], logical[1], logical[2]));
    }

    static Vec3 gridPointToWorld(Vec3 position) {
        KenderClientState.KontraRenderData grid = findGrid(BlockPos.containing(position));
        if (grid == null) return position;
        double[] world = KenderClientState.boundGridPointToWorld(grid, position.x, position.y, position.z);
        return world == null ? position : new Vec3(world[0], world[1], world[2]);
    }

    static boolean bindTrack(Entity entity, KoperCreateContraptionAccess access, BlockPos probe) {
        KenderClientState.KontraRenderData grid = findGrid(probe);
        if (grid == null) return false;
        if (access.koperlib$parentBody() == grid.id
                && access.koperlib$logicalAnchor() != null) return true;
        Vec3 current = entity.position();
        access.koperlib$parentBody(grid.id);
        if (looksLogical(grid, current.x, current.y, current.z)) {
            access.koperlib$logicalAnchor(current);
        } else {
            double[] logical = KenderClientState.worldPointToBoundGrid(
                grid, current.x, current.y, current.z);
            if (logical != null)
                access.koperlib$logicalAnchor(new Vec3(logical[0], logical[1], logical[2]));
        }
        return access.koperlib$logicalAnchor() != null;
    }

    static Vec3 follow(KoperCreateContraptionAccess access) {
        KenderClientState.KontraRenderData grid =
            KenderClientState.getById(access.koperlib$parentBody());
        Vec3 logical = access.koperlib$logicalAnchor();
        if (grid == null || logical == null) return null;
        double[] world = KenderClientState.boundGridPointToWorld(
            grid, logical.x, logical.y, logical.z);
        return world != null ? new Vec3(world[0], world[1], world[2]) : null;
    }

    // where the child must be drawn (body's render pose) minus where vanilla's tick lerp draws it
    static Vec3 renderCorrection(KoperCreateContraptionAccess access, Entity entity, float partialTick, long nowNs) {
        KenderClientState.KontraRenderData grid = KenderClientState.getById(access.koperlib$parentBody());
        Vec3 logical = access.koperlib$logicalAnchor();
        if (grid == null || logical == null) return Vec3.ZERO;
        // the body's pose is smooth but the anchor steps once a tick. a train rolling along a deck drew its
        // blocks jumping 20 times a second while its bogeys, drawn on their own, rolled smoothly
        Vec3 previous = access.koperlib$previousAnchor();
        if (previous != null && previous.distanceToSqr(logical) < 64) logical = previous.lerp(logical, partialTick);
        double[] want = KenderClientState.boundGridPointToRender(grid, logical.x, logical.y, logical.z, nowNs);
        if (want == null) return Vec3.ZERO;
        Vec3 drawn = entity.getPosition(partialTick);
        return new Vec3(want[0] - drawn.x, want[1] - drawn.y, want[2] - drawn.z);
    }

    static float[] parentRotation(KoperCreateContraptionAccess access) {
        KenderClientState.KontraRenderData grid =
            KenderClientState.getById(access.koperlib$parentBody());
        return grid != null ? KenderClientState.renderRot(grid, System.nanoTime()) : null;
    }

    static Vec3 logicalPointToWorld(KoperCreateContraptionAccess access, Vec3 logical) {
        KenderClientState.KontraRenderData grid =
            KenderClientState.getById(access.koperlib$parentBody());
        if (grid == null) return logical;
        double[] world = KenderClientState.boundGridPointToWorld(
            grid, logical.x, logical.y, logical.z);
        return world == null ? logical : new Vec3(world[0], world[1], world[2]);
    }

    private static KenderClientState.KontraRenderData findGrid(BlockPos pos) {
        KenderClientState.KontraRenderData grid = KenderClientState.getByLogical(pos);
        if (grid != null) return grid;
        for (var direction : net.minecraft.core.Direction.values()) {
            grid = KenderClientState.getByLogical(pos.relative(direction));
            if (grid != null) return grid;
        }
        return null;
    }

    private static boolean looksLogical(KenderClientState.KontraRenderData grid,
            double x, double y, double z) {
        return Math.abs(x - grid.gridAnchor.getX()) < 500
            && Math.abs(y - grid.gridAnchor.getY()) < 2048
            && Math.abs(z - grid.gridAnchor.getZ()) < 500;
    }
}
