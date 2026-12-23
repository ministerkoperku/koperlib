package com.koper.koper_lib.api.core;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

/** State-aware block shape contract shared by model and attachment modules. */
public interface KoperStateShape {
    VoxelShape koperStateShape(BlockState state);

    // true: koperStateShape is the collider and mass, even when the bound model has hitbox bones. the
    // model still gives the outline. for a part whose model is lopsided but whose body should not be
    default boolean koperShapeWinsOverModel(BlockState state) {
        return false;
    }

    // what you aim at and see outlined. defaults to the physics shape; a part whose model is drawn
    // somewhere its collider isn't (a thin collider under a big model) picks with the model instead
    default VoxelShape koperPickShape(BlockState state) {
        return koperStateShape(state);
    }

    // a pick shape reaching into the next cell is only there for an empty cell. when another block of
    // the same body stands in it, that block owns the aim, however small it is
    default boolean koperPickGivesWay(BlockState state) {
        return false;
    }

    // the face a held block really goes on when this block is aimed at. a part that always builds in
    // one direction answers that direction, so the preview cannot stand beside where the block lands
    default net.minecraft.core.Direction koperPlacementFace(BlockState state, net.minecraft.core.Direction aimed) {
        return aimed;
    }

    // centre of a part placed on this block, from this block's centre. null means the next cell
    default net.minecraft.world.phys.Vec3 koperPlacementOffset(BlockState state, BlockState part) {
        return null;
    }
}
