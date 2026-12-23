package com.koper.koper_lib.compat.create;

import net.minecraft.world.phys.Vec3;
import net.minecraft.core.BlockPos;

public interface KoperCreateContraptionAccess {
    long koperlib$parentBody();
    void koperlib$parentBody(long body);
    Vec3 koperlib$logicalAnchor();
    void koperlib$logicalAnchor(Vec3 anchor);
    /** Where the anchor was when this tick began. The anchor only moves on ticks, a frame has to land between the two. */
    default Vec3 koperlib$previousAnchor() { return null; }
    default long koperlib$remapRevision() { return 0; }
    default void koperlib$remapRevision(long revision) {}
    default BlockPos koperlib$controllerPos() { return null; }
    default void koperlib$remapController(BlockPos oldGrid, BlockPos newGrid) {}
    default void koperlib$syncControllerFrame(BlockPos controller, Vec3 anchor) {}
    /** A carriage whose body rides the rails: it sits still on that body, at this yaw, wherever the track goes. NaN = not one. */
    default float koperlib$railRiderYaw() { return Float.NaN; }
    default void koperlib$railRiderYaw(float yaw) {}
}
