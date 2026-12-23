package com.koper.koper_lib.physics.body;

import com.koper.koper_lib.physics.KhysBodyBuckets;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.shape.KhysShapeCache;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

// how a rope hangs, the same on the server and the client: a parabola as deep as its slack asks,
// in a few straight pieces. drawn, climbed and ridden by these joints, so what you see is what holds you
public final class KhysRopeShape {
    private KhysRopeShape() {}

    // pieces are about this long, at least 3 and at most 24 per rope
    static final double PIECE = 0.9;
    // clearance from solid block faces so the rope sits on top of terrain instead of z-fighting inside it
    static final double ROPE_RADIUS = 0.08;

    /** terrain push-out callback so rope collision stays testable without a Minecraft level */
    @FunctionalInterface
    public interface Surface {
        /** pushes p outside any solid collider with the given radius; returns true if p moved */
        boolean pushOut(Vector3d p, double radius);
    }

    /** client-side hook installed by KhysTethersClient to supply interpolated physics bodies */
    @FunctionalInterface
    public interface ClientBodyCollector {
        void collect(AABB bounds, long nowNanos, List<Surface> out);
    }

    public static volatile ClientBodyCollector CLIENT_BODIES;

    /** the joints of a rope from a to b this long */
    public static Vector3d[] shape(Vector3d a, Vector3d b, double length) {
        double span = a.distance(b);
        int pieces = (int) Math.max(3, Math.min(24, Math.ceil(span / PIECE)));
        // a parabola of depth s over a span d is about d + 8s^2/(3d) long; a taut rope still hangs a hair
        double slack = Math.max(0, length - span);
        double sag = Math.sqrt(3 * Math.max(span, 0.25) * slack / 8) + span * 0.01;
        Vector3d[] points = new Vector3d[pieces + 1];
        for (int i = 0; i <= pieces; i++) {
            double t = (double) i / pieces;
            points[i] = new Vector3d(a).lerp(b, t).sub(0, sag * 4 * t * (1 - t), 0);
        }
        return points;
    }

    /** the joints of a rope from a to b this long, pushed out of solid terrain */
    public static Vector3d[] shape(Vector3d a, Vector3d b, double length, Surface terrain) {
        Vector3d[] points = shape(a, b, length);
        if (terrain == null || points.length <= 2) return points;
        int n = points.length;
        double segLen = Math.max(a.distance(b), length) / (n - 1);
        Vector3d mid = new Vector3d();
        Vector3d midBefore = new Vector3d();
        for (int iter = 0; iter < 4; iter++) {
            boolean anyHit = false;
            for (int i = 1; i < n - 1; i++) {
                if (terrain.pushOut(points[i], ROPE_RADIUS)) anyHit = true;
            }
            if (pushOutMidpoints(points, terrain, mid, midBefore)) anyHit = true;
            if (!anyHit && iter == 0) return points;
            // relax segment lengths so pushed-up slack spreads naturally instead of stretching
            for (int i = 0; i + 1 < n; i++) {
                Vector3d p0 = points[i], p1 = points[i + 1];
                double dx = p1.x - p0.x, dy = p1.y - p0.y, dz = p1.z - p0.z;
                double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (d <= segLen || d < 1e-9) continue;
                double diff = (d - segLen) / d;
                if (i == 0) {
                    p1.sub(dx * diff, dy * diff, dz * diff);
                } else if (i + 1 == n - 1) {
                    p0.add(dx * diff, dy * diff, dz * diff);
                } else {
                    double half = diff * 0.5;
                    p0.add(dx * half, dy * half, dz * half);
                    p1.sub(dx * half, dy * half, dz * half);
                }
            }
        }
        for (int i = 1; i < n - 1; i++) terrain.pushOut(points[i], ROPE_RADIUS);
        pushOutMidpoints(points, terrain, mid, midBefore);
        return points;
    }

    private static boolean pushOutMidpoints(Vector3d[] points, Surface terrain, Vector3d mid, Vector3d midBefore) {
        int n = points.length;
        boolean hit = false;
        for (int i = 0; i + 1 < n; i++) {
            mid.set(points[i]).add(points[i + 1]).mul(0.5);
            midBefore.set(mid);
            if (terrain.pushOut(mid, ROPE_RADIUS)) {
                double px = mid.x - midBefore.x;
                double py = mid.y - midBefore.y;
                double pz = mid.z - midBefore.z;
                if (i > 0 && i + 1 < n - 1) {
                    points[i].add(px * 0.5, py * 0.5, pz * 0.5);
                    points[i + 1].add(px * 0.5, py * 0.5, pz * 0.5);
                } else if (i > 0) {
                    points[i].add(px, py, pz);
                } else if (i + 1 < n - 1) {
                    points[i + 1].add(px, py, pz);
                }
                hit = true;
            }
        }
        return hit;
    }

