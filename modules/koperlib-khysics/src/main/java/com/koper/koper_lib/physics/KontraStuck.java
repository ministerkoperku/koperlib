package com.koper.koper_lib.physics;

import com.koper.koper_lib.physics.query.KontraRay;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * An entity stuck in a body block: an arrow or trident in a hull. It keeps its spot and its aim in the
 * body frame and is put back there every tick, and clients draw it on the body through the same
 * channel as everything else a body carries.
 */
public final class KontraStuck {
    private KontraStuck() {}

    public static final class Stick {
        public final long body;
        public final BlockPos local;
        public final BlockState state;
        final Vec3 bodyPoint, bodyAim;

        Stick(long body, BlockPos local, BlockState state, Vec3 bodyPoint, Vec3 bodyAim) {
            this.body = body; this.local = local; this.state = state;
            this.bodyPoint = bodyPoint; this.bodyAim = bodyAim;
        }
    }

    /** Pins the entity where it is now, in the frame of the body it hit. Null when the body has no pose. */
    public static Stick attach(Entity entity, KontraRay.Hit hit) {
        Vec3 point = KontraRay.worldPointToBody(hit.kontraId(), entity.position());
        float yaw = entity.getYRot() * Mth.DEG_TO_RAD, pitch = entity.getXRot() * Mth.DEG_TO_RAD;
        Vec3 aim = KontraRay.worldVectorToBody(hit.kontraId(),
            new Vec3(Mth.sin(yaw) * Mth.cos(pitch), Mth.sin(pitch), Mth.cos(yaw) * Mth.cos(pitch)));
        if (point == null || aim == null) return null;
        KontraGlue.Mind mind = KontraGlue.mind(entity);
        mind.deckId = hit.kontraId();
        mind.basePos = null;
        mind.baseRot = null;
        KontraStanders.track(entity);
        return new Stick(hit.kontraId(), hit.local(), hit.state(), point, aim);
    }

    /** Moves the entity with its body. False when the block it sat in is gone: the caller lets it fall. */
    public static boolean follow(Entity entity, Stick stick) {
        KontraEntry data = KoperPhys.all().get(stick.body);
        BlockState now = data != null ? data.blocks.get(stick.local) : null;
        Vec3 at = KontraRay.bodyPointToWorld(stick.body, stick.bodyPoint);
        Vec3 aim = KontraRay.bodyVectorToWorld(stick.body, stick.bodyAim);
        if (now == null || now.getBlock() != stick.state.getBlock() || at == null || aim == null) {
            release(entity);
            return false;
        }
        entity.setPos(at);
        entity.setYRot((float)(Mth.atan2(aim.x, aim.z) * Mth.RAD_TO_DEG));
        entity.setXRot((float)(Mth.atan2(aim.y, Math.sqrt(aim.x * aim.x + aim.z * aim.z)) * Mth.RAD_TO_DEG));
        return true;
    }

    public static void release(Entity entity) {
        KontraGlue.release(entity, KontraGlue.mind(entity), "unstuck", false);
    }
}
