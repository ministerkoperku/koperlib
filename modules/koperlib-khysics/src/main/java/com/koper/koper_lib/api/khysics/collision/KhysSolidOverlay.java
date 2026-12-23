package com.koper.koper_lib.api.khysics.collision;

import com.koper.koper_lib.physics.KontraSolidBook;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Optional contract for mods that replace {@code BlockCollisions#computeNext} with their own block
 * walk (Kopernik's Kepler). Such a walk skips vanilla's body and with it KoperLib's redirects that
 * make parked bodies solid ground. Calling these keeps them solid without either mod depending on
 * the other: the caller binds by name and checks {@link #VERSION}.
 *
 * <p>Per cell, in vanilla's order: if the world block is air, ask {@link #stateAt}; a non-null state
 * replaces the air. Then take the shape from {@link #collisionShape} instead of
 * {@code context.getCollisionShape}. When {@link #mayHaveAny} is false for the getter, neither call
 * can change anything and both can be skipped for the whole query.
 *
 * <p>No static state here: loading this class does not start KoperLib's physics.
 */
public final class KhysSolidOverlay {

    /** Raised when a method's meaning changes. A caller that does not know the value must not bind. */
    public static final int VERSION = 1;

    private KhysSolidOverlay() {}

    public static int version() {
        return VERSION;
    }

    /** False when no parked body can stand in any cell of this getter. Cheap: once per query. */
    public static boolean mayHaveAny(CollisionGetter getter) {
        return KontraSolidBook.mayHaveAny(getter);
    }

    /** The parked body's block in this cell, or null. Only meaningful for cells whose world block is air. */
    public static BlockState stateAt(CollisionGetter getter, BlockPos pos) {
        return KontraSolidBook.at(getter, pos);
    }

    /** The unmoved collision shape vanilla's iterator would use for {@code state} at {@code pos}. */
    public static VoxelShape collisionShape(CollisionContext context, BlockState state, CollisionGetter getter, BlockPos pos) {
        return KontraSolidBook.collisionShape(context, state, getter, pos);
    }
}