    /** the joints of a rope in a Minecraft level, colliding with terrain, physics bodies and mobs */
    public static Vector3d[] shape(Level level, Vector3d a, Vector3d b, double length) {
        if (level == null) return shape(a, b, length);
        double span = a.distance(b);
        double slack = Math.max(0, length - span);
        double sag = Math.sqrt(3 * Math.max(span, 0.25) * slack / 8) + span * 0.01;
        AABB bounds = new AABB(
            Math.min(a.x, b.x) - 1.0, Math.min(a.y, b.y) - sag - 1.0, Math.min(a.z, b.z) - 1.0,
            Math.max(a.x, b.x) + 1.0, Math.max(a.y, b.y) + 1.0, Math.max(a.z, b.z) + 1.0);
        return shape(a, b, length, levelSurface(level, bounds, System.nanoTime(), climbed(a, b)));
    }

    /** builds a per-step surface covering terrain blocks, nearby physics bodies, and colliding entities */
    public static Surface levelSurface(Level level, AABB bounds, long nowNanos) {
        return levelSurface(level, bounds, nowNanos, false);
    }

    static Surface levelSurface(Level level, AABB bounds, long nowNanos, boolean climbed) {
        List<AABB> entityBoxes = collectEntityBoxes(level, bounds, climbed);
        List<Surface> bodySurfaces = new ArrayList<>();
        if (level instanceof ServerLevel serverLevel) {
            collectServerBodies(serverLevel, bounds, bodySurfaces);
        } else if (level.isClientSide()) {
            ClientBodyCollector collector = CLIENT_BODIES;
            if (collector != null) collector.collect(bounds, nowNanos, bodySurfaces);
        }
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos above = new BlockPos.MutableBlockPos();
        return (p, radius) -> {
            boolean moved = pushOutOfLevel(level, cursor, above, p, radius);
            for (int i = 0; i < bodySurfaces.size(); i++) {
                if (bodySurfaces.get(i).pushOut(p, radius)) moved = true;
            }
            for (int i = 0; i < entityBoxes.size(); i++) {
                if (pushOutOfBox(p, radius, entityBoxes.get(i))) moved = true;
            }
            return moved;
        };
    }

    static boolean collidesWithRope(Entity entity) {
        if (entity == null || entity.isRemoved() || !entity.isAlive() || entity.isSpectator()) return false;
        if (entity instanceof ArmorStand stand && stand.isMarker()) return false;
        if (!(entity instanceof LivingEntity) && !entity.canBeCollidedWith(null)) return false;
        AABB bb = entity.getBoundingBox();
        return bb.getXsize() > 0.01 && bb.getYsize() > 0.01 && bb.getZsize() > 0.01;
    }

    /** strung steep enough that players climb it instead of walking into it */
    static boolean climbed(Vector3d a, Vector3d b) {
        return Math.abs(a.y - b.y) > a.distance(b) * KhysRopeMoves.STEEP;
    }

    // client: the player who climbs or rides a rope right now
    static volatile Predicate<Entity> holder = entity -> false;

    // a player on a rope must not push it: the climber walked the rope three blocks away from its anchors,
    // and it sprang back out of their hands the moment they stopped
    private static List<AABB> collectEntityBoxes(Level level, AABB bounds, boolean climbed) {
        List<Entity> entities = level.getEntities((Entity) null, bounds, entity -> collidesWithRope(entity)
            && !(entity instanceof Player && (climbed || holder.test(entity))));
        if (entities.isEmpty()) return List.of();
        List<AABB> boxes = new ArrayList<>(entities.size());
        for (int i = 0; i < entities.size(); i++) {
            boxes.add(entities.get(i).getBoundingBox());
        }
        return boxes;
    }

