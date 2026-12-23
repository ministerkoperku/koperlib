package com.koper.koper_lib.physics.query;

import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.shape.KhysShapeCache;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.util.List;

/**
 * A segment against the blocks of every body in a level, at the pose the body has now.
 *
 * The world projection answers "which block is in this world cell", which is one block per cell and
 * axis aligned. A ray stopped by it ends on a cell face, up to half a block off the real surface of a
 * turned body, and may name a neighbour of the block it really hit. This walks the body's own cells.
 */
public final class KontraRay {
    private KontraRay() {}

    /**
     * A hit on a body block. The world-space fields are what vanilla callers read; {@link #gridHit}
     * is the same hit in the body's grid, for code that runs in the grid context.
     */
    public static final class Hit extends BlockHitResult {
        private final long kontraId;
        private final BlockPos local;
        private final BlockState state;
        private final BlockHitResult gridHit;
        private final Vec3 bodyPoint;

        Hit(Vec3 worldPoint, Direction worldFace, BlockPos worldCell, long kontraId, BlockPos local,
            BlockState state, BlockHitResult gridHit, Vec3 bodyPoint) {
            super(worldPoint, worldFace, worldCell, false);
            this.kontraId = kontraId;
            this.local = local;
            this.state = state;
            this.gridHit = gridHit;
            this.bodyPoint = bodyPoint;
        }

        public long kontraId() { return kontraId; }
        public BlockPos local() { return local; }
        public BlockState state() { return state; }
        /** Position, face and location in the body's grid coordinates. */
        public BlockHitResult gridHit() { return gridHit; }
        /** The hit point in the body frame: centroid at the origin, unrotated. */
        public Vec3 bodyPoint() { return bodyPoint; }
    }

