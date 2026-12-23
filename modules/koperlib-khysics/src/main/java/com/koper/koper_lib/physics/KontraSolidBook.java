package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

// answers "is an ALIGNED kontra pretending to be a real block in this world cell?" — feeds the
// BlockCollisions redirect, so a parked kontra IS solid ground for every entity, item, mob and mod
// that walks the vanilla collision path. moving/rotated kontras stay with the SAT pushout instead.
public final class KontraSolidBook {

    private KontraSolidBook() {}

    public interface ClientLookup {
        BlockState at(BlockPos pos);
        /** boxes for that cell with local data, null = use the state shape */
        default java.util.List<net.minecraft.world.phys.AABB> shapeAt(BlockPos pos) { return null; }
        /** false while the client knows no body at all */
        default boolean any() { return true; }
        /** id of the parked body filling that cell, 0 = none */
        default long ownerAt(BlockPos pos) { return 0L; }
    }

    // client plugs its kender-state lookup in here at init — server never touches client classes
    public static volatile ClientLookup CLIENT = null;

    public static BlockState at(CollisionGetter getter, BlockPos pos) {
        if (getter instanceof ServerLevel sl) return KoperPhys.alignedSolidAt(sl, pos);
        if (getter instanceof Level lvl && lvl.isClientSide()) {
            ClientLookup c = CLIENT;
            return c != null ? c.at(pos) : null;
        }
        // PathNavigationRegion and friends — mobs learn to pathfind across kontras later
        return null;
    }

    /** False when no parked body can stand in any cell of this getter (callers may skip at() then). */
    public static boolean mayHaveAny(CollisionGetter getter) {
        if (getter instanceof ServerLevel sl) return KoperPhys.mayHaveAlignedIn(sl);
        if (getter instanceof Level lvl && lvl.isClientSide()) {
            ClientLookup c = CLIENT;
            return c != null && c.any();
        }
        return false;
    }

    /** True when a parked body fills any cell vanilla's sweep of this box would look at. */
    public static boolean anyIn(CollisionGetter getter, net.minecraft.world.phys.AABB box) {
        if (!mayHaveAny(getter)) return false;
        // BlockCollisions looks one cell further each way, a fence reaches out of its own
        int x0 = net.minecraft.util.Mth.floor(box.minX - 1.0E-7) - 1, x1 = net.minecraft.util.Mth.floor(box.maxX + 1.0E-7) + 1;
        int y0 = net.minecraft.util.Mth.floor(box.minY - 1.0E-7) - 1, y1 = net.minecraft.util.Mth.floor(box.maxY + 1.0E-7) + 1;
        int z0 = net.minecraft.util.Mth.floor(box.minZ - 1.0E-7) - 1, z1 = net.minecraft.util.Mth.floor(box.maxZ + 1.0E-7) + 1;
        var pos = new BlockPos.MutableBlockPos();
        for (int y = y0; y <= y1; y++)
            for (int x = x0; x <= x1; x++)
                for (int z = z0; z <= z1; z++)
                    if (at(getter, pos.set(x, y, z)) != null) return true;
        return false;
    }

    // the collision shape vanilla's BlockCollisions gets for this cell with KoperLib installed: the
    // parked kontra's own geometry when the state at pos is the one projected there, else the state's
    public static net.minecraft.world.phys.shapes.VoxelShape collisionShape(
            net.minecraft.world.phys.shapes.CollisionContext ctx, BlockState state, CollisionGetter getter, BlockPos pos) {
        if (at(getter, pos) != state) return ctx.getCollisionShape(state, getter, pos);
        var dynamic = com.koper.koper_lib.compat.create.KoperCreateCollisionShapes.aligned(getter, pos, state, ctx);
        if (dynamic != null) return dynamic;
        var boxes = shapeAt(getter, pos);
        if (boxes == null || boxes.isEmpty()) return ctx.getCollisionShape(state, getter, pos);
        return com.koper.koper_lib.physics.shape.KhysShapeCache.collisionVoxel(boxes);
    }

    /** Which parked body is this cell: the one vanilla collision just stood an entity on. */
    public static long ownerAt(Level level, BlockPos pos) {
        if (level instanceof ServerLevel sl) return KoperPhys.alignedOwnerAt(sl, pos);
        ClientLookup c = CLIENT;
        return level.isClientSide() && c != null ? c.ownerAt(pos) : 0L;
    }

    /** boxes for a parked kontra cell, local-data geometry included */
    public static java.util.List<net.minecraft.world.phys.AABB> shapeAt(
            CollisionGetter getter, BlockPos pos) {
        if (getter instanceof ServerLevel sl) return KoperPhys.alignedShapeAt(sl, pos);
        if (getter instanceof Level lvl && lvl.isClientSide()) {
            ClientLookup c = CLIENT;
            return c != null ? c.shapeAt(pos) : null;
        }
        return null;
    }
}