    private static void collectServerBodies(ServerLevel level, AABB bounds, List<Surface> out) {
        if (KoperPhys.all().isEmpty()) return;
        String levelKey = KoperPhys.levelKey(level);
        double cx = (bounds.minX + bounds.maxX) * 0.5;
        double cy = (bounds.minY + bounds.maxY) * 0.5;
        double cz = (bounds.minZ + bounds.maxZ) * 0.5;
        double reach = Math.sqrt(
            bounds.getXsize() * bounds.getXsize()
            + bounds.getYsize() * bounds.getYsize()
            + bounds.getZsize() * bounds.getZsize()) * 0.5 + 1.0;
        KhysBodyBuckets.forEachNear(level, cx, cy, cz, reach, (id, data) -> {
            if (data.blocks.isEmpty() || data.blockOffsets.isEmpty() || !levelKey.equals(data.levelKey())) return true;
            float[] pos = KoperPhys.getCachedPos(id), rot = KoperPhys.getCachedRot(id);
            if (pos == null || rot == null) return true;
            double radius = data.cachedRadius + 1.0;
            if (!sphereIntersectsAabb(pos[0], pos[1], pos[2], radius, bounds)) return true;
            var any = data.blockOffsets.entrySet().iterator();
            if (!any.hasNext()) return true;
            var first = any.next();
            double sx = first.getValue()[0] - first.getKey().getX();
            double sy = first.getValue()[1] - first.getKey().getY();
            double sz = first.getValue()[2] - first.getKey().getZ();
            out.add(bodySurface(pos, rot, radius, sx, sy, sz, cell -> {
                BlockState state = data.blocks.get(cell);
                return state == null || state.isAir() ? null : KhysShapeCache.get(state, data.localData.get(cell));
            }));
            return true;
        });
    }

    static boolean sphereIntersectsAabb(double sx, double sy, double sz, double r, AABB box) {
        double dx = sx < box.minX ? box.minX - sx : (sx > box.maxX ? sx - box.maxX : 0.0);
        double dy = sy < box.minY ? box.minY - sy : (sy > box.maxY ? sy - box.maxY : 0.0);
        double dz = sz < box.minZ ? box.minZ - sz : (sz > box.maxZ ? sz - box.maxZ : 0.0);
        return dx * dx + dy * dy + dz * dz <= r * r;
    }

