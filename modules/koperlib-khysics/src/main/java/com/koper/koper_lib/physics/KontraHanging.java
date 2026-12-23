package com.koper.koper_lib.physics;

import com.koper.koper_lib.physics.query.KontraRay;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Paintings, item frames and leash knots on a body. Vanilla pins such an entity to a world block
 * position and re-checks the world block behind it, so on a body it snapped onto the world grid and
 * fell off as an item at the next check. Here it keeps its place in the body frame, turns with the
 * body in quarter turns, and falls off when the body blocks behind it are gone.
 */
public final class KontraHanging {
    private KontraHanging() {}

    /** Implemented by the mixin on BlockAttachedEntity. */
    public interface Holder {
        Hang koperlib$hang();
        void koperlib$hang(Hang hang);
        void koperlib$blockPos(BlockPos pos);
    }

    /** Implemented by the mixin on HangingEntity. */
    public interface Turnable {
        void koperlib$turn(Direction direction);
    }

    /** direction is the facing in the body's grid, null for an entity that has none. */
    public record Hang(long body, Vec3 bodyCentre, Direction direction, List<BlockPos> supports) {}

    /** Called for an entity added to the level from inside a body's grid, still at its grid position. */
    public static void attach(KontraGrid grid, BlockAttachedEntity entity) {
        long id = grid.kontraId();
        AABB box = entity.getBoundingBox();
        Vec3 centre = box.getCenter();
        float[] world = KoperPhys.gridPointToWorld(grid, centre.x, centre.y, centre.z);
        Vec3 bodyCentre = world == null ? null : KontraRay.worldPointToBody(id, new Vec3(world[0], world[1], world[2]));
        if (bodyCentre == null) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KontraHanging] {} was hung on body {} which has no pose, "
                + "it stays at its grid address and will not be seen", entity.getType().toShortString(), id);
            return;
        }
        Direction direction = entity instanceof HangingEntity hanging ? hanging.getDirection() : null;
        List<BlockPos> supports = new ArrayList<>();
        if (direction != null) {
            AABB behind = box.move(direction.getStepX() * -0.5, direction.getStepY() * -0.5, direction.getStepZ() * -0.5)
                .deflate(1.0E-7);
            for (BlockPos p : BlockPos.betweenClosed(BlockPos.containing(behind.minX, behind.minY, behind.minZ),
                    BlockPos.containing(behind.maxX, behind.maxY, behind.maxZ)))
                supports.add(grid.toLocal(p).immutable());
        } else {
            supports.add(grid.toLocal(entity.getPos()).immutable());
        }
        Hang hang = new Hang(id, bodyCentre, direction, List.copyOf(supports));
        ((Holder) entity).koperlib$hang(hang);
        KontraGlue.Mind mind = KontraGlue.mind(entity);
        mind.deckId = id;
        mind.basePos = null;
        mind.baseRot = null;
        KontraStanders.track(entity);
        follow(entity, hang);
    }

    public enum State { HANGING, BODY_NOT_LOADED, FELL }

    /** Puts the entity where its body has it now. */
    public static State follow(BlockAttachedEntity entity, Hang hang) {
        KontraEntry data = KoperPhys.all().get(hang.body());
        Vec3 centre = data == null ? null : KontraRay.bodyPointToWorld(hang.body(), hang.bodyCentre());
        if (centre == null) return State.BODY_NOT_LOADED;
        for (BlockPos support : hang.supports()) {
            BlockState state = data.blocks.get(support);
            if (state == null || !(state.isSolid() || net.minecraft.world.level.block.DiodeBlock.isDiode(state)
                    || hang.direction() == null)) return State.FELL;
        }
        ((Holder) entity).koperlib$blockPos(BlockPos.containing(centre));
        if (hang.direction() != null && hang.direction().getAxis().isHorizontal()) {
            Direction facing = KoperPhys.gridDirectionToWorld(hang.body(), hang.direction());
            if (facing != null && facing.getAxis().isHorizontal() && facing != ((HangingEntity) entity).getDirection())
                ((Turnable) entity).koperlib$turn(facing);
        }
        AABB box = entity.getBoundingBox();
        entity.setPosRaw(centre.x, centre.y, centre.z);
        entity.setBoundingBox(box.move(centre.subtract(box.getCenter())));
        KontraGlue.Mind mind = KontraGlue.mind(entity);
        if (mind.deckId != hang.body()) {
            // after a load: the carry channel has to hear about it again
            mind.deckId = hang.body();
            KontraStanders.track(entity);
        }
        return State.HANGING;
    }

    public static void release(BlockAttachedEntity entity) {
        ((Holder) entity).koperlib$hang(null);
        KontraGlue.release(entity, KontraGlue.mind(entity), "unhung", false);
    }

    public static void save(Hang hang, ValueOutput output) {
        output.putLong("koperlib_hang_body", hang.body());
        output.putDouble("koperlib_hang_x", hang.bodyCentre().x);
        output.putDouble("koperlib_hang_y", hang.bodyCentre().y);
        output.putDouble("koperlib_hang_z", hang.bodyCentre().z);
        output.putInt("koperlib_hang_facing", hang.direction() == null ? -1 : hang.direction().get3DDataValue());
        int[] cells = new int[hang.supports().size() * 3];
        for (int i = 0; i < hang.supports().size(); i++) {
            BlockPos p = hang.supports().get(i);
            cells[i * 3] = p.getX(); cells[i * 3 + 1] = p.getY(); cells[i * 3 + 2] = p.getZ();
        }
        output.putIntArray("koperlib_hang_supports", cells);
    }

    public static Hang load(ValueInput input) {
        long body = input.getLongOr("koperlib_hang_body", 0L);
        int[] cells = input.getIntArray("koperlib_hang_supports").orElse(null);
        if (body == 0L || cells == null || cells.length % 3 != 0) return null;
        List<BlockPos> supports = new ArrayList<>();
        for (int i = 0; i < cells.length; i += 3) supports.add(new BlockPos(cells[i], cells[i + 1], cells[i + 2]));
        int facing = input.getIntOr("koperlib_hang_facing", -1);
        return new Hang(body, new Vec3(input.getDoubleOr("koperlib_hang_x", 0), input.getDoubleOr("koperlib_hang_y", 0),
            input.getDoubleOr("koperlib_hang_z", 0)), facing < 0 ? null : Direction.from3DDataValue(facing), List.copyOf(supports));
    }
}