    /** Nearest body block the segment enters, or null. Blocks without a collision box are skipped. */
    public static Hit clip(ServerLevel level, Vec3 from, Vec3 to) {
        var bodies = KoperPhys.all();
        if (bodies.isEmpty()) return null;
        String levelKey = KoperPhys.levelKey(level);
        Hit best = null;
        double bestDistance = from.distanceToSqr(to);
        for (var e : bodies.entrySet()) {
            KontraEntry data = e.getValue();
            if (!data.levelKey().equals(levelKey) || data.blocks.isEmpty()) continue;
            long id = e.getKey();
            float[] pos = KoperPhys.getCachedPos(id), rot = KoperPhys.getCachedRot(id);
            if (pos == null || rot == null) continue;
            if (!nearSegment(from, to, pos, data.cachedRadius + 1.0)) continue;
            Hit hit = clipBody(id, data, pos, rot, from, to);
            if (hit == null) continue;
            double distance = from.distanceToSqr(hit.getLocation());
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = hit;
            }
        }
        return best;
    }

    private static boolean nearSegment(Vec3 from, Vec3 to, float[] centre, double radius) {
        Vec3 c = new Vec3(centre[0], centre[1], centre[2]);
        Vec3 d = to.subtract(from);
        double length = d.lengthSqr();
        double t = length < 1e-12 ? 0 : Math.max(0, Math.min(1, c.subtract(from).dot(d) / length));
        return from.add(d.scale(t)).distanceToSqr(c) <= radius * radius;
    }

    private static Hit clipBody(long id, KontraEntry data, float[] pos, float[] rot, Vec3 from, Vec3 to) {
        // a block's offset is its local key plus one shift per body: the fraction its centroid had
        var any = data.blockOffsets.entrySet().iterator();
        if (!any.hasNext()) return null;
        var first = any.next();
        double sx = first.getValue()[0] - first.getKey().getX();
        double sy = first.getValue()[1] - first.getKey().getY();
        double sz = first.getValue()[2] - first.getKey().getZ();
        Quaterniond q = new Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize();
        // cell space: the block with local key k fills [k, k + 1]
        Vec3 a = toCells(q, pos, from, sx, sy, sz);
        Vec3 b = toCells(q, pos, to, sx, sy, sz);
        BlockHitResult cellHit = BlockGetter.traverseBlocks(a, b, data, (entry, cell) -> {
            BlockState state = entry.blocks.get(cell);
            if (state == null || state.isAir()) return null;
            List<AABB> boxes = KhysShapeCache.get(state, entry.localData.get(cell));
            if (boxes == null || boxes.isEmpty()) return null;
            return AABB.clip(boxes, a, b, cell);
        }, entry -> null);
        if (cellHit == null) return null;

        BlockPos local = cellHit.getBlockPos().immutable();
        BlockState state = data.blocks.get(local);
        Vec3 p = cellHit.getLocation();
        Vec3 bodyPoint = new Vec3(p.x - 0.5 + sx, p.y - 0.5 + sy, p.z - 0.5 + sz);
        Vector3d world = q.transform(new Vector3d(bodyPoint.x, bodyPoint.y, bodyPoint.z)).add(pos[0], pos[1], pos[2]);
        Direction localFace = cellHit.getDirection();
        Vector3d normal = q.transform(new Vector3d(localFace.getStepX(), localFace.getStepY(), localFace.getStepZ()));
        Direction worldFace = Direction.getApproximateNearest(normal.x, normal.y, normal.z);
        Vector3d centre = q.transform(new Vector3d(local.getX() + sx, local.getY() + sy, local.getZ() + sz))
            .add(pos[0], pos[1], pos[2]);
        KontraGrid grid = data.grid(id);
        BlockPos anchor = grid.anchor();
        BlockHitResult gridHit = new BlockHitResult(new Vec3(anchor.getX() + p.x, anchor.getY() + p.y, anchor.getZ() + p.z),
            localFace, grid.toGrid(local), false);
        return new Hit(new Vec3(world.x, world.y, world.z), worldFace, BlockPos.containing(centre.x, centre.y, centre.z),
            id, local, state, gridHit, bodyPoint);
    }

    private static Vec3 toCells(Quaterniond q, float[] pos, Vec3 world, double sx, double sy, double sz) {
        Vector3d local = q.transformInverse(new Vector3d(world.x - pos[0], world.y - pos[1], world.z - pos[2]));
        return new Vec3(local.x - sx + 0.5, local.y - sy + 0.5, local.z - sz + 0.5);
    }

    /** A point of the body frame at the pose the body has now, or null when the body is gone. */
    public static Vec3 bodyPointToWorld(long kontraId, Vec3 bodyPoint) {
        float[] pos = KoperPhys.getCachedPos(kontraId), rot = KoperPhys.getCachedRot(kontraId);
        if (pos == null || rot == null) return null;
        Vector3d world = new Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize()
            .transform(new Vector3d(bodyPoint.x, bodyPoint.y, bodyPoint.z)).add(pos[0], pos[1], pos[2]);
        return new Vec3(world.x, world.y, world.z);
    }

    /**
     * A point in a body's grid (a block on the body reading its own position) where it is in the world
     * now. Null when the point is not in a body grid, or when that body has no pose. Server side only:
     * the client keeps its own copy of each body and answers its own questions there.
     */
    public static Vec3 gridPointToWorld(net.minecraft.world.level.Level level, Vec3 point) {
        if (!(level instanceof net.minecraft.server.level.ServerLevel server)) return null;
        net.minecraft.core.BlockPos cell = net.minecraft.core.BlockPos.containing(point);
        if (!KontraGrid.inGridRegion(cell)) return null;
        KontraGrid grid = com.koper.koper_lib.physics.KontraGridContext.active();
        if (grid == null || cell.distManhattan(grid.anchor()) > 3 * KontraGrid.MAX_LOCAL_EXTENT)
            grid = KoperPhys.gridAtLogical(server, cell);
        if (grid == null) return null;
        float[] local = grid.offsetForBoundGridPoint(point.x, point.y, point.z);
        return local == null ? null : bodyPointToWorld(grid.kontraId(), new Vec3(local[0], local[1], local[2]));
    }

    /** A world point in the coordinates of the body's grid, or null when the body has no pose or no blocks. */
    public static Vec3 worldPointToGrid(long kontraId, KontraEntry data, Vec3 point) {
        float[] pos = KoperPhys.getCachedPos(kontraId), rot = KoperPhys.getCachedRot(kontraId);
        var any = data.blockOffsets.entrySet().iterator();
        if (pos == null || rot == null || !any.hasNext()) return null;
        var first = any.next();
        Vec3 cells = toCells(new Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize(), pos, point,
            first.getValue()[0] - first.getKey().getX(), first.getValue()[1] - first.getKey().getY(),
            first.getValue()[2] - first.getKey().getZ());
        BlockPos anchor = KontraGrid.anchorOf(kontraId);
        return new Vec3(anchor.getX() + cells.x, anchor.getY() + cells.y, anchor.getZ() + cells.z);
    }

    /** A world point in the body frame, or null when the body is gone. */
    public static Vec3 worldPointToBody(long kontraId, Vec3 point) {
        float[] pos = KoperPhys.getCachedPos(kontraId), rot = KoperPhys.getCachedRot(kontraId);
        if (pos == null || rot == null) return null;
        Vector3d local = new Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize()
            .transformInverse(new Vector3d(point.x - pos[0], point.y - pos[1], point.z - pos[2]));
        return new Vec3(local.x, local.y, local.z);
    }

    /** A world direction in the body frame, or null when the body is gone. */
    public static Vec3 worldVectorToBody(long kontraId, Vec3 vector) {
        float[] rot = KoperPhys.getCachedRot(kontraId);
        if (rot == null) return null;
        Vector3d local = new Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize()
            .transformInverse(new Vector3d(vector.x, vector.y, vector.z));
        return new Vec3(local.x, local.y, local.z);
    }

    /** A body-frame direction in the world, or null when the body is gone. */
    public static Vec3 bodyVectorToWorld(long kontraId, Vec3 vector) {
        float[] rot = KoperPhys.getCachedRot(kontraId);
        if (rot == null) return null;
        Vector3d world = new Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize()
            .transform(new Vector3d(vector.x, vector.y, vector.z));
        return new Vec3(world.x, world.y, world.z);
    }
}
