package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KontraSeat;
import com.koper.koper_lib.physics.KoperPhys;
import com.zurrtum.create.content.contraptions.actors.seat.SeatBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Create seats on a physics body. Create's own seat entity checks every tick for a seat block under
 * it in the world, and on a body there is none: it discarded itself the tick after you sat down and
 * dropped you, no error, nothing. On a body the rider gets a KoperLib seat bound to the body instead,
 * at the same height as Create's, gone again once nobody sits in it.
 */
@Mixin(value = SeatBlock.class, remap = false)
public abstract class KontraCreateContraptionSeatMixin {
    // seat entity floor above the cell bottom: Create's seat top is half a block, the koperlib seat is 0.35 tall
    private static final float SEAT_FLOOR = 0.15f;

    @Inject(method = "sitDown", at = @At("HEAD"), cancellable = true)
    private static void koperlib$sitOnBody(Level level, BlockPos pos, Entity entity, CallbackInfo ci) {
        if (level.isClientSide() || !(level instanceof ServerLevel server)) return;
        KontraGrid grid = KontraGridContext.active();
        if (grid == null || !KontraGrid.inGridRegion(pos) || !grid.ownsGridPos(pos)) return;
        ci.cancel();
        long body = grid.kontraId();
        float[] local = grid.offsetForBoundGridPoint(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        float lx = local[0], ly = local[1] - 0.5f + SEAT_FLOOR, lz = local[2];
        // someone already sits here: the chair is taken, a free one gets reused
        float[] world = KoperPhys.boundGridPointToWorld(grid, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (world == null) return;
        var around = new net.minecraft.world.phys.AABB(world[0] - 1.5, world[1] - 1.5, world[2] - 1.5, world[0] + 1.5, world[1] + 1.5, world[2] + 1.5);
        KontraSeat seat = KontraGridContext.outside(() -> {
            for (KontraSeat s : server.getEntitiesOfClass(KontraSeat.class, around)) {
                if (s.kontraId() != body) continue;
                float[] at = s.localPos();
                float dx = at[0] - lx, dy = at[1] - ly, dz = at[2] - lz;
                if (dx * dx + dy * dy + dz * dz < 0.25f) return s;
            }
            return null;
        });
        if (seat != null && seat.isVehicle()) return;
        if (seat == null) {
            seat = KontraGridContext.outside(() -> KoperPhys.spawnSeat(server, body, lx, ly, lz));
            if (seat == null) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KhysicsCreate] Create seats on physics bodies do not work: no seat could be spawned on body {}", body);
                return;
            }
            seat.addTag(KontraSeat.DROP_WHEN_EMPTY);
        }
        KontraSeat chair = seat;
        boolean sat = KontraGridContext.outside(() -> entity.startRiding(chair, true, true));
        if (!sat) {
            if (chair.entityTags().contains(KontraSeat.DROP_WHEN_EMPTY) && !chair.isVehicle()) chair.discard();
            return;
        }
        if (entity instanceof TamableAnimal ta) ta.setInSittingPose(true);
    }
}
