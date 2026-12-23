package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.function.BiConsumer;

/**
 * Explosions against bodies. Vanilla finds body blocks through the world projection and then writes
 * air into those world cells, which the projection refuses, so a blast used to do nothing to a body.
 * The block's own reaction runs in the body's grid here, and the blast shoves every body in reach.
 */
public final class KontraBlast {
    private KontraBlast() {}

    // a light body is thrown like a mob next to the same blast: this much speed per point of power
    // at the centre, in blocks per second. tnt (4) gives 16
    private static final float SPEED_PER_POWER = 4f;
    // a blast is not a rocket engine: past this much impulse per point of power the body is simply
    // too heavy to be thrown at full speed and gets what the blast has. tnt gives 600
    private static final float IMPULSE_PER_POWER = 150f;

    /** True when the cell was a body block and the body handled the hit. */
    public static boolean hitBlock(ServerLevel level, BlockPos worldPos, Explosion explosion,
                                   BiConsumer<ItemStack, BlockPos> drops) {
        if (KontraGridContext.active() != null || !KoperPhys.realBlockState(level, worldPos).isAir()) return false;
        KoperPhys.CellRef cell = KoperPhys.cellAt(level, worldPos);
        if (cell == null) return false;
        KontraEntry data = KoperPhys.all().get(cell.kontraId());
        BlockState state = data != null ? data.blocks.get(cell.local()) : null;
        // the block left through another of its cells in this same blast. the caller still holds the
        // state it read earlier and would drop it a second time
        if (state == null) return true;
        KontraGrid grid = data.grid(cell.kontraId());
        BlockPos gridPos = grid.toGrid(cell.local());
        // drops are popped by the explosion later, outside the grid: hand them the world cell
        KontraGridContext.run(grid, () -> state.onExplosionHit(level, gridPos, explosion,
            (stack, at) -> drops.accept(stack, worldPos)));
        return true;
    }

    /** Pushes every body the blast reaches away from its centre. */
    public static void push(ServerLevel level, Vec3 centre, float power) {
        if (power <= 0f || KoperPhys.all().isEmpty()) return;
        String levelKey = KoperPhys.levelKey(level);
        double reach = power * 2.0;
        for (var e : KoperPhys.all().entrySet()) {
            KontraEntry data = e.getValue();
            if (!data.levelKey().equals(levelKey)) continue;
            float[] pos = KoperPhys.getCachedPos(e.getKey());
            if (pos == null) continue;
            Vec3 away = new Vec3(pos[0] - centre.x, pos[1] - centre.y, pos[2] - centre.z);
            double distance = Math.max(0.0, away.length() - data.cachedRadius);
            if (distance >= reach) continue;
            // a blast in the middle of a body has no direction to push it: up, like the ground would
            Vec3 direction = away.lengthSqr() < 1e-6 ? new Vec3(0, 1, 0) : away.normalize();
            float strength = (float)(power * (1.0 - distance / reach));
            float mass = Math.max(1f, com.koper.koper_lib.physics.weight.KhysWeightBook.totalMass(data.states()));
            float impulse = Math.min(mass * SPEED_PER_POWER * strength, IMPULSE_PER_POWER * strength);
            // applied on the side facing the blast, so an off-centre hit also turns the body
            double arm = Math.min(away.length(), data.cachedRadius);
            Vec3 point = new Vec3(pos[0], pos[1], pos[2]).subtract(direction.scale(arm));
            KoperPhys.applyImpulseAtPoint(e.getKey(), (float)direction.x * impulse, (float)direction.y * impulse,
                (float)direction.z * impulse, (float)point.x, (float)point.y, (float)point.z);
        }
    }
}