    /** pushes a point out of a single oriented physics body described by its cell collision boxes */
    public static Surface bodySurface(float[] pos, float[] rot, double boundingRadius,
                                      double sx, double sy, double sz,
                                      Function<BlockPos, List<AABB>> boxesAt) {
        double px = pos[0], py = pos[1], pz = pos[2];
        double norm = Math.sqrt((double) rot[0] * rot[0] + (double) rot[1] * rot[1]
            + (double) rot[2] * rot[2] + (double) rot[3] * rot[3]);
        if (!Double.isFinite(norm) || norm < 1e-12) return (p, r) -> false;
        Quaterniond q = new Quaterniond(rot[0] / norm, rot[1] / norm, rot[2] / norm, rot[3] / norm);
        boolean upright = q.transform(new Vector3d(0, 1, 0)).y > 0.5;
        Vector3d local = new Vector3d();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos neighbor = new BlockPos.MutableBlockPos();
        return (p, radius) -> {
            double dx = p.x - px, dy = p.y - py, dz = p.z - pz;
            double far = boundingRadius + radius;
            if (dx * dx + dy * dy + dz * dz > far * far) return false;
            q.transformInverse(local.set(dx, dy, dz));
            double cx = local.x - sx + 0.5;
            double cy = local.y - sy + 0.5;
            double cz = local.z - sz + 0.5;
            int x0 = (int) Math.floor(cx - radius), x1 = (int) Math.floor(cx + radius);
            int y0 = (int) Math.floor(cy - radius), y1 = (int) Math.floor(cy + radius);
            int z0 = (int) Math.floor(cz - radius), z1 = (int) Math.floor(cz + radius);
            boolean moved = false;
            for (int bx = x0; bx <= x1; bx++) {
                for (int by = y0; by <= y1; by++) {
                    for (int bz = z0; bz <= z1; bz++) {
                        List<AABB> boxes = boxesAt.apply(cursor.set(bx, by, bz));
                        if (boxes == null || boxes.isEmpty()) continue;
                        for (int i = 0; i < boxes.size(); i++) {
                            AABB box = boxes.get(i);
                            double minX = bx + box.minX - radius, maxX = bx + box.maxX + radius;
                            double minY = by + box.minY - radius, maxY = by + box.maxY + radius;
                            double minZ = bz + box.minZ - radius, maxZ = bz + box.maxZ + radius;
                            if (cx <= minX || cx >= maxX || cy <= minY || cy >= maxY || cz <= minZ || cz >= maxZ) continue;
                            boolean openNegX = isCellOpen(boxesAt, neighbor.set(bx - 1, by, bz));
                            boolean openPosX = isCellOpen(boxesAt, neighbor.set(bx + 1, by, bz));
                            boolean openNegZ = isCellOpen(boxesAt, neighbor.set(bx, by, bz - 1));
                            boolean openPosZ = isCellOpen(boxesAt, neighbor.set(bx, by, bz + 1));
                            boolean openUp = isCellOpen(boxesAt, neighbor.set(bx, by + 1, bz));
                            boolean openDown = isCellOpen(boxesAt, neighbor.set(bx, by - 1, bz));

                            double penNegX = cx - minX, penPosX = maxX - cx;
                            double penNegZ = cz - minZ, penPosZ = maxZ - cz;
                            double penUp = maxY - cy, penDown = cy - minY;

                            // pick the shallowest open face so ropes drape on decks and wrap around hulls
                            double best = Double.POSITIVE_INFINITY;
                            int axis = -1;
                            if (openNegX && penNegX < best) { best = penNegX; axis = 0; }
                            if (openPosX && penPosX < best) { best = penPosX; axis = 1; }
                            if (openNegZ && penNegZ < best) { best = penNegZ; axis = 2; }
                            if (openPosZ && penPosZ < best) { best = penPosZ; axis = 3; }
                            if (openUp && penUp < best) { best = penUp; axis = 4; }
                            // on an upright deck, avoid pulling a deep top penetration downward through the floor
                            if (openDown && !(upright && openUp && penDown > 0.25 && penUp <= 0.8 + radius) && penDown < best) {
                                best = penDown;
                                axis = 5;
                            }
                            if (axis < 0) {
                                best = penNegX; axis = 0;
                                if (penPosX < best) { best = penPosX; axis = 1; }
                                if (penNegZ < best) { best = penNegZ; axis = 2; }
                                if (penPosZ < best) { best = penPosZ; axis = 3; }
                                if (penUp < best) { best = penUp; axis = 4; }
                                if (penDown < best) { axis = 5; }
                            }
                            switch (axis) {
                                case 0 -> cx = minX;
                                case 1 -> cx = maxX;
                                case 2 -> cz = minZ;
                                case 3 -> cz = maxZ;
                                case 4 -> cy = maxY;
                                default -> cy = minY;
                            }
                            moved = true;
                        }
                    }
                }
            }
            if (moved) {
                local.set(cx + sx - 0.5, cy + sy - 0.5, cz + sz - 0.5);
                q.transform(local);
                p.set(local.x + px, local.y + py, local.z + pz);
            }
            return moved;
        };
    }

    private static boolean isCellOpen(Function<BlockPos, List<AABB>> boxesAt, BlockPos.MutableBlockPos pos) {
        List<AABB> boxes = boxesAt.apply(pos);
        return boxes == null || boxes.isEmpty();
    }

    /** pushes a point outside an axis-aligned box (used for mobs and colliding entities) */
    public static boolean pushOutOfBox(Vector3d p, double radius, AABB box) {
        double minX = box.minX - radius, maxX = box.maxX + radius;
        double minY = box.minY - radius, maxY = box.maxY + radius;
        double minZ = box.minZ - radius, maxZ = box.maxZ + radius;
        if (p.x <= minX || p.x >= maxX || p.y <= minY || p.y >= maxY || p.z <= minZ || p.z >= maxZ) return false;
        double penNegX = p.x - minX, penPosX = maxX - p.x;
        double penNegZ = p.z - minZ, penPosZ = maxZ - p.z;
        double penUp = maxY - p.y, penDown = p.y - minY;
        double best = penNegX;
        int axis = 0;
        if (penPosX < best) { best = penPosX; axis = 1; }
        if (penNegZ < best) { best = penNegZ; axis = 2; }
        if (penPosZ < best) { best = penPosZ; axis = 3; }
        if (penUp < best) { best = penUp; axis = 4; }
        if (penDown < best) { axis = 5; }
        switch (axis) {
            case 0 -> p.x = minX;
            case 1 -> p.x = maxX;
            case 2 -> p.z = minZ;
            case 3 -> p.z = maxZ;
            case 4 -> p.y = maxY;
            default -> p.y = minY;
        }
        return true;
    }

