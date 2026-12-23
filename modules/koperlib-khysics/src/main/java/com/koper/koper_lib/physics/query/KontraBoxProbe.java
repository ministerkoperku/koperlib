package com.koper.koper_lib.physics.query;

import com.koper.koper_lib.physics.KontraEntityQuery;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.shape.KhysShapeCache;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * "Is there a body block in this world box", against the body's own cells at any pose. Vanilla's
 * collision queries only see bodies that rest on the world grid; whatever asks "does the player fit
 * here" got yes next to every other body.
 */
public final class KontraBoxProbe {
    private KontraBoxProbe() {}

    /** Set by the client: the same question against the bodies the client knows. */
    public static volatile Predicate<AABB> CLIENT = null;

    /**
     * Set by the client: the same, for the local player's own box, with the body that carries him. The
     * carry has already put him on that body's pose of this tick, while every other read during an
     * entity's tick sees the pose before it; asked at the old pose, a rising deck's ceiling sat a tick
     * of its climb lower, inside his head, and he dropped into a crawl.
     */
    public static volatile java.util.function.BiPredicate<AABB, Long> CLIENT_CARRIED = null;

    public static boolean blockedOnServer(ServerLevel level, AABB box) {
        var bodies = KoperPhys.all();
        if (bodies.isEmpty()) return false;
        String levelKey = KoperPhys.levelKey(level);
        double reach = Math.sqrt(box.getXsize() * box.getXsize() + box.getYsize() * box.getYsize()
            + box.getZsize() * box.getZsize()) * .5;
        var centre = box.getCenter();
        for (var e : bodies.entrySet()) {
            KontraEntry data = e.getValue();
            // a body on the grid is already in vanilla's own block collisions
            if (data.aligned || data.blocks.isEmpty() || !data.levelKey().equals(levelKey)) continue;
            float[] pos = KoperPhys.getCachedPos(e.getKey()), rot = KoperPhys.getCachedRot(e.getKey());
            if (pos == null || rot == null) continue;
            double far = data.cachedRadius + reach;
            if (centre.distanceToSqr(pos[0], pos[1], pos[2]) > far * far) continue;
            var first = data.blockOffsets.entrySet().iterator().next();
            if (overlaps(box, pos, rot, first.getValue()[0] - first.getKey().getX(),
                    first.getValue()[1] - first.getKey().getY(), first.getValue()[2] - first.getKey().getZ(), cell -> {
                        BlockState state = data.blocks.get(cell);
                        return state == null ? null : KhysShapeCache.get(state, data.localData.get(cell));
                    })) return true;
        }
        return false;
    }

    /**
     * shift is what a block's offset is past its local key (one value per body); boxesAt gives the
     * collision boxes of the block with that key in 0..1 cell space, or null.
     */
    public static boolean overlaps(AABB box, float[] pos, float[] rot, double sx, double sy, double sz,
                                   Function<BlockPos, List<AABB>> boxesAt) {
        Quaterniond q = new Quaterniond(rot[0], rot[1], rot[2], rot[3]).normalize();
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        Vector3d at = new Vector3d();
        for (int corner = 0; corner < 8; corner++) {
            q.transformInverse(at.set(((corner & 1) == 0 ? box.minX : box.maxX) - pos[0],
                ((corner & 2) == 0 ? box.minY : box.maxY) - pos[1], ((corner & 4) == 0 ? box.minZ : box.maxZ) - pos[2]));
            double cx = at.x - sx + 0.5, cy = at.y - sy + 0.5, cz = at.z - sz + 0.5;
            minX = Math.min(minX, cx); maxX = Math.max(maxX, cx);
            minY = Math.min(minY, cy); maxY = Math.max(maxY, cy);
            minZ = Math.min(minZ, cz); maxZ = Math.max(maxZ, cz);
        }
        BlockPos.MutableBlockPos cell = new BlockPos.MutableBlockPos();
        for (int x = (int)Math.floor(minX); x <= (int)Math.floor(maxX); x++)
            for (int y = (int)Math.floor(minY); y <= (int)Math.floor(maxY); y++)
                for (int z = (int)Math.floor(minZ); z <= (int)Math.floor(maxZ); z++) {
                    List<AABB> boxes = boxesAt.apply(cell.set(x, y, z));
                    if (boxes == null) continue;
                    for (AABB part : boxes) {
                        AABB inBody = part.move(x - 0.5 + sx, y - 0.5 + sy, z - 0.5 + sz);
                        if (new KontraEntityQuery(inBody, pos, rot).intersects(box)) return true;
                    }
                }
        return false;
    }
}
