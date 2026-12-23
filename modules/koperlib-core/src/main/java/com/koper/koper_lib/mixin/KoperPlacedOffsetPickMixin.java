package com.koper.koper_lib.mixin;

import com.koper.koper_lib.api.core.KoperPlacedOffset;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a block moved out of its cell by a placed offset (a part sunk into the micro piece it stands on) reaches
// into the next cell. the vanilla ray asks a cell's shape only when it passes that cell, so aimed at the
// sunk part it asked the cell it sank into and hit what lay behind: a click on a burner broke the floor
// under it (owner 2026-11-20). the cells along the ray and round them get asked too, the nearest hit wins
@Mixin(Entity.class)
public abstract class KoperPlacedOffsetPickMixin {
    @Inject(method = "pick", at = @At("RETURN"), cancellable = true)
    private void koperlib$offsetNeighbours(double range, float a, boolean withLiquids, CallbackInfoReturnable<HitResult> cir) {
        if (!(cir.getReturnValue() instanceof BlockHitResult vanilla)) return;
        Entity self = (Entity) (Object) this;
        Vec3 from = self.getEyePosition(a);
        Vec3 to = from.add(self.getViewVector(a).scale(range));
        boolean missed = vanilla.getType() == HitResult.Type.MISS;
        double best = missed ? Double.MAX_VALUE : from.distanceToSqr(vanilla.getLocation());
        double reach = missed ? range : Math.sqrt(best);
        BlockHitResult chosen = null;
        // the cells the ray passes up to the hit and their neighbours: a moved block may reach into any of them
        java.util.Set<BlockPos> asked = new java.util.HashSet<>();
        Vec3 step = self.getViewVector(a);
        for (double t = 0; t <= reach + 0.5; t += 0.5) {
            BlockPos cell = BlockPos.containing(from.add(step.scale(Math.min(t, reach))));
            // all 26 round it: a joint part standing on a piece of the cell beside lives a cell over on
            // both axes of its face from where it is drawn (owner 2026-12-04)
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                BlockPos next = cell.offset(dx, dy, dz);
                if (!asked.add(next)) continue;
                BlockState state = self.level().getBlockState(next);
                if (!moved(state)) continue;
                BlockHitResult own = state.getShape(self.level(), next, CollisionContext.of(self)).clip(from, to, next);
                if (own == null) continue;
                double distance = from.distanceToSqr(own.getLocation());
                if (distance < best) {
                    best = distance;
                    chosen = own;
                }
            }
        }
        if (chosen != null) cir.setReturnValue(chosen);
    }

    // a data-driven block moved by its placement rule, or a Java block that draws itself off its cell
    private static boolean moved(BlockState state) {
        KoperPlacedOffset.Rule rule = KoperPlacedOffset.rule(state.getBlock());
        if (rule != null) return rule.offset(state).lengthSqr() != 0;
        return state.getBlock() instanceof com.koper.koper_lib.api.core.KoperStateOffset own
                && own.koperStateOffset(state).lengthSqr() != 0;
    }
}