    static boolean pushOutOfLevel(Level level, BlockPos.MutableBlockPos cursor,
                                  BlockPos.MutableBlockPos above, Vector3d p, double radius) {
        int x0 = (int) Math.floor(p.x - radius), x1 = (int) Math.floor(p.x + radius);
        int y0 = (int) Math.floor(p.y - radius), y1 = (int) Math.floor(p.y + radius);
        int z0 = (int) Math.floor(p.z - radius), z1 = (int) Math.floor(p.z + radius);
        boolean moved = false;
        for (int bx = x0; bx <= x1; bx++) {
            for (int by = y0; by <= y1; by++) {
                for (int bz = z0; bz <= z1; bz++) {
                    cursor.set(bx, by, bz);
                    if (!level.isLoaded(cursor)) continue;
                    VoxelShape shape = level.getBlockState(cursor).getCollisionShape(level, cursor);
                    if (shape.isEmpty()) continue;
                    boolean openAbove = level.getBlockState(above.set(bx, by + 1, bz)).getCollisionShape(level, above).isEmpty();
                    for (AABB box : shape.toAabbs()) {
                        double minX = bx + box.minX - radius, maxX = bx + box.maxX + radius;
                        double minY = by + box.minY - radius, maxY = by + box.maxY + radius;
                        double minZ = bz + box.minZ - radius, maxZ = bz + box.maxZ + radius;
                        if (p.x <= minX || p.x >= maxX || p.y <= minY || p.y >= maxY || p.z <= minZ || p.z >= maxZ) continue;
                        double penUp = maxY - p.y;
                        double penDown = p.y - minY;
                        double penNegX = p.x - minX, penPosX = maxX - p.x;
                        double penNegZ = p.z - minZ, penPosZ = maxZ - p.z;
                        // prefer lifting onto the top face when the block above is open so ropes drape over terrain
                        if (openAbove && penUp <= 1.0 + radius) {
                            p.y = maxY;
                            moved = true;
                            continue;
                        }
                        double best = penNegX;
                        int axis = 0;
                        if (penPosX < best) { best = penPosX; axis = 1; }
                        if (penNegZ < best) { best = penNegZ; axis = 2; }
                        if (penPosZ < best) { best = penPosZ; axis = 3; }
                        if (penUp < best) { best = penUp; axis = 4; }
                        if (penDown < best) { axis = 5; }
                        switch (axis) {
                            case 0 -> p.x = minX;
                            case 1 -> p.x = maxX;
                            case 2 -> p.z = minZ;
                            case 3 -> p.z = maxZ;
                            case 4 -> p.y = maxY;
                            default -> p.y = minY;
                        }
                        moved = true;
                    }
                }
            }
        }
        return moved;
    }

    /** drops nearly-collinear interior joints for a lower-poly polyline while keeping bends and ends */
    public static Vector3d[] simplify(Vector3d[] points, double maxStraightCos, int maxPieces) {
        if (points.length <= 3) return points;
        List<Vector3d> kept = new ArrayList<>(points.length);
        kept.add(points[0]);
        Vector3d dPrev = new Vector3d(), dNext = new Vector3d();
        for (int i = 1; i < points.length - 1; i++) {
            Vector3d prev = kept.get(kept.size() - 1);
            dPrev.set(points[i]).sub(prev);
            dNext.set(points[i + 1]).sub(points[i]);
            double l1 = dPrev.length(), l2 = dNext.length();
            if (l1 < 1e-6 || l2 < 1e-6) continue;
            double cos = dPrev.dot(dNext) / (l1 * l2);
            if (cos < maxStraightCos) kept.add(points[i]);
        }
        kept.add(points[points.length - 1]);
        if (maxPieces >= 2 && kept.size() - 1 > maxPieces) {
            Vector3d[] reduced = new Vector3d[maxPieces + 1];
            reduced[0] = kept.get(0);
            reduced[maxPieces] = kept.get(kept.size() - 1);
            for (int i = 1; i < maxPieces; i++) {
                int idx = (int) Math.round((double) i * (kept.size() - 1) / maxPieces);
                reduced[i] = kept.get(idx);
            }
            return reduced;
        }
        return kept.toArray(new Vector3d[0]);
    }

    /** the rope's joints in the world right now, or null when an end is not loaded */
    public static Vector3d[] shape(KhysTethers.Tether tether) {
        double[] e = KhysTethers.ends(tether);
        return e == null ? null : shape(new Vector3d(e[0], e[1], e[2]), new Vector3d(e[3], e[4], e[5]), tether.length());
    }

    /** the rope's joints in the world right now with terrain collision, or null when an end is not loaded */
    public static Vector3d[] shape(Level level, KhysTethers.Tether tether) {
        double[] e = KhysTethers.ends(tether);
        return e == null ? null : shape(level, new Vector3d(e[0], e[1], e[2]), new Vector3d(e[3], e[4], e[5]), tether.length());
    }

    /** a point along a rope: the piece it is on, how far along that piece (0..1), and the distance along the whole rope */
    public record Spot(int piece, double t, double along, Vector3d point, double distance) {}

    public static double length(Vector3d[] points) {
        double total = 0;
        for (int i = 0; i + 1 < points.length; i++) total += points[i].distance(points[i + 1]);
        return total;
    }

    /** the point of the rope nearest to p */
    public static Spot nearest(Vector3d[] points, Vector3d p) {
        Spot best = null;
        double along = 0;
        for (int i = 0; i + 1 < points.length; i++) {
            Vector3d a = points[i], b = points[i + 1];
            Vector3d ab = new Vector3d(b).sub(a);
            double len2 = ab.lengthSquared();
            double t = len2 < 1e-9 ? 0 : Math.max(0, Math.min(1, new Vector3d(p).sub(a).dot(ab) / len2));
            Vector3d q = new Vector3d(a).fma(t, ab);
            double d = q.distance(p);
            if (best == null || d < best.distance()) best = new Spot(i, t, along + t * Math.sqrt(len2), q, d);
            along += Math.sqrt(len2);
        }
        return best;
    }

    /** the point at this distance along the rope, clamped to its ends */
    public static Vector3d at(Vector3d[] points, double along) {
        if (along <= 0) return new Vector3d(points[0]);
        for (int i = 0; i + 1 < points.length; i++) {
            double len = points[i].distance(points[i + 1]);
            if (along <= len) return new Vector3d(points[i]).lerp(points[i + 1], len < 1e-9 ? 0 : along / len);
            along -= len;
        }
        return new Vector3d(points[points.length - 1]);
    }

    /** the rope's direction (unit) at this distance along it */
    public static Vector3d tangent(Vector3d[] points, double along) {
        for (int i = 0; i + 1 < points.length; i++) {
            double len = points[i].distance(points[i + 1]);
            if (along <= len || i + 2 == points.length) {
                Vector3d d = new Vector3d(points[i + 1]).sub(points[i]);
                return d.lengthSquared() < 1e-12 ? new Vector3d(1, 0, 0) : d.normalize();
            }
            along -= len;
        }
        return new Vector3d(1, 0, 0);
    }

    /** how near the line from eye along look (unit) passes the rope within reach: the rope spot, or null */
    public static Spot aimed(Vector3d[] points, Vector3d eye, Vector3d look, double reach, double within) {
        Spot best = null;
        double along = 0;
        int steps = 24;
        for (int i = 0; i + 1 < points.length; i++) {
            Vector3d a = points[i], b = points[i + 1];
            double len = a.distance(b);
            for (int k = 0; k <= steps; k++) {
                double t = (double) k / steps;
                Vector3d q = new Vector3d(a).lerp(b, t);
                Vector3d rel = new Vector3d(q).sub(eye);
                double ahead = rel.dot(look);
                if (ahead < 0 || ahead > reach) continue;
                double off = new Vector3d(rel).fma(-ahead, look).length();
                if (off > within) continue;
                if (best == null || off < best.distance()) best = new Spot(i, t, along + t * len, q, off);
            }
            along += len;
        }
        return best;
    }

    /** distance from p to the segment a..b */
    public static double segmentDistance(Vector3d a, Vector3d b, Vector3d p) {
        Vector3d ab = new Vector3d(b).sub(a);
        double len2 = ab.lengthSquared();
        double t = len2 < 1e-9 ? 0 : Math.max(0, Math.min(1, new Vector3d(p).sub(a).dot(ab) / len2));
        return new Vector3d(a).fma(t, ab).distance(p);
    }
}
